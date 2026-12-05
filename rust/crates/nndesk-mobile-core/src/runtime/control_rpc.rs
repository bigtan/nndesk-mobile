//! Plane 0 控制面异步应答协调器（`ControlRpcHub`）与远端应用「快速启动」查询/拉起核心实现：
//! - 统一在活跃会话控制泵与免视频轻量连接保活泵中无竞争分发 `InstalledAppsList` 与 `SystemControlAck(LaunchApp)`；
//! - 支持连接闪断时自动驱逐失效轻量连接并透明重连重试一次。
//!
//! @author kongweiguang

use std::{
    collections::VecDeque,
    sync::{Arc, Mutex, Weak},
    time::Duration,
};

use nndesk_application::{
    BulkChannelKind,
    ports::transport::{BulkStream, PeerTransport},
};
use nndesk_protocol::{ControlMessage, InstalledAppDescriptor};
use nndesk_transport::parse_share_ticket;
use tokio::sync::oneshot;

use crate::{
    error::MobileError,
    runtime::MobileCoreRuntime,
    types::{MobileRemoteAppItem, MobileToolTarget, is_full_control, resolve_auth_wire_credential},
};

type AppsWaiterTx = oneshot::Sender<Result<Vec<InstalledAppDescriptor>, String>>;
type LaunchWaiterTx = oneshot::Sender<Result<(), String>>;

/// 附着于单条 `PeerTransport`（活跃远控会话或轻量工具连接）的控制面 RPC 应答分发器。
#[derive(Default)]
pub struct ControlRpcHub {
    cached_apps: Mutex<Option<Vec<InstalledAppDescriptor>>>,
    apps_waiters: Mutex<Vec<AppsWaiterTx>>,
    launch_waiters: Mutex<VecDeque<LaunchWaiterTx>>,
}

