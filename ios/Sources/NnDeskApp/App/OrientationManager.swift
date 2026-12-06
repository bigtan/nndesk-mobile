// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import SwiftUI
import UIKit

/// iOS / iPadOS 窗口屏幕方向几何协调器与远控会话常亮锁。
///
/// 设计原因与约束：
/// - iOS 16+ 摒弃直接覆写 `UIDevice.orientation` KVC 私有黑魔法，统一通过官方
///   `UIWindowScene.requestGeometryUpdate(.iOS(interfaceOrientations:))` 请求旋转；
/// - 进入远控会话时按用户偏好自动切换横屏（`.landscape`）并开启 `isIdleTimerDisabled` 防止息屏断流；
/// - 退出远控会话时关闭常亮锁，并在手机视口自动恢复 `.portrait` 竖屏，平板视口保持自然握持方向不强扭。
@MainActor
public final class OrientationManager: ObservableObject {
    @Published public private(set) var isInRemoteSession: Bool = false
    @Published public private(set) var prefersLandscapeInSession: Bool = true
    @Published public private(set) var lastGeometryError: String?

    public init() {}

    /// 进入沉浸式远控会话：启用屏幕常亮并按偏好请求横屏或竖屏几何更新。
    public func enterRemoteSession(preferLandscape: Bool) {
        isInRemoteSession = true
        prefersLandscapeInSession = preferLandscape
        UIApplication.shared.isIdleTimerDisabled = true
        requestOrientation(preferLandscape ? .landscape : .portrait)
    }

    /// 会话内切换横竖屏方向（如控制中心点击「横竖屏切换」）。
    public func setSessionLandscape(_ preferLandscape: Bool) {
        prefersLandscapeInSession = preferLandscape
        guard isInRemoteSession else { return }
        requestOrientation(preferLandscape ? .landscape : .portrait)
    }

    /// 退出远控会话返回主控台：恢复系统自动息屏，并在 iPhone 上平滑切回竖屏工作台。
    public func exitRemoteSession() {
        isInRemoteSession = false
        UIApplication.shared.isIdleTimerDisabled = false
        if UIDevice.current.userInterfaceIdiom == .phone {
            requestOrientation(.portrait)
        }
    }

    /// 遍历前景活跃 `UIWindowScene` 发起几何方向更新并通知根控制器刷新支持方向集。
    private func requestOrientation(_ mask: UIInterfaceOrientationMask) {
        lastGeometryError = nil
        let scenes = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .filter { $0.activationState == .foregroundActive || $0.activationState == .foregroundInactive }

        let preferences = UIWindowScene.GeometryPreferences.iOS(interfaceOrientations: mask)
        for scene in scenes {
            for window in scene.windows {
                window.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
            }
            scene.requestGeometryUpdate(preferences) { [weak self] error in
                guard let self else { return }
                let message = error.localizedDescription
                Task { @MainActor in
                    self.lastGeometryError = message
                }
            }
        }
    }
}
#endif
