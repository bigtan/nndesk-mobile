//! 移动端双向文件浏览与传输任务队列客户端（`MobileFileTransferClient`）：
//! 暴露给 `@android-tools` 的远端目录导航、新建文件夹与流式任务入队/取消/重试 UniFFI 接口。
//!
//! @author kongweiguang

use std::{
    collections::BTreeMap,
    path::PathBuf,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
};

use chrono::Utc;
use nndesk_domain::{TransferDirection, TransferState, TransferTask, TransferTaskSpec};
use nndesk_protocol::FileBrowserFrame;

use crate::{
    error::MobileError,
    runtime::MobileCoreRuntime,
    tools::transfer_engine::{execute_browser_rpc, join_remote_file_path, parse_dir_listing_frame},
    types::{
        MobileFsDirectoryListing, MobileToolTarget, MobileTransferItem, MobileTransferListener,
    },
};

#[derive(Clone)]
pub(crate) struct TrackedTransferEntry {
    pub(crate) task: TransferTask,
    pub(crate) bytes_per_sec: u64,
    pub(crate) cancel_flag: Arc<AtomicBool>,
    pub(crate) retry_spec: RetryTransferSpec,
}

#[derive(Clone)]
pub(crate) enum RetryTransferSpec {
    Upload {
        local_file_path: String,
        display_file_name: Option<String>,
        remote_dir_path: String,
    },
    Download {
        remote_file_path: String,
        local_dest_path: String,
    },
}

/// 移动端流式双向文件浏览与传输客户端对象（UniFFI 导出）。
#[derive(uniffi::Object)]
pub struct MobileFileTransferClient {
    pub(crate) runtime: Arc<MobileCoreRuntime>,
    pub(crate) target: MobileToolTarget,
    pub(crate) listener: Arc<dyn MobileTransferListener>,
    pub(crate) entries: Arc<Mutex<BTreeMap<String, TrackedTransferEntry>>>,
    pub(crate) closed: AtomicBool,
}

impl MobileFileTransferClient {
    pub(crate) fn new_instance(
        runtime: Arc<MobileCoreRuntime>,
        target: MobileToolTarget,
        listener: Arc<dyn MobileTransferListener>,
    ) -> Self {
        Self {
            runtime,
            target,
            listener,
            entries: Arc::new(Mutex::new(BTreeMap::new())),
            closed: AtomicBool::new(false),
        }
    }
}

impl Drop for MobileFileTransferClient {
    fn drop(&mut self) {
        self.cancel_all_inflight();
    }
}

#[uniffi::export]
impl MobileFileTransferClient {
    /// 列出远端电脑“此电脑”盘符与桌面/文档/下载快捷根目录。
    pub async fn list_remote_roots(
        self: Arc<Self>,
    ) -> Result<MobileFsDirectoryListing, MobileError> {
        let c = Arc::clone(&self);
        self.runtime
            .spawn_on_tokio(async move {
                let transport = c.runtime.resolve_tool_transport(&c.target).await?;
                let frame =
                    execute_browser_rpc(transport.as_ref(), FileBrowserFrame::ListRoots).await?;
                parse_dir_listing_frame(frame)
            })
            .await
    }

    /// 列出远端指定目录的直接子项（文件夹优先排序，空串等价于 `list_remote_roots`）。
    pub async fn list_remote_dir(
        self: Arc<Self>,
        path: String,
    ) -> Result<MobileFsDirectoryListing, MobileError> {
        if path.trim().is_empty() {
            return self.list_remote_roots().await;
        }
        let c = Arc::clone(&self);
        self.runtime
            .spawn_on_tokio(async move {
                let transport = c.runtime.resolve_tool_transport(&c.target).await?;
                let frame = execute_browser_rpc(
                    transport.as_ref(),
                    FileBrowserFrame::ListDir {
                        path: path.trim().to_owned(),
                    },
                )
                .await?;
                parse_dir_listing_frame(frame)
            })
            .await
    }

