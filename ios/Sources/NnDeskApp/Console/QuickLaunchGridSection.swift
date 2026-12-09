// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import NnDeskIOSCore
import SwiftUI

/// 设备详情页「快速启动」应用网格区块：
/// - 顶栏：左侧粗体 `快速启动` + 运行中计数 + 右侧 `[⊞ 刷新应用]` 胶囊；
/// - 顶部搜索框：支持中文全拼（`weixin`）、拼音首字母（`wx` 搜微信）、英文名与当前打开窗口标题实时检索；
/// - 运行中置顶与徽标：`isRunning == true` 的应用稳定置顶并在磁贴右上角展示鲜明在线绿点；
/// - 自适应列数：iPhone 紧凑视口 4 列，iPad 或宽屏视口自动升格为 6 列。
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
    @State private var searchQuery: String = ""
    @FocusState private var isSearchFieldFocused: Bool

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

    private var mergedApps: [RemoteAppItem] {
        appsState.mergedApps
    }

    private var filteredApps: [RemoteAppItem] {
        RemoteAppSearchFilter.filter(mergedApps, query: searchQuery)
    }

    private var trimmedSearchQuery: String {
        searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private var gridSlots: [GridSlot] {
        if trimmedSearchQuery.isEmpty {
            return filteredApps.map(GridSlot.app) + [.addButton]
        }
        return filteredApps.map(GridSlot.app)
    }

    private var gridColumnItems: [GridItem] {
        Array(repeating: GridItem(.flexible(), spacing: 10, alignment: .top), count: safeColumns)
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            sectionHeader

            if !mergedApps.isEmpty || !searchQuery.isEmpty {
                searchBar
            }

            if mergedApps.isEmpty {
                emptyAppsGuideBanner
            } else if filteredApps.isEmpty && !trimmedSearchQuery.isEmpty {
                emptySearchMatchBanner
            }

            if !gridSlots.isEmpty {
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
        }
        .task(id: "\(device.deviceId)-\(isOnline)-\(autoRefreshOnAppear)") {
            if autoRefreshOnAppear && isOnline && !appsState.hasLoadedOnce && !appsState.loading {
                onRefreshApps()
            }
        }
        .sheet(isPresented: $showAddSheet) {
            QuickLaunchAddAppSheet(isPresented: $showAddSheet, onSubmit: onAddCustomApp)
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
        let runningCount = mergedApps.filter(\.isRunning).count

        return HStack(spacing: 8) {
            Text("快速启动")
                .font(.system(size: 16, weight: .bold))
                .foregroundStyle(colors.foreground)

            if runningCount > 0 {
                HStack(spacing: 4) {
                    Circle()
                        .fill(colors.successDot)
                        .frame(width: 6, height: 6)
                    Text("\(runningCount) 项运行中")
                        .font(.system(size: 11, weight: .medium))
                        .foregroundStyle(colors.muted)
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 3)
                .background(Capsule(style: .continuous).fill(colors.surfaceSubtle))
            }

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
                .background(Capsule(style: .continuous).fill(colors.surface))
                .overlay(Capsule(style: .continuous).strokeBorder(colors.border, lineWidth: 1))
                .frame(minHeight: 48)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("刷新远端应用列表")
        }
    }

    // MARK: - 顶部拼音 / 首字母 / 窗口标题搜索框

    private var searchBar: some View {
        let shape = RoundedRectangle(cornerRadius: 8, style: .continuous)

        return HStack(spacing: 8) {
            Image(systemName: "magnifyingglass")
                .font(.system(size: 14, weight: .medium))
                .foregroundStyle(colors.muted)
                .padding(.leading, 12)

            TextField("搜索应用（支持全拼/首字母，如 wx 搜微信）", text: $searchQuery)
                .font(.system(size: 14))
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .submitLabel(.search)
                .focused($isSearchFieldFocused)
                .onSubmit {
                    isSearchFieldFocused = false
                }
                .foregroundStyle(colors.foreground)
                .frame(minHeight: 48)

            if !searchQuery.isEmpty {
                Button {
                    searchQuery = ""
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .font(.system(size: 15))
                        .foregroundStyle(colors.subtle)
                        .frame(width: 48, height: 48)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("清空应用搜索词")
            }
        }
        .background(shape.fill(colors.surface))
        .overlay(shape.strokeBorder(colors.borderStrong, lineWidth: 1))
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

    private var emptySearchMatchBanner: some View {
        let shape = RoundedRectangle(cornerRadius: 8, style: .continuous)
        return HStack(spacing: 8) {
            Text("未找到匹配「\(trimmedSearchQuery)」的应用")
                .font(.system(size: 12))
                .foregroundStyle(colors.muted)
                .frame(maxWidth: .infinity, alignment: .leading)

            Button {
                searchQuery = ""
                isSearchFieldFocused = false
            } label: {
                Text("清空搜索")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(colors.accent)
                    .lineLimit(1)
                    .fixedSize(horizontal: true, vertical: false)
                    .padding(.horizontal, 10)
                    .frame(minHeight: 48)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        }
        .padding(.leading, 12)
        .padding(.trailing, 4)
        .background(shape.fill(colors.surface))
        .overlay(shape.strokeBorder(colors.border, lineWidth: 1))
    }

    // MARK: - 10 类渐变应用磁贴（运行中置顶绿点徽标）与末尾添加瓦片

    private func appTileView(item: RemoteAppItem) -> some View {
        let iconColors = colors.remoteAppIconColors(category: item.category)
        let effectiveOpacity: Double = isOnline ? 1.0 : 0.56
        let isLaunching = appsState.launchingAppKey == item.stableKey
        let tileShape = RoundedRectangle(cornerRadius: 14, style: .continuous)

        return Button {
            onLaunchApp(item)
        } label: {
            VStack(spacing: 6) {
                ZStack(alignment: .topTrailing) {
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

                    if item.isRunning {
                        Circle()
                            .fill(colors.successDot)
                            .frame(width: 11, height: 11)
                            .overlay(Circle().strokeBorder(colors.surface, lineWidth: 2))
                            .offset(x: 3, y: -3)
                            .accessibilityLabel("运行中")
                    }
                }

                Text(item.name)
                    .font(.system(size: 12, weight: item.isRunning ? .medium : .regular))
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
                Label(item.isRunning ? "切至前台并进入桌面" : "启动并进入桌面", systemImage: "play.fill")
            }

            if let firstWindow = item.windowTitles.first, !firstWindow.isEmpty {
                Text("当前窗口：\(firstWindow)")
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
            showAddSheet = true
        } label: {
            VStack(spacing: 6) {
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
