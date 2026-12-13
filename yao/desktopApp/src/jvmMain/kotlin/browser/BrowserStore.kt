package browser

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import yao.CorruptFileBackup
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors

/** 书签：folder 为空表示根目录；文件夹以路径字符串表达（如「工作/文档」）。 */
data class Bookmark(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String,
    val folder: String = "",
    val createdAt: Long = System.currentTimeMillis(),
)

data class HistoryEntry(
    val url: String,
    val title: String = "",
    val visitedAt: Long = System.currentTimeMillis(),
    val visits: Int = 1,
)

enum class DownloadState { QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED }

data class DownloadItem(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val fileName: String,
    val targetPath: String,
    val state: DownloadState = DownloadState.QUEUED,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = -1,
    val error: String = "",
    val createdAt: Long = System.currentTimeMillis(),
) {
    /** 进度 0..1；总长未知返回 null（界面显示不定进度，不伪造百分比）。 */
    val progress: Double?
        get() = if (totalBytes > 0) (downloadedBytes.toDouble() / totalBytes).coerceIn(0.0, 1.0) else null
}

/** 下载状态机：只允许合法流转，终态不可再变（取消/失败不被迟到回调覆盖）。 */
fun transitionDownload(item: DownloadItem, next: DownloadState): DownloadItem {
    val allowed = when (item.state) {
        DownloadState.QUEUED -> setOf(DownloadState.RUNNING, DownloadState.CANCELLED, DownloadState.FAILED)
        DownloadState.RUNNING -> setOf(DownloadState.SUCCEEDED, DownloadState.FAILED, DownloadState.CANCELLED)
        DownloadState.SUCCEEDED, DownloadState.FAILED, DownloadState.CANCELLED -> emptySet()
    }
    require(next in allowed) { "下载状态不可从 ${item.state} 变为 $next" }
    return item.copy(state = next)
}

/** 从 URL 推导下载文件名：去查询串、解码、剥路径分隔与非法字符，空则回退 download。 */
fun downloadFileName(url: String, contentDisposition: String? = null): String {
    val fromHeader = contentDisposition
        ?.substringAfter("filename=", "")
        ?.trim()
        ?.trim('"')
        ?.substringBefore(';')
        ?.trim()
        ?.takeIf { it.isNotBlank() }
    val raw = fromHeader ?: runCatching { URI(url).rawPath }.getOrNull()
        ?.substringAfterLast('/')
        ?.takeIf { it.isNotBlank() }
        ?: "download"
    val decoded = runCatching { java.net.URLDecoder.decode(raw, Charsets.UTF_8) }.getOrDefault(raw)
    val cleaned = decoded.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trim('.')
    return cleaned.ifBlank { "download" }.take(180)
}

/** 目标文件防重名：同名追加 (1)/(2)…，不覆盖既有文件。 */
fun uniqueTarget(dir: Path, fileName: String): Path {
    val first = dir.resolve(fileName)
    if (!Files.exists(first)) return first
    val dot = fileName.lastIndexOf('.')
    val base = if (dot > 0) fileName.substring(0, dot) else fileName
    val ext = if (dot > 0) fileName.substring(dot) else ""
    var i = 1
    while (true) {
        val candidate = dir.resolve("$base ($i)$ext")
        if (!Files.exists(candidate)) return candidate
        i++
    }
}

/** 页签模型（纯逻辑）：至少保留一个页签，关闭当前页签激活相邻页签。 */
class BrowserTabs(initialUrl: String = "about:blank") {
    data class Tab(
        val id: String = UUID.randomUUID().toString(),
        var url: String,
        var title: String = "",
        var zoom: Double = 1.0,
    )

    private val tabs = mutableListOf(Tab(url = initialUrl))
    var activeIndex: Int = 0
        private set

    val all: List<Tab> get() = tabs.toList()
    val active: Tab get() = tabs[activeIndex]

    fun open(url: String): Tab {
        val tab = Tab(url = url)
        tabs += tab
        activeIndex = tabs.lastIndex
        return tab
    }

    fun activate(index: Int) {
        require(index in tabs.indices) { "页签下标越界: $index" }
        activeIndex = index
    }

    fun close(index: Int): Tab {
        require(index in tabs.indices) { "页签下标越界: $index" }
        val removed = tabs.removeAt(index)
        if (tabs.isEmpty()) tabs += Tab(url = "about:blank")
        activeIndex = activeIndex.coerceIn(0, tabs.lastIndex)
        if (index < activeIndex) activeIndex--
        return removed
    }

    fun setZoom(zoom: Double): Double {
        active.zoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        return active.zoom
    }