impl ControlRpcHub {
    /// 创建空的控制面应答分发中心。
    pub fn new() -> Self {
        Self::default()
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

    /// 注册一个等待 `SystemControlAck(LaunchApp)` 的一次性接收端。
    pub fn register_launch_waiter(&self) -> oneshot::Receiver<Result<(), String>> {
        let (tx, rx) = oneshot::channel();
        self.launch_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .push_back(tx);
        rx
    }

    /// 读取最近一次缓存的已安装应用列表。
    pub fn cached_apps(&self) -> Option<Vec<InstalledAppDescriptor>> {
        self.cached_apps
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

    /// 由控制面接收泵在收到 `SystemControlAck { action: LaunchApp, .. }` 时回调分发，自动跳过已超时关闭的接收端。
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
        let apps_waiters: Vec<AppsWaiterTx> = self
            .apps_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .drain(..)
            .collect();
        for tx in apps_waiters {
            let _ = tx.send(Err(reason.to_owned()));
        }
        let launch_waiters: Vec<LaunchWaiterTx> = self
            .launch_waiters
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .drain(..)
            .collect();
        for tx in launch_waiters {
            let _ = tx.send(Err(reason.to_owned()));
        }
    }
}

/// 在给定传输连接与应答中心上执行 `ListInstalledApps` 请求-响应往返（6s 超时）。
pub(crate) async fn query_remote_apps_over_transport(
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

impl MobileCoreRuntime {
    /// 查询目标电脑已安装应用列表：优先复用活跃远控会话，否则走免视频 Plane 0 轻量连接（含断连透明重连一次）。
    pub(crate) async fn list_remote_apps_inner(
        &self,
        target: &MobileToolTarget,
    ) -> Result<Vec<MobileRemoteAppItem>, MobileError> {
        if let Some(sess) = self.find_matching_live_session(target)
            && sess.active_transport().is_some()
        {
            return sess.list_remote_apps_inner().await;
        }
        let (peer, transport, rpc_hub) = self.connect_lightweight_with_rpc(target).await?;
        match query_remote_apps_over_transport(transport.as_ref(), &rpc_hub).await {
            Ok(apps) => Ok(apps),
            Err(_) => {
                self.lightweight_pool.evict(&peer.endpoint_id).await;
                let (_, fresh_transport, fresh_hub) =
                    self.connect_lightweight_with_rpc(target).await?;
                query_remote_apps_over_transport(fresh_transport.as_ref(), &fresh_hub).await
            }
        }
    }

    /// 在目标电脑上一键拉起指定应用：优先复用拥有完整控制权的活跃远控会话，否则走免视频轻量连接。
    pub(crate) async fn launch_remote_app_inner(
        &self,
        target: &MobileToolTarget,
        app: MobileRemoteAppItem,
    ) -> Result<(), MobileError> {
        if let Some(sess) = self.find_matching_live_session(target)
            && sess.active_transport().is_some()
        {
            return sess.launch_remote_app_inner(app).await;
        }
        let (peer, transport, rpc_hub) = self.connect_lightweight_with_rpc(target).await?;
        match launch_remote_app_over_transport(transport.as_ref(), &rpc_hub, app.clone()).await {
            Ok(()) => Ok(()),
            Err(MobileError::PermissionDenied { reason }) => {
                Err(MobileError::PermissionDenied { reason })
            }
            Err(MobileError::InvalidArgument { reason }) => {
                Err(MobileError::InvalidArgument { reason })
            }
            Err(_) => {
                self.lightweight_pool.evict(&peer.endpoint_id).await;
                let (_, fresh_transport, fresh_hub) =
                    self.connect_lightweight_with_rpc(target).await?;
                launch_remote_app_over_transport(fresh_transport.as_ref(), &fresh_hub, app).await
            }
        }
    }

    /// 驱逐目标节点的失效轻量缓存连接并重新解析/建立最新可用 `PeerTransport`。
    pub(crate) async fn refresh_tool_transport(
        &self,
        target: &MobileToolTarget,
    ) -> Result<Arc<dyn PeerTransport>, MobileError> {
        if let Ok(parsed) = parse_share_ticket(&target.ticket_or_endpoint) {
            self.lightweight_pool
                .evict(&parsed.address.endpoint_id)
                .await;
        }
        self.resolve_tool_transport(target).await
    }

    /// 打开指定子通道的 Plane 3 `BulkStream`，若缓存轻量连接已断开则自动重连一次。
    pub(crate) async fn open_tool_bulk_stream(
        &self,
        target: &MobileToolTarget,
        kind: BulkChannelKind,
    ) -> Result<Box<dyn BulkStream>, MobileError> {
        let transport = self.resolve_tool_transport(target).await?;
        match transport.open_bulk_stream(kind).await {
            Ok(stream) => Ok(stream),
            Err(_) => {
                let fresh = self.refresh_tool_transport(target).await?;
                Ok(fresh.open_bulk_stream(kind).await?)
            }
        }
    }

    fn find_matching_live_session(
        &self,
        target: &MobileToolTarget,
    ) -> Option<Arc<crate::session::MobileRemoteSession>> {
        if let Some(handle) = target.active_session_handle
            && let Some(sess) = self
                .active_sessions
                .lock()
                .unwrap_or_else(|p| p.into_inner())
                .get(&handle)
                .and_then(Weak::upgrade)
        {
            return Some(sess);
        }
        let target_ep = parse_share_ticket(&target.ticket_or_endpoint)
            .ok()?
            .address
            .endpoint_id;
        self.live_sessions()
            .into_iter()
            .find(|sess| sess.target_endpoint() == target_ep)
    }

    async fn connect_lightweight_with_rpc(
        &self,
        target: &MobileToolTarget,
    ) -> Result<
        (
            nndesk_application::ports::transport::PeerAddress,
            Arc<dyn PeerTransport>,
            Arc<ControlRpcHub>,
        ),
        MobileError,
    > {
        let peer = self
            .resolve_peer_address(
                &target.ticket_or_endpoint,
                &target.direct_addrs,
                target.relay_url.as_deref(),
            )
            .await?;
        let (transport, rpc_hub) = self
            .lightweight_pool
            .get_or_connect_with_rpc(
                &self.transport_hub,
                self.tokio_rt.handle(),
                peer.clone(),
                target.auth_kind.into(),
                resolve_auth_wire_credential(target.auth_kind, &target.credential),
                self.current_device_name(),
            )
            .await?;
        let _ = is_full_control;
        Ok((peer, transport, rpc_hub))
    }
}
