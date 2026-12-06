// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import NnDeskIOSCore
import NnDeskIOSPlatform
import SwiftUI

/// Tab 3「我的」与设置页：
/// - 自建 `nndesk-server` 登录/注册/连通测速/一键同步/二次确认登出吊销凭证；
/// - 外观主题、减动效、默认操控模式与远控会话偏好；
/// - 中继传输策略、点击一键复制本机主控标识与 `ShareLink` 导出诊断日志。
@MainActor
public struct ProfileSettingsTabView: View {
    @Environment(\.nnDeskColors) private var colors

    @Bindable private var container: AppContainer

    @State private var isRegisterMode: Bool = false
    @State private var showLogoutConfirm: Bool = false

    public init(container: AppContainer) {
        self.container = container
    }

    private var store: ConsoleStore {
        container.consoleStore
    }

    private var customRelayTextBinding: Binding<String> {
        Binding(
            get: { store.settings.customRelayUrls.first ?? "" },
            set: { nextUrl in
                let trimmed = nextUrl.trimmingCharacters(in: .whitespacesAndNewlines)
                store.updateSettings { prefs in
                    prefs.customRelayUrls = trimmed.isEmpty ? [] : [trimmed]
                }
            }
        )
    }

    public var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                accountSyncCard
                interactionPreferencesCard
                networkAndDiagnosticsCard

