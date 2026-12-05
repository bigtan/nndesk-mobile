// @author kongweiguang
package com.nndesk.mobile.theme

import android.app.Activity
import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

val LocalNnDeskColors = staticCompositionLocalOf { NnDeskPalette.light() }
val LocalNnDeskTypography = staticCompositionLocalOf { NnDeskTypography.default() }
val LocalNnDeskShapes = staticCompositionLocalOf { NnDeskShapes() }
val LocalNnDeskSpacing = staticCompositionLocalOf { NnDeskSpacing() }
val LocalNnDeskMotion = staticCompositionLocalOf { NnDeskMotion() }

/**
 * NNDesk 统一主题入口，向全应用注入语义色板、字号、圆角、间距与动效预算，并同步映射到 Material3。
 */
@Composable
fun NnDeskTheme(
    themeMode: NnDeskThemeMode = NnDeskThemeMode.SYSTEM,
    reduceMotionPreference: Boolean = false,
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val isDark = resolveIsDarkTheme(themeMode, systemDark)
    val colors = remember(isDark) { NnDeskPalette.resolve(isDark) }
    val typography = remember { NnDeskTypography.default() }
    val shapes = remember { NnDeskShapes() }
    val spacing = remember { NnDeskSpacing() }

    val context = LocalContext.current
    val systemAnimatorDisabled = remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
    }
    val motion = remember(reduceMotionPreference, systemAnimatorDisabled) {
        NnDeskMotion(reduceMotion = reduceMotionPreference || systemAnimatorDisabled)
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val activity = view.context as? Activity ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(activity.window, view)
            insetsController.isAppearanceLightStatusBars = !isDark
            insetsController.isAppearanceLightNavigationBars = !isDark
        }
    }

    val materialColors = remember(colors) { colors.toMaterial3Scheme() }

    CompositionLocalProvider(
        LocalNnDeskColors provides colors,
        LocalNnDeskTypography provides typography,
        LocalNnDeskShapes provides shapes,
        LocalNnDeskSpacing provides spacing,
        LocalNnDeskMotion provides motion,
    ) {
        MaterialTheme(
            colorScheme = materialColors,
            content = content,
        )
    }
}

/**
 * 业务页面与组件访问单一设计令牌的静态只读门面。
 */
object NnDeskTheme {
    val colors: NnDeskColorScheme
        @Composable
        @ReadOnlyComposable
        get() = LocalNnDeskColors.current

    val typography: NnDeskTypography
        @Composable
        @ReadOnlyComposable
        get() = LocalNnDeskTypography.current

    val shapes: NnDeskShapes
        @Composable
        @ReadOnlyComposable
        get() = LocalNnDeskShapes.current

    val spacing: NnDeskSpacing
        @Composable
        @ReadOnlyComposable
        get() = LocalNnDeskSpacing.current

    /** [spacing] 的同义别名，兼容 `design-mobile.md` 中 `NnDeskTheme.metrics` 的调用方式。 */
    val metrics: NnDeskSpacing
        @Composable
        @ReadOnlyComposable
        get() = LocalNnDeskSpacing.current

    val motion: NnDeskMotion
        @Composable
        @ReadOnlyComposable
        get() = LocalNnDeskMotion.current

    val motionAllowed: Boolean
        @Composable
        @ReadOnlyComposable
        get() = !LocalNnDeskMotion.current.reduceMotion
}

/**
 * 解析三态主题偏好与系统深色模式为确定布尔值，供 UI 与单元测试共同断言。
 */
fun resolveIsDarkTheme(themeMode: NnDeskThemeMode, systemInDarkTheme: Boolean): Boolean =
    when (themeMode) {
        NnDeskThemeMode.LIGHT -> false
        NnDeskThemeMode.DARK -> true
        NnDeskThemeMode.SYSTEM -> systemInDarkTheme
    }

/**
 * 将 [NnDeskColorScheme] 单向投影为 Material3 [ColorScheme]，确保原生弹窗、输入框与菜单色调严丝合缝。
 */
private fun NnDeskColorScheme.toMaterial3Scheme(): ColorScheme =
    if (isDark) {
        darkColorScheme(
            primary = accent,
            onPrimary = primaryForeground,
            primaryContainer = selected,
            onPrimaryContainer = foreground,
            secondary = accent,
            onSecondary = primaryForeground,
            secondaryContainer = surfaceSubtle,
            onSecondaryContainer = foreground,
            background = background,
            onBackground = foreground,
            surface = surface,
            onSurface = foreground,
            surfaceVariant = surfaceSubtle,
            onSurfaceVariant = muted,
            outline = border,
            outlineVariant = borderStrong,
            error = danger,
            onError = primaryForeground,
            scrim = scrim,
        )
    } else {
        lightColorScheme(
            primary = accent,
            onPrimary = primaryForeground,
            primaryContainer = selected,
            onPrimaryContainer = foreground,
            secondary = accent,
            onSecondary = primaryForeground,
            secondaryContainer = surfaceSubtle,
            onSecondaryContainer = foreground,
            background = background,
            onBackground = foreground,
            surface = surface,
            onSurface = foreground,
            surfaceVariant = surfaceSubtle,
            onSurfaceVariant = muted,
            outline = border,
            outlineVariant = borderStrong,
            error = danger,
            onError = primaryForeground,
            scrim = scrim,
        )
    }
