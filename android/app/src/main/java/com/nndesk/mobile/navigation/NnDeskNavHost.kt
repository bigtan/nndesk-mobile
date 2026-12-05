// @author kongweiguang
package com.nndesk.mobile.navigation

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.nndesk.mobile.bridge.ConsoleBridge
import com.nndesk.mobile.bridge.FileTransferController
import com.nndesk.mobile.bridge.RemoteSessionController
import com.nndesk.mobile.bridge.TerminalController
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.console.ConsoleRootScreen
import com.nndesk.mobile.ui.session.RemoteSessionScreen
import com.nndesk.mobile.ui.tools.FileTransferScreen
import com.nndesk.mobile.ui.tools.RemoteTerminalScreen

/**
 * 远控会话内叠加生产力浮层枚举。
 */
private enum class InSessionOverlayKind {
    NONE,
    FILE_TRANSFER,
    TERMINAL,
}

/**
 * 应用全局导航宿主：
 * 1. 串联三栏主控台、横屏沉浸式远控会话窗、独立远程终端与独立文件传输页；
 * 2. 在远控会话内按需叠加 `FileTransferScreen(inSessionDrawer = true)` 或 `RemoteTerminalScreen(inSessionOverlay = true)`，实现 `ui/session` 与 `ui/tools` 零耦合；
 * 3. 自动管理屏幕横竖方向切换、系统状态栏/导航栏沉浸隐藏与 `FLAG_KEEP_SCREEN_ON` 屏幕常亮。
 */
@Composable
fun NnDeskNavHost(
    bridge: ConsoleBridge,
    modifier: Modifier = Modifier,
    returnToSessionTrigger: Int = 0,
) {
    val navController = rememberNavController()
    val durationMs = NnDeskTheme.motion.transitionDurationMs

    var currentSessionController by remember { mutableStateOf<RemoteSessionController?>(null) }
    var standaloneTerminalController by remember { mutableStateOf<TerminalController?>(null) }
    var standaloneTransferController by remember { mutableStateOf<FileTransferController?>(null) }

    LaunchedEffect(returnToSessionTrigger) {
        if (returnToSessionTrigger > 0) {
            val active = bridge.activeSessionController()
            if (active != null) {
                currentSessionController = active
                val currentRoute = navController.currentDestination?.route
                if (currentRoute != NnDeskRoutes.REMOTE_SESSION) {
                    navController.navigate(NnDeskRoutes.REMOTE_SESSION) {
                        launchSingleTop = true
                    }
                }
            }
        }
    }

    NavHost(
        navController = navController,
        startDestination = NnDeskRoutes.CONSOLE,
        enterTransition = { fadeIn(tween(durationMs)) },
        exitTransition = { fadeOut(tween(durationMs)) },
        popEnterTransition = { fadeIn(tween(durationMs)) },
        popExitTransition = { fadeOut(tween(durationMs)) },
        modifier = modifier.fillMaxSize(),
    ) {
        composable(NnDeskRoutes.CONSOLE) {
            ConsoleRootScreen(
                bridge = bridge,
                onNavigateToSession = { params ->
                    val session = bridge.openRemoteSession(params)
                    currentSessionController = session
                    navController.navigate(NnDeskRoutes.REMOTE_SESSION) {
                        launchSingleTop = true
                    }
                },
                onReturnActiveSession = {
                    val existing = bridge.activeSessionController()
                    if (existing != null) {
                        currentSessionController = existing
                        navController.navigate(NnDeskRoutes.REMOTE_SESSION) {
                            launchSingleTop = true
                        }
                    }
                },
                onNavigateToTerminal = { endpointOrTicket, peerName ->
                    standaloneTerminalController?.close()
                    standaloneTerminalController = bridge.openTerminal(endpointOrTicket, peerName)
                    navController.navigate(NnDeskRoutes.STANDALONE_TERMINAL) {
                        launchSingleTop = true
                    }
                },
                onNavigateToFileTransfer = { endpointOrTicket, peerName ->
                    standaloneTransferController?.close()
                    standaloneTransferController = bridge.openFileTransfer(endpointOrTicket, peerName)
                    navController.navigate(NnDeskRoutes.STANDALONE_TRANSFER) {
                        launchSingleTop = true
                    }
                },
            )
        }

        composable(NnDeskRoutes.REMOTE_SESSION) {
            val session = remember { currentSessionController ?: bridge.activeSessionController() }
            if (session == null) {
                LaunchedEffect(Unit) {
                    navController.popBackStack(NnDeskRoutes.CONSOLE, inclusive = false)
                }
            } else {
                DisposableEffect(session) {
                    onDispose {
                        if (currentSessionController === session) {
                            currentSessionController = null
                        }
                    }
                }
                SessionRouteHost(
                    bridge = bridge,
                    sessionController = session,
                    onExitToConsole = {
                        session.disconnect()
                        navController.popBackStack(NnDeskRoutes.CONSOLE, inclusive = false)
                    },
                )
            }
        }

        composable(NnDeskRoutes.STANDALONE_TERMINAL) {
            val controller = remember { standaloneTerminalController }
            if (controller == null) {
                LaunchedEffect(Unit) {
                    navController.popBackStack(NnDeskRoutes.CONSOLE, inclusive = false)
                }
            } else {
                DisposableEffect(controller) {
                    onDispose {
                        controller.close()
                        if (standaloneTerminalController === controller) {
                            standaloneTerminalController = null
                        }
                    }
                }
                RemoteTerminalScreen(
                    controller = controller,
                    inSessionOverlay = false,
                    onBack = {
                        controller.close()
                        navController.popBackStack(NnDeskRoutes.CONSOLE, inclusive = false)
                    },
                )
            }
        }

        composable(NnDeskRoutes.STANDALONE_TRANSFER) {
            val controller = remember { standaloneTransferController }
            if (controller == null) {
                LaunchedEffect(Unit) {
                    navController.popBackStack(NnDeskRoutes.CONSOLE, inclusive = false)
                }
            } else {
                DisposableEffect(controller) {
                    onDispose {
                        controller.close()
                        if (standaloneTransferController === controller) {
                            standaloneTransferController = null
                        }
                    }
                }
                FileTransferScreen(
                    controller = controller,
                    inSessionDrawer = false,
                    onBack = {
                        controller.close()
                        navController.popBackStack(NnDeskRoutes.CONSOLE, inclusive = false)
                    },
                )
            }
        }
    }
}

