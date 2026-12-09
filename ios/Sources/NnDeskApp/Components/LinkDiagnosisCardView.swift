// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import Foundation
import NnDeskIOSCore
import NnDeskIOSPlatform
import SwiftUI
import UIKit

/// 白话链路诊断与一键排障复制卡片（控制中心连接头栏展开区与「我的」页双场景共享）：
/// - 展示 8 分支白话归因标题与详细排障指引、实测路径/RTT/抖动/上下行速率与双端 NAT/IPv6/TUN 特征；
/// - 内置代理规则格式切换（`Clash / Mihomo | Surge | sing-box`）与 AI 角色切换（`Agent 自动改配 | Chat 对话向导`）；
/// - 提供 `>= 48pt` 触控热区的 **`[复制代理规则]`** 与 **`[复制 AI 排障提示词]`** 按钮，100% 走 `NnDeskPalette` 语义令牌。
@MainActor
public struct LinkDiagnosisCardView: View {
    @Environment(\.nnDeskColors) private var colors
    @Environment(\.nnDeskMetrics) private var metrics

    public let title: String
    public let diagnosis: LinkDiagnosisSnapshot?
    public let isDiagnosing: Bool
    public let errorMessage: String?
    public let compactInDrawer: Bool
    public let onRunDiagnosis: () -> Void
    public let onCopiedFeedback: (String) -> Void

    @State private var selectedFlavor: ProxyRuleFlavorKind = .clashMihomo
    @State private var selectedRole: AiTroubleshootPromptRole = .agent
    @State private var showFlavorOptions: Bool = false

    public init(
        title: String = "链路智能诊断",
        diagnosis: LinkDiagnosisSnapshot?,
        isDiagnosing: Bool,
        errorMessage: String? = nil,
        compactInDrawer: Bool = false,
        onRunDiagnosis: @escaping () -> Void,
        onCopiedFeedback: @escaping (String) -> Void
    ) {
        self.title = title
        self.diagnosis = diagnosis
        self.isDiagnosing = isDiagnosing
        self.errorMessage = errorMessage
        self.compactInDrawer = compactInDrawer
        self.onRunDiagnosis = onRunDiagnosis
        self.onCopiedFeedback = onCopiedFeedback
    }

