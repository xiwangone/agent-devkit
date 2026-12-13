package providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.google.CODE_ASSIST_SAFETY_CATEGORIES
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ProviderKeyRefs
import oauth.OAuthAccount
import oauth.OAuthEndpoints
import oauth.OAuthProvider
import oauth.OAuthTokenProvider
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.uuid.Uuid

/**
 * 三家订阅（Codex / Gemini / Grok）的桌面提供商实现。
 *
 * 鉴权只用 OAuth access token（经 [OAuthTokenProvider.acquire] 取得，
 * 过期自动刷新、失败显式报错、不回退 API key）。令牌只出现在内存中的
 * 请求头与合成设置里，不落盘、不进日志：合成设置若误走落盘校验会被
 * 明文密钥规则拦下；日志形态一律经 [redactedHeadersForLog]。
 *
 * 请求形态：
 * - Codex：Responses 协议打 chatgpt.com/backend-api/codex，
 *   Bearer + ChatGPT-Account-Id + OpenAI-Beta + originator + codex UA；
 *   模型清单 GET /models?client_version=…（只取 visibility=list）。
 * - Grok：Responses 协议打 api.x.ai/v1，Bearer + grok-cli UA；
 *   模型清单 GET /models（data 数组，图片/视频模型按名标注类型）。
 * - Gemini：Cloud Code Assist 的 v1internal:streamGenerateContent，
 *   请求体为 {project, model, request} 包裹的 Gemini 形态，
 *   Bearer + 客户端 UA；模型清单 POST v1internal:fetchAvailableModels。
 */

const val CODEX_API_BASE = "https://chatgpt.com/backend-api/codex"
const val CODEX_CLIENT_VERSION = "0.174.0"
const val GROK_API_BASE = "https://api.x.ai/v1"

/** Codex UA 形态：后端按此判定客户端版本做模型路由，缺失会 404。 */
fun codexUserAgent(): String {
    val os = System.getProperty("os.name")?.takeIf { it.isNotBlank() } ?: "Desktop"
    val arch = System.getProperty("os.arch")?.takeIf { it.isNotBlank() } ?: "x86_64"
    return "codex_cli_rs/$CODEX_CLIENT_VERSION ($os; $arch)"
}

/** 订阅设置对应的 OAuth 服务商；非订阅设置返回 null。 */
fun ProviderSetting.subscriptionProvider(): OAuthProvider? = when (this) {
    is ProviderSetting.Codex -> OAuthProvider.CODEX
    is ProviderSetting.GeminiOAuth -> OAuthProvider.GEMINI
    is ProviderSetting.Grok -> OAuthProvider.GROK
    else -> null
}

/** 内置订阅提供商条目（稳定 id，模型清单登录后拉取，不预置假模型）。 */
fun subscriptionProviderSettings(): List<ProviderSetting> = listOf(
    ProviderSetting.Codex(
        id = Uuid.parse("7ce7e322-b995-4b0c-9d48-42e08dcfcdda"),
        name = "Codex 订阅",
        enabled = true,
    ),
    ProviderSetting.GeminiOAuth(
        id = Uuid.parse("2b6c1f84-73ad-4e35-b0c7-1a9e4d5f8c21"),
        name = "Gemini 订阅",
        enabled = true,
    ),
    ProviderSetting.Grok(
        id = Uuid.parse("8f3e1d20-4b6a-4c9e-a1f2-9d5c7e0b3a44"),
        name = "Grok 订阅",
        enabled = true,
    ),
)

/**
 * 保证提供商列表含三家订阅项（缺哪家补哪家，已有条目含已拉模型原样保留）。
 * 订阅项为内置项：在管理界面删除后下次读取会恢复，避免误删后找不回来。
 */
fun ProviderBook.withSubscriptionProviders(): ProviderBook {
    val present = providers.map { it.providerKey }.toSet()
    val missing = subscriptionProviderSettings().filter { it.providerKey !in present }
    return if (missing.isEmpty()) this else copy(providers = providers + missing)
}

/**
 * 订阅请求的全部请求头（含 Authorization）。只供发请求用；
 * 需要记录时用 [redactedHeadersForLog]，不要直接打印本列表。
 */