    companion object {
        const val MIN_ZOOM = 0.25
        const val MAX_ZOOM = 5.0
        val ZOOM_STEPS = listOf(0.5, 0.67, 0.75, 0.8, 0.9, 1.0, 1.1, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0, 4.0, 5.0)
    }
}

/** 缩放步进：放大取下一档、缩小取上一档，边界钳制。 */
fun stepZoom(current: Double, direction: Int): Double {
    val steps = BrowserTabs.ZOOM_STEPS
    return if (direction >= 0) {
        steps.firstOrNull { it > current + 0.001 } ?: BrowserTabs.MAX_ZOOM
    } else {
        steps.lastOrNull { it < current - 0.001 } ?: BrowserTabs.MIN_ZOOM
    }
}

/** 页内查找纯逻辑：在文本中找全部命中位置（忽略大小写），封顶返回。 */
fun findInText(text: String, query: String, cap: Int = 500): List<Int> {
    if (query.isBlank() || text.isEmpty()) return emptyList()
    val haystack = text.lowercase()
    val needle = query.lowercase()
    val hits = mutableListOf<Int>()
    var from = 0
    while (hits.size < cap) {
        val at = haystack.indexOf(needle, from)
        if (at < 0) break
        hits += at
        from = at + needle.length.coerceAtLeast(1)
    }
    return hits
}

/**
 * 书签/历史/下载记录持久化（.yao/browser.json）。
 * 损坏文件备份+提示后回退空集，不静默丢弃原文；写入走临时文件原子替换。
 */
class BrowserStore(private val file: File) {
    private val lock = Any()
    private var bookmarksCache: MutableList<Bookmark>? = null
    private var historyCache: MutableList<HistoryEntry>? = null
    private var downloadsCache: MutableList<DownloadItem>? = null