    public var body: some View {
        let cardShape = RoundedRectangle(cornerRadius: CGFloat(metrics.radiusCtrl), style: .continuous)

        VStack(alignment: .leading, spacing: 10) {
            headerBar

            if let errorMessage, !errorMessage.isEmpty {
                Text(errorMessage)
                    .font(.system(size: CGFloat(metrics.fontXs)))
                    .foregroundStyle(colors.danger)
                    .fixedSize(horizontal: false, vertical: true)
            }

            if let report = diagnosis {
                diagnosisReportContent(report)
            } else if !isDiagnosing {
                Text(compactInDrawer
                    ? "点击右侧「立即诊断」执行 1.5s 无感探测，自动定位中继原因并生成直连分流规则。"
                    : "点击「立即诊断」免凭据检测本机 NAT、公网 IPv6 与虚拟网卡代理分流状态。")
                    .font(.system(size: CGFloat(metrics.fontXs)))
                    .foregroundStyle(colors.muted)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(compactInDrawer ? 10 : 12)
        .background(cardShape.fill(colors.surfaceSubtle))
        .overlay(cardShape.strokeBorder(borderColorForDiagnosis, lineWidth: CGFloat(metrics.hairline)))
    }

    private var borderColorForDiagnosis: Color {
        guard let level = diagnosis?.level else { return colors.border }
        return switch level {
        case .good: colors.success.opacity(0.45)
        case .warning: colors.warning.opacity(0.5)
        case .critical: colors.danger.opacity(0.5)
        }
    }

    private func levelAccentColor(_ level: DiagHealthLevelKind) -> Color {
        switch level {
        case .good: colors.success
        case .warning: colors.warning
        case .critical: colors.danger
        }
    }

    private func levelSymbolName(_ level: DiagHealthLevelKind) -> String {
        switch level {
        case .good: "checkmark.shield.fill"
        case .warning: "exclamationmark.triangle.fill"
        case .critical: "xmark.octagon.fill"
        }
    }

    // MARK: - 顶部标题与诊断触发钮

    private var headerBar: some View {
        let btnShape = Capsule(style: .continuous)

        return HStack(spacing: 8) {
            if let report = diagnosis {
                Image(systemName: levelSymbolName(report.level))
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(levelAccentColor(report.level))
            } else {
                Image(systemName: "stethoscope")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(colors.accent)
            }

            Text(title)
                .font(.system(size: CGFloat(metrics.fontBody), weight: .semibold))
                .foregroundStyle(colors.foreground)

            if let report = diagnosis {
                Text(report.pathMode.badgeText)
                    .font(.system(size: CGFloat(metrics.fontMicro), weight: .semibold))
                    .foregroundStyle(levelAccentColor(report.level))
                    .padding(.horizontal, 7)
                    .padding(.vertical, 2)
                    .background(Capsule(style: .continuous).fill(colors.selected))
            }

            Spacer(minLength: 4)

            Button {
                UIImpactFeedbackGenerator(style: .light).impactOccurred()
                onRunDiagnosis()
            } label: {
                HStack(spacing: 5) {
                    if isDiagnosing {
                        ProgressView()
                            .tint(colors.accent)
                            .controlSize(.mini)
                    } else {
                        Image(systemName: "waveform.path.ecg")
                            .font(.system(size: 11, weight: .semibold))
                    }
                    Text(isDiagnosing ? "诊断中…" : (diagnosis == nil ? "立即诊断" : "重新诊断"))
                        .font(.system(size: CGFloat(metrics.fontXs), weight: .semibold))
                }
                .foregroundStyle(isDiagnosing ? colors.muted : colors.accent)
                .padding(.horizontal, 11)
                .frame(height: 30)
                .background(btnShape.fill(colors.surface))
                .overlay(btnShape.strokeBorder(colors.borderStrong, lineWidth: CGFloat(metrics.hairline)))
                .frame(minHeight: CGFloat(metrics.minTouchTarget))
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(isDiagnosing)
        }
    }

    // MARK: - 白话结论、指标行与两大复制按钮

    @ViewBuilder
    private func diagnosisReportContent(_ report: LinkDiagnosisSnapshot) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(report.headline)
                .font(.system(size: CGFloat(metrics.fontBody), weight: .semibold))
                .foregroundStyle(colors.foreground)
                .fixedSize(horizontal: false, vertical: true)

            if !report.detail.isEmpty {
                Text(report.detail)
                    .font(.system(size: CGFloat(metrics.fontXs)))
                    .foregroundStyle(colors.muted)
                    .fixedSize(horizontal: false, vertical: true)
            }

            metricsSummaryBlock(report)

            if showFlavorOptions || report.suggestGuides {
                flavorAndRolePickers
            }

            HStack(spacing: 8) {
                copyActionButton(
                    icon: "shield.lefthalf.filled",
                    title: "复制代理规则"
                ) {
                    let rules = report.proxyRulesText(for: selectedFlavor)
                    guard !rules.isEmpty else {
                        onCopiedFeedback("当前无需额外代理分流规则")
                        return
                    }
                    IosPasteboardBridge.writePlainText(rules)
                    UIImpactFeedbackGenerator(style: .light).impactOccurred()
                    showFlavorOptions = true
                    onCopiedFeedback("已复制 \(selectedFlavor.displayTitle) 直连规则")
                }

                copyActionButton(
                    icon: "sparkles",
                    title: "复制 AI 排障提示词"
                ) {
                    let prompt = report.aiPromptText(for: selectedRole)
                    guard !prompt.isEmpty else {
                        onCopiedFeedback("暂无可复制的排障提示词")
                        return
                    }
                    IosPasteboardBridge.writePlainText(prompt)
                    UIImpactFeedbackGenerator(style: .light).impactOccurred()
                    showFlavorOptions = true
                    onCopiedFeedback("已复制 AI 排障提示词（\(selectedRole.displayTitle)）")
                }
            }
        }
    }

    @ViewBuilder
    private func metricsSummaryBlock(_ report: LinkDiagnosisSnapshot) -> some View {
        let ipv6Tag = report.localEnv.hasGlobalIpv6 ? "IPv6 已就绪" : "无公网 IPv6"
        let tunTag = report.localEnv.tunInterface.map { " · TUN(\($0))" } ?? ""

        VStack(alignment: .leading, spacing: 3) {
            if report.rttAvgMs > 0 || report.uplinkMbps > 0 || report.downlinkMbps > 0 {
                let lossStr = String(format: "%.1f", report.lossPercent)
                let upStr = String(format: "%.1f", report.uplinkMbps)
                let downStr = String(format: "%.1f", report.downlinkMbps)
                Text("RTT \(report.rttAvgMs)ms · 抖动 \(report.jitterMs)ms · 丢包 \(lossStr)% · ↑\(upStr)/↓\(downStr)Mbps")
                    .font(.system(size: CGFloat(metrics.monoXs), design: .monospaced))
                    .monospacedDigit()
                    .foregroundStyle(colors.muted)
                    .lineLimit(2)
            }

            Text("本机：\(report.localEnv.natLabelZh) · \(ipv6Tag)\(tunTag)")
                .font(.system(size: CGFloat(metrics.monoXs), design: .monospaced))
                .foregroundStyle(colors.subtle)
                .lineLimit(1)

            if let remoteAddr = report.remoteAddr, !remoteAddr.isEmpty {
                let remoteIpv6 = report.remoteEnv.hasGlobalIpv6 ? "IPv6✓" : "IPv6—"
                Text("对端：\(remoteAddr) · \(report.remoteEnv.natLabelZh) · \(remoteIpv6)")
                    .font(.system(size: CGFloat(metrics.monoXs), design: .monospaced))
                    .foregroundStyle(colors.subtle)
                    .lineLimit(1)
            }
        }
    }

    private var flavorAndRolePickers: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 4) {
                ForEach(ProxyRuleFlavorKind.allCases, id: \.rawValue) { flavor in
                    miniOptionChip(title: flavor.displayTitle, selected: selectedFlavor == flavor) {
                        selectedFlavor = flavor
                    }
                }
            }

