package browser

import platform.DisplaySession
import platform.HostOs
import platform.displaySession
import platform.findOnPath
import platform.hostOs
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import ui.uiText

/**
 * 原生 WebView 引擎探测与宿主进程。
 *
 * 许可证口径（零捆绑）：不打包任何浏览器二进制或第三方库。
 * - Windows：调用系统已安装的 Microsoft Edge WebView2 Runtime
 *   （微软专有运行时，系统组件；WebView2 SDK 本身 BSD-3-Clause，
 *   本应用不捆绑 SDK 也不捆绑运行时）。
 * - Linux：经 python3-gi 动态调用系统 WebKitGTK
 *   （LGPL-2.1-or-later 与 BSD 条款的系统库，动态链接系统组件，
 *   不随包分发；GTK 同为 LGPL 系统库）。
 * 探测不到运行时显式回退外部浏览器并提示，不静默降级为占位渲染。
 */
sealed interface NativeEngine {
    val label: String

    /** Linux WebKitGTK：python3 + gi.repository.WebKit2 宿主进程，JSON 行协议。 */
    data class WebKitGtk(val python: String) : NativeEngine {
        override val label: String = "WebKitGTK（系统库）"
    }

    /**
     * Windows 宿主：以 Edge 应用窗口打开（独立窗口，非进程内嵌）。
     * 只有 Edge、没检测到 WebView2 Runtime 时 label 不虚报 Runtime。
     */
    data class WebView2(val runtimeDir: String, val edgeExe: String?) : NativeEngine {
        override val label: String
            get() = if (runtimeDir.isBlank()) {
                "Microsoft Edge 应用窗口（未检测到 WebView2 Runtime）"
            } else {
                "Microsoft Edge 应用窗口（WebView2 Runtime 已安装）"
            }
    }

    /** 无可用原生引擎：调用方显式提示并回退外部浏览器。 */
    data class Unavailable(val reason: String) : NativeEngine {
        override val label: String = "无原生引擎"
    }
}

/** 纯判定：给定探测事实决定引擎（单测覆盖回退判定，不依赖真机）。 */
fun decideNativeEngine(
    os: HostOs,
    session: DisplaySession,
    python3: String?,
    webkitLibs: List<String>,
    webView2RuntimeDir: String?,
    edgeExe: String?,
): NativeEngine = when (os) {
    HostOs.LINUX -> when {
        session == DisplaySession.HEADLESS ->
            NativeEngine.Unavailable("无图形会话（DISPLAY/WAYLAND_DISPLAY 均未设置），内嵌浏览器不可用")
        python3.isNullOrBlank() ->
            NativeEngine.Unavailable("未找到 python3，无法启动 WebKitGTK 宿主（请安装 python3 与 python3-gi）")
        webkitLibs.isEmpty() ->
            NativeEngine.Unavailable("未找到系统 WebKitGTK 库（libwebkit2gtk），请安装 webkit2gtk 与 gir1.2-webkit2-4.1")
        else -> NativeEngine.WebKitGtk(python3)
    }
    HostOs.WINDOWS -> when {
        webView2RuntimeDir.isNullOrBlank() && edgeExe.isNullOrBlank() ->
            NativeEngine.Unavailable("未检测到 Microsoft Edge WebView2 Runtime，请安装 WebView2 Runtime 或使用外部浏览器")
        else -> NativeEngine.WebView2(webView2RuntimeDir.orEmpty(), edgeExe)
    }
    else -> NativeEngine.Unavailable("当前平台（$os）暂无原生 WebView 适配，使用外部浏览器")
}

private fun linuxWebKitLibs(): List<String> {
    val dirs = listOf(
        "/usr/lib/x86_64-linux-gnu", "/usr/lib/aarch64-linux-gnu",
        "/usr/lib64", "/usr/lib", "/usr/local/lib",
    )
    val names = listOf(
        "libwebkit2gtk-4.1.so.0", "libwebkit2gtk-4.0.so.0",
        "libwebkitgtk-6.0.so.4", "libwebkit2gtk-4.1.so", "libwebkit2gtk-4.0.so",
    )
    return dirs.flatMap { dir -> names.map { "$dir/$it" } }.filter { File(it).exists() }
}

