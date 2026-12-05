// @author kongweiguang
package com.nndesk.mobile

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nndesk.mobile.navigation.NnDeskNavHost
import com.nndesk.mobile.theme.NnDeskTheme

/**
 * NNDesk Android 单 Activity 宿主：
 * 1. 配置异形挖孔屏短边延伸与 Edge-to-Edge 沉浸显示；
 * 2. 订阅全局持久化外观主题与减动效设置，实时投影至 [NnDeskTheme]；
 * 3. 处理前台保活通知栏点击「返回远控」时投递的单顶跳转意图。
 */
class MainActivity : ComponentActivity() {

    private var returnToSessionSignal by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        consumeReturnIntent(intent)

        val appBridge = NnDeskApplication.from(this).consoleBridge

        setContent {
            val consoleState by appBridge.state.collectAsStateWithLifecycle()
            NnDeskTheme(
                themeMode = consoleState.preferences.themeMode,
                reduceMotionPreference = consoleState.preferences.reduceMotion,
            ) {
                NnDeskNavHost(
                    bridge = appBridge,
                    returnToSessionTrigger = returnToSessionSignal,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeReturnIntent(intent)
    }

    private fun consumeReturnIntent(incoming: Intent?) {
        if (incoming?.getBooleanExtra(EXTRA_RETURN_TO_SESSION, false) == true) {
            incoming.removeExtra(EXTRA_RETURN_TO_SESSION)
            returnToSessionSignal += 1
        }
    }

    companion object {
        const val EXTRA_RETURN_TO_SESSION: String = "com.nndesk.mobile.extra.RETURN_TO_SESSION"
    }
}
