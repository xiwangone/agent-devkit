import browser.BrowserStore
import browser.BrowserTabs
import browser.DownloadItem
import browser.DownloadState
import browser.NativeBrowserHost
import browser.NativeEngine
import browser.decideNativeEngine
import browser.downloadFileName
import browser.findInText
import browser.normalizeBrowserUrl
import browser.stepZoom
import browser.transitionDownload
import browser.uniqueTarget
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.put
import platform.DisplaySession
import platform.HostOs
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeBrowserDesktopTest {

    @Test
    fun engineFallbackDecision() {
        // Linux 无图形会话 / 无 python / 无 WebKit 库：显式不可用并给原因。
        val headless = decideNativeEngine(
            HostOs.LINUX, DisplaySession.HEADLESS, "/usr/bin/python3",
            listOf("/usr/lib/libwebkit2gtk-4.1.so.0"), null, null,
        )
        assertTrue(headless is NativeEngine.Unavailable && headless.reason.contains("图形会话"))
        val noPython = decideNativeEngine(
            HostOs.LINUX, DisplaySession.X11, null,
            listOf("/usr/lib/libwebkit2gtk-4.1.so.0"), null, null,
        )
        assertTrue(noPython is NativeEngine.Unavailable && noPython.reason.contains("python3"))
        val noLib = decideNativeEngine(
            HostOs.LINUX, DisplaySession.WAYLAND, "/usr/bin/python3",
            emptyList(), null, null,
        )
        assertTrue(noLib is NativeEngine.Unavailable && noLib.reason.contains("WebKitGTK"))
        val linuxOk = decideNativeEngine(
            HostOs.LINUX, DisplaySession.X11, "/usr/bin/python3",
            listOf("/usr/lib/libwebkit2gtk-4.1.so.0"), null, null,
        )
        assertTrue(linuxOk is NativeEngine.WebKitGtk)
        // Windows 无运行时无 Edge：不可用；有运行时：WebView2。
        val winNone = decideNativeEngine(
            HostOs.WINDOWS, DisplaySession.WINDOWS, null, emptyList(), null, null,
        )
        assertTrue(winNone is NativeEngine.Unavailable && winNone.reason.contains("WebView2"))
        val winOk = decideNativeEngine(
            HostOs.WINDOWS, DisplaySession.WINDOWS, null, emptyList(),
            "C:/Program Files (x86)/Microsoft/EdgeWebView/Application/131.0.0.0",
            "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
        )
        assertTrue(winOk is NativeEngine.WebView2)
    }

    @Test
    fun urlNormalization() {
        assertEquals("https://example.com/a", normalizeBrowserUrl("example.com/a"))
        assertEquals("http://localhost:8080/x", normalizeBrowserUrl("localhost:8080/x"))
        assertEquals("http://127.0.0.1:9222", normalizeBrowserUrl("127.0.0.1:9222"))
        assertNull(normalizeBrowserUrl("file:///etc/passwd"))
        assertNull(normalizeBrowserUrl("javascript:alert(1)"))
        assertNull(normalizeBrowserUrl("  "))
    }

    @Test
    fun bookmarksHistoryRoundTrip() {
        val dir = Files.createTempDirectory("yao-browser-test")
        val file = dir.resolve("browser.json").toFile()
        val store = BrowserStore(file)
        store.addBookmark("示例", "example.com", "工作/文档")
        store.addBookmark("示例", "https://example.com", "工作/文档") // 去重
        store.addBookmark("根目录", "https://example.org")
        assertEquals(2, store.bookmarks().size)
        assertEquals(listOf("工作/文档"), store.bookmarkFolders())
        assertFailsWith<IllegalArgumentException> { store.addBookmark("坏", "file:///etc/passwd") }

        val html = store.exportBookmarksHtml()
        assertTrue(html.contains("NETSCAPE-Bookmark-file-1"))
        assertTrue(html.contains("工作/文档"))

        val store2 = BrowserStore(dir.resolve("browser2.json").toFile())
        val (imported, skipped) = store2.importBookmarksHtml(
            html + "<DT><A HREF=\"file:///etc/passwd\">坏</A>",
        )
        assertEquals(2, imported)
        assertEquals(1, skipped)

        store.recordVisit("https://example.com/a", "标题 A")
        store.recordVisit("https://example.com/a")
        store.recordVisit("https://example.org/b", "标题 B")
        assertEquals(2, store.history().size)
        assertEquals(2, store.history("example.com").first().visits)
        assertEquals(1, store.history("标题 B").size)
        store.clearHistory()
        assertTrue(store.history().isEmpty())

        // 持久化往返：新实例读回书签。
        val reloaded = BrowserStore(file)
        assertEquals(2, reloaded.bookmarks().size)
        assertTrue(reloaded.removeBookmark(reloaded.bookmarks().first().id))
        assertEquals(1, reloaded.bookmarks().size)
    }

    @Test
    fun downloadStateMachineAndNaming() {
        val queued = DownloadItem(url = "https://example.com/a.zip", fileName = "a.zip", targetPath = "/tmp/a.zip")
        val running = transitionDownload(queued, DownloadState.RUNNING)
        val done = transitionDownload(running.copy(downloadedBytes = 50, totalBytes = 100), DownloadState.SUCCEEDED)
        assertEquals(0.5, done.progress)
        assertFailsWith<IllegalArgumentException> { transitionDownload(done, DownloadState.RUNNING) }
        assertFailsWith<IllegalArgumentException> { transitionDownload(queued, DownloadState.SUCCEEDED) }
        val cancelled = transitionDownload(running, DownloadState.CANCELLED)
        assertFailsWith<IllegalArgumentException> { transitionDownload(cancelled, DownloadState.FAILED) }
        assertNull(queued.progress)

        assertEquals("a b.zip", downloadFileName("https://example.com/files/a%20b.zip?token=x"))
        assertEquals("report.pdf", downloadFileName("https://example.com/dl", "attachment; filename=\"report.pdf\""))
        assertEquals("download", downloadFileName("https://example.com/"))
        assertEquals("evil_name", downloadFileName("https://example.com/evil%2Fname"))

        val dir = Files.createTempDirectory("yao-dl-test")
        Files.writeString(dir.resolve("a.zip"), "x")
        assertEquals("a (1).zip", uniqueTarget(dir, "a.zip").fileName.toString())
        assertEquals("b.zip", uniqueTarget(dir, "b.zip").fileName.toString())
    }

    @Test
    fun downloadManagerLocalServer() {
        // 本地 HTTP 服务验证下载落盘与进度终态（不依赖外网）。
        val server = com.sun.net.httpserver.HttpServer.create(
            java.net.InetSocketAddress("127.0.0.1", 0), 0,
        )
        val payload = ByteArray(300_000) { (it % 251).toByte() }
        server.createContext("/file.bin") { exchange ->
            exchange.responseHeaders.add("Content-Length", payload.size.toString())
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()
        try {
            val dir = Files.createTempDirectory("yao-dl-mgr")
            val store = BrowserStore(dir.resolve("browser.json").toFile())
            val manager = browser.DownloadManager(store, dir.resolve("downloads"))
            val port = server.address.port
            val item = manager.start("http://127.0.0.1:$port/file.bin")
            val deadline = System.currentTimeMillis() + 15_000
            var final = store.downloads().first { it.id == item.id }
            while (final.state == DownloadState.QUEUED || final.state == DownloadState.RUNNING) {
                assertTrue(System.currentTimeMillis() < deadline, "下载超时未终态: $final")
                Thread.sleep(50)
                final = store.downloads().first { it.id == item.id }
            }
            assertEquals(DownloadState.SUCCEEDED, final.state)
            assertEquals(payload.size.toLong(), final.downloadedBytes)
            assertTrue(Files.exists(java.nio.file.Path.of(final.targetPath)))
            assertEquals(payload.size.toLong(), Files.size(java.nio.file.Path.of(final.targetPath)))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun tabsZoomFind() {
        val tabs = BrowserTabs("https://example.com")
        tabs.open("https://example.org")
        assertEquals(2, tabs.all.size)
        assertEquals(1, tabs.activeIndex)
        tabs.activate(0)
        tabs.close(0)
        assertEquals(1, tabs.all.size)
        assertEquals("https://example.org", tabs.active.url)
        tabs.close(0) // 关掉最后一个：保留空白页签
        assertEquals(1, tabs.all.size)
        assertEquals("about:blank", tabs.active.url)

        assertEquals(1.25, stepZoom(1.1, 1))
        assertEquals(0.9, stepZoom(1.0, -1))
        assertEquals(BrowserTabs.MAX_ZOOM, stepZoom(5.0, 1))
        assertEquals(BrowserTabs.MIN_ZOOM, stepZoom(0.25, -1))
        assertEquals(5.0, tabs.setZoom(99.0))

        assertEquals(listOf(0, 4, 8), findInText("Cat cat CAT", "cat"))
        assertTrue(findInText("abc", "").isEmpty())
        assertTrue(findInText("abc", "z").isEmpty())
    }

    @Test
    fun hostEventParsingAndEmbeddedTools() = runBlocking {
        val event = NativeBrowserHost.parseHostEvent(
            "{\"event\":\"loaded\",\"url\":\"https://example.com\",\"title\":\"示例\"}",
        )
        assertEquals("loaded", event?.get("event"))
        assertEquals("示例", event?.get("title"))
        assertNull(NativeBrowserHost.parseHostEvent("not json"))

        // 无控制器时内嵌工具显式报错；CDP 默认关同样显式报错。
        val tools = browser.createBrowserTools(enabled = { false }, port = { 9222 })
        val names = tools.map { it.name }
        assertTrue("browser_open" in names && "browser_text" in names && "browser_tabs" in names)
        assertTrue("browser_cdp_tabs" in names)
        val open = tools.first { it.name == "browser_open" }
        val result = open.execute(
            kotlinx.serialization.json.buildJsonObject {
                put("url", "https://example.com")
            },
        )
        val text = (result.first() as me.rerere.ai.ui.UIMessagePart.Text).text
        assertTrue(text.contains("未接线"), text)
    }
}
