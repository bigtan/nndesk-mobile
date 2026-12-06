// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import NnDeskIOSCore
import SwiftUI

/// 1:1 对照 `uu_kv_ios.png` 的设备详情页「快速启动」应用网格区块：
/// - 顶栏：左侧粗体 `快速启动` + 右侧 `[⊞ 刷新应用]` 胶囊；
/// - 自适应列数：iPhone 紧凑视口 4 列，iPad 或宽屏视口自动升格为 6 列；
/// - 10 类主题化渐变圆角图标、点击直拉远端应用进桌面、`+ 添加应用` 表单弹窗与长按移除自定义应用。
@MainActor
public struct QuickLaunchGridSection: View {
    @Environment(\.nnDeskColors) private var colors
    @Environment(\.nnDeskMotion) private var motion

    public let device: DeviceItem
    public let appsState: DeviceAppsState
    public let columns: Int
    public let autoRefreshOnAppear: Bool
    public let onRefreshApps: () -> Void
    public let onLaunchApp: (RemoteAppItem) -> Void
    public let onAddCustomApp: (RemoteAppItem) -> Void
    public let onRemoveCustomApp: (RemoteAppItem) -> Void

    @State private var showAddSheet: Bool = false
    @State private var pendingRemoveItem: RemoteAppItem?
    @State private var draftAppName: String = ""
    @State private var draftExePath: String = ""
    @State private var draftArgsText: String = ""

    public init(
        device: DeviceItem,
        appsState: DeviceAppsState,
        columns: Int,
        autoRefreshOnAppear: Bool = true,
        onRefreshApps: @escaping () -> Void,
        onLaunchApp: @escaping (RemoteAppItem) -> Void,
        onAddCustomApp: @escaping (RemoteAppItem) -> Void,
        onRemoveCustomApp: @escaping (RemoteAppItem) -> Void
    ) {
        self.device = device
        self.appsState = appsState
        self.columns = columns
        self.autoRefreshOnAppear = autoRefreshOnAppear
        self.onRefreshApps = onRefreshApps
        self.onLaunchApp = onLaunchApp
        self.onAddCustomApp = onAddCustomApp
        self.onRemoveCustomApp = onRemoveCustomApp
    }

    private enum GridSlot: Identifiable {
        case app(RemoteAppItem)
        case addButton

        var id: String {
            switch self {
            case .app(let item): "app:\(item.id)"
            case .addButton: "action:add_custom_app"
            }
        }
    }

    private var isOnline: Bool {
        device.status.isOnline
    }

    private var safeColumns: Int {
        min(max(columns, 3), 6)
    }

    private var gridSlots: [GridSlot] {
        appsState.mergedApps.map(GridSlot.app) + [.addButton]
    }

