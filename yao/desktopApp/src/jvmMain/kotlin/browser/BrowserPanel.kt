package browser

import ui.uiText
import ui.uiTextFormat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.awt.Desktop
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * 原生内嵌浏览器 + CDP 桥。
 * 渲染走系统原生引擎（Windows WebView2 Runtime / Linux WebKitGTK，
 * 零捆绑依赖，见 NativeWebView 许可证口径）；探测不到运行时显式
 * 回退外部浏览器并提示。CDP 桥连接外部 Chrome 调试端口，默认关。
 */

/** 地址规范化：无 scheme 补 https，本机地址补 http；只认 http/https。 */
fun normalizeBrowserUrl(input: String): String? {
    val trimmed = input.trim()
    if (trimmed.isBlank()) return null
    if ("://" in trimmed &&
        !trimmed.startsWith("http://", ignoreCase = true) &&
        !trimmed.startsWith("https://", ignoreCase = true)
    ) {
        return null
    }
    val withScheme = when {
        trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
        trimmed.startsWith("localhost", ignoreCase = true) ||
            trimmed.startsWith("127.0.0.1") -> "http://$trimmed"
        else -> "https://$trimmed"
    }
    val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
    if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
    return withScheme
}

/** 浏览器历史栈（前进/后退纯逻辑）。 */
class BrowserHistory(initial: String = "about:blank") {
    private val entries = mutableListOf(initial)
    private var index = 0

    val current: String get() = entries[index]
    val canBack: Boolean get() = index > 0
    val canForward: Boolean get() = index < entries.lastIndex

    fun navigate(url: String): String {
        if (url == current) return current
        while (entries.lastIndex > index) entries.removeAt(entries.lastIndex)
        entries += url
        index = entries.lastIndex
        return current
    }

    fun back(): String {
        if (canBack) index--
        return current
    }

    fun forward(): String {
        if (canForward) index++
        return current
    }
}

// ---- CDP 桥 ----

data class CdpTab(val id: String, val title: String, val url: String, val wsUrl: String)

