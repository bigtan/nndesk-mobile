//! 移动端组合根与全局运行时（`MobileCoreRuntime`）：
//! 统一暴露给 Kotlin `bridge/` 层的 UniFFI 顶层入口，内部实现委托给 `helpers` 子模块以保持高内聚精简结构。
//!
//! @author kongweiguang

pub mod helpers;
pub mod lightweight_pool;

use std::{
    collections::BTreeMap,
    fs,
    path::PathBuf,
    sync::{Arc, Mutex, Weak},
};

use nndesk_application::{
    directory::DeviceDirectoryService,
    ports::storage::{AppSettings, SettingsStore, ThemePreference},
    ports::transport::RelayPolicy,
};
use nndesk_infrastructure::{
    DataDirLayout, EncryptedSecretVault, HybridMasterKeyProvider, LocalSealedKeyFileProvider,
    NodeIdentityStore, SqliteDeviceRepository, TomlSettingsStore, UdpWakeOnLanPort,
};
use nndesk_transport::CustomRelayHint;

use crate::{
    account_manager::MobileAccountManager,
    assist_parser::{RecentPeersStore, parse_assist_input_standalone},
    error::MobileError,
    runtime::lightweight_pool::{LightweightTransportPool, MobileTransportHub},
    security_adapter::{DiagnosticLogBuffer, ForeignKeystoreMasterKeyAdapter, MobileExtraPrefs},
    server_client::ensure_rustls_ring_provider,
    session::MobileRemoteSession,
    tools::{MobileFileTransferClient, MobileTerminalClient},
    types::{
        MobileAccountSnapshot, MobileConnectRequest, MobileDeviceItem, MobileDeviceOs,
        MobileMasterKeyProvider, MobileParsedAssistInput, MobileRecentPeer, MobileRelayMode,
        MobileRuntimeConfig, MobileServerProbe, MobileSessionListener, MobileSettings,
        MobileTerminalListener, MobileThemeMode, MobileToolTarget, MobileTransferListener,
    },
};

/// 移动端核心运行时句柄（UniFFI 导出对象）。
#[derive(uniffi::Object)]
pub struct MobileCoreRuntime {
    pub(crate) tokio_rt: Arc<tokio::runtime::Runtime>,
    pub(crate) layout: DataDirLayout,
    pub(crate) cache_dir: PathBuf,
    pub(crate) settings_store: Arc<TomlSettingsStore>,
    pub(crate) cached_settings: Mutex<AppSettings>,
    pub(crate) extra_prefs: Mutex<MobileExtraPrefs>,
    pub(crate) device_repo: Arc<SqliteDeviceRepository>,
    pub(crate) directory: Arc<DeviceDirectoryService>,
    pub(crate) recent_peers: Arc<RecentPeersStore>,
    pub(crate) diagnostics: Arc<DiagnosticLogBuffer>,
    pub(crate) transport_hub: Arc<MobileTransportHub>,
    pub(crate) account: Arc<MobileAccountManager>,
    pub(crate) lightweight_pool: Arc<LightweightTransportPool>,
    pub(crate) active_sessions: Mutex<BTreeMap<i64, Weak<MobileRemoteSession>>>,
}

#[uniffi::export]
impl MobileCoreRuntime {
    /// 创建并初始化移动端共享内核：加载或生成持久 Ed25519 身份、绑定纯主控 QUIC 端点并后台恢复登录态。
    #[uniffi::constructor]
    pub fn create(
        config: MobileRuntimeConfig,
        key_provider: Arc<dyn MobileMasterKeyProvider>,
    ) -> Result<Arc<Self>, MobileError> {
        ensure_rustls_ring_provider();
        let layout = DataDirLayout::from_root(config.files_dir.trim())?;
        fs::create_dir_all(layout.root())
            .map_err(|err| MobileError::storage(format!("创建应用数据目录失败：{err}")))?;
        let cache_dir = PathBuf::from(config.cache_dir.trim());
        if !cache_dir.as_os_str().is_empty() {
            let _ = fs::create_dir_all(&cache_dir);
        }

        let tokio_rt = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(4)
                .enable_all()
                .thread_name("nndesk-mobile")
                .build()
                .map_err(|err| MobileError::internal(format!("创建 Tokio 运行时失败：{err}")))?,
        );

