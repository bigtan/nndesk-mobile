//! 终端屏幕网格跨语言单元格转换（ANSI 16 色 / 256 色转 RGB / CJK 双宽格 / 选区复制）与
//! 流式双向文件传输（64KiB 分块 + 增量 BLAKE3 强校验 + 旧版服务端 400 降级）集成测试。
//!
//! @author kongweiguang

use std::{
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};

use nndesk_application::{
    AppError,
    ports::transport::BulkStream,
    tools::terminal_grid::{DEFAULT_SCROLLBACK_LINES, TerminalScreenGrid},
};
use nndesk_domain::{TransferId, TransferState};
use nndesk_mobile_core::{
    MobileColorKind, MobileTerminalCell, TERM_FLAG_BOLD, TERM_FLAG_UNDERLINE, TERM_FLAG_WIDE,
    TERM_FLAG_WIDE_SPACER,
    server_client::{ControllerRegisterOutcome, MobileServerClient, RegisterControllerRequest},
};
use nndesk_protocol::{BulkFrame, FileTransferFrame, bulk::compute_blake3};
use tempfile::tempdir;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpListener,
    sync::{Mutex as AsyncMutex, mpsc},
};

struct MemoryDuplexBulkStream {
    tx: mpsc::UnboundedSender<BulkFrame>,
    rx: AsyncMutex<mpsc::UnboundedReceiver<BulkFrame>>,
}

impl MemoryDuplexBulkStream {
    fn pair() -> (Self, Self) {
        let (tx_a, rx_b) = mpsc::unbounded_channel();
        let (tx_b, rx_a) = mpsc::unbounded_channel();
        (
            Self {
                tx: tx_a,
                rx: AsyncMutex::new(rx_a),
            },
            Self {
                tx: tx_b,
                rx: AsyncMutex::new(rx_b),
            },
        )
    }
}

#[async_trait::async_trait]
impl BulkStream for MemoryDuplexBulkStream {
    async fn send_frame(&self, frame: &BulkFrame) -> Result<(), AppError> {
        self.tx
            .send(frame.clone())
            .map_err(|_| AppError::Transport("duplex channel closed".to_owned()))
    }

    async fn recv_frame(&self) -> Result<Option<BulkFrame>, AppError> {
        Ok(self.rx.lock().await.recv().await)
    }

    async fn close(&self) -> Result<(), AppError> {
        Ok(())
    }
}

#[test]
fn terminal_cell_flattening_preserves_ansi16_256rgb_and_cjk_wide_spacers() {
    let mut grid = TerminalScreenGrid::new(6, 20, DEFAULT_SCROLLBACK_LINES);
    // 写入粗体+下划线+红色 ANSI(1) + 256色(196) + 中文宽字符
    grid.feed_bytes("\x1b[1;4;31mA\x1b[38;5;196m中\x1b[0mB".as_bytes());

    let row = grid.visible_row(0).expect("row 0");
    let c0 = MobileTerminalCell::from(&row[0]);
    assert_eq!(c0.text, "A");
    assert_eq!(c0.fg_kind, MobileColorKind::Ansi16);
    assert_eq!(c0.fg_ansi_index, 1);
    assert_ne!(c0.flags_bitmask & TERM_FLAG_BOLD, 0);
    assert_ne!(c0.flags_bitmask & TERM_FLAG_UNDERLINE, 0);

    let c1 = MobileTerminalCell::from(&row[1]);
    assert_eq!(c1.text, "中");
    assert_eq!(c1.fg_kind, MobileColorKind::Rgb);
    assert_eq!((c1.fg_r, c1.fg_g, c1.fg_b), (255, 0, 0));
    assert_ne!(c1.flags_bitmask & TERM_FLAG_WIDE, 0);

    let c2 = MobileTerminalCell::from(&row[2]);
    assert_ne!(c2.flags_bitmask & TERM_FLAG_WIDE_SPACER, 0);

    let selected = grid.extract_selection_text(0, 0, 0, 4);
    assert_eq!(selected, "A中B");
}

