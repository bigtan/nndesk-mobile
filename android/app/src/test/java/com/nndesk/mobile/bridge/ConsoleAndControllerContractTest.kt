// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.service.SafUriFileBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsoleAndControllerContractTest {

    @Test
    fun `sorts console devices with favorites first then online before offline`() {
        val raw = listOf(
            DeviceCardUi(
                deviceId = "offline-fav",
                endpointId = "111111111111",
                name = "Offline Favorite",
                reachability = DeviceReachability.OFFLINE,
                favorite = true,
                lastSeenEpochSecs = 100L,
            ),
            DeviceCardUi(
                deviceId = "online-normal",
                endpointId = "222222222222",
                name = "Online Normal",
                reachability = DeviceReachability.ONLINE,
                favorite = false,
                lastSeenEpochSecs = 200L,
            ),
            DeviceCardUi(
                deviceId = "online-fav",
                endpointId = "333333333333",
                name = "Online Favorite",
                reachability = DeviceReachability.ONLINE,
                favorite = true,
                lastSeenEpochSecs = 150L,
            ),
            DeviceCardUi(
                deviceId = "offline-normal",
                endpointId = "444444444444",
                name = "Offline Normal",
                reachability = DeviceReachability.OFFLINE,
                favorite = false,
                lastSeenEpochSecs = 300L,
            ),
        )

        val sorted = FakeConsoleBridge.sortConsoleDevices(raw)
        assertEquals(
            listOf("online-fav", "offline-fav", "online-normal", "offline-normal"),
            sorted.map { it.deviceId },
        )
    }

    @Test
    fun `switching session controller to VIEW_ONLY releases modifiers and blocks input`() {
        val session = FakeRemoteSessionController()
        session.sendKeyHid(HidKeyCodes.A, pressed = true, modifiersMask = 0)
        assertEquals(1, session.recordedHidEvents.size)

        session.setInteractionMode(SessionInteractionMode.VIEW_ONLY)
        assertEquals(1, session.modifiersReleaseCount)

        session.sendKeyHid(HidKeyCodes.C, pressed = true, modifiersMask = HidKeyCodes.MOD_CTRL)
        session.sendText("blocked")
        assertEquals(1, session.recordedHidEvents.size)
        assertTrue(session.recordedTextEvents.isEmpty())
    }

    @Test
    fun `prevents deleting device while remote session is active`() {
        val bridge = FakeConsoleBridge()
        val target = bridge.state.value.devices.first()
        bridge.openRemoteSession(
            ConnectSessionParams(
                targetTicketOrEndpoint = target.endpointId,
                deviceId = target.deviceId,
                displayNameHint = target.name,
            ),
        )

        bridge.deleteDevice(target.deviceId)
        assertTrue(bridge.state.value.devices.any { it.deviceId == target.deviceId })
        assertTrue(bridge.state.value.bannerIsError)

        bridge.disconnectAllSessions("test_done")
        bridge.deleteDevice(target.deviceId)
        assertFalse(bridge.state.value.devices.any { it.deviceId == target.deviceId })
    }

    @Test
    fun `sanitizes unsafe path characters from SAF upload filenames`() {
        assertEquals("report.pdf", SafUriFileBridge.sanitizeFileName("../../secret/report.pdf"))
        assertEquals("archive.zip", SafUriFileBridge.sanitizeFileName("C:\\temp\\archive.zip"))
        assertEquals("file.bin", SafUriFileBridge.sanitizeFileName("   "))
    }
}
