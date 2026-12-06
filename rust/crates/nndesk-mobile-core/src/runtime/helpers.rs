//! `MobileCoreRuntime` 内部异步实现与地址合并辅助逻辑（与 UniFFI 导出表分离，保持单文件精简清晰）。
//!
//! @author kongweiguang

use std::{
    collections::BTreeMap,
    sync::{Arc, Weak},
};

use nndesk_application::ports::{
    storage::{DeviceRepository, SettingsStore},
    transport::{PeerAddress, PeerTransport, RelayPolicy},
};
use nndesk_domain::{
    Device, DeviceDiscoverySource, DeviceId, DeviceStatus, EndpointIdentity, MacAddress,
    WakeOnLanConfig,
};
use nndesk_transport::{CustomRelayHint, parse_share_ticket};
use uuid::Uuid;

use crate::{
    error::MobileError,
    runtime::MobileCoreRuntime,
    session::MobileRemoteSession,
    types::{
        MobileAccountSnapshot, MobileDeviceItem, MobileSettings, MobileToolTarget,
        resolve_auth_wire_credential,
    },
};

impl MobileCoreRuntime {
    /// 在内部多线程 Tokio Reactor 上派发异步任务。
    pub(crate) async fn spawn_on_tokio<F, T>(&self, fut: F) -> Result<T, MobileError>
    where
        F: std::future::Future<Output = Result<T, MobileError>> + Send + 'static,
        T: Send + 'static,
    {
        self.tokio_rt
            .spawn(fut)
            .await
            .map_err(|err| MobileError::internal(format!("异步任务异常中止：{err}")))?
    }

    /// 后台执行 Wi-Fi ↔ 5G 切网端点重绑与活跃远控会话平滑重连。
    pub(crate) fn handle_network_changed_bg(self: Arc<Self>) {
        self.diagnostics.record(
            "network",
            "收到宿主网络切换通知，启动端点重绑与会话平滑重连",
        );
        let rt_clone = Arc::clone(&self);
        self.tokio_rt.spawn(async move {
            rt_clone.lightweight_pool.clear_all().await;
            let (policy, hint) = rt_clone.effective_relay_policy_and_hint();
            if let Err(err) = rt_clone.transport_hub.force_rebind(policy, hint).await {
                rt_clone
                    .diagnostics
                    .record("network", format!("切网重绑端点异常：{err}"));
            }
            for sess in rt_clone.live_sessions() {
                let _ = sess.trigger_network_reconnect().await;
            }
        });
    }

    /// 后台切换局域网被动 mDNS 发现开关。
    pub(crate) fn set_lan_discovery_bg(&self, enabled: bool) {
        let hub = Arc::clone(&self.transport_hub);
        let diag = Arc::clone(&self.diagnostics);
        self.tokio_rt.spawn(async move {
            if let Err(err) = hub.set_lan_discovery_enabled(enabled).await {
                diag.record("mdns", format!("切换局域网发现({enabled})失败：{err}"));
            }
        });
    }

    /// 聚合本地 SQLite 设备簿、自建服缓存地址与实时局域网 mDNS 在线状态。
    pub(crate) async fn collect_merged_devices(
        &self,
    ) -> Result<Vec<MobileDeviceItem>, MobileError> {
        let local_ep = self.transport_hub.local_peer_address().endpoint_id;
        let saved = self.device_repo.list_devices().await?;
        let lan_peers = self.transport_hub.discovered_lan_peers().await;
        let mut map: BTreeMap<EndpointIdentity, Device> = BTreeMap::new();
        for dev in saved {
            if dev.endpoint_id != local_ep {
                map.insert(dev.endpoint_id.clone(), dev);
            }
        }
        for peer in lan_peers {
            if peer.endpoint_id == local_ep {
                continue;
            }
            if let Some(existing) = map.get_mut(&peer.endpoint_id) {
                existing.mark_online(peer.addresses, peer.discovered_at);
            } else if let Ok(mut discovered) = Device::new(
                peer.device_name,
                peer.endpoint_id.clone(),
                peer.os,
                peer.discovered_at,
            ) {
                discovered.discovery_source = DeviceDiscoverySource::LanMdns;
                discovered.status = DeviceStatus::Online;
                discovered.lan_addresses = peer.addresses;
                discovered.last_seen_at = Some(peer.discovered_at);
                map.insert(peer.endpoint_id, discovered);
            }
        }
        let mut list: Vec<Device> = map.into_values().collect();
        list.sort_by(|a, b| {
            b.favorite
                .cmp(&a.favorite)
                .then_with(|| {
                    (b.status == DeviceStatus::Online).cmp(&(a.status == DeviceStatus::Online))
                })
                .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
        });
        Ok(list
            .iter()
            .map(|dev| {
                let (hint, trusted) = self.account.lookup_peer_context(dev.endpoint_id.as_str());
                MobileDeviceItem::from_domain(dev, hint.and_then(|h| h.relay_url), trusted)
            })
            .collect())
    }

