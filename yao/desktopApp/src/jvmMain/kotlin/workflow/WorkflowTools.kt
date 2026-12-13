package workflow

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * 工作流工具集：list 免审，create/delete/run_now 需审批。
 * 工具只操作 [store] 与注入的手动触发回调 [runNow]，不直接持有调度器；
 * 定时触发的审批门在执行回调内（无人值守只认持久授权）。
 * create 时校验 cron 合法并计算首次计划时间，非法显式报错不落盘。
 */
fun createWorkflowTools(
    store: WorkflowStore,
    runNow: suspend (DesktopWorkflow) -> WorkflowRunRecord,
    zone: ZoneId = ZoneId.systemDefault(),
    clock: () -> LocalDateTime = { LocalDateTime.now(zone) },
): List<Tool> = listOf(
    Tool(
        name = "workflow_list",
        description = "列出全部定时工作流及其最近一次运行记录。",
        parameters = { schema(emptyMap(), emptyList()) },
        execute = { _ ->
            guarded {
                val workflows = store.list()
                val lastRuns = workflows.associate { workflow ->
                    workflow.id to store.listRuns(workflow.id, limit = 1).firstOrNull()
                }
                textResult(buildJsonObject {
                    put(
                        "workflows",
                        Json.encodeToJsonElement(
                            ListSerializer(DesktopWorkflow.serializer()), workflows,
                        ),
                    )
                    put("lastRuns", buildJsonObject {
                        for ((id, record) in lastRuns) {
                            if (record != null) {
                                put(
                                    id,
                                    Json.encodeToJsonElement(
                                        WorkflowRunRecord.serializer(), record,
                                    ),
                                )
                            }
                        }
                    })
                })
            }
        },
    ),
    Tool(
        name = "workflow_create",
        description = "新建定时工作流。cron 为 5 字段表达式（分 时 日 月 周），" +
            "支持 */n、a-b、a,b；missedPolicy 为 RUN_ONCE（错过补跑一次，默认）或 SKIP（错过跳过）。",
        parameters = {
            schema(
                mapOf(
                    "name" to stringProp("工作流名称"),
                    "cron" to stringProp("5 字段 cron 表达式，如 \"0 9 * * 1-5\""),
                    "prompt" to stringProp("到点执行的提示词"),
                    "missedPolicy" to stringProp("错过策略：RUN_ONCE 或 SKIP，默认 RUN_ONCE"),
                    "enabled" to buildJsonObject {
                        put("type", "boolean"); put("description", "是否启用，默认 true")
                    },
                ),
                listOf("name", "cron", "prompt"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input.obj()
                val name = obj.str("name")?.takeIf { it.isNotBlank() }
                    ?: return@guarded errorResult("name 不能为空")
                val cronText = obj.str("cron")?.takeIf { it.isNotBlank() }
                    ?: return@guarded errorResult("cron 不能为空")
                val prompt = obj.str("prompt")?.takeIf { it.isNotBlank() }
                    ?: return@guarded errorResult("prompt 不能为空")
                val expr = runCatching { CronExpr.parse(cronText) }.getOrElse { e ->
                    return@guarded errorResult(e.message ?: "cron 表达式非法")
                }
                val policyText = obj.str("missedPolicy")?.uppercase()
                val policy = when (policyText) {
                    null, "" -> MissedPolicy.RUN_ONCE
                    "RUN_ONCE" -> MissedPolicy.RUN_ONCE
                    "SKIP" -> MissedPolicy.SKIP
                    else -> return@guarded errorResult(
                        "missedPolicy 须为 RUN_ONCE 或 SKIP: $policyText",
                    )
                }
                val enabled = (obj["enabled"] as? JsonPrimitive)?.contentOrNull
                    ?.toBooleanStrictOrNull() ?: true
                val now = clock()
                val nextRun = runCatching {
                    localDateTimeToEpochMillis(expr.nextFire(now), zone)
                }.getOrElse { e ->
                    return@guarded errorResult(e.message ?: "cron 无命中时间")
                }
                val workflow = DesktopWorkflow(
                    id = UUID.randomUUID().toString(),
                    name = name,
                    enabled = enabled,
                    cron = expr.source,
                    prompt = prompt,
                    missedPolicy = policy,
                    nextRunAtMillis = if (enabled) nextRun else null,
                    createdAtMillis = localDateTimeToEpochMillis(now, zone),
                )
                store.save(workflow)
                textResult(buildJsonObject {
                    put(
                        "workflow",
                        Json.encodeToJsonElement(DesktopWorkflow.serializer(), workflow),
                    )
                })
            }
        },
    ),
    Tool(
        name = "workflow_delete",
        description = "按 id 删除一条定时工作流（运行记录保留）。",
        parameters = {
            schema(mapOf("id" to stringProp("工作流 id")), listOf("id"))
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val id = input.obj().str("id")?.takeIf { it.isNotBlank() }
                    ?: return@guarded errorResult("id 不能为空")
                if (!store.delete(id)) {
                    return@guarded errorResult("工作流不存在: $id")
                }
                textResult(buildJsonObject { put("deleted", id) })
            }
        },
    ),
    Tool(
        name = "workflow_run_now",
        description = "按 id 立即手动运行一次工作流，不改变其计划时间。",
        parameters = {
            schema(mapOf("id" to stringProp("工作流 id")), listOf("id"))
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val id = input.obj().str("id")?.takeIf { it.isNotBlank() }
                    ?: return@guarded errorResult("id 不能为空")
                val workflow = store.get(id)
                    ?: return@guarded errorResult("工作流不存在: $id")
                val record = runNow(workflow)
                textResult(buildJsonObject {
                    put(
                        "run",
                        Json.encodeToJsonElement(WorkflowRunRecord.serializer(), record),
                    )
                })
            }
        },
    ),
)

private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun schema(props: Map<String, JsonObject>, required: List<String>): InputSchema.Obj =
    InputSchema.Obj(
        properties = JsonObject(props),
        required = required,
    )

private fun JsonElement.obj(): JsonObject = (this as? JsonObject) ?: JsonObject(emptyMap())

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun textResult(payload: JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(payload.toString()))

private fun errorResult(message: String): List<UIMessagePart> =
    textResult(buildJsonObject { put("error", message) })

private suspend fun guarded(block: suspend () -> List<UIMessagePart>): List<UIMessagePart> =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        errorResult(e.message ?: e.javaClass.simpleName)
    }
