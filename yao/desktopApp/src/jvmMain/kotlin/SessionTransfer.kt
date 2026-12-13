import applog.LogRedactor
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import java.util.UUID

/**
 * 会话 JSON 导入导出：单会话与批量共用信封格式（format + version），
 * 导出前遮罩（工具密钥入参 + 自由文本密钥形态），导入先全量校验再
 * 返回，损坏显式报错不产出半成品；id 与现有会话冲突时生成新 id
 * 并在结果 notes 里明示，不覆盖现有会话。
 */

const val SESSION_EXPORT_FORMAT = "yao-session"
const val SESSIONS_EXPORT_FORMAT = "yao-sessions"
const val SESSION_EXPORT_VERSION = 1
const val MAX_SESSION_IMPORT_BYTES = 50 * 1024 * 1024
const val MAX_SESSION_IMPORT_COUNT = 1_000

@Serializable
private data class SessionEnvelope(
    val format: String,
    val version: Int,
    val exportedAt: Long,
    val session: ChatSession,
)

@Serializable
private data class SessionsEnvelope(
    val format: String,
    val version: Int,
    val exportedAt: Long,
    val sessions: List<ChatSession>,
)

data class SessionImportResult(
    val sessions: List<ChatSession>,
    /** id 冲突改名、空 id 补齐等显式说明，界面须展示。 */
    val notes: List<String>,
)

private val transferJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    prettyPrint = true
}

/** 导出遮罩：工具密钥入参整字段遮掉，文本/推理/工具入出过自由文本脱敏。 */
fun maskSessionForExport(session: ChatSession): ChatSession {
    val redacted = session.redactedForExport()
    return redacted.copy(
        title = LogRedactor.redact(redacted.title),
        messages = redacted.messages.map { message ->
            message.copy(parts = message.parts.map(::maskPartForExport))
        },
    )
}

private fun maskPartForExport(part: UIMessagePart): UIMessagePart = when (part) {
    is UIMessagePart.Text -> part.copy(text = LogRedactor.redact(part.text))
    is UIMessagePart.Reasoning -> part.copy(reasoning = LogRedactor.redact(part.reasoning))
    is UIMessagePart.Tool -> part.copy(
        input = LogRedactor.redact(part.input),
        output = part.output.map(::maskPartForExport),
    )
    is UIMessagePart.ToolCall -> part.copy(arguments = LogRedactor.redact(part.arguments))
    else -> part
}

/** 单会话导出 JSON（遮罩版）。 */
fun exportSessionJsonText(session: ChatSession, exportedAt: Long = System.currentTimeMillis()): String =
    transferJson.encodeToString(
        SessionEnvelope.serializer(),
        SessionEnvelope(
            format = SESSION_EXPORT_FORMAT,
            version = SESSION_EXPORT_VERSION,
            exportedAt = exportedAt,
            session = maskSessionForExport(session),
        ),
    )

/** 批量导出 JSON：全部或选中会话一个包（遮罩版）。空清单显式报错。 */
fun exportSessionsJsonText(
    sessions: List<ChatSession>,
    exportedAt: Long = System.currentTimeMillis(),
): String {
    require(sessions.isNotEmpty()) { "没有可导出的会话" }
    return transferJson.encodeToString(
        SessionsEnvelope.serializer(),
        SessionsEnvelope(
            format = SESSIONS_EXPORT_FORMAT,
            version = SESSION_EXPORT_VERSION,
            exportedAt = exportedAt,
            sessions = sessions.map(::maskSessionForExport),
        ),
    )
}

/**
 * 导入会话 JSON（单会话或批量信封都收）。校验顺序：体积 → JSON 形态 →
 * format/version → 会话结构；任一步失败抛 [IllegalArgumentException]
 * 且不返回任何会话。id 冲突（与 [existingIds] 或包内重复）生成新 id，
 * 空 id 同样补齐，均记入 notes。导入会话再过一遍遮罩洗净明文密钥入参。
 */
fun importSessionsJsonText(
    text: String,
    existingIds: Set<String>,
    newId: () -> String = { UUID.randomUUID().toString() },
): SessionImportResult {
    require(text.encodeToByteArray().size <= MAX_SESSION_IMPORT_BYTES) {
        "会话文件过大（上限 ${MAX_SESSION_IMPORT_BYTES / 1024 / 1024}MB），未导入"
    }
    val root = runCatching { transferJson.parseToJsonElement(text) }.getOrElse { error ->
        throw IllegalArgumentException("会话文件不是合法 JSON，未导入：${error.message}", error)
    } as? JsonObject
        ?: throw IllegalArgumentException("会话文件格式不正确（顶层不是对象），未导入")
    val format = (root["format"] as? JsonPrimitive)?.content
    val version = (root["version"] as? JsonPrimitive)?.content?.toIntOrNull()
    require(format == SESSION_EXPORT_FORMAT || format == SESSIONS_EXPORT_FORMAT) {
        "不是 Yao 会话导出文件（format=${format ?: "缺失"}），未导入"
    }
    require(version != null && version in 1..SESSION_EXPORT_VERSION) {
        "会话文件版本不支持（version=${version ?: "缺失"}，当前支持 1..$SESSION_EXPORT_VERSION），未导入"
    }
    val decoded: List<ChatSession> = try {
        if (format == SESSION_EXPORT_FORMAT) {
            listOf(
                transferJson.decodeFromJsonElement(
                    SessionEnvelope.serializer(), root,
                ).session,
            )
        } else {
            transferJson.decodeFromJsonElement(
                SessionsEnvelope.serializer(), root,
            ).sessions
        }
    } catch (error: Exception) {
        throw IllegalArgumentException("会话文件结构损坏，未导入：${error.message}", error)
    }
    require(decoded.isNotEmpty()) { "会话文件里没有会话，未导入" }
    require(decoded.size <= MAX_SESSION_IMPORT_COUNT) {
        "会话文件会话数过多（${decoded.size}，上限 $MAX_SESSION_IMPORT_COUNT），未导入"
    }
    val notes = mutableListOf<String>()
    val taken = existingIds.toMutableSet()
    val sessions = decoded.map { session ->
        val cleaned = session.redactedForExport()
        when {
            cleaned.id.isBlank() -> {
                val id = newId()
                taken += id
                notes += "会话「${cleaned.title}」缺少 id，已生成新 id"
                cleaned.copy(id = id, unread = false)
            }
            cleaned.id in taken -> {
                val id = newId()
                taken += id
                notes += "会话「${cleaned.title}」id 与现有会话冲突，已生成新 id（不覆盖原会话）"
                cleaned.copy(id = id, unread = false)
            }
            else -> {
                taken += cleaned.id
                cleaned.copy(unread = false)
            }
        }
    }
    return SessionImportResult(sessions = sessions, notes = notes)
}

/** 批量导出文件名（全部/选中区分）。 */
fun sessionsExportFileName(count: Int, timestampMs: Long): String =
    "yao-sessions-$count-$timestampMs.json"

/** 单会话 JSON 导出文件名。 */
fun sessionJsonExportFileName(session: ChatSession, timestampMs: Long): String {
    val cleaned = session.title.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "-")
        .trim('-').take(40).ifBlank { "session" }
    return "$cleaned-$timestampMs.json"
}

