// @author kongweiguang

import Dispatch
import Foundation
import NnDeskIOSCore

#if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
import AVFoundation
import CoreFoundation
import CoreMedia
import VideoToolbox
#endif

/// 基于 iOS 17+ `AVSampleBufferVideoRenderer`（`layer.sampleBufferRenderer`）的零拷贝超低延迟硬解引擎。
///
/// 架构根因保障（化解挑刺大坑 #1 与 #3）：
/// 1. 严格通过 `layer.sampleBufferRenderer` 送帧并附加 `kCMSampleAttachmentKey_DisplayImmediately = kCFBooleanTrue`，
///    零废弃图层直接入队调用、零 PTS 排队缓冲延迟；
/// 2. 采用独立 `userInteractive` 串行队列异步消费帧，待处理队列超阈值时主动丢弃旧 P 帧，绝不反压阻塞 Rust QUIC 视频泵；
/// 3. 退后台暂停消费，回前台检查 `status == .failed || requiresFlushToResumeDecoding` 执行保留末帧的 `flush` 并请求即时 IDR。
public final class SampleBufferVideoRendererEngine: VideoRendererEngineProtocol, @unchecked Sendable {
    /// 最大待解码积压深度收敛为 2 帧，消除旧 6 帧队列带来的最高 ~100ms 延迟累积。
    public static let maxPendingQueueDepth: Int = 2

    private let decodeQueue = DispatchQueue(label: "com.nndesk.ios.video-renderer", qos: .userInteractive)
    private let stateLock = NSLock()
    private var pendingFrames: [EncodedVideoFramePacket] = []
    private var drainScheduled: Bool = false
    private var isSuspended: Bool = false
    private var awaitingKeyframe: Bool = true
    private var countRendered: UInt64 = 0
    private var converter = AnnexBNalConverter()
    private var keyframeRequestHandler: (@Sendable () -> Void)?
    private var dimensionsChangeHandler: (@Sendable (Int32, Int32) -> Void)?
    private var lastReportedDimensions: (width: Int32, height: Int32) = (0, 0)
    private var lastKeyframeRequestUptime: TimeInterval = 0
    private static let keyframeRequestThrottleSec: TimeInterval = 0.35

    #if DEBUG
    /// 最近一次在任意平台（含 Linux 测试）成功转换出的 AVCC/HVCC 结果摘要，仅在 Debug 构建下保留，避免 Release 长期滞留整帧视频载荷。
    private var latestConvertedOutput: AnnexBConversionOutput?
    #endif

    #if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
    private var videoRenderer: AVSampleBufferVideoRenderer?
    private weak var boundLayer: AVSampleBufferDisplayLayer?
    private var currentFormatDescription: CMVideoFormatDescription?
    #endif

    public init() {}

    public var renderedFrameCount: UInt64 {
        stateLock.lock()
        defer { stateLock.unlock() }
        return countRendered
    }

    public var lastConversionSnapshot: AnnexBConversionOutput? {
        #if DEBUG
        stateLock.lock()
        defer { stateLock.unlock() }
        return latestConvertedOutput
        #else
        return nil
        #endif
    }

    /// 注册渲染器需要新关键帧（队列溢出丢 P 帧或解码层进入 `.failed` / `requiresFlushToResumeDecoding`）时的回调。
    public func setKeyframeRequestHandler(_ handler: (@Sendable () -> Void)?) {
        stateLock.lock()
        keyframeRequestHandler = handler
        stateLock.unlock()
    }

    /// 注册 `CMVideoFormatDescription` 重建/更新时从 SPS/VPS 提取出真实像素宽高的回调。
    public func setDecodedDimensionsChangeHandler(_ handler: (@Sendable (Int32, Int32) -> Void)?) {
        let cachedDims: (width: Int32, height: Int32)
        stateLock.lock()
        dimensionsChangeHandler = handler
        cachedDims = lastReportedDimensions
        stateLock.unlock()
        if cachedDims.width > 0 && cachedDims.height > 0 {
            handler?(cachedDims.width, cachedDims.height)
        }
    }

    /// 最近一次从 `CMVideoFormatDescription` 解析出的编码像素尺寸（供单元测试与视口核验）。
    public var latestDecodedDimensions: (width: Int32, height: Int32) {
        stateLock.lock()
        defer { stateLock.unlock() }
        return lastReportedDimensions
    }

    /// 节流通知上层请求远端立即补发 IDR 关键帧，根除渲染器丢帧或失效后永久冻屏。
    private func notifyKeyframeNeeded() {
        let now = ProcessInfo.processInfo.systemUptime
        let handler: (@Sendable () -> Void)?
        stateLock.lock()
        if now - lastKeyframeRequestUptime >= Self.keyframeRequestThrottleSec {
            lastKeyframeRequestUptime = now
            handler = keyframeRequestHandler
        } else {
            handler = nil
        }
        stateLock.unlock()
        handler?()
    }

