// @author kongweiguang
package com.nndesk.mobile.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID

/**
 * 已缓存就绪的待上传本地文件描述。
 */
data class StagedUploadFile(
    val localFile: File,
    val displayName: String,
    val sizeBytes: Long,
)

/**
 * Android SAF（`content://` 文档选择器）与 `FileProvider` 系统分享桥接工具。
 *
 * 设计原因：避免申请 `MANAGE_EXTERNAL_STORAGE` 流氓全盘权限，
 * 将系统选择器授权的单次 `Uri` 安全转存至应用专属 `cacheDir` 供底层流式分块发送/BLAKE3 校验，
 * 并在下载校验通过后写回用户指定 `Uri` 或唤起原生系统分享面板。
 */
class SafUriFileBridge(context: Context) {
    private val appContext = context.applicationContext
    private val uploadStagingDir = File(appContext.cacheDir, "transfers/upload")
    private val downloadStagingDir = File(appContext.cacheDir, "transfers/download")
    private val diagnosticsDir = File(appContext.cacheDir, "diagnostics")

    /**
     * 读取 SAF `Uri` 元数据并流式落盘至临时上传目录（须在后台 IO 线程调用）。
     */
    fun stageUploadUri(uri: Uri): StagedUploadFile {
        if (!uploadStagingDir.exists()) uploadStagingDir.mkdirs()
        val displayName = sanitizeFileName(queryDisplayName(uri) ?: "upload_${System.currentTimeMillis()}")
        val uniqueFile = File(uploadStagingDir, "${UUID.randomUUID()}_$displayName")
        val resolver = appContext.contentResolver
        val input = resolver.openInputStream(uri)
            ?: throw IllegalStateException("无法读取所选手机文件：$displayName")
        input.use { inStream ->
            uniqueFile.outputStream().use { outStream ->
                inStream.copyTo(outStream, DEFAULT_BUFFER_SIZE)
            }
        }
        return StagedUploadFile(
            localFile = uniqueFile,
            displayName = displayName,
            sizeBytes = uniqueFile.length(),
        )
    }

    /**
     * 为即将下载的远端文件分配安全的受控缓存目标路径。
     */
    fun prepareDownloadCacheFile(remoteFileName: String): File {
        if (!downloadStagingDir.exists()) downloadStagingDir.mkdirs()
        val safeName = sanitizeFileName(remoteFileName)
        return File(downloadStagingDir, "${UUID.randomUUID()}_$safeName")
    }

    /**
     * 在远端文件下载并完成 BLAKE3 校验后，将内容写入用户在 SAF `CreateDocument` 选定的目标 `Uri`。
     */
    fun copyFileToSafUri(sourceFile: File, destinationUri: Uri) {
        val output = appContext.contentResolver.openOutputStream(destinationUri, "wt")
            ?: throw IllegalStateException("无法打开手机保存位置写入流")
        sourceFile.inputStream().use { inStream ->
            output.use { outStream ->
                inStream.copyTo(outStream, DEFAULT_BUFFER_SIZE)
            }
        }
    }

    /**
     * 将脱敏诊断日志文本落盘并调起系统原生分享面板。
     */
    fun writeAndShareDiagnosticLog(logContent: String) {
        if (!diagnosticsDir.exists()) diagnosticsDir.mkdirs()
        val file = File(diagnosticsDir, "nndesk-mobile-diag-${System.currentTimeMillis()}.log")
        file.writeText(logContent, Charsets.UTF_8)
        shareLocalFile(file, mimeType = "text/plain", chooserTitle = "分享 nnDesk 诊断日志")
    }

    /**
     * 通过 `FileProvider` 安全暴露受控文件并拉起系统分享菜单。
     */
    fun shareLocalFile(
        file: File,
        mimeType: String = "*/*",
        chooserTitle: String = "分享文件",
    ) {
        val contentUri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            file,
        )
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, chooserTitle).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(chooser)
    }

    private fun queryDisplayName(uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        }.getOrNull() ?: uri.lastPathSegment
    }

    companion object {
        /**
         * 清洗外部文件名中的路径分隔符与 `..` 序列，防止路径穿越风险。
         */
        fun sanitizeFileName(raw: String): String {
            val base = raw.trim()
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace("..", "_")
                .replace(Regex("""[\u0000-\u001F]"""), "")
                .trim()
            return base.ifEmpty { "file.bin" }
        }
    }
}