fun subscriptionHeaders(
    account: OAuthAccount,
    stream: Boolean = false,
): List<CustomHeader> = buildList {
    add(CustomHeader("Authorization", "Bearer ${account.accessToken}"))
    when (account.provider) {
        OAuthProvider.CODEX -> {
            add(CustomHeader("ChatGPT-Account-Id", account.accountId))
            add(CustomHeader("OpenAI-Beta", "responses=experimental"))
            add(CustomHeader("originator", "codex_cli_rs"))
            add(CustomHeader("User-Agent", codexUserAgent()))
        }
        OAuthProvider.GEMINI ->
            add(CustomHeader("User-Agent", OAuthEndpoints.GEMINI_USER_AGENT))
        OAuthProvider.GROK ->
            add(CustomHeader("User-Agent", OAuthEndpoints.GROK_USER_AGENT))
    }
    if (stream) add(CustomHeader("Accept", "text/event-stream"))
}

/** 请求头的日志形态：Authorization 只留 scheme，令牌本体不出现。 */
fun redactedHeadersForLog(headers: List<CustomHeader>): String =
    headers.joinToString(", ") { header ->
        if (header.name.equals("Authorization", ignoreCase = true)) {
            val scheme = header.value.substringBefore(' ').takeIf { it.isNotBlank() } ?: "Bearer"
            "${header.name}: $scheme <redacted>"
        } else {
            "${header.name}: ${header.value}"
        }
    }

/**
 * Codex/Grok 的内存合成设置：Responses 实现按 apiKey 拼 Bearer 头，
 * 这里把 access token 放进去正好落到同一请求头。仅内存使用，
 * 绝不落盘（落盘校验会以明文密钥拒绝，正是防线）。
 */
internal fun syntheticResponsesSetting(
    setting: ProviderSetting,
    account: OAuthAccount,
): ProviderSetting.OpenAI = ProviderSetting.OpenAI(
    id = setting.id,
    enabled = setting.enabled,
    name = setting.name,
    models = setting.models,
    baseUrl = when (account.provider) {
        OAuthProvider.CODEX -> CODEX_API_BASE
        OAuthProvider.GROK -> GROK_API_BASE
        OAuthProvider.GEMINI ->
            throw IllegalArgumentException("Gemini 订阅不走 Responses 合成设置")
    },
    apiKey = account.accessToken,
    useResponseApi = true,
)

/** 订阅参数加工：附加请求头与推理档位（Authorization 由合成设置拼，不重复加）。 */
internal fun subscriptionParams(
    params: TextGenerationParams,
    account: OAuthAccount,
    stream: Boolean,
): TextGenerationParams {
    val extraHeaders = subscriptionHeaders(account, stream)
        .filterNot { it.name.equals("Authorization", ignoreCase = true) }
    val effort = if (ModelAbility.REASONING in params.model.abilities) {
        when (account.provider) {
            OAuthProvider.CODEX -> codexReasoningEffort(params.reasoningLevel)
            OAuthProvider.GROK -> grokReasoningEffort(params.reasoningLevel)
            OAuthProvider.GEMINI -> null
        }
    } else {
        null
    }
    return params.copy(
        customHeaders = params.customHeaders + extraHeaders,
        customBody = params.customBody + listOfNotNull(
            effort?.let { value ->
                CustomBody(
                    key = "reasoning",
                    value = buildJsonObject {
                        put("effort", value)
                        if (account.provider == OAuthProvider.CODEX) put("summary", "auto")
                    },
                )
            },
        ),
    )
}

internal fun codexReasoningEffort(level: ReasoningLevel): String? = when (level) {
    ReasoningLevel.AUTO -> null
    ReasoningLevel.OFF -> "none"
    ReasoningLevel.LOW -> "low"
    ReasoningLevel.MEDIUM -> "medium"
    ReasoningLevel.HIGH -> "high"
    ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "xhigh"
}

internal fun grokReasoningEffort(level: ReasoningLevel): String? = when (level) {
    ReasoningLevel.AUTO, ReasoningLevel.OFF -> null
    ReasoningLevel.LOW -> "low"
    ReasoningLevel.MEDIUM -> "medium"
    ReasoningLevel.HIGH, ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "high"
}

