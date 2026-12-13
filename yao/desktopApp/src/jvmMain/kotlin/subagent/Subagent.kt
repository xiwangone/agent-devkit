package subagent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * 子代理：主代理派独立上下文的子任务（工具子集、并发上限可配），
 * 进度以任务卡片呈现，结果回主会话汇总。审批口径与主代理一致：
 * 子代理工具调用走同一审批门，特殊单次工具不因会话允许/YOLO 放行；
 * 无审批门接线（无头/无人值守）时需审批的工具显式拒绝，不绕过。
 * 子代理工具集永远不含 subagent_spawn 本身（只派一层，防递归派发）。
 */

enum class SubagentStatus(val label: String) {
    QUEUED("排队中"),
    RUNNING("运行中"),
    SUCCEEDED("成功"),
    FAILED("失败"),
    CANCELLED("已取消"),
}

data class SubagentTask(
    val id: String,
    val title: String,
    val prompt: String,
    /** 请求的工具子集；空表示默认子集（全部工具除派发工具本身）。 */
    val requestedTools: List<String> = emptyList(),
    val status: SubagentStatus = SubagentStatus.QUEUED,
    val createdAt: Long = System.currentTimeMillis(),
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    /** 进度说明：最近一步/最近工具名，界面卡片展示。 */
    val progress: String = "",
    /** 结果摘要（成功时子代理收尾文本，封顶）。 */
    val summary: String = "",
    /** 失败原因（显式报错，不吞）。 */
    val error: String = "",
) {
    fun elapsedMs(now: Long = System.currentTimeMillis()): Long =
        ((finishedAt ?: now) - (startedAt ?: createdAt)).coerceAtLeast(0)
}

data class SubagentRequest(
    val title: String,
    val prompt: String,
    val tools: List<String> = emptyList(),
)

/** 子任务上限：单次派发条数封顶，防一次派太多把并发与费用打爆。 */
const val MAX_SUBAGENT_TASKS = 8
const val MAX_SUBAGENT_SUMMARY_CHARS = 4000
const val SUBAGENT_SPAWN_TOOL = "subagent_spawn"

/**
 * 工具子集解析：请求为空取默认子集；请求非空取交集，未知工具名
 * 显式报错（不静默忽略拼写错误）。派发工具本身与被助手停用的工具
 * 永远排除——子代理不能绕过主代理的工具开关。
 */
fun resolveSubagentTools(
    available: List<Tool>,
    requested: List<String>,
    toolEnabled: (String) -> Boolean = { true },
): List<Tool> {
    val eligible = available.filter {
        it.name != SUBAGENT_SPAWN_TOOL && toolEnabled(it.name)
    }
    val names = requested.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (names.isEmpty()) return eligible
    val byName = eligible.associateBy { it.name }
    val unknown = names.filter { it !in byName }
    require(unknown.isEmpty()) {
        "子代理请求的工具不存在或已被停用: ${unknown.joinToString(", ")}"
    }
    return names.map { byName.getValue(it) }
}

/**
 * 并发闸门：上限每次现读（设置可改），排队等待的协程可取消；
 * 释放时按序唤醒等待者。纯调度逻辑可单测。
 */
class ConcurrencyGate(private val limit: () -> Int) {
    private val mutex = Mutex()
    private var running = 0
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()

    private fun effectiveLimit(): Int = limit().coerceIn(1, 32)

    suspend fun acquire() {
        val waiter = mutex.withLock {
            if (running < effectiveLimit()) {
                running++
                return
            }
            CompletableDeferred<Unit>().also { waiters.addLast(it) }
        }
        try {
            waiter.await()
        } catch (e: CancellationException) {
            mutex.withLock { waiters.remove(waiter) }
            throw e
        }
    }

    suspend fun release() {
        mutex.withLock {
            running = (running - 1).coerceAtLeast(0)
            while (running < effectiveLimit() && waiters.isNotEmpty()) {
                val next = waiters.removeFirst()
                if (next.complete(Unit)) running++
            }
        }
    }

    suspend fun runningCount(): Int = mutex.withLock { running }
}

/** 子代理执行器：装配层注入真实 agent 循环；单测注入脚本化执行器。 */
fun interface SubagentRunner {
    suspend fun run(task: SubagentTask, onProgress: (String) -> Unit): String
}

/**
 * 子代理调度器：登记任务、按并发上限执行、状态流供界面卡片订阅。
 * 失败逐项登记 error 并汇总返回，不因一项失败吞掉其余结果；
 * 整体取消时未完成任务登记已取消再重抛。
 */
