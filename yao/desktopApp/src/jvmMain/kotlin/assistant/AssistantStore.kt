package assistant

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.util.isSecretKey
import ChatSession
import FileSystemWorkspaceIO
import yao.CorruptFileBackup

/**
 * 助手（角色）档案：名称/头像首字母/系统提示词/默认模型/工具开关集/
 * 生成参数。档案里**没有密钥字段**——默认模型只记提供商 id 与模型名，
 * 密钥仍走凭证库引用，导出天然不含密钥。
 */
@Serializable
data class AssistantProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "通用助手",
    /** 头像首字母（1-2 字）；留空按名称首字派生。 */
    val avatarInitial: String = "",
    val systemPrompt: String = "",
    /** 默认提供商 id；留空跟随当前选中提供商。 */
    val defaultProviderId: String = "",
    /** 默认模型名；留空跟随当前选中模型。 */
    val defaultModelId: String = "",
    /** 工具开关集：列出的工具对该助手停用；空集表示全部可用。 */
    val disabledTools: List<String> = emptyList(),
    /** 绑定的知识库 id 列表；会话自动检索注入只查这些库。 */
    val knowledgeBaseIds: List<String> = emptyList(),
    /** 是否按本轮问题自动检索绑定知识库并注入片段；关后只靠 kb_search 工具。 */
    val kbAutoInject: Boolean = true,
    /** 自动注入片段总长封顶（字符）。 */
    val kbInjectMaxChars: Int = 4000,
    val temperature: Float? = null,
    val topP: Float? = null,
    val maxTokens: Int? = null,
) {
    /** 头像展示字：显式首字母优先，否则名称首字。 */
    fun avatarText(): String =
        avatarInitial.trim().take(2).ifBlank {
            name.trim().firstOrNull()?.toString() ?: "助"
        }

    /** 保存/导入前校验；不合法抛 IllegalArgumentException，消息可直接展示。 */
    fun validated(): AssistantProfile {
        require(name.isNotBlank()) { "助手名称不能为空" }
        require(name.trim().length <= 40) { "助手名称过长（上限 40 字）" }
        require(systemPrompt.length <= 20_000) { "系统提示词过长（上限 20000 字）" }
        temperature?.let {
            require(it in 0f..2f) { "温度须在 0..2 之间: $it" }
        }
        topP?.let {
            require(it in 0f..1f) { "topP 须在 0..1 之间: $it" }
        }
        maxTokens?.let {
            require(it in 1..1_000_000) { "maxTokens 不合法: $it" }
        }
        require(kbInjectMaxChars in 500..50_000) {
            "知识库注入封顶须在 500..50000 之间: $kbInjectMaxChars"
        }
        return copy(
            name = name.trim(),
            avatarInitial = avatarInitial.trim().take(2),
            defaultProviderId = defaultProviderId.trim(),
            defaultModelId = defaultModelId.trim(),
            disabledTools = disabledTools.map { it.trim() }
                .filter { it.isNotEmpty() }.distinct().sorted(),
            knowledgeBaseIds = knowledgeBaseIds.map { it.trim() }
                .filter { it.isNotEmpty() }.distinct(),
        )
    }

    fun toolEnabled(toolName: String): Boolean = toolName !in disabledTools
}

