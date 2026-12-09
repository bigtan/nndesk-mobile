//! Plane 0 控制面异步应答协调器（`ControlRpcHub`）与远端应用「快速启动」V1/V2 查询、拉起核心实现：
//! - 统一在活跃会话控制泵与免视频轻量连接保活泵中无竞争分发 `PeerCapabilitiesExt`、`InstalledAppsList`、
//!   `AppsCatalogV2`、`DiagProbeResponse` 与 `SystemControlAck(LaunchApp)`；
//! - `list_remote_apps_v2` 优先请求 `ListAppsCatalogV2`，遇旧版被控端或超时自动平滑降级为 `ListInstalledApps`。
//!
//! @author kongweiguang

use std::{
    collections::{HashMap, VecDeque},
    sync::Mutex,
    time::Duration,
};

use nndesk_application::ports::transport::PeerTransport;
use nndesk_domain::PeerNetEnvSnapshot;
use nndesk_protocol::{
    AppCatalogEntryV2, ControlMessage, FEAT_APPS_CATALOG_V2, InstalledAppDescriptor,
    PeerCapabilitiesExtInfo,
};
use tokio::sync::{Notify, oneshot};

use crate::{error::MobileError, types::MobileRemoteAppItem};

type AppsWaiterTx = oneshot::Sender<Result<Vec<InstalledAppDescriptor>, String>>;
type AppsV2WaiterTx = oneshot::Sender<Result<Vec<AppCatalogEntryV2>, String>>;
type LaunchWaiterTx = oneshot::Sender<Result<(), String>>;

/// 单次 `DiagProbeResponse` 唤醒载荷（省去大数组二次克隆，仅携带环境快照与下行回显字节数）。
#[derive(Clone, Debug)]
pub struct DiagProbeReply {
    pub probe_id: u64,
    pub client_send_us: u64,
    pub host_env: PeerNetEnvSnapshot,
    pub downlink_bytes: usize,
}

/// 附着于单条 `PeerTransport`（活跃远控会话或轻量工具连接）的控制面 RPC 应答分发器。
#[derive(Default)]
pub struct ControlRpcHub {
    peer_ext: Mutex<Option<PeerCapabilitiesExtInfo>>,
    peer_ext_notify: Notify,
    cached_apps: Mutex<Option<Vec<InstalledAppDescriptor>>>,
    cached_apps_v2: Mutex<Option<Vec<AppCatalogEntryV2>>>,
    apps_waiters: Mutex<Vec<AppsWaiterTx>>,
    apps_v2_waiters: Mutex<Vec<AppsV2WaiterTx>>,
    launch_waiters: Mutex<VecDeque<LaunchWaiterTx>>,
    diag_waiters: Mutex<HashMap<u64, oneshot::Sender<Result<DiagProbeReply, String>>>>,
}

impl ControlRpcHub {
    /// 创建空的控制面应答分发中心。
    pub fn new() -> Self {
        Self::default()
    }

    /// 记录被控端上报的 `PeerCapabilitiesExt` 并立即唤醒等待扩展能力握手的协程。
    pub fn on_peer_capabilities_ext(&self, ext: PeerCapabilitiesExtInfo) {
        *self.peer_ext.lock().unwrap_or_else(|p| p.into_inner()) = Some(ext);
        self.peer_ext_notify.notify_waiters();
    }

    /// 读取被控端已上报的 `PeerCapabilitiesExt`（未上报的旧版对端返回 `None`）。
    pub fn remote_capabilities_ext(&self) -> Option<PeerCapabilitiesExtInfo> {
        self.peer_ext
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone()
    }

    /// 在刚完成 `NegotiateStream` 的短暂窗口内有界等待对端 `PeerCapabilitiesExt` 到达。
    pub async fn wait_peer_capabilities_ext(
        &self,
        max_wait: Duration,
    ) -> Option<PeerCapabilitiesExtInfo> {
        if let Some(existing) = self.remote_capabilities_ext() {
            return Some(existing);
        }
        let notified = self.peer_ext_notify.notified();
        if let Some(existing) = self.remote_capabilities_ext() {
            return Some(existing);
        }
        let _ = tokio::time::timeout(max_wait, notified).await;
        self.remote_capabilities_ext()
    }

    /// 注册一个等待 `ControlMessage::InstalledAppsList` 的一次性接收端。
    pub fn register_apps_waiter(
        &self,
    ) -> oneshot::Receiver<Result<Vec<InstalledAppDescriptor>, String>> {
        let (tx, rx) = oneshot::channel();
        self.apps_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .push(tx);
        rx
    }

