//! `MobileFileTransferClient` 后台上传/下载工作协程、队列排序快照与状态回调辅助。
//!
//! @author kongweiguang

use std::{
    cmp::Reverse,
    path::PathBuf,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};

use chrono::Utc;
use nndesk_application::{AppError, BulkChannelKind};
use nndesk_domain::{TransferId, TransferState, TransferTask};

use crate::{
    error::MobileError,
    runtime::MobileCoreRuntime,
    tools::{
        file_transfer_client::{MobileFileTransferClient, TrackedTransferEntry},
        transfer_engine::{run_streaming_download, run_streaming_upload},
    },
    types::{
        MobileToolTarget, MobileTransferDirection, MobileTransferItem, MobileTransferListener,
        MobileTransferState,
    },
};

impl MobileFileTransferClient {
    pub(crate) async fn open(
        runtime: Arc<MobileCoreRuntime>,
        target: MobileToolTarget,
        listener: Arc<dyn MobileTransferListener>,
    ) -> Result<Arc<Self>, MobileError> {
        let _ = runtime.resolve_tool_transport(&target).await?;
        Ok(Arc::new(Self::new_instance(runtime, target, listener)))
    }

    pub(crate) fn insert_tracked_entry(&self, key: String, entry: TrackedTransferEntry) {
        self.entries
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .insert(key, entry);
        self.notify_queue_changed();
    }

    pub(crate) fn cancel_all_inflight(&self) {
        let guard = self.entries.lock().unwrap_or_else(|p| p.into_inner());
        for entry in guard.values() {
            entry.cancel_flag.store(true, Ordering::Release);
        }
    }

    pub(crate) fn collect_transfer_items(&self) -> Vec<MobileTransferItem> {
        let guard = self.entries.lock().unwrap_or_else(|p| p.into_inner());
        let mut items: Vec<&TrackedTransferEntry> = guard.values().collect();
        items.sort_by_key(|a| Reverse(a.task.created_at));
        items
            .into_iter()
            .map(|entry| {
                let t = &entry.task;
                let blake3_hex = t
                    .verified_blake3
                    .or(t.expected_blake3)
                    .map(|digest| blake3::Hash::from_bytes(digest).to_hex().to_string());
                MobileTransferItem {
                    transfer_id: t.id.to_string(),
                    direction: MobileTransferDirection::from(t.direction),
                    file_name: t.file_name.clone(),
                    local_path: t.local_path.clone(),
                    remote_path: t.remote_path.clone(),
                    total_bytes: t.total_bytes.min(i64::MAX as u64) as i64,
                    transferred_bytes: t.transferred_bytes.min(i64::MAX as u64) as i64,
                    bytes_per_sec: entry.bytes_per_sec.min(i64::MAX as u64) as i64,
                    progress_ratio: t.progress_ratio(),
                    state: MobileTransferState::from(t.state),
                    blake3_hex,
                    blake3_verified: t.verified_blake3.is_some(),
                    error_message: t.error_message.clone(),
                }
            })
            .collect()
    }

    pub(crate) fn notify_queue_changed(&self) {
        self.listener
            .on_transfers_updated(self.collect_transfer_items());
    }

    pub(crate) async fn drive_upload_worker(
        &self,
        key: String,
        tid: TransferId,
        local_path: PathBuf,
        file_name: String,
        remote_full: String,
        cancel_flag: Arc<AtomicBool>,
    ) {
        let outcome = async {
            let transport = self
                .runtime
                .resolve_tool_transport(&self.target)
                .await
                .map_err(|e| AppError::Transport(e.to_string()))?;
            let stream = transport
                .open_bulk_stream(BulkChannelKind::FileTransfer)
                .await?;
            let res = run_streaming_upload(
                stream.as_ref(),
                tid,
                &local_path,
                file_name,
                remote_full,
                &cancel_flag,
                |updated, bps| self.record_task_step(&key, updated.clone(), bps),
            )
            .await;
            let _ = stream.close().await;
            res
        }
        .await;
        self.finalize_worker_outcome(&key, outcome);
    }

    pub(crate) async fn drive_download_worker(
        &self,
        key: String,
        tid: TransferId,
        remote_path: String,
        local_dest: PathBuf,
        cancel_flag: Arc<AtomicBool>,
    ) {
        let outcome = async {
            let transport = self
                .runtime
                .resolve_tool_transport(&self.target)
                .await
                .map_err(|e| AppError::Transport(e.to_string()))?;
            let stream = transport
                .open_bulk_stream(BulkChannelKind::FileTransfer)
                .await?;
            let res = run_streaming_download(
                stream.as_ref(),
                tid,
                &remote_path,
                &local_dest,
                &cancel_flag,
                |updated, bps| self.record_task_step(&key, updated.clone(), bps),
            )
            .await;
            let _ = stream.close().await;
            res
        }
        .await;
        self.finalize_worker_outcome(&key, outcome);
    }

    fn record_task_step(&self, key: &str, updated: TransferTask, bps: u64) {
        {
            let mut guard = self.entries.lock().unwrap_or_else(|p| p.into_inner());
            if let Some(entry) = guard.get_mut(key) {
                entry.task = updated;
                entry.bytes_per_sec = bps;
            }
        }
        self.notify_queue_changed();
    }

    fn finalize_worker_outcome(&self, key: &str, outcome: Result<TransferTask, AppError>) {
        {
            let mut guard = self.entries.lock().unwrap_or_else(|p| p.into_inner());
            if let Some(entry) = guard.get_mut(key) {
                entry.bytes_per_sec = 0;
                match outcome {
                    Ok(done_task) => entry.task = done_task,
                    Err(AppError::Cancelled(_)) => {
                        let _ = entry
                            .task
                            .transition_to(TransferState::Cancelled, Utc::now());
                    }
                    Err(err) => {
                        let _ = entry.task.mark_failed(err.to_string(), Utc::now());
                    }
                }
            }
        }
        self.notify_queue_changed();
    }
}
