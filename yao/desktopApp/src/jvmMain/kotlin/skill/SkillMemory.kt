package skill

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import yao.CorruptFileBackup
import yao.UserWarnings
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate

/**
 * 技能系统 + 长期记忆（本地文件，借鉴思路不抄代码，无新增依赖）。
 *
 * 技能：`.yao/skills/<名>/SKILL.md`，frontmatter（name/description）+ 正文。
 * 系统提示只注入启用技能的名称+描述清单，正文经 skill_read 按需读，
 * 控制上下文占用。损坏技能文件显式提示，不静默跳过。
 *
 * 记忆：`.yao/memory.md` 持久文件。会话开始注入封顶摘要，
 * 写入前做密钥样式检测，命中拒绝并提示走凭证库。
 */

data class SkillEntry(
    val name: String,
    val description: String,
    val enabled: Boolean,
    val body: String = "",
    /** 解析失败原因；非空表示损坏条目（仍在清单里显式呈现）。 */
    val error: String? = null,
)

private val SKILL_NAME = Regex("[a-z0-9][a-z0-9-]{0,63}")

/** 解析 SKILL.md：frontmatter 须含 name 与 description；不合法抛 IllegalArgumentException。 */
fun parseSkillMarkdown(text: String, dirName: String): SkillEntry {
    val lines = text.replace("\r\n", "\n").lines()
    require(lines.firstOrNull()?.trim() == "---") { "缺少 frontmatter 起始 ---" }
    val end = lines.drop(1).indexOfFirst { it.trim() == "---" }
    require(end >= 0) { "frontmatter 未闭合（缺少第二个 ---）" }
    val meta = lines.subList(1, end + 1).mapNotNull { line ->
        val idx = line.indexOf(':')
        if (idx <= 0) null else line.substring(0, idx).trim() to
            line.substring(idx + 1).trim().trim('"', '\'')
    }.toMap()
    val name = meta["name"].orEmpty()
    val description = meta["description"].orEmpty()
    require(name.matches(SKILL_NAME)) { "技能名不合法（小写字母/数字/连字符）: $name" }
    require(name == dirName) { "frontmatter name($name) 与目录名($dirName) 不一致" }
    require(description.isNotBlank()) { "description 不能为空" }
    val body = lines.drop(end + 2).joinToString("\n").trim()
    return SkillEntry(name = name, description = description, enabled = true, body = body)
}

/** 渲染 SKILL.md 全文（skill_create/update 落盘形态）。 */
fun renderSkillMarkdown(name: String, description: String, body: String): String {
    require(name.matches(SKILL_NAME)) { "技能名不合法（小写字母/数字/连字符）: $name" }
    require(description.isNotBlank() && '\n' !in description) { "description 不能为空且须单行" }
    return "---\nname: $name\ndescription: $description\n---\n\n${body.trim()}\n"
}

/**
 * 技能存储：目录即技能。路径规范化防越界——技能名先过白名单正则，
 * 解析后的真实路径还须落在技能根目录内（防符号链接逃逸）。
 */