            HStack(spacing: 4) {
                ForEach(AiTroubleshootPromptRole.allCases, id: \.rawValue) { role in
                    miniOptionChip(title: role.displayTitle, selected: selectedRole == role) {
                        selectedRole = role
                    }
                }
            }
        }
    }

    private func miniOptionChip(title: String, selected: Bool, action: @escaping () -> Void) -> some View {
        let shape = RoundedRectangle(cornerRadius: CGFloat(metrics.radiusCtrl), style: .continuous)
        return Button(action: action) {
            Text(title)
                .font(.system(size: CGFloat(metrics.fontXs), weight: selected ? .semibold : .medium))
                .foregroundStyle(selected ? colors.accent : colors.muted)
                .lineLimit(1)
                .minimumScaleFactor(0.82)
                .padding(.horizontal, 6)
                .frame(maxWidth: .infinity, minHeight: CGFloat(metrics.minTouchTarget))
                .background(shape.fill(selected ? colors.selected : colors.surface))
                .overlay(shape.strokeBorder(selected ? colors.accent : colors.border, lineWidth: CGFloat(metrics.hairline)))
                .contentShape(shape)
        }
        .buttonStyle(.plain)
    }

    private func copyActionButton(icon: String, title: String, action: @escaping () -> Void) -> some View {
        let shape = RoundedRectangle(cornerRadius: CGFloat(metrics.radiusCtrl), style: .continuous)
        return Button(action: action) {
            HStack(spacing: 4) {
                Image(systemName: icon)
                    .font(.system(size: 12, weight: .semibold))
                Text(title)
                    .font(.system(size: CGFloat(metrics.fontXs), weight: .semibold))
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
            }
            .foregroundStyle(colors.foreground)
            .padding(.horizontal, 8)
            .frame(maxWidth: .infinity, minHeight: CGFloat(metrics.minTouchTarget))
            .background(shape.fill(colors.surface))
            .overlay(shape.strokeBorder(colors.borderStrong, lineWidth: CGFloat(metrics.hairline)))
            .contentShape(shape)
        }
        .buttonStyle(.plain)
    }
}
#endif
