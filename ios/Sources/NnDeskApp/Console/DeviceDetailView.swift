// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import NnDeskIOSCore
import SwiftUI

/// 1:1 对照 `uu_kv_ios.png` 的独立设备详情页：
/// - 顶栏：`<` 返回 + `● 在线` 胶囊 + 粗体主机名 + 收藏星标 + `⋯` 菜单；
/// - 一体化大卡片：上半 Win11 蓝色丝带流光画布悬浮 `进入桌面 ›`，下半一体动作条（iPhone 4 格 / iPad 宽视口 5 格含端口映射）；
/// - 下方紧接 `QuickLaunchGridSection`（iPhone 4 列 / iPad 6 列）。
public struct DeviceDetailView: View {
    @Environment(\.nnDeskColors) private var colors
    @Environment(\.nnDeskMetrics) private var metrics
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass

    @Bindable private var container: AppContainer
    private let deviceId: String

    @State private var showMoreSheet: Bool = false
    @State private var showRenameAlert: Bool = false
    @State private var showWolSheet: Bool = false
    @State private var showDeleteConfirm: Bool = false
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
                        unifiedHeroAndActionCard(
                            device: device,
                            isOnline: isOnline,
                            canWol: canWol,
                            activeSessionOpen: activeSessionForThisPeer,
                            heroHeight: heroHeight,
                            showFiveStrip: showFiveStrip
                        )

                        QuickLaunchGridSection(
                            device: device,
                            appsState: consoleStore.appsState(for: device.deviceId),
                            columns: gridColumns,
                            onRefreshApps: {
                                guard isOnline else {
                                    container.showToast("「\(device.name)」当前离线，上线后即可同步应用列表", style: .warning)
                                    return
                                }
                                Task {
                                    await consoleStore.refreshRemoteApps(for: device)
                                }
                            },
                            onLaunchApp: { app in
                                guard isOnline else {
                                    container.showToast("「\(device.name)」当前离线，无法启动「\(app.name)」", style: .warning)
                                    return
                                }
                                Task {
                                    _ = await consoleStore.launchQuickApp(app, on: device)
                                    await container.startDeviceSession(device, viewOnly: false)
                                }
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
        .sheet(isPresented: $showMoreSheet) {
            DeviceMoreActionsSheet(
                device: device,
                onDismiss: { showMoreSheet = false },
                onOpenPortForward: {
                    showMoreSheet = false
                    requireOnline(device: device, feature: "端口映射") {
                        Task { await container.openStandaloneTool(.portForward, for: device) }
                    }
                },
                onLockRemoteDesktop: {
                    showMoreSheet = false
                    requireOnline(device: device, feature: "远程锁屏") {
                        Task {
                            _ = await consoleStore.sendDevicePowerAction(device: device, action: .lockScreen)
                        }
                    }
                },
                onSendWakeOnLan: {
                    showMoreSheet = false
                    triggerWakeOnLan(for: device)
                },
                onConfigureWol: {
                    showMoreSheet = false
                    prepareWolSheet(for: device)
                },
                onConfirmRestart: {
                    showMoreSheet = false
                    requireOnline(device: device, feature: "远程重启") {
                        Task {
                            _ = await consoleStore.sendDevicePowerAction(device: device, action: .restart)
                        }
                    }
                },
                onConfirmShutdown: {
                    showMoreSheet = false
                    requireOnline(device: device, feature: "远程关机") {
                        Task {
                            _ = await consoleStore.sendDevicePowerAction(device: device, action: .shutdown)
                        }
                    }
                }
            )
            .presentationDetents([.medium, .large])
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
                        if isOnline {
                            await consoleStore.refreshRemoteApps(for: device)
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

            Spacer(minLength: 0)
        }
        .padding(.leading, 4)
        .padding(.trailing, 8)
        .frame(height: CGFloat(metrics.topBarHeight))
        .background(colors.sidebar)
    }

    // MARK: - 一体化预览大卡片 + 4/5 格自适应动作条

    private func unifiedHeroAndActionCard(
        device: DeviceItem,
        isOnline: Bool,
        canWol: Bool,
        activeSessionOpen: Bool,
        heroHeight: CGFloat,
        showFiveStrip: Bool
    ) -> some View {
        let cardShape = RoundedRectangle(cornerRadius: 12, style: .continuous)

        return VStack(spacing: 0) {
            HeroBloomCanvas(
                isOnline: isOnline,
                activeSessionOpen: activeSessionOpen,
                canWakeOnLan: canWol,
                previewHeight: heroHeight,
                topCornerRadius: 12,
                onEnterDesktop: {
                    Task {
                        await container.startDeviceSession(device, viewOnly: false)
                    }
                },
                onReturnActiveSession: {
                    container.returnToActiveSession()
                },
                onWakeDevice: {
                    triggerWakeOnLan(for: device)
                },
                onConfigureWol: {
                    prepareWolSheet(for: device)
                }
            )

            Rectangle()
                .fill(colors.border)
                .frame(height: 1)

            HStack(spacing: 0) {
                ActionStripCell(systemImage: "folder", label: "文件传输", dimmed: !isOnline) {
                    requireOnline(device: device, feature: "文件传输") {
                        Task { await container.openStandaloneTool(.fileTransfer, for: device) }
                    }
                }

                verticalActionDivider

                ActionStripCell(systemImage: "play.tv", label: "观看模式", dimmed: !isOnline) {
                    requireOnline(device: device, feature: "观看模式") {
                        Task { await container.startDeviceSession(device, viewOnly: true) }
                    }
                }

                verticalActionDivider

                ActionStripCell(systemImage: "terminal", label: "终端", dimmed: !isOnline) {
                    requireOnline(device: device, feature: "终端") {
                        Task { await container.openStandaloneTool(.terminal, for: device) }
                    }
                }

                if showFiveStrip {
                    verticalActionDivider

                    ActionStripCell(systemImage: "arrow.left.arrow.right", label: "端口映射", dimmed: !isOnline) {
                        requireOnline(device: device, feature: "端口映射") {
                            Task { await container.openStandaloneTool(.portForward, for: device) }
                        }
                    }
                }

                verticalActionDivider

                ActionStripCell(systemImage: "square.grid.2x2", label: "更多", dimmed: false) {
                    showMoreSheet = true
                }
            }
            .frame(height: 60)
            .background(colors.surface)
        }
        .clipShape(cardShape)
        .overlay(cardShape.strokeBorder(colors.border, lineWidth: 1))
    }

    private var verticalActionDivider: some View {
        Rectangle()
            .fill(colors.border)
            .frame(width: 1, height: 26)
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
}
#endif