class SkillStore(
    private val root: Path,
    private val disabledNames: () -> Set<String> = { emptySet() },
) {
    /** 列出全部技能（含损坏条目与已停用）；损坏文件经 UserWarnings 显式提示一次。 */
    fun list(): List<SkillEntry> {
        if (!Files.isDirectory(root)) return emptyList()
        val disabled = disabledNames()
        val entries = mutableListOf<SkillEntry>()
        Files.list(root).use { stream ->
            stream.filter { Files.isDirectory(it) }.sorted().forEach { dir ->
                val dirName = dir.fileName.toString()
                val file = dir.resolve("SKILL.md")
                if (!Files.exists(file)) {
                    entries += SkillEntry(
                        dirName, "", enabled = false,
                        error = "目录内缺少 SKILL.md",
                    )
                    UserWarnings.postOnce(
                        "skill-missing-$dirName",
                        "⚠️ 技能目录 $dirName 缺少 SKILL.md，已在技能清单中标记为损坏。",
                    )
                    return@forEach
                }
                val parsed = runCatching {
                    parseSkillMarkdown(Files.readString(file), dirName)
                }
                entries += parsed.fold(
                    onSuccess = { it.copy(enabled = it.name !in disabled, body = "") },
                    onFailure = { error ->
                        UserWarnings.postOnce(
                            "skill-corrupt-$dirName-${error.message.hashCode()}",
                            "⚠️ 技能 $dirName 的 SKILL.md 解析失败：${error.message}。" +
                                "已在清单中标记为损坏，未静默跳过；修复文件后恢复。",
                        )
                        SkillEntry(
                            dirName, "", enabled = false,
                            error = error.message ?: error.javaClass.simpleName,
                        )
                    },
                )
            }
        }
        return entries
    }

    /** 读技能全文；停用/损坏/不存在显式报错。 */
    fun read(name: String): SkillEntry {
        val file = skillFile(name)
        require(Files.exists(file)) { "技能不存在: $name" }
        val entry = parseSkillMarkdown(Files.readString(file), name)
        require(name !in disabledNames()) { "技能 $name 已在设置中停用" }
        return entry
    }

    fun create(name: String, description: String, body: String): SkillEntry {
        val file = skillFile(name)
        require(!Files.exists(file)) { "技能已存在: $name（改内容用 skill_update）" }
        Files.createDirectories(file.parent)
        Files.writeString(file, renderSkillMarkdown(name, description, body))
        return SkillEntry(name, description, enabled = name !in disabledNames(), body = body.trim())
    }

    fun update(name: String, description: String, body: String): SkillEntry {
        val file = skillFile(name)
        require(Files.exists(file)) { "技能不存在: $name（新建用 skill_create）" }
        Files.writeString(file, renderSkillMarkdown(name, description, body))
        return SkillEntry(name, description, enabled = name !in disabledNames(), body = body.trim())
    }

    /** 技能名白名单 + 真实路径 containment 双重校验，越界直接拒绝。 */
    private fun skillFile(name: String): Path {
        require(name.matches(SKILL_NAME)) {
            "技能名不合法（小写字母/数字/连字符，禁止路径分隔符与 ..）: $name"
        }
        val rootReal = root.toAbsolutePath().normalize()
        val file = rootReal.resolve(name).resolve("SKILL.md").normalize()
        require(file.startsWith(rootReal)) { "技能路径越界，已拒绝: $name" }
        // 已存在的目录若是符号链接，真实路径仍须在根内
        val dir = file.parent
        if (Files.exists(dir)) {
            val real = dir.toRealPath()
            val rootRealPath = if (Files.exists(rootReal)) rootReal.toRealPath() else rootReal
            require(real.startsWith(rootRealPath)) { "技能目录符号链接指向根目录外，已拒绝: $name" }
        }
        return file
    }
}

/** 系统提示注入的技能清单：只含启用且完好的名称+描述，正文按需读。 */
fun skillCatalogPrompt(entries: List<SkillEntry>): String {
    val usable = entries.filter { it.enabled && it.error == null }
    if (usable.isEmpty()) return ""
    return buildString {
        appendLine("可用技能（需要时先用 skill_read 读全文再执行，不要凭描述猜测步骤）：")
        usable.forEach { appendLine("- ${it.name}：${it.description}") }
    }.trimEnd()
}

// ---- 长期记忆 ----

const val MEMORY_INJECT_MAX_CHARS = 4_000
const val MEMORY_READ_MAX_CHARS = 32_000

/** 密钥样式检测：命中即拒绝写入记忆，提示走凭证库。只报样式类别不回显内容。 */
fun detectSecretStyle(text: String): String? {
    val patterns = listOf(
        "私钥块" to Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
        "API key 前缀" to Regex("\\b(sk|pk|rk)-[A-Za-z0-9_-]{16,}"),
        "GitHub token" to Regex("\\b(ghp|gho|github_pat)_[A-Za-z0-9_]{20,}"),
        "AWS access key" to Regex("\\bAKIA[0-9A-Z]{16}\\b"),
        "Bearer token" to Regex("(?i)Bearer\\s+[A-Za-z0-9._-]{24,}"),
        "赋值式密钥" to Regex("(?i)(api[_-]?key|secret|password|passwd|token)\\s*[:=]\\s*\\S{12,}"),
    )
    return patterns.firstOrNull { it.second.containsMatchIn(text) }?.first
}

