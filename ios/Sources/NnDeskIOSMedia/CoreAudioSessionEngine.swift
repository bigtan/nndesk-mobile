// @author kongweiguang

import Foundation
import NnDeskIOSCore
import NnDeskMobileCoreFFI

#if canImport(AVFoundation)
import AVFoundation
#endif

/// 基于 `AVAudioEngine` + `AVAudioSourceNode`（固定 `48kHz / 2ch / Float32 non-interleaved`）
/// 与 `AVAudioConverter` 实时麦克风重采样的零锁音频管线引擎。
///
/// 架构根因保障（化解挑刺大坑 #2）：
/// 1. 实时音频渲染回调直接调用零锁、零堆分配 `nndesk_audio_pull_f32_planar`，彻底杜绝 `Mutex` 优先级反转爆音；
/// 2. 停机严格遵守「先移除 Tap -> `engine.stop()` -> `detach(sourceNode)` -> 最后 `nndesk_audio_release_handle`」，根除 UAF；
/// 3. 麦克风 `inputNode.installTap(onBus: 0, bufferSize: 1024, format: nil)` 读取硬件原生采样率（兼容 AirPods 16kHz/24kHz），
///    经 `AVAudioConverter` 实时重采样为 48kHz 单声道 `Int16` 后推入 `nndesk_audio_push_mic_pcm16`，零 `NSException` 崩溃。
public final class CoreAudioSessionEngine: AudioSessionEngineProtocol, @unchecked Sendable {
    public static let targetSampleRate: Double = 48_000.0
    public static let playbackChannels: UInt32 = 2

    let lock = NSLock()
    var retainedAudioHandle: UnsafeMutableRawPointer?
    var muted: Bool = false
    var micActive: Bool = false

    #if canImport(AVFoundation)
    private var engine: AVAudioEngine?
    private var playbackSourceNode: AVAudioSourceNode?
    private var micTapInstalled: Bool = false
    private var notificationTokens: [NSObjectProtocol] = []
    #endif

    public init() {}

    deinit {
        stopSessionAudio()
    }

    /// 按需动态申请系统麦克风权限（iOS 17+ 标准 `AVAudioApplication.requestRecordPermission()`）。
    public static func requestMicrophonePermission() async -> Bool {
        #if os(iOS)
        return await AVAudioApplication.requestRecordPermission()
        #elseif canImport(AVFoundation)
        return await AVCaptureDevice.requestAccess(for: .audio)
        #else
        return true
        #endif
    }

    /// 绑定活跃会话媒体句柄并拉起 `48kHz` 双声道非交错平面浮点播放管线。
    public func startSessionAudio(sessionMediaHandle: UInt64, playbackMuted: Bool) {
        stopSessionAudio()

        guard sessionMediaHandle != 0,
              let rawPtr = nndesk_session_retain_audio_handle(sessionMediaHandle)
        else {
            return
        }

        lock.lock()
        retainedAudioHandle = rawPtr
        muted = playbackMuted
        lock.unlock()

        #if canImport(AVFoundation)
        setupAndStartAppleAudioEngine(rawAudioPtr: rawPtr, initialMuted: playbackMuted)
        #endif
    }

    /// 动态调节本地播放静音。
    public func setPlaybackMuted(_ isMuted: Bool) {
        lock.lock()
        muted = isMuted
        #if canImport(AVFoundation)
        let currentEngine = engine
        #endif
        lock.unlock()

        #if canImport(AVFoundation)
        currentEngine?.mainMixerNode.outputVolume = isMuted ? 0.0 : 1.0
        #endif
    }

    /// 动态启停麦克风 48kHz 单声道重采样采集上行。
    public func setMicrophoneCaptureEnabled(_ enabled: Bool) async -> Bool {
        if !enabled {
            disableMicrophoneTap()
            return false
        }

        let permitted = await Self.requestMicrophonePermission()
        guard permitted else { return false }

        #if canImport(AVFoundation)
        return enableMicrophoneTap()
        #else
        return markHostMicActiveIfRetained()
        #endif
    }

