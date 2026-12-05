//! 64 KiB 分块流式上传/下载与增量 BLAKE3 完整性校验引擎：
//! 与桌面被控端 `host_bulk` / `host_file_transfer_download` 线缆帧 100% 互通，
//! 支持实时吞吐率（`bytes/s`）采样、断点偏移续传、原子临时文件落盘与合作式取消。
//!
//! @author kongweiguang

use std::{
    io::SeekFrom,
    path::Path,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::Instant,
};

use chrono::Utc;
use nndesk_application::{AppError, ports::transport::BulkStream};
use nndesk_domain::{
    DEFAULT_TRANSFER_CHUNK_SIZE, TransferDirection, TransferId, TransferState, TransferTask,
    TransferTaskSpec,
};
use nndesk_protocol::{BulkFrame, FileBrowserFrame, FileTransferFrame, RemoteFsEntryKind};
use tokio::{
    fs::OpenOptions,
    io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt, BufWriter},
};

use crate::{
    error::MobileError,
    types::{MobileFsDirectoryListing, MobileFsEntry},
};

const STREAM_CHUNK_BYTES: usize = DEFAULT_TRANSFER_CHUNK_SIZE as usize;

/// 通过单次 Plane 3 `FileBrowser` 子流执行目录浏览或创建目录 RPC（10s 超时保护）。
pub(crate) async fn execute_browser_rpc(
    transport: &dyn nndesk_application::ports::transport::PeerTransport,
    request: FileBrowserFrame,
) -> Result<FileBrowserFrame, MobileError> {
    let stream = transport
        .open_bulk_stream(nndesk_application::BulkChannelKind::FileBrowser)
        .await?;
    stream.send_frame(&BulkFrame::FileBrowser(request)).await?;
    let reply = tokio::time::timeout(std::time::Duration::from_secs(10), stream.recv_frame())
        .await
        .map_err(|_| MobileError::Timeout {
            reason: "等待远端文件目录响应超时".to_owned(),
        })??;
    let _ = stream.close().await;
    match reply {
        Some(BulkFrame::FileBrowser(frame)) => Ok(frame),
        other => Err(MobileError::Protocol {
            reason: format!("远端目录通道返回意外消息：{other:?}"),
        }),
    }
}

/// 解析 `FileBrowserFrame::DirListing` 并保证文件夹/盘符排在普通文件之前。
pub(crate) fn parse_dir_listing_frame(
    frame: FileBrowserFrame,
) -> Result<MobileFsDirectoryListing, MobileError> {
    match frame {
        FileBrowserFrame::DirListing {
            path,
            parent,
            mut entries,
            error,
        } => {
            if let Some(err_msg) = error {
                return Err(MobileError::Storage { reason: err_msg });
            }
            entries.sort_by(|a, b| {
                fs_kind_rank(a.kind)
                    .cmp(&fs_kind_rank(b.kind))
                    .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
            });
            Ok(MobileFsDirectoryListing {
                path,
                parent,
                entries: entries.into_iter().map(MobileFsEntry::from).collect(),
            })
        }
        other => Err(MobileError::Protocol {
            reason: format!("期望 DirListing，实际收到 {other:?}"),
        }),
    }
}

fn fs_kind_rank(kind: RemoteFsEntryKind) -> u8 {
    match kind {
        RemoteFsEntryKind::Drive => 0,
        RemoteFsEntryKind::Directory => 1,
        RemoteFsEntryKind::File => 2,
    }
}

/// 拼接远端父目录与子文件名（自动适配 Windows `\` 与类 Unix `/` 路径风格）。
pub(crate) fn join_remote_file_path(dir: &str, file_name: &str) -> String {
    let trimmed = dir.trim();
    if trimmed.is_empty() {
        return format!("/incoming/{file_name}");
    }
    let sep = if trimmed.contains('\\') { '\\' } else { '/' };
    if trimmed.ends_with(['/', '\\']) {
        format!("{trimmed}{file_name}")
    } else {
        format!("{trimmed}{sep}{file_name}")
    }
}

