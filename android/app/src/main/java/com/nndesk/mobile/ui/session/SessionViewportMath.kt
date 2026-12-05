// @author kongweiguang
package com.nndesk.mobile.ui.session

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 协议层归一化屏幕坐标（`0..=65535` 对应 `[0.0, 1.0]`），与 Rust `NormalizedCoord` 保持 1:1 数学同构。
 */
data class SessionNormalizedCoord(
    val x: Int,
    val y: Int,
) {
    /**
     * 还原为 `[0.0f, 1.0f]` 浮点单位坐标，供本地 0ms 光标层与桥接层共享。
     */
    fun toUnit(): Pair<Float, Float> {
        val ux = (x.coerceIn(0, MAX_USHORT) / MAX_USHORT.toFloat()).coerceIn(0f, 1f)
        val uy = (y.coerceIn(0, MAX_USHORT) / MAX_USHORT.toFloat()).coerceIn(0f, 1f)
        return ux to uy
    }

    /**
     * 将归一化坐标映射为远端显示器的整数像素坐标，采用与协议层完全一致的四舍五入整数算术，确保不越界。
     */
    fun toRemotePixel(remoteWidth: Int, remoteHeight: Int): Pair<Int, Int> {
        if (remoteWidth <= 0 || remoteHeight <= 0) {
            return 0 to 0
        }
        val maxX = (remoteWidth - 1).toLong()
        val maxY = (remoteHeight - 1).toLong()
        val half = MAX_USHORT.toLong() / 2L
        val px = ((x.coerceIn(0, MAX_USHORT).toLong() * maxX) + half) / MAX_USHORT.toLong()
        val py = ((y.coerceIn(0, MAX_USHORT).toLong() * maxY) + half) / MAX_USHORT.toLong()
        return px.toInt() to py.toInt()
    }

    companion object {
        const val MAX_USHORT: Int = 65535

        /**
         * 从 `[0.0f, 1.0f]` 单位浮点坐标安全夹紧转换；`NaN` 或无穷大归零以防越界漂移。
         */
        fun fromUnit(u: Float, v: Float): SessionNormalizedCoord {
            val nx = if (u.isFinite()) {
                (u.coerceIn(0f, 1f) * MAX_USHORT.toFloat()).roundToInt().coerceIn(0, MAX_USHORT)
            } else {
                0
            }
            val ny = if (v.isFinite()) {
                (v.coerceIn(0f, 1f) * MAX_USHORT.toFloat()).roundToInt().coerceIn(0, MAX_USHORT)
            } else {
                0
            }
            return SessionNormalizedCoord(nx, ny)
        }
    }
}

/**
 * 纯几何浮点矩形，规避 JVM 单元测试对 `android.graphics.RectF` 桩实现的依赖。
 */
data class SessionRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
    val centerX: Float get() = left + width * 0.5f
    val centerY: Float get() = top + height * 0.5f
    val isEmpty: Boolean get() = !width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f

    /**
     * 判断点 `(x, y)` 是否落在有效矩形闭区间内。
     */
    fun contains(x: Float, y: Float): Boolean {
        if (isEmpty || !x.isFinite() || !y.isFinite()) return false
        return x >= left && x <= right && y >= top && y <= bottom
    }
}

/**
 * 会话画布的双指无级缩放（`1.0x – 4.0x`）与中心平移状态。
 * `panX`、`panY` 定义为放大后视频中心相对容器几何中心的像素偏移量。
 */
data class ViewportTransform(
    val zoom: Float = MIN_ZOOM,
    val panX: Float = 0f,
    val panY: Float = 0f,
) {
    val isZoomed: Boolean get() = zoom > 1.01f

    companion object {
        const val MIN_ZOOM: Float = 1.0f
        const val MAX_ZOOM: Float = 4.0f
    }
}

/**
 * 本地 0ms 光标在画布容器坐标系中的精确绘制边界，确保热点严格对齐目标点。
 */
data class CursorDrawBounds(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val hotspotScreenX: Float,
    val hotspotScreenY: Float,
)

/**
 * 远程桌面视口几何真值计算器：
 * 统一负责 Letterbox/Pillarbox 黑边扣除、`1.0x – 4.0x` 焦点缩放、平移边界夹紧、
 * 触控点归一化坐标正算与 0ms 本地光标屏幕坐标反算，杜绝任何倍率下的点击偏移。
 */
