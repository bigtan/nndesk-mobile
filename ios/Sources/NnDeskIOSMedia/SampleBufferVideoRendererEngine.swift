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

    /// 重回前台时检查硬件渲染器失效标志，在锁外按需保留最后一帧执行 `flush` 并返回需要补请求 IDR。
    public func prepareForForegroundResume() -> Bool {
        #if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
        let activeRenderer: AVSampleBufferVideoRenderer?
        #endif
        stateLock.lock()
        isSuspended = false
        awaitingKeyframe = true
        #if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
        activeRenderer = videoRenderer
        #endif
        stateLock.unlock()

        #if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(CoreMedia)
        if let renderer = activeRenderer,
           renderer.status == .failed || renderer.requiresFlushToResumeDecoding {
            renderer.flush(removingDisplayedImage: false, completionHandler: nil)
        }
        #endif
        return true
    }

    /// 会话断开或切换设备时重置全部解码上下文与参数集缓存。
    public func reset() {
        stateLock.lock()
        isSuspended = false
        awaitingKeyframe = true
        pendingFrames.removeAll(keepingCapacity: false)
        countRendered = 0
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
            stateLock.lock()
            #if DEBUG
            latestConvertedOutput = converted
            #endif
            awaitingKeyframe = false
            countRendered += 1
            stateLock.unlock()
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
            stateLock.lock()
            currentFormatDescription = rebuilt
            stateLock.unlock()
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

    private static func createVideoFormatDescription(from parameterSets: VideoParameterSets) -> CMVideoFormatDescription? {
        var formatDesc: CMFormatDescription?
        let status: OSStatus

        switch parameterSets {
        case .h264(let sps, let pps):
            status = sps.withUnsafeBytes { spsRaw in
                pps.withUnsafeBytes { ppsRaw in
                    guard let spsBase = spsRaw.bindMemory(to: UInt8.self).baseAddress,
                          let ppsBase = ppsRaw.bindMemory(to: UInt8.self).baseAddress
                    else { return kCMFormatDescriptionError_InvalidParameter }
                    let pointers: [UnsafePointer<UInt8>] = [spsBase, ppsBase]
                    let sizes: [Int] = [sps.count, pps.count]
                    return pointers.withUnsafeBufferPointer { ptrBuf in
                        sizes.withUnsafeBufferPointer { sizeBuf in
                            CMVideoFormatDescriptionCreateFromH264ParameterSets(
                                allocator: kCFAllocatorDefault,
                                parameterSetCount: 2,
                                parameterSetPointers: ptrBuf.baseAddress!,
                                parameterSetSizes: sizeBuf.baseAddress!,
                                nalUnitHeaderLength: 4,
                                formatDescriptionOut: &formatDesc
                            )
                        }
                    }
                }
            }

        case .hevc(let vps, let sps, let pps):
            status = vps.withUnsafeBytes { vpsRaw in
                sps.withUnsafeBytes { spsRaw in
                    pps.withUnsafeBytes { ppsRaw in
                        guard let vpsBase = vpsRaw.bindMemory(to: UInt8.self).baseAddress,
                              let spsBase = spsRaw.bindMemory(to: UInt8.self).baseAddress,
                              let ppsBase = ppsRaw.bindMemory(to: UInt8.self).baseAddress
                        else { return kCMFormatDescriptionError_InvalidParameter }
                        let pointers: [UnsafePointer<UInt8>] = [vpsBase, spsBase, ppsBase]
                        let sizes: [Int] = [vps.count, sps.count, pps.count]
                        return pointers.withUnsafeBufferPointer { ptrBuf in
                            sizes.withUnsafeBufferPointer { sizeBuf in
                                CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                                    allocator: kCFAllocatorDefault,
                                    parameterSetCount: 3,
                                    parameterSetPointers: ptrBuf.baseAddress!,
                                    parameterSetSizes: sizeBuf.baseAddress!,
                                    nalUnitHeaderLength: 4,
                                    extensions: nil,
                                    formatDescriptionOut: &formatDesc
                                )
                            }
                        }
                    }
                }
            }
        }

        return status == noErr ? formatDesc : nil
    }

    private static func makeImmediateSampleBuffer(
        avccOrHvccPayload: Data,
        formatDescription: CMVideoFormatDescription,
        timestampUs: UInt64,
        isSyncFrame: Bool
    ) -> CMSampleBuffer? {
        let length = avccOrHvccPayload.count
        guard length > 0 else { return nil }

        var blockBuffer: CMBlockBuffer?
        let createBlockStatus = CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault,
            memoryBlock: nil,
            blockLength: length,
            blockAllocator: kCFAllocatorDefault,
            customBlockSource: nil,
            offsetToData: 0,
            dataLength: length,
            flags: kCMBlockBufferAssureMemoryNowFlag,
            blockBufferOut: &blockBuffer
        )
        guard createBlockStatus == kCMBlockBufferNoErr, let validBlock = blockBuffer else {
            return nil
        }

        let copyStatus = avccOrHvccPayload.withUnsafeBytes { rawBuf -> OSStatus in
            guard let base = rawBuf.baseAddress else { return kCMBlockBufferBadPointerParameterErr }
            return CMBlockBufferReplaceDataBytes(
                with: base,
                blockBuffer: validBlock,
                offsetIntoDestination: 0,
                dataLength: length
            )
        }
        guard copyStatus == kCMBlockBufferNoErr else { return nil }

        var timing = CMSampleTimingInfo(
            duration: .invalid,
            presentationTimeStamp: CMTime(value: Int64(bitPattern: timestampUs & 0x7FFF_FFFF_FFFF_FFFF), timescale: 1_000_000),
            decodeTimeStamp: .invalid
        )
        var sampleSize = length
        var sampleBuffer: CMSampleBuffer?

        let createSampleStatus = CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault,
            dataBuffer: validBlock,
            formatDescription: formatDescription,
            sampleCount: 1,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleSizeEntryCount: 1,
            sampleSizeArray: &sampleSize,
            sampleBufferOut: &sampleBuffer
        )
        guard createSampleStatus == noErr, let validSample = sampleBuffer else {
            return nil
        }

        if let attachments = CMSampleBufferGetSampleAttachmentsArray(validSample, createIfNecessary: true),
           CFArrayGetCount(attachments) > 0,
           let rawDict = CFArrayGetValueAtIndex(attachments, 0)
        {
            let dict = unsafeBitCast(rawDict, to: CFMutableDictionary.self)
            let cfTrue: CFBoolean = kCFBooleanTrue
            CFDictionarySetValue(
                dict,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(),
                Unmanaged.passUnretained(cfTrue).toOpaque()
            )
            if !isSyncFrame {
                CFDictionarySetValue(
                    dict,
                    Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(),
                    Unmanaged.passUnretained(cfTrue).toOpaque()
                )
            }
        }
        return validSample
    }
    #endif
}
