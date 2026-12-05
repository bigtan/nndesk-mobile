// @author kongweiguang
package com.nndesk.mobile.ui.tools

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 远程终端网格行列尺寸计算、双指字号钳制、二维文本选区与 VT/IME 转义序列编码单元测试。
 */
class TerminalMathAndInputTest {

    /** 验证正常像素视口与单字符宽高下能精确向下取整计算 `(rows, cols)`。 */
    @Test
    fun computeGridDimensions_normalViewport_calculatesExactRowsAndCols() {
        val dims = computeTerminalGridDimensions(
            canvasWidthPx = 820f,
            canvasHeightPx = 410f,
            cellWidthPx = 8f,
            cellHeightPx = 20f,
            horizontalPaddingPx = 20f,
            verticalPaddingPx = 10f,
        )
        assertEquals(20, dims.rows)
        assertEquals(100, dims.cols)
    }

    /** 验证未完成首帧测量、零值或非有限浮点时安全回退为标准 `24 × 80`，绝不除零崩溃。 */
    @Test
    fun computeGridDimensions_invalidOrZeroInputs_fallsBackSafely() {
        assertEquals(
            TerminalGridDimensions(rows = 24, cols = 80),
            computeTerminalGridDimensions(0f, 500f, 8f, 18f),
        )
        assertEquals(
            TerminalGridDimensions(rows = 24, cols = 80),
            computeTerminalGridDimensions(Float.NaN, 500f, 8f, 18f),
        )
        assertEquals(
            TerminalGridDimensions(rows = 24, cols = 80),
            computeTerminalGridDimensions(800f, 500f, 0.5f, 18f),
        )
    }

    /** 验证极端狭窄或超大分辨率下，行列数严格钳制在协议层合法区间 `[1..500] × [2..1000]`。 */
    @Test
    fun computeGridDimensions_extremeBounds_clampsWithinProtocolLimits() {
        val tiny = computeTerminalGridDimensions(
            canvasWidthPx = 5f,
            canvasHeightPx = 5f,
            cellWidthPx = 10f,
            cellHeightPx = 20f,
            horizontalPaddingPx = 16f,
            verticalPaddingPx = 16f,
        )
        assertEquals(MIN_TERMINAL_ROWS, tiny.rows)
        assertEquals(MIN_TERMINAL_COLS, tiny.cols)

        val huge = computeTerminalGridDimensions(
            canvasWidthPx = 50_000f,
            canvasHeightPx = 50_000f,
            cellWidthPx = 6f,
            cellHeightPx = 12f,
        )
        assertEquals(MAX_TERMINAL_ROWS, huge.rows)
        assertEquals(MAX_TERMINAL_COLS, huge.cols)
    }

    /** 验证双指捏合字号严格钳制在 `[10sp, 20sp]` 并按 `0.5sp` 量化。 */
    @Test
    fun clampTerminalFontSizeSp_enforcesRangeAndStep() {
        assertEquals(10f, clampTerminalFontSizeSp(6.2f), 0.001f)
        assertEquals(20f, clampTerminalFontSizeSp(28.0f), 0.001f)
        assertEquals(14.5f, clampTerminalFontSizeSp(14.48f), 0.001f)
        assertEquals(DEFAULT_TERMINAL_FONT_SP, clampTerminalFontSizeSp(Float.NaN), 0.001f)
    }

