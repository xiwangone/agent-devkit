package search

import yao.CorruptFileBackup

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.search.DoubaoSearchMode
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchResult
import me.rerere.search.SearchService
import me.rerere.search.SearchServiceOptions
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlin.uuid.Uuid

/**
 * 搜索配置落盘形态（.yao/search.json）：当前选中的一家服务及其参数 + 结果条数。
 * 密钥字段（apiKey / SearXNG password）只允许存凭证库引用（`$$凭证名`）或留空，
 * 明文拒绝落盘；执行时才经凭证库解析成真实值，且只存在于内存副本。
 */
@Serializable
data class SearchBook(
    val options: SearchServiceOptions = SearchServiceOptions.DEFAULT,
    val resultSize: Int = 10,
)

/** 不需要密钥的服务（免 key 直接可用）。 */
val SEARCH_KEYLESS_TYPES = setOf("bing_local", "duckduckgo", "searxng")

/** 密钥可选的服务：留空也能发请求（可能受限流），填引用则带上。 */
val SEARCH_OPTIONAL_KEY_TYPES = setOf("jina")

/** 当前配置里的密钥引用（`$$凭证名` 或空串）；免 key 服务返回空串。 */
fun SearchServiceOptions.secretRef(): String = when (this) {
    is SearchServiceOptions.ZhipuOptions -> apiKey
    is SearchServiceOptions.DoubaoOptions -> apiKey
    is SearchServiceOptions.TavilyOptions -> apiKey
    is SearchServiceOptions.ExaOptions -> apiKey
    is SearchServiceOptions.LinkUpOptions -> apiKey
    is SearchServiceOptions.BraveOptions -> apiKey
    is SearchServiceOptions.MetasoOptions -> apiKey
    is SearchServiceOptions.OllamaOptions -> apiKey
    is SearchServiceOptions.PerplexityOptions -> apiKey
    is SearchServiceOptions.FirecrawlOptions -> apiKey
    is SearchServiceOptions.JinaOptions -> apiKey
    is SearchServiceOptions.BochaOptions -> apiKey
    is SearchServiceOptions.RikkaHubOptions -> apiKey
    is SearchServiceOptions.GrokOptions -> apiKey
    is SearchServiceOptions.TinyfishOptions -> apiKey
    is SearchServiceOptions.SerperOptions -> apiKey
    is SearchServiceOptions.DeepSeekOptions -> apiKey
    is SearchServiceOptions.KimiOptions -> apiKey
    is SearchServiceOptions.SearXNGOptions -> password
    else -> ""
}

/** 把密钥字段替换成 [value] 的内存副本；免 key 服务原样返回。绝不落盘。 */
fun SearchServiceOptions.withSecret(value: String): SearchServiceOptions = when (this) {
    is SearchServiceOptions.ZhipuOptions -> copy(apiKey = value)
    is SearchServiceOptions.DoubaoOptions -> copy(apiKey = value)
    is SearchServiceOptions.TavilyOptions -> copy(apiKey = value)
    is SearchServiceOptions.ExaOptions -> copy(apiKey = value)
    is SearchServiceOptions.LinkUpOptions -> copy(apiKey = value)
    is SearchServiceOptions.BraveOptions -> copy(apiKey = value)
    is SearchServiceOptions.MetasoOptions -> copy(apiKey = value)
    is SearchServiceOptions.OllamaOptions -> copy(apiKey = value)
    is SearchServiceOptions.PerplexityOptions -> copy(apiKey = value)
    is SearchServiceOptions.FirecrawlOptions -> copy(apiKey = value)
    is SearchServiceOptions.JinaOptions -> copy(apiKey = value)
    is SearchServiceOptions.BochaOptions -> copy(apiKey = value)
    is SearchServiceOptions.RikkaHubOptions -> copy(apiKey = value)
    is SearchServiceOptions.GrokOptions -> copy(apiKey = value)
    is SearchServiceOptions.TinyfishOptions -> copy(apiKey = value)
    is SearchServiceOptions.SerperOptions -> copy(apiKey = value)
    is SearchServiceOptions.DeepSeekOptions -> copy(apiKey = value)
    is SearchServiceOptions.KimiOptions -> copy(apiKey = value)
    is SearchServiceOptions.SearXNGOptions -> copy(password = value)
    else -> this
}