/**
 * 版本目录名比较：按点分段逐段数值比较（字典序会把 9.x 排到
 * 100.x 前面）；非数值段按 0 处理，同值再按名字稳定排序。
 */
internal fun compareVersionNames(a: String, b: String): Int {
    val pa = a.split('.').map { it.takeWhile(Char::isDigit).toLongOrNull() ?: 0L }
    val pb = b.split('.').map { it.takeWhile(Char::isDigit).toLongOrNull() ?: 0L }
    for (i in 0 until maxOf(pa.size, pb.size)) {
        val cmp = (pa.getOrElse(i) { 0L }).compareTo(pb.getOrElse(i) { 0L })
        if (cmp != 0) return cmp
    }
    return a.compareTo(b)
}

/** 从候选版本目录名里挑最新（数值比较，不用字典序）。 */
internal fun pickLatestVersionName(names: List<String>): String? =
    names.maxWithOrNull { a, b -> compareVersionNames(a, b) }

private fun windowsWebView2RuntimeDir(env: (String) -> String? = System::getenv): String? {
    val roots = listOfNotNull(
        env("ProgramFiles(x86)"), env("ProgramFiles"), env("LOCALAPPDATA"),
    )
    for (root in roots) {
        val base = File(root, "Microsoft/EdgeWebView/Application")
        val candidates = base.listFiles()
            ?.filter { it.isDirectory && File(it, "msedgewebview2.exe").exists() }
            .orEmpty()
        val latest = pickLatestVersionName(candidates.map { it.name }) ?: continue
        return File(base, latest).path
    }
    return null
}

private fun windowsEdgeExe(env: (String) -> String? = System::getenv): String? {
    val roots = listOfNotNull(env("ProgramFiles(x86)"), env("ProgramFiles"), env("LOCALAPPDATA"))
    for (root in roots) {
        val exe = File(root, "Microsoft/Edge/Application/msedge.exe")
        if (exe.exists()) return exe.path
    }
    return null
}

/** 实机探测（文件存在性，不启动进程）。 */
fun probeNativeEngine(): NativeEngine {
    val os = hostOs()
    return decideNativeEngine(
        os = os,
        session = displaySession(os),
        python3 = if (os == HostOs.LINUX) findOnPath("python3") else null,
        webkitLibs = if (os == HostOs.LINUX) linuxWebKitLibs() else emptyList(),
        webView2RuntimeDir = if (os == HostOs.WINDOWS) windowsWebView2RuntimeDir() else null,
        edgeExe = if (os == HostOs.WINDOWS) windowsEdgeExe() else null,
    )
}

/**
 * Linux WebKitGTK 宿主脚本（自有实现，运行时写入 .yao 后以 python3 启动）。
 * 协议：stdin 每行一条 JSON 命令，stdout 每行一条 JSON 事件/响应。
 * 命令：navigate/back/forward/reload/find/zoom/text/title/close。
 * 下载请求经事件上报主进程，由 DownloadManager 统一落盘。
 */
