//! 移动端可热重绑传输枢纽与免视频流 Plane 0+3 轻量连接池：
//! - 封装 `RwLock<Arc<IrohTransportEndpoint>>` 实现 `TransportEndpoint`，强制锁定 `accept_incoming = false`（纯主控永不开放被控入站）；
//! - 在 Android `ConnectivityManager` 检测到 Wi-Fi ↔ 5G 切换触发 `rebind_on_network_change` 时，
//!   以原 Ed25519 私钥原地重绑全新 UDP 端点并回收旧套接字（绕开 Android 11+ `RTM_GETLINK` Netlink 权限拦截）；
//! - 为首页秒开「远程终端」与「文件传输」按需建立并复用 `supported_codecs = []` 的轻量 QUIC 连接。
//!
//! @author kongweiguang

use std::{
    collections::HashMap,
    sync::{Arc, Mutex, RwLock},
    time::{Duration, Instant},
};

use nndesk_application::{
    AppError, ShutdownDeadline, ViewerConnectRequest,
    ports::transport::{PeerAddress, PeerTransport, RelayPolicy, TransportEndpoint},
    viewer::handshake::{execute_viewer_auth, execute_viewer_stream_negotiation},
};
use nndesk_domain::{AccessMode, DeviceOs, EndpointIdentity, StreamProfile};
use nndesk_protocol::{AuthMethod, CodecCapabilities, ControlMessage};
use nndesk_transport::{
    CustomRelayHint, EndpointConfig, IrohTransportEndpoint, LanDiscoveryConfig, MdnsLanDiscovery,
};
use tokio::sync::Mutex as AsyncMutex;
use tokio_util::sync::CancellationToken;

/// 移动端纯主控 `EndpointConfig` 统一构造器：无条件锁定 `accept_incoming = false`！
pub fn build_viewer_only_endpoint_config(
    secret_key: [u8; 32],
    relay_policy: RelayPolicy,
    custom_hint: CustomRelayHint,
) -> EndpointConfig {
    let mut cfg = EndpointConfig::default()
        .with_secret_key(secret_key)
        .with_relay_policy(relay_policy)
        .with_custom_relay_hint(custom_hint)
        .with_mdns(false)
        .with_online_timeout(Duration::from_millis(2_500))
        .with_strict_online_check(false);
    cfg.accept_incoming = false;
    cfg
}

/// 支持 Wi-Fi ↔ 5G 无缝热重绑与按需 mDNS 开关的移动端传输枢纽（实现 `TransportEndpoint`）。
pub struct MobileTransportHub {
    secret_key: [u8; 32],
    local_id: EndpointIdentity,
    active_endpoint: RwLock<Arc<IrohTransportEndpoint>>,
    rebind_lock: AsyncMutex<()>,
    lan_discovery: AsyncMutex<Option<Arc<MdnsLanDiscovery>>>,
}

impl MobileTransportHub {
    /// 以持久 Ed25519 节点私钥启动纯主控传输端点（默认关闭 mDNS，仅在页面请求时挂载）。
    pub async fn bind_initial(
        secret_key: [u8; 32],
        relay_policy: RelayPolicy,
        custom_hint: CustomRelayHint,
    ) -> Result<Arc<Self>, AppError> {
        let cfg = build_viewer_only_endpoint_config(secret_key, relay_policy, custom_hint);
        let endpoint = Arc::new(IrohTransportEndpoint::bind(cfg).await?);
        let local_id = endpoint.local_endpoint_id();
        Ok(Arc::new(Self {
            secret_key,
            local_id,
            active_endpoint: RwLock::new(endpoint),
            rebind_lock: AsyncMutex::new(()),
            lan_discovery: AsyncMutex::new(None),
        }))
    }

    /// 返回当前活跃的底层 `IrohTransportEndpoint` 引用。
    pub fn current_transport(&self) -> Arc<IrohTransportEndpoint> {
        self.active_endpoint
            .read()
            .unwrap_or_else(|p| p.into_inner())
            .clone()
    }

