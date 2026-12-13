package applog

import ui.uiText
import ui.uiTextFormat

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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.nio.file.Files

/**
 * 日志查看页：按级别/模块/关键词筛选内存缓冲，导出遮罩版文件。
 * D 级诊断与请求日志开关在此也可切换（经 [onSaveSwitches] 持久化到设置）。
 */
@Composable
fun LogDialog(
    debugLogEnabled: Boolean,
    requestLogEnabled: Boolean,
    onSaveSwitches: (debug: Boolean, request: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var levels by remember { mutableStateOf(LogLevel.entries.toSet()) }
    var module by remember { mutableStateOf("") }
    var keyword by remember { mutableStateOf("") }
    var refreshTick by remember { mutableStateOf(0) }
    var debug by remember { mutableStateOf(debugLogEnabled) }
    var request by remember { mutableStateOf(requestLogEnabled) }
    var message by remember { mutableStateOf("") }

    val entries = remember(levels, module, keyword, refreshTick) {
        AppLog.buffer.filter(levels = levels, module = module, keyword = keyword)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiTextFormat("日志（{0} 条）", entries.size)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LogLevel.entries.forEach { level ->
                        Checkbox(
                            checked = level in levels,
                            onCheckedChange = { on ->
                                levels = if (on) levels + level else levels - level
                            },
                        )
                        Text(level.name)
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedTextField(
                        value = module,
                        onValueChange = { module = it },
                        label = { Text(uiText("模块")) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = keyword,
                        onValueChange = { keyword = it },
                        label = { Text(uiText("关键词")) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("D 级诊断"), modifier = Modifier.weight(1f))
                    Switch(checked = debug, onCheckedChange = {
                        debug = it; onSaveSwitches(it, request)
                    })
                    Text(uiText("请求日志"), modifier = Modifier.weight(1f))
                    Switch(checked = request, onCheckedChange = {
                        request = it; onSaveSwitches(debug, it)
                    })
                }
                Text(
                    uiText("I/W/E 恒开；D 级与请求日志默认关，打开后持久化。") +
                        uiText("日志入缓冲与落盘前已脱敏，导出为遮罩版。"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SelectionContainer {
                    Text(
                        if (entries.isEmpty()) uiText("无匹配日志")
                        else entries.takeLast(500).joinToString("\n") { it.format() },
                        style = MaterialTheme.typography.bodySmall
                            .copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
                if (message.isNotEmpty()) Text(message)
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { refreshTick++ }) { Text(uiText("刷新")) }
                OutlinedButton(onClick = {
                    AppLog.buffer.clear(); refreshTick++
                }) { Text(uiText("清缓冲")) }
                Button(onClick = {
                    val dialog = FileDialog(null as Frame?, "导出日志（遮罩版）", FileDialog.SAVE)
                    dialog.file = "yao-log.txt"
                    dialog.isVisible = true
                    val dir = dialog.directory
                    val name = dialog.file
                    if (dir != null && name != null) {
                        val target = File(dir, name)
                        message = runCatching {
                            Files.writeString(target.toPath(), AppLog.exportText(entries))
                            "已导出 ${entries.size} 条到 ${target.absolutePath}"
                        }.getOrElse { "导出失败: ${it.message}" }
                    }
                }) { Text(uiText("导出遮罩版")) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(uiText("关闭")) }
        },
    )
}
