// @author kongweiguang
package com.nndesk.mobile.bridge

import androidx.compose.runtime.Immutable

/**
 * 远端应用分类图标枚举，供设备详情页「快速启动」网格渲染高辨识度主题化矢量图标。
 */
enum class RemoteAppCategoryUi {
    BROWSER,
    TERMINAL,
    CODE_IDE,
    GAME,
    FILE_EXPLORER,
    OFFICE_DOC,
    MEDIA_CREATIVE,
    CHAT_SOCIAL,
    SYSTEM_TOOL,
    GENERIC_APP,
}

/**
 * 被控电脑已安装应用或用户自定义快速启动项模型，对齐 Rust `MobileRemoteAppItem`。
 */
@Immutable
data class RemoteAppItemUi(
    val name: String,
    val executablePath: String,
    val iconKey: String? = null,
    val args: List<String> = emptyList(),
    val isCustom: Boolean = false,
) {
    /** 稳定去重键（忽略大小写与首尾空白）。 */
    val stableKey: String
        get() = executablePath.trim().lowercase()

    /**
     * 根据协议 `iconKey`、应用名与可执行文件名综合推断最贴切的矢量分类图标。
     */
    val category: RemoteAppCategoryUi
        get() = classifyRemoteApp(iconKey = iconKey, name = name, executablePath = executablePath)
}

/**
 * 单台电脑在设备详情页「快速启动」区块的加载与列表状态。
 */
@Immutable
data class DeviceAppsSectionUi(
    val loading: Boolean = false,
    val hasLoadedOnce: Boolean = false,
    val remoteApps: List<RemoteAppItemUi> = emptyList(),
    val customApps: List<RemoteAppItemUi> = emptyList(),
    val launchingAppKey: String? = null,
    val errorMessage: String? = null,
) {
    /**
     * 合并用户自定义启动项与远端自动发现的已安装应用（自定义项置前并按可执行路径去重）。
     */
    val mergedApps: List<RemoteAppItemUi>
        get() {
            val seen = HashSet<String>()
            val result = ArrayList<RemoteAppItemUi>(customApps.size + remoteApps.size)
            for (item in customApps) {
                if (seen.add(item.stableKey)) result.add(item)
            }
            for (item in remoteApps) {
                if (seen.add(item.stableKey)) result.add(item)
            }
            return result
        }
}

/**
 * 依据 `iconKey`、显示名称与可执行路径后缀推导远端应用视觉分类（纯函数便于单元测试覆盖）。
 */
fun classifyRemoteApp(
    iconKey: String?,
    name: String,
    executablePath: String,
): RemoteAppCategoryUi {
    val key = iconKey?.trim()?.lowercase().orEmpty()
    val haystack = "$key ${name.lowercase()} ${executablePath.substringAfterLast('\\').substringAfterLast('/').lowercase()}"

    return when {
        containsAny(haystack, "browser", "edge", "msedge", "chrome", "firefox", "brave", "safari", "arc", "浏览器") ->
            RemoteAppCategoryUi.BROWSER
        containsAny(haystack, "terminal", "pwsh", "powershell", "cmd", "wt.exe", "iterm", "wezterm", "alacritty", "bash", "终端", "命令提示符") ->
            RemoteAppCategoryUi.TERMINAL
        containsAny(haystack, "code", "vscode", "idea", "studio", "clion", "rustrover", "pycharm", "cursor", "zed", "nvim", "git", "docker") ->
            RemoteAppCategoryUi.CODE_IDE
        containsAny(haystack, "game", "steam", "epic", "battle.net", "riot", "wegame", "minecraft", "genshin", "naraka", "warcraft", "mumu", "模拟器", "游戏", "uu") ->
            RemoteAppCategoryUi.GAME
        containsAny(haystack, "explorer", "finder", "nautilus", "dolphin", "everything", "7z", "winrar", "资源管理器", "文件") ->
            RemoteAppCategoryUi.FILE_EXPLORER
        containsAny(haystack, "office", "word", "winword", "excel", "powerpnt", "wps", "notion", "obsidian", "acrobat", "notepad", "记事本", "文档", "表格") ->
            RemoteAppCategoryUi.OFFICE_DOC
        containsAny(haystack, "media", "vlc", "potplayer", "spotify", "music", "obs", "photoshop", "premiere", "blender", "figma", "音乐", "视频", "剪映") ->
            RemoteAppCategoryUi.MEDIA_CREATIVE
        containsAny(haystack, "chat", "wechat", "weixin", "qq", "feishu", "lark", "dingtalk", "slack", "discord", "telegram", "微信", "飞书", "钉钉") ->
            RemoteAppCategoryUi.CHAT_SOCIAL
        containsAny(haystack, "system", "taskmgr", "regedit", "control", "mmc", "settings", "calc", "mspaint", "snipping", "任务管理器", "设置", "计算器", "画图") ->
            RemoteAppCategoryUi.SYSTEM_TOOL
        else -> RemoteAppCategoryUi.GENERIC_APP
    }
}

private fun containsAny(text: String, vararg needles: String): Boolean =
    needles.any { text.contains(it) }
