package providers

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import ui.PROVIDER_BRANDS
import ui.resolveProviderIcon
import yao.CorruptFileBackup
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 提供商图标覆盖表：.yao/provider-icons.json，键为提供商名，
 * 值为品牌 key 或自定义 1-2 字字形。解析优先级见 ui.resolveProviderIcon：
 * 覆盖表 > 名称品牌匹配 > 端点域名兜底 > 首字母。无设置页 UI，
 * 由 update_provider_icon 工具修改（会话级审批）。
 */
class ProviderIconStore(private val file: Path) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val mutex = Any()

    fun load(): Map<String, String> = synchronized(mutex) {
        if (!Files.exists(file)) return emptyMap()
        runCatching {
            val root = json.parseToJsonElement(Files.readString(file)).jsonObject
            root.mapValues { (_, value) -> (value as? JsonPrimitive)?.contentOrNull.orEmpty() }
                .filterValues { it.isNotBlank() }
        }.getOrElse {
            CorruptFileBackup.backupAndWarn(file, "提供商图标覆盖表", cause = it)
            emptyMap()
        }
    }

    /** 设置或清除（icon 为空）某提供商的图标覆盖，返回更新后的全表。 */
    fun update(providerName: String, icon: String): Map<String, String> = synchronized(mutex) {
        val name = providerName.trim()
        require(name.isNotEmpty()) { "providerName 不能为空" }
        val value = icon.trim()
        require(value.length <= 32) { "icon 过长（品牌 key 或 1-2 字字形）" }
        val next = load().toMutableMap()
        // 同名不同大小写视为同一条，先清旧键
        next.keys.removeAll { it.equals(name, ignoreCase = true) }
        if (value.isNotEmpty()) next[name] = value
        CorruptFileBackup.guardOverwrite(file, "提供商图标覆盖表")
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".provider-icons.json.tmp")
        Files.writeString(tmp, json.encodeToString(JsonObject.serializer(), buildJsonObject {
            next.forEach { (k, v) -> put(k, v) }
        }))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        next
    }
}

private fun textResult(payload: JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(payload.toString()))

private suspend fun guarded(block: suspend () -> List<UIMessagePart>): List<UIMessagePart> =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        textResult(buildJsonObject {
            put("error", e.message ?: e.javaClass.simpleName)
        })
    }

private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun schema(props: Map<String, JsonObject>, required: List<String>): InputSchema.Obj =
    InputSchema.Obj(
        properties = JsonObject(props),
        required = required,
    )

fun createProviderIconTools(store: ProviderIconStore): List<Tool> = listOf(
    Tool(
        name = "update_provider_icon",
        description = "修改提供商图标覆盖表：providerName 为提供商名，icon 为品牌 key" +
            "（${PROVIDER_BRANDS.joinToString("/") { it.key }}）或自定义 1-2 字字形；" +
            "icon 传空清除覆盖、回退自动匹配（名称优先、端点兜底、首字母）。会话级审批。",
        parameters = {
            schema(
                mapOf(
                    "providerName" to stringProp("提供商名"),
                    "icon" to stringProp("品牌 key 或自定义字形，空为清除"),
                ),
                listOf("providerName", "icon"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input as? JsonObject
                val name = (obj?.get("providerName") as? JsonPrimitive)?.contentOrNull.orEmpty()
                val icon = (obj?.get("icon") as? JsonPrimitive)?.contentOrNull.orEmpty()
                val table = store.update(name, icon)
                val spec = resolveProviderIcon(name, overrides = table)
                textResult(buildJsonObject {
                    put("providerName", name)
                    put("icon", icon)
                    put("resolvedInitials", spec.initials)
                    put("resolvedSource", spec.source)
                    put("overrides", buildJsonObject { table.forEach { (k, v) -> put(k, v) } })
                })
            }
        },
    ),
)
