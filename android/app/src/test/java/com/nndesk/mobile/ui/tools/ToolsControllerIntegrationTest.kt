// @author kongweiguang
package com.nndesk.mobile.ui.tools

import com.nndesk.mobile.bridge.FakeFileTransferController
import com.nndesk.mobile.bridge.FakeTerminalController
import com.nndesk.mobile.bridge.MAX_TERMINAL_SESSIONS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 远程终端与文件传输控制器核心业务闭环单元测试：验证 5 会话配额上限、重命名、输入回显、选区提取与目录新建。
 */
class ToolsControllerIntegrationTest {

    /** 验证持久化终端会话严格限制最多 5 个，且支持重命名、输入与选区文本提取。 */
    @Test
    fun terminalController_enforcesFiveSessionCapAndSupportsRenameAndSelection() {
        val controller = FakeTerminalController()
        // 初始已有 1 个会话，再新建 4 个应全部成功达到 5 个上限
        repeat(4) { idx ->
            controller.createSession(shell = "pwsh", name = "会话-${idx + 2}", rows = 24, cols = 80)
        }
        assertEquals(MAX_TERMINAL_SESSIONS, controller.state.value.sessions.size)

        // 第 6 个会话必须被拒绝并给出明确中文错误提示
        controller.createSession(shell = "cmd", rows = 24, cols = 80)
        assertEquals(MAX_TERMINAL_SESSIONS, controller.state.value.sessions.size)
        assertNotNull(controller.state.value.errorMessage)

        // 重命名并写入命令验证网格输出与选区提取
        val activeId = controller.state.value.activeSessionId!!
        controller.renameSession(activeId, "生产服务器")
        assertEquals(
            "生产服务器",
            controller.state.value.sessions.first { it.sessionId == activeId }.name,
        )

        controller.sendStdin("cargo test".encodeToByteArray())
        val lineText = controller.extractSelectionText(1, 0, 1, 20)
        assertTrue(lineText.contains("cargo test"))
    }

    /** 验证文件传输控制器支持新建远端文件夹、返回上级至盘符根列表与状态清理。 */
    @Test
    fun fileTransferController_supportsCreateFolderAndNavigateToRoots() {
        val controller = FakeFileTransferController()
        controller.createRemoteDirectory("Builds")
        assertTrue(controller.state.value.entries.any { it.name == "Builds" })

        controller.navigateToRoots()
        assertEquals("", controller.state.value.currentPath)
        assertTrue(controller.state.value.entries.isNotEmpty())
    }
}
