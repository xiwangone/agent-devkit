package media

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import yao.CorruptFileBackup
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 媒体生成任务登记：`.yao/media-tasks.json` 记录每次提交的状态流转，
 * 供进度查询（media_task_status）与事后排查。只记元信息，不记密钥与签名地址。
 */
@Serializable
data class MediaTaskRecord(
    val taskId: String,
    val kind: String,
    val provider: String,
    val model: String,
    val status: String,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val files: List<String> = emptyList(),
    val error: String? = null,
    val statusHistory: List<String> = emptyList(),
)

@Serializable
private data class MediaTaskFile(val tasks: List<MediaTaskRecord> = emptyList())

class MediaTaskRegistry(private val file: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    @Synchronized
    fun list(limit: Int = 20): List<MediaTaskRecord> =
        load().sortedByDescending { it.updatedAtMillis }.take(limit.coerceIn(1, 200))

    @Synchronized
    fun find(taskId: String): MediaTaskRecord? = load().firstOrNull { it.taskId == taskId }

    /** 记录一次状态流转：新任务建档，已有任务更新状态与历史（同状态不重复记）。 */
    @Synchronized
    fun record(
        taskId: String,
        kind: String,
        provider: String,
        model: String,
        status: String,
        files: List<String> = emptyList(),
        error: String? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ): MediaTaskRecord {
        val tasks = load().toMutableList()
        val index = tasks.indexOfFirst { it.taskId == taskId }
        val record = if (index < 0) {
            MediaTaskRecord(
                taskId = taskId, kind = kind, provider = provider, model = model,
                status = status, createdAtMillis = nowMillis, updatedAtMillis = nowMillis,
                files = files, error = error, statusHistory = listOf(status),
            ).also { tasks += it }
        } else {
            val old = tasks[index]
            old.copy(
                status = status,
                updatedAtMillis = nowMillis,
                files = files.ifEmpty { old.files },
                error = error ?: old.error,
                statusHistory = if (old.statusHistory.lastOrNull() == status) {
                    old.statusHistory
                } else {
                    old.statusHistory + status
                },
            ).also { tasks[index] = it }
        }
        save(tasks.takeLast(MAX_RECORDS))
        return record
    }

    private fun load(): List<MediaTaskRecord> {
        if (!Files.exists(file)) return emptyList()
        return runCatching {
            json.decodeFromString<MediaTaskFile>(Files.readString(file)).tasks
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, LABEL, cause = error)
            emptyList()
        }
    }

    private fun save(tasks: List<MediaTaskRecord>) {
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".media-tasks.json.tmp")
        Files.writeString(tmp, json.encodeToString(MediaTaskFile.serializer(), MediaTaskFile(tasks)))
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val LABEL = "媒体任务登记"
        private const val MAX_RECORDS = 200
    }
}
