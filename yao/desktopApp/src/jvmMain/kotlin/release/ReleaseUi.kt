package release

import ui.uiText
import ui.uiTextFormat

import FileSystemWorkspaceIO
import YaoConfig
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.nio.file.Files

/**
 * 版本信息页：版本/构建时间/许可证清单、更新检查（地址可配、默认空
 * 不检查并明示、下载须显式点击且哈希校验后才落盘、绝不自动安装）、
 * 崩溃日志查看/导出（遮罩版）/清空。
 */
@Composable
fun ReleaseDialog(onDismiss: () -> Unit) {
    YaoConfig.ensureLoaded()
    val scope = rememberCoroutineScope()
    var manifestUrl by remember { mutableStateOf(YaoConfig.settings.updateManifestUrl) }
    var updateMessage by remember {
        mutableStateOf(
            if (manifestUrl.isBlank()) {
                "未配置更新清单地址：不检查更新，也不会有任何后台下载。"
            } else {
                "已配置更新清单地址，点「检查更新」才会联网查询。"
            },
        )
    }
    var available by remember { mutableStateOf<UpdateManifest?>(null) }
    var busy by remember { mutableStateOf(false) }
    val initialCrash = remember { runCatching { CrashLog.list() } }
    var crashFiles by remember {
        mutableStateOf(initialCrash.getOrDefault(emptyList()))
    }
    var crashPreview by remember { mutableStateOf("") }
    var crashMessage by remember {
        mutableStateOf(
            initialCrash.exceptionOrNull()?.let {
                "崩溃日志列表读取失败（不代表暂无崩溃）: ${it.message}"
            } ?: "",
        )
    }
    var confirmClear by remember { mutableStateOf(false) }

    fun refreshCrash() {
        crashFiles = runCatching { CrashLog.list() }.getOrElse { error ->
            crashMessage = "崩溃日志列表读取失败: ${error.message}"
            emptyList()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("版本与更新")) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                Text(uiTextFormat("Yao 桌面版 {0}", ReleaseInfo.version), style = MaterialTheme.typography.titleMedium)
                Text(uiTextFormat("构建时间：{0}", ReleaseInfo.buildTimeText()))
                HorizontalDivider()
                Text(uiText("更新检查"), style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = manifestUrl,
                    onValueChange = { manifestUrl = it },
                    label = { Text(uiText("版本清单 JSON 地址（空=不检查）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(enabled = !busy, onClick = {
                        runCatching {
                            YaoConfig.updateSettings(
                                YaoConfig.settings.copy(updateManifestUrl = manifestUrl),
                            )
                        }.onSuccess { updateMessage = "更新清单地址已保存。" }
                            .onFailure { updateMessage = "保存失败: ${it.message}" }
                    }) { Text(uiText("保存地址")) }
                    Button(enabled = !busy, onClick = {
                        busy = true
                        available = null
                        updateMessage = "检查中…"
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { checkForUpdate(manifestUrl) }
                            }
                            busy = false
                            result.onSuccess { outcome ->
                                when (outcome) {
                                    UpdateCheckResult.NotConfigured -> updateMessage =
                                        "未配置更新清单地址：不检查更新，也不会有任何后台下载。"
                                    is UpdateCheckResult.UpToDate -> updateMessage =
                                        "已是最新版本（当前 ${outcome.current}，清单 ${outcome.latest}）。"
                                    is UpdateCheckResult.Available -> {
                                        available = outcome.manifest
                                        updateMessage =
                                            "发现新版本 ${outcome.manifest.version}" +
                                                "（当前 ${outcome.current}）。" +
                                                outcome.manifest.notes
                                                    .takeIf { it.isNotBlank() }
                                                    ?.let { "\n$it" }.orEmpty() +
                                                "\n下载与否由你决定，不会自动下载或安装。"
                                    }
                                }
                            }.onFailure { error ->
                                updateMessage = "检查更新失败: ${error.message}"
                            }
                        }
                    }) { Text(uiText("检查更新")) }
                }
                Text(updateMessage, style = MaterialTheme.typography.bodySmall)
                available?.let { manifest ->
                    Button(enabled = !busy, onClick = {
                        busy = true
                        updateMessage = "下载中（完成后先校验 sha256）…"
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching {
                                    downloadUpdateVerified(
                                        manifest,
                                        FileSystemWorkspaceIO.defaultRoot()
                                            .resolve(".yao/updates"),
                                    )
                                }
                            }
                            busy = false
                            result.onSuccess { path ->
                                updateMessage =
                                    "下载完成且哈希校验通过：$path\n" +
                                        "未自动安装，请手动运行该安装包升级。"
                            }.onFailure { error ->
                                updateMessage = "下载失败: ${error.message}"
                            }
                        }
                    }) { Text(uiTextFormat("下载 {0}（校验哈希，不自动安装）", manifest.version)) }
                }
                HorizontalDivider()
                Text(uiText("崩溃日志（.yao/crash/）"), style = MaterialTheme.typography.titleSmall)
                Text(
                    if (crashFiles.isEmpty()) uiText("暂无崩溃日志。")
                    else uiTextFormat("共 {0} 份（新到旧，导出为遮罩版）：", crashFiles.size),
                    style = MaterialTheme.typography.bodySmall,
                )
                crashFiles.take(10).forEach { file ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            file.fileName.toString(),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            crashPreview = runCatching { CrashLog.readMasked(file) }
                                .getOrElse { "读取失败: ${it.message}" }
                                .take(8000)
                        }) { Text(uiText("查看")) }
                    }
                }
                if (crashPreview.isNotEmpty()) {
                    SelectionContainer {
                        Text(
                            crashPreview,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.heightIn(max = 220.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(enabled = crashFiles.isNotEmpty(), onClick = {
                        val dialog = FileDialog(null as Frame?, "导出崩溃日志（遮罩版）", FileDialog.SAVE)
                        dialog.file = "yao-crash-logs.txt"
                        dialog.isVisible = true
                        val dir = dialog.directory
                        val name = dialog.file
                        if (dir != null && name != null) {
                            crashMessage = runCatching {
                                val dest = java.nio.file.Paths.get(dir, name)
                                CrashLog.exportMasked(CrashLog.defaultDir(), dest)
                                "已导出遮罩版崩溃日志到 $dest"
                            }.getOrElse { "导出失败: ${it.message}" }
                        }
                    }) { Text(uiText("导出（遮罩版）")) }
                    OutlinedButton(
                        enabled = crashFiles.isNotEmpty(),
                        onClick = { confirmClear = true },
                    ) { Text(uiText("清空")) }
                    OutlinedButton(onClick = { refreshCrash() }) { Text(uiText("刷新")) }
                }
                if (crashMessage.isNotEmpty()) {
                    Text(crashMessage, style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
                Text(uiText("第三方许可证"), style = MaterialTheme.typography.titleSmall)
                SelectionContainer {
                    Text(
                        ReleaseInfo.licenseSummaryText(),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    uiTextFormat("工作区：{0}；", FileSystemWorkspaceIO.defaultRoot()) +
                        uiTextFormat("崩溃目录：{0}", CrashLog.defaultDir()) +
                        if (Files.isDirectory(CrashLog.defaultDir())) uiText("") else uiText("（尚不存在）"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text(uiText("关闭")) }
        },
    )

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(uiText("清空崩溃日志？")) },
            text = { Text(uiTextFormat("将删除 .yao/crash/ 下全部 {0} 份崩溃记录，无法恢复。", crashFiles.size)) },
            confirmButton = {
                Button(onClick = {
                    crashMessage = runCatching {
                        "已清空 ${CrashLog.clear()} 份崩溃日志。"
                    }.getOrElse { "清空失败: ${it.message}" }
                    crashPreview = ""
                    confirmClear = false
                    refreshCrash()
                }) { Text(uiText("确认清空")) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text(uiText("取消")) }
            },
        )
    }
}