// ------------------------------------------------------------ 模型清单解析

private val subscriptionJson = Json { ignoreUnknownKeys = true }

private fun JsonObject.stringField(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.boolField(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

/** Codex /models 响应：只取 visibility=list 的条目。 */
fun parseCodexModels(body: String): List<Model> {
    val root = runCatching { subscriptionJson.parseToJsonElement(body) as? JsonObject }
        .getOrNull() ?: throw IllegalStateException("Codex 模型清单响应无法解析")
    val models = root["models"] as? JsonArray ?: return emptyList()
    return models.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        if (item.stringField("visibility") != "list") return@mapNotNull null
        val slug = item.stringField("slug")?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        val modalities = (item["input_modalities"] as? JsonArray)
            ?.mapNotNull { modality ->
                when ((modality as? JsonPrimitive)?.contentOrNull) {
                    "text" -> Modality.TEXT
                    "image" -> Modality.IMAGE
                    else -> null
                }
            }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf(Modality.TEXT, Modality.IMAGE)
        Model(
            modelId = slug,
            displayName = item.stringField("display_name")?.takeIf { it.isNotBlank() } ?: slug,
            inputModalities = modalities,
            abilities = buildList {
                add(ModelAbility.TOOL)
                val levels = item["supported_reasoning_levels"] as? JsonArray
                if (!levels.isNullOrEmpty() ||
                    item.boolField("supports_reasoning_summaries") == true
                ) {
                    add(ModelAbility.REASONING)
                }
            },
        )
    }
}

/** Grok /models 响应：data 数组；图片/视频模型按名标注类型。 */
fun parseGrokModels(body: String): List<Model> {
    val root = runCatching { subscriptionJson.parseToJsonElement(body) as? JsonObject }
        .getOrNull() ?: throw IllegalStateException("Grok 模型清单响应无法解析")
    val models = root["data"] as? JsonArray ?: return emptyList()
    return models.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.stringField("id")?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        when {
            id.contains("image", ignoreCase = true) -> Model(
                modelId = id,
                displayName = id,
                type = ModelType.IMAGE,
                inputModalities = listOf(Modality.TEXT),
                outputModalities = listOf(Modality.IMAGE),
            )
            id.contains("video", ignoreCase = true) -> Model(
                modelId = id,
                displayName = id,
                type = ModelType.VIDEO,
                inputModalities = listOf(Modality.TEXT),
                outputModalities = listOf(Modality.VIDEO),
            )
            else -> Model(
                modelId = id,
                displayName = id,
                inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
            )
        }
    }
}

/** fetchAvailableModels 已知不可用的模型 id（服务端广告但生成端点拒绝）。 */
internal val GEMINI_DENIED_MODEL_IDS = setOf("gemini-3.1-pro-high")

/** Gemini fetchAvailableModels 响应：models 对象，滤内部条目与已知不可用 id。 */
fun parseGeminiModels(body: String): List<Model> {
    val root = runCatching { subscriptionJson.parseToJsonElement(body) as? JsonObject }
        .getOrNull() ?: throw IllegalStateException("Gemini 模型清单响应无法解析")
    val modelsElement = root["models"]
    if (modelsElement == null || modelsElement is JsonNull) return emptyList()
    val models = modelsElement as? JsonObject
        ?: throw IllegalStateException("Gemini 模型清单响应无法解析")
    return models.mapNotNull { (modelId, element) ->
        val item = element as? JsonObject ?: return@mapNotNull null
        if (item.boolField("isInternal") == true) return@mapNotNull null
        if (modelId in GEMINI_DENIED_MODEL_IDS) return@mapNotNull null
        Model(
            modelId = modelId,
            displayName = item.stringField("displayName")?.takeIf { it.isNotBlank() }
                ?: modelId,
            inputModalities = if (item.boolField("supportsImages") == true) {
                listOf(Modality.TEXT, Modality.IMAGE)
            } else {
                listOf(Modality.TEXT)
            },
            abilities = buildList {
                add(ModelAbility.TOOL)
                if (item.boolField("supportsThinking") == true &&
                    !modelId.contains("gpt-oss", ignoreCase = true)
                ) {
                    add(ModelAbility.REASONING)
                }
            },
        )
    }
}

