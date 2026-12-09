//! 移动端自建服务器账号会话管理与受控主机同步协调器（`MobileAccountManager`）：
//! - 通过 `EncryptedSecretVault` 加密保存与恢复 Bearer Token 及 QAD 证书固定信息；
//! - 登录/同步时自动上报 `os = "ios" | "android", role = "controller"`（遇旧版服务端 400 平滑降级）；
//! - 拉取 `GET /api/v1/devices` 时严格剔除任何主控端节点与本机自身 `EndpointIdentity`，保障电脑列表纯净；
//! - 退出登录时先调用 `DELETE /api/v1/devices/{local_endpoint}` 立即撤销免密控制白名单，再吊销令牌并清空本地保险库。
//!
//! @author kongweiguang

use std::{
    collections::{HashMap, HashSet},
    sync::{Arc, Mutex},
};

use chrono::Utc;
use nndesk_application::ports::{
    storage::{DeviceRepository, SecretVault},
    transport::PeerAddress,
};
use nndesk_domain::{
    Device, DeviceDiscoverySource, DeviceOs, DeviceStatus, EndpointIdentity, MacAddress,
    WakeOnLanConfig,
};
use nndesk_infrastructure::{EncryptedSecretVault, SqliteDeviceRepository};
use nndesk_transport::CustomRelayHint;
use serde::{Deserialize, Serialize};

use crate::{
    error::MobileError,
    security_adapter::DiagnosticLogBuffer,
    server_client::{
        ControllerRegisterOutcome, MobileServerClient, RegisterControllerRequest, ServerAuthDto,
        ServerDeviceDto, ServerHealthDto, parse_pem_certs_to_der,
    },
    types::{MobileAccountSnapshot, MobileServerProbe, default_mobile_device_name},
};

const MOBILE_ACCOUNT_VAULT_KEY: &str = "nndesk/mobile/account/session/v1";

#[derive(Clone, Debug, Serialize, Deserialize)]
struct StoredMobileAccount {
    server_url: String,
    username: String,
    token: String,
    relay_url: Option<String>,
    #[serde(default)]
    relay_quic_port: Option<u16>,
    #[serde(default)]
    relay_quic_cert_pem: Option<String>,
    #[serde(default)]
    legacy_server_mode: bool,
    #[serde(default)]
    synced_host_count: usize,
    #[serde(default)]
    last_synced_unix_secs: Option<i64>,
    #[serde(default)]
    trusted_host_endpoints: Vec<String>,
}

#[derive(Default)]
struct AccountMemoryState {
    session: Option<StoredMobileAccount>,
    discovered_relay_url: Option<String>,
    discovered_quic_port: Option<u16>,
    discovered_cert_pem: Option<String>,
    last_synced_unix_secs: Option<i64>,
    synced_host_count: usize,
    legacy_server_mode: bool,
    peer_hints: HashMap<String, PeerAddress>,
    trusted_host_endpoints: HashSet<String>,
}

/// 移动端账号同步与云端节点寻址提示协调器。
pub struct MobileAccountManager {
    api: MobileServerClient,
    vault: Arc<EncryptedSecretVault>,
    device_repo: Arc<SqliteDeviceRepository>,
    diagnostics: Arc<DiagnosticLogBuffer>,
    local_endpoint: EndpointIdentity,
    client_os: String,
    state: Mutex<AccountMemoryState>,
}

impl MobileAccountManager {
    /// 创建绑定指定主控操作系统标签（`"ios"` 或 `"android"`）的账号管理器实例。
    pub fn new(
        vault: Arc<EncryptedSecretVault>,
        device_repo: Arc<SqliteDeviceRepository>,
        diagnostics: Arc<DiagnosticLogBuffer>,
        local_endpoint: EndpointIdentity,
        client_os: String,
    ) -> Result<Self, MobileError> {
        Ok(Self {
            api: MobileServerClient::new(&[])?,
            vault,
            device_repo,
            diagnostics,
            local_endpoint,
            client_os,
            state: Mutex::new(AccountMemoryState::default()),
        })
    }

