package providers

import yao.CorruptFileBackup

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.uuid.Uuid

/**
 * 提供商配置落盘形态：设置列表 + 当前选中提供商/模型。
 * 密钥字段只允许存凭证库引用（`$$凭证名`）或留空，明文密钥拒绝落盘。
 */
@Serializable
data class ProviderBook(
    val providers: List<ProviderSetting> = emptyList(),
    val selectedProviderId: String = "",
    val selectedModelId: String = "",
    /** 提供商级代理：key 为提供商 id；未设或 inherit 时跟随全局设置。 */
    val providerProxies: Map<String, ProxyConfig> = emptyMap(),
)

/** 桌面支持的四协议加三家订阅（Codex/Gemini/Grok，令牌走 OAuth 加密存储）。 */
val SUPPORTED_PROVIDER_KEYS =
    setOf("openai", "claude", "google", "deepseek", "codex", "grok", "gemini_oauth")

/** 订阅类提供商键：无 API key 与地址字段，鉴权只用 OAuth access token。 */
val SUBSCRIPTION_PROVIDER_KEYS = setOf("codex", "grok", "gemini_oauth")

fun ProviderSetting.isSubscription(): Boolean = providerKey in SUBSCRIPTION_PROVIDER_KEYS

fun ProviderSetting.apiKeyRef(): String = when (this) {
    is ProviderSetting.OpenAI -> apiKey
    is ProviderSetting.Claude -> apiKey
    is ProviderSetting.Google -> apiKey
    is ProviderSetting.DeepSeek -> apiKey
    else -> ""
}

fun ProviderSetting.baseUrlOrEmpty(): String = when (this) {
    is ProviderSetting.OpenAI -> baseUrl
    is ProviderSetting.Claude -> baseUrl
    is ProviderSetting.Google -> baseUrl
    is ProviderSetting.DeepSeek -> baseUrl
    else -> ""
}

/** 保存前校验：协议受支持、密钥只存引用、端点 https（本地除外）。 */
fun ProviderSetting.validatedForDesktop(): ProviderSetting {
    require(providerKey in SUPPORTED_PROVIDER_KEYS) {
        "桌面版暂不支持该提供商类型: $providerKey"
    }
    require(name.isNotBlank()) { "提供商名称不能为空" }
    // 订阅类没有密钥/地址字段可校验：令牌只存凭证库加密条目，
    // 设置本身落盘不含任何令牌。合成的内存请求设置（含令牌）不走落盘，
    // 若误传到这里会因明文密钥被下面的校验拦下。
    if (isSubscription()) return this
    val key = apiKeyRef().trim()
    require(key.isEmpty() || key.startsWith("\$\$")) {
        "密钥只能填凭证库引用（\$\$凭证名），明文密钥不落盘"
    }
    val url = baseUrlOrEmpty().trim().trimEnd('/')
    require(url.isNotBlank()) { "API 地址不能为空" }
    val uri = runCatching { URI(url) }.getOrNull()
        ?: throw IllegalArgumentException("API 地址格式不正确: $url")
    val host = uri.host?.lowercase()
        ?: throw IllegalArgumentException("API 地址缺少主机名: $url")
    val isLocal = host == "localhost" || host == "127.0.0.1" || host == "::1"
    require(uri.scheme == "https" || (uri.scheme == "http" && isLocal)) {
        "API 地址必须使用 https（本地 localhost 可用 http）: $url"
    }
    return this
}

class ProviderStore(private val file: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private companion object {
        const val LABEL = "提供商配置"
    }

    @Synchronized
    fun load(seed: () -> ProviderBook): ProviderBook {
        if (!Files.exists(file)) {
            val seeded = seed()
            save(seeded)
            return seeded
        }
        return runCatching {
            val book = json.decodeFromString<ProviderBook>(Files.readString(file))
            book.copy(providers = book.providers.map { setting ->
                setting.validatedForDesktop()
                    .copyProvider(models = setting.models.map { it.withFilledAbilities() })
            })
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(
                file, LABEL, cause = error,
                fallback = "已回退到默认提供商配置继续运行",
            )
            seed()
        }
    }

    @Synchronized
    fun save(book: ProviderBook) {
        val valid = book.copy(
            providers = book.providers.map { it.validatedForDesktop() },
            providerProxies = book.providerProxies.mapValues { it.value.validated() },
        )
        if (Files.exists(file)) load { ProviderBook() }
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".providers.json.tmp")
        Files.writeString(tmp, json.encodeToString(ProviderBook.serializer(), valid))
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/** 当前选中提供商；选中 id 失效时回退第一个启用的。 */
fun ProviderBook.selected(): ProviderSetting? =
    providers.firstOrNull { it.id.toString() == selectedProviderId && it.enabled }
        ?: providers.firstOrNull { it.enabled }
        ?: providers.firstOrNull()

/** 当前选中模型；未选或失效时回退提供商模型列表第一个。 */
fun ProviderBook.selectedModel(setting: ProviderSetting): Model? =
    (setting.models.firstOrNull { it.modelId == selectedModelId }
        ?: setting.models.firstOrNull())?.withFilledAbilities()

/** 新建四协议设置（UI 新增用）；密钥只收引用。 */
fun newProviderSetting(
    protocol: String,
    name: String,
    baseUrl: String,
    apiKeyRef: String,
    modelId: String,
): ProviderSetting {
    val models = if (modelId.isBlank()) emptyList() else listOf(defaultChatModel(modelId.trim()))
    val setting: ProviderSetting = when (protocol) {
        "openai" -> ProviderSetting.OpenAI(name = name, baseUrl = baseUrl, apiKey = apiKeyRef, models = models)
        "claude" -> ProviderSetting.Claude(name = name, baseUrl = baseUrl, apiKey = apiKeyRef, models = models)
        "google" -> ProviderSetting.Google(name = name, baseUrl = baseUrl, apiKey = apiKeyRef, models = models)
        "deepseek" -> ProviderSetting.DeepSeek(name = name, baseUrl = baseUrl, apiKey = apiKeyRef, models = models)
        else -> throw IllegalArgumentException("未知协议: $protocol")
    }
    return setting.validatedForDesktop()
}

fun ProviderBook.withSelection(providerId: Uuid, modelId: String): ProviderBook =
    copy(selectedProviderId = providerId.toString(), selectedModelId = modelId)