/**
 * 远控会话路由宿主容器：管理沉浸式全屏横竖屏切换，并在会话画面上方按需弹出文件抽屉或终端层。
 */
@Composable
private fun SessionRouteHost(
    bridge: ConsoleBridge,
    sessionController: RemoteSessionController,
    onExitToConsole: () -> Unit,
) {
    val sessionState by sessionController.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = context as? Activity
    val durationMs = NnDeskTheme.motion.transitionDurationMs

    var overlayKind by remember { mutableStateOf(InSessionOverlayKind.NONE) }
    var overlayTransferController by remember { mutableStateOf<FileTransferController?>(null) }
    var overlayTerminalController by remember { mutableStateOf<TerminalController?>(null) }

    LaunchedEffect(activity, sessionState.landscapeLocked) {
        activity?.let { act ->
            applyImmersiveSessionWindow(
                activity = act,
                inSession = true,
                landscapeLocked = sessionState.landscapeLocked,
            )
        }
    }

    DisposableEffect(activity) {
        onDispose {
            overlayTransferController?.close()
            overlayTerminalController?.close()
            activity?.let { act ->
                applyImmersiveSessionWindow(
                    activity = act,
                    inSession = false,
                    landscapeLocked = false,
                )
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        RemoteSessionScreen(
            controller = sessionController,
            onOpenFileTransfer = {
                sessionController.releaseAllModifiers()
                if (overlayTransferController == null) {
                    overlayTransferController = bridge.openFileTransfer(
                        endpointOrTicket = sessionState.endpointId,
                        peerName = sessionState.peerName,
                    )
                }
                overlayKind = InSessionOverlayKind.FILE_TRANSFER
            },
            onOpenTerminal = {
                sessionController.releaseAllModifiers()
                if (overlayTerminalController == null) {
                    overlayTerminalController = bridge.openTerminal(
                        endpointOrTicket = sessionState.endpointId,
                        peerName = sessionState.peerName,
                    )
                }
                overlayKind = InSessionOverlayKind.TERMINAL
            },
            onExitSession = onExitToConsole,
        )

        AnimatedVisibility(
            visible = overlayKind == InSessionOverlayKind.FILE_TRANSFER && overlayTransferController != null,
            enter = slideInHorizontally(tween(durationMs)) { it } + fadeIn(tween(durationMs)),
            exit = slideOutHorizontally(tween(durationMs)) { it } + fadeOut(tween(durationMs)),
            modifier = Modifier.align(Alignment.CenterEnd),
        ) {
            overlayTransferController?.let { transferCtrl ->
                FileTransferScreen(
                    controller = transferCtrl,
                    inSessionDrawer = true,
                    onBack = { overlayKind = InSessionOverlayKind.NONE },
                )
            }
        }

        AnimatedVisibility(
            visible = overlayKind == InSessionOverlayKind.TERMINAL && overlayTerminalController != null,
            enter = fadeIn(tween(durationMs)),
            exit = fadeOut(tween(durationMs)),
            modifier = Modifier.fillMaxSize(),
        ) {
            overlayTerminalController?.let { termCtrl ->
                RemoteTerminalScreen(
                    controller = termCtrl,
                    inSessionOverlay = true,
                    onBack = { overlayKind = InSessionOverlayKind.NONE },
                )
            }
        }
    }
}

/**
 * 切换窗口的横竖屏方向、系统状态栏/手势栏沉浸隐藏及防息屏常亮标志。
 */
private fun applyImmersiveSessionWindow(
    activity: Activity,
    inSession: Boolean,
    landscapeLocked: Boolean,
) {
    val window = activity.window
    val controller = WindowCompat.getInsetsController(window, window.decorView)
    if (inSession) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        activity.requestedOrientation = if (landscapeLocked) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    } else {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        controller.show(WindowInsetsCompat.Type.systemBars())
    }
}
