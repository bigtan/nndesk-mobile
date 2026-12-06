// @author kongweiguang

import Foundation
import XCTest
@testable import NnDeskIOSCore
@testable import NnDeskIOSMedia
@testable import NnDeskIOSPlatform

final class StoresAndRustBridgeTests: XCTestCase {
    /// 验证 `FileTransferStore` 失败保留 `.nndpart`、重试复用原 `TransferId` 真断点续传以及取消/完成清理暂存。
    @MainActor
    func testFileTransferResumeKeepsPartAndCancelCleansUp() async throws {
        let mockBackend = MockMobileBackend()
        mockBackend.simulateInitialDownloadFailure = true
        let store = FileTransferStore(backend: mockBackend)

        await store.open(target: ToolLaunchTarget(ticketOrEndpoint: "ep-test"))
        await store.navigateTo("C:/Users/kong/Desktop")
        XCTAssertEqual(store.entries.first?.kind, .directory) // 目录置顶

        let targetFile = store.entries.first { $0.kind == .file }!
        let destDir = URL(fileURLWithPath: mockBackend.cacheDirPath()).appendingPathComponent("dl_test")
        let initialId = await store.enqueueDownload(targetFile, destinationDirURL: destDir)
        XCTAssertNotNil(initialId)
        guard let initialId else { return }

        // 首次模拟网络中断：任务处于 `.failed`，且 `.nndpart` 必须保留在磁盘供断点续传！
        let failedTask = store.transfers.first { $0.transferId == initialId }
        XCTAssertEqual(failedTask?.state, .failed)
        let partPath = destDir.appendingPathComponent(targetFile.name + ".nndpart").path
        XCTAssertTrue(FileManager.default.fileExists(atPath: partPath))

        // 重试必须复用原 `transferId`，续传完成后原子移除 `.nndpart` 并落盘正式文件
        let resumedId = await store.retryTransfer(initialId)
        XCTAssertEqual(resumedId, initialId)
        let completedTask = store.transfers.first { $0.transferId == initialId }
        XCTAssertEqual(completedTask?.state, .completed)
        XCTAssertEqual(completedTask?.blake3Verified, true)
        XCTAssertFalse(FileManager.default.fileExists(atPath: partPath))
        XCTAssertTrue(FileManager.default.fileExists(atPath: destDir.appendingPathComponent(targetFile.name).path))

        // 再建一个失败任务后主动取消：`.nndpart` 必须立即被清除
        let secondFile = store.entries.last { $0.kind == .file }!
        let cancelId = await store.enqueueDownload(secondFile, destinationDirURL: destDir)
        XCTAssertNotNil(cancelId)
        let secondPartPath = destDir.appendingPathComponent(secondFile.name + ".nndpart").path
        XCTAssertTrue(FileManager.default.fileExists(atPath: secondPartPath))
        store.cancelTransfer(cancelId!)
        XCTAssertFalse(FileManager.default.fileExists(atPath: secondPartPath))

        // 验证通过 `importAndEnqueueUploads` 暂存的上传文件在取消后仍保留源文件以支持 `retryTransfer` 续传，完成后自动回收暂存
        mockBackend.lastTransferClient?.simulateUploadInProgress = true
        let externalSource = URL(fileURLWithPath: mockBackend.cacheDirPath()).appendingPathComponent("user_pick.bin")
        try Data("upload-payload".utf8).write(to: externalSource)
        await store.importAndEnqueueUploads(urls: [externalSource])
        let inFlightUpload = try XCTUnwrap(store.transfers.first { $0.direction == .upload })
        XCTAssertTrue(FileManager.default.fileExists(atPath: inFlightUpload.localPath))

        // 取消上传后暂存文件必须保留，供用户点「重试」复用原 `transferId` 断点续传
        store.cancelTransfer(inFlightUpload.transferId)
        XCTAssertTrue(FileManager.default.fileExists(atPath: inFlightUpload.localPath))

        let retriedUploadId = await store.retryTransfer(inFlightUpload.transferId)
        XCTAssertEqual(retriedUploadId, inFlightUpload.transferId)
        XCTAssertFalse(FileManager.default.fileExists(atPath: inFlightUpload.localPath))
    }

