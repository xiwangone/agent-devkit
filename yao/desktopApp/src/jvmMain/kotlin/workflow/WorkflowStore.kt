package workflow

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import yao.CorruptFileBackup
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 工作流与运行记录的 JSON 文件存储，位于工作区 `.yao` 目录下：
 * `workflows.json` 与 `workflow-runs.json`。整表读写、原子替换
 * （临时文件 + rename）；文件损坏时原件备份为 `.corrupt-<时间戳>`
 * 并显式提示，再回退空表继续运行；备份未成功前保存拒绝覆盖原件。
 *
 * 运行记录只保留最近 [MAX_RUN_RECORDS] 条，追加时截断旧记录。
 * 线程安全：所有公开方法在同一把锁内完成读-改-写。
 */
class WorkflowStore(private val dir: Path) {

    constructor(dir: File) : this(dir.toPath())

    private val workflowsFile: Path = dir.resolve("workflows.json")
    private val runsFile: Path = dir.resolve("workflow-runs.json")

    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    /** 全部工作流，按 createdAtMillis 升序。文件不存在或损坏时返回空表。 */
    fun list(): List<DesktopWorkflow> = synchronized(lock) {
        loadWorkflowsLocked().sortedBy { it.createdAtMillis }
    }

    fun get(id: String): DesktopWorkflow? = synchronized(lock) {
        loadWorkflowsLocked().firstOrNull { it.id == id }
    }

    /** 新增或更新一条工作流（按 [DesktopWorkflow.id] 对齐已有行）。 */
    fun save(workflow: DesktopWorkflow): DesktopWorkflow = synchronized(lock) {
        val workflows = loadWorkflowsLocked().toMutableList()
        val index = workflows.indexOfFirst { it.id == workflow.id }
        if (index >= 0) workflows[index] = workflow else workflows.add(workflow)
        writeLocked(
            workflowsFile,
            WORKFLOWS_LABEL,
            json.encodeToString(ListSerializer(DesktopWorkflow.serializer()), workflows),
        )
        workflow
    }

    /** 按 id 删除；返回是否真的删掉了一行。运行记录保留不删。 */
    fun delete(id: String): Boolean = synchronized(lock) {
        val workflows = loadWorkflowsLocked().toMutableList()
        val removed = workflows.removeAll { it.id == id }
        if (removed) {
            writeLocked(
                workflowsFile,
                WORKFLOWS_LABEL,
                json.encodeToString(ListSerializer(DesktopWorkflow.serializer()), workflows),
            )
        }
        removed
    }

    /** 追加一条运行记录，超出上限时截断最旧的。 */
    fun appendRun(record: WorkflowRunRecord) {
        synchronized(lock) {
            val runs = (loadRunsLocked() + record).takeLast(MAX_RUN_RECORDS)
            writeLocked(
                runsFile,
                RUNS_LABEL,
                json.encodeToString(ListSerializer(WorkflowRunRecord.serializer()), runs),
            )
        }
    }

    /** 运行记录，最新在前；[workflowId] 非空时只取该工作流的。 */
    fun listRuns(workflowId: String? = null, limit: Int = MAX_RUN_RECORDS): List<WorkflowRunRecord> =
        synchronized(lock) {
            loadRunsLocked()
                .filter { workflowId == null || it.workflowId == workflowId }
                .takeLast(limit.coerceAtLeast(0))
                .reversed()
        }

    private fun loadWorkflowsLocked(): List<DesktopWorkflow> =
        loadLocked(workflowsFile, WORKFLOWS_LABEL, DesktopWorkflow.serializer())

    private fun loadRunsLocked(): List<WorkflowRunRecord> =
        loadLocked(runsFile, RUNS_LABEL, WorkflowRunRecord.serializer())

    private fun <T> loadLocked(
        file: Path,
        label: String,
        serializer: kotlinx.serialization.KSerializer<T>,
    ): List<T> {
        if (!Files.exists(file)) return emptyList()
        return runCatching {
            val text = Files.readString(file, Charsets.UTF_8)
            if (text.isBlank()) emptyList()
            else json.decodeFromString(ListSerializer(serializer), text)
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, label, cause = error)
            emptyList()
        }
    }

    private fun writeLocked(file: Path, label: String, text: String) {
        CorruptFileBackup.guardOverwrite(file, label)
        Files.createDirectories(dir)
        val tmp = dir.resolve(".${file.fileName}.tmp")
        Files.writeString(tmp, text, Charsets.UTF_8)
        try {
            Files.move(
                tmp, file,
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val MAX_RUN_RECORDS = 200
        private const val WORKFLOWS_LABEL = "工作流表"
        private const val RUNS_LABEL = "工作流运行记录"
    }
}