    #if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
    /// 绑定 UIKit `AVSampleBufferDisplayLayer`，提取其现代 `sampleBufferRenderer` 单路径渲染管线。
    /// iOS 17/18 SDK 中 `AVSampleBufferDisplayLayer` 隔离于 `@MainActor`，此处显式对齐主线程隔离契约。
    @MainActor
    public func attachDisplayLayer(_ layer: AVSampleBufferDisplayLayer) {
        layer.videoGravity = .resizeAspect
        let renderer = layer.sampleBufferRenderer
        stateLock.lock()
        boundLayer = layer
        videoRenderer = renderer
        awaitingKeyframe = true
        stateLock.unlock()

        if renderer.status == .failed || renderer.requiresFlushToResumeDecoding {
            renderer.flush(removingDisplayedImage: false, completionHandler: nil)
        }
    }

    /// 解绑指定或当前挂载的显示图层（视图销毁时安全释放引用）。
    @MainActor
    public func detachDisplayLayer(_ layer: AVSampleBufferDisplayLayer? = nil) {
        stateLock.lock()
        if let layer, boundLayer !== layer {
            stateLock.unlock()
            return
        }
        let oldRenderer = videoRenderer
        boundLayer = nil
        videoRenderer = nil
        pendingFrames.removeAll(keepingCapacity: true)
        awaitingKeyframe = true
        stateLock.unlock()

        oldRenderer?.flush(removingDisplayedImage: false, completionHandler: nil)
    }
    #endif

    /// 非阻塞入队编码视频帧（由 Rust 锁外回调线程直接调用）。
    public func enqueueEncodedFrame(_ frame: EncodedVideoFramePacket) {
        var shouldSchedule = false
        var shouldRequestIdr = false
        stateLock.lock()
        if isSuspended {
            stateLock.unlock()
            return
        }

        if frame.isKeyframe && pendingFrames.count >= Self.maxPendingQueueDepth {
            // 积压态收到最新关键帧：直接清空过期旧包，零延迟追赶实时画面。
            pendingFrames.removeAll(keepingCapacity: true)
        } else if pendingFrames.count >= Self.maxPendingQueueDepth {
            // 优先剔除最早的一帧非关键帧；若全为关键帧则移除队首并标记重等关键帧。
            if let dropIdx = pendingFrames.firstIndex(where: { !$0.isKeyframe }) {
                pendingFrames.remove(at: dropIdx)
                awaitingKeyframe = true
                shouldRequestIdr = true
            } else {
                pendingFrames.removeFirst()
            }
        }

        pendingFrames.append(frame)
        if !drainScheduled {
            drainScheduled = true
            shouldSchedule = true
        }
        stateLock.unlock()

        if shouldRequestIdr {
            notifyKeyframeNeeded()
        }
        if shouldSchedule {
            decodeQueue.async { [weak self] in
                self?.drainPendingFramesOnSerialQueue()
            }
        }
    }

    /// 退至后台时清空积压并暂停接收，避免后台触发 `kVTInvalidSessionErr (-12903)`。
    public func suspendForBackground() {
        stateLock.lock()
        isSuspended = true
        awaitingKeyframe = true
        pendingFrames.removeAll(keepingCapacity: true)
        stateLock.unlock()
    }

    /// 重回活跃态时检查硬件渲染器失效标志：
    /// - 若曾因 `.background` 挂起或硬件渲染器处于 `.failed / requiresFlushToResumeDecoding`，保留末帧 `flush` 并返回 `true` 请求 IDR；
    /// - 若仅从 `.inactive`（通知栏/iPad 分屏失焦）返回且渲染管线健康不断流，不丢弃在途 P 帧并返回 `false`。
    public func prepareForForegroundResume() -> Bool {
        #if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
        let activeRenderer: AVSampleBufferVideoRenderer?
        #endif
        stateLock.lock()
        let wasSuspended = isSuspended
        isSuspended = false
        #if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
        activeRenderer = videoRenderer
        #endif
        stateLock.unlock()

        var rendererFailed = false
        #if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
        if let renderer = activeRenderer,
           renderer.status == .failed || renderer.requiresFlushToResumeDecoding
        {
            rendererFailed = true
            renderer.flush(removingDisplayedImage: false, completionHandler: nil)
        }
        #endif

        let needsKeyframe = wasSuspended || rendererFailed
        if needsKeyframe {
            stateLock.lock()
            awaitingKeyframe = true
            stateLock.unlock()
        }
        return needsKeyframe
    }