    /// 验证 `RemoteSessionStore` 退后台立即解绑硬解并全量释放粘滞键，回前台自愈重绑触发 IDR。
    @MainActor
    func testRemoteSessionBackgroundDetachAndZeroStuckKeys() async throws {
        let mockBackend = MockMobileBackend()
        let renderer = NoopVideoRendererEngine()
        renderer.resumeShouldRequestIdr = true
        let store = RemoteSessionStore(backend: mockBackend, videoRenderer: renderer)

        let connected = await store.connect(SessionConnectRequest(ticketOrEndpoint: "ep-host-1"))
        XCTAssertTrue(connected)
        let sessionClient = try XCTUnwrap(mockBackend.lastSessionClient)
        XCTAssertTrue(sessionClient.videoSinkAttached)

        // 激活 Ctrl 单次粘滞与虚拟鼠标拖拽锁
        store.tapModifier(.ctrl)
        store.setVirtualMouseDragLocked(true)
        XCTAssertEqual(store.stickyModifiers.ctrl, .latched)
        XCTAssertTrue(store.virtualMouseDragLocked)

        // 退后台：必须同步解绑视频接收器、释放修饰键与左键拖拽锁
        store.handleWillResignActive()
        XCTAssertFalse(sessionClient.videoSinkAttached)
        XCTAssertEqual(store.stickyModifiers.ctrl, .idle)
        XCTAssertFalse(store.virtualMouseDragLocked)
        XCTAssertGreaterThanOrEqual(sessionClient.releaseModifiersCallCount, 1)

        // 回前台：必须重新绑定视频接收器并触发 IDR
        store.handleDidBecomeActive()
        try await Task.sleep(for: .milliseconds(25))
        XCTAssertTrue(sessionClient.videoSinkAttached)
        XCTAssertGreaterThanOrEqual(sessionClient.requestIdrCallCount, 1)
    }

    /// 验证 `KeychainMasterKeyProvider` 卸载重装（沙盒纪元标记丢失）时自动清理旧密钥防 Vault 失配。
    func testKeychainProviderResetsOrphanKeyWhenSandboxMarkerMissing() throws {
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("nndesk-kc-test-\(UUID().uuidString.prefix(8))", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let serviceName = "com.nndesk.test.\(UUID().uuidString.prefix(8))"
        let provider = KeychainMasterKeyProvider(
            serviceIdentifier: serviceName,
            accountIdentifier: "master",
            sandboxDirectory: tempDir
        )
        defer { provider.deleteMasterKey() }

        XCTAssertNil(provider.loadMasterKey())
        let sampleKey = Data((0..<32).map(UInt8.init))
        provider.storeMasterKey(sampleKey)
        XCTAssertEqual(provider.loadMasterKey(), sampleKey)

        // 模拟用户卸载并重装 App：沙盒标记文件被清空，再次冷启动读取必须返回 nil 而非残留旧密钥
        let markerURL = tempDir.appendingPathComponent(".vault_keychain_epoch_v1")
        try FileManager.default.removeItem(at: markerURL)
        XCTAssertNil(provider.loadMasterKey())
    }

    /// 真实跨 FFI 链接 `libnndesk_mobile_core` 集成测试：验证 `os="ios"`、身份持久化、口令解析与端口探测。
    func testLiveRustMobileBackendBootstrapAndIosIdentity() async throws {
        let rootDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("nndesk-ios-ffi-\(UUID().uuidString.prefix(8))", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: rootDir) }

        let filesDir = rootDir.appendingPathComponent("files", isDirectory: true).path
        let cacheDir = rootDir.appendingPathComponent("cache", isDirectory: true).path
        let keyStore = InMemoryMasterKeyStorage()

        let backend = try LiveRustMobileBackend(
            filesDir: filesDir,
            cacheDir: cacheDir,
            deviceName: "",
            masterKeyStorage: keyStore
        )

        XCTAssertEqual(backend.clientOs(), "ios")
        let endpoint1 = backend.localEndpointId()
        XCTAssertGreaterThanOrEqual(endpoint1.count, 32)

        // 空设备名在 iOS 运行时自动归一为 "nnDesk iOS"
        let initialPrefs = backend.loadSettings()
        XCTAssertEqual(initialPrefs.deviceName, "nnDesk iOS")

        // 保存偏好与 reduceMotion 后重新加载保持一致
        var updatedPrefs = initialPrefs
        updatedPrefs.themeMode = .dark
        updatedPrefs.reduceMotion = true
        updatedPrefs.defaultTargetFps = 120
        _ = try backend.saveSettings(updatedPrefs)
        let reloaded = backend.loadSettings()
        XCTAssertEqual(reloaded.themeMode, .dark)
        XCTAssertTrue(reloaded.reduceMotion)
        XCTAssertEqual(reloaded.defaultTargetFps, 120)

        // 校验特权端口探测与推荐
        let port22 = backend.checkLocalTcpPort(22)
        XCTAssertFalse(port22.available)
        XCTAssertGreaterThanOrEqual(port22.suggestedPort, 1024)

        // 无效音频会话句柄安全返回空且不崩溃
        let audioEngine = CoreAudioSessionEngine()
        audioEngine.startSessionAudio(sessionMediaHandle: 999_999_999, playbackMuted: false)
        let pulled = audioEngine.pullPlanarFramesForTesting(frameCount: 480)
        XCTAssertEqual(pulled.popped, 0)
        audioEngine.stopSessionAudio()
    }
}