    /// 采样当前本机 `PeerAddress`（含直连 IP 与活跃中继 URL）。
    pub fn local_peer_address(&self) -> PeerAddress {
        self.current_transport()
            .local_peer_address()
            .unwrap_or_else(|_| PeerAddress::from_endpoint(self.local_id.clone()))
    }

    /// 返回可读中继连接诊断摘要。
    pub fn relay_summary(&self) -> String {
        let snap = self.current_transport().relay_connection_snapshot();
        match (snap.connected, snap.home_relay_url) {
            (true, Some(url)) => format!(
                "connected ({url}, pub_addrs={})",
                snap.observed_public_addrs
            ),
            (false, Some(url)) => format!("reconnecting ({url})"),
            _ => format!("direct/minimal (pub_addrs={})", snap.observed_public_addrs),
        }
    }

    /// 动态启用或释放被动局域网 mDNS 发现（`advertise = false`，绝不将手机广播为受控主机）。
    pub async fn set_lan_discovery_enabled(&self, enabled: bool) -> Result<(), AppError> {
        let mut guard = self.lan_discovery.lock().await;
        if enabled {
            if guard.is_none() {
                let current = self.current_transport();
                let mdns =
                    MdnsLanDiscovery::attach_to_transport(&current, LanDiscoveryConfig::default())
                        .await?;
                *guard = Some(mdns);
            }
        } else if let Some(existing) = guard.take() {
            drop(existing);
        }
        Ok(())
    }

    /// 读取当前局域网 mDNS 已发现的附近受控电脑列表（未开启 mDNS 时返回空列表）。
    pub async fn discovered_lan_peers(
        &self,
    ) -> Vec<nndesk_application::ports::transport::DiscoveredLanPeer> {
        let maybe_mdns = self.lan_discovery.lock().await.clone();
        match maybe_mdns {
            Some(mdns) => mdns.discovered_peers_at(Instant::now()),
            None => Vec::new(),
        }
    }

    /// 响应网络切换或中继策略变更：以完全相同的 `secret_key` 绑定新 UDP 套接字并热重挂 mDNS（若处于开启态）。
    pub async fn force_rebind(
        &self,
        relay_policy: RelayPolicy,
        custom_hint: CustomRelayHint,
    ) -> Result<(), AppError> {
        let _guard = self.rebind_lock.lock().await;
        let mut cfg = build_viewer_only_endpoint_config(self.secret_key, relay_policy, custom_hint);
        cfg.online_timeout = Duration::from_millis(1_500);
        let next = Arc::new(IrohTransportEndpoint::bind(cfg).await?);

        if let Some(mdns) = self.lan_discovery.lock().await.as_ref()
            && let Ok(raw_ep) = next.current_endpoint()
        {
            mdns.reattach_endpoint(raw_ep);
        }

        let prev = {
            let mut slot = self
                .active_endpoint
                .write()
                .unwrap_or_else(|p| p.into_inner());
            std::mem::replace(&mut *slot, next)
        };
        let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(2));
        let _ = prev.shutdown(deadline.as_instant()).await;
        Ok(())
    }
}

#[async_trait::async_trait]
impl TransportEndpoint for MobileTransportHub {
    fn local_endpoint_id(&self) -> EndpointIdentity {
        self.local_id.clone()
    }

    async fn apply_relay_policy(&self, policy: RelayPolicy) -> Result<(), AppError> {
        self.current_transport().apply_relay_policy(policy).await
    }

    async fn connect(
        &self,
        target: PeerAddress,
        deadline: Instant,
    ) -> Result<Box<dyn PeerTransport>, AppError> {
        self.current_transport().connect(target, deadline).await
    }

    async fn accept(&self) -> Result<Box<dyn PeerTransport>, AppError> {
        Err(AppError::PermissionDenied(
            "移动端纯主控节点严格禁用入站被控连接 (accept_incoming = false)".to_owned(),
        ))
    }

    async fn shutdown(&self, deadline: Instant) -> Result<(), AppError> {
        if let Some(mdns) = self.lan_discovery.lock().await.take() {
            drop(mdns);
        }
        self.current_transport().shutdown(deadline).await
    }
}

