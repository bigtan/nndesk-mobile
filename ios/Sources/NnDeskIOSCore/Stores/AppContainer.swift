// @author kongweiguang

import Foundation
import Observation

/// 默认跨平台文件流导入导出桥（Linux / 离线单测兜底实现，iOS 生产环境由 `SecurityScopedFileStreamer` 注入覆盖）。
public struct DefaultLocalFileStreamBridge: FileImportExportBridgeProtocol {
    public static let chunkBytes = 64 * 1024

    public init() {}

    /// 采用固定 64KiB 缓冲区将源文件流式拷贝至暂存目录，避免一次性加载大文件撑爆内存。
    public func stageSecurityScopedFileForUpload(sourceURL: URL, stagingDir: URL) throws -> (stagedPath: String, displayName: String) {
        try FileManager.default.createDirectory(at: stagingDir, withIntermediateDirectories: true)
        let originalName = sourceURL.lastPathComponent.isEmpty ? "upload.bin" : sourceURL.lastPathComponent
        let destURL = stagingDir.appendingPathComponent("\(UUID().uuidString.prefix(8))_\(originalName)")

        _ = FileManager.default.createFile(atPath: destURL.path, contents: nil)
        let reader = try FileHandle(forReadingFrom: sourceURL)
        defer { try? reader.close() }
        let writer = try FileHandle(forWritingTo: destURL)
        defer { try? writer.close() }

        while true {
            let chunk = try reader.read(upToCount: Self.chunkBytes) ?? Data()
            if chunk.isEmpty { break }
            try writer.write(contentsOf: chunk)
        }
        return (destURL.path, originalName)
    }

