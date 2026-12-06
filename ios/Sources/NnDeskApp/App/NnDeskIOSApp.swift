// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import NnDeskIOSCore
import NnDeskIOSMedia
import NnDeskIOSPlatform
import SwiftUI
import UIKit

/// `nnDesk` iOS / iPadOS 原生应用入口：
/// - 组装共享 Rust 内核运行时容器 `AppContainer` 与 Keychain / VideoToolbox / CoreAudio / 安全作用域文件桥；
/// - 注入全局 `NnDeskThemeScope` 同步 SwiftUI 与 `UIWindowScene` 明暗外观及减动效门禁；
/// - 启动后异步执行 `container.bootstrap()` 初始化加密节点与设备同步。
@main
@MainActor
public struct NnDeskIOSApp: App {
    @State private var container: AppContainer

    public init() {
        let rawName = UIDevice.current.name.trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedName = rawName.isEmpty ? "nnDesk iOS" : rawName
        _container = State(
            initialValue: AppContainer.makeDefault(
                masterKeyProvider: KeychainMasterKeyProvider(),
                videoRenderer: SampleBufferVideoRendererEngine(),
                audioEngine: CoreAudioSessionEngine(),
                fileStreamBridge: SecurityScopedFileStreamer(),
                networkObserver: IosNetworkPathObserver(),
                deviceName: resolvedName
            )
        )
    }

    public var body: some Scene {
        WindowGroup {
            NnDeskThemeScope(
                themeMode: container.consoleStore.settings.themeMode,
                appReduceMotion: container.consoleStore.settings.reduceMotion
            ) {
                RootNavigationHost(container: container)
            }
            .task {
                await container.bootstrap()
            }
        }
    }
}
#else
@main
enum NnDeskIOSApp {
    static func main() {}
}
#endif