    private fun loadLocked() {
        if (bookmarksCache != null) return
        bookmarksCache = mutableListOf()
        historyCache = mutableListOf()
        downloadsCache = mutableListOf()
        if (!file.isFile) return
        val root = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }
            .getOrElse {
                CorruptFileBackup.backupAndWarn(file, "浏览器书签/历史")
                return
            }
        (root["bookmarks"] as? JsonArray)?.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val url = (o["url"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            bookmarksCache!! += Bookmark(
                id = (o["id"] as? JsonPrimitive)?.contentOrNull ?: UUID.randomUUID().toString(),
                title = (o["title"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                url = url,
                folder = (o["folder"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                createdAt = (o["createdAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
            )
        }
        (root["history"] as? JsonArray)?.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val url = (o["url"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            historyCache!! += HistoryEntry(
                url = url,
                title = (o["title"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                visitedAt = (o["visitedAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                visits = (o["visits"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 1,
            )
        }
        (root["downloads"] as? JsonArray)?.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val state = runCatching {
                DownloadState.valueOf((o["state"] as? JsonPrimitive)?.contentOrNull.orEmpty())
            }.getOrDefault(DownloadState.FAILED)
            downloadsCache!! += DownloadItem(
                id = (o["id"] as? JsonPrimitive)?.contentOrNull ?: UUID.randomUUID().toString(),
                url = (o["url"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                fileName = (o["fileName"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                targetPath = (o["targetPath"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                // 重启后未完成下载不可能还在跑：显式标失败，不假装进行中。
                state = if (state == DownloadState.RUNNING || state == DownloadState.QUEUED) {
                    DownloadState.FAILED
                } else {
                    state
                },
                downloadedBytes = (o["downloadedBytes"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                totalBytes = (o["totalBytes"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: -1L,
                error = (o["error"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    .ifBlank {
                        if (state == DownloadState.RUNNING || state == DownloadState.QUEUED) {
                            "应用重启时下载未完成"
                        } else {
                            ""
                        }
                    },
                createdAt = (o["createdAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
            )
        }
    }

    private fun saveLocked() {
        file.parentFile?.mkdirs()
        val root = buildJsonObject {
            put("bookmarks", buildJsonArray {
                bookmarksCache.orEmpty().forEach { b ->
                    add(buildJsonObject {
                        put("id", b.id); put("title", b.title); put("url", b.url)
                        put("folder", b.folder); put("createdAt", b.createdAt)
                    })
                }
            })
            put("history", buildJsonArray {
                historyCache.orEmpty().forEach { h ->
                    add(buildJsonObject {
                        put("url", h.url); put("title", h.title)
                        put("visitedAt", h.visitedAt); put("visits", h.visits)
                    })
                }
            })
            put("downloads", buildJsonArray {
                downloadsCache.orEmpty().forEach { d ->
                    add(buildJsonObject {
                        put("id", d.id); put("url", d.url); put("fileName", d.fileName)
                        put("targetPath", d.targetPath); put("state", d.state.name)
                        put("downloadedBytes", d.downloadedBytes); put("totalBytes", d.totalBytes)
                        put("error", d.error); put("createdAt", d.createdAt)
                    })
                }
            })
        }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(root.toString())
        Files.move(
            tmp.toPath(), file.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
        )
    }

    fun bookmarks(): List<Bookmark> = synchronized(lock) {
        loadLocked()
        bookmarksCache!!.sortedWith(compareBy({ it.folder }, { it.title.lowercase() }))
    }

    fun addBookmark(title: String, url: String, folder: String = ""): Bookmark {
        val normalized = normalizeBrowserUrl(url)
            ?: throw IllegalArgumentException("书签地址不合法（只认 http/https）: $url")
        return synchronized(lock) {
            loadLocked()
            val existing = bookmarksCache!!.firstOrNull { it.url == normalized && it.folder == folder.trim() }
            if (existing != null) return@synchronized existing
            val bookmark = Bookmark(
                title = title.ifBlank { normalized },
                url = normalized,
                folder = folder.trim().trim('/'),
            )
            bookmarksCache!! += bookmark
            saveLocked()
            bookmark
        }
    }

    fun removeBookmark(id: String): Boolean = synchronized(lock) {
        loadLocked()
        val removed = bookmarksCache!!.removeIf { it.id == id }
        if (removed) saveLocked()
        removed
    }

    fun bookmarkFolders(): List<String> = bookmarks().map { it.folder }.filter { it.isNotBlank() }.distinct().sorted()

    /** 导出为 Netscape 书签 HTML（浏览器通用格式），文件夹嵌套。 */
    fun exportBookmarksHtml(): String {
        val all = bookmarks()
        val sb = StringBuilder()
        sb.appendLine("<!DOCTYPE NETSCAPE-Bookmark-file-1>")
        sb.appendLine("<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">")
        sb.appendLine("<TITLE>Bookmarks</TITLE><H1>Bookmarks</H1><DL><p>")
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;")
        all.filter { it.folder.isBlank() }.forEach { b ->
            sb.appendLine("    <DT><A HREF=\"${esc(b.url)}\" ADD_DATE=\"${b.createdAt / 1000}\">${esc(b.title)}</A>")
        }
        all.filter { it.folder.isNotBlank() }.groupBy { it.folder }.toSortedMap().forEach { (folder, items) ->
            sb.appendLine("    <DT><H3>${esc(folder)}</H3><DL><p>")
            items.forEach { b ->
                sb.appendLine("        <DT><A HREF=\"${esc(b.url)}\" ADD_DATE=\"${b.createdAt / 1000}\">${esc(b.title)}</A>")
            }
            sb.appendLine("    </DL><p>")
        }
        sb.appendLine("</DL><p>")
        return sb.toString()
    }

    /** 导入 Netscape 书签 HTML：解析 A 标签与最近的 H3 文件夹，非法地址跳过计数。 */
    fun importBookmarksHtml(html: String): Pair<Int, Int> {
        var imported = 0
        var skipped = 0
        var folder = ""
        val token = Regex(
            "<H3[^>]*>(.*?)</H3>|<A\\s+[^>]*HREF=\"([^\"]+)\"[^>]*>(.*?)</A>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        fun unesc(s: String) = s.replace("&quot;", "\"").replace("&gt;", ">")
            .replace("&lt;", "<").replace("&amp;", "&").trim()
        token.findAll(html).forEach { match ->
            val folderName = match.groupValues[1]
            if (folderName.isNotBlank()) {
                folder = unesc(folderName.replace(Regex("<[^>]+>"), ""))
            } else {
                val url = unesc(match.groupValues[2])
                val title = unesc(match.groupValues[3].replace(Regex("<[^>]+>"), ""))
                if (normalizeBrowserUrl(url) == null) {
                    skipped++
                } else {
                    runCatching { addBookmark(title, url, folder) }
                        .onSuccess { imported++ }
                        .onFailure { skipped++ }
                }
            }
        }
        return imported to skipped
    }

    fun recordVisit(url: String, title: String = "") {
        val normalized = normalizeBrowserUrl(url) ?: return
        synchronized(lock) {
            loadLocked()
            val existing = historyCache!!.firstOrNull { it.url == normalized }
            if (existing != null) historyCache!!.remove(existing)
            historyCache!!.add(
                0,
                HistoryEntry(
                    url = normalized,
                    title = title.ifBlank { existing?.title.orEmpty() },
                    visits = (existing?.visits ?: 0) + 1,
                ),
            )
            while (historyCache!!.size > MAX_HISTORY) historyCache!!.removeAt(historyCache!!.lastIndex)
            saveLocked()
        }
    }

    fun history(query: String = ""): List<HistoryEntry> = synchronized(lock) {
        loadLocked()
        val q = query.trim().lowercase()
        historyCache!!.filter {
            q.isBlank() || it.url.lowercase().contains(q) || it.title.lowercase().contains(q)
        }
    }

    fun clearHistory() = synchronized(lock) {
        loadLocked()
        historyCache!!.clear()
        saveLocked()
    }

    fun downloads(): List<DownloadItem> = synchronized(lock) {
        loadLocked()
        downloadsCache!!.sortedByDescending { it.createdAt }
    }

    fun upsertDownload(item: DownloadItem) = synchronized(lock) {
        loadLocked()
        val index = downloadsCache!!.indexOfFirst { it.id == item.id }
        if (index >= 0) downloadsCache!![index] = item else downloadsCache!!.add(0, item)
        while (downloadsCache!!.size > MAX_DOWNLOADS) downloadsCache!!.removeAt(downloadsCache!!.lastIndex)
        saveLocked()
    }

    fun removeDownload(id: String): Boolean = synchronized(lock) {
        loadLocked()
        val removed = downloadsCache!!.removeIf { it.id == id }
        if (removed) saveLocked()
        removed
    }

    companion object {
        const val MAX_HISTORY = 2000
        const val MAX_DOWNLOADS = 200
    }
}

/**
 * 下载管理器：HttpClient 流式落盘，进度回调、取消、失败显式登记。
 * 先写 .part 临时文件，成功才改名到目标，不留半成品冒充完成。
 */
class DownloadManager(
    private val store: BrowserStore,
    private val downloadDir: Path,
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build(),
) {
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "yao-download").apply { isDaemon = true }
    }
    private val cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun start(url: String, onUpdate: (DownloadItem) -> Unit = {}): DownloadItem {
        val normalized = normalizeBrowserUrl(url)
            ?: throw IllegalArgumentException("下载地址不合法（只认 http/https）: $url")
        Files.createDirectories(downloadDir)
        val fileName = downloadFileName(normalized)
        val target = uniqueTarget(downloadDir, fileName)
        var item = DownloadItem(url = normalized, fileName = target.fileName.toString(), targetPath = target.toString())
        store.upsertDownload(item)
        onUpdate(item)
        executor.execute {
            item = transitionDownload(item, DownloadState.RUNNING)
            store.upsertDownload(item); onUpdate(item)
            val part = target.resolveSibling(target.fileName.toString() + ".part")
            try {
                val request = HttpRequest.newBuilder(URI(normalized))
                    .timeout(Duration.ofMinutes(30))
                    .header("User-Agent", "Yao")
                    .GET()
                    .build()
                val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
                check(response.statusCode() in 200..299) { "下载失败 HTTP ${response.statusCode()}" }
                val total = response.headers().firstValueAsLong("Content-Length").orElse(-1L)
                // 服务端给了文件名且与目标不同：仍用已登记目标，避免界面与落盘不一致。
                item = item.copy(totalBytes = total)
                store.upsertDownload(item); onUpdate(item)
                var downloaded = 0L
                var lastReport = 0L
                response.body().use { input ->
                    Files.newOutputStream(part).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (item.id in cancelled) throw InterruptedException("用户取消")
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (downloaded - lastReport >= 256 * 1024) {
                                lastReport = downloaded
                                item = item.copy(downloadedBytes = downloaded)
                                store.upsertDownload(item); onUpdate(item)
                            }
                        }
                    }
                }
                if (item.id in cancelled) throw InterruptedException("用户取消")
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING)
                item = transitionDownload(
                    item.copy(downloadedBytes = downloaded, totalBytes = if (total > 0) total else downloaded),
                    DownloadState.SUCCEEDED,
                )
            } catch (e: InterruptedException) {
                runCatching { Files.deleteIfExists(part) }
                    .onFailure { cleanup ->
                        applog.AppLog.w("浏览器") { "下载临时文件清理失败（$part）: ${cleanup.message}" }
                    }
                item = transitionDownload(item, DownloadState.CANCELLED).copy(error = "用户取消")
            } catch (e: Exception) {
                runCatching { Files.deleteIfExists(part) }
                    .onFailure { cleanup ->
                        applog.AppLog.w("浏览器") { "下载临时文件清理失败（$part）: ${cleanup.message}" }
                    }
                item = if (item.state == DownloadState.RUNNING) {
                    transitionDownload(item, DownloadState.FAILED).copy(error = e.message ?: e.javaClass.simpleName)
                } else {
                    item.copy(error = e.message ?: e.javaClass.simpleName)
                }
            } finally {
                cancelled.remove(item.id)
                store.upsertDownload(item); onUpdate(item)
            }
        }
        return item
    }

    fun cancel(id: String) {
        cancelled += id
    }
}