/**
 * 本次请求实际打到的接口基址，供凭证 destination 绑定校验。
 * 固定端点的服务写死基址；可自定义地址的服务取配置值；免 key 返回 null。
 */
fun SearchServiceOptions.endpointUrl(): String? = when (this) {
    is SearchServiceOptions.ZhipuOptions -> "https://open.bigmodel.cn/api/paas/v4"
    is SearchServiceOptions.DoubaoOptions -> "https://open.feedcoopapi.com/search_api"
    is SearchServiceOptions.TavilyOptions -> "https://api.tavily.com"
    is SearchServiceOptions.ExaOptions -> "https://api.exa.ai"
    is SearchServiceOptions.LinkUpOptions -> "https://api.linkup.so/v1"
    is SearchServiceOptions.BraveOptions -> "https://api.search.brave.com/res/v1"
    is SearchServiceOptions.MetasoOptions -> "https://metaso.cn/api/v1"
    is SearchServiceOptions.OllamaOptions -> "https://ollama.com/api"
    is SearchServiceOptions.PerplexityOptions -> "https://api.perplexity.ai"
    is SearchServiceOptions.FirecrawlOptions -> "https://api.firecrawl.dev/v2"
    is SearchServiceOptions.JinaOptions -> searchUrl.ifBlank { "https://s.jina.ai/" }
    is SearchServiceOptions.BochaOptions -> "https://api.bochaai.com/v1"
    is SearchServiceOptions.RikkaHubOptions -> "https://api.rikka-ai.com/v1"
    is SearchServiceOptions.GrokOptions -> customUrl.ifBlank { "https://api.x.ai/v1/responses" }
    is SearchServiceOptions.TinyfishOptions -> "https://api.search.tinyfish.ai"
    is SearchServiceOptions.SerperOptions -> "https://google.serper.dev"
    is SearchServiceOptions.DeepSeekOptions -> "https://api.deepseek.com/v1"
    is SearchServiceOptions.KimiOptions -> baseUrl.ifBlank { "https://api.moonshot.cn/v1" }
    is SearchServiceOptions.SearXNGOptions -> url.ifBlank { null }
    else -> null
}

