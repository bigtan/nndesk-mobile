// @author kongweiguang
package com.nndesk.mobile.ui.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * [SessionViewportGeometry] 与 [SessionNormalizedCoord] 的外置 JVM 单元测试：
 * 覆盖黑边剔除、无级焦点缩放、平移防越界夹紧、像素级正反算闭环与高刷档位推导。
 */
class SessionViewportMathTest {

    @Test
    fun `pillarbox landscape container rejects black bar touches and maps active rect accurately`() {
        // 2400x1080 (20:9 Pixel 8 横屏) 承载 1920x1080 (16:9 电脑桌面) -> 左右各 240px 黑边
        val geometry = SessionViewportGeometry(
            containerWidthPx = 2400f,
            containerHeightPx = 1080f,
            rawRemoteWidth = 1920,
            rawRemoteHeight = 1080,
        )

        assertEquals(240f, geometry.videoRect.left, 0.01f)
        assertEquals(0f, geometry.videoRect.top, 0.01f)
        assertEquals(1920f, geometry.videoRect.width, 0.01f)
        assertEquals(1080f, geometry.videoRect.height, 0.01f)

        // 左右黑边触点在非夹紧模式下必须返回 null（防止触屏直点误触桌面边缘）
        assertNull(geometry.containerToNormalized(120f, 540f, clampToBounds = false))
        assertNull(geometry.containerToNormalized(2280f, 540f, clampToBounds = false))

        // 拖拽途中开启夹紧时安全吸附至 0 与 65535
        val clampedLeft = geometry.containerToNormalized(80f, 540f, clampToBounds = true)
        assertNotNull(clampedLeft)
        assertEquals(0, clampedLeft!!.x)

        // 画面精确左上角与右下角映射至远端首尾像素
        val topLeft = geometry.containerToNormalized(240f, 0f)!!
        assertEquals(0 to 0, topLeft.toRemotePixel(1920, 1080))

        val bottomRight = geometry.containerToNormalized(2160f, 1080f)!!
        assertEquals(1919 to 1079, bottomRight.toRemotePixel(1920, 1080))
    }

    @Test
    fun `focal point pinch zoom keeps remote coordinate anchored beneath fingers`() {
        val initial = SessionViewportGeometry(
            containerWidthPx = 2400f,
            containerHeightPx = 1080f,
            rawRemoteWidth = 2560,
            rawRemoteHeight = 1440,
        )
        val focalX = 1520f
        val focalY = 360f
        val beforeUnit = initial.containerToUnit(focalX, focalY)!!

        val nextTransform = initial.applyPinchAndPan(
            focalX = focalX,
            focalY = focalY,
            zoomChange = 2.4f,
            panDeltaX = 0f,
            panDeltaY = 0f,
        )
        val zoomed = SessionViewportGeometry(
            containerWidthPx = 2400f,
            containerHeightPx = 1080f,
            rawRemoteWidth = 2560,
            rawRemoteHeight = 1440,
            rawTransform = nextTransform,
        )
        val afterUnit = zoomed.containerToUnit(focalX, focalY)!!

        assertEquals(beforeUnit.first, afterUnit.first, 1e-4f)
        assertEquals(beforeUnit.second, afterUnit.second, 1e-4f)
    }

    @Test
    fun `zoom and pan clamp enforces 1x to 4x bounds and prevents exposing empty margins`() {
        // 1.0x 缩放下任何平移尝试均归零居中
        val at1x = SessionViewportGeometry(
            containerWidthPx = 2400f,
            containerHeightPx = 1080f,
            rawRemoteWidth = 1920,
            rawRemoteHeight = 1080,
            rawTransform = ViewportTransform(zoom = 0.4f, panX = 500f, panY = -300f),
        )
        assertEquals(1.0f, at1x.transform.zoom, 0.001f)
        assertEquals(0f, at1x.transform.panX, 0.001f)
        assertEquals(0f, at1x.transform.panY, 0.001f)

        // 超出 4.0x 上限且带极端平移时，视频左右上下边缘绝不缩进容器内部
        val atMax = SessionViewportGeometry(
            containerWidthPx = 2400f,
            containerHeightPx = 1080f,
            rawRemoteWidth = 1920,
            rawRemoteHeight = 1080,
            rawTransform = ViewportTransform(zoom = 9.0f, panX = 99999f, panY = -99999f),
        )
        assertEquals(4.0f, atMax.transform.zoom, 0.001f)
        assertEquals(0f, atMax.videoRect.left, 0.05f)
        assertEquals(1080f, atMax.videoRect.bottom, 0.05f)
    }