@Serializable
data class AssistantBook(
    val assistants: List<AssistantProfile> = emptyList(),
    /** 新会话默认绑定的助手 id；失效时回退第一个。 */
    val defaultAssistantId: String = "",
) {
    fun byId(id: String): AssistantProfile? =
        assistants.firstOrNull { it.id == id }

    /** 会话绑定的助手：绑定失效/未绑定时回退默认助手，再回退第一个。 */
    fun resolve(assistantId: String): AssistantProfile? =
        byId(assistantId) ?: byId(defaultAssistantId) ?: assistants.firstOrNull()

    /** 增/改：同 id 替换，新 id 追加；校验后返回新表。 */
    fun upsert(profile: AssistantProfile): AssistantBook {
        val valid = profile.validated()
        val next = if (assistants.any { it.id == valid.id }) {
            assistants.map { if (it.id == valid.id) valid else it }
        } else {
            assistants + valid
        }
        return copy(
            assistants = next,
            defaultAssistantId = defaultAssistantId.ifBlank { valid.id },
        )
    }

    /** 删：最后一个不许删（会话总要有助手可绑）；删默认时默认改指第一个。 */
    fun delete(id: String): AssistantBook {
        require(assistants.size > 1) { "至少保留一个助手，不能删除最后一个" }
        require(assistants.any { it.id == id }) { "助手不存在: $id" }
        val next = assistants.filterNot { it.id == id }
        return copy(
            assistants = next,
            defaultAssistantId = if (defaultAssistantId == id) next.first().id
            else defaultAssistantId,
        )
    }

    fun withDefault(id: String): AssistantBook {
        require(assistants.any { it.id == id }) { "助手不存在: $id" }
        return copy(defaultAssistantId = id)
    }
}

/** 内置通用模板：首次运行种子化，之后可改可删（删光不重种，见 delete 守卫）。 */
fun builtinAssistantTemplates(): List<AssistantProfile> = listOf(
    AssistantProfile(
        id = "tpl-general",
        name = "通用助手",
        systemPrompt = "你是一个乐于助人的通用助手，回答简洁准确；" +
            "需要查证或执行时优先使用工具，结论先行。",
    ),
    AssistantProfile(
        id = "tpl-code",
        name = "代码助手",
        systemPrompt = "你是一个资深软件工程师。先读代码再下结论，" +
            "改动最小化并说明验证方式；不确定的地方明确标出，不编造 API。",
        temperature = 0.2f,
    ),
    AssistantProfile(
        id = "tpl-writing",
        name = "写作助手",
        systemPrompt = "你是一个写作助手。先确认受众与语气再动笔，" +
            "结构清晰、用词克制；改稿时保留作者原意并说明改动理由。",
        temperature = 0.8f,
    ),
)

private const val EXPORT_FORMAT = "yao-assistants"

/**
 * 导出助手为 JSON。档案无密钥字段，导出只写白名单字段；
 * 额外兜底：序列化后逐键检查，出现敏感键名直接报错不产出文件。
 */
fun exportAssistants(profiles: List<AssistantProfile>): String {
    val json = Json { prettyPrint = true; encodeDefaults = true }
    val root = buildJsonObject {
        put("format", EXPORT_FORMAT)
        put("version", 1)
        put(
            "assistants",
            buildJsonArray {
                profiles.forEach { profile ->
                    add(
                        json.encodeToJsonElement(
                            AssistantProfile.serializer(), profile.validated(),
                        ),
                    )
                }
            },
        )
    }
    fun checkNoSecretKeys(element: kotlinx.serialization.json.JsonElement, path: String) {
        when (element) {
            is JsonObject -> element.forEach { (key, value) ->
                require(!isSecretKey(key)) {
                    "导出内容含敏感字段 $path/$key，已拒绝导出"
                }
                checkNoSecretKeys(value, "$path/$key")
            }
            is JsonArray -> element.forEachIndexed { index, value ->
                checkNoSecretKeys(value, "$path[$index]")
            }
            else -> Unit
        }
    }
    checkNoSecretKeys(root, "")
    return json.encodeToString(JsonObject.serializer(), root)
}

/**
 * 导入助手 JSON：接受导出格式或裸数组。校验显式报错——
 * 格式不对、含密钥类字段、字段值不合法都抛 IllegalArgumentException
 * 并指出第几条；与现有 id 撞车时换新 id，不覆盖现有助手。
 */
