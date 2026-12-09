// @author kongweiguang

import Foundation

// MARK: - 原物理屏免驱动「单窗就地自适应」、远端字号缩放与会话白话链路诊断扩展

extension RemoteSessionStore {
    /// 将有序窗口控制指令串入单通道 FIFO 异步链执行，根除连续快速点击 `A+` -> `100%` 或「单窗自适应」->「还原」在跨 FFI 挂起时发生乱序。
    private func enqueueOrderedWindowControl(_ operation: @escaping @MainActor () async -> Void) async {
        let previous = lastWindowFitControlTask
        let current = Task { @MainActor in
            _ = await previous?.value
            guard !Task.isCancelled else { return }
            await operation()
        }
        lastWindowFitControlTask = current
        await current.value
    }

    /// 开关跨平台免驱动「单窗就地自适应」（`MobileViewportFitRequest`，在 macOS 与未装虚拟屏驱动的 Windows 主机上均可用）。
    public func setMobileWindowFit(
        _ enabled: Bool,
        canvasWidthPt: Int32,
        canvasHeightPt: Int32,
        devicePixelRatioX100: Int32,
        isTablet: Bool
    ) async {
        guard snapshot.grantedFullControl, snapshot.interactionMode != .viewOnly else {
            onToast?("当前处于观看模式，无法修改远端窗口尺寸", .warning)
            return
        }
        let expectedGeneration = connectGeneration
        await enqueueOrderedWindowControl { [weak self] in
            guard let self, self.connectGeneration == expectedGeneration, let client = self.client else { return }
            do {
                try await client.setMobileWindowFit(
                    enabled: enabled,
                    canvasWidthPt: max(canvasWidthPt, 240),
                    canvasHeightPt: max(canvasHeightPt, 180),
                    devicePixelRatioX100: max(devicePixelRatioX100, 100),
                    isTablet: isTablet
                )
                guard self.connectGeneration == expectedGeneration else { return }
                self.applyIncomingSnapshot(client.snapshot())
            } catch {
                guard self.connectGeneration == expectedGeneration else { return }
                self.onToast?(LiveRustTypeMappers.describeError(error), .error)
            }
        }
    }

    /// 调整远端活动窗口字号缩放：`A-` 传 `-1`，`100%` 传 `0`（内核按累计步数自动反向抵消归零），`A+` 传 `+1`。
    public func adjustRemoteFontZoom(delta: Int32) async {
        guard snapshot.grantedFullControl, snapshot.interactionMode != .viewOnly else {
            onToast?("当前处于观看模式，无法缩放远端字号", .warning)
            return
        }
        let expectedGeneration = connectGeneration
        await enqueueOrderedWindowControl { [weak self] in
            guard let self, self.connectGeneration == expectedGeneration, let client = self.client else { return }
            do {
                try await client.adjustRemoteFontZoom(delta: delta)
                guard self.connectGeneration == expectedGeneration else { return }
                self.applyIncomingSnapshot(client.snapshot())
            } catch {
                guard self.connectGeneration == expectedGeneration else { return }
                self.onToast?(LiveRustTypeMappers.describeError(error), .error)
            }
        }
    }

    /// 一键强制还原被控端全部由单窗自适应调整过的窗口矩形与字号步数。
    public func restoreAllRemoteWindows() async {
        let expectedGeneration = connectGeneration
        await enqueueOrderedWindowControl { [weak self] in
            guard let self, self.connectGeneration == expectedGeneration, let client = self.client else { return }
            do {
                try await client.restoreAllRemoteWindows()
                guard self.connectGeneration == expectedGeneration else { return }
                self.applyIncomingSnapshot(client.snapshot())
                self.onToast?("已请求还原远端全部窗口尺寸与字号", .info)
            } catch {
                guard self.connectGeneration == expectedGeneration else { return }
                self.onToast?(LiveRustTypeMappers.describeError(error), .error)
            }
        }
    }

    /// 针对当前活跃远控会话执行无感白话链路诊断（独立并发通道，不阻塞键鼠或窗口缩放指令）。
    public func runSessionLinkDiagnosis() async {
        guard !isDiagnosingLink, let client else { return }
        let expectedGeneration = connectGeneration
        isDiagnosingLink = true
        linkDiagnosisError = nil
        do {
            let report = try await client.diagnoseSessionLink()
            guard connectGeneration == expectedGeneration else { return }
            linkDiagnosis = report
            isDiagnosingLink = false
        } catch {
            guard connectGeneration == expectedGeneration else { return }
            isDiagnosingLink = false
            let msg = LiveRustTypeMappers.describeError(error)
            linkDiagnosisError = msg
            onToast?("链路诊断失败：\(msg)", .warning)
        }
    }

    /// 供会话内抽屉（如复制代理规则或 AI 排障提示词后）触发顶部成功轻提示。
    public func notifyCopiedFeedback(_ message: String) {
        onToast?(message, .success)
    }
}