    /// 在远端指定父目录下创建新文件夹并返回新文件夹完整路径。
    pub async fn create_remote_dir(
        self: Arc<Self>,
        parent_path: String,
        name: String,
    ) -> Result<String, MobileError> {
        let clean_parent = parent_path.trim().to_owned();
        let clean_name = validate_folder_name(&name)?;
        if clean_parent.is_empty() {
            return Err(MobileError::invalid_arg(
                "请先进入具体磁盘或文件夹后再新建目录",
            ));
        }
        let c = Arc::clone(&self);
        self.runtime
            .spawn_on_tokio(async move {
                let transport = c.runtime.resolve_tool_transport(&c.target).await?;
                let reply = execute_browser_rpc(
                    transport.as_ref(),
                    FileBrowserFrame::CreateDir {
                        parent_path: clean_parent,
                        name: clean_name,
                    },
                )
                .await?;
                match reply {
                    FileBrowserFrame::OpResult { ok: true, path, .. } => Ok(path),
                    FileBrowserFrame::OpResult {
                        ok: false, error, ..
                    } => Err(MobileError::Storage {
                        reason: error.unwrap_or_else(|| "远端新建文件夹失败".to_owned()),
                    }),
                    other => Err(MobileError::Protocol {
                        reason: format!("新建目录返回意外帧：{other:?}"),
                    }),
                }
            })
            .await
    }

    /// 将手机本地文件加入流式上传队列，立即返回 `transfer_id` 并在后台分块传输与校验 BLAKE3。
    pub async fn enqueue_upload(
        self: Arc<Self>,
        local_file_path: String,
        display_file_name: Option<String>,
        remote_dir_path: String,
    ) -> Result<String, MobileError> {
        let path_buf = PathBuf::from(local_file_path.trim());
        let meta = std::fs::metadata(&path_buf)
            .map_err(|err| MobileError::storage(format!("无法访问待上传文件：{err}")))?;
        let file_name = display_file_name
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .or_else(|| {
                path_buf
                    .file_name()
                    .map(|n| n.to_string_lossy().into_owned())
            })
            .ok_or_else(|| MobileError::invalid_arg("无法解析上传文件名"))?;

        let remote_full = join_remote_file_path(&remote_dir_path, &file_name);
        let task = TransferTask::new(
            TransferTaskSpec {
                direction: TransferDirection::Upload,
                file_name: file_name.clone(),
                local_path: local_file_path.trim().to_owned(),
                remote_path: remote_full.clone(),
                total_bytes: meta.len(),
                chunk_size: 64 * 1024,
                expected_blake3: None,
            },
            Utc::now(),
        )?;
        let tid = task.id;
        let tid_str = tid.to_string();
        let cancel_flag = Arc::new(AtomicBool::new(false));

        self.insert_tracked_entry(
            tid_str.clone(),
            TrackedTransferEntry {
                task,
                bytes_per_sec: 0,
                cancel_flag: Arc::clone(&cancel_flag),
                retry_spec: RetryTransferSpec::Upload {
                    local_file_path: local_file_path.trim().to_owned(),
                    display_file_name,
                    remote_dir_path,
                },
            },
        );

        let client = Arc::clone(&self);
        let key = tid_str.clone();
        self.runtime.tokio_rt.spawn(async move {
            client
                .drive_upload_worker(key, tid, path_buf, file_name, remote_full, cancel_flag)
                .await;
        });

        Ok(tid_str)
    }

    /// 将远端文件加入流式下载队列，立即返回 `transfer_id` 并在后台分块写入与校验 BLAKE3。
    pub async fn enqueue_download(
        self: Arc<Self>,
        remote_file_path: String,
        local_dest_path: String,
    ) -> Result<String, MobileError> {
        let clean_remote = remote_file_path.trim().to_owned();
        let clean_local = local_dest_path.trim().to_owned();
        if clean_remote.is_empty() || clean_local.is_empty() {
            return Err(MobileError::invalid_arg("远端路径与本地保存路径均不能为空"));
        }
        let guess_name = clean_remote
            .rsplit(['/', '\\'])
            .next()
            .filter(|s| !s.is_empty())
            .unwrap_or("download.bin")
            .to_owned();

        let task = TransferTask::new(
            TransferTaskSpec {
                direction: TransferDirection::Download,
                file_name: guess_name,
                local_path: clean_local.clone(),
                remote_path: clean_remote.clone(),
                total_bytes: 0,
                chunk_size: 64 * 1024,
                expected_blake3: None,
            },
            Utc::now(),
        )?;
        let tid = task.id;
        let tid_str = tid.to_string();
        let cancel_flag = Arc::new(AtomicBool::new(false));

        self.insert_tracked_entry(
            tid_str.clone(),
            TrackedTransferEntry {
                task,
                bytes_per_sec: 0,
                cancel_flag: Arc::clone(&cancel_flag),
                retry_spec: RetryTransferSpec::Download {
                    remote_file_path: clean_remote.clone(),
                    local_dest_path: clean_local.clone(),
                },
            },
        );

        let client = Arc::clone(&self);
        let key = tid_str.clone();
        self.runtime.tokio_rt.spawn(async move {
            client
                .drive_download_worker(
                    key,
                    tid,
                    clean_remote,
                    PathBuf::from(clean_local),
                    cancel_flag,
                )
                .await;
        });

        Ok(tid_str)
    }