    /// 严格按防 UAF 顺序停止音频引擎、摘除节点并归还底层 Rust 引用计数句柄。
    public func stopSessionAudio() {
        #if canImport(AVFoundation)
        lock.lock()
        let tokens = notificationTokens
        notificationTokens.removeAll()
        let currentEngine = engine
        let currentSource = playbackSourceNode
        let hadTap = micTapInstalled
        engine = nil
        playbackSourceNode = nil
        micTapInstalled = false
        micActive = false
        let ptrToRelease = retainedAudioHandle
        retainedAudioHandle = nil
        lock.unlock()

        for token in tokens {
            NotificationCenter.default.removeObserver(token)
        }
        if let currentEngine {
            if hadTap {
                currentEngine.inputNode.removeTap(onBus: 0)
            }
            currentEngine.stop()
            if let currentSource {
                currentEngine.detach(currentSource)
            }
        }
        if let ptrToRelease {
            nndesk_audio_release_handle(ptrToRelease)
        }
        #if os(iOS)
        try? AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
        #endif
        #else
        lock.lock()
        micActive = false
        let ptrToRelease = retainedAudioHandle
        retainedAudioHandle = nil
        lock.unlock()
        if let ptrToRelease {
            nndesk_audio_release_handle(ptrToRelease)
        }
        #endif
    }

    // MARK: - Apple `AVAudioEngine` / `AVAudioSession` 实时管线装配

    #if canImport(AVFoundation)
    /// 封装麦克风重采样上下文以安全跨越 `installTap` 的 `@Sendable` 闭包边界（仅单条音频采集线程串行访问，支持蓝牙热切采样率动态重建转换器）。
    private final class UncheckedMicCaptureContext: @unchecked Sendable {
        var converter: AVAudioConverter
        let targetMicFormat: AVAudioFormat
        let audioPtrBits: Int
        var sampleRateRatio: Double

        init(converter: AVAudioConverter, targetMicFormat: AVAudioFormat, audioPtrBits: Int, sampleRateRatio: Double) {
            self.converter = converter
            self.targetMicFormat = targetMicFormat
            self.audioPtrBits = audioPtrBits
            self.sampleRateRatio = sampleRateRatio
        }
    }

    private func setupAndStartAppleAudioEngine(rawAudioPtr: UnsafeMutableRawPointer, initialMuted: Bool) {
        configureIosAudioSession(requireMic: false)

        guard let renderFormat = Self.makePlaybackRenderFormat() else { return }

        let audioEngine = AVAudioEngine()
        let handleBits = Int(bitPattern: rawAudioPtr)

        let sourceNode = AVAudioSourceNode(format: renderFormat) { _, _, frameCount, audioBufferList -> OSStatus in
            guard let audioPtr = UnsafeRawPointer(bitPattern: handleBits) else { return noErr }
            let abl = UnsafeMutableAudioBufferListPointer(audioBufferList)
            guard abl.count >= 2,
                  let leftPtr = abl[0].mData?.assumingMemoryBound(to: Float.self),
                  let rightPtr = abl[1].mData?.assumingMemoryBound(to: Float.self)
            else { return noErr }
            _ = nndesk_audio_pull_f32_planar(audioPtr, leftPtr, rightPtr, Int(frameCount))
            return noErr
        }

        audioEngine.attach(sourceNode)
        audioEngine.connect(sourceNode, to: audioEngine.mainMixerNode, format: renderFormat)
        audioEngine.mainMixerNode.outputVolume = initialMuted ? 0.0 : 1.0
        audioEngine.prepare()

        do {
            try audioEngine.start()
        } catch {
            audioEngine.detach(sourceNode)
            return
        }

        lock.lock()
        self.engine = audioEngine
        self.playbackSourceNode = sourceNode
        lock.unlock()

        registerAudioEngineAndSessionNotifications(for: audioEngine)
    }