    @Test
    fun `unitToContainer and containerToNormalized round trip is pixel exact when zoomed`() {
        val zoomed = SessionViewportGeometry(
            containerWidthPx = 2400f,
            containerHeightPx = 1080f,
            rawRemoteWidth = 2560,
            rawRemoteHeight = 1440,
            rawTransform = ViewportTransform(zoom = 3.2f, panX = -620f, panY = 410f),
        )
        val targetPxX = 2137
        val targetPxY = 193
        val u = targetPxX.toFloat() / (2560 - 1).toFloat()
        val v = targetPxY.toFloat() / (1440 - 1).toFloat()

        val (screenX, screenY) = zoomed.unitToContainer(u, v)
        val roundTripNorm = zoomed.containerToNormalized(screenX, screenY, clampToBounds = true)!!
        val (resolvedPxX, resolvedPxY) = roundTripNorm.toRemotePixel(2560, 1440)

        assertEquals(targetPxX, resolvedPxX)
        assertEquals(targetPxY, resolvedPxY)
    }

    @Test
    fun `cursor draw bounds locks hotspot onto exact container target coordinate`() {
        val geometry = SessionViewportGeometry(
            containerWidthPx = 2400f,
            containerHeightPx = 1080f,
            rawRemoteWidth = 3840,
            rawRemoteHeight = 2160,
            rawTransform = ViewportTransform(zoom = 1.8f, panX = 180f, panY = -120f),
        )
        val u = 0.37f
        val v = 0.64f
        val (expectedX, expectedY) = geometry.unitToContainer(u, v)
        val bounds = geometry.computeCursorDrawBounds(
            cursorU = u,
            cursorV = v,
            cursorWidthPx = 32,
            cursorHeightPx = 32,
            hotspotX = 10,
            hotspotY = 6,
        )!!

        val scaleX = bounds.width / 32f
        val scaleY = bounds.height / 32f
        assertEquals(expectedX, bounds.left + 10f * scaleX, 0.02f)
        assertEquals(expectedY, bounds.top + 6f * scaleY, 0.02f)
    }

    @Test
    fun `snapNearIdentityTransform and followCursorInZoomedViewport behave smoothly`() {
        val snapped = SessionViewportGeometry.snapNearIdentityTransform(
            ViewportTransform(zoom = 1.018f, panX = 12f, panY = -8f),
        )
        assertEquals(ViewportTransform(1f, 0f, 0f), snapped)

        val kept = SessionViewportGeometry.snapNearIdentityTransform(
            ViewportTransform(zoom = 1.35f, panX = 40f, panY = -20f),
        )
        assertEquals(1.35f, kept.zoom, 0.001f)

        val zoomed = SessionViewportGeometry(
            containerWidthPx = 2400f,
            containerHeightPx = 1080f,
            rawRemoteWidth = 1920,
            rawRemoteHeight = 1080,
            rawTransform = ViewportTransform(zoom = 2.5f, panX = 0f, panY = 0f),
        )
        // 光标推向最右端 u=0.98 时，画布中心应向左负向平移以将右边缘拉入安全视野内
        val followed = zoomed.followCursorInZoomedViewport(cursorU = 0.98f, cursorV = 0.5f)
        assertTrue(followed.panX < 0f)
        val followedGeo = SessionViewportGeometry(2400f, 1080f, 1920, 1080, followed)
        val (visibleCursorX, _) = followedGeo.unitToContainer(0.98f, 0.5f)
        assertTrue(visibleCursorX <= 2400f)
    }

    @Test
    fun `supported fps tiers and adaptive mobile resolution align to hardware rules`() {
        assertEquals(listOf(30, 60), SessionViewportGeometry.computeSupportedFpsTiers(60f))
        assertEquals(listOf(30, 60, 90), SessionViewportGeometry.computeSupportedFpsTiers(89.9f))
        assertEquals(listOf(30, 60, 90, 120), SessionViewportGeometry.computeSupportedFpsTiers(120f))

        val (landW, landH) = SessionViewportGeometry.computeAdaptiveMobileResolution(
            screenWidthPx = 2397,
            screenHeightPx = 1083,
            isLandscape = true,
        )
        assertTrue(landW > landH)
        assertEquals(0, landW % 8)
        assertEquals(0, landH % 8)
        assertTrue(abs((landW.toFloat() / landH.toFloat()) - (2397f / 1083f)) < 0.02f)
    }
}