/**
 * 记忆存储：`.yao/memory.md`。文件不可读（非 UTF-8 等）时备份+提示，
 * 不静默覆盖；追加写入带日期条目。
 */
class MemoryStore(private val file: Path) {

    /** 全文读取；不存在返回空；损坏（解码失败）备份+提示并返回空，不覆盖原件。 */
    fun readAll(): String {
        if (!Files.exists(file)) return ""
        return runCatching { decodeUtf8Strict(Files.readAllBytes(file)) }
            .getOrElse { error ->
                CorruptFileBackup.backupAndWarn(
                    file, LABEL, cause = error,
                    fallback = "记忆按空处理，原件未被覆盖",
                )
                ""
            }
    }

    /** 注入摘要：封顶截断（保留尾部最新内容）并显式标注截断。 */
    fun injectSummary(maxChars: Int = MEMORY_INJECT_MAX_CHARS): String {
        val all = readAll().trim()
        if (all.isEmpty()) return ""
        if (all.length <= maxChars) return all
        return "（记忆较长，以下为最近部分，已截断 ${all.length - maxChars} 字；" +
            "全文用 memory_read / memory_search 查）\n" + all.takeLast(maxChars)
    }

    /** 追加一条记忆；密钥样式命中拒绝。返回追加后的总字数。 */
    fun append(content: String, date: LocalDate = LocalDate.now()): Int {
        val trimmed = content.trim()
        require(trimmed.isNotBlank()) { "记忆内容不能为空" }
        detectSecretStyle(trimmed)?.let { style ->
            throw IllegalArgumentException(
                "记忆内容疑似含密钥（$style），已拒绝写入。密钥请放凭证库，记忆里只记凭证名。",
            )
        }
        val existing = readAll()
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val entry = "- [$date] $trimmed\n"
        val next = when {
            existing.isEmpty() -> "# 长期记忆\n\n$entry"
            existing.endsWith("\n") -> existing + entry
            else -> existing + "\n" + entry
        }
        Files.writeString(file, next)
        return next.length
    }

    /** 关键词检索：返回命中行（大小写不敏感），封顶条数。 */
    fun search(keyword: String, maxHits: Int = 50): List<String> {
        require(keyword.isNotBlank()) { "检索关键词不能为空" }
        return readAll().lines()
            .filter { it.contains(keyword, ignoreCase = true) }
            .take(maxHits)
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String =
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()

    companion object {
        private const val LABEL = "长期记忆文件"
    }
}

/** 系统提示注入文本：技能清单 + 记忆摘要；都为空时返回空串。 */
fun skillMemorySystemPrompt(skillStore: SkillStore, memoryStore: MemoryStore): String {
    val parts = mutableListOf<String>()
    skillCatalogPrompt(skillStore.list()).takeIf { it.isNotBlank() }?.let { parts += it }
    memoryStore.injectSummary().takeIf { it.isNotBlank() }?.let {
        parts += "长期记忆（跨会话沉淀，写入用 memory_append）：\n$it"
    }
    return parts.joinToString("\n\n")
}

// ---- 工具集 ----

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull
private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string"); put("description", description)
}
private fun schema(props: Map<String, JsonObject>, required: List<String>): InputSchema.Obj =
    InputSchema.Obj(properties = JsonObject(props), required = required)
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

private fun SkillEntry.toJson(): JsonObject = buildJsonObject {
    put("name", name)
    put("description", description)
    put("enabled", enabled)
    error?.let { put("error", it) }
}

/**
 * 技能 + 记忆工具集。审批口径：skill_list/memory_read/memory_search 免审；
 * skill_read/skill_create/skill_update/memory_append 会话级。
 */
