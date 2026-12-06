// @author kongweiguang

import Foundation
import XCTest
@testable import NnDeskIOSCore
@testable import NnDeskIOSMedia

final class AnnexBAndMediaEngineTests: XCTestCase {
    /// 验证 H.264 Annex-B 转换：兼容 3/4 字节起始码、剥离 AUD/SPS/PPS、4 字节大端长度前缀及完整保留 `00 00 03` 防竞争字节。
    func testH264AnnexBConversionPreservesEmulationPreventionBytes() {
        var converter = AnnexBNalConverter()

        // 构造 AUD(type 9) + SPS(type 7) + PPS(type 8) + SEI(type 6) + IDR(type 5，载荷内含 `00 00 03 00` 与 `00 00 03 01`)
        let sps = Data([0x67, 0x42, 0x00, 0x1F, 0x96, 0x54])
        let pps = Data([0x68, 0xCE, 0x3C, 0x80])
        let sei = Data([0x06, 0x05, 0x02, 0xAA, 0x80])
        let idrWithEp3 = Data([0x65, 0x88, 0x00, 0x00, 0x03, 0x00, 0x00, 0x00, 0x03, 0x01, 0x7F])

        var annexB = Data()
        annexB.append(contentsOf: [0x00, 0x00, 0x00, 0x01, 0x09, 0x10]) // 4 字节起始码 AUD
        annexB.append(contentsOf: [0x00, 0x00, 0x00, 0x01])
        annexB.append(sps)
        annexB.append(contentsOf: [0x00, 0x00, 0x01]) // 3 字节起始码 PPS
        annexB.append(pps)
        annexB.append(contentsOf: [0x00, 0x00, 0x01]) // 3 字节起始码 SEI
        annexB.append(sei)
        annexB.append(contentsOf: [0x00, 0x00, 0x00, 0x01]) // 4 字节起始码 IDR
        annexB.append(idrWithEp3)

        let out = converter.convertFrame(annexBData: annexB, codec: .h264)
        XCTAssertNotNil(out)
        guard let out else { return }

        XCTAssertTrue(out.formatDescriptionChanged)
        XCTAssertTrue(out.containsKeyframeNal)
        XCTAssertEqual(out.nalUnitCount, 2) // SEI + IDR
        XCTAssertEqual(out.parameterSets, .h264(sps: sps, pps: pps))

        // 校验第 1 个 NAL (SEI) 与第 2 个 NAL (IDR) 的 4 字节大端长度及原始字节完整无损
        var expectedPayload = Data()
        var seiLen = UInt32(sei.count).bigEndian
        withUnsafeBytes(of: &seiLen) { expectedPayload.append(contentsOf: $0) }
        expectedPayload.append(sei)
        var idrLen = UInt32(idrWithEp3.count).bigEndian
        withUnsafeBytes(of: &idrLen) { expectedPayload.append(contentsOf: $0) }
        expectedPayload.append(idrWithEp3)

        XCTAssertEqual(out.lengthPrefixedPayload, expectedPayload)

        // 后续 P 帧（type 1）不带 SPS/PPS 时复用缓存，且 `formatDescriptionChanged == false`
        let pSlice = Data([0x41, 0x9A, 0x22, 0x33])
        var pFrame = Data([0x00, 0x00, 0x00, 0x01])
        pFrame.append(pSlice)
        let pOut = converter.convertFrame(annexBData: pFrame, codec: .h264)
        XCTAssertNotNil(pOut)
        XCTAssertEqual(pOut?.formatDescriptionChanged, false)
        XCTAssertEqual(pOut?.containsKeyframeNal, false)
    }