    private static func makePlaybackRenderFormat() -> AVAudioFormat? {
        AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: targetSampleRate,
            channels: playbackChannels,
            interleaved: false
        )
    }

    /// 启用麦克风上行采集：必须先 `stop()` 引擎再切换 `AVAudioSession` 与挂载 `inputNode` Tap，杜绝运行态改 IO 图触发 `NSException`。
    private func enableMicrophoneTap() -> Bool {
        lock.lock()
        guard let currentEngine = engine, let rawPtr = retainedAudioHandle else {
            lock.unlock()
            return false
        }
        let hadTap = micTapInstalled
        if hadTap && currentEngine.isRunning {
            micActive = true
            lock.unlock()
            return true
        }
        micTapInstalled = false
        lock.unlock()

        currentEngine.stop()
        if hadTap {
            currentEngine.inputNode.removeTap(onBus: 0)
        }

        configureIosAudioSession(requireMic: true)
        guard installResamplingMicTap(on: currentEngine, rawAudioPtr: rawPtr) else {
            configureIosAudioSession(requireMic: false)
            currentEngine.prepare()
            try? currentEngine.start()
            return false
        }

        currentEngine.prepare()
        do {
            try currentEngine.start()
        } catch {
            currentEngine.inputNode.removeTap(onBus: 0)
            configureIosAudioSession(requireMic: false)
            currentEngine.prepare()
            try? currentEngine.start()
            lock.lock()
            micTapInstalled = false
            micActive = false
            lock.unlock()
            return false
        }

        lock.lock()
        micTapInstalled = true
        micActive = true
        lock.unlock()
        return true
    }

    /// 关闭麦克风上行采集：必须先 `stop()` 引擎再卸除 Tap 与切回 `.playback` 会话，随后 `prepare()` + `start()` 恢复远端播放。
    private func disableMicrophoneTap() {
        lock.lock()
        let currentEngine = engine
        let hadTap = micTapInstalled
        let wasActive = micActive
        micTapInstalled = false
        micActive = false
        lock.unlock()

        guard hadTap || wasActive, let currentEngine else { return }
        currentEngine.stop()
        if hadTap {
            currentEngine.inputNode.removeTap(onBus: 0)
        }
        configureIosAudioSession(requireMic: false)
        currentEngine.prepare()
        do {
            try currentEngine.start()
        } catch {
            // 模拟器或后台挂起期间允许延后由中断结束通知恢复。
        }
    }

    /// 按当前 `inputNode.outputFormat(forBus: 0)` 构建重采样器并挂载 Tap；回调内若遇硬件采样率突变自动重建转换器。
    private func installResamplingMicTap(
        on currentEngine: AVAudioEngine,
        rawAudioPtr: UnsafeMutableRawPointer
    ) -> Bool {
        let inputNode = currentEngine.inputNode
        let hwFormat = inputNode.outputFormat(forBus: 0)
        guard hwFormat.sampleRate > 0,
              hwFormat.channelCount > 0,
              let targetMicFormat = AVAudioFormat(
                  commonFormat: .pcmFormatInt16,
                  sampleRate: Self.targetSampleRate,
                  channels: 1,
                  interleaved: true
              ),
              let converter = AVAudioConverter(from: hwFormat, to: targetMicFormat)
        else {
            return false
        }

        let captureCtx = UncheckedMicCaptureContext(
            converter: converter,
            targetMicFormat: targetMicFormat,
            audioPtrBits: Int(bitPattern: rawAudioPtr),
            sampleRateRatio: Self.targetSampleRate / hwFormat.sampleRate
        )

        // 铁律：传 `format: nil` 直接使用硬件原生输入格式，并在回调内检测 AirPods 16kHz/24kHz/48kHz 动态变化即时重建转换器！
        inputNode.installTap(onBus: 0, bufferSize: 1024, format: nil) { buffer, _ in
            guard let audioPtr = UnsafeRawPointer(bitPattern: captureCtx.audioPtrBits) else { return }
            if buffer.format != captureCtx.converter.inputFormat {
                guard buffer.format.sampleRate > 0,
                      buffer.format.channelCount > 0,
                      let rebuilt = AVAudioConverter(from: buffer.format, to: captureCtx.targetMicFormat)
                else { return }
                captureCtx.converter = rebuilt
                captureCtx.sampleRateRatio = CoreAudioSessionEngine.targetSampleRate / buffer.format.sampleRate
            }
            let estimatedCap = AVAudioFrameCount(Double(buffer.frameLength) * captureCtx.sampleRateRatio + 64.0)
            guard let convertedBuffer = AVAudioPCMBuffer(pcmFormat: captureCtx.targetMicFormat, frameCapacity: max(estimatedCap, 480))
            else { return }

            var consumed = false
            var convError: NSError?
            let status = captureCtx.converter.convert(to: convertedBuffer, error: &convError) { _, outStatus in
                if consumed {
                    outStatus.pointee = .noDataNow
                    return nil
                }
                consumed = true
                outStatus.pointee = .haveData
                return buffer
            }

            guard status != .error,
                  convError == nil,
                  convertedBuffer.frameLength > 0,
                  let chPtr = convertedBuffer.int16ChannelData?[0]
            else { return }

            _ = nndesk_audio_push_mic_pcm16(audioPtr, chPtr, Int(convertedBuffer.frameLength))
        }
        return true
    }

    private func configureIosAudioSession(requireMic: Bool) {
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        do {
            if requireMic {
                try session.setCategory(
                    .playAndRecord,
                    mode: .voiceChat,
                    options: [.defaultToSpeaker, .allowBluetooth, .allowBluetoothA2DP, .mixWithOthers]
                )
            } else {
                try session.setCategory(.playback, mode: .default, options: [.mixWithOthers])
            }
            try session.setPreferredSampleRate(Self.targetSampleRate)
            try session.setPreferredIOBufferDuration(0.010)
            try session.setActive(true)
        } catch {
            // 模拟器或无音频硬件环境允许优雅降级，不阻断远控画面。
        }
        #endif
    }

    private func registerAudioEngineAndSessionNotifications(for audioEngine: AVAudioEngine) {
        let nc = NotificationCenter.default
        var addedTokens: [NSObjectProtocol] = []

        // 监听硬件路由/蓝牙 HFP 采样率切换导致的引擎图配置变更（AirPods 连入/切麦必触发）
        let configChangeToken = nc.addObserver(
            forName: .AVAudioEngineConfigurationChange,
            object: audioEngine,
            queue: .main
        ) { [weak self] _ in
            self?.handleEngineConfigurationChange()
        }
        addedTokens.append(configChangeToken)

        #if os(iOS)
        let interruptToken = nc.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: AVAudioSession.sharedInstance(),
            queue: .main
        ) { [weak self] note in
            guard let self,
                  let typeVal = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
                  let type = AVAudioSession.InterruptionType(rawValue: typeVal)
            else { return }
            if type == .ended {
                self.resumeEngineAfterInterruption()
            }
        }

        let routeToken = nc.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: AVAudioSession.sharedInstance(),
            queue: .main
        ) { [weak self] _ in
            self?.handleEngineConfigurationChange()
        }
        addedTokens.append(contentsOf: [interruptToken, routeToken])
        #endif

        lock.lock()
        notificationTokens.append(contentsOf: addedTokens)
        lock.unlock()
    }

    /// 响应 `.AVAudioEngineConfigurationChange` 与外设路由切换：安全停止重置引擎，并在 `micActive` 时按最新硬件输入格式重建转换器与 Tap。
    private func handleEngineConfigurationChange() {
        lock.lock()
        guard let currentEngine = engine, let rawPtr = retainedAudioHandle else {
            lock.unlock()
            return
        }
        let currentSource = playbackSourceNode
        let needMic = micActive
        let hadTap = micTapInstalled
        let isMuted = muted
        micTapInstalled = false
        lock.unlock()

        currentEngine.stop()
        if hadTap {
            currentEngine.inputNode.removeTap(onBus: 0)
        }
        currentEngine.reset()

        configureIosAudioSession(requireMic: needMic)
        if let currentSource, let renderFormat = Self.makePlaybackRenderFormat() {
            currentEngine.connect(currentSource, to: currentEngine.mainMixerNode, format: renderFormat)
            currentEngine.mainMixerNode.outputVolume = isMuted ? 0.0 : 1.0
        }

        var reinstalledTap = false
        if needMic {
            reinstalledTap = installResamplingMicTap(on: currentEngine, rawAudioPtr: rawPtr)
        }

        currentEngine.prepare()
        try? currentEngine.start()

        if needMic {
            lock.lock()
            if engine === currentEngine && micActive {
                micTapInstalled = reinstalledTap
            }
            lock.unlock()
        }
    }

    private func resumeEngineAfterInterruption() {
        lock.lock()
        let needMic = micActive
        let currentEngine = engine
        lock.unlock()

        if needMic {
            handleEngineConfigurationChange()
            return
        }
        configureIosAudioSession(requireMic: false)
        if let currentEngine, !currentEngine.isRunning {
            currentEngine.prepare()
            try? currentEngine.start()
        }
    }
    #endif
}