/** 服务端错误消息提取（只取 message 字段并截断，不回显响应原文）。 */
internal fun subscriptionErrorDetail(body: String): String? {
    val root = runCatching { subscriptionJson.parseToJsonElement(body) as? JsonObject }
        .getOrNull() ?: return null
    val error = root["error"]
    val message = when (error) {
        is JsonObject -> error.stringField("message")
        is JsonPrimitive -> error.contentOrNull
        else -> null
    }
    return message?.takeIf { it.isNotBlank() }?.take(300)
}

// ------------------------------------------------------------ Codex / Grok

/**
 * Responses 协议订阅提供商共用实现（Codex 与 Grok 只有端点、请求头、
 * 模型清单形态不同）。401 时显式提示重新登录，不静默重试或换账号。
 */
private class ResponsesSubscriptionProvider<T : ProviderSetting>(
    private val client: OkHttpClient,
    private val tokens: OAuthTokenProvider,
    private val oauthProvider: OAuthProvider,
) : Provider<T> {

    override suspend fun listModels(providerSetting: T): List<Model> =
        withContext(Dispatchers.IO) {
            val account = tokens.acquire(oauthProvider)
            val url = when (oauthProvider) {
                OAuthProvider.CODEX ->
                    "$CODEX_API_BASE/models?client_version=$CODEX_CLIENT_VERSION"
                OAuthProvider.GROK -> "$GROK_API_BASE/models"
                OAuthProvider.GEMINI -> error("Gemini 订阅不走 Responses 模型清单")
            }
            val request = Request.Builder()
                .url(url)
                .apply {
                    subscriptionHeaders(account).forEach { header(it.name, it.value) }
                }
                .get()
                .build()
            val (status, body) = client.newCall(request).execute().use { response ->
                response.code to (response.body?.string() ?: "")
            }
            if (status !in 200..299) {
                throw subscriptionHttpError(oauthProvider, "拉取模型清单", status, body)
            }
            when (oauthProvider) {
                OAuthProvider.CODEX -> parseCodexModels(body)
                OAuthProvider.GROK -> parseGrokModels(body)
                OAuthProvider.GEMINI -> error("unreachable")
            }
        }

    override suspend fun generateText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val account = withContext(Dispatchers.IO) { tokens.acquire(oauthProvider) }
        return try {
            ResponseAPI(streamClient()).generateText(
                providerSetting = syntheticResponsesSetting(providerSetting, account),
                messages = withDefaultInstructions(messages),
                params = subscriptionParams(params, account, stream = false),
            )
        } catch (error: Exception) {
            throw mapUnauthorized(oauthProvider, error)
        }
    }

    override suspend fun streamText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        // acquire 含可能的网络刷新：放 IO 线程，失败在流开始前显式抛出。
        val account = withContext(Dispatchers.IO) { tokens.acquire(oauthProvider) }
        return ResponseAPI(streamClient()).streamText(
            providerSetting = syntheticResponsesSetting(providerSetting, account),
            messages = withDefaultInstructions(messages),
            params = subscriptionParams(params, account, stream = true),
        ).catch { error ->
            throw if (error is Exception) mapUnauthorized(oauthProvider, error) else error
        }
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> {
        throw IllegalStateException(
            "${OAuthTokenProvider.displayName(oauthProvider)} 订阅暂未接图片生成；" +
                "请改用媒体生成配置，不要假装可用",
        )
    }

    /** Codex 后端需要 system/instructions 项；调用方没给时补通用一条。 */
    private fun withDefaultInstructions(messages: List<UIMessage>): List<UIMessage> =
        if (oauthProvider != OAuthProvider.CODEX ||
            messages.any { it.role == MessageRole.SYSTEM }
        ) {
            messages
        } else {
            listOf(UIMessage.system("You are a helpful assistant.")) + messages
        }

    /** 部分订阅后端流式响应缺 Content-Type，补上 SSE 类型供解码器识别。 */
    private fun streamClient(): OkHttpClient = client.newBuilder()
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.isSuccessful && response.header("Content-Type") == null) {
                val body = response.body
                response.newBuilder()
                    .header("Content-Type", "text/event-stream")
                    .body(
                        body.source().asResponseBody(
                            contentType = "text/event-stream".toMediaType(),
                            contentLength = body.contentLength(),
                        ),
                    )
                    .build()
            } else {
                response
            }
        }
        .build()
}

