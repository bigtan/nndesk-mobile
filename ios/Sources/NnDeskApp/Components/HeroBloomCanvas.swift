// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import SwiftUI

/// 1:1 复刻 UU 远程 / Windows 11 Bloom 蓝色丝带流光桌面预览画布（含离线深灰态）。
///
/// 设计原因与约束：
/// - 在线态绘制清透天空衬底 + 5 层三次贝塞尔立体折叠宝蓝花瓣丝带 + 底部暗角遮罩，
///   底部居中悬浮毛玻璃胶囊「进入桌面 ›」（会话保活态显示「返回远控画面 ›」）；
/// - 离线态采用沉稳深灰底与低对比几何丝纹，支持已配置 MAC 时一键发送 WoL 魔术包，未配置时引导设置 MAC；
/// - 全部色彩读取自 `@Environment(\.nnDeskColors)`，零硬编码色值字面量。
@MainActor
public struct HeroBloomCanvas: View {
    @Environment(\.nnDeskColors) private var colors

    private let isOnline: Bool
    private let activeSessionOpen: Bool
    private let canWakeOnLan: Bool
    private let previewHeight: CGFloat
    private let topCornerRadius: CGFloat
    private let onEnterDesktop: () -> Void
    private let onReturnActiveSession: () -> Void
    private let onWakeDevice: () -> Void
    private let onConfigureWol: () -> Void

    public init(
        isOnline: Bool,
        activeSessionOpen: Bool = false,
        canWakeOnLan: Bool = false,
        previewHeight: CGFloat = 184,
        topCornerRadius: CGFloat = 12,
        onEnterDesktop: @escaping () -> Void,
        onReturnActiveSession: @escaping () -> Void = {},
        onWakeDevice: @escaping () -> Void = {},
        onConfigureWol: @escaping () -> Void = {}
    ) {
        self.isOnline = isOnline
        self.activeSessionOpen = activeSessionOpen
        self.canWakeOnLan = canWakeOnLan
        self.previewHeight = previewHeight
        self.topCornerRadius = topCornerRadius
        self.onEnterDesktop = onEnterDesktop
        self.onReturnActiveSession = onReturnActiveSession
        self.onWakeDevice = onWakeDevice
        self.onConfigureWol = onConfigureWol
    }

    private var clipShape: UnevenRoundedRectangle {
        UnevenRoundedRectangle(
            topLeadingRadius: topCornerRadius,
            bottomLeadingRadius: 0,
            bottomTrailingRadius: 0,
            topTrailingRadius: topCornerRadius,
            style: .continuous
        )
    }

    public var body: some View {
        ZStack {
            if isOnline {
                onlineRibbonCanvas
                onlineBottomCtaOverlay
            } else {
                offlineBackdropCanvas
                offlineCenterOverlay
            }
        }
        .frame(maxWidth: .infinity)
        .frame(height: previewHeight)
        .background(isOnline ? colors.heroCanvasBg : colors.heroCanvasOfflineBg)
        .clipShape(clipShape)
        .contentShape(clipShape)
        .onTapGesture {
            if isOnline {
                if activeSessionOpen {
                    onReturnActiveSession()
                } else {
                    onEnterDesktop()
                }
            } else if canWakeOnLan {
                onWakeDevice()
            }
        }
    }