fun importAssistants(text: String, existingIds: Set<String>): List<AssistantProfile> {
    val json = Json { ignoreUnknownKeys = false }
    val root = runCatching { json.parseToJsonElement(text) }.getOrElse {
        throw IllegalArgumentException("导入文件不是合法 JSON: ${it.message}")
    }
    val array: JsonArray = when (root) {
        is JsonArray -> root
        is JsonObject -> {
            val format = (root["format"] as? JsonPrimitive)?.content
            require(format == EXPORT_FORMAT) {
                "导入文件格式不正确（format=${format ?: "缺失"}，应为 $EXPORT_FORMAT）"
            }
            root["assistants"] as? JsonArray
                ?: throw IllegalArgumentException("导入文件缺少 assistants 数组")
        }
        else -> throw IllegalArgumentException("导入文件结构不正确：应为对象或数组")
    }
    require(array.isNotEmpty()) { "导入文件里没有助手" }
    require(array.size <= 100) { "一次最多导入 100 个助手（文件含 ${array.size} 个）" }

    val usedIds = existingIds.toMutableSet()
    return array.mapIndexed { index, element ->
        val obj = element as? JsonObject
            ?: throw IllegalArgumentException("第 ${index + 1} 个助手不是对象")
        obj.keys.forEach { key ->
            require(!isSecretKey(key)) {
                "第 ${index + 1} 个助手含密钥类字段「$key」，导入已拒绝；" +
                    "助手档案不存密钥，密钥请走凭证库"
            }
        }
        val profile = runCatching {
            json.decodeFromJsonElement(AssistantProfile.serializer(), obj)
        }.getOrElse {
            throw IllegalArgumentException("第 ${index + 1} 个助手字段不合法: ${it.message}")
        }
        val valid = runCatching { profile.validated() }.getOrElse {
            throw IllegalArgumentException("第 ${index + 1} 个助手校验失败: ${it.message}")
        }
        // id 撞车换新 id，避免覆盖现有助手；空 id 同样补新。
        val id = if (valid.id.isBlank() || valid.id in usedIds) {
            UUID.randomUUID().toString()
        } else {
            valid.id
        }
        usedIds += id
        valid.copy(id = id)
    }
}

/**
 * 助手表读写：工作区根下 .yao/assistants.json，原子替换。
 * 文件缺失时种子化内置模板；损坏时备份原件 + 显式提示后回退模板，
 * 保存前守卫拒绝静默覆盖未备份的损坏原件（复用 CorruptFileBackup）。
 */
class AssistantStore(private val file: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    @Synchronized
    fun load(): AssistantBook {
        if (!Files.exists(file)) return seeded()
        return runCatching {
            val book = json.decodeFromString<AssistantBook>(Files.readString(file))
            val valid = book.copy(
                assistants = book.assistants.map { it.validated() },
            )
            if (valid.assistants.isEmpty()) seeded() else valid
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(
                file, LABEL, cause = error,
                fallback = "已回退到内置助手模板继续运行",
            )
            seeded()
        }
    }

    @Synchronized
    fun save(book: AssistantBook) {
        val valid = book.copy(assistants = book.assistants.map { it.validated() })
        require(valid.assistants.isNotEmpty()) { "至少保留一个助手" }
        require(valid.assistants.map { it.id }.distinct().size == valid.assistants.size) {
            "助手 id 重复，拒绝保存"
        }
        load()
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".assistants.json.tmp")
        Files.writeString(tmp, json.encodeToString(AssistantBook.serializer(), valid))
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun seeded(): AssistantBook {
        val templates = builtinAssistantTemplates()
        return AssistantBook(assistants = templates, defaultAssistantId = templates.first().id)
    }

    companion object {
        private const val LABEL = "助手配置"

        fun default(): AssistantStore =
            AssistantStore(
                FileSystemWorkspaceIO.defaultRoot().resolve(".yao/assistants.json"),
            )
    }
}

/** 会话切换助手：只换绑定 id，历史消息原样保留。 */
fun switchSessionAssistant(
    session: ChatSession,
    assistantId: String,
): ChatSession = session.copy(assistantId = assistantId)

/**
 * 组装本轮系统提示：助手提示词 + 技能/记忆注入 + 历史里已有的系统消息，
 * 空段跳过。注入不落会话历史，每步按当前助手现组。
 */
fun composeSystemPrompt(
    assistant: AssistantProfile?,
    skillMemoryPrompt: String,
    historySystemTexts: List<String>,
    kbPrompt: String = "",
): String = listOf(
    assistant?.systemPrompt.orEmpty(),
    skillMemoryPrompt,
    kbPrompt,
    historySystemTexts.joinToString("\n\n"),
).map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
