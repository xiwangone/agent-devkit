package mcp

import ui.uiText
import ui.uiTextFormat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * MCP 服务器管理最小版：列表 / 新增（stdio 与 HTTP 两类表单）/
 * 启停 / 删除 / 工具清单查看 / 重新连接。
 *
 * 密钥只填凭证库引用（`$$凭证名`），明文在保存校验时被拒绝并
 * 在弹窗里可见报错，不落盘。集成入口：[McpServersButton] 放进
 * 侧栏，或直接用 [McpServersDialog] 自行控制显隐。
 */
@Composable
fun McpServersButton(store: McpStore, manager: McpManager) {
    var show by remember { mutableStateOf(false) }
    // 与左栏入口按钮同高同圆角（统一样式口径见 ChatScreen.LeftRailButton）
    OutlinedButton(
        onClick = { show = true },
        modifier = Modifier.fillMaxWidth().height(40.dp),
        shape = MaterialTheme.shapes.small,
    ) {
        Text(uiText("MCP 服务器"), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
    }
    if (show) {
        McpServersDialog(store = store, manager = manager, onDismiss = { show = false })
    }
}

@Composable
fun McpServersDialog(store: McpStore, manager: McpManager, onDismiss: () -> Unit) {
    val initialBook = remember { runCatching { store.load() } }
    var book by remember { mutableStateOf(initialBook.getOrDefault(McpBook())) }
    var statuses by remember { mutableStateOf(manager.statuses()) }
    var expandedId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember {
        mutableStateOf(
            initialBook.exceptionOrNull()?.let {
                "现有 MCP 配置读取失败（下方为空清单，保存前请核对）: ${it.message}"
            } ?: "",
        )
    }
    val scope = rememberCoroutineScope()

    // 新增表单
    var transport by remember { mutableStateOf(McpTransport.STDIO) }
    var name by remember { mutableStateOf("") }
    var command by remember { mutableStateOf("") }
    var argsText by remember { mutableStateOf("") }
    var envText by remember { mutableStateOf("") }
    var cwd by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var headersText by remember { mutableStateOf("") }
    var timeoutText by remember { mutableStateOf("120") }

    fun reload() {
        val loaded = runCatching { store.load() }
        loaded.exceptionOrNull()?.let {
            message = "MCP 配置读取失败（清单可能不完整）: ${it.message}"
        }
        book = loaded.getOrDefault(McpBook())
        statuses = manager.statuses()
    }

    fun refreshConnections() {
        if (busy) return
        busy = true
        message = "连接中…"
        scope.launch {
            message = runCatching {
                val result = manager.refresh()
                reload()
                val connected = result.count { it.state == McpServerState.CONNECTED }
                val failed = result.filter { it.state == McpServerState.ERROR }
                buildString {
                    append("已连接 $connected 个服务器，共 ${manager.discoveredTools().size} 个工具")
                    if (failed.isNotEmpty()) {
                        append("；失败：")
                        append(failed.joinToString("；") { "${it.serverName}（${it.error?.take(80)}）" })
                    }
                }
            }.getOrElse { "刷新失败：${it.message?.take(200)}" }
            busy = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("MCP 服务器")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (book.servers.isEmpty()) {
                    Text(uiText("尚未配置 MCP 服务器。新增后点「重新连接」发现工具，工具调用全部经审批。"))
                }
                LazyColumn(modifier = Modifier.heightIn(max = 220.dp)) {
                    items(book.servers, key = { it.id }) { server ->
                        val status = statuses.firstOrNull { it.serverId == server.id }
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    buildString {
                                        append(server.name)
                                        append("（${transportLabel(server.transport)}）")
                                        when (status?.state) {
                                            McpServerState.CONNECTED ->
                                                append(" · 已连接 ${status.toolCount} 个工具")
                                            McpServerState.ERROR ->
                                                append(" · 连接失败")
                                            McpServerState.DISABLED -> append(" · 已停用")
                                            else -> append(" · 未连接")
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(
                                    checked = server.enabled,
                                    onCheckedChange = { enabled ->
                                        message = runCatching {
                                            store.setEnabled(server.id, enabled)
                                            reload()
                                            "已${if (enabled) "启用" else "停用"} ${server.name}"
                                        }.getOrElse { "操作失败：${it.message?.take(160)}" }
                                        if (enabled) {
                                            refreshConnections()
                                        } else {
                                            scope.launch {
                                                manager.disconnect(server.id)
                                                reload()
                                            }
                                        }
                                    },
                                )
                                TextButton(onClick = {
                                    expandedId = if (expandedId == server.id) null else server.id
                                }) { Text(uiText("工具")) }
                                TextButton(onClick = {
                                    message = runCatching {
                                        store.delete(server.id)
                                        reload()
                                        "已删除 ${server.name}"
                                    }.getOrElse { "删除失败：${it.message?.take(160)}" }
                                    scope.launch {
                                        manager.disconnect(server.id)
                                        reload()
                                    }
                                }) { Text(uiText("删")) }
                            }
                            if (status?.state == McpServerState.ERROR && status.error != null) {
                                Text(uiTextFormat("错误：{0}", status.error.take(200)))
                            }
                            if (expandedId == server.id) {
                                val tools = manager.discoveredTools()
                                    .filter { it.serverId == server.id }
                                if (tools.isEmpty()) {
                                    Text(uiText("  暂无工具清单，点「重新连接」后查看"))
                                } else {
                                    tools.forEach { tool ->
                                        Text(
                                            uiTextFormat("  {0}", mcpToolName(tool.serverName, tool.toolName)) +
                                                if (tool.description.isNotBlank()) {
                                                    " — ${tool.description.take(80)}"
                                                } else {
                                                    ""
                                                },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                OutlinedButton(
                    onClick = { refreshConnections() },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (busy) uiText("连接中…") else uiText("重新连接 / 刷新工具")) }

                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    McpTransport.entries.forEach { option ->
                        TextButton(onClick = { transport = option }) {
                            Text(
                                transportLabel(option) +
                                    if (transport == option) uiText(" ✓") else uiText(""),
                            )
                        }
                    }
                }
                OutlinedTextField(
                    name, { name = it },
                    label = { Text(uiText("名称（字母/数字/下划线/连字符）")) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                if (transport == McpTransport.STDIO) {
                    OutlinedTextField(
                        command, { command = it },
                        label = { Text(uiText("启动命令（如 npx）")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        argsText, { argsText = it },
                        label = { Text(uiText("启动参数（每行一个）")) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        envText, { envText = it },
                        label = { Text(uiText("环境变量（每行 KEY=\$\$凭证名，密钥只填引用）")) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        cwd, { cwd = it },
                        label = { Text(uiText("工作目录（可空，相对工作区）")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedTextField(
                        url, { url = it },
                        label = { Text(uiText("服务器 URL（https，本地可用 http）")) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        headersText, { headersText = it },
                        label = { Text(uiText("请求头（每行 Name: Bearer \$\$凭证名）")) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    timeoutText, { timeoutText = it },
                    label = { Text(uiText("调用超时秒数")) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                if (message.isNotEmpty()) Text(message)
            }
        },
        confirmButton = {
            Button(onClick = {
                message = runCatching {
                    val server = McpServerConfig(
                        name = name.trim(),
                        transport = transport,
                        command = if (transport == McpTransport.STDIO) command.trim() else "",
                        args = if (transport == McpTransport.STDIO) {
                            parseArgsLines(argsText)
                        } else {
                            emptyList()
                        },
                        env = if (transport == McpTransport.STDIO) {
                            parseKeyValueLines(envText, '=')
                        } else {
                            emptyMap()
                        },
                        cwd = if (transport == McpTransport.STDIO) cwd.trim() else "",
                        url = if (transport == McpTransport.STDIO) "" else url.trim(),
                        headers = if (transport == McpTransport.STDIO) {
                            emptyMap()
                        } else {
                            parseKeyValueLines(headersText, ':')
                        },
                        timeoutSeconds = timeoutText.trim().toIntOrNull()
                            ?: error("超时秒数无效"),
                    )
                    store.upsert(server)
                    reload()
                    name = ""; command = ""; argsText = ""; envText = ""
                    cwd = ""; url = ""; headersText = ""
                    "已保存 ${server.name}，点「重新连接」发现工具"
                }.getOrElse { "保存失败：${it.message?.take(240)}" }
            }) { Text(uiText("新增服务器")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("关闭")) } },
    )
}

private fun transportLabel(transport: McpTransport): String = when (transport) {
    McpTransport.STDIO -> "stdio 本地进程"
    McpTransport.HTTP_SSE -> "HTTP SSE"
    McpTransport.STREAMABLE_HTTP -> "Streamable HTTP"
}