fun createSkillMemoryTools(skillStore: SkillStore, memoryStore: MemoryStore): List<Tool> = listOf(
    Tool(
        name = "skill_list",
        description = "列出本地技能（名称/描述/启用状态，损坏条目带 error）。免审批。",
        parameters = { schema(emptyMap(), emptyList()) },
        needsApproval = { false },
        execute = {
            guarded {
                textResult(buildJsonObject {
                    put("skills", buildJsonArray { skillStore.list().forEach { add(it.toJson()) } })
                })
            }
        },
    ),
    Tool(
        name = "skill_read",
        description = "读一个技能的全文（SKILL.md 正文）。会话级审批。",
        parameters = {
            schema(mapOf("name" to stringProp("技能名")), listOf("name"))
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val name = (input as? JsonObject)?.str("name").orEmpty()
                val entry = skillStore.read(name)
                textResult(buildJsonObject {
                    put("name", entry.name)
                    put("description", entry.description)
                    put("body", entry.body)
                })
            }
        },
    ),
    Tool(
        name = "skill_create",
        description = "新建技能（.yao/skills/<名>/SKILL.md）。会话级审批。",
        parameters = {
            schema(
                mapOf(
                    "name" to stringProp("技能名（小写字母/数字/连字符）"),
                    "description" to stringProp("一句话描述（单行，进系统提示清单）"),
                    "body" to stringProp("技能正文（Markdown 步骤说明）"),
                ),
                listOf("name", "description", "body"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input as? JsonObject ?: JsonObject(emptyMap())
                val entry = skillStore.create(
                    obj.str("name").orEmpty(),
                    obj.str("description").orEmpty(),
                    obj.str("body").orEmpty(),
                )
                textResult(buildJsonObject { put("created", entry.toJson()) })
            }
        },
    ),
    Tool(
        name = "skill_update",
        description = "更新已有技能的描述与正文。会话级审批。",
        parameters = {
            schema(
                mapOf(
                    "name" to stringProp("技能名"),
                    "description" to stringProp("一句话描述（单行）"),
                    "body" to stringProp("技能正文（Markdown）"),
                ),
                listOf("name", "description", "body"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input as? JsonObject ?: JsonObject(emptyMap())
                val entry = skillStore.update(
                    obj.str("name").orEmpty(),
                    obj.str("description").orEmpty(),
                    obj.str("body").orEmpty(),
                )
                textResult(buildJsonObject { put("updated", entry.toJson()) })
            }
        },
    ),
    Tool(
        name = "memory_read",
        description = "读长期记忆全文（封顶截断标注）。免审批。",
        parameters = { schema(emptyMap(), emptyList()) },
        needsApproval = { false },
        execute = {
            guarded {
                val all = memoryStore.readAll()
                textResult(buildJsonObject {
                    put("memory", all.takeLast(MEMORY_READ_MAX_CHARS))
                    put("totalChars", all.length)
                    if (all.length > MEMORY_READ_MAX_CHARS) put("truncated", true)
                })
            }
        },
    ),
    Tool(
        name = "memory_append",
        description = "追加一条长期记忆（跨会话沉淀）。疑似密钥内容会被拒绝，密钥走凭证库。会话级审批。",
        parameters = {
            schema(mapOf("content" to stringProp("要记住的内容（一句话到一小段）")), listOf("content"))
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val content = (input as? JsonObject)?.str("content").orEmpty()
                val total = memoryStore.append(content)
                textResult(buildJsonObject {
                    put("appended", true)
                    put("totalChars", total)
                })
            }
        },
    ),
    Tool(
        name = "memory_search",
        description = "按关键词检索长期记忆，返回命中行。免审批。",
        parameters = {
            schema(mapOf("keyword" to stringProp("检索关键词")), listOf("keyword"))
        },
        needsApproval = { false },
        execute = { input ->
            guarded {
                val keyword = (input as? JsonObject)?.str("keyword").orEmpty()
                val hits = memoryStore.search(keyword)
                textResult(buildJsonObject {
                    put("hits", buildJsonArray { hits.forEach { add(JsonPrimitive(it)) } })
                    put("count", hits.size)
                })
            }
        },
    ),
)
