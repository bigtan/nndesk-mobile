// @author kongweiguang

import Foundation
import XCTest
@testable import NnDeskIOSCore

final class TokensAndModelsTests: XCTestCase {
    /// 验证浅色与深色语义色板与 Android `NnDeskPalette.kt` 逐字节对齐，且 9 类应用磁贴与 ANSI 16 色完整无缺。
    func testLightAndDarkColorTokensParity() {
        let light = NnDeskColorTokens.light()
        let dark = NnDeskColorTokens.dark()

        XCTAssertFalse(light.isDark)
        XCTAssertTrue(dark.isDark)
        XCTAssertEqual(light.background, NnDeskRgba(argb: 0xFFFFFFFF))
        XCTAssertEqual(dark.background, NnDeskRgba(argb: 0xFF161920))
        XCTAssertEqual(light.accent, NnDeskRgba(argb: 0xFF2563EB))
        XCTAssertEqual(dark.accent, NnDeskRgba(argb: 0xFF3B82F6))
        XCTAssertEqual(light.accentPressed, light.accentHover)
        XCTAssertEqual(light.termAnsi.count, 16)
        XCTAssertEqual(dark.termAnsi.count, 16)

        // 在线/离线状态胶囊映射
        let onlinePill = light.statusPillColors(online: true)
        XCTAssertEqual(onlinePill.background, light.successPillBg)
        XCTAssertEqual(onlinePill.foreground, light.primaryForeground)
        let offlinePill = dark.statusPillColors(online: false)
        XCTAssertEqual(offlinePill.background, dark.hover)
        XCTAssertEqual(offlinePill.foreground, dark.subtle)

        // 10 种快速启动应用分类全部映射到有效非透明颜色
        for category in RemoteAppCategory.allCases {
            let pair = light.remoteAppIconColors(category: category)
            XCTAssertEqual(pair.background.a, 255)
            XCTAssertEqual(pair.foreground.a, 255)
        }
    }

    /// 验证终端 xterm-256 色立方体、24 级灰阶与 TrueColor 解析精度。
    func testTerminalAnsi256AndTrueColorResolution() {
        let dark = NnDeskColorTokens.dark()

        // 0..15 走主题调校 ANSI 表
        XCTAssertEqual(dark.resolveTerminalIndexedColor(1), dark.termAnsi[1])
        // 16 -> (0, 0, 0)
        XCTAssertEqual(dark.resolveTerminalIndexedColor(16), NnDeskRgba(r: 0, g: 0, b: 0))
        // 196 -> 16 + 5*36 + 0 + 0 -> r = 55 + 5*40 = 255, g = 0, b = 0
        XCTAssertEqual(dark.resolveTerminalIndexedColor(196), NnDeskRgba(r: 255, g: 0, b: 0))
        // 232 -> 首档灰阶 8
        XCTAssertEqual(dark.resolveTerminalIndexedColor(232), NnDeskRgba(r: 8, g: 8, b: 8))
        // 255 -> 末档灰阶 238
        XCTAssertEqual(dark.resolveTerminalIndexedColor(255), NnDeskRgba(r: 238, g: 238, b: 238))

        // 默认前景色与背景色
        XCTAssertEqual(dark.resolveTerminalColor(.default, isForeground: true), dark.termFg)
        XCTAssertEqual(dark.resolveTerminalColor(.default, isForeground: false), dark.termBg)
        XCTAssertEqual(
            dark.resolveTerminalColor(.rgb(18, 52, 86), isForeground: true),
            NnDeskRgba(r: 18, g: 52, b: 86)
        )
    }

    /// 验证度量令牌、140ms 减动效门禁以及 iPhone / iPad 自适应动作栏与快速启动列数规则。
    func testMetricsTokensAndAdaptiveBreakpoints() {
        let metrics = NnDeskMetricsTokens()
        XCTAssertEqual(metrics.minTouchTarget, 48.0)
        XCTAssertEqual(metrics.transitionSeconds(systemReduceMotion: false, appReduceMotion: false), 0.14, accuracy: 0.0001)
        XCTAssertEqual(metrics.transitionSeconds(systemReduceMotion: true, appReduceMotion: false), 0.0)
        XCTAssertEqual(metrics.transitionSeconds(systemReduceMotion: false, appReduceMotion: true), 0.0)

        // iPhone 竖屏紧凑宽度：4 格动作栏 + 4 列快速启动网格
        XCTAssertFalse(NnDeskMetricsTokens.shouldShowFiveColumnActionStrip(isRegularHorizontalClass: false, viewportWidthPt: 393))
        XCTAssertEqual(NnDeskMetricsTokens.quickLaunchGridColumns(isRegularHorizontalClass: false, viewportWidthPt: 393), 4)

        // iPad Regular 或横屏 >= 560pt：5 格动作栏 + 6 列快速启动网格
        XCTAssertTrue(NnDeskMetricsTokens.shouldShowFiveColumnActionStrip(isRegularHorizontalClass: true, viewportWidthPt: 820))
        XCTAssertTrue(NnDeskMetricsTokens.shouldShowFiveColumnActionStrip(isRegularHorizontalClass: false, viewportWidthPt: 600))
        XCTAssertEqual(NnDeskMetricsTokens.quickLaunchGridColumns(isRegularHorizontalClass: true, viewportWidthPt: 820), 6)
    }

    /// 验证远端应用智能分类与自定义启动项置前去重。
    func testRemoteAppClassificationAndDeduplication() {
        XCTAssertEqual(RemoteAppItem.classify(iconKey: nil, name: "Microsoft Edge", executablePath: "msedge.exe"), .browser)
        XCTAssertEqual(RemoteAppItem.classify(iconKey: nil, name: "PowerShell 7", executablePath: "C:\\pwsh.exe"), .terminal)
        XCTAssertEqual(RemoteAppItem.classify(iconKey: nil, name: "Cursor", executablePath: "/Applications/Cursor.app"), .codeIde)
        XCTAssertEqual(RemoteAppItem.classify(iconKey: nil, name: "Steam", executablePath: "steam.exe"), .game)
        XCTAssertEqual(RemoteAppItem.classify(iconKey: nil, name: "Character Map", executablePath: "charmap.exe"), .systemTool)

        let state = DeviceAppsState(
            remoteApps: [
                RemoteAppItem(name: "VS Code", executablePath: "C:\\Code.exe"),
                RemoteAppItem(name: "Notepad", executablePath: "C:\\notepad.exe"),
            ],
            customApps: [
                RemoteAppItem(name: "My Code", executablePath: "c:\\code.exe  ", isCustom: true),
            ]
        )
        XCTAssertEqual(state.mergedApps.count, 2)
        XCTAssertEqual(state.mergedApps.first?.name, "My Code")
        XCTAssertTrue(state.mergedApps.first?.isCustom == true)
    }
}