internal fun subscriptionHttpError(
    provider: OAuthProvider,
    action: String,
    status: Int,
    body: String,
): IllegalStateException {
    val name = OAuthTokenProvider.displayName(provider)
    val detail = subscriptionErrorDetail(body)
    val hint = if (status == 401 || status == 403) {
        "；令牌可能已失效，请在「OAuth 登录」重新登录"
    } else {
        ""
    }
    return IllegalStateException(
        "$name 订阅$action 失败：HTTP $status${detail?.let { "（$it）" } ?: ""}$hint",
    )
}

/** 401/403 显式指向重新登录；其余错误原样上抛，不吞、不换路。 */
internal fun mapUnauthorized(provider: OAuthProvider, error: Exception): Exception {
    val message = error.message ?: return error
    val unauthorized = message.contains("401") || message.contains("403") ||
        message.contains("unauthorized", ignoreCase = true)
    return if (unauthorized) {
        IllegalStateException(
            "${OAuthTokenProvider.displayName(provider)} 订阅请求被拒绝（令牌可能已失效）：" +
                "${message.take(300)}；请在「OAuth 登录」重新登录",
            error,
        )
    } else {
        error
    }
}

class CodexSubscriptionProvider(
    client: OkHttpClient,
    tokens: OAuthTokenProvider,
) : Provider<ProviderSetting.Codex> by ResponsesSubscriptionProvider<ProviderSetting.Codex>(
    client, tokens, OAuthProvider.CODEX,
)

class GrokSubscriptionProvider(
    client: OkHttpClient,
    tokens: OAuthTokenProvider,
) : Provider<ProviderSetting.Grok> by ResponsesSubscriptionProvider<ProviderSetting.Grok>(
    client, tokens, OAuthProvider.GROK,
)

// ------------------------------------------------------------ Gemini

/**
 * Gemini 订阅：Cloud Code Assist 包裹形态。消息转换复用 core 的
 * GoogleProvider 请求构造与候选解析，本类只做包裹、端点回落与流适配。
 * 端点回落只发生在尚未向下游发出任何片段时，避免回复重复；
 * 全部失败显式抛错并带最后一次原因。
 */
