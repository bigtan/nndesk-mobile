// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import Foundation
import NnDeskIOSCore
import SwiftUI

// MARK: - RemoteSessionView 顶部穿透式性能 HUD、重连/提权横幅与握手/失败恢复轻卡片扩展

extension RemoteSessionView {
    func topTelemetryAndStatusOverlay(safeAreaInsets: EdgeInsets) -> some View {
        let topPad = max(safeAreaInsets.top + 6, 8)
        let trailPad = max(safeAreaInsets.trailing + 12, 14)
        let leadPad = max(safeAreaInsets.leading + 12, 14)

        return VStack(spacing: 6) {
            HStack(spacing: 8) {
                if store.snapshot.interactionMode == .viewOnly {
                    HStack(spacing: 5) {
                        Image(systemName: "lock.fill")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(colors.warning)
                        Text("观看模式")
                            .font(.system(size: CGFloat(metrics.fontMicro), weight: .semibold))
                            .foregroundStyle(colors.hudForeground)
                        if store.snapshot.grantedFullControl {
                            Button {
                                store.setInteractionMode(.mousePointer)
                            } label: {
                                Text("解锁操控")
                                    .font(.system(size: CGFloat(metrics.fontMicro), weight: .semibold))
                                    .foregroundStyle(colors.accent)
                                    .padding(.horizontal, 4)
                                    .frame(minHeight: 36)
                                    .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 10)
                    .frame(minHeight: 36)
                    .background(Capsule(style: .continuous).fill(colors.hudSurface))
                    .overlay(Capsule(style: .continuous).strokeBorder(colors.hudBorder, lineWidth: 1))
                }

                Spacer(minLength: 4)

                if store.hudVisible && store.snapshot.phase == .streaming {
                    Text(store.snapshot.headerTelemetryLine)
                        .font(.system(size: CGFloat(metrics.monoXs), weight: .medium, design: .monospaced))
                        .monospacedDigit()
                        .foregroundStyle(colors.hudForeground)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(Capsule(style: .continuous).fill(colors.hudSurface))
                        .overlay(Capsule(style: .continuous).strokeBorder(colors.hudBorder, lineWidth: 1))
                        .allowsHitTesting(false)
                }
            }
            .padding(.top, topPad)
            .padding(.leading, leadPad)
            .padding(.trailing, trailPad)

            if store.snapshot.phase == .reconnecting {
                reconnectingBanner
            } else if store.inputElevationRequired && store.snapshot.phase == .streaming {
                inputElevationBanner
            }
        }
    }

    private var reconnectingBanner: some View {
        let bannerText = store.serviceTakeoverReconnecting
            ? "被控端切入高权限系统服务，正在自动重连（第 \(max(store.snapshot.reconnectAttempt, 1)) 次）…"
            : "网络切换，正在重连（第 \(max(store.snapshot.reconnectAttempt, 1)) 次）…"
        return HStack(spacing: 10) {
            ProgressView()
                .tint(colors.warning)
                .controlSize(.small)
            Text(bannerText)
                .font(.system(size: CGFloat(metrics.fontXs), weight: .medium))
                .foregroundStyle(colors.hudForeground)
                .lineLimit(1)
            Button("立即重试") {
                Task { await store.reconnect() }
            }
            .font(.system(size: CGFloat(metrics.fontXs), weight: .semibold))
            .foregroundStyle(colors.accent)
            .buttonStyle(.plain)

            Button("退出") {
                onExitSession()
            }
            .font(.system(size: CGFloat(metrics.fontXs), weight: .semibold))
            .foregroundStyle(colors.danger)
            .buttonStyle(.plain)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 7)
        .background(Capsule(style: .continuous).fill(colors.hudSurface))
        .overlay(Capsule(style: .continuous).strokeBorder(colors.warning.opacity(0.45), lineWidth: 1))
    }

    private var inputElevationBanner: some View {
        HStack(spacing: 10) {
            Image(systemName: "lock.shield.fill")
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(colors.warning)
            Text("远端高权限窗口限制键鼠输入")
                .font(.system(size: CGFloat(metrics.fontXs), weight: .medium))
                .foregroundStyle(colors.hudForeground)
                .lineLimit(1)
            if store.snapshot.grantedFullControl {
                Button(store.inputElevationInFlight ? "等待确认…" : "启用高权限控制") {
                    Task { await store.requestInputElevation() }
                }
                .disabled(store.inputElevationInFlight)
                .font(.system(size: CGFloat(metrics.fontXs), weight: .semibold))
                .foregroundStyle(colors.accent)
                .buttonStyle(.plain)
            }
            Button {
                store.dismissInputElevationBanner()
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(colors.muted)
                    .padding(4)
            }
            .buttonStyle(.plain)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 7)
        .background(Capsule(style: .continuous).fill(colors.hudSurface))
        .overlay(Capsule(style: .continuous).strokeBorder(colors.warning.opacity(0.45), lineWidth: 1))
    }

    @ViewBuilder
    var lifecycleStateCardOverlay: some View {
        let phase = store.snapshot.phase
        let isHandshake = phase == .connecting || phase == .authenticating || phase == .negotiating || phase == .disconnecting
        let isFailureCard = phase == .failed || (phase == .closed && store.snapshot.lastError != nil)
        if isHandshake || isFailureCard {
            let cardShape = RoundedRectangle(cornerRadius: CGFloat(metrics.radiusCard), style: .continuous)
            ZStack {
                colors.scrim.ignoresSafeArea()

                VStack(spacing: 12) {
                    if isFailureCard {
                        let failure = store.snapshot.failurePresentation
                        Image(systemName: failure.symbolName)
                            .font(.system(size: 26, weight: .semibold))
                            .foregroundStyle(failure.isLockScreenOrAccessDenied ? colors.warning : colors.danger)

                        Text(failure.title)
                            .font(.system(size: CGFloat(metrics.fontHeading), weight: .semibold))
                            .foregroundStyle(colors.foreground)
                            .multilineTextAlignment(.center)

                        Text(failure.message)
                            .font(.system(size: CGFloat(metrics.fontSm)))
                            .foregroundStyle(colors.muted)
                            .multilineTextAlignment(.center)

                        if let rawDetail = failure.detail {
                            Text(rawDetail)
                                .font(.system(size: CGFloat(metrics.monoXs), design: .monospaced))
                                .foregroundStyle(colors.muted)
                                .multilineTextAlignment(.center)
                                .lineLimit(3)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(
                                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                                        .fill(colors.surface)
                                )
                        }

                        HStack(spacing: 10) {
                            OutlineActionButton(title: "返回", action: onExitSession)
                            PrimaryActionButton(title: "重新连接") {
                                Task { await store.reconnect() }
                            }
                        }
                    } else {
                        ProgressView()
                            .tint(colors.accent)
                            .controlSize(.regular)

                        Text(store.snapshot.remoteHostName.isEmpty ? "远端电脑" : store.snapshot.remoteHostName)
                            .font(.system(size: CGFloat(metrics.fontHeading), weight: .semibold))
                            .foregroundStyle(colors.foreground)

                        Text(phase.statusLabel)
                            .font(.system(size: CGFloat(metrics.fontSm)))
                            .foregroundStyle(colors.muted)

                        OutlineActionButton(title: "取消连接", action: onExitSession)
                            .frame(maxWidth: 160)
                    }
                }
                .padding(20)
                .frame(minWidth: 260, maxWidth: 340)
                .background(cardShape.fill(colors.popupSurface))
                .overlay(cardShape.strokeBorder(colors.popupBorder, lineWidth: 1))
            }
        }
    }
}
#endif