    public func defaultDownloadsDirectory(fallbackCacheDir: URL) throws -> URL {
        let dir = fallbackCacheDir.appendingPathComponent("downloads", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    public func sweepExpiredUploadStagingFiles(stagingDir: URL, maxAgeSeconds: TimeInterval) {
        guard let urls = try? FileManager.default.contentsOfDirectory(
            at: stagingDir,
            includingPropertiesForKeys: [.contentModificationDateKey],
            options: [.skipsHiddenFiles]
        ) else { return }
        let cutoff = Date().addingTimeInterval(-maxAgeSeconds)
        for url in urls {
            if let values = try? url.resourceValues(forKeys: [.contentModificationDateKey]),
               let mtime = values.contentModificationDate,
               mtime < cutoff
            {
                try? FileManager.default.removeItem(at: url)
            }
        }
    }
}

/// 顶层应用依赖装配与全局路由容器（`@Observable @MainActor`）。
///
/// 架构红线：
/// - 共享内核 `MobileCoreRuntime` 严格在后台线程初始化，绝不阻塞首帧渲染；
/// - 若初始化失败，显式停留在 `.failed(message:)` 暴露错误横幅与 `retryBootstrap()` 重试入口，**绝不静默使用假后端兜底**！
@Observable
@MainActor
public final class AppContainer {
    public private(set) var bootstrapState: RuntimeBootstrapState
    public var activeRoute: NnDeskAppRoute = .console
    public private(set) var toast: ToastBannerMessage?

    public let consoleStore: ConsoleStore
    public let sessionStore: RemoteSessionStore
    public let terminalStore: TerminalStore
    public let fileTransferStore: FileTransferStore
    public let portForwardStore: PortForwardStore

    private var backend: (any MobileBackendProtocol)?
    private let backendFactory: (@Sendable () throws -> any MobileBackendProtocol)?
    private let networkObserver: (any NetworkPathObserverProtocol)?
    private var toastDismissTask: Task<Void, Never>?
    private var isBootstrapping: Bool = false

    public var hasActiveSession: Bool {
        sessionStore.snapshot.phase.isActiveOrConnecting
    }

    /// 使用已就绪的后端实例直接初始化（供单测与 Live E2E 集成测试使用）。
    public init(
        backend: any MobileBackendProtocol,
        videoRenderer: any VideoRendererEngineProtocol = NoopVideoRendererEngine(),
        audioEngine: any AudioSessionEngineProtocol = NoopAudioSessionEngine(),
        fileStreamBridge: any FileImportExportBridgeProtocol = DefaultLocalFileStreamBridge(),
        networkObserver: (any NetworkPathObserverProtocol)? = nil
    ) {
        self.backend = backend
        self.backendFactory = nil
        self.networkObserver = networkObserver
        self.bootstrapState = .ready(localEndpointId: backend.localEndpointId())

        self.consoleStore = ConsoleStore(backend: backend)
        self.sessionStore = RemoteSessionStore(backend: backend, videoRenderer: videoRenderer, audioEngine: audioEngine)
        self.terminalStore = TerminalStore(backend: backend)
        self.fileTransferStore = FileTransferStore(backend: backend, fileStreamBridge: fileStreamBridge)
        self.portForwardStore = PortForwardStore(backend: backend)

        wireStoreNotifications()
        startNetworkObservation(with: backend)
    }

    private init(
        backendFactory: @escaping @Sendable () throws -> any MobileBackendProtocol,
        videoRenderer: any VideoRendererEngineProtocol,
        audioEngine: any AudioSessionEngineProtocol,
        fileStreamBridge: any FileImportExportBridgeProtocol,
        networkObserver: (any NetworkPathObserverProtocol)?
    ) {
        self.backend = nil
        self.backendFactory = backendFactory
        self.networkObserver = networkObserver
        self.bootstrapState = .initializing

        self.consoleStore = ConsoleStore(backend: nil)
        self.sessionStore = RemoteSessionStore(backend: nil, videoRenderer: videoRenderer, audioEngine: audioEngine)
        self.terminalStore = TerminalStore(backend: nil)
        self.fileTransferStore = FileTransferStore(backend: nil, fileStreamBridge: fileStreamBridge)
        self.portForwardStore = PortForwardStore(backend: nil)

        wireStoreNotifications()
    }

    /// 构造生产级默认容器：后台异步拉起真实 `LiveRustMobileBackend`（绑定 iOS Application Support 与 Caches 沙盒目录）。
    public static func makeDefault(
        masterKeyProvider: any MasterKeyStorageProtocol,
        videoRenderer: any VideoRendererEngineProtocol,
        audioEngine: any AudioSessionEngineProtocol,
        fileStreamBridge: (any FileImportExportBridgeProtocol)? = nil,
        networkObserver: (any NetworkPathObserverProtocol)? = nil,
        deviceName: String = "nnDesk iOS"
    ) -> AppContainer {
        let resolvedBridge = fileStreamBridge ?? DefaultLocalFileStreamBridge()
        let factory: @Sendable () throws -> any MobileBackendProtocol = {
            let fm = FileManager.default
            let appSupportBase = try fm.url(
                for: .applicationSupportDirectory,
                in: .userDomainMask,
                appropriateFor: nil,
                create: true
            ).appendingPathComponent("nnDesk", isDirectory: true)
            let cachesBase = try fm.url(
                for: .cachesDirectory,
                in: .userDomainMask,
                appropriateFor: nil,
                create: true
            ).appendingPathComponent("nnDesk", isDirectory: true)

            return try LiveRustMobileBackend(
                filesDir: appSupportBase.path,
                cacheDir: cachesBase.path,
                deviceName: deviceName,
                masterKeyStorage: masterKeyProvider
            )
        }
        return AppContainer(
            backendFactory: factory,
            videoRenderer: videoRenderer,
            audioEngine: audioEngine,
            fileStreamBridge: resolvedBridge,
            networkObserver: networkObserver
        )
    }

    /// 在后台高优线程执行共享内核冷启动初始化，完成后自动装配五大 Store 并清理超期暂存文件。
    public func bootstrap() async {
        if bootstrapState.isReady || isBootstrapping { return }
        guard let factory = backendFactory else { return }

        isBootstrapping = true
        bootstrapState = .initializing
        defer { isBootstrapping = false }

        do {
            let initializedBackend = try await Task.detached(priority: .userInitiated) {
                try factory()
            }.value

            self.backend = initializedBackend
            let ep = initializedBackend.localEndpointId()
            self.bootstrapState = .ready(localEndpointId: ep)

            consoleStore.bindBackend(initializedBackend)
            sessionStore.bindBackend(initializedBackend)
            terminalStore.bindBackend(initializedBackend)
            fileTransferStore.bindBackend(initializedBackend)
            portForwardStore.bindBackend(initializedBackend)

            startNetworkObservation(with: initializedBackend)
            await consoleStore.refreshDevices()
        } catch {
            let reason = LiveRustTypeMappers.describeError(error)
            self.bootstrapState = .failed(message: reason)
            showToast("核心引擎启动失败：\(reason)", style: .error)
        }
    }

    /// 供错误诊断横幅点击「重试初始化」调用。
    public func retryBootstrap() async {
        guard !isBootstrapping else { return }
        bootstrapState = .initializing
        await bootstrap()
    }

    // MARK: - 全局吐司与顶层导航动作

    public func showToast(_ text: String, style: ToastStyle = .info) {
        let msg = ToastBannerMessage(text: text, style: style)
        toast = msg
        toastDismissTask?.cancel()
        let msgId = msg.id
        toastDismissTask = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(2_800))
            guard !Task.isCancelled else { return }
            if self?.toast?.id == msgId {
                self?.toast = nil
            }
        }
    }

    public func dismissToast() {
        toastDismissTask?.cancel()
        toast = nil
    }

    public func openDeviceDetail(deviceId: String) {
        activeRoute = .deviceDetail(deviceId: deviceId)
        if let dev = consoleStore.device(byId: deviceId), dev.status.isOnline {
            Task { await consoleStore.refreshRemoteApps(for: dev) }
        }
    }

    public func navigateBackToConsole() {
        activeRoute = .console
    }