class GeminiSubscriptionProvider(
    private val client: OkHttpClient,
    private val tokens: OAuthTokenProvider,
) : Provider<ProviderSetting.GeminiOAuth> {

    private val wire = GoogleProvider(client)

    override suspend fun listModels(
        providerSetting: ProviderSetting.GeminiOAuth,
    ): List<Model> = withContext(Dispatchers.IO) {
        val account = tokens.acquire(OAuthProvider.GEMINI)
        var lastError: Exception? = null
        for (endpoint in OAuthEndpoints.GEMINI_GENERATE_URLS) {
            try {
                val request = Request.Builder()
                    .url("$endpoint/v1internal:fetchAvailableModels")
                    .apply {
                        subscriptionHeaders(account).forEach { header(it.name, it.value) }
                    }
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
                val (status, body) = client.newCall(request).execute().use { response ->
                    response.code to (response.body?.string() ?: "")
                }
                if (status !in 200..299) {
                    throw subscriptionHttpError(
                        OAuthProvider.GEMINI, "拉取模型清单", status, body,
                    )
                }
                return@withContext parseGeminiModels(body)
            } catch (error: Exception) {
                lastError = error
                // 鉴权类失败换端点也不会好，直接显式失败。
                if (error.message?.contains("HTTP 401") == true ||
                    error.message?.contains("HTTP 403") == true
                ) {
                    throw error
                }
            }
        }
        throw lastError ?: IllegalStateException("Gemini 订阅拉取模型清单失败（无可用端点）")
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.GeminiOAuth,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        var collected = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        val handler = StreamChunkHandler(params.model)
        streamText(providerSetting, messages, params).collect { chunk ->
            collected = handler.handle(collected, chunk)
        }
        val message = collected.last()
        return TextGenerationResult(
            id = "",
            model = params.model.modelId,
            message = message,
            usage = message.usage,
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.GeminiOAuth,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        val account = withContext(Dispatchers.IO) { tokens.acquire(OAuthProvider.GEMINI) }
        val inner = adjustGeminiRequestBody(
            params.model.modelId,
            wire.buildCompletionRequestBody(messages, params, CODE_ASSIST_SAFETY_CATEGORIES),
        )
        val bodyText = subscriptionJson.encodeToString(
            buildJsonObject {
                put("project", account.accountId)
                put("model", params.model.modelId)
                put("request", inner)
            },
        )
        return callbackFlow {
            var lastFailure: Throwable? = null
            var succeeded = false
            endpointLoop@ for (index in OAuthEndpoints.GEMINI_GENERATE_URLS.indices) {
                val endpoint = OAuthEndpoints.GEMINI_GENERATE_URLS[index]
                val isLast = index == OAuthEndpoints.GEMINI_GENERATE_URLS.lastIndex
                val maxAttempts = if (isLast) LAST_ENDPOINT_ATTEMPTS else 1
                for (attempt in 0 until maxAttempts) {
                    val request = Request.Builder()
                        .url("$endpoint/v1internal:streamGenerateContent?alt=sse")
                        .apply {
                            subscriptionHeaders(account, stream = true)
                                .forEach { header(it.name, it.value) }
                            (providerSetting.customHeaders + params.customHeaders)
                                .filterNot {
                                    it.name.equals("Authorization", ignoreCase = true)
                                }
                                .forEach { header(it.name, ProviderKeyRefs.expand(it.value)) }
                        }
                        .header("Content-Type", "application/json")
                        .post(bodyText.toRequestBody("application/json".toMediaType()))
                        .build()
                    val adapter = GeminiChunkAdapter()
                    when (val outcome = runStreamAttempt(request, adapter, params)) {
                        is GeminiAttempt.Success -> {
                            trySend(adapter.finish())
                            succeeded = true
                            close()
                            break@endpointLoop
                        }
                        is GeminiAttempt.Failure -> {
                            lastFailure = outcome.cause
                            if (outcome.emitted || !outcome.retryable) {
                                close(outcome.cause)
                                break@endpointLoop
                            }
                            if (attempt < maxAttempts - 1) {
                                delay(RETRY_BASE_DELAY_MS shl attempt)
                            }
                        }
                    }
                }
            }
            if (!succeeded) {
                close(
                    lastFailure
                        ?: IllegalStateException("Gemini 订阅请求失败（无可用端点）"),
                )
            }
            awaitClose { }
        }.buffer(Channel.UNLIMITED)
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> {
        throw IllegalStateException(
            "Gemini 订阅暂未接图片生成；请改用媒体生成配置，不要假装可用",
        )
    }

    private sealed interface GeminiAttempt {
        data object Success : GeminiAttempt
        data class Failure(
            val cause: Throwable,
            val emitted: Boolean,
            val retryable: Boolean,
        ) : GeminiAttempt
    }

    private suspend fun ProducerScope<StreamChunk>.runStreamAttempt(
        request: Request,
        adapter: GeminiChunkAdapter,
        params: TextGenerationParams,
    ): GeminiAttempt = suspendCancellableCoroutine { cont ->
        var emitted = false
        fun resumeOnce(outcome: GeminiAttempt) {
            if (cont.isActive) cont.resume(outcome)
        }
        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String,
            ) {
                val payload = runCatching {
                    subscriptionJson.parseToJsonElement(data) as? JsonObject
                }.getOrNull()
                if (payload == null) {
                    resumeOnce(
                        GeminiAttempt.Failure(
                            IllegalStateException("Gemini 订阅流事件无法解析"),
                            emitted,
                            retryable = false,
                        ),
                    )
                    eventSource.cancel()
                    return
                }
                val errorMessage = geminiStreamErrorMessage(payload)
                if (errorMessage != null) {
                    resumeOnce(
                        GeminiAttempt.Failure(
                            IllegalStateException("Gemini 订阅请求失败：$errorMessage"),
                            emitted,
                            retryable = isRetryableGeminiError(errorMessage),
                        ),
                    )
                    eventSource.cancel()
                    return
                }
                // 包裹形态：候选在 response 里；只有记账字段的事件没有 response，跳过。
                val inner = payload["response"] as? JsonObject ?: return
                val blockReason = ((inner["promptFeedback"] as? JsonObject)
                    ?.stringField("blockReason"))?.takeIf { it.isNotBlank() }
                if (blockReason != null) {
                    resumeOnce(
                        GeminiAttempt.Failure(
                            IllegalStateException("Gemini 订阅请求被拦截：$blockReason"),
                            emitted,
                            retryable = false,
                        ),
                    )
                    eventSource.cancel()
                    return
                }
                val chunk = wire.parseStreamCandidates(inner, params.model) ?: return
                adapter.translate(chunk).forEach { streamChunk ->
                    emitted = true
                    trySend(streamChunk)
                }
            }

            override fun onFailure(
                eventSource: EventSource,
                t: Throwable?,
                response: Response?,
            ) {
                val body = runCatching { response?.body?.string() }.getOrNull()
                val detail = body?.let(::subscriptionErrorDetail)
                val cause = when {
                    response != null && !response.isSuccessful ->
                        subscriptionHttpError(
                            OAuthProvider.GEMINI, "生成", response.code, body ?: "",
                        )
                    t != null -> IOException(
                        "Gemini 订阅流失败：${t.javaClass.simpleName}: ${t.message}",
                        t,
                    )
                    else -> IllegalStateException(
                        "Gemini 订阅流失败${detail?.let { "：$it" } ?: ""}",
                    )
                }
                val retryable = response == null ||
                    response.code == 429 || response.code >= 500
                resumeOnce(GeminiAttempt.Failure(cause, emitted, retryable))
            }

            override fun onClosed(eventSource: EventSource) {
                resumeOnce(GeminiAttempt.Success)
            }
        }
        val eventSource = EventSources.createFactory(client).newEventSource(request, listener)
        cont.invokeOnCancellation { eventSource.cancel() }
    }

    private companion object {
        const val LAST_ENDPOINT_ATTEMPTS = 3
        const val RETRY_BASE_DELAY_MS = 1_000L
    }
}