class SubagentManager(
    maxConcurrent: () -> Int,
    private val runner: SubagentRunner,
) {
    private val gate = ConcurrencyGate(maxConcurrent)
    private val seq = AtomicLong(0)
    private val _tasks = MutableStateFlow<List<SubagentTask>>(emptyList())
    val tasks: StateFlow<List<SubagentTask>> = _tasks

    /** 审批门接线：界面层把主代理审批门挂进来；为空表示无人值守。 */
    @Volatile
    var approvalDecider: (suspend (UIMessagePart.Tool, Boolean) -> ToolApprovalState)? = null

    /** 助手工具开关过滤：界面层现挂，子代理子集不得绕过停用清单。 */
    @Volatile
    var toolEnabled: (String) -> Boolean = { true }

    private fun update(id: String, transform: (SubagentTask) -> SubagentTask) {
        _tasks.value = _tasks.value.map { if (it.id == id) transform(it) else it }
    }

    fun clearFinished() {
        _tasks.value = _tasks.value.filter {
            it.status == SubagentStatus.QUEUED || it.status == SubagentStatus.RUNNING
        }
    }

    /**
     * 派发一批子任务并等待全部结束，返回逐项结果（顺序与请求一致）。
     * 请求为空/超上限/提示词为空显式报错。
     */
    suspend fun spawn(requests: List<SubagentRequest>): List<SubagentTask> {
        require(requests.isNotEmpty()) { "子代理任务不能为空" }
        require(requests.size <= MAX_SUBAGENT_TASKS) {
            "单次最多派 $MAX_SUBAGENT_TASKS 个子代理（收到 ${requests.size} 个）"
        }
        requests.forEach { request ->
            require(request.prompt.isNotBlank()) { "子代理任务提示词不能为空" }
        }
        val created = requests.map { request ->
            SubagentTask(
                id = "sub-${seq.incrementAndGet()}-${UUID.randomUUID().toString().take(8)}",
                title = request.title.trim().ifBlank { request.prompt.trim().take(24) },
                prompt = request.prompt.trim(),
                requestedTools = request.tools,
            )
        }
        // 历史任务只保留最近 50 条，界面卡片不无限堆积
        _tasks.value = (_tasks.value + created).takeLast(50)
        try {
            coroutineScope {
                created.map { task ->
                    async { runOne(task) }
                }.awaitAll()
            }
        } catch (e: CancellationException) {
            created.forEach { task ->
                update(task.id) { current ->
                    if (current.status == SubagentStatus.QUEUED ||
                        current.status == SubagentStatus.RUNNING
                    ) {
                        current.copy(
                            status = SubagentStatus.CANCELLED,
                            finishedAt = System.currentTimeMillis(),
                            error = "主代理停止生成，子代理已取消",
                        )
                    } else {
                        current
                    }
                }
            }
            throw e
        }
        return created.map { task -> _tasks.value.first { it.id == task.id } }
    }

    private suspend fun runOne(task: SubagentTask) {
        gate.acquire()
        try {
            update(task.id) {
                it.copy(
                    status = SubagentStatus.RUNNING,
                    startedAt = System.currentTimeMillis(),
                    progress = "已开始",
                )
            }
            val current = _tasks.value.first { it.id == task.id }
            val summary = runner.run(current) { progress ->
                update(task.id) { it.copy(progress = progress.take(120)) }
            }
            update(task.id) {
                it.copy(
                    status = SubagentStatus.SUCCEEDED,
                    finishedAt = System.currentTimeMillis(),
                    progress = "已完成",
                    summary = summary.trim().take(MAX_SUBAGENT_SUMMARY_CHARS)
                        .ifBlank { "（子代理无收尾文本）" },
                )
            }
        } catch (e: CancellationException) {
            update(task.id) {
                it.copy(
                    status = SubagentStatus.CANCELLED,
                    finishedAt = System.currentTimeMillis(),
                    error = "已取消",
                )
            }
            throw e
        } catch (e: Exception) {
            update(task.id) {
                it.copy(
                    status = SubagentStatus.FAILED,
                    finishedAt = System.currentTimeMillis(),
                    progress = "失败",
                    error = "${e::class.simpleName}: ${e.message?.take(500)}",
                )
            }
        } finally {
            gate.release()
        }
    }
}