    /** 验证触控点坐标映射与反向拖拽选区文本提取（含东亚双宽字符 `wideSpacer` 去重）。 */
    @Test
    fun selectionRange_reverseDragAndWideChars_extractsCleanText() {
        val startCoord = mapPointToTerminalCell(
            xPx = 50f,
            yPx = 35f,
            padXPx = 10f,
            padYPx = 10f,
            cellWidthPx = 10f,
            cellHeightPx = 20f,
            rows = 5,
            cols = 10,
        )
        assertEquals(TerminalCellCoord(row = 1, col = 4), startCoord)

        val rows = listOf(
            listOf(
                TerminalSelectableCell('你'),
                TerminalSelectableCell(' ', wideSpacer = true),
                TerminalSelectableCell('好'),
                TerminalSelectableCell(' ', wideSpacer = true),
                TerminalSelectableCell(' '),
            ),
            listOf(
                TerminalSelectableCell('l'),
                TerminalSelectableCell('s'),
                TerminalSelectableCell(' '),
                TerminalSelectableCell('-'),
                TerminalSelectableCell('l'),
            ),
        )
        // 反向从第 1 行第 4 列拖回第 0 行第 0 列
        val selection = TerminalSelectionRange(
            start = TerminalCellCoord(1, 4),
            end = TerminalCellCoord(0, 0),
        )
        assertTrue(selection.isNonEmpty)
        assertTrue(selection.contains(0, 2))
        assertFalse(selection.contains(2, 0))
        assertEquals("你好\nls -l", selection.extractText(totalRows = 2) { rows[it] })
    }

    /** 验证极客快捷栏各功能键与常用符号生成标准 VT/ANSI 转义字节序列。 */
    @Test
    fun encodeShortcutKey_generatesStandardAnsiEscapeSequences() {
        assertArrayEquals(byteArrayOf(0x1B), encodeShortcutKey(TerminalShortcutKey.ESC))
        assertArrayEquals(byteArrayOf(0x09), encodeShortcutKey(TerminalShortcutKey.TAB))
        assertArrayEquals(
            "\u001B[Z".encodeToByteArray(),
            encodeShortcutKey(TerminalShortcutKey.TAB, shiftPressed = true),
        )
        assertNull(encodeShortcutKey(TerminalShortcutKey.CTRL))
        assertArrayEquals(byteArrayOf(0x03), encodeShortcutKey(TerminalShortcutKey.CTRL_C))
        assertArrayEquals(byteArrayOf(0x04), encodeShortcutKey(TerminalShortcutKey.CTRL_D))
        assertArrayEquals(byteArrayOf(0x0C), encodeShortcutKey(TerminalShortcutKey.CTRL_L))
        assertArrayEquals("\u001B[A".encodeToByteArray(), encodeShortcutKey(TerminalShortcutKey.ARROW_UP))
        assertArrayEquals("\u001B[B".encodeToByteArray(), encodeShortcutKey(TerminalShortcutKey.ARROW_DOWN))
        assertArrayEquals("\u001B[D".encodeToByteArray(), encodeShortcutKey(TerminalShortcutKey.ARROW_LEFT))
        assertArrayEquals("\u001B[C".encodeToByteArray(), encodeShortcutKey(TerminalShortcutKey.ARROW_RIGHT))
        assertArrayEquals(
            "\u001BOA".encodeToByteArray(),
            encodeShortcutKey(TerminalShortcutKey.ARROW_UP, appCursorMode = true),
        )
        assertArrayEquals("/".encodeToByteArray(), encodeShortcutKey(TerminalShortcutKey.SLASH))
        assertArrayEquals("-".encodeToByteArray(), encodeShortcutKey(TerminalShortcutKey.DASH))
        assertArrayEquals("|".encodeToByteArray(), encodeShortcutKey(TerminalShortcutKey.PIPE))
        assertArrayEquals("~".encodeToByteArray(), encodeShortcutKey(TerminalShortcutKey.TILDE))
        assertArrayEquals("_".encodeToByteArray(), encodeShortcutKey(TerminalShortcutKey.UNDERSCORE))
        assertArrayEquals("*".encodeToByteArray(), encodeShortcutKey(TerminalShortcutKey.ASTERISK))
        assertArrayEquals("&".encodeToByteArray(), encodeShortcutKey(TerminalShortcutKey.AMPERSAND))
        assertArrayEquals(">".encodeToByteArray(), encodeShortcutKey(TerminalShortcutKey.GREATER_THAN))
    }