/** 流事件里的 error 字段消息；无错误返回 null。 */
internal fun geminiStreamErrorMessage(payload: JsonObject): String? =
    when (val error = payload["error"]) {
        null, is JsonNull -> null
        is JsonObject -> error.stringField("message")?.takeIf { it.isNotBlank() } ?: "unknown"
        is JsonPrimitive -> error.contentOrNull?.takeIf { it.isNotBlank() } ?: "unknown"
        else -> "unknown"
    }

internal fun isRetryableGeminiError(message: String): Boolean {
    val lower = message.lowercase()
    return "429" in lower || "rate" in lower || "quota" in lower ||
        "unavailable" in lower || "internal" in lower || "overloaded" in lower
}

/**
 * Code Assist 包裹前的请求体修正：
 * - GPT-OSS 不接受 thinkingConfig，整段去掉；
 * - thinkingBudget 低于 1024 时抬到 1024（其后端的 Anthropic 模型下限）；
 * - maxOutputTokens 不高于 thinkingBudget 时抬高并留答复余量，
 *   否则后端默认上限会被推理预算顶穿。
 */
internal fun adjustGeminiRequestBody(modelId: String, request: JsonObject): JsonObject {
    val config = request["generationConfig"] as? JsonObject ?: return request
    var adjusted = config
    if (modelId.contains("gpt-oss", ignoreCase = true) && "thinkingConfig" in adjusted) {
        adjusted = JsonObject(adjusted - "thinkingConfig")
        return JsonObject(request + ("generationConfig" to adjusted))
    }
    val thinking = adjusted["thinkingConfig"] as? JsonObject ?: return request
    val budget = (thinking["thinkingBudget"] as? JsonPrimitive)
        ?.contentOrNull?.toIntOrNull() ?: return request
    if (budget <= 0) return request
    val raisedBudget = maxOf(budget, 1024)
    if (raisedBudget != budget) {
        adjusted = JsonObject(
            adjusted + ("thinkingConfig" to JsonObject(
                thinking + ("thinkingBudget" to JsonPrimitive(raisedBudget)),
            )),
        )
    }
    val maxTokens = (adjusted["maxOutputTokens"] as? JsonPrimitive)
        ?.contentOrNull?.toIntOrNull()
    if (maxTokens == null || maxTokens <= raisedBudget) {
        adjusted = JsonObject(
            adjusted + ("maxOutputTokens" to JsonPrimitive(raisedBudget + 8192)),
        )
    }
    return JsonObject(request + ("generationConfig" to adjusted))
}