        let keystore_primary = Arc::new(ForeignKeystoreMasterKeyAdapter::new(key_provider));
        let file_fallback = Arc::new(LocalSealedKeyFileProvider::new(
            layout.local_vault_key_path(),
        ));
        let hybrid_provider = Arc::new(HybridMasterKeyProvider::new(
            keystore_primary,
            file_fallback,
        ));
        let vault = Arc::new(EncryptedSecretVault::new(
            layout.vault_path(),
            hybrid_provider,
        ));
        let identity_store = NodeIdentityStore::new(vault.clone());
        let settings_store = Arc::new(TomlSettingsStore::from_layout(&layout));
        let device_repo = Arc::new(SqliteDeviceRepository::open(layout.devices_db_path())?);
        let wol_port = Arc::new(UdpWakeOnLanPort::new());
        let directory = Arc::new(DeviceDirectoryService::new(
            device_repo.clone(),
            None,
            Some(wol_port),
        ));
        let recent_peers = Arc::new(RecentPeersStore::open(layout.root()));
        let diagnostics = Arc::new(DiagnosticLogBuffer::new());
        let extra_prefs = MobileExtraPrefs::load(layout.root());

        let (app_settings, transport_hub, account) = tokio_rt.block_on(async {
            let seed = identity_store.load_or_create_seed().await?;
            let mut settings = settings_store.load().await.unwrap_or_default();
            if !config.device_name.trim().is_empty() && settings.revision == 0 {
                settings.device_name = config.device_name.trim().chars().take(64).collect();
            }
            settings.access_policy.allow_incoming = false;
            settings.access_policy.allow_unattended = false;

            let hub = MobileTransportHub::bind_initial(
                *seed,
                settings.relay_policy.clone(),
                CustomRelayHint::default(),
            )
            .await?;
            let acct = Arc::new(MobileAccountManager::new(
                vault.clone(),
                device_repo.clone(),
                diagnostics.clone(),
                hub.local_peer_address().endpoint_id,
            )?);
            Ok::<_, MobileError>((settings, hub, acct))
        })?;

        diagnostics.record(
            "runtime",
            format!(
                "移动端内核已启动，节点短标识={}",
                transport_hub.local_peer_address().endpoint_id.short_label()
            ),
        );

        let runtime = Arc::new(Self {
            tokio_rt: Arc::clone(&tokio_rt),
            layout,
            cache_dir,
            settings_store,
            cached_settings: Mutex::new(app_settings.clone()),
            extra_prefs: Mutex::new(extra_prefs),
            device_repo,
            directory,
            recent_peers,
            diagnostics,
            transport_hub: Arc::clone(&transport_hub),
            account: Arc::clone(&account),
            lightweight_pool: Arc::new(LightweightTransportPool::new()),
            active_sessions: Mutex::new(BTreeMap::new()),
        });

        let bg_rt = Arc::clone(&runtime);
        let dev_name = app_settings.device_name;
        tokio_rt.spawn(async move {
            let local_addr = bg_rt.transport_hub.local_peer_address();
            bg_rt
                .account
                .restore_saved_session(&dev_name, &local_addr)
                .await;
            bg_rt.reapply_custom_relay_if_needed().await;
        });