    /// 冷启动阶段直接从加密保险库读取上次已登录账号缓存的自建中继 URL 与 QAD 证书固定提示，
    /// 供 `MobileTransportHub::bind_initial` 在首次绑定 UDP 端点前注入，避免冷启动首轮 QAD TLS 握手失败。
    pub(crate) async fn load_cached_relay_from_vault(
        vault: &EncryptedSecretVault,
    ) -> (Option<String>, CustomRelayHint) {
        let Ok(Some(raw)) = vault.load_secret(MOBILE_ACCOUNT_VAULT_KEY).await else {
            return (None, CustomRelayHint::default());
        };
        let Ok(stored) = serde_json::from_slice::<StoredMobileAccount>(&raw) else {
            return (None, CustomRelayHint::default());
        };
        let hint = CustomRelayHint {
            quic_port: stored.relay_quic_port,
            extra_root_certs_der: parse_pem_certs_to_der(stored.relay_quic_cert_pem.as_deref()),
        };
        (stored.relay_url, hint)
    }

    /// 冷启动阶段从加密保险库同步预热已保存的账号登录态与上次校验通过的同账号免密主机集合（零网络 I/O）。
    ///
    /// 设计原因与约束：
    /// - 本地设备簿（SQLite）在首帧即可立即可见，若同账号信任集合仅驻留内存并依赖后台 4 次 HTTP 往返后才写入，
    ///   会导致冷启动首屏竞态或局域网离网场景下将同账号受控电脑误判为非免密设备并反复弹出密码框；
    /// - 仅在 `!stored.legacy_server_mode` 时恢复 `trusted_host_endpoints`，后台随后仍执行
    ///   `restore_and_verify_saved_session()` 与 `sync_devices_internal()` 线上校准，令牌失效立即吊销清空。
    pub async fn hydrate_cached_session_from_vault(&self) -> bool {
        let Ok(Some(raw)) = self.vault.load_secret(MOBILE_ACCOUNT_VAULT_KEY).await else {
            return false;
        };
        let Ok(stored) = serde_json::from_slice::<StoredMobileAccount>(&raw) else {
            let _ = self.vault.delete_secret(MOBILE_ACCOUNT_VAULT_KEY).await;
            return false;
        };
        let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        guard.discovered_relay_url = stored.relay_url.clone();
        guard.discovered_quic_port = stored.relay_quic_port;
        guard.discovered_cert_pem = stored.relay_quic_cert_pem.clone();
        guard.legacy_server_mode = stored.legacy_server_mode;
        guard.synced_host_count = stored.synced_host_count;
        guard.last_synced_unix_secs = stored.last_synced_unix_secs;
        guard.trusted_host_endpoints.clear();
        if !stored.legacy_server_mode {
            for ep in &stored.trusted_host_endpoints {
                if let Ok(parsed) = EndpointIdentity::parse(ep) {
                    guard.trusted_host_endpoints.insert(parsed.as_str().to_owned());
                }
            }
        }
        guard.session = Some(stored);
        true
    }

    /// 启动时从加密保险库静默恢复并校验已保存的账号会话、刷新 `/api/v1/health` 证书固定元数据并写回保险库。
    ///
    /// 设计原因与约束：
    /// - 复用 `hydrate_cached_session_from_vault()` 确保只读本地预热与后台校验共享同一份状态还原逻辑；
    /// - 收到 `AuthFailed` 时校验失效令牌仍与当前内存会话一致后才清空本地会话，防止并发重新登录被旧校验任务误清；
    /// - 不在此处提前同步设备地址，返回 `true` 后由组合根先调用 `reapply_custom_relay_if_needed()` 完成中继热重绑。
    pub async fn restore_and_verify_saved_session(&self) -> bool {
        let existing = {
            let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            guard.session.clone()
        };
        let stored = match existing {
            Some(sess) => sess,
            None => {
                if !self.hydrate_cached_session_from_vault().await {
                    return false;
                }
                let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
                let Some(sess) = guard.session.clone() else {
                    return false;
                };
                sess
            }
        };
        let client = self.client_for_current_certs();
        match client.me(&stored.server_url, &stored.token).await {
            Ok(_) => {
                if let Ok((health, _)) = client.health(&stored.server_url).await {
                    self.record_health_metadata_and_persist(&health, Some(&stored.server_url))
                        .await;
                }
                true
            }
            Err(MobileError::AuthFailed { .. }) => {
                let still_same_token = {
                    let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
                    guard
                        .session
                        .as_ref()
                        .is_some_and(|cur| cur.token == stored.token)
                };
                if still_same_token {
                    let _ = self.clear_local_session().await;
                    self.diagnostics
                        .record("account", "已保存的账号令牌失效，已自动退出");
                }
                false
            }
            Err(err) => {
                self.diagnostics
                    .record("account", format!("启动恢复账号暂未连通服务器：{err}"));
                false
            }
        }
    }