/** 保存前校验：密钥只存引用、自定义地址 https（自建 SearXNG 与本地除外）、条数范围。 */
fun SearchBook.validated(): SearchBook {
    require(resultSize in 1..50) { "结果条数须在 1..50 之间: $resultSize" }
    val ref = options.secretRef().trim()
    require(ref.isEmpty() || (ref.startsWith("\$\$") && ref.length > 2 && !ref.contains(' '))) {
        "密钥只能填凭证库引用（\$\$凭证名），明文密钥不落盘"
    }
    when (val o = options) {
        is SearchServiceOptions.JinaOptions -> {
            requireHttpsUrl(o.searchUrl, "Jina 搜索地址")
            requireHttpsUrl(o.scrapeUrl, "Jina 抓取地址")
        }
        is SearchServiceOptions.GrokOptions -> requireHttpsUrl(o.customUrl, "Grok 接口地址")
        is SearchServiceOptions.KimiOptions -> requireHttpsUrl(o.baseUrl, "Kimi 接口地址")
        is SearchServiceOptions.SearXNGOptions -> {
            // 自建实例常见于局域网 http，放行 http/https，仍要求是合法 URL。
            if (o.url.isNotBlank()) {
                val uri = runCatching { URI(o.url.trim()) }.getOrNull()
                require(uri != null && (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()) {
                    "SearXNG 地址格式不正确: ${o.url}"
                }
            }
        }
        else -> Unit
    }
    return copy(options = options.withSecret(ref))
}

private fun requireHttpsUrl(url: String, label: String) {
    if (url.isBlank()) return
    val uri = runCatching { URI(url.trim()) }.getOrNull()
        ?: throw IllegalArgumentException("$label 格式不正确: $url")
    val host = uri.host?.lowercase()
        ?: throw IllegalArgumentException("$label 缺少主机名: $url")
    val isLocal = host == "localhost" || host == "127.0.0.1" || host == "::1"
    require(uri.scheme == "https" || (uri.scheme == "http" && isLocal)) {
        "$label 必须使用 https（本地 localhost 可用 http）: $url"
    }
}

class SearchStore(private val file: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private companion object {
        const val LABEL = "搜索配置"
    }

    /**
     * 读取配置；文件不存在返回默认（DuckDuckGo 免 key）。
     * 文件损坏或含明文密钥时备份原件并显式提示，再回退默认继续运行。
     */
    @Synchronized
    fun load(): SearchBook {
        if (!Files.exists(file)) return SearchBook()
        return runCatching {
            json.decodeFromString<SearchBook>(Files.readString(file)).validated()
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, LABEL, cause = error)
            SearchBook()
        }
    }

    @Synchronized
    fun save(book: SearchBook) {
        val valid = book.validated()
        load()
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".search.json.tmp")
        Files.writeString(tmp, json.encodeToString(SearchBook.serializer(), valid))
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/**
 * 凭证引用解析钩子：入参为凭证名（不带 `$$`）与本次接口基址（可空），
 * 返回真实值；未授权/不存在/目的地不匹配返回 null，调用方显式报错。
 * 集成侧接凭证库 HTTP_HEADER 用途授权门 + destination 绑定。
 */
fun interface SearchCredentialResolver {
    fun resolve(name: String, destinationUrl: String?): String?
}

/**
 * 把配置里的密钥引用解析成真实值的内存副本。
 * 需 key 的服务未填引用、或解析不到（未授权/不存在），直接抛错说明，
 * 不发无密钥请求去撞一个含糊的远端报错。
 */
fun SearchBook.resolvedOptions(resolver: SearchCredentialResolver): SearchServiceOptions {
    val ref = options.secretRef().trim()
    if (ref.isEmpty()) {
        require(options.typeKey in SEARCH_KEYLESS_TYPES || options.typeKey in SEARCH_OPTIONAL_KEY_TYPES) {
            "搜索服务 ${options.displayName} 未配置密钥引用：在搜索设置里填 \$\$凭证名（先在凭证库建好并授权）"
        }
        return options
    }
    val name = ref.removePrefix("\$\$")
    val value = resolver.resolve(name, options.endpointUrl())
        ?: throw IllegalStateException(
            "凭证 \$\$$name 未授权或不存在：去凭证库确认该凭证存在，并授予 HTTP 请求头用途",
        )
    return options.withSecret(value)
}

/** UI 参数字段规格：文本 / 开关 / 整数三类，值统一以字符串进出。 */
data class SearchFieldSpec(
    val key: String,
    val label: String,
    val value: String,
    val kind: Kind = Kind.TEXT,
) {
    enum class Kind { TEXT, BOOL, INT }
}

/** 某家服务除密钥外的可编辑参数（供设置 UI 渲染）。 */
fun searchOptionFields(options: SearchServiceOptions): List<SearchFieldSpec> = when (options) {
    is SearchServiceOptions.TavilyOptions -> listOf(
        SearchFieldSpec("depth", "深度（basic/advanced）", options.depth),
        SearchFieldSpec("includeAnswer", "附带综合回答", options.includeAnswer.toString(), SearchFieldSpec.Kind.BOOL),
    )
    is SearchServiceOptions.DoubaoOptions -> listOf(
        SearchFieldSpec("mode", "模式（custom/global）", options.mode.name.lowercase()),
    )
    is SearchServiceOptions.SearXNGOptions -> listOf(
        SearchFieldSpec("url", "实例地址", options.url),
        SearchFieldSpec("engines", "引擎（逗号分隔，可空）", options.engines),
        SearchFieldSpec("language", "语言（可空）", options.language),
        SearchFieldSpec("username", "用户名（可空）", options.username),
    )
    is SearchServiceOptions.LinkUpOptions -> listOf(
        SearchFieldSpec("depth", "深度（standard/deep）", options.depth),
    )
    is SearchServiceOptions.PerplexityOptions -> listOf(
        SearchFieldSpec("maxTokens", "maxTokens（可空）", options.maxTokens?.toString() ?: "", SearchFieldSpec.Kind.INT),
        SearchFieldSpec("maxTokensPerPage", "maxTokensPerPage（可空）", options.maxTokensPerPage?.toString() ?: "", SearchFieldSpec.Kind.INT),
    )
    is SearchServiceOptions.JinaOptions -> listOf(
        SearchFieldSpec("searchUrl", "搜索地址", options.searchUrl),
        SearchFieldSpec("scrapeUrl", "抓取地址", options.scrapeUrl),
    )
    is SearchServiceOptions.BochaOptions -> listOf(
        SearchFieldSpec("summary", "附带摘要", options.summary.toString(), SearchFieldSpec.Kind.BOOL),
    )
    is SearchServiceOptions.RikkaHubOptions -> listOf(
        SearchFieldSpec("depth", "深度（standard/deep）", options.depth),
    )
    is SearchServiceOptions.GrokOptions -> listOf(
        SearchFieldSpec("model", "模型", options.model),
        SearchFieldSpec("customUrl", "接口地址", options.customUrl),
        SearchFieldSpec("systemPrompt", "系统提示词", options.systemPrompt),
    )
    is SearchServiceOptions.KimiOptions -> listOf(
        SearchFieldSpec("baseUrl", "接口地址", options.baseUrl),
    )
    else -> emptyList()
}

/** 按类型 + 密钥引用 + 参数字段值构造配置；同类型编辑时保留原 id。 */
fun buildSearchOptions(
    typeKey: String,
    secretRef: String,
    fields: Map<String, String>,
    keepId: Uuid? = null,
): SearchServiceOptions {
    val base = SearchServiceOptions.create(typeKey)
    val withFields: SearchServiceOptions = when (base) {
        is SearchServiceOptions.TavilyOptions -> base.copy(
            depth = fields["depth"]?.trim()?.ifEmpty { "advanced" } ?: base.depth,
            includeAnswer = fields["includeAnswer"]?.toBooleanStrictOrNull() ?: base.includeAnswer,
        )
        is SearchServiceOptions.DoubaoOptions -> base.copy(
            mode = when (fields["mode"]?.trim()?.lowercase()) {
                "global" -> DoubaoSearchMode.GLOBAL
                else -> DoubaoSearchMode.CUSTOM
            },
        )
        is SearchServiceOptions.SearXNGOptions -> base.copy(
            url = fields["url"]?.trim() ?: base.url,
            engines = fields["engines"]?.trim() ?: base.engines,
            language = fields["language"]?.trim() ?: base.language,
            username = fields["username"]?.trim() ?: base.username,
        )
        is SearchServiceOptions.LinkUpOptions -> base.copy(
            depth = fields["depth"]?.trim()?.ifEmpty { "standard" } ?: base.depth,
        )
        is SearchServiceOptions.PerplexityOptions -> base.copy(
            maxTokens = fields["maxTokens"]?.trim()?.toIntOrNull(),
            maxTokensPerPage = fields["maxTokensPerPage"]?.trim()?.toIntOrNull(),
        )
        is SearchServiceOptions.JinaOptions -> base.copy(
            searchUrl = fields["searchUrl"]?.trim()?.ifEmpty { base.searchUrl } ?: base.searchUrl,
            scrapeUrl = fields["scrapeUrl"]?.trim()?.ifEmpty { base.scrapeUrl } ?: base.scrapeUrl,
        )
        is SearchServiceOptions.BochaOptions -> base.copy(
            summary = fields["summary"]?.toBooleanStrictOrNull() ?: base.summary,
        )
        is SearchServiceOptions.RikkaHubOptions -> base.copy(
            depth = fields["depth"]?.trim()?.ifEmpty { "standard" } ?: base.depth,
        )
        is SearchServiceOptions.GrokOptions -> base.copy(
            model = fields["model"]?.trim()?.ifEmpty { base.model } ?: base.model,
            customUrl = fields["customUrl"]?.trim()?.ifEmpty { base.customUrl } ?: base.customUrl,
            systemPrompt = fields["systemPrompt"] ?: base.systemPrompt,
        )
        is SearchServiceOptions.KimiOptions -> base.copy(
            baseUrl = fields["baseUrl"]?.trim()?.ifEmpty { base.baseUrl } ?: base.baseUrl,
        )
        else -> base
    }
    val withKey = withFields.withSecret(secretRef.trim())
    if (keepId == null) return withKey
    // id 是只读的抽象属性，逐类型 copy 保留；免 key 两家同样处理。
    return when (withKey) {
        is SearchServiceOptions.BingLocalOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.DuckDuckGoOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.ZhipuOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.DoubaoOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.TavilyOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.ExaOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.SearXNGOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.LinkUpOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.BraveOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.MetasoOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.OllamaOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.PerplexityOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.FirecrawlOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.JinaOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.BochaOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.RikkaHubOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.GrokOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.TinyfishOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.SerperOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.DeepSeekOptions -> withKey.copy(id = keepId)
        is SearchServiceOptions.KimiOptions -> withKey.copy(id = keepId)
    }
}

private const val SEARCH_ITEM_TEXT_MAX_CHARS = 4_000

private val resultJson = Json {
    prettyPrint = true
    explicitNulls = false
}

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

private fun JsonElement.obj(): JsonObject = (this as? JsonObject) ?: JsonObject(emptyMap())

private fun genericQuerySchema(): InputSchema.Obj = InputSchema.Obj(
    properties = buildJsonObject {
        put("query", buildJsonObject {
            put("type", "string")
            put("description", "Search keywords")
        })
    },
    required = listOf("query"),
)

private fun genericFetchSchema(): InputSchema.Obj = InputSchema.Obj(
    properties = buildJsonObject {
        put("url", buildJsonObject {
            put("type", "string")
            put("description", "The absolute http(s) URL to read")
        })
        put("mode", buildJsonObject {
            put("type", "string")
            put("description", "article (default), text, links, or metadata; only some services support it")
        })
    },
    required = listOf("url"),
)

/** 搜索结果格式化：附今日日期与检索时间、条目短 id/序号，单条正文截断防灌满上下文。 */
internal fun formatSearchResult(result: SearchResult): JsonObject {
    val stamped = result.copy(retrievedAt = OffsetDateTime.now().toString())
    val encoded = resultJson.encodeToJsonElement(stamped).jsonObject
    val items = encoded["items"]?.jsonArray ?: JsonArray(emptyList())
    val decorated = JsonArray(items.mapIndexed { index, item ->
        val obj = item.jsonObject
        JsonObject(obj.toMutableMap().apply {
            put("id", JsonPrimitive(Uuid.random().toString().take(6)))
            put("index", JsonPrimitive(index + 1))
            val text = (this["text"] as? JsonPrimitive)?.contentOrNull
            if (text != null && text.length > SEARCH_ITEM_TEXT_MAX_CHARS) {
                put(
                    "text",
                    JsonPrimitive(
                        text.take(SEARCH_ITEM_TEXT_MAX_CHARS) +
                            "… [truncated ${text.length - SEARCH_ITEM_TEXT_MAX_CHARS} chars; use web_fetch with this item's url for full text]",
                    ),
                )
            }
        })
    })
    return buildJsonObject {
        put("today", LocalDate.now().toString())
        encoded.forEach { (k, v) -> if (k != "items") put(k, v) }
        put("items", decorated)
    }
}

/**
 * 搜索工具集：web_search + web_fetch，均为读操作，免审批。
 * 参数 schema 随当前配置的服务走（各家参数不同）；配置每次执行时现读，
 * 设置里切换服务后无需重启。密钥只经 [resolver] 解析，不进工具入参/历史。
 */
fun createSearchTools(store: SearchStore, resolver: SearchCredentialResolver): List<Tool> = listOf(
    Tool(
        name = "web_search",
        description = """
            Search the web for up-to-date or specific information.
            Use this when the user asks for the latest news, current facts, or needs verification.
            Prefer primary sources and inspect each result's title, URL, publication date, and content.
            If sources conflict or data is missing, run another focused search
            or use web_fetch to verify before answering.
            Response: today (local date), retrievedAt (retrieval time, never a publication date),
            items[] with id, index, title, url, publishedDate/highlights when supplied, and text.
        """.trimIndent(),
        parameters = {
            runCatching {
                val options = store.load().options
                SearchService.getService(options).parameters(options)
            }.onFailure { error ->
                yao.UserWarnings.postOnce(
                    "search-schema-fallback",
                    "⚠️ 搜索配置读取失败，工具参数已回退通用形态: ${error.message}",
                )
            }.getOrNull() ?: genericQuerySchema()
        },
        needsApproval = { false },
        execute = { input ->
            guarded {
                val book = store.load()
                val options = book.resolvedOptions(resolver)
                val service = SearchService.getService(options)
                val result = service.search(
                    params = input.obj(),
                    commonOptions = SearchCommonOptions(resultSize = book.resultSize),
                    serviceOptions = options,
                ).getOrThrow()
                textResult(formatSearchResult(result))
            }
        },
    ),
    Tool(
        name = "web_fetch",
        description = """
            Fetch a URL and return its readable page content.
            Use this when the user requests content from a specific page, when search snippets
            are insufficient, or when a current claim needs verification against a specific source.
            Availability depends on the configured search service; if unsupported, the error says so.
        """.trimIndent(),
        parameters = {
            runCatching {
                val options = store.load().options
                SearchService.getService(options).scrapingParameters(options)
            }.onFailure { error ->
                yao.UserWarnings.postOnce(
                    "search-fetch-schema-fallback",
                    "⚠️ 搜索配置读取失败，抓取工具参数已回退通用形态: ${error.message}",
                )
            }.getOrNull() ?: genericFetchSchema()
        },
        needsApproval = { false },
        execute = { input ->
            guarded {
                val book = store.load()
                val options = book.resolvedOptions(resolver)
                val service = SearchService.getService(options)
                if (service.scrapingParameters(options) == null) {
                    error(
                        "当前搜索服务 ${options.displayName} 不支持抓取网页；" +
                            "在搜索设置里换一家支持抓取的服务（如 Tavily/Exa/Firecrawl/Jina/Bing/DuckDuckGo/SearXNG）",
                    )
                }
                val params = input.obj()
                val url = (params["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                require(url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
                    "url 必须是 http(s) 绝对地址: $url"
                }
                val result = service.scrape(
                    params = params,
                    commonOptions = SearchCommonOptions(resultSize = book.resultSize),
                    serviceOptions = options,
                ).getOrThrow()
                val stamped = result.copy(retrievedAt = OffsetDateTime.now().toString())
                textResult(resultJson.encodeToJsonElement(stamped).jsonObject)
            }
        },
    ),
)
