package web

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import yao.UserWarnings

/**
 * 审计日志轮转：单文件超过上限时滚动为 .1/.2/…，保留份数可配。
 * 轮转或写入失败显式提示（UserWarnings + stderr），不静默丢审计。
 * 线程安全：同一 sink 实例内同步执行。
 */
class RotatingAuditSink(
    private val file: Path,
    private val maxBytes: Long,
    private val keep: Int,
    private val label: String,
    private val onFailure: (String) -> Unit = { message ->
        // UserWarnings 内部已走统一日志入口，不再另写 stderr 旁路。
        UserWarnings.postOnce("audit-rotation-$label", message)
    },
) : (String) -> Unit {

    override fun invoke(line: String) {
        synchronized(this) {
            runCatching {
                Files.createDirectories(file.parent)
                if (maxBytes > 0 && Files.exists(file) && Files.size(file) >= maxBytes) {
                    rotate()
                }
                Files.writeString(
                    file, line + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                )
            }.onFailure {
                onFailure("$label 审计日志写入/轮转失败（${file.fileName}）: ${it.message}")
            }
        }
    }

    /** file -> file.1 -> file.2 …，超过 keep 的最旧一份删除。keep<=0 表示不保留历史。 */
    internal fun rotate() {
        if (keep <= 0) {
            Files.deleteIfExists(file)
            return
        }
        Files.deleteIfExists(rotated(keep))
        for (index in keep - 1 downTo 1) {
            val source = rotated(index)
            if (Files.exists(source)) {
                Files.move(source, rotated(index + 1), StandardCopyOption.REPLACE_EXISTING)
            }
        }
        if (Files.exists(file)) {
            Files.move(file, rotated(1), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun rotated(index: Int): Path =
        file.resolveSibling("${file.fileName}.$index")
}