    /// 取消进行中或排队中的传输任务。
    pub fn cancel_transfer(&self, transfer_id: String) {
        let mut updated = false;
        {
            let mut guard = self.entries.lock().unwrap_or_else(|p| p.into_inner());
            if let Some(entry) = guard.get_mut(transfer_id.trim()) {
                entry.cancel_flag.store(true, Ordering::Release);
                if entry
                    .task
                    .transition_to(TransferState::Cancelled, Utc::now())
                    .is_ok()
                {
                    entry.bytes_per_sec = 0;
                    updated = true;
                }
            }
        }
        if updated {
            self.notify_queue_changed();
        }
    }

    /// 一键重试已失败或已取消的传输任务，返回新任务 `transfer_id`。
    pub async fn retry_transfer(
        self: Arc<Self>,
        transfer_id: String,
    ) -> Result<String, MobileError> {
        let spec = {
            let mut guard = self.entries.lock().unwrap_or_else(|p| p.into_inner());
            let existing = guard
                .get(transfer_id.trim())
                .ok_or_else(|| MobileError::NotFound {
                    reason: format!("未找到传输任务 {transfer_id}"),
                })?
                .clone();
            if !matches!(
                existing.task.state,
                TransferState::Failed | TransferState::Cancelled
            ) {
                return Err(MobileError::Conflict {
                    reason: "仅失败或已取消的任务支持重试".to_owned(),
                });
            }
            guard.remove(transfer_id.trim());
            existing.retry_spec
        };
        match spec {
            RetryTransferSpec::Upload {
                local_file_path,
                display_file_name,
                remote_dir_path,
            } => {
                self.enqueue_upload(local_file_path, display_file_name, remote_dir_path)
                    .await
            }
            RetryTransferSpec::Download {
                remote_file_path,
                local_dest_path,
            } => {
                self.enqueue_download(remote_file_path, local_dest_path)
                    .await
            }
        }
    }

    /// 清空全部已完成或已取消的历史任务记录。
    pub fn clear_completed_transfers(&self) {
        {
            let mut guard = self.entries.lock().unwrap_or_else(|p| p.into_inner());
            guard.retain(|_, entry| {
                !matches!(
                    entry.task.state,
                    TransferState::Completed | TransferState::Cancelled
                )
            });
        }
        self.notify_queue_changed();
    }

    /// 读取当前传输队列快照（按创建时间倒序）。
    pub fn list_transfers(&self) -> Vec<MobileTransferItem> {
        self.collect_transfer_items()
    }

    /// 关闭文件传输客户端并中止进行中任务。
    pub async fn close_client(self: Arc<Self>) {
        self.closed.store(true, Ordering::Release);
        self.cancel_all_inflight();
    }
}

fn validate_folder_name(raw: &str) -> Result<String, MobileError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed == "." || trimmed == ".." || trimmed.len() > 255 {
        return Err(MobileError::invalid_arg("文件夹名称无效"));
    }
    if trimmed.chars().any(|c| {
        c.is_control() || matches!(c, '/' | '\\' | ':' | '<' | '>' | '"' | '|' | '?' | '*')
    }) {
        return Err(MobileError::invalid_arg("文件夹名称包含非法字符"));
    }
    Ok(trimmed.to_owned())
}
