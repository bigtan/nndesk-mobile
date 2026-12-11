// @author kongweiguang
import XCTest
@testable import NnDeskIOSCore

final class DeviceAuthorizationTests: XCTestCase {
    /// 别名、替换端点及另一设备不应继承凭据，同一端点的大小写差异除外。
    func testCredentialScopeAndRevocation() {
        var cache = DeviceAuthorization()
        let first = device("desk", "abc")
        XCTAssertNil(cache.credential(for: first, activeSession: false))
        cache.remember("  p-in word  ", for: first)
        XCTAssertEqual(cache.credential(for: device("desk", "ABC"), activeSession: false), "p-in word")
        XCTAssertNil(cache.credential(for: device("other", "abc"), activeSession: false))
        XCTAssertNil(cache.credential(for: device("desk", "def"), activeSession: false))
        cache.remember(" \n", for: first)
        XCTAssertNil(cache.credential(for: first, activeSession: false))
    }

    /// 与 Android 一致，匹配会话或同账号授权均不传送缓存中的密码。
    func testTrustedAndActiveSessionsBypassThePrompt() {
        var cache = DeviceAuthorization()
        var peer = device("desk", "abc")
        cache.remember("secret", for: peer)
        XCTAssertEqual(cache.credential(for: peer, activeSession: true), "")
        peer.sameAccountTrusted = true
        XCTAssertEqual(cache.credential(for: peer, activeSession: false), "")
    }

    /// 失败等待手动操作，重连在旧请求结束后允许刷新一次。
    func testCatalogRefreshAfterReconnectOrFailure() {
        XCTAssertTrue(DeviceAppsState().needsAutomaticRefresh(reconnected: false))
        XCTAssertFalse(DeviceAppsState(loading: true).needsAutomaticRefresh(reconnected: true))
        let failed = DeviceAppsState(errorMessage: "offline")
        XCTAssertFalse(failed.needsAutomaticRefresh(reconnected: false))
        XCTAssertTrue(failed.needsAutomaticRefresh(reconnected: true))
        XCTAssertFalse(DeviceAppsState(hasLoadedOnce: true).needsAutomaticRefresh(reconnected: false))
    }

    /// 替换端点时释放旧请求和身份，保留用户管理的本地路径。
    @MainActor
    func testReplacingEndpointClearsRemoteCatalogAndPendingLoad() {
        let store = ConsoleStore(backend: nil)
        let previous = device("desk", "abc")
        let custom = RemoteAppItem(name: "custom", executablePath: "custom", isCustom: true)
        store.devices = [previous]
        store.deviceAuthorization.remember("old", for: previous)
        store.deviceAppsMap[previous.deviceId] = DeviceAppsState(loading: true, remoteApps: [custom], customApps: [custom])
        store.devices = [device("desk", "def")]
        let next = store.appsState(for: "desk")
        XCTAssertFalse(next.loading)
        XCTAssertTrue(next.remoteApps.isEmpty)
        XCTAssertEqual(next.customApps, [custom])
        XCTAssertNil(store.deviceAuthorization.credential(for: previous, activeSession: false))
    }

    /// 固定非身份字段，让测试只比较设备记录与端点。
    private func device(_ id: String, _ endpoint: String) -> DeviceItem {
        DeviceItem(deviceId: id, name: "Desk", endpointId: endpoint, shortEndpointId: endpoint)
    }
}