/**
 * 把 Google 候选增量（MessageChunk）译成 StreamChunk 事件。
 * 一个实例只服务一条流：文本/推理/图片按段合并 id，工具调用整段到达。
 */
internal class GeminiChunkAdapter {
    private enum class OpenKind { TEXT, REASONING, IMAGE }

    private var openKind: OpenKind? = null
    private var openId: String = ""
    private var nextId = 0
    private var finishReason: String? = null

    private fun startNew(kind: OpenKind): String {
        openKind = kind
        openId = "gemini-${nextId++}"
        return openId
    }

    fun translate(chunk: MessageChunk): List<StreamChunk> {
        val out = mutableListOf<StreamChunk>()
        val choice = chunk.choices.firstOrNull()
        choice?.finishReason?.takeIf { it.isNotBlank() }?.let { finishReason = it }
        val delta = choice?.delta ?: choice?.message
        if (delta != null) {
            val hasReasoning = delta.parts.any { it is UIMessagePart.Reasoning }
            if (openKind == OpenKind.REASONING && !hasReasoning && delta.parts.isNotEmpty()) {
                out += StreamChunk.ReasoningEnd(openId)
                openKind = null
            }
            delta.parts.forEach { part ->
                when (part) {
                    is UIMessagePart.Text -> if (part.text.isNotEmpty()) {
                        val id = if (openKind == OpenKind.TEXT) openId
                        else startNew(OpenKind.TEXT)
                        out += StreamChunk.TextDelta(id, part.text)
                    }
                    is UIMessagePart.Reasoning ->
                        if (part.reasoning.isNotEmpty() || part.metadata != null) {
                            val id = if (openKind == OpenKind.REASONING) openId
                            else startNew(OpenKind.REASONING)
                            out += StreamChunk.ReasoningDelta(
                                id = id,
                                text = part.reasoning,
                                metadata = part.metadata,
                            )
                        }
                    is UIMessagePart.Image -> {
                        val id = if (openKind == OpenKind.IMAGE) openId
                        else startNew(OpenKind.IMAGE)
                        // part.url 是完整 data URL；ImageSnapshot 只收 base64 本体。
                        out += StreamChunk.ImageSnapshot(
                            id = id,
                            data = part.url.substringAfter(',', part.url),
                            metadata = part.metadata,
                        )
                    }
                    is UIMessagePart.Tool -> {
                        openKind = null
                        out += StreamChunk.ToolCallStart(
                            id = part.toolCallId,
                            toolName = part.toolName,
                            metadata = part.metadata,
                        )
                        out += StreamChunk.ToolCallDelta(
                            id = part.toolCallId,
                            inputDelta = part.input,
                            metadata = part.metadata,
                        )
                    }
                    else -> Unit // 其余 part 类型在订阅流里不出现，显式忽略不编造事件
                }
            }
            if (delta.annotations.isNotEmpty()) {
                out += StreamChunk.Annotations(delta.annotations)
            }
        }
        chunk.usage?.let { out += StreamChunk.Usage(it) }
        return out
    }

    /** 流关闭时收尾：没有 finishReason 的关闭是截断，不记正常完成。 */
    fun finish(): StreamChunk = StreamChunk.Finish(
        finishReason = finishReason,
        truncated = finishReason.isNullOrBlank(),
    )
}