/// 64 KiB 分块流式上传手机文件至远端目录：免全盘阻塞预读，边传边算增量 BLAKE3 并等待接收端终验 `Ack`。
pub(crate) async fn run_streaming_upload<F>(
    stream: &dyn BulkStream,
    transfer_id: TransferId,
    local_path: &Path,
    file_name: String,
    remote_path: String,
    cancel_flag: &Arc<AtomicBool>,
    mut on_progress: F,
) -> Result<TransferTask, AppError>
where
    F: FnMut(&TransferTask, u64),
{
    let mut file = tokio::fs::File::open(local_path)
        .await
        .map_err(|err| AppError::Storage(format!("打开本地待上传文件失败：{err}")))?;
    let total_bytes = file
        .metadata()
        .await
        .map_err(|err| AppError::Storage(format!("读取本地文件大小失败：{err}")))?
        .len();

    let mut task = TransferTask::new(
        TransferTaskSpec {
            direction: TransferDirection::Upload,
            file_name: file_name.clone(),
            local_path: local_path.to_string_lossy().into_owned(),
            remote_path: remote_path.clone(),
            total_bytes,
            chunk_size: STREAM_CHUNK_BYTES as u32,
            expected_blake3: None,
        },
        Utc::now(),
    )?;
    task.id = transfer_id;
    on_progress(&task, 0);

    stream
        .send_frame(&BulkFrame::FileTransfer(FileTransferFrame::Offer {
            transfer_id,
            file_name,
            remote_path,
            total_bytes,
            chunk_size: STREAM_CHUNK_BYTES as u32,
            blake3_hash: [0u8; 32],
        }))
        .await?;

    let resume_offset = match stream.recv_frame().await? {
        Some(BulkFrame::FileTransfer(FileTransferFrame::Accept {
            transfer_id: ack_id,
            resume_offset,
        })) if ack_id == transfer_id => resume_offset.min(total_bytes),
        Some(BulkFrame::FileTransfer(FileTransferFrame::Reject { reason, .. })) => {
            return Err(AppError::PermissionDenied(format!(
                "远端拒绝接收：{reason}"
            )));
        }
        other => {
            return Err(AppError::Transport(format!(
                "上传握手收到非预期帧：{other:?}"
            )));
        }
    };

    task.transition_to(TransferState::InProgress, Utc::now())?;
    let mut hasher = blake3::Hasher::new();
    let mut buf = vec![0u8; STREAM_CHUNK_BYTES];

    if resume_offset > 0 {
        let mut skipped = 0u64;
        while skipped < resume_offset {
            let to_read = ((resume_offset - skipped) as usize).min(buf.len());
            let n = file
                .read(&mut buf[..to_read])
                .await
                .map_err(|e| AppError::Storage(format!("读取断点前缀失败：{e}")))?;
            if n == 0 {
                break;
            }
            hasher.update(&buf[..n]);
            skipped += n as u64;
        }
        task.record_progress(skipped, Utc::now())?;
    }

    let started = Instant::now();
    let mut offset = task.transferred_bytes;
    while offset < total_bytes {
        if cancel_flag.load(Ordering::Acquire) {
            let reason = "用户取消了上传任务".to_owned();
            let _ = stream
                .send_frame(&BulkFrame::FileTransfer(FileTransferFrame::Cancel {
                    transfer_id,
                    reason: reason.clone(),
                }))
                .await;
            return Err(AppError::Cancelled(reason));
        }
        let n = file
            .read(&mut buf)
            .await
            .map_err(|e| AppError::Storage(format!("读取本地文件分块失败：{e}")))?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        stream
            .send_frame(&BulkFrame::FileTransfer(FileTransferFrame::Chunk {
                transfer_id,
                offset,
                data: buf[..n].to_vec(),
            }))
            .await?;
        offset += n as u64;
        task.record_progress(offset, Utc::now())?;
        let bps = compute_throughput_bps(offset.saturating_sub(resume_offset), started);
        on_progress(&task, bps);
    }

    let final_hash = *hasher.finalize().as_bytes();
    task.expected_blake3 = Some(final_hash);
    task.transition_to(TransferState::Verifying, Utc::now())?;
    on_progress(&task, 0);

    stream
        .send_frame(&BulkFrame::FileTransfer(FileTransferFrame::Complete {
            transfer_id,
            blake3_hash: final_hash,
        }))
        .await?;

    match stream.recv_frame().await? {
        Some(BulkFrame::FileTransfer(FileTransferFrame::Ack {
            transfer_id: ack_id,
            next_offset,
        })) if ack_id == transfer_id && next_offset == total_bytes => {
            task.finish_verification(final_hash, Utc::now())?;
            on_progress(&task, 0);
            Ok(task)
        }
        Some(BulkFrame::FileTransfer(FileTransferFrame::Reject { reason, .. })) => Err(
            AppError::Transport(format!("远端 BLAKE3 校验未通过：{reason}")),
        ),
        other => Err(AppError::Transport(format!(
            "等待上传最终确认收到非预期帧：{other:?}"
        ))),
    }
}