/** 汇总文本：逐项状态/耗时/摘要或失败原因，回主会话供主代理整合。 */
fun summarizeSubagentResults(results: List<SubagentTask>): String {
    val ok = results.count { it.status == SubagentStatus.SUCCEEDED }
    val builder = StringBuilder()
    builder.appendLine("子代理结果：$ok/${results.size} 成功")
    results.forEach { task ->
        builder.appendLine()
        builder.appendLine(
            "## [${task.status.label}] ${task.title}（${task.elapsedMs()}ms）",
        )
        when (task.status) {
            SubagentStatus.SUCCEEDED -> builder.appendLine(task.summary)
            SubagentStatus.FAILED ->
                builder.appendLine("失败原因：${task.error.ifBlank { "未知错误" }}")
            SubagentStatus.CANCELLED ->
                builder.appendLine("已取消：${task.error.ifBlank { "主代理停止" }}")
            else -> builder.appendLine("状态：${task.status.label} ${task.progress}")
        }
    }
    return builder.toString().trim()
}

private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun schema(props: Map<String, JsonObject>, required: List<String>): InputSchema.Obj =
    InputSchema.Obj(properties = JsonObject(props), required = required)

private fun JsonObject?.str(key: String): String? =
    (this?.get(key) as? JsonPrimitive)?.contentOrNull

private fun parseRequests(input: JsonElement): List<SubagentRequest> {
    val obj = input as? JsonObject ?: JsonObject(emptyMap())
    val tasks = obj["tasks"] as? JsonArray
    if (tasks != null && tasks.isNotEmpty()) {
        return tasks.map { element ->
            val item = element as? JsonObject
                ?: throw IllegalArgumentException("tasks 每项必须是对象（title/prompt/tools）")
            val tools = (item["tools"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?: emptyList()
            SubagentRequest(
                title = item.str("title").orEmpty(),
                prompt = item.str("prompt").orEmpty(),
                tools = tools,
            )
        }
    }
    val prompt = obj.str("prompt").orEmpty()
    val tools = (obj["tools"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        ?: emptyList()
    return listOf(
        SubagentRequest(title = obj.str("title").orEmpty(), prompt = prompt, tools = tools),
    )
}

/**
 * 子代理工具：spawn 需会话级审批（派发本身是写操作入口），
 * status 免审只读。spawn 等待全部子任务结束并汇总返回；
 * 任一失败在汇总中显式标注，不以整体异常吞掉成功项。
 */
fun createSubagentTools(manager: SubagentManager): List<Tool> = listOf(
    Tool(
        name = SUBAGENT_SPAWN_TOOL,
        description = "派子代理并行处理独立子任务（独立上下文、工具子集、并发上限可配），" +
            "等待全部结束后汇总结果。tasks 为数组，每项 title/prompt/tools（tools 为工具名子集，" +
            "空为默认子集）；也可只给单个 prompt。子代理工具调用走与主代理相同的审批，" +
            "不能再派子代理。单次最多 $MAX_SUBAGENT_TASKS 个。",
        parameters = {
            schema(
                mapOf(
                    "tasks" to buildJsonObject {
                        put("type", "array")
                        put("description", "子任务数组：[{title, prompt, tools[]}]")
                        put("items", buildJsonObject { put("type", "object") })
                    },
                    "prompt" to stringProp("单个子任务提示词（与 tasks 二选一）"),
                    "title" to stringProp("单个子任务标题（可选）"),
                ),
                emptyList(),
            )
        },
        needsApproval = { true },
        execute = { input ->
            val results = manager.spawn(parseRequests(input))
            listOf(UIMessagePart.Text(summarizeSubagentResults(results)))
        },
    ),
    Tool(
        name = "subagent_status",
        description = "查看子代理任务状态（排队/运行/成功/失败/取消、耗时、进度与摘要）。免审批。",
        parameters = { schema(emptyMap(), emptyList()) },
        needsApproval = { false },
        execute = {
            val tasks = manager.tasks.value
            val json = buildJsonObject {
                put("count", tasks.size)
                put("tasks", buildJsonArray {
                    tasks.forEach { task ->
                        add(buildJsonObject {
                            put("id", task.id)
                            put("title", task.title)
                            put("status", task.status.name)
                            put("elapsedMs", task.elapsedMs())
                            put("progress", task.progress)
                            if (task.summary.isNotEmpty()) {
                                put("summary", task.summary.take(500))
                            }
                            if (task.error.isNotEmpty()) put("error", task.error)
                        })
                    }
                })
            }
            listOf(UIMessagePart.Text(json.toString()))
        },
    ),
)