    /// 从设备列表或详情页发起远程桌面会话（同账号受信任电脑自动走 `trustedPeer` 免 PIN 直连）。
    public func startDeviceSession(_ device: DeviceItem, viewOnly: Bool = false, credential: String = "") async {
        if hasActiveSession && sessionStore.snapshot.targetEndpoint == device.endpointId {
            if viewOnly { sessionStore.setInteractionMode(.viewOnly) }
            activeRoute = .remoteSession
            return
        }
        let prefs = consoleStore.settings
        let auth: ConnectionAuthKind = device.sameAccountTrusted
            ? .trustedPeer
            : (credential.count == 6 && credential.allSatisfy(\.isNumber) ? .temporaryPin : .unattendedPassword)
        let req = SessionConnectRequest(
            ticketOrEndpoint: device.endpointId,
            deviceId: device.deviceId,
            deviceName: device.name,
            directAddrs: device.lanAddresses,
            relayUrl: device.relayUrl,
            authKind: auth,
            credential: credential,
            initialInteractionMode: viewOnly ? .viewOnly : prefs.defaultInteractionMode,
            qualityPreset: prefs.defaultQualityPreset,
            targetFps: Int32(prefs.defaultTargetFps),
            audioEnabled: prefs.audioEnabled,
            maxScreenFps: sessionStore.maxScreenFps
        )
        activeRoute = .remoteSession
        let ok = await sessionStore.connect(req)
        if !ok {
            showToast(sessionStore.snapshot.lastError ?? "建立远程连接失败", style: .error)
        }
    }

    /// 从「远程协助」页按当前拆填票据与验证码发起会话。
    public func startAssistSession() async {
        guard let req = consoleStore.buildAssistConnectRequest(maxScreenFps: sessionStore.maxScreenFps) else {
            if let err = consoleStore.assistError {
                showToast(err, style: .warning)
            }
            return
        }
        consoleStore.setAssistConnecting(true)
        defer { consoleStore.setAssistConnecting(false) }

        activeRoute = .remoteSession
        let ok = await sessionStore.connect(req)
        if ok {
            consoleStore.recordRecentAssistConnection(from: req)
        } else {
            activeRoute = .console
            let reason = sessionStore.snapshot.lastError ?? "连接伙伴电脑失败"
            consoleStore.setAssistError(reason)
            showToast(reason, style: .error)
        }
    }

    public func returnToActiveSession() {
        guard hasActiveSession else { return }
        activeRoute = .remoteSession
    }

    public func minimizeSessionToConsole() {
        sessionStore.releaseAllModifiersAndLocks()
        sessionStore.activeDrawer = .none
        activeRoute = .console
    }

    public func exitActiveSession() async {
        sessionStore.activeDrawer = .none
        await sessionStore.disconnect(reason: "user_exit")
        activeRoute = .console
    }

    /// 从设备详情页免视频秒开独立全屏工具（若该设备已有活跃远控会话则自动复用连接句柄）。
    public func openStandaloneTool(_ kind: StandaloneToolKind, for device: DeviceItem, credential: String = "") async {
        let reuseHandle: Int64? = (hasActiveSession && sessionStore.snapshot.targetEndpoint == device.endpointId)
            ? sessionStore.activeSessionHandle
            : nil
        let target = ToolLaunchTarget.fromDevice(device, activeSessionHandle: reuseHandle, credential: credential)
        activeRoute = .standaloneTool(kind: kind, target: target)
        switch kind {
        case .terminal:
            await terminalStore.open(target: target)
        case .fileTransfer:
            await fileTransferStore.open(target: target)
        case .portForward:
            await portForwardStore.open(target: target)
        }
    }

    /// 在活跃远控会话内滑出右侧 `380pt` 文件/端口映射抽屉或全屏终端覆盖层。
    public func openSessionDrawerTool(_ drawer: SessionToolDrawer) async {
        sessionStore.releaseAllModifiersAndLocks()
        sessionStore.activeDrawer = drawer
        guard let target = sessionStore.currentToolTarget() else { return }
        switch drawer {
        case .none, .controlCenter:
            break
        case .fileTransfer:
            await fileTransferStore.open(target: target)
        case .portForward:
            await portForwardStore.open(target: target)
        case .terminal:
            await terminalStore.open(target: target)
        }
    }

    public func closeSessionDrawer() {
        sessionStore.activeDrawer = .none
    }

    /// 统一响应 iOS `ScenePhase` 前后台切换：退后台立即解绑视频渲染与修饰键，回前台自愈恢复 IDR。
    public func handleScenePhaseChanged(isActive: Bool) {
        if isActive {
            sessionStore.handleDidBecomeActive()
        } else {
            consoleStore.setLanDiscoveryEnabled(false)
            sessionStore.handleWillResignActive()
        }
    }

    private func wireStoreNotifications() {
        consoleStore.onToast = { [weak self] text, style in
            self?.showToast(text, style: style)
        }
        sessionStore.onToast = { [weak self] text, style in
            self?.showToast(text, style: style)
        }
    }

    private func startNetworkObservation(with liveBackend: any MobileBackendProtocol) {
        networkObserver?.startObserving { [weak self] in
            liveBackend.notifyNetworkChanged()
            Task { @MainActor [weak self] in
                self?.sessionStore.releaseAllModifiersAndLocks()
            }
        }
    }
}