                Text("nnDesk iOS v\(store.appVersion)")
                    .font(.system(size: 12))
                    .foregroundStyle(colors.subtle)
                    .padding(.top, 4)
                    .padding(.bottom, 8)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 14)
        }
        .alert("退出登录并吊销凭证", isPresented: $showLogoutConfirm) {
            Button("取消", role: .cancel) {}
            Button("退出登录", role: .destructive) {
                Task {
                    _ = await store.logoutAccount()
                }
            }
        } message: {
            Text("退出后将立即通知服务端吊销本台 iOS 设备的同账号免密信任凭证，后续连接需重新验证。")
        }
    }

    // MARK: - 1. 自建服务器与账号同步卡

    private var accountSyncCard: some View {
        let cardShape = RoundedRectangle(cornerRadius: 12, style: .continuous)
        let fieldShape = RoundedRectangle(cornerRadius: 8, style: .continuous)

        return VStack(alignment: .leading, spacing: 12) {
            Text("自建服务器与账号同步")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(colors.foreground)

            if store.account.signedIn {
                VStack(alignment: .leading, spacing: 5) {
                    Text(store.account.username ?? "已登录用户")
                        .font(.system(size: 16, weight: .bold))
                        .foregroundStyle(colors.foreground)

                    Text(store.account.serverUrl)
                        .font(.system(size: 12, design: .monospaced))
                        .foregroundStyle(colors.muted)
                        .lineLimit(1)

                    Text("已同步 \(store.account.syncedHostCount) 台受控电脑 · \(store.account.syncSummary)")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(colors.success)
                }
                .padding(12)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(fieldShape.fill(colors.surfaceSubtle))
                .overlay(fieldShape.strokeBorder(colors.border, lineWidth: 1))

                HStack(spacing: 10) {
                    OutlineActionButton(
                        title: store.isAccountBusy ? "同步中…" : "立即同步",
                        systemImage: "arrow.triangle.2.circlepath",
                        isDisabled: store.isAccountBusy
                    ) {
                        Task {
                            await store.syncAccountDevices()
                        }
                    }

                    OutlineActionButton(
                        title: "退出登录",
                        isDanger: true,
                        isDisabled: store.isAccountBusy
                    ) {
                        showLogoutConfirm = true
                    }
                }
            } else {
                HStack(spacing: 8) {
                    TextField(
                        "自建服务器地址（如 http://192.168.1.10:8080）",
                        text: Binding(
                            get: { store.serverUrlDraft },
                            set: { store.serverUrlDraft = $0 }
                        )
                    )
                    .font(.system(size: 13, design: .monospaced))
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .foregroundStyle(colors.foreground)
                    .padding(.horizontal, 12)
                    .frame(minHeight: 48)
                    .background(fieldShape.fill(colors.surfaceSubtle))
                    .overlay(fieldShape.strokeBorder(colors.borderStrong, lineWidth: 1))

                    Button {
                        Task {
                            await store.probeServer()
                        }
                    } label: {
                        Text(store.isProbingServer ? "测速中" : "测试连通")
                            .font(.system(size: 13, weight: .medium))
                            .foregroundStyle(store.isProbingServer ? colors.subtle : colors.accent)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 48)
                            .background(fieldShape.fill(colors.surface))
                            .overlay(fieldShape.strokeBorder(colors.borderStrong, lineWidth: 1))
                            .contentShape(fieldShape)
                    }
                    .buttonStyle(.plain)
                    .disabled(store.isProbingServer || store.serverUrlDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }

                if let probe = store.serverProbe {
                    Text("连通正常 · \(probe.latencyMs) ms · v\(probe.serverVersion) · 中继 \(probe.relayStatus)")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(colors.success)
                }

                TextField(
                    "账号用户名",
                    text: Binding(
                        get: { store.usernameDraft },
                        set: { store.usernameDraft = $0 }
                    )
                )
                .font(.system(size: 14))
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .foregroundStyle(colors.foreground)
                .padding(.horizontal, 12)
                .frame(minHeight: 48)
                .background(fieldShape.fill(colors.surfaceSubtle))
                .overlay(fieldShape.strokeBorder(colors.borderStrong, lineWidth: 1))

                SecureField(
                    "登录密码",
                    text: Binding(
                        get: { store.passwordDraft },
                        set: { store.passwordDraft = $0 }
                    )
                )
                .font(.system(size: 14))
                .foregroundStyle(colors.foreground)
                .padding(.horizontal, 12)
                .frame(minHeight: 48)
                .background(fieldShape.fill(colors.surfaceSubtle))
                .overlay(fieldShape.strokeBorder(colors.borderStrong, lineWidth: 1))

                if isRegisterMode {
                    TextField(
                        "注册邀请码（服务端未开启可留空）",
                        text: Binding(
                            get: { store.inviteCodeDraft },
                            set: { store.inviteCodeDraft = $0 }
                        )
                    )
                    .font(.system(size: 13, design: .monospaced))
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .foregroundStyle(colors.foreground)
                    .padding(.horizontal, 12)
                    .frame(minHeight: 48)
                    .background(fieldShape.fill(colors.surfaceSubtle))
                    .overlay(fieldShape.strokeBorder(colors.borderStrong, lineWidth: 1))
                }

                if let err = store.accountError, !err.isEmpty {
                    Text(err)
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(colors.danger)
                }

                PrimaryActionButton(
                    title: store.isAccountBusy
                        ? "正在验证…"
                        : (isRegisterMode ? "注册并同步电脑" : "登录并同步电脑"),
                    isLoading: store.isAccountBusy,
                    isDisabled: store.serverUrlDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
                        store.usernameDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
                        store.passwordDraft.isEmpty
                ) {
                    Task {
                        _ = isRegisterMode ? await store.registerAccount() : await store.loginAccount()
                    }
                }

                HStack {
                    Text("不登录账号也可使用局域网与口令协助")
                        .font(.system(size: 12))
                        .foregroundStyle(colors.subtle)

                    Spacer()

                    Button {
                        isRegisterMode.toggle()
                    } label: {
                        Text(isRegisterMode ? "已有账号？去登录" : "注册新账号")
                            .font(.system(size: 13, weight: .semibold))
                            .foregroundStyle(colors.accent)
                            .frame(minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }
            }
        }
        .padding(16)
        .background(cardShape.fill(colors.surface))
        .overlay(cardShape.strokeBorder(colors.border, lineWidth: 1))
    }

    // MARK: - 2. 远控与交互默认偏好卡

    private var interactionPreferencesCard: some View {
        let cardShape = RoundedRectangle(cornerRadius: 12, style: .continuous)

        return VStack(alignment: .leading, spacing: 12) {
            Text("远控与交互偏好")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(colors.foreground)

            VStack(alignment: .leading, spacing: 6) {
                Text("外观主题")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(colors.muted)

                SegmentedPreferencePicker(
                    items: NnDeskThemeMode.allCases,
                    selected: store.settings.themeMode,
                    label: \.displayTitle
                ) { nextMode in
                    store.updateSettings { $0.themeMode = nextMode }
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                Text("默认操控模式")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(colors.muted)

                SegmentedPreferencePicker(
                    items: [SessionInteractionMode.mousePointer, .directTouch],
                    selected: store.settings.defaultInteractionMode == .directTouch ? .directTouch : .mousePointer,
                    label: { $0 == .mousePointer ? "鼠标指针（推荐）" : "触屏直点" }
                ) { mode in
                    store.updateSettings { $0.defaultInteractionMode = mode }
                }
            }

            Rectangle()
                .fill(colors.border)
                .frame(height: 1)

            PreferenceToggleRow(
                title: "进入远控自动横屏",
                subtitle: "进入桌面自动旋转横屏全画幅，退出恢复竖屏",
                isOn: Binding(
                    get: { store.settings.defaultLandscape },
                    set: { val in store.updateSettings { $0.defaultLandscape = val } }
                )
            )

            PreferenceToggleRow(
                title: "进入远控默认开启声音",
                subtitle: "连接成功后实时播放被控电脑超低延迟 Opus 音频",
                isOn: Binding(
                    get: { store.settings.audioEnabled },
                    set: { val in store.updateSettings { $0.audioEnabled = val } }
                )
            )

            PreferenceToggleRow(
                title: "聚焦口令框自动识别剪贴板",
                subtitle: "仅在主动点按聚焦连接框时读取一次，绝不后台静默轮询",
                isOn: Binding(
                    get: { store.settings.autoReadClipboardAssist },
                    set: { val in store.updateSettings { $0.autoReadClipboardAssist = val } }
                )
            )

            PreferenceToggleRow(
                title: "减少动态效果",
                subtitle: "关闭页面与面板过渡动画，采用瞬时切换",
                isOn: Binding(
                    get: { store.settings.reduceMotion },
                    set: { val in store.updateSettings { $0.reduceMotion = val } }
                )
            )
        }
        .padding(16)
        .background(cardShape.fill(colors.surface))
        .overlay(cardShape.strokeBorder(colors.border, lineWidth: 1))
    }

    // MARK: - 3. 网络、安全与诊断分组卡

    private var networkAndDiagnosticsCard: some View {
        let cardShape = RoundedRectangle(cornerRadius: 12, style: .continuous)
        let fieldShape = RoundedRectangle(cornerRadius: 8, style: .continuous)
        let endpointReady = !store.localEndpointId.isEmpty

        return VStack(alignment: .leading, spacing: 12) {
            Text("网络与诊断")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(colors.foreground)

            VStack(alignment: .leading, spacing: 6) {
                Text("中继传输策略")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(colors.muted)

                SegmentedPreferencePicker(
                    items: RelayRoutingMode.allCases,
                    selected: store.settings.relayMode,
                    label: { mode in
                        switch mode {
                        case .defaultPublic: "自动 P2P/中继"
                        case .directOnly: "仅直连"
                        case .customServer: "私有中继"
                        }
                    }
                ) { nextRelay in
                    store.updateSettings { $0.relayMode = nextRelay }
                }
            }

            if store.settings.relayMode == .customServer {
                TextField("自定义 iroh-relay 地址（https://relay.example.com）", text: customRelayTextBinding)
                    .font(.system(size: 13, design: .monospaced))
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .foregroundStyle(colors.foreground)
                    .padding(.horizontal, 12)
                    .frame(minHeight: 48)
                    .background(fieldShape.fill(colors.surfaceSubtle))
                    .overlay(fieldShape.strokeBorder(colors.borderStrong, lineWidth: 1))
            }

            Rectangle()
                .fill(colors.border)
                .frame(height: 1)

            // 点击一键复制本机主控节点标识
            Button {
                guard endpointReady else { return }
                IosPasteboardBridge.writePlainText(store.localEndpointId)
                container.showToast("已复制本机主控节点标识", style: .success)
            } label: {
                HStack {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("本机主控节点标识（点击复制）")
                            .font(.system(size: 14, weight: .medium))
                            .foregroundStyle(colors.foreground)

                        Text(endpointReady ? shortenEndpointPreview(store.localEndpointId) : "正在初始化加密节点密钥…")
                            .font(.system(size: 12, design: .monospaced))
                            .foregroundStyle(colors.subtle)
                            .lineLimit(1)
                    }

                    Spacer()

                    Text("复制")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(endpointReady ? colors.accent : colors.subtle)
                }
                .frame(minHeight: 48)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(!endpointReady)

            // 原生 ShareLink 导出脱敏诊断日志
            ShareLink(
                item: store.exportDiagnosticLogs(),
                preview: SharePreview("nnDesk iOS 诊断日志")
            ) {
                HStack(spacing: 6) {
                    Image(systemName: "square.and.arrow.up")
                        .font(.system(size: 14, weight: .medium))
                    Text("导出并分享诊断日志")
                        .font(.system(size: 14, weight: .medium))
                }
                .foregroundStyle(colors.foreground)
                .frame(maxWidth: .infinity, minHeight: 48)
                .background(fieldShape.fill(colors.surface))
                .overlay(fieldShape.strokeBorder(colors.borderStrong, lineWidth: 1))
                .contentShape(fieldShape)
            }
            .buttonStyle(.plain)
        }
        .padding(16)
        .background(cardShape.fill(colors.surface))
        .overlay(cardShape.strokeBorder(colors.border, lineWidth: 1))
    }

    private func shortenEndpointPreview(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count > 16 else { return trimmed }
        return "\(trimmed.prefix(8))…\(trimmed.suffix(6))"
    }
}
#endif