class SessionViewportGeometry(
    val containerWidthPx: Float,
    val containerHeightPx: Float,
    rawRemoteWidth: Int,
    rawRemoteHeight: Int,
    rawTransform: ViewportTransform = ViewportTransform(),
) {
    val remoteWidth: Int = if (rawRemoteWidth > 0) rawRemoteWidth else DEFAULT_REMOTE_WIDTH
    val remoteHeight: Int = if (rawRemoteHeight > 0) rawRemoteHeight else DEFAULT_REMOTE_HEIGHT

    /**
     * `1.0x` 基准等比居中视口矩形（扣除上下 Letterbox 或左右 Pillarbox 黑边后的纯净画面区）。
     */
    val baseVideoRect: SessionRect = computeBaseFitRect(
        containerWidth = containerWidthPx,
        containerHeight = containerHeightPx,
        remoteWidth = remoteWidth,
        remoteHeight = remoteHeight,
    )

    /**
     * 经过倍率与边缘防露底夹紧后的有效变换参数。
     */
    val transform: ViewportTransform = clampTransform(
        containerWidth = containerWidthPx,
        containerHeight = containerHeightPx,
        baseRect = baseVideoRect,
        candidate = rawTransform,
    )

    /**
     * 叠加当前缩放与平移后，远端桌面画面在容器坐标系中的真实有效矩形。
     */
    val videoRect: SessionRect = if (baseVideoRect.isEmpty) {
        SessionRect(0f, 0f, 0f, 0f)
    } else {
        val scaledW = baseVideoRect.width * transform.zoom
        val scaledH = baseVideoRect.height * transform.zoom
        val cx = containerWidthPx * 0.5f + transform.panX
        val cy = containerHeightPx * 0.5f + transform.panY
        SessionRect(
            left = cx - scaledW * 0.5f,
            top = cy - scaledH * 0.5f,
            width = scaledW,
            height = scaledH,
        )
    }

    /**
     * 将容器内的触控像素坐标 `(x, y)` 正算为远端桌面 `[0.0f, 1.0f]` 单位坐标。
     * - 当 `clampToBounds == false` 且触点落在黑边区域时返回 `null`，避免触屏直点模式误触边缘；
     * - 当 `clampToBounds == true`（如已起手拖拽途中滑出画面边缘）时安全夹紧至 `[0.0f, 1.0f]`。
     */
    fun containerToUnit(
        x: Float,
        y: Float,
        clampToBounds: Boolean = false,
    ): Pair<Float, Float>? {
        if (videoRect.isEmpty || !x.isFinite() || !y.isFinite()) {
            return null
        }
        val rawU = (x - videoRect.left) / videoRect.width
        val rawV = (y - videoRect.top) / videoRect.height
        if (!clampToBounds && (rawU < 0f || rawU > 1f || rawV < 0f || rawV > 1f)) {
            return null
        }
        return rawU.coerceIn(0f, 1f) to rawV.coerceIn(0f, 1f)
    }

    /**
     * 将容器触控像素坐标映射为协议 `0..=65535` 归一化坐标；黑边外（且未启用夹紧）返回 `null`。
     */
    fun containerToNormalized(
        x: Float,
        y: Float,
        clampToBounds: Boolean = false,
    ): SessionNormalizedCoord? {
        val (u, v) = containerToUnit(x, y, clampToBounds) ?: return null
        return SessionNormalizedCoord.fromUnit(u, v)
    }

    /**
     * 将远端桌面 `[0.0f, 1.0f]` 单位坐标反算为当前缩放平移态下的容器屏幕像素坐标。
     */
    fun unitToContainer(u: Float, v: Float): Pair<Float, Float> {
        if (videoRect.isEmpty) {
            return 0f to 0f
        }
        val clampedU = if (u.isFinite()) u.coerceIn(0f, 1f) else 0.5f
        val clampedV = if (v.isFinite()) v.coerceIn(0f, 1f) else 0.5f
        val sx = videoRect.left + clampedU * videoRect.width
        val sy = videoRect.top + clampedV * videoRect.height
        return sx to sy
    }

    /**
     * 以双指焦点 `(focalX, focalY)` 为锚点叠加无级缩放与平移增量，并自动夹紧视口边界：
     * 保证双指张开时手指下方的远端像素严格停留在原屏幕焦点，松手或缩回 `1.0x` 时平滑居中归零。
     */
    fun applyPinchAndPan(
        focalX: Float,
        focalY: Float,
        zoomChange: Float,
        panDeltaX: Float,
        panDeltaY: Float,
    ): ViewportTransform {
        if (baseVideoRect.isEmpty) return ViewportTransform()
        val safeMul = if (zoomChange.isFinite() && zoomChange > 0f) zoomChange else 1f
        val safeDx = if (panDeltaX.isFinite()) panDeltaX else 0f
        val safeDy = if (panDeltaY.isFinite()) panDeltaY else 0f

        val oldZoom = transform.zoom
        val newZoom = (oldZoom * safeMul).coerceIn(
            ViewportTransform.MIN_ZOOM,
            ViewportTransform.MAX_ZOOM,
        )
        val ratio = newZoom / oldZoom
        val centerX = containerWidthPx * 0.5f
        val centerY = containerHeightPx * 0.5f
        val fx = if (focalX.isFinite()) focalX else centerX
        val fy = if (focalY.isFinite()) focalY else centerY

        val anchoredPanX = (fx - centerX) * (1f - ratio) + transform.panX * ratio + safeDx
        val anchoredPanY = (fy - centerY) * (1f - ratio) + transform.panY * ratio + safeDy

        return clampTransform(
            containerWidth = containerWidthPx,
            containerHeight = containerHeightPx,
            baseRect = baseVideoRect,
            candidate = ViewportTransform(zoom = newZoom, panX = anchoredPanX, panY = anchoredPanY),
        )
    }

    /**
     * 鼠标指针模式在画布放大（`zoom > 1.0x`）时的视口自动跟随计算：
     * 当 0ms 本地光标逼近可视容器边缘安全区内侧时，平滑推移画布使光标始终处于可见视野中。
     */
    fun followCursorInZoomedViewport(
        cursorU: Float,
        cursorV: Float,
        marginFraction: Float = 0.08f,
    ): ViewportTransform {
        if (!transform.isZoomed || videoRect.isEmpty) {
            return transform
        }
        val (screenX, screenY) = unitToContainer(cursorU, cursorV)
        val marginX = containerWidthPx * marginFraction.coerceIn(0f, 0.25f)
        val marginY = containerHeightPx * marginFraction.coerceIn(0f, 0.25f)

        var adjustX = 0f
        if (screenX < marginX) {
            adjustX = marginX - screenX
        } else if (screenX > containerWidthPx - marginX) {
            adjustX = (containerWidthPx - marginX) - screenX
        }

        var adjustY = 0f
        if (screenY < marginY) {
            adjustY = marginY - screenY
        } else if (screenY > containerHeightPx - marginY) {
            adjustY = (containerHeightPx - marginY) - screenY
        }

        if (abs(adjustX) < 0.5f && abs(adjustY) < 0.5f) {
            return transform
        }
        return clampTransform(
            containerWidth = containerWidthPx,
            containerHeight = containerHeightPx,
            baseRect = baseVideoRect,
            candidate = ViewportTransform(
                zoom = transform.zoom,
                panX = transform.panX + adjustX,
                panY = transform.panY + adjustY,
            ),
        )
    }

    /**
     * 计算本地 0ms 光标在画布上的精确绘制矩形：
     * 热点 `(hotspotX, hotspotY)` 严格锚定在 `unitToContainer(cursorU, cursorV)` 上，实现零像素视差。
     */
    fun computeCursorDrawBounds(
        cursorU: Float,
        cursorV: Float,
        cursorWidthPx: Int,
        cursorHeightPx: Int,
        hotspotX: Int,
        hotspotY: Int,
        minPixelScale: Float = 0.85f,
    ): CursorDrawBounds? {
        if (videoRect.isEmpty || cursorWidthPx <= 0 || cursorHeightPx <= 0) {
            return null
        }
        val (screenX, screenY) = unitToContainer(cursorU, cursorV)
        val rawScale = videoRect.width / remoteWidth.toFloat()
        val effectiveScale = max(rawScale, minPixelScale.coerceAtLeast(0.25f))
        val drawW = cursorWidthPx * effectiveScale
        val drawH = cursorHeightPx * effectiveScale
        val drawLeft = screenX - hotspotX * effectiveScale
        val drawTop = screenY - hotspotY * effectiveScale
        return CursorDrawBounds(
            left = drawLeft,
            top = drawTop,
            width = drawW,
            height = drawH,
            hotspotScreenX = screenX,
            hotspotScreenY = screenY,
        )
    }

    companion object {
        const val DEFAULT_REMOTE_WIDTH: Int = 1920
        const val DEFAULT_REMOTE_HEIGHT: Int = 1080

        /**
         * 计算 `1.0x` 下保持远端真实宽高比的居中拟合矩形（扣除 Letterbox/Pillarbox 黑边）。
         */
        fun computeBaseFitRect(
            containerWidth: Float,
            containerHeight: Float,
            remoteWidth: Int,
            remoteHeight: Int,
        ): SessionRect {
            if (!containerWidth.isFinite() || !containerHeight.isFinite() ||
                containerWidth <= 0f || containerHeight <= 0f ||
                remoteWidth <= 0 || remoteHeight <= 0
            ) {
                return SessionRect(0f, 0f, 0f, 0f)
            }
            val scale = min(
                containerWidth / remoteWidth.toFloat(),
                containerHeight / remoteHeight.toFloat(),
            )
            val fitW = remoteWidth * scale
            val fitH = remoteHeight * scale
            val left = (containerWidth - fitW) * 0.5f
            val top = (containerHeight - fitH) * 0.5f
            return SessionRect(left = left, top = top, width = fitW, height = fitH)
        }

        /**
         * 夹紧缩放倍率至 `[1.0x, 4.0x]`，并限制平移偏移量：
         * - 若某轴放大后画面仍窄于容器，强制该轴 `pan = 0f` 严格居中；
         * - 若放大后画面超出容器，限制 `pan` 在 `[-maxPan, +maxPan]`，防止画面拖空露出多余黑边。
         */
        fun clampTransform(
            containerWidth: Float,
            containerHeight: Float,
            baseRect: SessionRect,
            candidate: ViewportTransform,
        ): ViewportTransform {
            if (baseRect.isEmpty || !containerWidth.isFinite() || !containerHeight.isFinite()) {
                return ViewportTransform()
            }
            val safeZoom = if (candidate.zoom.isFinite()) {
                candidate.zoom.coerceIn(ViewportTransform.MIN_ZOOM, ViewportTransform.MAX_ZOOM)
            } else {
                ViewportTransform.MIN_ZOOM
            }
            val scaledW = baseRect.width * safeZoom
            val scaledH = baseRect.height * safeZoom
            val maxPanX = max(0f, (scaledW - containerWidth) * 0.5f)
            val maxPanY = max(0f, (scaledH - containerHeight) * 0.5f)
            val clampedPanX = if (candidate.panX.isFinite() && maxPanX > 0f) {
                candidate.panX.coerceIn(-maxPanX, maxPanX)
            } else {
                0f
            }
            val clampedPanY = if (candidate.panY.isFinite() && maxPanY > 0f) {
                candidate.panY.coerceIn(-maxPanY, maxPanY)
            } else {
                0f
            }
            return ViewportTransform(zoom = safeZoom, panX = clampedPanX, panY = clampedPanY)
        }

        /**
         * 双指捏合松手时的近似归位磁吸：当缩放倍率回落至 `<= 1.02x` 时自动吸附回 `1.0x` 严格居中，
         * 避免残留微弱放大导致边缘轻微被裁切（对齐 `design-mobile.md` §4.1）。
         */
        fun snapNearIdentityTransform(
            candidate: ViewportTransform,
            snapThreshold: Float = 1.02f,
        ): ViewportTransform {
            return if (!candidate.zoom.isFinite() || candidate.zoom <= snapThreshold) {
                ViewportTransform(zoom = ViewportTransform.MIN_ZOOM, panX = 0f, panY = 0f)
            } else {
                candidate
            }
        }

        /**
         * 根据本机物理屏幕真实最高刷新率动态生成可选帧率档位（`30 / 60 / 90 / 120 fps`）。
         * 留出 `2~5Hz` 面板上报浮点容差（如 `59.94Hz`、`89.9Hz`、`119.88Hz`）。
         */
        fun computeSupportedFpsTiers(displayMaxRefreshHz: Float): List<Int> {
            val hz = if (displayMaxRefreshHz.isFinite() && displayMaxRefreshHz > 0f) {
                displayMaxRefreshHz
            } else {
                60f
            }
            return buildList {
                add(30)
                add(60)
                if (hz >= 88f) add(90)
                if (hz >= 115f) add(120)
            }
        }

        /**
         * 计算「自适应手机屏幕比例」虚拟显示器的推荐分辨率：
         * 严格保持当前横/竖屏宽高比，限制长边不超过 `maxLongEdge`，并按 8 像素对齐以满足硬编器宏块要求。
         */
        fun computeAdaptiveMobileResolution(
            screenWidthPx: Int,
            screenHeightPx: Int,
            isLandscape: Boolean = true,
            maxLongEdge: Int = 2400,
        ): Pair<Int, Int> {
            val rawW = max(screenWidthPx, 1)
            val rawH = max(screenHeightPx, 1)
            val longSide = max(rawW, rawH)
            val shortSide = min(rawW, rawH)
            val targetLong = min(longSide, max(maxLongEdge, 1280))
            val ratio = shortSide.toDouble() / longSide.toDouble()
            val alignedLong = alignToMultipleOf8(targetLong).coerceAtLeast(640)
            val alignedShort = alignToMultipleOf8((alignedLong * ratio).roundToInt()).coerceAtLeast(360)
            return if (isLandscape) {
                alignedLong to alignedShort
            } else {
                alignedShort to alignedLong
            }
        }

        private fun alignToMultipleOf8(value: Int): Int = ((value + 4) / 8) * 8
    }
}
