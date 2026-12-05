// @author kongweiguang
package com.nndesk.mobile.ui.session

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.view.Display
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.nndesk.mobile.bridge.RemoteSessionController
import com.nndesk.mobile.theme.NnDeskTheme

/**
 * 远程桌面会话窗口沉浸式横竖屏、系统栏隐藏、刘海挖孔延展与屏幕常亮生命周期控制器：
 * - 默认进入会话自动锁定 `SENSOR_LANDSCAPE` 横屏并隐藏状态栏与导航栏（边缘内滑可临时唤出半透系统栏）；
 * - 支持用户在控制中心手动切换竖屏（`PORTRAIT`）与横屏；
 * - 离开远控页面时精确还原进入前的屏幕方向、系统栏显隐、挖孔模式与息屏策略，绝不污染主控台页面。
 */
@Composable
fun SessionWindowImmersiveEffect(landscapeLocked: Boolean) {
    val context = LocalContext.current
    val view = LocalView.current
    if (view.isInEditMode) return

    val activity = remember(context) { context.findActivity() }

    // 记录进入会话前的原始窗口状态以便退出时无损恢复
    DisposableEffect(activity, view) {
        val prevOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val prevKeepScreenOn = view.keepScreenOn
        val window = activity?.window
        val prevCutoutMode = window?.attributes?.layoutInDisplayCutoutMode

        view.keepScreenOn = true
        if (window != null) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val attrs = window.attributes
            attrs.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = attrs

            val controller = WindowCompat.getInsetsController(window, view)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }

        onDispose {
            view.keepScreenOn = prevKeepScreenOn
            if (activity != null && !activity.isChangingConfigurations) {
                activity.requestedOrientation = if (
                    prevOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE ||
                    prevOrientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                ) {
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                } else {
                    prevOrientation
                }
            }
            if (window != null) {
                if (prevCutoutMode != null) {
                    val attrs = window.attributes
                    attrs.layoutInDisplayCutoutMode = prevCutoutMode
                    window.attributes = attrs
                }
                WindowCompat.getInsetsController(window, view)
                    .show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    // 响应控制中心「横竖屏切换」实时变更 Activity 方向并维持沉浸式系统栏隐藏
    SideEffect {
        if (activity != null) {
            val targetOrientation = if (landscapeLocked) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            if (activity.requestedOrientation != targetOrientation) {
                activity.requestedOrientation = targetOrientation
            }
            val controller = WindowCompat.getInsetsController(activity.window, view)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }
}

/**
 * 读取本机物理显示屏支持的真实最高刷新率（Hz），供控制中心动态开放 `30 / 60 / 90 / 120 fps` 档位。
 */
@Composable
fun rememberDeviceMaxRefreshHz(): Float {
    val context = LocalContext.current
    val view = LocalView.current
    return remember(context, view) {
        if (view.isInEditMode) {
            60f
        } else {
            resolveDisplayMaxRefreshHz(view.display ?: context.findActivity()?.windowManager?.defaultDisplaySafe())
        }
    }
}

/**
 * 零拷贝硬件解码 `SurfaceView` 视频渲染画布：
 * 1. 容器铺满 `videoCanvasBackdrop` 纯黑衬底，`SurfaceView` 按 `geometry.baseVideoRect` 等比居中布局，
 *    从根源避免 20:9 全面屏把 16:9 电脑桌面横向拉伸变形；
 * 2. 通过原生 `SurfaceView` 的硬件合成矩阵（`scaleX / scaleY / translationX / translationY`）执行 `1.0x–4.0x`
 *    无级缩放与平移，避免在捏合手势中频繁改变 View 尺寸导致 `surfaceChanged` 反复重建解码器；
 * 3. **生命周期铁律**：`surfaceCreated / surfaceChanged` 立即绑定 `AMediaCodec`；`surfaceDestroyed` 与组件销毁时
 *    **同步立即调用 `controller.detachSurface()`**，彻底根除退后台、锁屏息屏时的 `ANativeWindow` 野指针崩溃。
 */
@Composable
fun VideoSurfaceCanvas(
    controller: RemoteSessionController,
    geometry: SessionViewportGeometry,
    modifier: Modifier = Modifier,
) {
    val colors = NnDeskTheme.colors
    val density = LocalDensity.current
    val latestController = rememberUpdatedState(controller)

    DisposableEffect(controller) {
        onDispose {
            controller.detachSurface()
        }
    }

    val baseRect = geometry.baseVideoRect
    val baseWidthDp = with(density) { baseRect.width.coerceAtLeast(1f).toDp() }
    val baseHeightDp = with(density) { baseRect.height.coerceAtLeast(1f).toDp() }
    val zoom = geometry.transform.zoom
    val panX = geometry.transform.panX
    val panY = geometry.transform.panY

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.videoCanvasBackdrop),
        contentAlignment = Alignment.Center,
    ) {
        if (!baseRect.isEmpty) {
            AndroidView(
                modifier = Modifier.size(width = baseWidthDp, height = baseHeightDp),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        // 布局尺寸变化时同步校准缩放中心锚点，保证缩放矩阵与 SessionViewportGeometry 严格重合
                        addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
                            val w = (right - left).toFloat()
                            val h = (bottom - top).toFloat()
                            if (w > 0f && h > 0f) {
                                v.pivotX = w * 0.5f
                                v.pivotY = h * 0.5f
                            }
                        }
                        holder.addCallback(
                            object : SurfaceHolder.Callback {
                                override fun surfaceCreated(h: SurfaceHolder) {
                                    val frame = h.surfaceFrame
                                    val w = frame.width().coerceAtLeast(1)
                                    val ht = frame.height().coerceAtLeast(1)
                                    latestController.value.attachSurface(h.surface, w, ht)
                                }

                                override fun surfaceChanged(
                                    h: SurfaceHolder,
                                    format: Int,
                                    width: Int,
                                    height: Int,
                                ) {
                                    latestController.value.attachSurface(
                                        h.surface,
                                        width.coerceAtLeast(1),
                                        height.coerceAtLeast(1),
                                    )
                                }

                                override fun surfaceDestroyed(h: SurfaceHolder) {
                                    // 必须在回调返回前同步立即解绑，防止底层硬解向已失效 Surface 推帧崩溃
                                    latestController.value.detachSurface()
                                }
                            },
                        )
                    }
                },
                update = { surfaceView ->
                    if (surfaceView.width > 0 && surfaceView.height > 0) {
                        surfaceView.pivotX = surfaceView.width * 0.5f
                        surfaceView.pivotY = surfaceView.height * 0.5f
                    }
                    surfaceView.scaleX = zoom
                    surfaceView.scaleY = zoom
                    surfaceView.translationX = panX
                    surfaceView.translationY = panY
                },
            )
        }
    }
}

/**
 * 递归剥离 [ContextWrapper] 查找宿主 [Activity]。
 */
internal tailrec fun Context.findActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

@Suppress("DEPRECATION")
private fun WindowManager.defaultDisplaySafe(): Display? = defaultDisplay

private fun resolveDisplayMaxRefreshHz(display: Display?): Float {
    if (display == null) return 60f
    val maxSupported = display.supportedModes.maxOfOrNull { it.refreshRate } ?: display.refreshRate
    return if (maxSupported.isFinite() && maxSupported >= 30f) maxSupported else 60f
}