    /// 若当前已登录自建服，尽力拉取最新 `/api/v1/health` 并将变更的 `relay_url` / `relay_quic_port` / `relay_quic_cert_pem` 持久化至保险库。
    pub async fn refresh_health_metadata_if_signed_in(&self) {
        let server_url = {
            let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            guard.session.as_ref().map(|s| s.server_url.clone())
        };
        let Some(server_url) = server_url else {
            return;
        };
        let client = self.client_for_current_certs();
        if let Ok((health, _)) = client.health(&server_url).await {
            self.record_health_metadata_and_persist(&health, Some(&server_url))
                .await;
        }
    }

    /// 返回当前账号登录与同步状态只读快照。
    pub fn snapshot(&self) -> MobileAccountSnapshot {
        let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let Some(sess) = &guard.session else {
            return MobileAccountSnapshot::default();
        };
        let mode_note = if guard.legacy_server_mode {
            "兼容旧服只读列表"
        } else {
            "同账号免密已就绪"
        };
        MobileAccountSnapshot {
            signed_in: true,
            username: Some(sess.username.clone()),
            server_url: sess.server_url.clone(),
            sync_summary: format!("已同步 {} 台电脑 · {}", guard.synced_host_count, mode_note),
            synced_host_count: guard.synced_host_count as i32,
            last_synced_unix_secs: guard.last_synced_unix_secs,
            advertised_relay_url: sess
                .relay_url
                .clone()
                .or_else(|| guard.discovered_relay_url.clone()),
            relay_quic_port: sess
                .relay_quic_port
                .or(guard.discovered_quic_port)
                .map(i32::from),
        }
    }

    /// 查询当前账号是否处于兼容旧版服务端的只读列表降级模式。
    pub fn is_legacy_server_mode(&self) -> bool {
        self.state
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .legacy_server_mode
    }

    /// 提取自建服务器通告的自定义中继 URL 与 QAD 证书提示，供 Iroh 端点热切换使用。
    pub fn advertised_custom_relay(&self) -> (Option<String>, CustomRelayHint) {
        let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let relay_url = guard
            .discovered_relay_url
            .clone()
            .or_else(|| guard.session.as_ref().and_then(|s| s.relay_url.clone()));
        let quic_port = guard
            .discovered_quic_port
            .or_else(|| guard.session.as_ref().and_then(|s| s.relay_quic_port));
        let cert_pem = guard.discovered_cert_pem.as_deref().or_else(|| {
            guard
                .session
                .as_ref()
                .and_then(|s| s.relay_quic_cert_pem.as_deref())
        });
        (
            relay_url,
            CustomRelayHint {
                quic_port,
                extra_root_certs_der: parse_pem_certs_to_der(cert_pem),
            },
        )
    }

    /// 查询某远端节点是否属于当前已登录账号下的受信任主机，以及其云端缓存寻址提示。
    pub fn lookup_peer_context(&self, endpoint_id: &str) -> (Option<PeerAddress>, bool) {
        let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let hint = guard.peer_hints.get(endpoint_id).cloned();
        let trusted = guard.session.is_some()
            && !guard.legacy_server_mode
            && guard.trusted_host_endpoints.contains(endpoint_id);
        (hint, trusted)
    }

    /// 探测自建服务器 `/api/v1/health` 连通性与延迟，并缓存及按需持久化发现的中继证书提示。
    pub async fn probe_server(&self, server_url: &str) -> Result<MobileServerProbe, MobileError> {
        let normalized = MobileServerClient::normalize_base_url(server_url)?;
        let client = self.client_for_current_certs();
        let (health, latency_ms) = client.health(&normalized).await?;
        self.record_health_metadata_and_persist(&health, Some(&normalized))
            .await;
        let relay_status = match (&health.relay_url, health.relay_quic_port) {
            (Some(url), Some(port)) => format!("中继就绪：{url}（QAD UDP {port}）"),
            (Some(url), None) => format!("中继就绪：{url}"),
            (None, _) => "纯目录模式（未开启内嵌中继）".to_owned(),
        };
        Ok(MobileServerProbe {
            latency_ms: latency_ms.min(i32::MAX as u32) as i32,
            server_version: health.version,
            registration_mode: health.registration_mode,
            relay_status,
            relay_url: health.relay_url,
            relay_quic_port: health.relay_quic_port.map(i32::from),
        })
    }

