// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import NnDeskIOSCore
import SwiftUI

/// iOS / iPadOS 自适应独立设备详情页：
/// - 顶栏：`<` 返回 + `● 在线` 胶囊 + 粗体主机名 + 收藏星标 + `⋯` 菜单；
/// - 一体化大卡片：上半 Win11 蓝色丝带流光画布悬浮 `进入桌面 ›`，下半一体动作条（iPhone 4 格 / iPad 宽视口 5 格含端口映射）；
/// - 下方紧接 `QuickLaunchGridSection`（iPhone 4 列 / iPad 6 列）。
@MainActor
public struct DeviceDetailView: View {
    @Environment(\.nnDeskColors) private var colors
    @Environment(\.nnDeskMetrics) private var metrics
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass

    @Bindable private var container: AppContainer
    private let deviceId: String

    /// 等待「更多」底部弹层完全退场后再顺次拉起的二级弹层动作（避免双 Sheet 同时呈现被 SwiftUI 静默吞掉）。
    private enum PendingSheetAfterMoreDismiss {
        case wol(DeviceItem)
        case auth(PendingAuthenticatedDeviceAction)
    }

    @State private var showMoreSheet: Bool = false
    @State private var pendingSheetAfterMoreDismiss: PendingSheetAfterMoreDismiss?
    @State private var showRenameAlert: Bool = false
    @State private var showWolSheet: Bool = false
    @State private var showDeleteConfirm: Bool = false
    @State private var pendingAuthAction: PendingAuthenticatedDeviceAction?
    @State private var credentialDraft: String = ""
    @State private var sessionCachedCredential: String = ""
    @State private var renameDraft: String = ""
    @State private var wolMacDraft: String = ""
    @State private var wolBroadcastDraft: String = ""
    @State private var wolPortDraft: String = "9"

    public init(container: AppContainer, deviceId: String) {
        self.container = container
        self.deviceId = deviceId
    }

    private var consoleStore: ConsoleStore {
        container.consoleStore
    }

    private var currentDevice: DeviceItem? {
        consoleStore.device(byId: deviceId)
    }

    public var body: some View {
        if let device = currentDevice {
            detailContent(for: device)
        } else {
            missingDeviceFallback
        }
    }