    /** 验证三态粘滞 Ctrl 状态机支持单击单次、300ms 双击常驻锁定与消费归位。 */
    @Test
    fun ctrlLatchState_transitionsIdleLatchedLockedCorrectly() {
        val s1 = nextTerminalCtrlLatchState(TerminalCtrlLatchState.IDLE, elapsedSinceLastTapMs = 999L)
        assertEquals(TerminalCtrlLatchState.LATCHED, s1)
        assertEquals(TerminalCtrlLatchState.IDLE, s1.afterComboConsumed())

        val s2 = nextTerminalCtrlLatchState(s1, elapsedSinceLastTapMs = 180L)
        assertEquals(TerminalCtrlLatchState.LOCKED, s2)
        assertEquals(TerminalCtrlLatchState.LOCKED, s2.afterComboConsumed())

        val s3 = nextTerminalCtrlLatchState(s2, elapsedSinceLastTapMs = 100L)
        assertEquals(TerminalCtrlLatchState.IDLE, s3)
    }

    /** 验证硬件键与 Ctrl 修饰字母组合编码正确。 */
    @Test
    fun encodeSpecialAndCtrlKeys_encodesControlAndFunctionKeys() {
        assertArrayEquals(byteArrayOf(0x01), encodeCtrlCharacter('a'))
        assertArrayEquals(byteArrayOf(0x1A), encodeCtrlCharacter('Z'))
        assertArrayEquals(byteArrayOf(0x0D), encodeTerminalSpecialKey("enter"))
        assertArrayEquals(byteArrayOf(0x7F), encodeTerminalSpecialKey("backspace"))
        assertArrayEquals("\u001B[3~".encodeToByteArray(), encodeTerminalSpecialKey("forward_del"))
        assertArrayEquals("\u001BOP".encodeToByteArray(), encodeTerminalSpecialKey("f1"))
        assertArrayEquals("\u001B[24~".encodeToByteArray(), encodeTerminalSpecialKey("f12"))
        assertArrayEquals(
            byteArrayOf(0x1B, 'f'.code.toByte()),
            encodeTerminalSpecialKey("f", alt = true, unicodeChar = 'f'),
        )
    }

    /** 验证中文拼音候选未确认时不误发字母，上屏后完整发送 UTF-8 文本，空行退格发送 `0x7F`。 */
    @Test
    fun decodeImeBufferCommit_supportsChineseComposingVoiceAndBackspace() {
        // 1. 正在输入拼音（composing 未落定），不提前发送半截字母
        val composing = decodeImeBufferCommit(
            currentText = "${TERMINAL_IME_SENTINEL}nihao",
            hasActiveComposition = true,
            ctrlArmed = false,
        )
        assertEquals(0, composing.bytesToSend.size)
        assertEquals("${TERMINAL_IME_SENTINEL}nihao", composing.nextBufferText)

        // 2. 中文或语音输入整句确认上屏，发送完整 UTF-8 并重置哨兵
        val committed = decodeImeBufferCommit(
            currentText = "${TERMINAL_IME_SENTINEL}echo 你好世界\n",
            hasActiveComposition = false,
            ctrlArmed = false,
        )
        assertArrayEquals("echo 你好世界\r".encodeToByteArray(), committed.bytesToSend)
        assertEquals(TERMINAL_IME_SENTINEL, committed.nextBufferText)

        // 3. 在空提示符处按软键盘退格删除哨兵，准确还原为 0x7F
        val backspace = decodeImeBufferCommit(
            currentText = "",
            hasActiveComposition = false,
            ctrlArmed = false,
        )
        assertArrayEquals(byteArrayOf(0x7F), backspace.bytesToSend)
        assertEquals(TERMINAL_IME_SENTINEL, backspace.nextBufferText)

        // 4. 点亮单次 Ctrl 后在软键盘输入 'z'，准确转为 0x1A 并自动熄灭粘滞位
        val ctrlZ = decodeImeBufferCommit(
            currentText = "${TERMINAL_IME_SENTINEL}z",
            hasActiveComposition = false,
            ctrlArmed = true,
        )
        assertArrayEquals(byteArrayOf(0x1A), ctrlZ.bytesToSend)
        assertTrue(ctrlZ.consumeCtrlArmed)
    }
}