    /// 登录自建服账号并持久化令牌与中继证书提示（不在此处同步设备，留给调用方重绑中继后上报最新 UDP 端口与 QAD 地址）。
    pub async fn authenticate_login(
        &self,
        server_url: &str,
        username: &str,
        password: &str,
    ) -> Result<(), MobileError> {
        let clean_url = MobileServerClient::normalize_base_url(server_url)?;
        let client = self.client_for_current_certs();
        let auth = client.login_account(&clean_url, username, password).await?;
        self.finish_authenticate_and_persist(&clean_url, auth).await
    }

    /// 注册自建服新账号并持久化令牌与中继证书提示（不在此处同步设备，留给调用方重绑中继后上报最新 UDP 端口与 QAD 地址）。
    pub async fn authenticate_register(
        &self,
        server_url: &str,
        username: &str,
        password: &str,
        invite_code: Option<&str>,
    ) -> Result<(), MobileError> {
        let clean_url = MobileServerClient::normalize_base_url(server_url)?;
        let client = self.client_for_current_certs();
        let auth = client
            .register_account(&clean_url, username, password, invite_code)
            .await?;
        self.finish_authenticate_and_persist(&clean_url, auth).await
    }

    /// 手动刷新本机主控绑定与账号名下电脑列表。
    pub async fn sync_devices_internal(
        &self,
        device_name: &str,
        local_addr: &PeerAddress,
    ) -> Result<(), MobileError> {
        let stored = {
            let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            guard
                .session
                .clone()
                .ok_or_else(|| MobileError::AuthFailed {
                    reason: "尚未登录自建服务器账号".to_owned(),
                })?
        };
        let client = self.client_for_current_certs();
        let outcome = client
            .register_controller_device(
                &stored.server_url,
                &stored.token,
                &RegisterControllerRequest {
                    endpoint_id: self.local_endpoint.as_str().to_owned(),
                    name: if device_name.trim().is_empty() {
                        default_mobile_device_name(&self.client_os).to_owned()
                    } else {
                        device_name.trim().to_owned()
                    },
                    os: self.client_os.clone(),
                    role: "controller".to_owned(),
                    relay_url: local_addr
                        .relay_url
                        .clone()
                        .or_else(|| stored.relay_url.clone()),
                    direct_addrs: local_addr.direct_addrs.clone(),
                },
            )
            .await?;

        let env = client
            .list_host_devices(&stored.server_url, &stored.token)
            .await?;

        let mut synced_hosts = Vec::new();
        for dto in env.devices {
            if self.should_exclude_from_host_list(&dto) {
                continue;
            }
            if let Ok(ep) = EndpointIdentity::parse(&dto.endpoint_id) {
                synced_hosts.push((ep, dto));
            }
        }

        for (ep, dto) in &synced_hosts {
            self.upsert_synced_host_device(ep, dto).await?;
        }

        let legacy_mode = outcome == ControllerRegisterOutcome::LegacyServerFallback;
        if legacy_mode {
            self.diagnostics.record(
                "account",
                "自建服务端拒绝移动端 controller 注册，已降级为兼容旧服只读列表模式（请升级 nndesk-server 至 v0.1.1+ 开启同账号免密直连）",
            );
        }

        let now_secs = Utc::now().timestamp();
        let synced_count = synced_hosts.len();
        let updated_to_persist = {
            let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            guard.legacy_server_mode = legacy_mode;
            guard.synced_host_count = synced_count;
            guard.last_synced_unix_secs = Some(now_secs);
            guard.peer_hints.clear();
            guard.trusted_host_endpoints.clear();
            let mut persisted_trusted = Vec::new();
            for (ep, dto) in synced_hosts {
                let ep_str = ep.as_str().to_owned();
                if !legacy_mode {
                    guard.trusted_host_endpoints.insert(ep_str.clone());
                    persisted_trusted.push(ep_str.clone());
                }
                guard.peer_hints.insert(
                    ep_str,
                    PeerAddress {
                        endpoint_id: ep,
                        direct_addrs: dto.direct_addrs,
                        relay_url: dto.relay_url.or_else(|| stored.relay_url.clone()),
                    },
                );
            }
            if let Some(sess) = guard.session.as_mut() {
                sess.legacy_server_mode = legacy_mode;
                sess.synced_host_count = synced_count;
                sess.last_synced_unix_secs = Some(now_secs);
                sess.trusted_host_endpoints = persisted_trusted;
                Some(sess.clone())
            } else {
                None
            }
        };

        if let Some(updated) = updated_to_persist
            && let Ok(encoded) = serde_json::to_vec(&updated)
            && let Err(err) = self
                .vault
                .store_secret(MOBILE_ACCOUNT_VAULT_KEY, &encoded)
                .await
        {
            self.diagnostics
                .record("account", format!("持久化账号同步与免密信任快照失败：{err}"));
        }
        Ok(())
    }