    pub(crate) async fn rename_device_inner(
        &self,
        device_id: &str,
        new_name: String,
    ) -> Result<MobileDeviceItem, MobileError> {
        let id = parse_device_uuid(device_id)?;
        let updated = self.directory.rename_device(id, new_name).await?;
        let (hint, trusted) = self
            .account
            .lookup_peer_context(updated.endpoint_id.as_str());
        Ok(MobileDeviceItem::from_domain(
            &updated,
            hint.and_then(|h| h.relay_url),
            trusted,
        ))
    }

    pub(crate) async fn set_device_favorite_inner(
        &self,
        device_id: &str,
        favorite: bool,
    ) -> Result<MobileDeviceItem, MobileError> {
        let id = parse_device_uuid(device_id)?;
        let updated = self.directory.set_favorite(id, favorite).await?;
        let (hint, trusted) = self
            .account
            .lookup_peer_context(updated.endpoint_id.as_str());
        Ok(MobileDeviceItem::from_domain(
            &updated,
            hint.and_then(|h| h.relay_url),
            trusted,
        ))
    }

    pub(crate) async fn configure_device_wol_inner(
        &self,
        device_id: &str,
        mac_address: Option<String>,
        broadcast_addr: Option<String>,
        port: Option<i32>,
    ) -> Result<MobileDeviceItem, MobileError> {
        let id = parse_device_uuid(device_id)?;
        let wol = match mac_address
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            Some(raw_mac) => {
                let mac = MacAddress::parse(raw_mac)?;
                let mut cfg = WakeOnLanConfig::new(mac);
                if let Some(b) = broadcast_addr.filter(|s| !s.trim().is_empty()) {
                    cfg.broadcast_addr = b.trim().to_owned();
                }
                if let Some(p) = port.filter(|&p| (1..=65535).contains(&p)) {
                    cfg.port = p as u16;
                }
                cfg.validate()?;
                Some(cfg)
            }
            None => None,
        };
        let updated = self.directory.configure_wol(id, wol).await?;
        let (hint, trusted) = self
            .account
            .lookup_peer_context(updated.endpoint_id.as_str());
        Ok(MobileDeviceItem::from_domain(
            &updated,
            hint.and_then(|h| h.relay_url),
            trusted,
        ))
    }

    pub(crate) async fn wake_device_inner(&self, device_id: &str) -> Result<(), MobileError> {
        let id = parse_device_uuid(device_id)?;
        self.directory.wake_device(id).await?;
        self.diagnostics
            .record("wol", format!("已发送局域网唤醒魔术包 device_id={id}"));
        Ok(())
    }

    pub(crate) async fn delete_device_inner(&self, device_id: &str) -> Result<bool, MobileError> {
        let id = parse_device_uuid(device_id)?;
        Ok(self.directory.delete_device(id).await?)
    }

    pub(crate) async fn login_account_inner(
        &self,
        server_url: &str,
        username: &str,
        password: &str,
    ) -> Result<MobileAccountSnapshot, MobileError> {
        let dev_name = self.current_device_name();
        let local_addr = self.transport_hub.local_peer_address();
        let snap = self
            .account
            .login(server_url, username, password, &dev_name, &local_addr)
            .await?;
        self.reapply_custom_relay_if_needed().await;
        Ok(snap)
    }

    pub(crate) async fn register_account_inner(
        &self,
        server_url: &str,
        username: &str,
        password: &str,
        invite_code: Option<&str>,
    ) -> Result<MobileAccountSnapshot, MobileError> {
        let dev_name = self.current_device_name();
        let local_addr = self.transport_hub.local_peer_address();
        let snap = self
            .account
            .register(
                server_url,
                username,
                password,
                invite_code,
                &dev_name,
                &local_addr,
            )
            .await?;
        self.reapply_custom_relay_if_needed().await;
        Ok(snap)
    }

    pub(crate) async fn sync_account_devices_inner(
        &self,
    ) -> Result<Vec<MobileDeviceItem>, MobileError> {
        let dev_name = self.current_device_name();
        let local_addr = self.transport_hub.local_peer_address();
        self.account
            .sync_devices_internal(&dev_name, &local_addr)
            .await?;
        self.reapply_custom_relay_if_needed().await;
        self.collect_merged_devices().await
    }

    pub(crate) fn save_settings_inner(
        self: Arc<Self>,
        settings: MobileSettings,
    ) -> Result<MobileSettings, MobileError> {
        let mut next_extra = self
            .extra_prefs
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        next_extra.set_interaction_mode(settings.default_interaction_mode);
        next_extra.set_quality_preset(settings.default_quality_preset);
        next_extra.default_landscape = settings.default_landscape;
        next_extra.auto_read_clipboard_assist = settings.auto_read_clipboard_assist;
        next_extra.custom_relay_urls = settings.custom_relay_urls.clone();
        next_extra.save(self.layout.root())?;
        *self.extra_prefs.lock().unwrap_or_else(|p| p.into_inner()) = next_extra;

        let rt = Arc::clone(&self);
        self.tokio_rt.block_on(async move {
            let mut current = rt.settings_store.load().await.unwrap_or_else(|_| {
                rt.cached_settings
                    .lock()
                    .unwrap_or_else(|p| p.into_inner())
                    .clone()
            });
            let expected_rev = current.revision;
            settings.apply_to_app_settings(&mut current, &rt.client_os);
            let saved = rt
                .settings_store
                .save_if_revision_matches(&current, expected_rev)
                .await?;
            *rt.cached_settings.lock().unwrap_or_else(|p| p.into_inner()) = saved;
            let (policy, hint) = rt.effective_relay_policy_and_hint();
            let _ = rt
                .transport_hub
                .current_transport()
                .apply_relay_policy_with_hint(policy, hint)
                .await;
            Ok::<_, MobileError>(())
        })?;
        Ok(self.load_settings())
    }

    pub(crate) fn current_device_name(&self) -> String {
        self.cached_settings
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .device_name
            .clone()
    }

    pub(crate) fn register_live_session(&self, handle: i64, session: &Arc<MobileRemoteSession>) {
        let mut guard = self
            .active_sessions
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        guard.retain(|_, weak| weak.strong_count() > 0);
        guard.insert(handle, Arc::downgrade(session));
    }

    pub(crate) fn unregister_live_session(&self, handle: i64) {
        self.active_sessions
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .remove(&handle);
    }

    pub(crate) fn live_sessions(&self) -> Vec<Arc<MobileRemoteSession>> {
        let mut guard = self
            .active_sessions
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        let mut out = Vec::new();
        guard.retain(|_, weak| {
            if let Some(strong) = weak.upgrade() {
                out.push(strong);
                true
            } else {
                false
            }
        });
        out
    }

    /// 解析 `MobileToolTarget` 并优先复用同目标活跃远控会话连接，未命中时建立免视频 Plane 0+3 轻量连接。
    pub(crate) async fn resolve_tool_transport(
        &self,
        target: &MobileToolTarget,
    ) -> Result<Arc<dyn PeerTransport>, MobileError> {
        if let Some(handle) = target.active_session_handle
            && let Some(sess) = self
                .active_sessions
                .lock()
                .unwrap_or_else(|p| p.into_inner())
                .get(&handle)
                .and_then(Weak::upgrade)
            && let Some(transport) = sess.active_transport()
        {
            return Ok(transport);
        }

        let peer = self
            .resolve_peer_address(
                &target.ticket_or_endpoint,
                &target.direct_addrs,
                target.relay_url.as_deref(),
            )
            .await?;
        for sess in self.live_sessions() {
            if sess.target_endpoint() == peer.endpoint_id
                && let Some(transport) = sess.active_transport()
            {
                return Ok(transport);
            }
        }

        Ok(self
            .lightweight_pool
            .get_or_connect(
                &self.transport_hub,
                self.tokio_rt.handle(),
                peer,
                target.auth_kind.into(),
                resolve_auth_wire_credential(target.auth_kind, &target.credential),
                self.current_device_name(),
            )
            .await?)
    }

    /// 合并分享票据、入参直传地址、本地 SQLite 设备簿、局域网 mDNS 实时发现与自建服云端缓存，构造完整多网卡 `PeerAddress`。
    pub(crate) async fn resolve_peer_address(
        &self,
        ticket_or_endpoint: &str,
        extra_direct: &[String],
        extra_relay: Option<&str>,
    ) -> Result<PeerAddress, MobileError> {
        let ticket = parse_share_ticket(ticket_or_endpoint)?;
        let mut addr = ticket.address;
        for raw in extra_direct {
            push_unique_direct_addr(&mut addr.direct_addrs, raw);
        }
        if addr.relay_url.is_none()
            && let Some(r) = extra_relay.map(str::trim).filter(|s| !s.is_empty())
        {
            addr.relay_url = Some(r.to_owned());
        }
        if let Ok(saved_devices) = self.device_repo.list_devices().await {
            for dev in saved_devices
                .into_iter()
                .filter(|d| d.endpoint_id == addr.endpoint_id)
            {
                for lan in &dev.lan_addresses {
                    push_unique_direct_addr(&mut addr.direct_addrs, lan);
                }
            }
        }
        for lan_peer in self.transport_hub.discovered_lan_peers().await {
            if lan_peer.endpoint_id == addr.endpoint_id {
                for lan in &lan_peer.addresses {
                    push_unique_direct_addr(&mut addr.direct_addrs, lan);
                }
            }
        }
        let (acct_hint, _) = self.account.lookup_peer_context(addr.endpoint_id.as_str());
        if let Some(hint) = acct_hint {
            for d in &hint.direct_addrs {
                push_unique_direct_addr(&mut addr.direct_addrs, d);
            }
            if addr.relay_url.is_none() {
                addr.relay_url = hint.relay_url;
            }
        }
        if addr.relay_url.is_none() {
            let (adv_relay, _) = self.account.advertised_custom_relay();
            addr.relay_url = adv_relay;
        }
        Ok(addr)
    }

    pub(crate) fn effective_relay_policy_and_hint(&self) -> (RelayPolicy, CustomRelayHint) {
        let policy = self
            .cached_settings
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .relay_policy
            .clone();
        let (adv_url, adv_hint) = self.account.advertised_custom_relay();
        match policy {
            RelayPolicy::Custom(urls) => (RelayPolicy::Custom(urls), adv_hint),
            RelayPolicy::DefaultN0 => {
                if let Some(url) = adv_url {
                    (RelayPolicy::Custom(vec![url]), adv_hint)
                } else {
                    (RelayPolicy::DefaultN0, CustomRelayHint::default())
                }
            }
            RelayPolicy::Disabled => (RelayPolicy::Disabled, CustomRelayHint::default()),
        }
    }

    pub(crate) async fn reapply_custom_relay_if_needed(&self) {
        let (policy, hint) = self.effective_relay_policy_and_hint();
        let _ = self
            .transport_hub
            .current_transport()
            .apply_relay_policy_with_hint(policy, hint)
            .await;
    }
}

pub(crate) fn parse_device_uuid(raw: &str) -> Result<DeviceId, MobileError> {
    let parsed = Uuid::parse_str(raw.trim())
        .map_err(|err| MobileError::invalid_arg(format!("非法设备 UUID `{raw}`：{err}")))?;
    Ok(DeviceId(parsed))
}

fn push_unique_direct_addr(out: &mut Vec<String>, candidate: &str) {
    let trimmed = candidate.trim();
    if !trimmed.is_empty() && !out.iter().any(|existing| existing == trimmed) {
        out.push(trimmed.to_owned());
    }
}
