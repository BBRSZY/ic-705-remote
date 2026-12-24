package com.ic705.app

import android.app.AlertDialog
import android.net.Uri
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.ic705.protocol.favorites.ChannelLibrary
import com.ic705.protocol.favorites.ChannelLibraryJson
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 信道库 JSON 备份导入/导出控制器（SAF `CreateDocument` / `OpenDocument`，零额外存储权限）。
 * 必须在 Activity `onCreate()` 中实例化以遵守 AndroidX `ActivityResultLauncher` 生命周期约束。
 */
class ChannelLibraryBackupController(
    private val activity: ComponentActivity,
    private val coordinatorProvider: () -> RadioSessionCoordinator
) {
    private val exportLauncher = activity.registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri != null) {
            writeBackupToUri(uri)
        }
    }

    private val importLauncher = activity.registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            readAndPreviewImport(uri)
        }
    }

    fun showBackupDialog() {
        val lib = coordinatorProvider().uiState.value.channelLibrary
        val items = arrayOf(
            "导出备份 (JSON · ${lib.groups.size} 组 / ${lib.channels.size} 条)",
            "导入备份 (JSON · 支持合并/覆盖)"
        )
        AlertDialog.Builder(activity)
            .setTitle("信道库备份")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> launchExport()
                    1 -> launchImport()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun launchExport() {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "ic705_channels_$stamp.json"
        runCatching { exportLauncher.launch(fileName) }
            .onFailure { toast("无法打开系统保存器：${it.message ?: it.javaClass.simpleName}") }
    }

    fun launchImport() {
        runCatching { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }
            .onFailure { toast("无法打开文件选择器：${it.message ?: it.javaClass.simpleName}") }
    }

    private fun writeBackupToUri(uri: Uri) {
        val coordinator = coordinatorProvider()
        val lib = coordinator.uiState.value.channelLibrary
        val json = coordinator.exportChannelLibraryJson()
        runCatching {
            val out = activity.contentResolver.openOutputStream(uri)
                ?: error("无法写入目标文件")
            out.use { stream ->
                stream.write(json.toByteArray(Charsets.UTF_8))
                stream.flush()
            }
        }.onSuccess {
            toast("已导出 ${lib.groups.size} 组 / ${lib.channels.size} 条信道")
        }.onFailure { err ->
            toast("导出失败：${err.message ?: err.javaClass.simpleName}")
        }
    }

    private fun readAndPreviewImport(uri: Uri) {
        val rawText = runCatching {
            val input = activity.contentResolver.openInputStream(uri)
                ?: error("无法读取所选文件")
            input.use { stream ->
                val buffer = ByteArray(8192)
                val out = java.io.ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_BACKUP_BYTES) {
                        error("文件过大（超过 5 MB）")
                    }
                    out.write(buffer, 0, read)
                }
                out.toString(Charsets.UTF_8.name())
            }
        }.getOrElse { err ->
            toast("读取失败：${err.message ?: err.javaClass.simpleName}")
            return
        }

        val parsed = ChannelLibraryJson.decodeStrict(rawText)
        if (parsed == null) {
            toast("文件不是有效的信道库 JSON 备份")
            return
        }
        showImportPreviewDialog(parsed)
    }

    private fun showImportPreviewDialog(imported: ChannelLibrary) {
        val coordinator = coordinatorProvider()
        val current = coordinator.uiState.value.channelLibrary
        val message = buildString {
            append("识别到 ${imported.groups.size} 个分组 / ${imported.channels.size} 条信道\n")
            append("当前已有 ${current.groups.size} 个分组 / ${current.channels.size} 条信道\n\n")
            append("请选择导入方式：")
        }
        AlertDialog.Builder(activity)
            .setTitle("导入信道库备份")
            .setMessage(message)
            .setPositiveButton("合并追加") { _, _ ->
                val (grpCnt, chCnt) = coordinator.importChannelLibrary(imported, overwrite = false)
                toast("已合并：现有 $grpCnt 组 / $chCnt 条信道")
            }
            .setNeutralButton("覆盖替换") { _, _ ->
                confirmOverwrite(imported)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmOverwrite(imported: ChannelLibrary) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle("确认覆盖现有信道库")
            .setMessage("覆盖将清空当前所有分组与信道，并替换为备份中的 ${imported.groups.size} 组 / ${imported.channels.size} 条信道。")
            .setPositiveButton("确认覆盖") { _, _ ->
                val (grpCnt, chCnt) = coordinatorProvider().importChannelLibrary(imported, overwrite = true)
                toast("已覆盖：$grpCnt 组 / $chCnt 条信道")
            }
            .setNegativeButton("取消", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val MAX_BACKUP_BYTES = 5 * 1024 * 1024
    }
}