    /// 验证 HEVC VPS/SPS/PPS 提取、参数变更检测以及缺参数集时安全丢弃孤儿 P 帧。
    func testHevcParameterSetChangeDetectionAndOrphanGuard() {
        var converter = AnnexBNalConverter()

        // 尚未收到 VPS/SPS/PPS 前喂入 TRAIL_R (nalType = 1 -> header byte0 = 0x02) 必须安全返回 nil
        let orphanP = Data([0x00, 0x00, 0x00, 0x01, 0x02, 0x01, 0xAA, 0xBB])
        XCTAssertNil(converter.convertFrame(annexBData: orphanP, codec: .hevc))

        // 喂入完整 VPS(32 -> 0x40,0x01) + SPS(33 -> 0x42,0x01) + PPS(34 -> 0x44,0x01) + IDR_W_RADL(19 -> 0x26,0x01)
        let vps = Data([0x40, 0x01, 0x0C, 0x01, 0xFF])
        let sps1 = Data([0x42, 0x01, 0x01, 0x01, 0x60, 0x10])
        let pps = Data([0x44, 0x01, 0xC1, 0x73])
        let idr = Data([0x26, 0x01, 0xAF, 0x00, 0x00, 0x03, 0x02, 0x99])

        func buildHevcIdr(spsData: Data) -> Data {
            var d = Data()
            for unit in [vps, spsData, pps, idr] {
                d.append(contentsOf: [0x00, 0x00, 0x00, 0x01])
                d.append(unit)
            }
            return d
        }

        let first = converter.convertFrame(annexBData: buildHevcIdr(spsData: sps1), codec: .hevc)
        XCTAssertNotNil(first)
        XCTAssertEqual(first?.formatDescriptionChanged, true)
        XCTAssertEqual(first?.containsKeyframeNal, true)
        XCTAssertEqual(first?.parameterSets, .hevc(vps: vps, sps: sps1, pps: pps))

        // 相同参数集的下一个 IDR 不应误触发重建
        let second = converter.convertFrame(annexBData: buildHevcIdr(spsData: sps1), codec: .hevc)
        XCTAssertEqual(second?.formatDescriptionChanged, false)

        // 分辨率切换导致 SPS 字节变化时，精准置位 `formatDescriptionChanged == true`
        let sps2 = Data([0x42, 0x01, 0x01, 0x01, 0x60, 0x20, 0x88])
        let third = converter.convertFrame(annexBData: buildHevcIdr(spsData: sps2), codec: .hevc)
        XCTAssertEqual(third?.formatDescriptionChanged, true)
        XCTAssertEqual(third?.parameterSets, .hevc(vps: vps, sps: sps2, pps: pps))
    }

    /// 验证 `SampleBufferVideoRendererEngine` 异步串行消费、退后台停收与回前台关键帧恢复门控。
    func testSampleBufferRendererEngineQueueAndBackgroundLifecycle() async throws {
        let engine = SampleBufferVideoRendererEngine()

        // 构造合法的 H.264 SPS + PPS + IDR 测试帧
        let h264IdrAnnexB = Data([
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E, 0x9A, 0x74,
            0x00, 0x00, 0x00, 0x01, 0x68, 0xCE, 0x3C, 0x80,
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x21, 0xA0,
        ])
        let h264PAnnexB = Data([
            0x00, 0x00, 0x00, 0x01, 0x41, 0x9A, 0x24, 0x6C,
        ])

        // 首帧前先推 P 帧应被门控忽略
        engine.enqueueEncodedFrame(
            EncodedVideoFramePacket(codec: .h264, width: 1280, height: 720, isKeyframe: false, timestampUs: 1_000, annexBData: h264PAnnexB)
        )
        engine.enqueueEncodedFrame(
            EncodedVideoFramePacket(codec: .h264, width: 1280, height: 720, isKeyframe: true, timestampUs: 16_000, annexBData: h264IdrAnnexB)
        )
        engine.enqueueEncodedFrame(
            EncodedVideoFramePacket(codec: .h264, width: 1280, height: 720, isKeyframe: false, timestampUs: 33_000, annexBData: h264PAnnexB)
        )

        for _ in 0..<30 where engine.renderedFrameCount < 2 {
            try await Task.sleep(for: .milliseconds(15))
        }
        XCTAssertEqual(engine.renderedFrameCount, 2)
        XCTAssertNotNil(engine.lastConversionSnapshot)

        // 退后台暂停后投递的帧不得被消费
        engine.suspendForBackground()
        engine.enqueueEncodedFrame(
            EncodedVideoFramePacket(codec: .h264, width: 1280, height: 720, isKeyframe: true, timestampUs: 50_000, annexBData: h264IdrAnnexB)
        )
        try await Task.sleep(for: .milliseconds(30))
        XCTAssertEqual(engine.renderedFrameCount, 2)

        // 回前台恢复后要求先等新关键帧
        XCTAssertTrue(engine.prepareForForegroundResume())
        engine.enqueueEncodedFrame(
            EncodedVideoFramePacket(codec: .h264, width: 1280, height: 720, isKeyframe: false, timestampUs: 66_000, annexBData: h264PAnnexB)
        )
        engine.enqueueEncodedFrame(
            EncodedVideoFramePacket(codec: .h264, width: 1280, height: 720, isKeyframe: true, timestampUs: 80_000, annexBData: h264IdrAnnexB)
        )
        for _ in 0..<30 where engine.renderedFrameCount < 3 {
            try await Task.sleep(for: .milliseconds(15))
        }
        XCTAssertEqual(engine.renderedFrameCount, 3)
    }
}
