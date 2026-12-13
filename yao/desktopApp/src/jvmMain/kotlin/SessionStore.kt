import kotlinx.serialization.Serializable
import yao.CorruptFileBackup
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/** 一次对话的持久化形态：消息直接用内核 UIMessage 的序列化格式，恢复后可继续多轮。 */
@Serializable
data class ChatSession(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "新会话",
    val updatedAt: Long = System.currentTimeMillis(),
    val messages: List<UIMessage> = emptyList(),
    /** 绑定的助手 id；空表示跟随默认助手。切换助手只改此字段，不动历史。 */
    val assistantId: String = "",
    /** 置顶：会话列表置顶组内按更新时间倒序。旧数据缺字段默认不置顶。 */
    val pinned: Boolean = false,
    /** 未读：生成完成时不在当前会话则置位，切换到该会话即清。 */
    val unread: Boolean = false,
)

/**
 * 入参里带明文密钥的工具及其密钥字段。工具输出侧早已不回显，但入参会随
 * 会话历史落盘、下一轮还会原样发回模型——这两条路都必须在历史层遮掉。
 * 新增带密钥入参的工具时在此登记字段名。
 */
private val SECRET_TOOL_FIELDS: Map<String, Set<String>> = mapOf(
    "vault_create" to setOf("value"),
    "ssh_hosts" to setOf("password", "privateKey", "passphrase"),
    // 键鼠打字内容可能含口令，展示/落盘遮罩
    "computer_input" to setOf("text"),
)

private const val REDACTED = "***"

private fun redactSecretFields(toolName: String, input: JsonElement): JsonElement {
    val fields = SECRET_TOOL_FIELDS[toolName] ?: return input
    val obj = input as? JsonObject ?: return buildJsonObject { }
    return JsonObject(obj.mapValues { (key, value) ->
        val primitive = value as? JsonPrimitive
        if (key in fields && primitive != null && primitive.isString && primitive.content.isNotEmpty()) {
            JsonPrimitive(REDACTED)
        } else {
            value
        }
    })
}

/** 遮掉单个工具入参（JSON 文本）里的密钥字段，供界面展示与审批弹窗用。解析失败时整段遮掉，不裸奔。 */
fun redactToolInput(toolName: String, input: String): String {
    if (toolName !in SECRET_TOOL_FIELDS) return input
    val parsed = runCatching { Json.parseToJsonElement(input) }.getOrNull() as? JsonObject
        ?: return """{"redacted":true}"""
    return redactSecretFields(toolName, parsed).toString()
}

/** 遮掉一条消息里所有带密钥工具入参；其余 part 原样保留。落盘、读回、入历史前都过一遍。 */
fun redactMessageSecrets(message: UIMessage): UIMessage {
    if (message.parts.none {
            (it is UIMessagePart.Tool && it.toolName in SECRET_TOOL_FIELDS) ||
                (it is UIMessagePart.ToolCall && it.toolName in SECRET_TOOL_FIELDS) ||
                (it is UIMessagePart.ToolResult && it.toolName in SECRET_TOOL_FIELDS)
        }
    ) {
        return message
    }
    return message.copy(
        parts = message.parts.map { part ->
            when (part) {
                is UIMessagePart.Tool ->
                    if (part.toolName in SECRET_TOOL_FIELDS) {
                        part.copy(input = redactToolInput(part.toolName, part.input))
                    } else {
                        part
                    }
                is UIMessagePart.ToolCall ->
                    if (part.toolName in SECRET_TOOL_FIELDS) {
                        part.copy(arguments = redactToolInput(part.toolName, part.arguments))
                    } else {
                        part
                    }
                is UIMessagePart.ToolResult ->
                    if (part.toolName in SECRET_TOOL_FIELDS) {
                        part.copy(arguments = redactSecretFields(part.toolName, part.arguments))
                    } else {
                        part
                    }
                else -> part
            }
        },
    )
}

internal fun ChatSession.redactedForExport(): ChatSession =
    copy(messages = messages.map(::redactMessageSecrets))

/** 会话文件读写：工作区根下 .yao/sessions.json，整表原子替换。损坏时备份原件并显式提示，再回退空表继续运行。 */
class SessionStore(private val file: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun load(): List<ChatSession> {
        if (!Files.exists(file)) return emptyList()
        return runCatching {
            // 旧版本落盘的历史可能含明文密钥入参，读回即遮，下次保存自动洗净文件。
            json.decodeFromString<List<ChatSession>>(Files.readString(file))
                .map { it.redactedForExport() }
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, LABEL, cause = error)
            emptyList()
        }
    }

    fun save(sessions: List<ChatSession>) {
        // 保存前先读一遍：损坏原件在此备份+提示，未备份成功则拒绝覆盖。
        load()
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".sessions.json.tmp")
        Files.writeString(
            tmp,
            json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(ChatSession.serializer()),
                sessions.map { it.redactedForExport() },
            ),
        )
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val LABEL = "会话记录"

        fun default(): SessionStore =
            SessionStore(FileSystemWorkspaceIO.defaultRoot().resolve(".yao/sessions.json"))
    }
}
