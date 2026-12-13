package applog

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import me.rerere.ai.util.isSecretKey
import me.rerere.common.android.Logging
import me.rerere.common.log.AppLogger
import yao.UserWarnings

/** 日志级别：D 高频诊断默认关，I/W/E 默认开。 */
enum class LogLevel(val code: Char) {
    D('D'), I('I'), W('W'), E('E');

    companion object {
        fun fromCode(code: Char): LogLevel = entries.firstOrNull { it.code == code } ?: I
    }
}

data class LogEntry(
    val atMillis: Long,
    val level: LogLevel,
    val module: String,
    val message: String,
) {
    fun format(): String =
        "${TIME_FORMAT.format(Instant.ofEpochMilli(atMillis))} ${level.code}/$module $message"

    companion object {
        private val TIME_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
                .withZone(ZoneId.systemDefault())
    }
}

/**
 * 自由文本脱敏：复用内核 [isSecretKey] 的敏感键口径，遮掉
 * `key=value` / `key: value` / `"key":"value"` / URL 查询参数里的
 * 敏感值，以及 Bearer 令牌与常见密钥形态（sk-…）。凭证库引用
 * （`$$名称`）不是密钥本身，保留可读。宁可多遮不可漏遮。
 */
object LogRedactor {
    private val BEARER = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-+/=]{8,}""")
    private val SK_STYLE = Regex("""\bsk-[A-Za-z0-9_\-]{8,}""")
    // key 分隔 value：value 取到空白/逗号/分号/引号/括号为止
    private val KEY_VALUE = Regex(
        """(?i)(["']?)([A-Za-z][A-Za-z0-9_\-. ]{0,40}?)\1\s*[:=]\s*(["']?)([^\s"',;\]}&]+)\3""",
    )

    // URL 查询参数先行：否则 url=...?access_token=... 会被当作 url 的值整段吞掉
    private val QUERY_PARAM = Regex("""([?&])([A-Za-z][A-Za-z0-9_\-.]*)=([^\s&#]+)""")

    fun redact(text: String): String {
        var out = QUERY_PARAM.replace(text) { match ->
            if (isSecretKey(match.groupValues[2])) {
                "${match.groupValues[1]}${match.groupValues[2]}=***"
            } else {
                match.value
            }
        }
        out = BEARER.replace(out, "Bearer ***")
        out = SK_STYLE.replace(out, "***")
        out = KEY_VALUE.replace(out) { match ->
            val key = match.groupValues[2].trim()
            val value = match.groupValues[4]
            if (isSecretKey(key) && value != "***" && !value.startsWith("$$")) {
                val quote = match.groupValues[1]
                val valueQuote = match.groupValues[3]
                "$quote$key$quote=${valueQuote}***$valueQuote"
            } else {
                match.value
            }
        }
        return out
    }
}

/** 内存环形缓冲：查看页数据源，容量封顶防无限增长。 */
class LogBuffer(private val capacity: Int = 2_000) {
    private val entries = ArrayDeque<LogEntry>()

    @Synchronized
    fun add(entry: LogEntry) {
        entries.addLast(entry)
        while (entries.size > capacity) entries.removeFirst()
    }

    @Synchronized
    fun snapshot(): List<LogEntry> = entries.toList()

    @Synchronized
    fun clear() = entries.clear()

    /** 按级别集合/模块/关键词筛选；空集合或空串表示不过滤。 */
    fun filter(
        levels: Set<LogLevel> = emptySet(),
        module: String = "",
        keyword: String = "",
    ): List<LogEntry> = snapshot().filter { entry ->
        (levels.isEmpty() || entry.level in levels) &&
            (module.isBlank() || entry.module.contains(module, ignoreCase = true)) &&
            (keyword.isBlank() ||
                entry.message.contains(keyword, ignoreCase = true) ||
                entry.module.contains(keyword, ignoreCase = true))
    }

    @Synchronized
    fun modules(): List<String> = entries.map { it.module }.distinct().sorted()
}

/**
 * 桌面统一日志入口：内核 [AppLogger] 的 sink 落到这里。
 *
 * - 级别过滤最先：D 级关时在 [AppLogger] 入口即丢弃，懒求值版
 *   连消息拼接都不做；这里再兜一层。
 * - 入缓冲/落盘前统一脱敏（[LogRedactor]）。
 * - 落盘走单线程异步队列 + 缓冲写，热路径不做同步 IO；
 *   文件按大小轮转（复用审计轮转口径：1MB × 保留 3 份）。
 * - 写盘失败显式提示一次（UserWarnings），不静默、不阻断调用方。
 */
object AppLog {
    val buffer = LogBuffer()

    @Volatile
    private var logFile: Path? = null

    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "yao-log-writer").apply { isDaemon = true }
    }
    private val failureReported = AtomicBoolean(false)
    private val installed = AtomicBoolean(false)

    /** 安装为内核日志 sink 并指定落盘文件；重复调用只更新文件路径。 */
    fun install(file: Path) {
        logFile = file
        if (installed.compareAndSet(false, true)) {
            AppLogger.install(object : AppLogger.Sink {
                override fun d(tag: String, message: String) = log(LogLevel.D, tag, message)
                override fun i(tag: String, message: String) = log(LogLevel.I, tag, message)
                override fun w(tag: String, message: String) = log(LogLevel.W, tag, message)
                override fun w(tag: String, message: String, tr: Throwable?) =
                    log(LogLevel.W, tag, withTrace(message, tr))
                override fun e(tag: String, message: String) = log(LogLevel.E, tag, message)
                override fun e(tag: String, message: String, tr: Throwable?) =
                    log(LogLevel.E, tag, withTrace(message, tr))
            })
        }
    }

    /**
     * 应用设置开关：D 级诊断与请求日志都默认关、开关持久化在设置文件；
     * 环境变量 YAO_DEBUG_LOG=1 仍可强制打开请求日志（排查用）。
     */
    fun applySettings(debugLogEnabled: Boolean, requestLogEnabled: Boolean) {
        AppLogger.debugEnabled = debugLogEnabled
        Logging.debugLogging =
            requestLogEnabled || System.getenv("YAO_DEBUG_LOG") == "1"
    }

    fun isEnabled(level: LogLevel): Boolean = AppLogger.isEnabled(level.code)

    /** 懒求值入口：级别被过滤时不执行 [message]。 */
    inline fun log(level: LogLevel, module: String, message: () -> String) {
        if (isEnabled(level)) log(level, module, message())
    }

    fun d(module: String, message: () -> String) = log(LogLevel.D, module, message)
    fun i(module: String, message: () -> String) = log(LogLevel.I, module, message)
    fun w(module: String, message: () -> String) = log(LogLevel.W, module, message)
    fun e(module: String, message: () -> String) = log(LogLevel.E, module, message)

    fun log(level: LogLevel, module: String, message: String) {
        if (!isEnabled(level)) return
        val entry = LogEntry(
            atMillis = System.currentTimeMillis(),
            level = level,
            module = module.ifBlank { "app" },
            message = LogRedactor.redact(message),
        )
        buffer.add(entry)
        val file = logFile ?: return
        // 异步缓冲写：调用方只入队，不等磁盘。
        writer.execute {
            runCatching { appendLine(file, entry.format()) }
                .onFailure { error ->
                    if (failureReported.compareAndSet(false, true)) {
                        UserWarnings.post(
                            "⚠️ 日志文件写入失败（${file.fileName}）: ${error.message}，" +
                                "日志仍保留在内存查看页。",
                        )
                    }
                }
        }
    }

    /** 导出遮罩版日志文本（入缓冲时已脱敏，导出再过一遍兜底）。 */
    fun exportText(entries: List<LogEntry> = buffer.snapshot()): String =
        entries.joinToString("\n") { LogRedactor.redact(it.format()) } +
            if (entries.isEmpty()) "" else "\n"

    /** 等待异步写队列排空（测试与退出前用）。 */
    fun flushForTest(timeoutMillis: Long = 5_000) {
        val latch = java.util.concurrent.CountDownLatch(1)
        writer.execute { latch.countDown() }
        latch.await(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun withTrace(message: String, tr: Throwable?): String =
        if (tr == null) message else "$message\n${tr.stackTraceToString()}"

    private const val MAX_LOG_BYTES = 1024L * 1024
    private const val KEEP_ROTATED = 3

    /** 只在写线程内调用：超限先轮转 .1/.2/.3 再追加。 */
    private fun appendLine(file: Path, line: String) {
        file.parent?.let { Files.createDirectories(it) }
        if (Files.exists(file) && Files.size(file) >= MAX_LOG_BYTES) {
            rotate(file)
        }
        Files.writeString(
            file, line + "\n",
            StandardOpenOption.CREATE, StandardOpenOption.APPEND,
        )
    }

    private fun rotate(file: Path) {
        fun rotated(index: Int): Path = file.resolveSibling("${file.fileName}.$index")
        Files.deleteIfExists(rotated(KEEP_ROTATED))
        for (index in KEEP_ROTATED - 1 downTo 1) {
            if (Files.exists(rotated(index))) {
                Files.move(
                    rotated(index), rotated(index + 1),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
        if (Files.exists(file)) {
            Files.move(file, rotated(1), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