/** 解析 CDP /json/list 响应，只保留 page 类型页签。 */
fun parseCdpTabs(jsonText: String): List<CdpTab> {
    val array = runCatching { Json.parseToJsonElement(jsonText) as? JsonArray }
        .getOrNull() ?: return emptyList()
    return array.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        if ((obj["type"] as? JsonPrimitive)?.contentOrNull != "page") return@mapNotNull null
        val id = (obj["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        CdpTab(
            id = id,
            title = (obj["title"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            url = (obj["url"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            wsUrl = (obj["webSocketDebuggerUrl"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
        )
    }
}

class CdpClient(private val port: Int) {
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    fun listTabs(): List<CdpTab> {
        val request = HttpRequest.newBuilder()
            .uri(URI("http://127.0.0.1:$port/json/list"))
            .timeout(Duration.ofSeconds(5))
            .GET()
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) {
            "CDP /json/list 返回 ${response.statusCode()}，确认 Chrome 已带 --remote-debugging-port=$port 启动"
        }
        return parseCdpTabs(response.body())
    }

    /** 经 WebSocket 发一条 CDP 命令并等同 id 响应（超时显式失败）。 */
    fun command(wsUrl: String, method: String, params: JsonObject): JsonObject {
        require(wsUrl.isNotBlank()) { "页签缺少 webSocketDebuggerUrl，无法连接" }
        val future = CompletableFuture<JsonObject>()
        val listener = object : WebSocket.Listener {
            private val buffer = StringBuilder()
            override fun onText(
                webSocket: WebSocket,
                data: CharSequence,
                last: Boolean,
            ): CompletableFuture<*> {
                buffer.append(data)
                if (last) {
                    val text = buffer.toString()
                    buffer.clear()
                    val obj = runCatching {
                        Json.parseToJsonElement(text).jsonObject
                    }.getOrNull()
                    val id = (obj?.get("id") as? JsonPrimitive)?.contentOrNull
                    if (obj != null && id == "1") future.complete(obj)
                }
                webSocket.request(1)
                return CompletableFuture.completedFuture(null)
            }

            override fun onError(webSocket: WebSocket, error: Throwable) {
                future.completeExceptionally(error)
            }
        }
        val socket = http.newWebSocketBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .buildAsync(URI(wsUrl), listener)
            .get(6, TimeUnit.SECONDS)
        try {
            val payload = buildJsonObject {
                put("id", 1)
                put("method", method)
                put("params", params)
            }.toString()
            socket.sendText(payload, true).get(6, TimeUnit.SECONDS)
            val response = future.get(15, TimeUnit.SECONDS)
            (response["error"] as? JsonObject)?.let { error ->
                val message = (error["message"] as? JsonPrimitive)?.contentOrNull
                throw IllegalStateException("CDP $method 失败：$message")
            }
            return (response["result"] as? JsonObject) ?: JsonObject(emptyMap())
        } finally {
            runCatching { socket.sendClose(WebSocket.NORMAL_CLOSURE, "done") }
        }
    }
}

private fun cdpTextResult(payload: JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(payload.toString()))

private fun cdpError(message: String): List<UIMessagePart> =
    cdpTextResult(buildJsonObject { put("error", message) })

/**
 * CDP 工具：列页签（免审）/导航/取文本（会话级）。
 * [enabled] 为 false 时全部显式报错，提示去设置开启。
 */
fun createBrowserTools(
    enabled: () -> Boolean,
    port: () -> Int,
    clientFactory: (Int) -> CdpClient = { CdpClient(it) },
    controller: BrowserController? = null,
): List<Tool> {
    fun disabled(): List<UIMessagePart>? =
        if (enabled()) null
        else cdpError("CDP 桥未开启：请在设置里显式开启，并以 --remote-debugging-port 启动 Chrome。")

    fun schema(props: Map<String, JsonObject>, required: List<String>) =
        InputSchema.Obj(properties = JsonObject(props), required = required)

    fun stringProp(description: String) = buildJsonObject {
        put("type", "string"); put("description", description)
    }

    fun tabArg(input: kotlinx.serialization.json.JsonElement): CdpTab {
        val obj = input as? JsonObject ?: JsonObject(emptyMap())
        val tabId = (obj["tabId"] as? JsonPrimitive)?.contentOrNull
        val tabs = clientFactory(port()).listTabs()
        require(tabs.isNotEmpty()) { "CDP 无可用页签" }
        return if (tabId.isNullOrBlank()) {
            tabs.first()
        } else {
            tabs.firstOrNull { it.id == tabId }
                ?: throw IllegalArgumentException("页签不存在: $tabId")
        }
    }

    return listOf(
        Tool(
            name = "browser_cdp_tabs",
            description = "列出外部 Chrome（CDP 调试端口）的页签。CDP 桥默认关，需在设置开启。",
            parameters = { schema(emptyMap(), emptyList()) },
            execute = { _ ->
                disabled() ?: runCatching {
                    val tabs = clientFactory(port()).listTabs()
                    cdpTextResult(buildJsonObject {
                        put("tabs", kotlinx.serialization.json.buildJsonArray {
                            tabs.forEach { tab ->
                                add(buildJsonObject {
                                    put("id", tab.id)
                                    put("title", tab.title)
                                    put("url", tab.url)
                                })
                            }
                        })
                    })
                }.getOrElse { cdpError(it.message ?: "CDP 列页签失败") }
            },
        ),
        Tool(
            name = "browser_cdp_navigate",
            description = "经 CDP 让外部 Chrome 页签导航到指定 http/https 地址。需审批。",
            parameters = {
                schema(
                    mapOf(
                        "url" to stringProp("目标地址（http/https）"),
                        "tabId" to stringProp("页签 id，空为第一个页签"),
                    ),
                    listOf("url"),
                )
            },
            needsApproval = { true },
            execute = { input ->
                disabled() ?: runCatching {
                    val obj = input as? JsonObject ?: JsonObject(emptyMap())
                    val url = normalizeBrowserUrl(
                        (obj["url"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    ) ?: return@runCatching cdpError("地址不合法（只认 http/https）")
                    val tab = tabArg(input)
                    clientFactory(port()).command(
                        tab.wsUrl, "Page.navigate",
                        buildJsonObject { put("url", url) },
                    )
                    cdpTextResult(buildJsonObject {
                        put("ok", true); put("tabId", tab.id); put("url", url)
                    })
                }.getOrElse { cdpError(it.message ?: "CDP 导航失败") }
            },
        ),
        Tool(
            name = "browser_cdp_text",
            description = "经 CDP 取外部 Chrome 页签的可见文本（封顶 20000 字）。需审批。",
            parameters = {
                schema(
                    mapOf("tabId" to stringProp("页签 id，空为第一个页签")),
                    emptyList(),
                )
            },
            needsApproval = { true },
            execute = { input ->
                disabled() ?: runCatching {
                    val tab = tabArg(input)
                    val result = clientFactory(port()).command(
                        tab.wsUrl, "Runtime.evaluate",
                        buildJsonObject {
                            put("expression", "document.body ? document.body.innerText : ''")
                            put("returnByValue", true)
                        },
                    )
                    val value = ((result["result"] as? JsonObject)
                        ?.get("value") as? JsonPrimitive)?.contentOrNull.orEmpty()
                    cdpTextResult(buildJsonObject {
                        put("tabId", tab.id)
                        put("url", tab.url)
                        put("text", value.take(20_000))
                        if (value.length > 20_000) put("truncated", true)
                    })
                }.getOrElse { cdpError(it.message ?: "CDP 取文本失败") }
            },
        ),
    ) + embeddedBrowserTools(controller)
}

/**
 * 内嵌浏览器工具：与界面共用 BrowserController。
 * browser_open 导航需会话级审批；browser_text 取文本需审批；
 * browser_tabs 只读免审。无控制器（未接线）时显式报错。
 */
private fun embeddedBrowserTools(controller: BrowserController?): List<Tool> {
    fun schema(props: Map<String, JsonObject>, required: List<String>) =
        InputSchema.Obj(properties = JsonObject(props), required = required)

    fun stringProp(description: String) = buildJsonObject {
        put("type", "string"); put("description", description)
    }

    fun noController(): List<UIMessagePart>? =
        if (controller != null) null else cdpError("内嵌浏览器未接线（无控制器）")

    return listOf(
        Tool(
            name = "browser_open",
            description = "在内嵌浏览器（原生引擎）打开 http/https 地址，可选新页签。引擎不可用时回退外部浏览器并说明。需审批。",
            parameters = {
                schema(
                    mapOf(
                        "url" to stringProp("目标地址（http/https）"),
                        "newTab" to buildJsonObject {
                            put("type", "boolean"); put("description", "是否新页签打开，默认当前页签")
                        },
                    ),
                    listOf("url"),
                )
            },
            needsApproval = { true },
            execute = { input ->
                noController() ?: run {
                    val obj = input as? JsonObject ?: JsonObject(emptyMap())
                    val url = (obj["url"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val newTab = (obj["newTab"] as? JsonPrimitive)?.contentOrNull == "true"
                    controller!!.open(url, newTab).fold(
                        onSuccess = { message ->
                            cdpTextResult(buildJsonObject {
                                put("ok", true); put("message", message)
                                put("engine", controller.engine.label)
                                put("url", controller.tabs.active.url)
                            })
                        },
                        onFailure = { cdpError(it.message ?: "打开失败") },
                    )
                }
            },
        ),
        Tool(
            name = "browser_text",
            description = "取内嵌浏览器当前页签的可见文本（封顶 20000 字）。需审批。",
            parameters = { schema(emptyMap(), emptyList()) },
            needsApproval = { true },
            execute = { _ ->
                noController() ?: controller!!.pageText().fold(
                    onSuccess = { event ->
                        if (event["error"].isNullOrBlank()) {
                            cdpTextResult(buildJsonObject {
                                put("url", event["url"].orEmpty())
                                put("title", event["title"].orEmpty())
                                put("text", event["text"].orEmpty().take(20_000))
                            })
                        } else {
                            cdpError("取文本失败: ${event["error"]}")
                        }
                    },
                    onFailure = { cdpError(it.message ?: "取文本失败") },
                )
            },
        ),
        Tool(
            name = "browser_tabs",
            description = "列出内嵌浏览器页签与引擎状态（只读）。",
            parameters = { schema(emptyMap(), emptyList()) },
            execute = { _ ->
                noController() ?: cdpTextResult(buildJsonObject {
                    put("engine", controller!!.engine.label)
                    put("activeIndex", controller.tabs.activeIndex)
                    put("tabs", kotlinx.serialization.json.buildJsonArray {
                        controller.tabs.all.forEach { tab ->
                            add(buildJsonObject {
                                put("id", tab.id); put("title", tab.title)
                                put("url", tab.url); put("zoom", tab.zoom)
                            })
                        }
                    })
                })
            },
        ),
    )
}

// ---- 内嵌浏览器 UI ----

private enum class BrowserSidePanel { NONE, BOOKMARKS, HISTORY, DOWNLOADS }

/**
 * 内嵌浏览器界面：多页签、地址栏、书签/历史/下载侧栏、页内查找、缩放。
 * 页面渲染在原生引擎宿主窗口（WebView2/WebKitGTK）；引擎不可用时
 * 界面明示原因并回退外部浏览器，不装作已内嵌渲染。
 */
@Composable
fun BrowserDialog(
    initialUrl: String,
    onDismiss: () -> Unit,
    controller: BrowserController? = null,
) {
    if (controller == null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(uiText("内嵌浏览器")) },
            text = { Text(uiText("内嵌浏览器未接线（无控制器），请用外部浏览器打开链接。")) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(uiText("关闭")) } },
        )
        return
    }

    var address by remember { mutableStateOf(controller.tabs.active.url) }
    var hint by remember { mutableStateOf(controller.lastHint) }
    var panel by remember { mutableStateOf(BrowserSidePanel.NONE) }
    var findQuery by remember { mutableStateOf("") }
    var historyQuery by remember { mutableStateOf("") }
    var bookmarkFolder by remember { mutableStateOf("") }
    var refreshTick by remember { mutableStateOf(0) }
    val engine = controller.engine

    fun report(result: Result<*>, okMessage: String = "") {
        hint = result.fold(
            onSuccess = { okMessage },
            onFailure = { it.message ?: "操作失败" },
        )
        refreshTick++
    }

    fun openUrl(url: String, newTab: Boolean = false) {
        val result = controller.open(url, newTab)
        address = controller.tabs.active.url
        hint = result.fold(onSuccess = { it }, onFailure = { it.message ?: "打开失败" })
        refreshTick++
    }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        val normalized = normalizeBrowserUrl(initialUrl)
        if (normalized != null && normalized != controller.tabs.active.url) {
            openUrl(normalized)
        } else if (normalized != null && controller.tabs.active.url == normalized) {
            address = normalized
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiTextFormat("内嵌浏览器 · {0}", engine.label)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (engine is NativeEngine.Unavailable) {
                    Text(
                        uiTextFormat("原生引擎不可用：{0}。打开地址将回退外部浏览器。", engine.reason),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                // 页签栏
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    controller.tabs.all.forEachIndexed { index, tab ->
                        val label = tab.title.ifBlank { tab.url }
                            .take(18).ifBlank { "新页签" }
                        TextButton(onClick = {
                            report(controller.activateTab(index))
                            address = controller.tabs.active.url
                            refreshTick++
                        }) {
                            Text(
                                (if (index == controller.tabs.activeIndex) "● " else "") + label,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        TextButton(onClick = {
                            report(controller.closeTab(index))
                            address = controller.tabs.active.url
                            refreshTick++
                        }) { Text(uiText("×"), style = MaterialTheme.typography.labelSmall) }
                    }
                    TextButton(onClick = {
                        report(controller.openBlankTab())
                        address = "about:blank"
                        refreshTick++
                    }) { Text(uiText("+ 页签"), style = MaterialTheme.typography.labelSmall) }
                }
                // 导航栏
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    TextButton(onClick = { report(controller.back()) }) { Text(uiText("◀")) }
                    TextButton(onClick = { report(controller.forward()) }) { Text(uiText("▶")) }
                    TextButton(onClick = { report(controller.reload()) }) { Text(uiText("刷新")) }
                    OutlinedTextField(
                        value = address,
                        onValueChange = { address = it },
                        singleLine = true,
                        label = { Text(uiText("地址")) },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { openUrl(address) }) { Text(uiText("打开")) }
                    TextButton(onClick = {
                        val tab = controller.tabs.active
                        runCatching {
                            controller.store.addBookmark(
                                tab.title.ifBlank { tab.url }, tab.url, bookmarkFolder,
                            )
                        }.fold(
                            onSuccess = { hint = "已加书签：${it.title}"; refreshTick++ },
                            onFailure = { hint = "加书签失败: ${it.message}" },
                        )
                    }) { Text(uiText("★")) }
                }
                // 工具行：查找/缩放/侧栏切换
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedTextField(
                        value = findQuery,
                        onValueChange = { findQuery = it },
                        singleLine = true,
                        label = { Text(uiText("页内查找")) },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = {
                        if (findQuery.isBlank()) {
                            hint = "查找词为空。"
                        } else {
                            report(controller.find(findQuery), "已在页面查找：$findQuery")
                        }
                    }) { Text(uiText("查找")) }
                    TextButton(onClick = {
                        val next = stepZoom(controller.tabs.active.zoom, -1)
                        report(controller.setZoom(next), "缩放 ${(next * 100).toInt()}%")
                    }) { Text(uiText("A-")) }
                    Text(
                        uiTextFormat("{0}%", (controller.tabs.active.zoom * 100).toInt()),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    TextButton(onClick = {
                        val next = stepZoom(controller.tabs.active.zoom, 1)
                        report(controller.setZoom(next), "缩放 ${(next * 100).toInt()}%")
                    }) { Text(uiText("A+")) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    BrowserSidePanel.entries.filter { it != BrowserSidePanel.NONE }.forEach { item ->
                        TextButton(onClick = {
                            panel = if (panel == item) BrowserSidePanel.NONE else item
                            refreshTick++
                        }) {
                            Text(
                                when (item) {
                                    BrowserSidePanel.BOOKMARKS -> "书签"
                                    BrowserSidePanel.HISTORY -> "历史"
                                    BrowserSidePanel.DOWNLOADS -> "下载"
                                    BrowserSidePanel.NONE -> ""
                                },
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                    TextButton(onClick = {
                        val normalized = normalizeBrowserUrl(controller.tabs.active.url)
                        if (normalized == null) {
                            hint = "当前地址无法用外部浏览器打开。"
                        } else {
                            runCatching { Desktop.getDesktop().browse(URI(normalized)) }
                                .onFailure { hint = "外部浏览器打开失败: ${it.message}" }
                        }
                    }) { Text(uiText("外部打开"), style = MaterialTheme.typography.labelSmall) }
                }
                if (hint.isNotEmpty()) {
                    Text(
                        hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // 侧栏内容（refreshTick 变化时重读存储）
                val tick = refreshTick
                when (panel) {
                    BrowserSidePanel.NONE -> {
                        Text(
                            uiText("页面在原生引擎窗口中渲染；书签/历史/下载在此管理。") +
                                uiText("下载目录：~/Downloads/Yao。"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    BrowserSidePanel.BOOKMARKS -> {
                        OutlinedTextField(
                            value = bookmarkFolder,
                            onValueChange = { bookmarkFolder = it },
                            singleLine = true,
                            label = { Text(uiText("新书签文件夹（可空）")) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        val bookmarks = remember(tick) { controller.store.bookmarks() }
                        if (bookmarks.isEmpty()) Text(uiText("暂无书签，点地址栏右侧 ★ 添加。"))
                        bookmarks.take(50).forEach { bookmark ->
                            Row(modifier = Modifier.fillMaxWidth()) {
                                TextButton(
                                    onClick = { openUrl(bookmark.url) },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        (if (bookmark.folder.isBlank()) "" else "[${bookmark.folder}] ") +
                                            bookmark.title,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                TextButton(onClick = {
                                    controller.store.removeBookmark(bookmark.id)
                                    refreshTick++
                                }) { Text(uiText("删"), style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                    }
                    BrowserSidePanel.HISTORY -> {
                        Row(modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = historyQuery,
                                onValueChange = { historyQuery = it },
                                singleLine = true,
                                label = { Text(uiText("搜索历史")) },
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                controller.store.clearHistory()
                                refreshTick++
                                hint = "历史已清除。"
                            }) { Text(uiText("清除")) }
                        }
                        val entries = remember(tick, historyQuery) {
                            controller.store.history(historyQuery)
                        }
                        if (entries.isEmpty()) Text(uiText("暂无历史记录。"))
                        entries.take(50).forEach { entry ->
                            TextButton(
                                onClick = { openUrl(entry.url) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    entry.title.ifBlank { entry.url } + uiTextFormat("（{0} 次）", entry.visits),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                    BrowserSidePanel.DOWNLOADS -> {
                        Row(modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = address,
                                onValueChange = { address = it },
                                singleLine = true,
                                label = { Text(uiText("下载地址")) },
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                runCatching {
                                    controller.downloads.start(address) { refreshTick++ }
                                }.fold(
                                    onSuccess = { hint = "下载已开始：${it.fileName}"; refreshTick++ },
                                    onFailure = { hint = "下载启动失败: ${it.message}" },
                                )
                            }) { Text(uiText("下载")) }
                            TextButton(onClick = {
                                report(controller.openDownloadDir(), "已打开下载目录")
                            }) { Text(uiText("目录")) }
                        }
                        val items = remember(tick) { controller.store.downloads() }
                        if (items.isEmpty()) Text(uiText("暂无下载记录。"))
                        items.take(30).forEach { item ->
                            Row(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    buildString {
                                        append(item.fileName)
                                        append(" · ")
                                        append(
                                            when (item.state) {
                                                DownloadState.QUEUED -> "排队"
                                                DownloadState.RUNNING ->
                                                    "下载中 " + (item.progress?.let {
                                                        "${(it * 100).toInt()}%"
                                                    } ?: "${item.downloadedBytes / 1024} KB")
                                                DownloadState.SUCCEEDED -> "完成"
                                                DownloadState.FAILED -> "失败：${item.error}"
                                                DownloadState.CANCELLED -> "已取消"
                                            },
                                        )
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f).padding(top = 8.dp),
                                )
                                if (item.state == DownloadState.RUNNING ||
                                    item.state == DownloadState.QUEUED
                                ) {
                                    TextButton(onClick = {
                                        controller.downloads.cancel(item.id)
                                        refreshTick++
                                    }) { Text(uiText("取消"), style = MaterialTheme.typography.labelSmall) }
                                }
                                TextButton(onClick = {
                                    controller.store.removeDownload(item.id)
                                    refreshTick++
                                }) { Text(uiText("删"), style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(uiText("关闭")) }
        },
        dismissButton = {},
    )
}