    private func detailContent(for device: DeviceItem) -> some View {
        let isOnline = device.status.isOnline
        let canWol = device.hasWol || !(device.wolMac?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true)
        let activeSessionForThisPeer = container.hasActiveSession &&
            container.sessionStore.snapshot.targetEndpoint.caseInsensitiveCompare(device.endpointId) == .orderedSame

        return VStack(spacing: 0) {
            detailTopBar(device: device, isOnline: isOnline, canWol: canWol, isSessionOpen: activeSessionForThisPeer)

            if container.hasActiveSession {
                let hostName = container.sessionStore.snapshot.remoteHostName.isEmpty
                    ? device.name
                    : container.sessionStore.snapshot.remoteHostName
                ActiveSessionReturnStrip(
                    peerName: hostName,
                    onReturnSession: {
                        container.returnToActiveSession()
                    },
                    onDisconnect: {
                        Task {
                            await container.exitActiveSession()
                        }
                    }
                )
            }

            GeometryReader { geo in
                let viewportWidth = Double(geo.size.width)
                let isRegular = horizontalSizeClass == .regular
                let showFiveStrip = NnDeskMetricsTokens.shouldShowFiveColumnActionStrip(
                    isRegularHorizontalClass: isRegular,
                    viewportWidthPt: viewportWidth
                )
                let gridColumns = NnDeskMetricsTokens.quickLaunchGridColumns(
                    isRegularHorizontalClass: isRegular,
                    viewportWidthPt: viewportWidth
                )
                let maxContentWidth: CGFloat = showFiveStrip ? 780 : CGFloat(metrics.consoleMaxWidth)
                let heroHeight: CGFloat = showFiveStrip ? 224 : 184

                ScrollView {
                    VStack(spacing: 22) {
                        DeviceDetailHeroActionCard(
                            isOnline: isOnline,
                            canWol: canWol,
                            activeSessionOpen: activeSessionForThisPeer,
                            heroHeight: heroHeight,
                            showFiveStrip: showFiveStrip,
                            onEnterDesktop: {
                                requireOnline(device: device, feature: "远程桌面") {
                                    requestAuthorizedAction(.enterDesktop(viewOnly: false), for: device, activeSessionOpen: activeSessionForThisPeer)
                                }
                            },
                            onReturnActiveSession: { container.returnToActiveSession() },
                            onWakeDevice: { triggerWakeOnLan(for: device) },
                            onConfigureWol: { prepareWolSheet(for: device) },
                            onOpenFileTransfer: {
                                requireOnline(device: device, feature: "文件传输") {
                                    requestAuthorizedAction(.openTool(.fileTransfer), for: device, activeSessionOpen: activeSessionForThisPeer)
                                }
                            },
                            onOpenViewOnly: {
                                requireOnline(device: device, feature: "观看模式") {
                                    requestAuthorizedAction(.enterDesktop(viewOnly: true), for: device, activeSessionOpen: activeSessionForThisPeer)
                                }
                            },
                            onOpenTerminal: {
                                requireOnline(device: device, feature: "终端") {
                                    requestAuthorizedAction(.openTool(.terminal), for: device, activeSessionOpen: activeSessionForThisPeer)
                                }
                            },
                            onOpenPortForward: {
                                requireOnline(device: device, feature: "端口映射") {
                                    requestAuthorizedAction(.openTool(.portForward), for: device, activeSessionOpen: activeSessionForThisPeer)
                                }
                            },
                            onOpenMore: { showMoreSheet = true }
                        )

                        QuickLaunchGridSection(
                            device: device,
                            appsState: consoleStore.appsState(for: device.deviceId),
                            columns: gridColumns,
                            autoRefreshOnAppear: device.sameAccountTrusted || activeSessionForThisPeer || !sessionCachedCredential.isEmpty,
                            onRefreshApps: {
                                guard isOnline else {
                                    container.showToast("「\(device.name)」当前离线，上线后即可同步应用列表", style: .warning)
                                    return
                                }
                                requestAuthorizedAction(
                                    .refreshApps,
                                    for: device,
                                    activeSessionOpen: activeSessionForThisPeer
                                )
                            },
                            onLaunchApp: { app in
                                guard isOnline else {
                                    container.showToast("「\(device.name)」当前离线，无法启动「\(app.name)」", style: .warning)
                                    return
                                }
                                requestAuthorizedAction(
                                    .launchApp(app),
                                    for: device,
                                    activeSessionOpen: activeSessionForThisPeer
                                )
                            },
                            onAddCustomApp: { customApp in
                                consoleStore.addCustomQuickApp(deviceId: device.deviceId, app: customApp)
                                container.showToast("已添加快速启动应用「\(customApp.name)」", style: .success)
                            },
                            onRemoveCustomApp: { customApp in
                                consoleStore.removeCustomQuickApp(
                                    deviceId: device.deviceId,
                                    executablePath: customApp.executablePath
                                )
                                container.showToast("已移除自定义应用「\(customApp.name)」", style: .info)
                            }
                        )
                    }
                    .padding(.horizontal, 16)
                    .padding(.top, 10)
                    .padding(.bottom, 28)
                    .frame(maxWidth: maxContentWidth)
                    .frame(maxWidth: .infinity)
                }
            }
        }
        .background(colors.sidebar.ignoresSafeArea())
        .sheet(isPresented: $showMoreSheet, onDismiss: {
            guard let pending = pendingSheetAfterMoreDismiss else { return }
            pendingSheetAfterMoreDismiss = nil
            switch pending {
            case .wol(let target):
                prepareWolSheet(for: target)
            case .auth(let action):
                credentialDraft = sessionCachedCredential
                pendingAuthAction = action
            }
        }) {
            DeviceMoreActionsSheet(
                device: device,
                onDismiss: { showMoreSheet = false },
                onOpenPortForward: {
                    showMoreSheet = false
                    requireOnline(device: device, feature: "端口映射") {
                        requestAuthorizedAction(.openTool(.portForward), for: device, activeSessionOpen: activeSessionForThisPeer, afterSheetDismiss: true)
                    }
                },
                onLockRemoteDesktop: {
                    showMoreSheet = false
                    requireOnline(device: device, feature: "远程锁屏") {
                        requestAuthorizedAction(.powerAction(.lockScreen), for: device, activeSessionOpen: activeSessionForThisPeer, afterSheetDismiss: true)
                    }
                },
                onSendWakeOnLan: {
                    showMoreSheet = false
                    triggerWakeOnLan(for: device)
                },
                onConfigureWol: {
                    pendingSheetAfterMoreDismiss = .wol(device)
                    showMoreSheet = false
                },
                onConfirmRestart: {
                    showMoreSheet = false
                    requireOnline(device: device, feature: "远程重启") {
                        requestAuthorizedAction(.powerAction(.restart), for: device, activeSessionOpen: activeSessionForThisPeer, afterSheetDismiss: true)
                    }
                },
                onConfirmShutdown: {
                    showMoreSheet = false
                    requireOnline(device: device, feature: "远程关机") {
                        requestAuthorizedAction(.powerAction(.shutdown), for: device, activeSessionOpen: activeSessionForThisPeer, afterSheetDismiss: true)
                    }
                }
            )
            .presentationDetents([.medium, .large])
        }
        .sheet(item: $pendingAuthAction) { authAction in
            DeviceCredentialPromptSheet(
                deviceName: device.name,
                pendingAction: authAction,
                legacyServerMode: consoleStore.account.isLegacyServerMode && device.discoverySource == .saved,
                credentialDraft: $credentialDraft,
                onCancel: { pendingAuthAction = nil },
                onConfirm: { enteredCredential in
                    sessionCachedCredential = enteredCredential
                    pendingAuthAction = nil
                    executeAuthorizedAction(authAction, on: device, credential: enteredCredential)
                }
            )
            .presentationDetents([.height(296), .medium])
        }
        .sheet(isPresented: $showWolSheet) {
            DeviceWolConfigSheet(
                macDraft: $wolMacDraft,
                broadcastDraft: $wolBroadcastDraft,
                portDraft: $wolPortDraft,
                onCancel: { showWolSheet = false },
                onSave: {
                    let macVal = wolMacDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                    let bcastVal = wolBroadcastDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                    let portVal = Int(wolPortDraft.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 9
                    Task {
                        let ok = await consoleStore.configureWol(
                            deviceId: device.deviceId,
                            macAddress: macVal.isEmpty ? nil : macVal,
                            broadcastAddr: bcastVal.isEmpty ? nil : bcastVal,
                            port: portVal
                        )
                        if ok {
                            showWolSheet = false
                        }
                    }
                }
            )
            .presentationDetents([.medium])
        }
        .alert("重命名电脑", isPresented: $showRenameAlert) {
            TextField("输入备注名称", text: $renameDraft)
            Button("取消", role: .cancel) {}
            Button("保存") {
                let nextName = renameDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !nextName.isEmpty else { return }
                Task {
                    _ = await consoleStore.renameDevice(deviceId: device.deviceId, newName: nextName)
                }
            }
        } message: {
            Text("为「\(device.name)」设置便于区分的备注名称。")
        }
        .alert("删除设备", isPresented: $showDeleteConfirm) {
            Button("取消", role: .cancel) {}
            Button("删除", role: .destructive) {
                Task {
                    let deleted = await consoleStore.deleteDevice(deviceId: device.deviceId)
                    if deleted {
                        container.navigateBackToConsole()
                    }
                }
            }
        } message: {
            Text("确定将「\(device.name)」从设备列表中移除吗？移除后仍可通过账号同步或协助口令重新添加。")
        }
    }

    // MARK: - 详情顶栏（< 返回 + ● 在线 + 主机名 + 星标 + ⋯ 菜单）

    private func detailTopBar(
        device: DeviceItem,
        isOnline: Bool,
        canWol: Bool,
        isSessionOpen: Bool
    ) -> some View {
        HStack(spacing: 6) {
            Button {
                container.navigateBackToConsole()
            } label: {
                Image(systemName: "chevron.left")
                    .font(.system(size: 19, weight: .semibold))
                    .foregroundStyle(colors.foreground)
                    .frame(width: 44, height: 48)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("返回设备列表")

            StatusPillView(
                isOnline: isOnline,
                offlineDetail: formatRelativeOfflineTime(lastSeenEpochSecs: device.lastSeenUnixSecs)
            )

            Text(device.name)
                .font(.system(size: 17, weight: .bold))
                .foregroundStyle(colors.foreground)
                .lineLimit(1)
                .truncationMode(.tail)

            Spacer(minLength: 4)

            Button {
                Task {
                    await consoleStore.toggleFavorite(deviceId: device.deviceId)
                }
            } label: {
                Image(systemName: device.favorite ? "star.fill" : "star")
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(device.favorite ? colors.warning : colors.muted)
                    .frame(width: 40, height: 48)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(device.favorite ? "取消收藏" : "设为收藏")

            Menu {
                Button {
                    Task {
                        await consoleStore.refreshDevices()
                        if isOnline && (device.sameAccountTrusted || isSessionOpen || !sessionCachedCredential.isEmpty) {
                            let handle = isSessionOpen ? container.sessionStore.activeSessionHandle : nil
                            await consoleStore.refreshRemoteApps(for: device, credential: sessionCachedCredential, activeSessionHandle: handle)
                        }
                    }
                } label: {
                    Label("刷新状态与应用", systemImage: "arrow.clockwise")
                }

                Button {
                    renameDraft = device.name
                    showRenameAlert = true
                } label: {
                    Label("重命名电脑", systemImage: "pencil")
                }

                Button {
                    Task {
                        await consoleStore.toggleFavorite(deviceId: device.deviceId)
                    }
                } label: {
                    Label(device.favorite ? "取消收藏置顶" : "设为收藏置顶", systemImage: device.favorite ? "star.slash" : "star")
                }

                Button {
                    prepareWolSheet(for: device)
                } label: {
                    Label("配置 WoL 物理地址", systemImage: "antenna.radiowaves.left.and.right")
                }

                if !isOnline && canWol {
                    Button {
                        triggerWakeOnLan(for: device)
                    } label: {
                        Label("发送 WoL 远程开机", systemImage: "power")
                    }
                }

                Divider()

                Button(role: .destructive) {
                    showDeleteConfirm = true
                } label: {
                    Label(isSessionOpen ? "删除设备（远控中不可删）" : "删除设备", systemImage: "trash")
                }
                .disabled(isSessionOpen)
            } label: {
                Image(systemName: "ellipsis")
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(colors.foreground)
                    .rotationEffect(.degrees(90))
                    .frame(width: 44, height: 48)
                    .contentShape(Rectangle())
            }
            .accessibilityLabel("更多设备管理操作")
        }
        .padding(.leading, 4)
        .padding(.trailing, 8)
        .frame(height: CGFloat(metrics.topBarHeight))
        .background(colors.sidebar)
    }

    // MARK: - 异常回退与状态动作辅助

    private var missingDeviceFallback: some View {
        VStack(spacing: 14) {
            Text("该设备已不在列表中")
                .font(.system(size: 15, weight: .medium))
                .foregroundStyle(colors.muted)
            OutlineActionButton(title: "返回设备列表") {
                container.navigateBackToConsole()
            }
            .frame(width: 180)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(colors.sidebar.ignoresSafeArea())
    }

    private func requireOnline(device: DeviceItem, feature: String, action: () -> Void) {
        if device.status.isOnline {
            action()
        } else {
            container.showToast("「\(device.name)」当前离线，无法打开\(feature)", style: .warning)
        }
    }

    private func prepareWolSheet(for device: DeviceItem) {
        wolMacDraft = device.wolMac ?? ""
        wolBroadcastDraft = device.wolBroadcast ?? ""
        wolPortDraft = String(device.wolPort ?? 9)
        showWolSheet = true
    }

    private func triggerWakeOnLan(for device: DeviceItem) {
        Task {
            _ = await consoleStore.wakeDevice(deviceId: device.deviceId)
        }
    }

    /// 统一校验设备连接授权条件：同账号受信任设备或已有该机活跃会话直通执行，否则弹出轻量凭据输入框。
    private func requestAuthorizedAction(
        _ action: PendingAuthenticatedDeviceAction,
        for device: DeviceItem,
        activeSessionOpen: Bool,
        afterSheetDismiss: Bool = false
    ) {
        if device.sameAccountTrusted || activeSessionOpen {
            executeAuthorizedAction(action, on: device, credential: "")
            return
        }
        if afterSheetDismiss {
            pendingSheetAfterMoreDismiss = .auth(action)
        } else {
            credentialDraft = sessionCachedCredential
            pendingAuthAction = action
        }
    }

    private func executeAuthorizedAction(
        _ action: PendingAuthenticatedDeviceAction,
        on device: DeviceItem,
        credential: String
    ) {
        Task {
            switch action {
            case .enterDesktop(let viewOnly):
                await container.startDeviceSession(device, viewOnly: viewOnly, credential: credential)
            case .launchApp(let app):
                await container.launchQuickAppAndEnterSession(app, on: device, credential: credential)
            case .openTool(let kind):
                await container.openStandaloneTool(kind, for: device, credential: credential)
            case .powerAction(let powerKind):
                _ = await container.sendDevicePowerAction(device: device, action: powerKind, credential: credential)
            case .refreshApps:
                let handle = container.hasReusableActiveSession(for: device) ? container.sessionStore.activeSessionHandle : nil
                await consoleStore.refreshRemoteApps(for: device, credential: credential, activeSessionHandle: handle)
            }
        }
    }
}
#endif
