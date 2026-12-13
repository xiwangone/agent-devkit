package backup

import ui.uiText
import ui.uiTextFormat

import FileSystemWorkspaceIO
import SessionStore
import YaoConfig
import YaoServices
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import providers.ProviderBook
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.nio.file.Paths

/**
 * 备份/恢复/安卓导入最小 UI：文件选择走系统对话框，
 * 口令只在内存里用、不落盘；结果与跳过项显式展示，不静默。
 */
@Composable
fun BackupDialog(onDismiss: () -> Unit, onImported: () -> Unit) {
    var password by remember { mutableStateOf("") }
    var includeWorkspace by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val root = FileSystemWorkspaceIO.defaultRoot()

    fun run(label: String, block: () -> String) {
        if (busy) return
        busy = true
        message = "$label…"
        scope.launch {
            message = withContext(Dispatchers.IO) {
                runCatching(block).getOrElse { "$label 失败: ${it.message}" }
            }
            busy = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("备份与恢复")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(uiText("备份口令（可选，导出加密/导入解密）")) },
                    singleLine = true,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = includeWorkspace,
                        onCheckedChange = { includeWorkspace = it },
                    )
                    Text(uiText("导出包含工作区文件"))
                }
                Text(
                    uiText("凭证密文随包带走但换机不可解（DPAPI/Keystore 不互通）；") +
                        uiText("跨机迁移请设口令，安卓包导入时凭证会跳过并提示。"),
                )
                Text(
                    uiText("定时自动备份：") + when (YaoConfig.settings.autoBackupMode) {
                        "daily" -> "每日"
                        "weekly" -> "每周"
                        else -> "关（在设置里开启）"
                    } + uiTextFormat("，保留 {0} 份，目录 ", YaoConfig.settings.autoBackupKeep) +
                        AutoBackup.resolveDir(root, YaoConfig.settings.autoBackupDir),
                )
                if (message.isNotEmpty()) Text(message)
            }
        },
        confirmButton = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Button(enabled = !busy, onClick = {
                    val target = pickFile(save = true, title = uiText("导出备份")) ?: return@Button
                    val pwd = password.takeIf { it.isNotEmpty() }
                    run("导出") {
                        val report = DesktopBackup.export(
                            root, Paths.get(target), pwd, includeWorkspace,
                        )
                        "已导出 ${report.fileCount} 个文件到 $target" +
                            if (report.encrypted) "（口令加密）" else "（未加密）"
                    }
                }) { Text(uiText("导出桌面备份")) }
                OutlinedButton(enabled = !busy, onClick = {
                    run("立即自动备份") {
                        val result = AutoBackup.runOnce(
                            root,
                            YaoConfig.settings.autoBackupKeep,
                            YaoConfig.settings.autoBackupDir,
                            YaoConfig.settings.autoBackupIncludeWorkspace,
                        )
                        if (result.error != null) {
                            result.error
                        } else {
                            YaoConfig.updateSettings(
                                YaoConfig.settings.copy(
                                    lastAutoBackupAt = System.currentTimeMillis(),
                                ),
                            )
                            "已备份到 ${result.file}，轮转删除旧份 ${result.deletedOld}"
                        }
                    }
                }) { Text(uiText("立即自动备份一次")) }
                OutlinedButton(enabled = !busy, onClick = {
                    val source = pickFile(save = false, title = uiText("恢复桌面备份")) ?: return@OutlinedButton
                    val pwd = password.takeIf { it.isNotEmpty() }
                    run("恢复") {
                        val report = DesktopBackup.import(root, Paths.get(source), pwd)
                        onImported()
                        "已恢复 ${report.fileCount} 个文件；恢复前状态备份在 ${report.rollbackFile}。" +
                            "重启应用后全部生效。"
                    }
                }) { Text(uiText("恢复桌面备份")) }
                OutlinedButton(enabled = !busy, onClick = {
                    val source = pickFile(save = false, title = uiText("导入安卓备份")) ?: return@OutlinedButton
                    val pwd = password.takeIf { it.isNotEmpty() }
                    run("导入") {
                        val result = AndroidImport.parse(Paths.get(source), pwd)
                        applyAndroidImport(result)
                        onImported()
                        buildString {
                            append(
                                "导入完成：会话 ${result.sessions.size}、" +
                                    "提供商 ${result.providers.size}、" +
                                    "SSH 主机 ${result.sshHosts.size}、" +
                                    "跳过凭证 ${result.skippedCredentials}。",
                            )
                            result.notes.forEach { append("\n").append(it) }
                        }
                    }
                }) { Text(uiText("导入安卓备份")) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(uiText("关闭")) }
        },
    )
}

/** 安卓导入结果合并进桌面存储：会话按 id 合并、提供商整表替换、主机按 name 合并。 */
private fun applyAndroidImport(result: AndroidImportResult) {
    if (result.sessions.isNotEmpty()) {
        val store = SessionStore.default()
        val merged = (store.load().associateBy { it.id } +
            result.sessions.associateBy { it.id }).values
            .sortedByDescending { it.updatedAt }
        store.save(merged)
    }
    if (result.providers.isNotEmpty()) {
        val first = result.providers.first()
        YaoServices.providerStore.save(
            ProviderBook(
                providers = result.providers,
                selectedProviderId = first.id.toString(),
                selectedModelId = first.models.firstOrNull()?.modelId ?: "",
            ),
        )
    }
    result.sshHosts.forEach { host ->
        val existing = YaoServices.sshHostStore.getByName(host.name)
        YaoServices.sshHostStore.save(
            if (existing != null) host.copy(id = existing.id) else host,
        )
    }
}

private fun pickFile(save: Boolean, title: String): String? {
    val dialog = FileDialog(
        null as Frame?,
        title,
        if (save) FileDialog.SAVE else FileDialog.LOAD,
    )
    if (save) dialog.file = "yao-backup.zip"
    dialog.isVisible = true
    val dir = dialog.directory ?: return null
    val file = dialog.file ?: return null
    return File(dir, file).absolutePath
}