    private var onlineRibbonCanvas: some View {
        Canvas { context, size in
            let w = size.width
            let h = size.height
            guard w > 0, h > 0 else { return }

            let fullRect = CGRect(origin: .zero, size: size)

            // 1. 清透冷灰蓝天空渐变衬底
            context.fill(
                Path(fullRect),
                with: .linearGradient(
                    Gradient(colors: [colors.heroSkyTop, colors.heroSkyBottom]),
                    startPoint: .zero,
                    endPoint: CGPoint(x: w * 0.85, y: h)
                )
            )

            // 2. 右下承托深宝蓝花瓣
            var rightPetal = Path()
            rightPetal.move(to: CGPoint(x: w * 0.44, y: h * 1.06))
            rightPetal.addCurve(
                to: CGPoint(x: w * 0.96, y: h * 0.78),
                control1: CGPoint(x: w * 0.56, y: h * 0.54),
                control2: CGPoint(x: w * 0.82, y: h * 0.42)
            )
            rightPetal.addCurve(
                to: CGPoint(x: w * 0.84, y: h * 1.08),
                control1: CGPoint(x: w * 1.02, y: h * 0.92),
                control2: CGPoint(x: w * 0.96, y: h * 1.06)
            )
            rightPetal.closeSubpath()
            context.fill(
                rightPetal,
                with: .linearGradient(
                    Gradient(colors: [colors.heroRibbonPrimary, colors.heroRibbonDeep]),
                    startPoint: CGPoint(x: w * 0.52, y: h * 0.48),
                    endPoint: CGPoint(x: w * 0.95, y: h)
                )
            )

            // 3. 左中大弧度盛放皇家蓝外花瓣
            var leftOuter = Path()
            leftOuter.move(to: CGPoint(x: w * 0.08, y: h * 1.05))
            leftOuter.addCurve(
                to: CGPoint(x: w * 0.68, y: h * 0.06),
                control1: CGPoint(x: w * 0.02, y: h * 0.46),
                control2: CGPoint(x: w * 0.28, y: h * 0.04)
            )
            leftOuter.addCurve(
                to: CGPoint(x: w * 0.62, y: h * 1.06),
                control1: CGPoint(x: w * 0.84, y: h * 0.08),
                control2: CGPoint(x: w * 0.78, y: h * 0.66)
            )
            leftOuter.closeSubpath()
            context.fill(
                leftOuter,
                with: .linearGradient(
                    Gradient(colors: [
                        colors.heroRibbonSecondary,
                        colors.heroRibbonPrimary,
                        colors.heroRibbonDeep,
                    ]),
                    startPoint: CGPoint(x: w * 0.18, y: h * 0.08),
                    endPoint: CGPoint(x: w * 0.68, y: h)
                )
            )

            // 4. 中层立体回旋折叠流光丝带
            var midFold = Path()
            midFold.move(to: CGPoint(x: w * 0.16, y: h * 1.04))
            midFold.addCurve(
                to: CGPoint(x: w * 0.64, y: h * 0.18),
                control1: CGPoint(x: w * 0.12, y: h * 0.48),
                control2: CGPoint(x: w * 0.36, y: h * 0.14)
            )
            midFold.addCurve(
                to: CGPoint(x: w * 0.50, y: h * 1.04),
                control1: CGPoint(x: w * 0.74, y: h * 0.22),
                control2: CGPoint(x: w * 0.64, y: h * 0.72)
            )
            midFold.closeSubpath()
            context.fill(
                midFold,
                with: .linearGradient(
                    Gradient(colors: [
                        colors.heroRibbonHighlight,
                        colors.heroRibbonSecondary,
                        colors.heroRibbonDeep,
                    ]),
                    startPoint: CGPoint(x: w * 0.24, y: h * 0.16),
                    endPoint: CGPoint(x: w * 0.56, y: h * 0.98)
                )
            )

            // 5. 内核高光丝脊与边缘光泽线
            var innerCrest = Path()
            innerCrest.move(to: CGPoint(x: w * 0.24, y: h * 1.02))
            innerCrest.addCurve(
                to: CGPoint(x: w * 0.58, y: h * 0.32),
                control1: CGPoint(x: w * 0.22, y: h * 0.58),
                control2: CGPoint(x: w * 0.40, y: h * 0.28)
            )
            innerCrest.addCurve(
                to: CGPoint(x: w * 0.42, y: h * 1.02),
                control1: CGPoint(x: w * 0.66, y: h * 0.36),
                control2: CGPoint(x: w * 0.54, y: h * 0.78)
            )
            innerCrest.closeSubpath()
            context.fill(
                innerCrest,
                with: .linearGradient(
                    Gradient(colors: [
                        colors.heroRibbonHighlight.opacity(0.92),
                        colors.heroRibbonPrimary,
                        colors.heroRibbonDeep,
                    ]),
                    startPoint: CGPoint(x: w * 0.30, y: h * 0.28),
                    endPoint: CGPoint(x: w * 0.46, y: h)
                )
            )
            context.stroke(
                midFold,
                with: .linearGradient(
                    Gradient(colors: [colors.heroRibbonHighlight.opacity(0.55), colors.heroOrbBorder]),
                    startPoint: CGPoint(x: w * 0.20, y: h * 0.12),
                    endPoint: CGPoint(x: w * 0.65, y: h * 0.90)
                ),
                lineWidth: 1.2
            )

            // 6. 底部柔和暗角遮罩，确保「进入桌面 ›」高可读对比度
            let scrimRect = CGRect(x: 0, y: h * 0.46, width: w, height: h * 0.54)
            context.fill(
                Path(scrimRect),
                with: .linearGradient(
                    Gradient(colors: [colors.heroBottomScrim.opacity(0), colors.heroBottomScrim]),
                    startPoint: CGPoint(x: w * 0.5, y: h * 0.46),
                    endPoint: CGPoint(x: w * 0.5, y: h)
                )
            )
        }
    }