    private var gridColumnItems: [GridItem] {
        Array(repeating: GridItem(.flexible(), spacing: 10, alignment: .top), count: safeColumns)
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            sectionHeader

            if appsState.mergedApps.isEmpty {
                emptyAppsGuideBanner
            }

            LazyVGrid(columns: gridColumnItems, spacing: 16) {
                ForEach(gridSlots) { slot in
                    switch slot {
                    case .app(let item):
                        appTileView(item: item)
                    case .addButton:
                        addCustomTileView
                    }
                }
            }
        }
        .task(id: "\(device.deviceId)-\(isOnline)-\(autoRefreshOnAppear)") {
            if autoRefreshOnAppear && isOnline && !appsState.hasLoadedOnce && !appsState.loading {
                onRefreshApps()
            }
        }
        .sheet(isPresented: $showAddSheet) {
            addCustomAppSheet
                .presentationDetents([.medium, .large])
        }
        .alert(
            "移除自定义应用",
            isPresented: Binding(
                get: { pendingRemoveItem != nil },
                set: { if !$0 { pendingRemoveItem = nil } }
            )
        ) {
            Button("取消", role: .cancel) {
                pendingRemoveItem = nil
            }
            Button("移除", role: .destructive) {
                if let target = pendingRemoveItem {
                    onRemoveCustomApp(target)
                }
                pendingRemoveItem = nil
            }
        } message: {
            Text("确定从快速启动网格中移除「\(pendingRemoveItem?.name ?? "")」吗？远端电脑上的原程序不受影响。")
        }
    }

    // MARK: - 标题行与 [⊞ 刷新应用] 胶囊

    private var sectionHeader: some View {
        HStack {
            Text("快速启动")
                .font(.system(size: 16, weight: .bold))
                .foregroundStyle(colors.foreground)

            Spacer()

            Button(action: onRefreshApps) {
                HStack(spacing: 5) {
                    Image(systemName: appsState.loading ? "arrow.clockwise" : "square.grid.2x2")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(colors.muted)
                        .rotationEffect(.degrees(appsState.loading && motion.motionAllowed ? 360 : 0))
                        .animation(
                            appsState.loading && motion.motionAllowed
                                ? .linear(duration: 0.8).repeatForever(autoreverses: false)
                                : .default,
                            value: appsState.loading
                        )

                    Text(appsState.loading ? "同步中…" : "刷新应用")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(colors.foreground)
                }
                .padding(.horizontal, 11)
                .frame(height: 30)
                .background(
                    Capsule(style: .continuous)
                        .fill(colors.surface)
                )
                .overlay(
                    Capsule(style: .continuous)
                        .strokeBorder(colors.border, lineWidth: 1)
                )
                .frame(minHeight: 48)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("刷新远端应用列表")
        }
    }

    private var emptyAppsGuideBanner: some View {
        let shape = RoundedRectangle(cornerRadius: 8, style: .continuous)
        let text: String = {
            if appsState.loading {
                return "正在同步电脑已安装应用列表…"
            }
            if !isOnline {
                return "电脑当前离线，上线后点击「刷新应用」即可加载桌面程序；也可提前添加自定义启动路径。"
            }
            if let err = appsState.errorMessage, !err.isEmpty {
                return "\(err)，可点击「刷新应用」重试或手动添加启动路径。"
            }
            return "点击右上角「刷新应用」同步电脑程序，或点击下方加号添加自定义可执行路径。"
        }()

        return Text(text)
            .font(.system(size: 12))
            .foregroundStyle(colors.muted)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 12)
            .padding(.vertical, 9)
            .background(shape.fill(colors.surface))
            .overlay(shape.strokeBorder(colors.border, lineWidth: 1))
    }

    // MARK: - 10 类渐变应用磁贴与末尾添加瓦片

    private func appTileView(item: RemoteAppItem) -> some View {
        let iconColors = colors.remoteAppIconColors(category: item.category)
        let effectiveOpacity: Double = isOnline ? 1.0 : 0.56
        let isLaunching = appsState.launchingAppKey == item.stableKey
        let tileShape = RoundedRectangle(cornerRadius: 14, style: .continuous)

        return Button {
            onLaunchApp(item)
        } label: {
            VStack(spacing: 7) {
                ZStack {
                    tileShape
                        .fill(
                            LinearGradient(
                                colors: [
                                    iconColors.background.opacity(0.86 * effectiveOpacity),
                                    iconColors.background.opacity(effectiveOpacity),
                                ],
                                startPoint: .topLeading,
                                endPoint: .bottomTrailing
                            )
                        )

                    tileShape
                        .strokeBorder(colors.primaryForeground.opacity(0.18), lineWidth: 1)

                    if isLaunching {
                        ProgressView()
                            .tint(iconColors.foreground)
                            .controlSize(.small)
                    } else {
                        Image(systemName: symbolName(for: item.category))
                            .font(.system(size: 22, weight: .semibold))
                            .foregroundStyle(iconColors.foreground.opacity(effectiveOpacity))
                    }
                }
                .frame(width: 52, height: 52)

                Text(item.name)
                    .font(.system(size: 12))
                    .foregroundStyle(colors.foreground.opacity(effectiveOpacity))
                    .lineLimit(1)
                    .truncationMode(.tail)
                    .frame(maxWidth: .infinity)
            }
            .padding(.vertical, 4)
            .frame(minWidth: 48, minHeight: 78)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .contextMenu {
            Button {
                onLaunchApp(item)
            } label: {
                Label("启动并进入桌面", systemImage: "play.fill")
            }

            if item.isCustom {
                Button(role: .destructive) {
                    pendingRemoveItem = item
                } label: {
                    Label("移除自定义应用", systemImage: "trash")
                }
            }
        }
    }

    private var addCustomTileView: some View {
        Button {
            draftAppName = ""
            draftExePath = ""
            draftArgsText = ""
            showAddSheet = true
        } label: {
            VStack(spacing: 7) {
                ZStack {
                    Circle()
                        .fill(colors.hover)
                    Circle()
                        .strokeBorder(colors.borderStrong, lineWidth: 1)
                    Image(systemName: "plus")
                        .font(.system(size: 21, weight: .medium))
                        .foregroundStyle(colors.muted)
                }
                .frame(width: 52, height: 52)

                Text("添加应用")
                    .font(.system(size: 12))
                    .foregroundStyle(colors.muted)
                    .lineLimit(1)
                    .frame(maxWidth: .infinity)
            }
            .padding(.vertical, 4)
            .frame(minWidth: 48, minHeight: 78)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("添加自定义应用")
    }

    // MARK: - 添加自定义启动路径表单 Sheet

    private var addCustomAppSheet: some View {
        let trimmedName = draftAppName.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedPath = draftExePath.trimmingCharacters(in: .whitespacesAndNewlines)
        let canSubmit = !trimmedName.isEmpty && !trimmedPath.isEmpty
        let fieldShape = RoundedRectangle(cornerRadius: 8, style: .continuous)

        return NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text("配置远端电脑上的程序显示名称与可执行文件完整路径，点击磁贴即可直拉该程序并进入远程桌面。")
                        .font(.system(size: 13))
                        .foregroundStyle(colors.muted)

                    VStack(alignment: .leading, spacing: 6) {
                        Text("应用显示名称")
                            .font(.system(size: 12, weight: .medium))
                            .foregroundStyle(colors.muted)

                        TextField("例如：VS Code / Steam / 剪映", text: $draftAppName)
                            .font(.system(size: 14))
                            .foregroundStyle(colors.foreground)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 48)
                            .background(fieldShape.fill(colors.surfaceSubtle))
                            .overlay(fieldShape.strokeBorder(colors.borderStrong, lineWidth: 1))
                    }

                    VStack(alignment: .leading, spacing: 6) {
                        Text("远端可执行文件路径")
                            .font(.system(size: 12, weight: .medium))
                            .foregroundStyle(colors.muted)

                        TextField("例如：C:\\Windows\\notepad.exe", text: $draftExePath)
                            .font(.system(size: 13, design: .monospaced))
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .foregroundStyle(colors.foreground)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 48)
                            .background(fieldShape.fill(colors.surfaceSubtle))
                            .overlay(fieldShape.strokeBorder(colors.borderStrong, lineWidth: 1))
                    }

                    VStack(alignment: .leading, spacing: 6) {
                        Text("启动参数（可选，以空格分隔）")
                            .font(.system(size: 12, weight: .medium))
                            .foregroundStyle(colors.muted)

                        TextField("留空则默认无参启动", text: $draftArgsText)
                            .font(.system(size: 13, design: .monospaced))
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .foregroundStyle(colors.foreground)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 48)
                            .background(fieldShape.fill(colors.surfaceSubtle))
                            .overlay(fieldShape.strokeBorder(colors.borderStrong, lineWidth: 1))
                    }

                    PrimaryActionButton(title: "保存到快速启动", isDisabled: !canSubmit) {
                        let parsedArgs = draftArgsText
                            .split(whereSeparator: \.isWhitespace)
                            .map(String.init)
                        let newItem = RemoteAppItem(
                            name: trimmedName,
                            executablePath: trimmedPath,
                            args: parsedArgs,
                            isCustom: true
                        )
                        onAddCustomApp(newItem)
                        showAddSheet = false
                    }
                    .padding(.top, 4)
                }
                .padding(18)
            }
            .background(colors.surface.ignoresSafeArea())
            .navigationTitle("添加快速启动应用")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") {
                        showAddSheet = false
                    }
                }
            }
        }
    }

    private func symbolName(for category: RemoteAppCategory) -> String {
        switch category {
        case .browser: "globe"
        case .terminal: "terminal.fill"
        case .codeIde: "chevron.left.forwardslash.chevron.right"
        case .game: "gamecontroller.fill"
        case .fileExplorer: "folder.fill"
        case .officeDoc: "doc.text.fill"
        case .mediaCreative: "play.rectangle.fill"
        case .chatSocial: "bubble.left.and.bubble.right.fill"
        case .systemTool: "slider.horizontal.3"
        case .genericApp: "square.grid.2x2.fill"
        }
    }
}
#endif