/// 64 KiB 分块流式下载远端电脑文件至本地指定路径：写入 `.part` 临时文件并经 BLAKE3 强校验后原子重命名。
pub(crate) async fn run_streaming_download<F>(
    stream: &dyn BulkStream,
    preset_id: TransferId,
    remote_file_path: &str,
    local_dest_path: &Path,
    cancel_flag: &Arc<AtomicBool>,
    mut on_progress: F,
) -> Result<TransferTask, AppError>
where
    F: FnMut(&TransferTask, u64),
{
    if let Some(parent) = local_dest_path.parent()
        && !parent.as_os_str().is_empty()
    {
        tokio::fs::create_dir_all(parent)
            .await
            .map_err(|e| AppError::Storage(format!("创建本地保存目录失败：{e}")))?;
    }
    let part_path = local_dest_path.with_extension(format!("{}.nndesk.part", preset_id.0));
    let existing_len = tokio::fs::metadata(&part_path)
        .await
        .ok()
        .filter(|m| m.is_file())
        .map(|m| m.len())
        .unwrap_or(0);

    stream
        .send_frame(&BulkFrame::FileTransfer(
            FileTransferFrame::DownloadRequest {
                transfer_id: preset_id,
                remote_path: remote_file_path.to_owned(),
                resume_offset: existing_len,
            },
        ))
        .await?;

    let (offer_id, file_name, total_bytes, chunk_size, offer_hash) =
        match stream.recv_frame().await? {
            Some(BulkFrame::FileTransfer(FileTransferFrame::Offer {
                transfer_id,
                file_name,
                total_bytes,
                chunk_size,
                blake3_hash,
                ..
            })) => (transfer_id, file_name, total_bytes, chunk_size, blake3_hash),
            Some(BulkFrame::FileTransfer(FileTransferFrame::Reject { reason, .. })) => {
                return Err(AppError::PermissionDenied(format!(
                    "远端拒绝下载请求：{reason}"
                )));
            }
            other => {
                return Err(AppError::Transport(format!(
                    "下载握手期望 Offer，实际收到 {other:?}"
                )));
            }
        };

    let clean_name = Path::new(&file_name)
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_else(|| "download.bin".to_owned());

    let mut task = TransferTask::new(
        TransferTaskSpec {
            direction: TransferDirection::Download,
            file_name: clean_name,
            local_path: local_dest_path.to_string_lossy().into_owned(),
            remote_path: remote_file_path.to_owned(),
            total_bytes,
            chunk_size: chunk_size.max(1),
            expected_blake3: (offer_hash != [0u8; 32]).then_some(offer_hash),
        },
        Utc::now(),
    )?;
    task.id = offer_id;

    let (file, resume_offset, mut hasher) = open_and_hash_part(&part_path, total_bytes).await?;
    let mut writer = BufWriter::with_capacity(STREAM_CHUNK_BYTES, file);

    stream
        .send_frame(&BulkFrame::FileTransfer(FileTransferFrame::Accept {
            transfer_id: offer_id,
            resume_offset,
        }))
        .await?;

    task.transition_to(TransferState::InProgress, Utc::now())?;
    if resume_offset > 0 {
        task.record_progress(resume_offset, Utc::now())?;
    }
    on_progress(&task, 0);

    let started = Instant::now();
    let mut received = resume_offset;
    loop {
        if cancel_flag.load(Ordering::Acquire) {
            let reason = "用户取消了下载任务".to_owned();
            let _ = stream
                .send_frame(&BulkFrame::FileTransfer(FileTransferFrame::Cancel {
                    transfer_id: offer_id,
                    reason: reason.clone(),
                }))
                .await;
            drop(writer);
            let _ = tokio::fs::remove_file(&part_path).await;
            return Err(AppError::Cancelled(reason));
        }

        let Some(frame) = stream.recv_frame().await? else {
            return Err(AppError::Transport("文件下载流提前中断".to_owned()));
        };
        match frame {
            BulkFrame::FileTransfer(FileTransferFrame::Chunk {
                transfer_id,
                offset,
                data,
            }) if transfer_id == offer_id => {
                if offset != received {
                    return Err(AppError::Transport(format!(
                        "下载分块偏移不连续：期望 {received}，收到 {offset}"
                    )));
                }
                writer
                    .write_all(&data)
                    .await
                    .map_err(|e| AppError::Storage(format!("写入下载临时文件失败：{e}")))?;
                hasher.update(&data);
                received += data.len() as u64;
                task.record_progress(received, Utc::now())?;
                let bps = compute_throughput_bps(received.saturating_sub(resume_offset), started);
                on_progress(&task, bps);
            }
            BulkFrame::FileTransfer(FileTransferFrame::Complete {
                transfer_id,
                blake3_hash: tail_hash,
            }) if transfer_id == offer_id => {
                writer
                    .flush()
                    .await
                    .map_err(|e| AppError::Storage(format!("刷新下载文件缓冲失败：{e}")))?;
                drop(writer);
                task.expected_blake3 = Some(tail_hash);
                task.transition_to(TransferState::Verifying, Utc::now())?;
                on_progress(&task, 0);

                let actual_hash = *hasher.finalize().as_bytes();
                if offer_hash != [0u8; 32] && offer_hash != tail_hash {
                    let _ = tokio::fs::remove_file(&part_path).await;
                    return Err(AppError::Transport("下载首尾 BLAKE3 摘要不一致".to_owned()));
                }
                if let Err(err) = task.finish_verification(actual_hash, Utc::now()) {
                    let _ = stream
                        .send_frame(&BulkFrame::FileTransfer(FileTransferFrame::Reject {
                            transfer_id: offer_id,
                            reason: err.to_string(),
                        }))
                        .await;
                    let _ = tokio::fs::remove_file(&part_path).await;
                    return Err(AppError::from(err));
                }
                tokio::fs::rename(&part_path, local_dest_path)
                    .await
                    .map_err(|e| AppError::Storage(format!("落盘重命名下载文件失败：{e}")))?;
                stream
                    .send_frame(&BulkFrame::FileTransfer(FileTransferFrame::Ack {
                        transfer_id: offer_id,
                        next_offset: total_bytes,
                    }))
                    .await?;
                on_progress(&task, 0);
                return Ok(task);
            }
            BulkFrame::FileTransfer(FileTransferFrame::Cancel { reason, .. }) => {
                drop(writer);
                let _ = tokio::fs::remove_file(&part_path).await;
                return Err(AppError::Cancelled(reason));
            }
            _ => {}
        }
    }
}

