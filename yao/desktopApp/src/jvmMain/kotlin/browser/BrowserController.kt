package browser

import java.awt.Desktop
import java.io.File
import java.net.URI
import ui.uiText
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 内嵌浏览器控制器：页签/书签/历史/下载/原生宿主的统一入口，
 * 界面与 browser_open/browser_text 工具共用同一实例，状态一致。
 */
class BrowserController(
    val store: BrowserStore,
    private val workDir: Path,
    downloadDir: Path,
    private val engineProvider: () -> NativeEngine = ::probeNativeEngine,
) {
    val tabs = BrowserTabs()
    val downloads = DownloadManager(store, downloadDir)
    val engine: NativeEngine by lazy { engineProvider() }

    private val hosts = ConcurrentHashMap<String, NativeBrowserHost>()
    private val textWaiters = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Map<String, String>>>()
    private val requestSeq = AtomicLong(0)

    @Volatile
    var lastHint: String = ""
        private set

    private fun hostFor(tabId: String): NativeBrowserHost =
        hosts.getOrPut(tabId) {
            NativeBrowserHost(engine, workDir) { event -> onHostEvent(tabId, event) }
        }

    private fun onHostEvent(tabId: String, event: Map<String, String>) {
        when (event["event"]) {
            "navigated", "loaded", "title" -> {
                val url = event["url"].orEmpty()
                val title = event["title"].orEmpty()
                tabs.all.firstOrNull { it.id == tabId }?.let { tab ->
                    if (url.isNotBlank()) tab.url = url
                    if (title.isNotBlank()) tab.title = title
                }
                if (url.isNotBlank() && url != "about:blank") store.recordVisit(url, title)
            }
            "download" -> {
                val url = event["url"].orEmpty()
                if (url.isNotBlank()) {
                    runCatching { downloads.start(url) }
                        .onFailure { lastHint = "下载启动失败: ${it.message}" }
                }
            }
            "text" -> {
                val id = event["id"].orEmpty()
                textWaiters.remove(id)?.complete(event)
            }
            "fatal" -> lastHint = event["error"].orEmpty()
            "closed" -> hosts.remove(tabId)
        }
    }

    /**
     * 打开地址：优先原生引擎；不可用时显式回退外部浏览器并在结果里说明，
     * 不静默降级。返回给界面/工具的人读结果。
     */
    fun open(url: String, newTab: Boolean = false): Result<String> {
        val normalized = normalizeBrowserUrl(url)
            ?: return Result.failure(IllegalArgumentException("地址不合法（只认 http/https）: $url"))
        val tab = if (newTab) tabs.open(normalized) else tabs.active.apply { this.url = normalized }
        store.recordVisit(normalized)
        val host = hostFor(tab.id)
        val opened = host.open(normalized)
        val visibility = syncHostVisibility()
        if (opened.isSuccess) {
            lastHint = visibility.exceptionOrNull()?.message.orEmpty()
            val message = when (engine) {
                is NativeEngine.WebView2 ->
                    "已在 Microsoft Edge 应用窗口（独立窗口，非进程内嵌）打开 $normalized"
                is NativeEngine.WebKitGtk ->
                    "已在浏览器宿主窗口（${engine.label}）打开 $normalized"
                is NativeEngine.Unavailable ->
                    "已打开 $normalized"
            }
            return Result.success(if (lastHint.isBlank()) message else "$message；$lastHint")
        }
        val reason = opened.exceptionOrNull()?.message ?: "原生引擎不可用"
        lastHint = "$reason；已回退外部浏览器打开。"
        visibility.exceptionOrNull()?.let { lastHint += "；${it.message}" }
        val external = runCatching { Desktop.getDesktop().browse(URI(normalized)) }
        return if (external.isSuccess) {
            Result.success("$reason；已回退外部浏览器打开 $normalized")
        } else {
            Result.failure(
                IllegalStateException("$reason；外部浏览器打开也失败: ${external.exceptionOrNull()?.message}"),
            )
        }
    }

    fun activateTab(index: Int): Result<Unit> {
        tabs.activate(index)
        return syncHostVisibility().onFailure { lastHint = it.message.orEmpty() }
    }

    fun openBlankTab(): Result<Unit> {
        tabs.open("about:blank")
        return syncHostVisibility().onFailure { lastHint = it.message.orEmpty() }
    }

    private fun syncHostVisibility(): Result<Unit> {
        if (engine !is NativeEngine.WebKitGtk) return Result.success(Unit)
        val failures = mutableListOf<Throwable>()
        val activeId = tabs.active.id
        hosts.forEach { (tabId, host) ->
            if (!host.isRunning) return@forEach
            val action = if (tabId == activeId) "show" else "hide"
            host.sendCommand(mapOf("action" to action)).exceptionOrNull()?.let(failures::add)
        }
        return if (failures.isEmpty()) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException(uiText("页签窗口切换失败")))
        }
    }

    fun back(): Result<Unit> = hostFor(tabs.active.id).sendCommand(mapOf("action" to "back"))
    fun forward(): Result<Unit> = hostFor(tabs.active.id).sendCommand(mapOf("action" to "forward"))
    fun reload(): Result<Unit> = hostFor(tabs.active.id).sendCommand(mapOf("action" to "reload"))

    fun find(query: String): Result<Unit> =
        hostFor(tabs.active.id).sendCommand(mapOf("action" to "find", "query" to query))

    fun setZoom(zoom: Double): Result<Double> {
        val applied = zoom.coerceIn(BrowserTabs.MIN_ZOOM, BrowserTabs.MAX_ZOOM)
        // 宿主失败显式报错且不改本地缩放，不假装已生效。
        val sent = hostFor(tabs.active.id)
            .sendCommand(mapOf("action" to "zoom", "zoom" to applied.toString()))
        if (sent.isFailure) {
            return Result.failure(
                sent.exceptionOrNull() ?: IllegalStateException("缩放命令发送失败"),
            )
        }
        tabs.setZoom(applied)
        return Result.success(applied)
    }

    /** 取当前页签可见文本（Linux WebKitGTK 宿主）；不支持时显式失败。 */
    fun pageText(timeoutSeconds: Long = 15): Result<Map<String, String>> {
        // 先按引擎说清支持与否：Windows 应用窗口模式打开页面也取不了文本。
        when (val e = engine) {
            is NativeEngine.WebView2 -> return Result.failure(
                IllegalStateException(
                    "Windows Edge 应用窗口模式不支持取页面文本，请用 CDP 桥或在窗口内查看",
                ),
            )
            is NativeEngine.Unavailable -> return Result.failure(
                IllegalStateException("无可用原生引擎（${e.reason}），无法取页面文本"),
            )
            is NativeEngine.WebKitGtk -> Unit
        }
        val host = hostFor(tabs.active.id)
        if (!host.isRunning) {
            return Result.failure(
                IllegalStateException("浏览器宿主未打开页面（引擎：${engine.label}），先打开地址再取文本"),
            )
        }
        val id = requestSeq.incrementAndGet().toString()
        val future = java.util.concurrent.CompletableFuture<Map<String, String>>()
        textWaiters[id] = future
        val sent = host.sendCommand(mapOf("action" to "text", "id" to id))
        if (sent.isFailure) {
            textWaiters.remove(id)
            return Result.failure(sent.exceptionOrNull() ?: IllegalStateException("取文本命令发送失败"))
        }
        return runCatching {
            future.get(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
        }.onFailure { textWaiters.remove(id) }
    }

    fun closeTab(index: Int): Result<Unit> {
        val removed = tabs.close(index)
        hosts.remove(removed.id)?.close()
        return syncHostVisibility().onFailure { lastHint = it.message.orEmpty() }
    }

    fun openDownloadDir(): Result<Unit> {
        val dir = store.downloads().firstOrNull()?.targetPath
            ?.let { File(it).parentFile }
        return runCatching {
            val target = dir ?: workDir.toFile()
            Desktop.getDesktop().open(target)
        }
    }
}
