package backup

import applog.AppLog
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import yao.UserWarnings

/** 定时自动备份周期：关/每日/每周。 */
enum class AutoBackupMode(val key: String, val intervalMillis: Long) {
    OFF("off", 0),
    DAILY("daily", 24L * 60 * 60 * 1000),
    WEEKLY("weekly", 7L * 24 * 60 * 60 * 1000);

    companion object {
        fun fromKey(key: String): AutoBackupMode =
            entries.firstOrNull { it.key == key.lowercase() } ?: OFF
    }
}

data class AutoBackupResult(
    val ran: Boolean,
    val file: Path? = null,
    val deletedOld: Int = 0,
    val error: String? = null,
)

/**
 * 定时自动备份：到周期把桌面备份（复用 [DesktopBackup.export]，
 * 不加密——本地目录自用；要口令加密走手动导出）写到本地目录，
 * 按保留份数轮转删除最旧的自动备份（只删 `yao-auto-*.zip`，
 * 不碰手动备份与恢复回滚包）。失败显式提示（UserWarnings + 日志），
 * 不更新上次成功时间，下轮检查自动重试。
 */
object AutoBackup {
    private val stampFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    const val FILE_PREFIX = "yao-auto-"

    /** 是否到期：关永不到期；从未备份过（last<=0）立即到期。 */
    fun isDue(mode: AutoBackupMode, lastSuccessAt: Long, now: Long): Boolean {
        if (mode == AutoBackupMode.OFF) return false
        if (lastSuccessAt <= 0) return true
        return now - lastSuccessAt >= mode.intervalMillis
    }

    /** 自动备份目录：设置留空用工作区 .yao-backups/auto；相对路径按工作区根解析。 */
    fun resolveDir(workspaceRoot: Path, configuredDir: String): Path {
        val trimmed = configuredDir.trim()
        if (trimmed.isEmpty()) return workspaceRoot.resolve(".yao-backups/auto")
        val path = Path.of(trimmed)
        return if (path.isAbsolute) path else workspaceRoot.resolve(path)
    }

    /**
     * 到期才跑；[exporter] 可注入以便单测。成功返回文件与轮转删除数，
     * 失败返回 error 并显式提示（不抛错给调度循环）。
     */
    fun runIfDue(
        workspaceRoot: Path,
        mode: AutoBackupMode,
        lastSuccessAt: Long,
        keep: Int,
        configuredDir: String,
        includeWorkspace: Boolean,
        now: Long = System.currentTimeMillis(),
        exporter: (Path, Path, Boolean) -> BackupReport = { root, target, include ->
            DesktopBackup.export(root, target, null, include)
        },
    ): AutoBackupResult {
        if (!isDue(mode, lastSuccessAt, now)) return AutoBackupResult(ran = false)
        return runOnce(workspaceRoot, keep, configuredDir, includeWorkspace, exporter)
    }

    /** 立即跑一次（手动触发与到期共用）；失败显式提示不静默。 */
    fun runOnce(
        workspaceRoot: Path,
        keep: Int,
        configuredDir: String,
        includeWorkspace: Boolean,
        exporter: (Path, Path, Boolean) -> BackupReport = { root, target, include ->
            DesktopBackup.export(root, target, null, include)
        },
    ): AutoBackupResult {
        val dir = resolveDir(workspaceRoot, configuredDir)
        return runCatching {
            Files.createDirectories(dir)
            val target = uniqueTarget(dir)
            exporter(workspaceRoot, target, includeWorkspace)
            val deleted = rotate(dir, keep.coerceIn(1, 50))
            AppLog.i("自动备份") { "已备份到 $target，轮转删除旧份 $deleted" }
            AutoBackupResult(ran = true, file = target, deletedOld = deleted)
        }.getOrElse { error ->
            val message = "自动备份失败（目录 $dir）: ${error.message}，下轮检查会重试"
            AppLog.e("自动备份") { message }
            UserWarnings.post("⚠️ $message")
            AutoBackupResult(ran = true, error = message)
        }
    }

    /**
     * 保留最新 [keep] 份自动备份，删更旧的；只认 [FILE_PREFIX] 前缀的 zip。
     * 返回删除份数。排序按文件名时间戳（同秒后缀在后），与 mtime 无关更稳。
     */
    fun rotate(dir: Path, keep: Int): Int {
        if (!Files.isDirectory(dir)) return 0
        val files = Files.list(dir).use { stream ->
            stream.filter {
                Files.isRegularFile(it) &&
                    it.fileName.toString().startsWith(FILE_PREFIX) &&
                    it.fileName.toString().endsWith(".zip")
            }.toList()
        }.sortedByDescending { it.fileName.toString() }
        val excess = files.drop(keep.coerceAtLeast(1))
        var deleted = 0
        excess.forEach { file ->
            val result = runCatching { Files.deleteIfExists(file) }
            if (result.getOrDefault(false)) {
                deleted++
            } else {
                // 轮转删不掉不静默：旧备份会越积越多，显式提示一次。
                UserWarnings.postOnce(
                    "auto-backup-rotate-${file.fileName}",
                    "⚠️ 自动备份旧份删除失败（${file.fileName}）: " +
                        (result.exceptionOrNull()?.message ?: "文件仍存在"),
                )
            }
        }
        return deleted
    }

    private fun uniqueTarget(dir: Path): Path {
        val stamp = LocalDateTime.now().format(stampFormat)
        var candidate = dir.resolve("$FILE_PREFIX$stamp.zip")
        var suffix = 2
        while (Files.exists(candidate)) {
            candidate = dir.resolve("$FILE_PREFIX$stamp-$suffix.zip")
            suffix++
        }
        return candidate
    }
}
