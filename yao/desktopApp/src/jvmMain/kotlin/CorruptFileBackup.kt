package yao

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 面向用户的警告队列：数据文件损坏、主机密钥记录不可用等降级事件统一
 * 投递到这里，界面层定期 [drain] 并显式展示；同时写一行 stderr 日志。
 * 警告文本只含文件名与错误类型，不含文件内容与密钥材料。
 */
object UserWarnings {
    private val queue = ConcurrentLinkedQueue<String>()
    private val seenOnce = ConcurrentHashMap.newKeySet<String>()

    fun post(message: String) {
        // 统一走日志入口（缓冲/落盘/脱敏）；界面层另从队列显式展示。
        applog.AppLog.w("警告") { message }
        queue.add(message)
    }

    /** 同一 key 只提示一次，避免重复读取同一损坏文件时刷屏。 */
    fun postOnce(key: String, message: String) {
        if (seenOnce.add(key)) post(message)
    }

    /** 取走全部待展示警告（界面层调用）。 */
    fun drain(): List<String> {
        val out = mutableListOf<String>()
        while (true) out.add(queue.poll() ?: break)
        return out
    }
}

/** 一次损坏处理的结果：备份落点（失败为 null）与已投递的警告文本。 */
data class CorruptBackupResult(
    val backup: Path?,
    val message: String,
)

/**
 * 数据文件损坏的统一处理：原件复制为同目录下
 * `<文件名>.corrupt-<时间戳>` 备份，再经 [UserWarnings] 显式提示，
 * 调用方随后回退到默认/空数据继续运行，不拒绝启动或连接。
 *
 * 同一损坏内容（按路径+大小+修改时间+内容摘要识别）只备份与提示一次，
 * 重复读取不会堆备份。备份失败时登记为待处理：[guardOverwrite] 会在
 * 保存覆盖原件前重试备份，仍失败则抛错拒绝覆盖，避免损坏原件被
 * 静默冲掉后无从恢复。
 */
object CorruptFileBackup {
    private val handled = ConcurrentHashMap<String, CorruptBackupResult>()
    private val warned = ConcurrentHashMap.newKeySet<String>()
    private val pendingUnbacked = ConcurrentHashMap<String, String>()
    private val timestampFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")

    fun backupAndWarn(
        file: Path,
        label: String,
        cause: Throwable? = null,
        detail: String? = null,
        fallback: String = "已回退到默认/空数据继续运行",
    ): CorruptBackupResult {
        val key = fingerprint(file)
        handled[key]?.let { return it }
        val reason = detail ?: cause?.let {
            "${it.javaClass.simpleName}: ${it.message?.replace(Regex("\\s+"), " ")?.take(160)}"
        } ?: "内容无法解析"
        val backup = runCatching { copyToBackup(file) }.getOrNull()
        val message = if (backup != null) {
            pendingUnbacked.remove(canonical(file))
            "⚠️ $label 损坏或不可读（${file.fileName}：$reason）。" +
                "原件已备份为 ${backup.fileName}，$fallback；" +
                "请检查备份文件，修复后可改回原名恢复。"
        } else {
            pendingUnbacked[canonical(file)] = label
            "⚠️ $label 损坏或不可读（${file.fileName}：$reason），且备份失败。" +
                "原件未被覆盖，$fallback；保存将被拒绝，直到备份成功或手动处理该文件。"
        }
        val result = CorruptBackupResult(backup, message)
        if (backup != null) handled[key] = result
        if (warned.add(key)) UserWarnings.post(message)
        return result
    }

    fun backupAndWarn(
        file: File,
        label: String,
        cause: Throwable? = null,
        detail: String? = null,
        fallback: String = "已回退到默认/空数据继续运行",
    ): CorruptBackupResult = backupAndWarn(file.toPath(), label, cause, detail, fallback)

    /** 该文件是否存在尚未成功备份的损坏原件。 */
    fun isPendingUnbacked(file: Path): Boolean = pendingUnbacked.containsKey(canonical(file))

    /**
     * 保存覆盖原件前的守卫：损坏原件未备份时重试备份，仍失败抛
     * [IOException] 拒绝覆盖；无待处理损坏时直接放行。
     */
    fun guardOverwrite(file: Path, label: String) {
        if (!isPendingUnbacked(file)) return
        val backup = runCatching { copyToBackup(file) }.getOrNull()
        if (backup == null) {
            throw IOException(
                "$label 的损坏原件（${file.fileName}）尚未成功备份，拒绝覆盖；" +
                    "请手动复制该文件留存后再保存。"
            )
        }
        pendingUnbacked.remove(canonical(file))
        UserWarnings.post(
            "⚠️ $label 的损坏原件已备份为 ${backup.fileName}，本次保存将覆盖原件。"
        )
    }

    /** 同 [guardOverwrite]，但失败时返回 false 而不抛错（连接类路径用）。 */
    fun tryGuardOverwrite(file: Path, label: String): Boolean =
        runCatching { guardOverwrite(file, label) }.isSuccess

    private fun copyToBackup(file: Path): Path {
        val parent = file.toAbsolutePath().parent
            ?: throw IOException("no parent directory for $file")
        val stamp = LocalDateTime.now().format(timestampFormat)
        var candidate = parent.resolve("${file.fileName}.corrupt-$stamp")
        var suffix = 2
        while (Files.exists(candidate)) {
            candidate = parent.resolve("${file.fileName}.corrupt-$stamp-$suffix")
            suffix++
        }
        Files.copy(file, candidate, StandardCopyOption.COPY_ATTRIBUTES)
        return candidate
    }

    private fun canonical(file: Path): String =
        runCatching { file.toFile().canonicalPath }.getOrElse { file.toAbsolutePath().toString() }

    private fun fingerprint(file: Path): String {
        val size = runCatching { Files.size(file) }.getOrDefault(-1L)
        val modified = runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(-1L)
        val digest = runCatching {
            MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
                .joinToString("") { "%02x".format(it) }
        }.getOrDefault("unreadable")
        return "${canonical(file)}|$size|$modified|$digest"
    }
}