    /// 注册一个等待 `ControlMessage::AppsCatalogV2` 的一次性接收端。
    pub fn register_apps_v2_waiter(
        &self,
    ) -> oneshot::Receiver<Result<Vec<AppCatalogEntryV2>, String>> {
        let (tx, rx) = oneshot::channel();
        self.apps_v2_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .push(tx);
        rx
    }

    /// 注册一个等待指定 `probe_id` 的 `DiagProbeResponse` 接收端。
    pub fn register_diag_probe_waiter(
        &self,
        probe_id: u64,
    ) -> oneshot::Receiver<Result<DiagProbeReply, String>> {
        let (tx, rx) = oneshot::channel();
        self.diag_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .insert(probe_id, tx);
        rx
    }

    /// 注册一个等待 `SystemControlAck(LaunchApp)` 的一次性接收端。
    pub fn register_launch_waiter(&self) -> oneshot::Receiver<Result<(), String>> {
        let (tx, rx) = oneshot::channel();
        self.launch_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .push_back(tx);
        rx
    }

    /// 读取最近一次缓存的 V1 已安装应用列表。
    pub fn cached_apps(&self) -> Option<Vec<InstalledAppDescriptor>> {
        self.cached_apps
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone()
    }

    /// 读取最近一次缓存的 V2 增强应用目录。
    pub fn cached_apps_v2(&self) -> Option<Vec<AppCatalogEntryV2>> {
        self.cached_apps_v2
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone()
    }

    /// 由控制面接收泵在收到 `ControlMessage::InstalledAppsList` 时回调分发。
    pub fn on_installed_apps(&self, apps: Vec<InstalledAppDescriptor>) {
        *self.cached_apps.lock().unwrap_or_else(|p| p.into_inner()) = Some(apps.clone());
        let waiters: Vec<AppsWaiterTx> = self
            .apps_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .drain(..)
            .collect();
        for tx in waiters {
            let _ = tx.send(Ok(apps.clone()));
        }
    }

    /// 由控制面接收泵在收到 `ControlMessage::AppsCatalogV2` 时回调分发。
    pub fn on_apps_catalog_v2(&self, apps: Vec<AppCatalogEntryV2>) {
        *self
            .cached_apps_v2
            .lock()
            .unwrap_or_else(|p| p.into_inner()) = Some(apps.clone());
        let waiters: Vec<AppsV2WaiterTx> = self
            .apps_v2_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .drain(..)
            .collect();
        for tx in waiters {
            let _ = tx.send(Ok(apps.clone()));
        }
    }

    /// 由控制面接收泵在收到 `ControlMessage::DiagProbeResponse` 时按 `probe_id` 精确唤醒。
    pub fn on_diag_probe_response(
        &self,
        probe_id: u64,
        client_send_us: u64,
        host_env: PeerNetEnvSnapshot,
        downlink_bytes: usize,
    ) {
        if let Some(tx) = self
            .diag_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .remove(&probe_id)
        {
            let _ = tx.send(Ok(DiagProbeReply {
                probe_id,
                client_send_us,
                host_env,
                downlink_bytes,
            }));
        }
    }

    /// 由控制面接收泵在收到 `SystemControlAck { action: LaunchApp, .. }` 时回调分发。
    pub fn on_launch_app_ack(&self, accepted: bool, detail: Option<String>) {
        let outcome = if accepted {
            Ok(())
        } else {
            Err(detail.unwrap_or_else(|| "被控端拒绝启动该远端应用".to_owned()))
        };
        let mut queue = self
            .launch_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        while let Some(tx) = queue.pop_front() {
            if !tx.is_closed() {
                let _ = tx.send(outcome);
                break;
            }
        }
    }

    /// 当底层连接断开时立即唤醒全部挂起等待者，防止无意义卡等超时。
    pub fn fail_all(&self, reason: &str) {
        for tx in self
            .apps_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .drain(..)
        {
            let _ = tx.send(Err(reason.to_owned()));
        }
        for tx in self
            .apps_v2_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .drain(..)
        {
            let _ = tx.send(Err(reason.to_owned()));
        }
        for tx in self
            .launch_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .drain(..)
        {
            let _ = tx.send(Err(reason.to_owned()));
        }
        for (_, tx) in self
            .diag_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .drain()
        {
            let _ = tx.send(Err(reason.to_owned()));
        }
    }
}