    /// 会话断开或切换设备时重置全部解码上下文与参数集缓存。
    public func reset() {
        stateLock.lock()
        isSuspended = false
        awaitingKeyframe = true
        pendingFrames.removeAll(keepingCapacity: false)
        countRendered = 0
        lastReportedDimensions = (0, 0)
        #if DEBUG
        latestConvertedOutput = nil
        #endif
        #if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
        let renderer = videoRenderer
        currentFormatDescription = nil
        #endif
        stateLock.unlock()

        #if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
        renderer?.flush(removingDisplayedImage: true, completionHandler: nil)
        #endif
        decodeQueue.async { [weak self] in
            self?.converter.reset()
        }
    }

    // MARK: - 串行队列转换与零拷贝 `CMSampleBuffer` 组装

    private func drainPendingFramesOnSerialQueue() {
        while true {
            stateLock.lock()
            if isSuspended || pendingFrames.isEmpty {
                drainScheduled = false
                stateLock.unlock()
                return
            }
            let frame = pendingFrames.removeFirst()
            let mustBeKeyframe = awaitingKeyframe
            stateLock.unlock()

            if mustBeKeyframe && !frame.isKeyframe {
                continue
            }

            guard let converted = converter.convertFrame(annexBData: frame.annexBData, codec: frame.codec) else {
                continue
            }

            if mustBeKeyframe && !converted.containsKeyframeNal && !frame.isKeyframe {
                continue
            }

            #if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
            let submitted = submitConvertedFrameToAppleRenderer(frame: frame, converted: converted)
            stateLock.lock()
            #if DEBUG
            latestConvertedOutput = converted
            #endif
            if submitted {
                awaitingKeyframe = false
                countRendered += 1
            } else {
                awaitingKeyframe = true
            }
            stateLock.unlock()
            if !submitted {
                notifyKeyframeNeeded()
            }
            #else
            var dimCallback: (@Sendable (Int32, Int32) -> Void)?
            let w32 = Int32(clamping: frame.width)
            let h32 = Int32(clamping: frame.height)
            stateLock.lock()
            #if DEBUG
            latestConvertedOutput = converted
            #endif
            awaitingKeyframe = false
            countRendered += 1
            if converted.formatDescriptionChanged, w32 > 0, h32 > 0 {
                lastReportedDimensions = (w32, h32)
                dimCallback = dimensionsChangeHandler
            }
            stateLock.unlock()
            if w32 > 0 && h32 > 0 {
                dimCallback?(w32, h32)
            }
            #endif
        }
    }

    #if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
    private func submitConvertedFrameToAppleRenderer(
        frame: EncodedVideoFramePacket,
        converted: AnnexBConversionOutput
    ) -> Bool {
        stateLock.lock()
        let activeRenderer = videoRenderer
        var formatDesc = currentFormatDescription
        stateLock.unlock()

        if converted.formatDescriptionChanged || formatDesc == nil {
            guard let rebuilt = Self.createVideoFormatDescription(from: converted.parameterSets) else {
                return false
            }
            formatDesc = rebuilt
            let dims = CMVideoFormatDescriptionGetDimensions(rebuilt)
            var dimCallback: (@Sendable (Int32, Int32) -> Void)?
            stateLock.lock()
            currentFormatDescription = rebuilt
            if dims.width > 0 && dims.height > 0 {
                lastReportedDimensions = (dims.width, dims.height)
                dimCallback = dimensionsChangeHandler
            }
            stateLock.unlock()
            if dims.width > 0 && dims.height > 0 {
                dimCallback?(dims.width, dims.height)
            }
        }

        guard let validFormat = formatDesc,
              let sampleBuffer = Self.makeImmediateSampleBuffer(
                  avccOrHvccPayload: converted.lengthPrefixedPayload,
                  formatDescription: validFormat,
                  timestampUs: frame.timestampUs,
                  isSyncFrame: converted.containsKeyframeNal || frame.isKeyframe
              )
        else {
            return false
        }

        // 若当前尚未挂载 UIView 图层（例如无头单测模式），只要成功构造 `CMSampleBuffer` 即视为管线健康通过。
        guard let renderer = activeRenderer else {
            return true
        }

        if renderer.status == .failed || renderer.requiresFlushToResumeDecoding {
            renderer.flush(removingDisplayedImage: false, completionHandler: nil)
            // 若当前帧本身就是关键帧且 flush 后渲染器立刻恢复可收帧，直接送显避免丢掉救命 IDR。
            let isSync = converted.containsKeyframeNal || frame.isKeyframe
            guard isSync, renderer.status != .failed, renderer.isReadyForMoreMediaData else {
                return false
            }
        }
        guard renderer.isReadyForMoreMediaData else {
            return false
        }
        renderer.enqueue(sampleBuffer)
        return renderer.status != .failed
    }
    #endif
}
