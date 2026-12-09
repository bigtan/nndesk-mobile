// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import Foundation
import NnDeskIOSCore
import SwiftUI
import UIKit

/// 控制中心「单窗就地自适应」与远端窗口字号缩放（`A- / 100% / A+`）控件区块：
/// - 免安装虚拟屏驱动即可在 Windows 与 macOS 原物理屏上将当前活动窗口贴合手机/平板画布比例；
/// - 实时反馈被控端 `userOverridden`（宿主机手动拖窗自动让权）与 macOS 辅助功能权限提示；
/// - 提供 `>= 48pt` 热区的 `A- / 100% / A+` 远端字号缩放与一键还原全部窗口入口。
@MainActor
struct ControlCenterWindowFitSection: View {
    @Environment(\.nnDeskColors) private var colors
    @Environment(\.nnDeskMetrics) private var metrics
    @Environment(\.displayScale) private var displayScale

    @Bindable var store: RemoteSessionStore
    let containerSize: CGSize

    private var canControlWindow: Bool {
        store.snapshot.grantedFullControl && store.snapshot.interactionMode != .viewOnly
    }

    private var isTabletViewport: Bool {
        UIDevice.current.userInterfaceIdiom == .pad || min(containerSize.width, containerSize.height) >= 600
    }

    private var windowFitSubtitle: String {
        if store.snapshot.mobileWindowFitUserOverridden {
            return "检测到远端电脑前有人手动拖动窗口，已自动让出控制权"
        }
        if let detail = store.snapshot.mobileWindowFitDetail?.trimmingCharacters(in: .whitespacesAndNewlines),
           !detail.isEmpty
        {
            return detail
        }
        return "免虚拟屏驱动，自动将远端活动窗口贴合本机长宽比（Win / macOS 通用）"
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            ControlCenterSwitchRow(
                title: "单窗就地自适应",
                subtitle: windowFitSubtitle,
                isOn: store.snapshot.mobileWindowFitEnabled,
                isEnabled: canControlWindow
            ) { wantEnable in
                let widthPt = Int32(max(containerSize.width, 320).rounded())
                let heightPt = Int32(max(containerSize.height, 240).rounded())
                let dprX100 = Int32((max(displayScale, 1.0) * 100.0).rounded())
                let tablet = isTabletViewport
                Task {
                    await store.setMobileWindowFit(
                        wantEnable,
                        canvasWidthPt: widthPt,
                        canvasHeightPt: heightPt,
                        devicePixelRatioX100: dprX100,
                        isTablet: tablet
                    )
                }
            }

            HStack {
                Text("远端窗口缩放")
                    .font(.system(size: CGFloat(metrics.fontXs), weight: .medium))
                    .foregroundStyle(colors.subtle)

                Spacer()

                if store.snapshot.remoteFontZoomSteps != 0 {
                    let steps = store.snapshot.remoteFontZoomSteps
                    let sign = steps > 0 ? "+" : ""
                    Text("已调 \(sign)\(steps) 档")
                        .font(.system(size: CGFloat(metrics.monoXs), weight: .medium, design: .monospaced))
                        .monospacedDigit()
                        .foregroundStyle(colors.accent)
                }
            }

            HStack(spacing: 6) {
                fontZoomButton(title: "A-", highlighted: false) {
                    Task { await store.adjustRemoteFontZoom(delta: -1) }
                }
                .accessibilityLabel("缩小远端窗口字号")

                fontZoomButton(
                    title: "100%",
                    highlighted: store.snapshot.remoteFontZoomSteps == 0
                ) {
                    Task { await store.adjustRemoteFontZoom(delta: 0) }
                }
                .accessibilityLabel("重置远端窗口字号为 100%")

                fontZoomButton(title: "A+", highlighted: false) {
                    Task { await store.adjustRemoteFontZoom(delta: 1) }
                }
                .accessibilityLabel("放大远端窗口字号")
            }

            if store.snapshot.mobileWindowFitEnabled
                || store.snapshot.mobileWindowFitActive
                || store.snapshot.remoteFontZoomSteps != 0
            {
                restoreAllWindowsButton
            }
        }
    }

    private func fontZoomButton(
        title: String,
        highlighted: Bool,
        action: @escaping () -> Void
    ) -> some View {
        let shape = RoundedRectangle(cornerRadius: CGFloat(metrics.radiusCtrl), style: .continuous)
        let fg: Color = {
            if !canControlWindow { return colors.subtle }
            return highlighted ? colors.accent : colors.foreground
        }()

        return Button {
            UIImpactFeedbackGenerator(style: .light).impactOccurred()
            action()
        } label: {
            Text(title)
                .font(.system(size: CGFloat(metrics.fontBody), weight: highlighted ? .semibold : .medium))
                .foregroundStyle(fg)
                .frame(maxWidth: .infinity, minHeight: CGFloat(metrics.minTouchTarget))
                .background(shape.fill(highlighted ? colors.selected : colors.surfaceSubtle))
                .overlay(
                    shape.strokeBorder(
                        highlighted ? colors.accent : colors.borderStrong,
                        lineWidth: CGFloat(metrics.hairline)
                    )
                )
                .contentShape(shape)
        }
        .buttonStyle(.plain)
        .disabled(!canControlWindow)
    }

    private var restoreAllWindowsButton: some View {
        let shape = RoundedRectangle(cornerRadius: CGFloat(metrics.radiusCtrl), style: .continuous)
        return Button {
            UIImpactFeedbackGenerator(style: .light).impactOccurred()
            Task { await store.restoreAllRemoteWindows() }
        } label: {
            HStack(spacing: 5) {
                Image(systemName: "arrow.uturn.backward.square")
                    .font(.system(size: 13, weight: .medium))
                Text("还原全部远端窗口与字号")
                    .font(.system(size: CGFloat(metrics.fontXs), weight: .medium))
            }
            .foregroundStyle(colors.muted)
            .frame(maxWidth: .infinity, minHeight: CGFloat(metrics.minTouchTarget))
            .background(shape.fill(colors.surfaceSubtle))
            .overlay(shape.strokeBorder(colors.border, lineWidth: CGFloat(metrics.hairline)))
            .contentShape(shape)
        }
        .buttonStyle(.plain)
    }
}
#endif