internal val WEBKIT_HOST_SCRIPT = """
import sys, json
try:
    import gi
    gi.require_version('Gtk', '3.0')
    try:
        gi.require_version('WebKit2', '4.1')
    except Exception:
        gi.require_version('WebKit2', '4.0')
    from gi.repository import Gtk, WebKit2, GLib
except Exception as e:
    print(json.dumps({'event': 'fatal', 'error': 'WebKitGTK 不可用: %s' % e}), flush=True)
    sys.exit(2)

def emit(obj):
    sys.stdout.write(json.dumps(obj, ensure_ascii=False) + '\n')
    sys.stdout.flush()

win = Gtk.Window(title='Yao 浏览器')
win.set_default_size(1100, 760)
view = WebKit2.WebView()
settings = view.get_settings()
settings.set_property('enable-javascript', True)
settings.set_property('enable-developer-extras', False)
win.add(view)

def on_title(_v, _p):
    emit({'event': 'title', 'title': view.get_title() or '', 'url': view.get_uri() or ''})
def on_uri(_v, _p):
    emit({'event': 'navigated', 'url': view.get_uri() or '', 'title': view.get_title() or ''})
def on_load(_v, event):
    if event == WebKit2.LoadEvent.FINISHED:
        emit({'event': 'loaded', 'url': view.get_uri() or '', 'title': view.get_title() or ''})
def on_download(_ctx, download):
    req = download.get_request()
    emit({'event': 'download', 'url': req.get_uri() or ''})
    download.cancel()
    return True
view.connect('notify::title', on_title)
view.connect('notify::uri', on_uri)
view.connect('load-changed', on_load)
try:
    view.get_context().connect('download-started', on_download)
except Exception:
    pass
win.connect('destroy', lambda _w: (emit({'event': 'closed'}), Gtk.main_quit()))

def handle(cmd):
    action = cmd.get('action')
    if action == 'navigate':
        view.load_uri(cmd.get('url', 'about:blank'))
    elif action == 'back':
        view.go_back()
    elif action == 'forward':
        view.go_forward()
    elif action == 'reload':
        view.reload()
    elif action == 'show':
        win.show_all()
        win.present()
    elif action == 'hide':
        win.hide()
    elif action == 'zoom':
        view.set_zoom_level(float(cmd.get('zoom', 1.0)))
    elif action == 'find':
        controller = view.get_find_controller()
        controller.search(cmd.get('query', ''), WebKit2.FindOptions.CASE_INSENSITIVE, 500)
        emit({'event': 'find', 'query': cmd.get('query', '')})
    elif action == 'text':
        def done(_v, result):
            try:
                value = view.run_javascript_finish(result)
                text = value.get_js_value().to_string() if value else ''
            except Exception as e:
                text = ''
                emit({'event': 'text', 'id': cmd.get('id'), 'error': str(e), 'text': ''})
                return
            emit({'event': 'text', 'id': cmd.get('id'), 'url': view.get_uri() or '',
                  'title': view.get_title() or '', 'text': text[:20000]})
        view.run_javascript(
            "document.body ? document.body.innerText : ''", None, done)
    elif action == 'close':
        Gtk.main_quit()
        return False
    return True

def on_stdin(_ch, _cond):
    line = sys.stdin.readline()
    if not line:
        Gtk.main_quit()
        return False
    try:
        cmd = json.loads(line)
    except Exception:
        return True
    return handle(cmd)

GLib.io_add_watch(sys.stdin, GLib.IO_IN, on_stdin)
win.show_all()
emit({'event': 'ready'})
Gtk.main()
""".trimIndent()

/**
 * 原生浏览器宿主进程（单页签一进程，页签切换由界面层管理多个宿主）。
 * Linux 走 WebKitGTK JSON 协议；Windows 以 Edge 应用窗口打开
 * （WebView2 Runtime 驱动），命令面降级为导航/关闭并明示。
 */