    private var onlineBottomCtaOverlay: some View {
        let labelText = activeSessionOpen ? "返回远控画面" : "进入桌面"
        let pillBg = activeSessionOpen ? colors.accent : colors.heroCtaBg
        let pillBorder = activeSessionOpen ? colors.accent : colors.heroCtaBorder
        let action = activeSessionOpen ? onReturnActiveSession : onEnterDesktop

        return VStack {
            Spacer()
            Button(action: action) {
                HStack(spacing: 4) {
                    Text(labelText)
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(colors.primaryForeground)
                    Image(systemName: "chevron.right")
                        .font(.system(size: 12, weight: .bold))
                        .foregroundStyle(colors.primaryForeground)
                }
                .padding(.leading, 18)
                .padding(.trailing, 14)
                .frame(height: 38)
                .background(
                    Capsule(style: .continuous)
                        .fill(pillBg)
                )
                .overlay(
                    Capsule(style: .continuous)
                        .strokeBorder(pillBorder, lineWidth: 1)
                )
                .frame(minWidth: 136, minHeight: 48)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .padding(.bottom, 10)
        }
    }

    private var offlineBackdropCanvas: some View {
        Canvas { context, size in
            let w = size.width
            let h = size.height
            guard w > 0, h > 0 else { return }

            var subtleFold = Path()
            subtleFold.move(to: CGPoint(x: w * 0.10, y: h * 1.05))
            subtleFold.addCurve(
                to: CGPoint(x: w * 0.72, y: h * 0.18),
                control1: CGPoint(x: w * 0.08, y: h * 0.45),
                control2: CGPoint(x: w * 0.34, y: h * 0.14)
            )
            subtleFold.addCurve(
                to: CGPoint(x: w * 0.60, y: h * 1.05),
                control1: CGPoint(x: w * 0.84, y: h * 0.24),
                control2: CGPoint(x: w * 0.76, y: h * 0.78)
            )
            subtleFold.closeSubpath()

            context.fill(subtleFold, with: .color(colors.hudBorder.opacity(0.08)))
            context.stroke(subtleFold, with: .color(colors.hudBorder), lineWidth: 1)
        }
    }

    private var offlineCenterOverlay: some View {
        VStack(spacing: 6) {
            if canWakeOnLan {
                Button(action: onWakeDevice) {
                    HStack(spacing: 6) {
                        Image(systemName: "power")
                            .font(.system(size: 14, weight: .semibold))
                        Text("远程开机 (WoL)")
                            .font(.system(size: 14, weight: .semibold))
                    }
                    .foregroundStyle(colors.primaryForeground)
                    .padding(.horizontal, 18)
                    .frame(height: 40)
                    .background(
                        Capsule(style: .continuous)
                            .fill(colors.heroCtaBg)
                    )
                    .overlay(
                        Capsule(style: .continuous)
                            .strokeBorder(colors.heroCtaBorder, lineWidth: 1)
                    )
                    .frame(minHeight: 48)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            } else {
                Text("电脑当前不在线")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(colors.hudForeground.opacity(0.84))

                Button(action: onConfigureWol) {
                    HStack(spacing: 3) {
                        Text("配置远程开机 MAC")
                        Image(systemName: "chevron.right")
                            .font(.system(size: 10, weight: .semibold))
                    }
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(colors.hudForeground.opacity(0.68))
                    .padding(.horizontal, 14)
                    .frame(minHeight: 48)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
        }
    }
}
#endif
