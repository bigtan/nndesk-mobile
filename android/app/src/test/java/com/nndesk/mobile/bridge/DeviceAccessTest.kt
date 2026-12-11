// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.core.MobileException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class DeviceAccessTest {
    private val device = DeviceCardUi(deviceId = "desk", endpointId = "Node", name = "Studio")

    /** 离线发现记录允许匹配会话读取目录，另一台设备的连接不能打开门禁。 */
    @Test fun staleHeartbeatUsesOnlyMatchingSession() {
        val state = MutableStateFlow(ConsoleUiState(activeSessionEndpointId = "node"))
        var calls = 0
        fun refresh() = refreshDeviceCatalog(CoroutineScope(Dispatchers.Unconfined), state, device, { calls++; emptyList() }, { throw it })
        refresh()
        assertTrue(state.value.deviceApps.getValue("node").hasLoadedOnce)
        state.value = state.value.copy(activeSessionEndpointId = "other")
        refresh()
        assertEquals(1, calls)
        assertNotNull(state.value.deviceApps.getValue("node").errorMessage)
    }

    /** 分类在连接边界处理，目录失败停止自动刷新且只要求失败设备重新授权。 */
    @Test fun rejectedCatalogRequestEvictsOnlySubmittedCredential() {
        val cache = DeviceCredentialCache()
        val other = device.copy(deviceId = "other")
        cache.remember(device, "old")
        cache.remember(other, "old")
        cache.rejected("desk", "node", "old", IllegalStateException("network timeout"))
        assertEquals(2, cache.credentials.value.size)
        cache.remember(device, "new")
        cache.rejected("desk", "node", "old", IllegalStateException("验证码错误"))
        assertEquals("new", cache.credentials.value["desk" to "node"])
        val state = MutableStateFlow(ConsoleUiState(activeSessionEndpointId = "node"))
        refreshDeviceCatalog(CoroutineScope(Dispatchers.Unconfined), state, device,
            fetch = { throw MobileException.AuthFailed("denied") },
            onFailure = { cache.rejected("desk", "NODE", "new", it) })
        assertEquals(mapOf(("other" to "node") to "old"), cache.credentials.value)
        assertFalse(state.value.deviceApps.getValue("node").needsAutomaticRefresh(false))
        assertTrue(isDeviceAuthenticationError(IllegalArgumentException("验证码已过期")))
        cache.retain(listOf(other.copy(endpointId = "replaced")))
        assertTrue(cache.credentials.value.isEmpty())
    }
}