class NativeBrowserHost(
    private val engine: NativeEngine,
    private val workDir: Path,
    private val onEvent: (Map<String, String>) -> Unit = {},
) {
    @Volatile
    private var process: Process? = null
    @Volatile
    var lastError: String = ""
        private set

    val isRunning: Boolean get() = process?.isAlive == true

    fun open(url: String): Result<Unit> {
        val normalized = normalizeBrowserUrl(url)
            ?: return Result.failure(IllegalArgumentException("地址不合法（只认 http/https）: $url"))
        return when (val e = engine) {
            is NativeEngine.Unavailable -> Result.failure(IllegalStateException(e.reason))
            is NativeEngine.WebKitGtk -> openWebKit(e, normalized)
            is NativeEngine.WebView2 -> openEdgeApp(e, normalized)
        }
    }

    private fun openWebKit(engine: NativeEngine.WebKitGtk, url: String): Result<Unit> {
        if (isRunning) {
            sendCommand(mapOf("action" to "navigate", "url" to url))
            return Result.success(Unit)
        }
        return runCatching {
            Files.createDirectories(workDir)
            val script = workDir.resolve("webkit-host.py")
            Files.writeString(script, WEBKIT_HOST_SCRIPT)
            val proc = ProcessBuilder(engine.python, script.toString())
                .redirectErrorStream(false)
                .start()
            process = proc
            val ready = CountDownLatch(1)
            val startupError = AtomicReference<String?>(null)
            Thread {
                try {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                        val event = parseHostEvent(line)
                        when (event?.get("event")) {
                            "ready" -> ready.countDown()
                            "fatal" -> {
                                startupError.set(event["error"].orEmpty().ifBlank { uiText("WebKitGTK 宿主启动失败") })
                                ready.countDown()
                            }
                        }
                        event?.let(onEvent)
                    }
                } finally {
                    ready.countDown()
                }
            }.apply { isDaemon = true; start() }
            Thread {
                proc.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                    lastError = line.take(500)
                }
            }.apply { isDaemon = true; start() }
            if (!ready.await(10, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                throw IllegalStateException(uiText("WebKitGTK 宿主启动超时，未收到 ready 事件"))
            }
            startupError.get()?.let { error ->
                proc.destroyForcibly()
                throw IllegalStateException(error)
            }
            check(proc.isAlive) { uiText("WebKitGTK 宿主已退出，未收到 ready 事件") }
            sendCommand(mapOf("action" to "navigate", "url" to url)).getOrThrow()
        }.onFailure { lastError = it.message.orEmpty() }
    }

    private fun openEdgeApp(engine: NativeEngine.WebView2, url: String): Result<Unit> {
        val exe = engine.edgeExe
            ?: return Result.failure(
                IllegalStateException(
                    "检测到 WebView2 Runtime（${engine.runtimeDir}）但未找到 Edge 可执行文件，" +
                        "请用外部浏览器打开",
                ),
            )
        return runCatching {
            Files.createDirectories(workDir)
            val profile = workDir.resolve("edge-profile")
            Files.createDirectories(profile)
            process = ProcessBuilder(
                exe,
                "--app=$url",
                "--user-data-dir=$profile",
                "--no-first-run",
            ).start()
        }.onFailure { lastError = it.message.orEmpty() }
    }

    /** 向宿主发命令；Windows 应用窗口不支持进程内命令时显式失败。 */
    fun sendCommand(command: Map<String, String>): Result<Unit> {
        // 先查命令支持再查进程：不支持的命令即使宿主没起也报不支持，
        // 不误导成「先打开页面就能用」。
        if (engine is NativeEngine.WebView2) {
            return Result.failure(
                IllegalStateException("Windows Edge 应用窗口模式不支持进程内命令（${command["action"]}），请在窗口内操作或用 CDP 桥"),
            )
        }
        if (engine is NativeEngine.Unavailable) {
            return Result.failure(IllegalStateException(engine.reason))
        }
        val proc = process
        if (proc == null || !proc.isAlive) {
            return Result.failure(IllegalStateException("原生浏览器宿主未运行"))
        }
        return runCatching {
            val json = command.entries.joinToString(",", "{", "}") { (k, v) ->
                "\"${escapeJson(k)}\":\"${escapeJson(v)}\""
            }
            proc.outputStream.bufferedWriter(Charsets.UTF_8).apply {
                write(json); newLine(); flush()
            }
        }
    }

    fun close() {
        runCatching { sendCommand(mapOf("action" to "close")) }
        process?.destroy()
        process = null
    }

    companion object {
        fun escapeJson(s: String): String = s
            .replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")

        /** 解析宿主事件行（扁平 JSON 字符串字段），非法行返回 null。 */
        fun parseHostEvent(line: String): Map<String, String>? {
            val obj = runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(line)
                    as? kotlinx.serialization.json.JsonObject
            }.getOrNull() ?: return null
            return obj.mapValues { (_, v) ->
                (v as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNullSafe().orEmpty()
            }
        }
    }
}

private fun kotlinx.serialization.json.JsonPrimitive.contentOrNullSafe(): String? =
    runCatching { content }.getOrNull()
