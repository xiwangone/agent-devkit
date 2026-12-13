package release

import FileSystemWorkspaceIO
import YaoConfig
import web.maskSensitiveText
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 崩溃日志收集：未捕获异常落盘工作区 .yao/crash/（时间/版本/线程/堆栈），
 * 落盘与导出都过统一遮罩入口 [maskSensitiveText]；设置页可查看/导出/清空。
 * 处理器链式调用原处理器，不吞异常、不改变进程退出行为。
 */
object CrashLog {
    private const val KEEP_FILES = 20
    private val stampFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")

    fun defaultDir(): Path =
        FileSystemWorkspaceIO.defaultRoot().resolve(".yao/crash")

    /** 安装未捕获异常处理器；重复安装只生效一次。 */
    @Volatile
    private var installed = false

    @Synchronized
    fun install(dir: Path = defaultDir()) {
        if (installed) return
        installed = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { record(dir, thread.name, error) }
                .onFailure { failure ->
                    System.err.println(
                        "崩溃日志落盘失败: ${failure.javaClass.simpleName}: ${failure.message}",
                    )
                }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                System.err.println(
                    "未捕获异常（线程 ${thread.name}）: " +
                        "${error.javaClass.name}: ${error.message}",
                )
                error.printStackTrace()
            }
        }
    }

    /** 写一条崩溃记录并返回文件；内容落盘前已遮罩。 */
    fun record(
        dir: Path,
        threadName: String,
        error: Throwable,
        version: String = YaoConfig.VERSION,
        now: Instant = Instant.now(),
    ): Path {
        Files.createDirectories(dir)
        val stack = StringWriter().also { writer ->
            error.printStackTrace(PrintWriter(writer))
        }.toString()
        val text = buildString {
            appendLine("time: $now")
            appendLine("version: $version")
            appendLine("thread: $threadName")
            appendLine("error: ${error.javaClass.name}: ${error.message}")
            appendLine("--- stack ---")
            append(stack)
        }
        val stamp = LocalDateTime.ofInstant(now, java.time.ZoneId.systemDefault())
            .format(stampFormat)
        var candidate = dir.resolve("crash-$stamp.log")
        var suffix = 2
        while (Files.exists(candidate)) {
            candidate = dir.resolve("crash-$stamp-$suffix.log")
            suffix++
        }
        Files.writeString(candidate, maskSensitiveText(text))
        rotate(dir)
        return candidate
    }

    /** 崩溃文件清单（新到旧）。目录不存在返回空表。 */
    fun list(dir: Path = defaultDir()): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { stream ->
            stream.filter { it.fileName.toString().startsWith("crash-") }
                .toList()
                .sortedByDescending { runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0L) }
        }
    }

    /** 读取一条崩溃记录（展示前再遮罩一遍兜底）。 */
    fun readMasked(file: Path): String = maskSensitiveText(Files.readString(file))

    /**
     * 导出全部崩溃记录为一个遮罩版文本文件；无记录时显式抛错，
     * 不生成空文件冒充导出成功。返回导出文件路径。
     */
    fun exportMasked(dir: Path, destFile: Path): Path {
        val files = list(dir)
        require(files.isNotEmpty()) { "暂无崩溃日志可导出" }
        val text = files.joinToString("\n\n") { file ->
            "===== ${file.fileName} =====\n" + readMasked(file)
        }
        destFile.parent?.let { Files.createDirectories(it) }
        Files.writeString(destFile, maskSensitiveText(text))
        return destFile
    }

    /** 清空崩溃记录，返回删除份数；单份删除失败显式抛错不静默。 */
    fun clear(dir: Path = defaultDir()): Int {
        val files = list(dir)
        files.forEach { Files.delete(it) }
        return files.size
    }

    private fun rotate(dir: Path) {
        val files = list(dir)
        if (files.size > KEEP_FILES) {
            files.drop(KEEP_FILES).forEach { file ->
                runCatching { Files.deleteIfExists(file) }
                    .onFailure { error ->
                        applog.AppLog.w("崩溃日志") {
                            "旧崩溃日志轮转删除失败（${file.fileName}）: ${error.message}"
                        }
                    }
            }
        }
    }
}