async fn open_and_hash_part(
    part_path: &Path,
    total_bytes: u64,
) -> Result<(tokio::fs::File, u64, blake3::Hasher), AppError> {
    let mut file = OpenOptions::new()
        .create(true)
        .read(true)
        .write(true)
        .truncate(false)
        .open(part_path)
        .await
        .map_err(|e| AppError::Storage(format!("打开临时下载文件失败：{e}")))?;
    let len = file
        .metadata()
        .await
        .map_err(|e| AppError::Storage(format!("检查临时下载文件失败：{e}")))?
        .len();
    if len == 0 || len >= total_bytes {
        file.set_len(0)
            .await
            .map_err(|e| AppError::Storage(format!("重置临时下载文件失败：{e}")))?;
        file.seek(SeekFrom::Start(0))
            .await
            .map_err(|e| AppError::Storage(format!("定位临时下载文件失败：{e}")))?;
        return Ok((file, 0, blake3::Hasher::new()));
    }
    let mut hasher = blake3::Hasher::new();
    let mut buf = vec![0u8; STREAM_CHUNK_BYTES];
    let mut pos = 0u64;
    while pos < len {
        let n = file
            .read(&mut buf)
            .await
            .map_err(|e| AppError::Storage(format!("校验已有下载分块失败：{e}")))?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        pos += n as u64;
    }
    file.seek(SeekFrom::Start(pos))
        .await
        .map_err(|e| AppError::Storage(format!("定位续传末尾失败：{e}")))?;
    Ok((file, pos, hasher))
}

fn compute_throughput_bps(delta_bytes: u64, started: Instant) -> u64 {
    let secs = started.elapsed().as_secs_f64();
    if secs <= 0.005 {
        0
    } else {
        (delta_bytes as f64 / secs) as u64
    }
}