    /// 退出账号登录：先调用 `DELETE /api/v1/devices/{local_endpoint}` 撤销服务端免密信任白名单，
    /// 再吊销 Bearer 令牌并清除本地 `EncryptedSecretVault` 凭据。
    pub async fn logout(&self) -> Result<(), MobileError> {
        let maybe_sess = {
            let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            guard.session.clone()
        };
        if let Some(sess) = maybe_sess {
            let client = self.client_for_current_certs();
            let _ = client
                .delete_device(&sess.server_url, &sess.token, self.local_endpoint.as_str())
                .await;
            let _ = client.logout(&sess.server_url, &sess.token).await;
        }
        self.clear_local_session().await?;
        self.diagnostics
            .record("account", "已退出自建服账号并吊销本机主控信任节点");
        Ok(())
    }

    async fn finish_authenticate_and_persist(
        &self,
        clean_url: &str,
        auth: ServerAuthDto,
    ) -> Result<(), MobileError> {
        let client = self.client_for_current_certs();
        if let Ok((health, _)) = client.health(clean_url).await {
            self.record_health_metadata(&health);
        }
        let stored = {
            let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            let record = StoredMobileAccount {
                server_url: clean_url.to_owned(),
                username: auth.user.username,
                token: auth.token,
                relay_url: guard.discovered_relay_url.clone(),
                relay_quic_port: guard.discovered_quic_port,
                relay_quic_cert_pem: guard.discovered_cert_pem.clone(),
                legacy_server_mode: false,
                synced_host_count: 0,
                last_synced_unix_secs: None,
                trusted_host_endpoints: Vec::new(),
            };
            guard.legacy_server_mode = false;
            guard.synced_host_count = 0;
            guard.last_synced_unix_secs = None;
            guard.peer_hints.clear();
            guard.trusted_host_endpoints.clear();
            guard.session = Some(record.clone());
            record
        };
        let encoded = serde_json::to_vec(&stored)
            .map_err(|err| MobileError::storage(format!("序列化账号凭据失败：{err}")))?;
        self.vault
            .store_secret(MOBILE_ACCOUNT_VAULT_KEY, &encoded)
            .await?;
        self.diagnostics.record(
            "account",
            format!("账号 {} 鉴权完成并已保存会话凭据", stored.username),
        );
        Ok(())
    }

    /// 清空本地内存账号状态与加密 Vault 凭据，并同步归零旧版服务端降级标记及发现的自建中继/QAD 证书元数据。
    ///
    /// 设计原因与约束：退出登录或令牌失效后若残留 `discovered_relay_url` / `discovered_cert_pem` / `legacy_server_mode`，
    /// 会导致退出后传输端点继续固定在旧服务器中继，或下次登录新服时沿用错误的降级标志。
    async fn clear_local_session(&self) -> Result<(), MobileError> {
        {
            let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            guard.session = None;
            guard.discovered_relay_url = None;
            guard.discovered_quic_port = None;
            guard.discovered_cert_pem = None;
            guard.synced_host_count = 0;
            guard.last_synced_unix_secs = None;
            guard.legacy_server_mode = false;
            guard.peer_hints.clear();
            guard.trusted_host_endpoints.clear();
        }
        self.vault.delete_secret(MOBILE_ACCOUNT_VAULT_KEY).await?;
        Ok(())
    }

    fn should_exclude_from_host_list(&self, dto: &ServerDeviceDto) -> bool {
        if dto
            .endpoint_id
            .eq_ignore_ascii_case(self.local_endpoint.as_str())
        {
            return true;
        }
        if matches!(
            dto.role.as_deref().map(str::to_ascii_lowercase).as_deref(),
            Some("controller")
        ) {
            return true;
        }
        matches!(
            dto.os.trim().to_ascii_lowercase().as_str(),
            "android" | "ios"
        )
    }