struct CachedLightweightConn {
    transport: Arc<dyn PeerTransport>,
    cancel: CancellationToken,
}

/// 免视频流 Plane 0+3 轻量连接池（供首页直开终端与文件传输共享复用）。
#[derive(Default)]
pub struct LightweightTransportPool {
    entries: Mutex<HashMap<EndpointIdentity, CachedLightweightConn>>,
}

impl LightweightTransportPool {
    /// 创建空的轻量连接池。
    pub fn new() -> Self {
        Self::default()
    }

    /// 获取或按需建立到目标主机的免视频流（`supported_codecs = []`）Plane 0+3 连接。
    pub async fn get_or_connect(
        &self,
        hub: &Arc<MobileTransportHub>,
        runtime_handle: &tokio::runtime::Handle,
        target: PeerAddress,
        auth_method: AuthMethod,
        credential: Vec<u8>,
        client_name: String,
    ) -> Result<Arc<dyn PeerTransport>, AppError> {
        if let Some(existing) = self
            .entries
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .get(&target.endpoint_id)
            .filter(|c| !c.cancel.is_cancelled())
            .map(|c| Arc::clone(&c.transport))
        {
            return Ok(existing);
        }

        let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(12));
        let conn = hub.connect(target.clone(), deadline.as_instant()).await?;
        let transport: Arc<dyn PeerTransport> = Arc::from(conn);

        let mut caps = CodecCapabilities::baseline();
        caps.supported_codecs.clear();
        caps.supports_yuv444 = false;
        caps.supports_hdr10 = false;
        caps.supports_opus_audio = true;
        caps.supports_true_opus = true;

        let mut profile = StreamProfile::balanced();
        profile.audio_enabled = false;
        profile.clipboard_sync = false;

        let req = ViewerConnectRequest {
            target: target.clone(),
            device_id: None,
            access_mode: AccessMode::FullControl,
            profile,
            auth_method,
            credential,
            capabilities: caps,
            client_name,
            // 严格传 DeviceOs::Unknown 保证与存量桌面端 postcard v3 100% 线缆兼容
            client_os: DeviceOs::Unknown,
        };

        if let Err(err) = execute_viewer_auth(&transport, &req, deadline).await {
            let _ = transport.close("auth failed", deadline.as_instant()).await;
            return Err(err);
        }
        if let Err(err) = execute_viewer_stream_negotiation(&transport, &req, deadline).await {
            let _ = transport
                .close("negotiation failed", deadline.as_instant())
                .await;
            return Err(err);
        }

        let cancel = CancellationToken::new();
        let keepalive_transport = Arc::clone(&transport);
        let keepalive_cancel = cancel.child_token();
        let ep_key = target.endpoint_id.clone();
        runtime_handle.spawn(async move {
            loop {
                tokio::select! {
                    _ = keepalive_cancel.cancelled() => break,
                    inbound = keepalive_transport.recv_control() => {
                        match inbound {
                            Ok(Some(ControlMessage::Ping { seq, client_ts_us })) => {
                                let _ = keepalive_transport.send_control(&ControlMessage::Pong {
                                    seq,
                                    client_ts_us,
                                    host_rx_us: client_ts_us,
                                }).await;
                            }
                            Ok(Some(ControlMessage::SessionClosing { .. })) | Ok(None) | Err(_) => {
                                keepalive_cancel.cancel();
                                break;
                            }
                            Ok(Some(_)) => {}
                        }
                    }
                }
            }
        });

        self.entries
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .insert(
                ep_key,
                CachedLightweightConn {
                    transport: Arc::clone(&transport),
                    cancel,
                },
            );

        Ok(transport)
    }

    /// 驱逐并关闭全部缓存的轻量连接（用于切网重绑或退出应用）。
    pub async fn clear_all(&self) {
        let drained: Vec<CachedLightweightConn> = {
            let mut guard = self.entries.lock().unwrap_or_else(|p| p.into_inner());
            guard.drain().map(|(_, v)| v).collect()
        };
        for item in drained {
            item.cancel.cancel();
            let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(1));
            let _ = item
                .transport
                .close("pool cleared", deadline.as_instant())
                .await;
        }
    }
}