/// 在给定传输连接与应答中心上执行 `ListInstalledApps` 请求-响应往返（6s 超时）。
pub async fn query_remote_apps_over_transport(
    transport: &dyn PeerTransport,
    rpc_hub: &ControlRpcHub,
) -> Result<Vec<MobileRemoteAppItem>, MobileError> {
    let waiter = rpc_hub.register_apps_waiter();
    transport
        .send_control(&ControlMessage::ListInstalledApps)
        .await?;
    match tokio::time::timeout(Duration::from_secs(6), waiter).await {
        Ok(Ok(Ok(apps))) => Ok(normalize_remote_app_items(apps)),
        Ok(Ok(Err(reason))) => Err(MobileError::network(reason)),
        _ => {
            if let Some(cached) = rpc_hub.cached_apps() {
                Ok(normalize_remote_app_items(cached))
            } else {
                Err(MobileError::Timeout {
                    reason: "等待远端电脑返回已安装应用列表超时".to_owned(),
                })
            }
        }
    }
}

/// 优先请求 `ListAppsCatalogV2` 获取含英文名、运行态与窗口标题的增强目录；对旧版被控端平滑降级 `ListInstalledApps`。
pub async fn query_remote_apps_v2_over_transport(
    transport: &dyn PeerTransport,
    rpc_hub: &ControlRpcHub,
) -> Result<Vec<MobileRemoteAppItem>, MobileError> {
    let maybe_ext = rpc_hub
        .wait_peer_capabilities_ext(Duration::from_millis(80))
        .await;
    if let Some(ext) = &maybe_ext
        && !ext.supports(FEAT_APPS_CATALOG_V2)
    {
        return query_remote_apps_over_transport(transport, rpc_hub).await;
    }

    let v2_timeout = if maybe_ext.is_some() {
        Duration::from_secs(5)
    } else {
        Duration::from_millis(1_200)
    };
    let waiter = rpc_hub.register_apps_v2_waiter();
    if transport
        .send_control(&ControlMessage::ListAppsCatalogV2)
        .await
        .is_ok()
    {
        match tokio::time::timeout(v2_timeout, waiter).await {
            Ok(Ok(Ok(v2_apps))) => return Ok(normalize_remote_app_items_v2(v2_apps)),
            _ => {
                if let Some(cached_v2) = rpc_hub.cached_apps_v2() {
                    return Ok(normalize_remote_app_items_v2(cached_v2));
                }
            }
        }
    }
    query_remote_apps_over_transport(transport, rpc_hub).await
}

/// 在给定传输连接与应答中心上发送 `LaunchRemoteApp` 并核验即时回执。
pub(crate) async fn launch_remote_app_over_transport(
    transport: &dyn PeerTransport,
    rpc_hub: &ControlRpcHub,
    app: MobileRemoteAppItem,
) -> Result<(), MobileError> {
    let clean_path = app.executable_path.trim().to_owned();
    if clean_path.is_empty() {
        return Err(MobileError::invalid_arg("远端应用可执行路径不能为空"));
    }
    let clean_name = {
        let trimmed = app.name.trim();
        if !trimmed.is_empty() {
            trimmed.to_owned()
        } else {
            clean_path
                .rsplit(['/', '\\'])
                .next()
                .filter(|s| !s.is_empty())
                .unwrap_or("RemoteApp")
                .to_owned()
        }
    };
    let clean_args: Vec<String> = app
        .args
        .into_iter()
        .map(|a| a.trim().to_owned())
        .filter(|a| !a.is_empty())
        .collect();

    let waiter = rpc_hub.register_launch_waiter();
    transport
        .send_control(&ControlMessage::LaunchRemoteApp {
            name: clean_name,
            executable_path: clean_path,
            args: clean_args,
        })
        .await?;

    match tokio::time::timeout(Duration::from_millis(800), waiter).await {
        Ok(Ok(Ok(()))) => Ok(()),
        Ok(Ok(Err(detail))) => Err(MobileError::PermissionDenied { reason: detail }),
        Ok(Err(_)) => Err(MobileError::network("远端连接在等待启动回执时已断开")),
        // 可靠控制流已完成写入，被控端若为慢启动进程未在 800ms 内回执视为已成功投递
        Err(_) => Ok(()),
    }
}

fn normalize_remote_app_items(apps: Vec<InstalledAppDescriptor>) -> Vec<MobileRemoteAppItem> {
    apps.into_iter()
        .filter(|item| !item.executable_path.trim().is_empty())
        .map(MobileRemoteAppItem::from)
        .collect()
}

fn normalize_remote_app_items_v2(apps: Vec<AppCatalogEntryV2>) -> Vec<MobileRemoteAppItem> {
    let mut items: Vec<MobileRemoteAppItem> = apps
        .into_iter()
        .filter(|item| !item.executable_path.trim().is_empty())
        .map(MobileRemoteAppItem::from)
        .collect();
    items.sort_by_key(|a| std::cmp::Reverse(a.is_running));
    items
}