    async fn upsert_synced_host_device(
        &self,
        ep: &EndpointIdentity,
        dto: &ServerDeviceDto,
    ) -> Result<(), MobileError> {
        let now = Utc::now();
        let os = match dto.os.trim().to_ascii_lowercase().as_str() {
            "windows" => DeviceOs::Windows,
            "macos" | "mac" => DeviceOs::MacOs,
            "linux" => DeviceOs::Linux,
            _ => DeviceOs::Unknown,
        };
        let mut device = match self.device_repo.find_by_endpoint(ep).await? {
            Some(existing) => existing,
            None => Device::new(dto.name.clone(), ep.clone(), os, now)?,
        };
        if !dto.name.trim().is_empty() {
            let _ = device.rename(dto.name.clone(), now);
        }
        device.os = os;
        device.favorite = dto.favorite || device.favorite;
        device.discovery_source = DeviceDiscoverySource::Saved;
        device.status = if dto.online {
            DeviceStatus::Online
        } else {
            DeviceStatus::Offline
        };
        device.lan_addresses = dto.direct_addrs.clone();
        if dto.online {
            device.last_seen_at = Some(now);
        }
        if let Some(raw_mac) = dto.wol_mac.as_deref()
            && let Ok(mac) = MacAddress::parse(raw_mac)
        {
            let mut wol = WakeOnLanConfig::new(mac);
            if let Some(bcast) = dto
                .wol_broadcast
                .as_deref()
                .filter(|s| !s.trim().is_empty())
            {
                wol.broadcast_addr = bcast.trim().to_owned();
            }
            let _ = device.set_wol(Some(wol), now);
        }
        self.device_repo.save_device(&device).await?;
        Ok(())
    }

    fn record_health_metadata(&self, health: &ServerHealthDto) {
        let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        guard.discovered_relay_url = health.relay_url.clone();
        guard.discovered_quic_port = health.relay_quic_port;
        guard.discovered_cert_pem = health.relay_quic_cert_pem.clone();
    }

    /// 更新内存中的健康探测中继元数据，并在已登录同一自建服且 `relay_url` / `relay_quic_port` /
    /// `relay_quic_cert_pem` 发生刷新时同步写回加密 Vault，确保下次冷启动直接使用最新 QAD 证书固定配置。
    async fn record_health_metadata_and_persist(
        &self,
        health: &ServerHealthDto,
        expected_server_url: Option<&str>,
    ) {
        let updated_to_persist = {
            let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            guard.discovered_relay_url = health.relay_url.clone();
            guard.discovered_quic_port = health.relay_quic_port;
            guard.discovered_cert_pem = health.relay_quic_cert_pem.clone();

            if let Some(sess) = guard.session.as_mut()
                && expected_server_url.is_none_or(|url| url.eq_ignore_ascii_case(&sess.server_url))
                && (sess.relay_url != health.relay_url
                    || sess.relay_quic_port != health.relay_quic_port
                    || sess.relay_quic_cert_pem != health.relay_quic_cert_pem)
            {
                sess.relay_url = health.relay_url.clone();
                sess.relay_quic_port = health.relay_quic_port;
                sess.relay_quic_cert_pem = health.relay_quic_cert_pem.clone();
                Some(sess.clone())
            } else {
                None
            }
        };

        if let Some(updated) = updated_to_persist
            && let Ok(encoded) = serde_json::to_vec(&updated)
            && let Err(err) = self
                .vault
                .store_secret(MOBILE_ACCOUNT_VAULT_KEY, &encoded)
                .await
        {
            self.diagnostics
                .record("account", format!("持久化刷新后的 QAD 证书提示失败：{err}"));
        }
    }

    fn client_for_current_certs(&self) -> MobileServerClient {
        let extra_der = {
            let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            let pem = guard.discovered_cert_pem.as_deref().or_else(|| {
                guard
                    .session
                    .as_ref()
                    .and_then(|s| s.relay_quic_cert_pem.as_deref())
            });
            parse_pem_certs_to_der(pem)
        };
        MobileServerClient::new(&extra_der).unwrap_or_else(|_| self.api.clone())
    }
}