        Ok(runtime)
    }

    /// 返回本机持久 Iroh 节点 `EndpointIdentity` 字符串。
    pub fn local_endpoint_id(&self) -> String {
        self.transport_hub
            .local_peer_address()
            .endpoint_id
            .as_str()
            .to_owned()
    }

    /// 返回宿主注入的临时缓存目录路径（供文件下载分享与 SAF 上传暂存使用）。
    pub fn cache_dir_path(&self) -> String {
        self.cache_dir.to_string_lossy().into_owned()
    }

    /// 供 Android `ConnectivityManager` 在 Wi-Fi ↔ 5G 切网时主动调用，重绑端点并触发会话平滑重连。
    pub fn notify_network_changed(self: Arc<Self>) {
        self.handle_network_changed_bg();
    }

    /// 动态开关 Wi-Fi 局域网被动 mDNS 发现（仅在「远程协助」页可见且持有 `MulticastLock` 时开启）。
    pub fn set_lan_discovery_enabled(self: Arc<Self>, enabled: bool) {
        self.set_lan_discovery_bg(enabled);
    }

    /// 返回合并后的「设备」与局域网受控主机列表（收藏置顶 -> 在线优先，绝不含本机自身）。
    pub fn list_devices(&self) -> Result<Vec<MobileDeviceItem>, MobileError> {
        self.tokio_rt.block_on(self.collect_merged_devices())
    }

    /// 智能拆填单框或剪贴板中的 `nnd1:` 分享口令与 6 位临时 PIN。
    pub fn parse_assist_input(&self, raw_text: String) -> MobileParsedAssistInput {
        parse_assist_input_standalone(raw_text)
    }

    /// 查询最近连接胶囊列表。
    pub fn list_recent_peers(&self) -> Vec<MobileRecentPeer> {
        self.recent_peers.list()
    }

    /// 保存或更新一条最近连接胶囊记录（支持切换星标）。
    pub fn save_recent_peer(
        &self,
        endpoint_id: String,
        display_name: String,
        ticket_or_id: String,
        os: MobileDeviceOs,
        starred: Option<bool>,
    ) -> Result<Vec<MobileRecentPeer>, MobileError> {
        self.recent_peers
            .upsert(&endpoint_id, &display_name, &ticket_or_id, os, starred)
    }

    /// 移除单条最近连接胶囊。
    pub fn remove_recent_peer(
        &self,
        endpoint_id: String,
    ) -> Result<Vec<MobileRecentPeer>, MobileError> {
        self.recent_peers.remove(&endpoint_id)
    }

    /// 清空全部最近连接记录。
    pub fn clear_recent_peers(&self) -> Result<(), MobileError> {
        self.recent_peers.clear()
    }

    /// 重命名本地设备簿中的指定设备。
    pub async fn rename_device(
        self: Arc<Self>,
        device_id: String,
        new_name: String,
    ) -> Result<MobileDeviceItem, MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(async move { rt.rename_device_inner(&device_id, new_name).await })
            .await
    }

    /// 切换指定设备的收藏置顶状态。
    pub async fn set_device_favorite(
        self: Arc<Self>,
        device_id: String,
        favorite: bool,
    ) -> Result<MobileDeviceItem, MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(async move { rt.set_device_favorite_inner(&device_id, favorite).await })
            .await
    }

    /// 配置或清除设备的局域网唤醒（Wake-on-LAN）MAC 与广播参数。
    pub async fn configure_device_wol(
        self: Arc<Self>,
        device_id: String,
        mac_address: Option<String>,
        broadcast_addr: Option<String>,
        port: Option<i32>,
    ) -> Result<MobileDeviceItem, MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(async move {
            rt.configure_device_wol_inner(&device_id, mac_address, broadcast_addr, port)
                .await
        })
        .await
    }

    /// 向配置了 WoL 的离线电脑发送 102 字节唤醒魔术包。
    pub async fn wake_device(self: Arc<Self>, device_id: String) -> Result<(), MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(async move { rt.wake_device_inner(&device_id).await })
            .await
    }

    /// 从本地设备簿删除指定设备。
    pub async fn delete_device(self: Arc<Self>, device_id: String) -> Result<bool, MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(async move { rt.delete_device_inner(&device_id).await })
            .await
    }

    /// 探测自建 `nndesk-server` 健康状态与网络延迟。
    pub async fn probe_server(
        self: Arc<Self>,
        server_url: String,
    ) -> Result<MobileServerProbe, MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(async move { rt.account.probe_server(&server_url).await })
            .await
    }

    /// 登录自建服务器账号并自动同步受控主机列表与中继配置。
    pub async fn login_account(
        self: Arc<Self>,
        server_url: String,
        username: String,
        password: String,
    ) -> Result<MobileAccountSnapshot, MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(async move {
            rt.login_account_inner(&server_url, &username, &password)
                .await
        })
        .await
    }

    /// 注册自建服务器账号并自动同步受控主机列表。
    pub async fn register_account(
        self: Arc<Self>,
        server_url: String,
        username: String,
        password: String,
        invite_code: Option<String>,
    ) -> Result<MobileAccountSnapshot, MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(async move {
            rt.register_account_inner(&server_url, &username, &password, invite_code.as_deref())
                .await
        })
        .await
    }

    /// 退出账号登录并立即从服务端吊销本机免密主控信任。
    pub async fn logout_account(self: Arc<Self>) -> Result<(), MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(async move { rt.account.logout().await })
            .await
    }

    /// 立即向自建服刷新本机主控状态并拉取最新受控电脑列表。
    pub async fn sync_account_devices(
        self: Arc<Self>,
    ) -> Result<Vec<MobileDeviceItem>, MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(async move { rt.sync_account_devices_inner().await })
            .await
    }

    /// 读取当前账号登录与同步状态快照。
    pub fn account_snapshot(&self) -> MobileAccountSnapshot {
        self.account.snapshot()
    }

    /// 读取当前生效的移动端偏好设置。
    pub fn load_settings(&self) -> MobileSettings {
        let app = self
            .cached_settings
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        let extra = self
            .extra_prefs
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        let (relay_mode, urls) = match &app.relay_policy {
            RelayPolicy::DefaultN0 => (
                MobileRelayMode::DefaultPublic,
                extra.custom_relay_urls.clone(),
            ),
            RelayPolicy::Disabled => (MobileRelayMode::DirectOnly, extra.custom_relay_urls.clone()),
            RelayPolicy::Custom(u) => (MobileRelayMode::CustomServer, u.clone()),
        };
        MobileSettings {
            device_name: app.device_name,
            theme_mode: match app.theme {
                ThemePreference::Light => MobileThemeMode::Light,
                ThemePreference::Dark => MobileThemeMode::Dark,
                ThemePreference::System => MobileThemeMode::System,
            },
            default_interaction_mode: extra.interaction_mode(),
            default_quality_preset: extra.quality_preset(),
            default_target_fps: i32::from(app.default_profile.target_fps),
            default_landscape: extra.default_landscape,
            audio_enabled: app.default_profile.audio_enabled,
            clipboard_sync_enabled: app.default_profile.clipboard_sync,
            auto_read_clipboard_assist: extra.auto_read_clipboard_assist,
            relay_mode,
            custom_relay_urls: urls,
        }
    }

    /// 持久化保存设置并实时热更新底层中继策略。
    pub fn save_settings(
        self: Arc<Self>,
        settings: MobileSettings,
    ) -> Result<MobileSettings, MobileError> {
        self.save_settings_inner(settings)
    }

    /// 导出脱敏诊断报告文本。
    pub fn export_diagnostic_logs(&self) -> String {
        let short_ep = self
            .transport_hub
            .local_peer_address()
            .endpoint_id
            .short_label();
        let relay = self.transport_hub.relay_summary();
        self.diagnostics.export_report(&short_ep, &relay)
    }

    /// 发起远程桌面全功能会话并返回 `MobileRemoteSession` 控制句柄。
    pub async fn connect_session(
        self: Arc<Self>,
        req: MobileConnectRequest,
        listener: Arc<dyn MobileSessionListener>,
    ) -> Result<Arc<MobileRemoteSession>, MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(
            async move { MobileRemoteSession::connect_new(rt, req, listener).await },
        )
        .await
    }

    /// 一键优雅断开全部活跃远控会话（供前台服务 `onTaskRemoved` 兜底调用）。
    pub async fn disconnect_all_sessions(self: Arc<Self>, reason: String) {
        let rt = Arc::clone(&self);
        let _ = self
            .spawn_on_tokio(async move {
                for sess in rt.live_sessions() {
                    let _ = sess.disconnect_inner(&reason).await;
                }
                rt.lightweight_pool.clear_all().await;
                Ok::<_, MobileError>(())
            })
            .await;
    }

    /// 打开远程持久化终端客户端。
    pub async fn open_terminal_client(
        self: Arc<Self>,
        target: MobileToolTarget,
        listener: Arc<dyn MobileTerminalListener>,
    ) -> Result<Arc<MobileTerminalClient>, MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(async move { MobileTerminalClient::open(rt, target, listener).await })
            .await
    }

    /// 打开流式双向文件浏览与传输客户端。
    pub async fn open_file_transfer_client(
        self: Arc<Self>,
        target: MobileToolTarget,
        listener: Arc<dyn MobileTransferListener>,
    ) -> Result<Arc<MobileFileTransferClient>, MobileError> {
        let rt = Arc::clone(&self);
        self.spawn_on_tokio(
            async move { MobileFileTransferClient::open(rt, target, listener).await },
        )
        .await
    }
}