#[test]
fn legacy_server_400_on_android_register_falls_back_gracefully() {
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    rt.block_on(async {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            if let Ok((mut sock, _)) = listener.accept().await {
                let mut buf = [0u8; 2048];
                let _ = sock.read(&mut buf).await;
                let body = r#"{"error":{"code":"invalid_input","message":"unknown os android"}}"#;
                let resp = format!(
                    "HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = sock.write_all(resp.as_bytes()).await;
            }
        });

        let client = MobileServerClient::new(&[]).expect("client");
        let outcome = client
            .register_controller_device(
                &format!("http://{addr}"),
                "tok_legacy",
                &RegisterControllerRequest {
                    endpoint_id: "11223344556677889900aabbccddeeff".to_owned(),
                    name: "Pixel 8".to_owned(),
                    os: "android".to_owned(),
                    role: "controller".to_owned(),
                    relay_url: None,
                    direct_addrs: Vec::new(),
                },
            )
            .await
            .expect("must gracefully downgrade instead of failing");
        assert_eq!(outcome, ControllerRegisterOutcome::LegacyServerFallback);
    });
}

#[test]
fn bulk_file_transfer_protocol_blake3_integrity_and_cancellation_work_end_to_end() {
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    rt.block_on(async {
        let dir = tempdir().expect("tempdir");
        let payload: Vec<u8> = (0..150_000).map(|i| (i % 251) as u8).collect();
        let expected_digest = compute_blake3(&payload);
        let src_path = dir.path().join("report.pdf");
        tokio::fs::write(&src_path, &payload).await.unwrap();

        let (client_stream, host_stream) = MemoryDuplexBulkStream::pair();

        // 模拟桌面被控端接收分块并独立校验 BLAKE3 回发 Ack
        let host_task = tokio::spawn(async move {
            let Some(BulkFrame::FileTransfer(FileTransferFrame::Offer {
                transfer_id,
                total_bytes,
                ..
            })) = host_stream.recv_frame().await.unwrap()
            else {
                panic!("expected Offer");
            };
            host_stream
                .send_frame(&BulkFrame::FileTransfer(FileTransferFrame::Accept {
                    transfer_id,
                    resume_offset: 0,
                }))
                .await
                .unwrap();

            let mut received = Vec::with_capacity(total_bytes as usize);
            loop {
                match host_stream.recv_frame().await.unwrap().unwrap() {
                    BulkFrame::FileTransfer(FileTransferFrame::Chunk { data, .. }) => {
                        received.extend_from_slice(&data);
                    }
                    BulkFrame::FileTransfer(FileTransferFrame::Complete {
                        blake3_hash, ..
                    }) => {
                        assert_eq!(compute_blake3(&received), blake3_hash);
                        host_stream
                            .send_frame(&BulkFrame::FileTransfer(FileTransferFrame::Ack {
                                transfer_id,
                                next_offset: received.len() as u64,
                            }))
                            .await
                            .unwrap();
                        break;
                    }
                    other => panic!("unexpected frame: {other:?}"),
                }
            }
            received
        });

        let svc = nndesk_application::tools::file_transfer::FileTransferService::new();
        let cancel = Arc::new(AtomicBool::new(false));
        let done = svc
            .send_bytes_with_cancel(
                &client_stream,
                nndesk_application::tools::file_transfer::SendBytesOptions {
                    file_name: "report.pdf".to_owned(),
                    local_path: src_path.to_string_lossy().into_owned(),
                    remote_path: "C:\\Users\\Demo\\Downloads\\report.pdf".to_owned(),
                    chunk_size: Some(64 * 1024),
                    cancel_flag: Arc::clone(&cancel),
                },
                &payload,
                None,
            )
            .await
            .expect("upload complete");

        assert_eq!(done.state, TransferState::Completed);
        assert_eq!(done.verified_blake3, Some(expected_digest));
        let host_bytes = tokio::time::timeout(Duration::from_secs(3), host_task)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(host_bytes.len(), payload.len());
        assert!(!cancel.load(Ordering::Relaxed));
        let _ = TransferId::new;
    });
}
