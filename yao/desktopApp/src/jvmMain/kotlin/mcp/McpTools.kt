package mcp

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

/**
 * MCP 工具注册：把已发现的 MCP 工具逐个映射为桌面 Tool。
 *
 * 审批口径：MCP 工具的副作用不可预知，全部 needsApproval=true，
 * 不按工具名或注解放行。工具入参就是模型给的参数本身，不含密钥
 * （密钥在连接层经凭证库注入），历史遮罩无需为这些工具登记字段；
 * mcp_refresh 无入参。连接/授权失败由管理器回错误信封，可见不静默。
 */

private val TOOL_NAME_UNSAFE = Regex("[^A-Za-z0-9_-]")

/** 工具名长度上限（主流提供商函数名限制）。 */
const val MCP_TOOL_NAME_MAX = 64

/**
 * 桌面工具名：`mcp__<服务器>__<工具>`，非法字符换下划线；
 * 超长时截断并带稳定哈希后缀，避免不同工具截成同名。
 */
fun mcpToolName(serverName: String, toolName: String): String {
    val raw = "mcp__${serverName}__${toolName}".replace(TOOL_NAME_UNSAFE, "_")
    if (raw.length <= MCP_TOOL_NAME_MAX) return raw
    val suffix = "_${Integer.toHexString(raw.hashCode())}"
    return raw.take(MCP_TOOL_NAME_MAX - suffix.length) + suffix
}

/**
 * 生成当前 MCP 工具集：缓存清单里的每个工具一个 Tool，外加
 * mcp_refresh（重新连接启用中的服务器并刷新清单，冷启动或改配置后用）。
 * 清单是管理器缓存快照，调用方每次组装工具集时重新取即可拿到最新。
 */
fun createMcpTools(manager: McpManager): List<Tool> {
    val mapped = manager.discoveredTools().map { discovered ->
        Tool(
            name = mcpToolName(discovered.serverName, discovered.toolName),
            description = buildString {
                append("[MCP ${discovered.serverName}] ")
                append(discovered.description.ifBlank { discovered.toolName })
                append("（外部 MCP 工具，执行前需用户审批）")
            },
            parameters = { discovered.inputSchema },
            needsApproval = { true },
            execute = { input ->
                val arguments = input as? JsonObject ?: JsonObject(emptyMap())
                manager.call(discovered.serverId, discovered.toolName, arguments)
            },
        )
    }
    return mapped + mcpRefreshTool(manager)
}

/** 刷新工具：重连启用中的服务器、重新列工具，返回各服务器状态与工具名清单。 */
fun mcpRefreshTool(manager: McpManager): Tool = Tool(
    name = "mcp_refresh",
    description = "重新连接启用中的 MCP 服务器并刷新工具清单，返回每个服务器的连接状态与工具名。" +
        "新配置的服务器或工具清单为空时先调用它。需审批（会启动本地进程或发起网络连接）。",
    parameters = {
        InputSchema.Obj(properties = JsonObject(emptyMap()), required = emptyList())
    },
    needsApproval = { true },
    execute = {
        try {
            val statuses = manager.refresh()
            val toolsByServer = manager.discoveredTools().groupBy { it.serverId }
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put(
                            "servers",
                            buildJsonArray {
                                statuses.forEach { status ->
                                    add(
                                        buildJsonObject {
                                            put("name", status.serverName)
                                            put("state", status.state.name.lowercase())
                                            put("toolCount", status.toolCount)
                                            status.error?.let { put("error", it) }
                                            put(
                                                "tools",
                                                JsonArray(
                                                    toolsByServer[status.serverId].orEmpty()
                                                        .map { tool ->
                                                            kotlinx.serialization.json.JsonPrimitive(
                                                                mcpToolName(
                                                                    tool.serverName, tool.toolName,
                                                                ),
                                                            )
                                                        },
                                                ),
                                            )
                                        },
                                    )
                                }
                            },
                        )
                        if (statuses.isEmpty()) {
                            put("hint", "尚未配置 MCP 服务器，请在界面「MCP 服务器」里新增")
                        }
                    }.toString(),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mcpErrorParts("mcp", "mcp_refresh", e.message ?: e.javaClass.simpleName)
        }
    },
)

/** 工具入参转 JsonObject 的小工具（非对象入参按空对象处理，错误由对端校验回显）。 */
internal fun JsonElement.asArguments(): JsonObject =
    this as? JsonObject ?: JsonObject(emptyMap())
