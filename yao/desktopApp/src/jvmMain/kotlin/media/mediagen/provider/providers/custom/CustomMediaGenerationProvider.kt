package me.rerere.mediagen.provider.providers.custom

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.mediagen.model.MediaGenerationError
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaGenerationOutput
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaGenerationTask
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProvider
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.providers.executeJson
import me.rerere.mediagen.provider.providers.mediaGenerationJson
import me.rerere.mediagen.provider.providers.openai.OpenAIMediaGenerationProvider
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import kotlin.uuid.Uuid

/**
 * 自定义媒体供应商。两种协议形状：
 * - openai：复用 OpenAI 兼容适配器（图像同步、视频异步轮询），只换地址/密钥/模型；
 * - custom：按用户 JSON 模板提交、按轮询路径查询，响应字段用点路径映射。
 * 模板与路径只描述请求形状，不含密钥；密钥仍经凭证引用在运行时注入。
 * 本机 http 自建服务可不填凭证，此时不发送空的 Authorization 头。
 */
class CustomMediaGenerationProvider(
    private val client: OkHttpClient,
) : MediaGenerationProvider<MediaGenerationProviderSetting.Custom> {
    override val id: String = "custom"

    private val openAiDelegate = OpenAIMediaGenerationProvider(client)

    override suspend fun create(
        setting: MediaGenerationProviderSetting.Custom,
        model: MediaGenerationModel,
        request: MediaGenerationRequest,
    ): Result<MediaGenerationTask> = runCatching {
        if (setting.templateMode == MediaGenerationProviderSetting.Custom.TEMPLATE_OPENAI) {
            return@runCatching openAiDelegate.create(setting.asOpenAi(), model, request).getOrThrow()
        }
        val path = if (model.kind == MediaKind.IMAGE) setting.submitPathImage else setting.submitPathVideo
        val body = renderMediaTemplate(setting.requestTemplate, templateVars(model, request))
        val httpRequest = Request.Builder()
            .url(joinUrl(setting.baseUrl, path))
            .apply {
                if (setting.apiKey.isNotBlank()) {
                    addHeader("Authorization", "Bearer ${setting.apiKey}")
                }
            }
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        parseCustomTask(
            setting, model, client.executeJson(httpRequest, setting, id),
            submitted = true, expectedCount = request.count,
        )
    }

    override suspend fun query(
        setting: MediaGenerationProviderSetting.Custom,
        model: MediaGenerationModel,
        taskId: String,
    ): Result<MediaGenerationTask> = try {
        // 轮询是只读查询：单次网络/解析失败不直接判任务失败，连续失败满上限才放弃。
        Result.success(retryCustomPoll {
            if (setting.templateMode == MediaGenerationProviderSetting.Custom.TEMPLATE_OPENAI) {
                openAiDelegate.query(setting.asOpenAi(), model, taskId).getOrThrow()
            } else {
                require(setting.pollPath.isNotBlank()) { "自定义供应商未填轮询路径，无法查询任务 $taskId" }
                val path = setting.pollPath.replace("{taskId}", taskId)
                val httpRequest = Request.Builder()
                    .url(joinUrl(setting.baseUrl, path))
                    .apply {
                        if (setting.apiKey.isNotBlank()) {
                            addHeader("Authorization", "Bearer ${setting.apiKey}")
                        }
                    }
                    .get()
                    .build()
                // 轮询响应常不回任务 id：用已知 taskId 兜底，不因此报错。
                parseCustomTask(
                    setting, model, client.executeJson(httpRequest, setting, id),
                    submitted = false, knownTaskId = taskId,
                )
            }
        })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun MediaGenerationProviderSetting.Custom.asOpenAi() =
        MediaGenerationProviderSetting.OpenAI(
            id = id, name = name, apiKey = apiKey, baseUrl = baseUrl,
            customHeaders = customHeaders, models = models,
        )

    companion object {
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}

/** 轮询有限重试：最多尝试 [maxAttempts] 次，连续失败满上限才抛出最后一次错误。 */
suspend fun <T> retryCustomPoll(
    maxAttempts: Int = 3,
    delayMillis: (attempt: Int) -> Long = { attempt -> 500L * attempt },
    block: suspend () -> T,
): T {
    require(maxAttempts >= 1) { "maxAttempts 须 >= 1" }
    var lastError: Exception? = null
    for (attempt in 1..maxAttempts) {
        try {
            return block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastError = e
            if (attempt < maxAttempts) {
                val wait = delayMillis(attempt)
                if (wait > 0) delay(wait)
            }
        }
    }
    throw lastError ?: IllegalStateException("轮询失败")
}

internal fun joinUrl(baseUrl: String, path: String): String =
    baseUrl.trimEnd('/') + "/" + path.trimStart('/')

/**
 * 模板变量：可选参数缺失时为 null（渲染时省略字段或写 null，绝不填 0/空串冒充）。
 * count 缺失按 1，model/prompt 始终有值。
 */
fun templateVars(
    model: MediaGenerationModel,
    request: MediaGenerationRequest,
): Map<String, String?> = mapOf(
    "model" to model.modelId,
    "prompt" to (request.prompt ?: ""),
    "count" to (request.count ?: 1).toString(),
    "size" to request.resolution?.takeIf { it.isNotBlank() },
    "aspectRatio" to request.aspectRatio?.takeIf { it.isNotBlank() },
    "durationSeconds" to request.durationSeconds?.toString(),
    "seed" to request.seed?.toString(),
)

val MEDIA_TEMPLATE_PLACEHOLDERS = setOf(
    "model", "prompt", "count", "size", "aspectRatio", "durationSeconds", "seed",
)

/** 文本型占位符必须写在 JSON 字符串里；数值型可裸写或写在字符串里。 */
private val STRING_PLACEHOLDERS = setOf("model", "prompt", "size", "aspectRatio")

private val PLACEHOLDER_PATTERN = Regex("""\{\{(\w+)}}""")
private val NUMERIC_VALUE_PATTERN = Regex("""-?\d+(\.\d+)?([eE][+-]?\d+)?""")

/** 占位符在模板中是否位于 JSON 字符串内（按引号/转义扫描，不靠相邻字符猜）。 */
private fun placeholderInString(template: String, start: Int): Boolean {
    var inString = false
    var escaped = false
    for (i in 0 until start) {
        val c = template[i]
        when {
            escaped -> escaped = false
            c == '\\' && inString -> escaped = true
            c == '"' -> inString = !inString
        }
    }
    return inString
}

/**
 * 渲染请求模板：
 * - 文本型占位符（model/prompt/size/aspectRatio）未加引号直接拒绝，保存试渲染同样拦截；
 * - 值做 JSON 转义，引号/反斜杠/换行不破 JSON；裸写占位符的值必须是数字/布尔/null，
 *   防止值里夹带结构字符改写请求形状；
 * - 可选变量缺失（null）：作为对象字段唯一值时整字段省略，其余位置裸写写 null、
 *   字符串内写空串，不发送 0 冒充 seed/durationSeconds；
 * - 未知占位符显式报错，渲染结果必须是合法 JSON 对象。
 */
fun renderMediaTemplate(template: String, vars: Map<String, String?>): String {
    val matches = PLACEHOLDER_PATTERN.findAll(template).toList()
    for (match in matches) {
        val key = match.groupValues[1]
        require(key in MEDIA_TEMPLATE_PLACEHOLDERS && vars.containsKey(key)) {
            "请求模板含未知占位符 {{$key}}（可用: ${MEDIA_TEMPLATE_PLACEHOLDERS.joinToString()}）"
        }
        if (key in STRING_PLACEHOLDERS) {
            require(placeholderInString(template, match.range.first)) {
                "请求模板占位符 {{$key}} 须写在引号内，如 \"$key\":\"{{$key}}\""
            }
        }
    }
    var rendered = template
    // 先省略「字段唯一值且变量缺失」的成员，连同相邻逗号一起去掉。
    for ((key, value) in vars) {
        if (value != null) continue
        val member = """"[^"\\]+"\s*:\s*"?\{\{$key}}"?(?=\s*[,}])"""
        rendered = rendered.replace(Regex("""$member\s*,"""), "")
        rendered = rendered.replace(Regex(""",\s*$member"""), "")
        rendered = rendered.replace(Regex(member), "")
    }
    rendered = PLACEHOLDER_PATTERN.replace(rendered) { match ->
        val key = match.groupValues[1]
        val value = vars[key]
        val inString = placeholderInString(rendered, match.range.first)
        when {
            value == null -> if (inString) "" else "null"
            inString -> jsonEscape(value)
            NUMERIC_VALUE_PATTERN.matches(value) || value in setOf("true", "false", "null") -> value
            else -> throw IllegalArgumentException(
                "请求模板占位符 {{$key}} 裸写时值必须是数字，实际为非数字文本；文本值请加引号",
            )
        }
    }
    val parsed = runCatching { mediaGenerationJson.parseToJsonElement(rendered) }.getOrNull()
    require(parsed is JsonObject) { "请求模板渲染后不是合法 JSON 对象" }
    return rendered
}

internal fun jsonEscape(value: String): String = buildString {
    for (c in value) {
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
        }
    }
}

/** 点路径取值：段为字段名或数组下标，如 data.0.url；取不到返回 null。 */
fun jsonPathValue(root: JsonElement, path: String): JsonElement? {
    var current: JsonElement = root
    for (segment in path.split('.').map { it.trim() }.filter { it.isNotEmpty() }) {
        current = when (val node = current) {
            is JsonObject -> node[segment] ?: return null
            is JsonArray -> segment.toIntOrNull()?.let { node.getOrNull(it) } ?: return null
            else -> return null
        }
    }
    return current
}

/**
 * 点路径多值取值（产物地址用）：`*` 展开数组/对象，数字段按数组展开全部元素
 * （data.0.url 可取到 data.*.url 的多图），段落到数组上时逐元素取字段
 * （data.url 同样展开）。叶子是字符串数组时逐项返回。
 */
fun jsonPathValues(root: JsonElement, path: String): List<String> {
    var nodes: List<JsonElement> = listOf(root)
    for (segment in path.split('.').map { it.trim() }.filter { it.isNotEmpty() }) {
        val next = mutableListOf<JsonElement>()
        for (node in nodes) {
            when {
                segment == "*" -> when (node) {
                    is JsonArray -> next.addAll(node)
                    is JsonObject -> next.addAll(node.values)
                    else -> Unit
                }
                node is JsonObject -> node[segment]?.let { next += it }
                node is JsonArray -> {
                    if (segment.toIntOrNull() != null) {
                        next.addAll(node)
                    } else {
                        node.forEach { item ->
                            (item as? JsonObject)?.get(segment)?.let { next += it }
                        }
                    }
                }
                else -> Unit
            }
        }
        nodes = next
        if (nodes.isEmpty()) break
    }
    val values = mutableListOf<String>()
    fun collect(element: JsonElement) {
        when (element) {
            is JsonArray -> element.forEach(::collect)
            is JsonObject -> listOf("url", "href", "src")
                .firstNotNullOfOrNull { element[it] as? JsonPrimitive }
                ?.contentOrNull?.takeIf { it.isNotBlank() }?.let { values += it }
            is JsonPrimitive -> element.contentOrNull
                ?.takeIf { it.isNotBlank() }?.let { values += it }
        }
    }
    nodes.forEach(::collect)
    return values.distinct()
}

/**
 * 字段映射可分开配提交/轮询：`提交路径|轮询路径`，只写一段时两边共用，
 * 任一侧留空回退另一侧。旧配置（单段）行为不变。
 */
fun splitMappingPath(path: String): Pair<String, String> {
    val parts = path.split('|', limit = 2).map { it.trim() }
    val submit = parts.getOrElse(0) { "" }
    val poll = parts.getOrElse(1) { "" }
    return submit.ifEmpty { poll } to poll.ifEmpty { submit }
}

fun joinMappingPath(submitPath: String, pollPath: String): String {
    val submit = submitPath.trim()
    val poll = pollPath.trim()
    return if (poll.isEmpty() || poll == submit) submit else "$submit|$poll"
}

private fun mappingPath(path: String, submitted: Boolean): String {
    val (submit, poll) = splitMappingPath(path)
    return if (submitted) submit else poll
}

/** 相对产物地址用 baseUrl 补全；绝对地址原样返回。 */
fun resolveOutputUrl(baseUrl: String, url: String): String {
    val value = url.trim()
    if (value.startsWith("http://") || value.startsWith("https://") || value.startsWith("data:")) {
        return value
    }
    val base = runCatching { URI(baseUrl.trim()) }.getOrNull()
    if (value.startsWith("//")) {
        val scheme = base?.scheme ?: "https"
        return "$scheme:$value"
    }
    if (value.startsWith("/")) {
        if (base?.scheme != null && base.host != null) {
            val port = if (base.port > 0) ":${base.port}" else ""
            return "${base.scheme}://${base.host}$port$value"
        }
        return joinUrl(baseUrl, value)
    }
    return joinUrl(baseUrl, value)
}

private fun JsonElement?.asText(): String? =
    (this as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

/**
 * 解析自定义供应商响应为任务。状态映射：successValues → SUCCEEDED，
 * failureValues → FAILED，其余非空状态 → RUNNING，状态缺失但已有产物地址 →
 * SUCCEEDED。
 * - 提交响应无任务 id 且无产物时显式报错，不造假任务；轮询响应用已知
 *   [knownTaskId] 兜底，无 id/无产物不报错（状态按映射或 UNKNOWN）。
 * - 产物地址多值展开（data.*.url 等），相对地址用 baseUrl 补全；
 *   成功但产物少于 [expectedCount] 时在 metadata 标注 partial 与期望/实际数。
 */
fun parseCustomTask(
    setting: MediaGenerationProviderSetting.Custom,
    model: MediaGenerationModel,
    body: JsonObject,
    submitted: Boolean,
    knownTaskId: String? = null,
    expectedCount: Int? = null,
): MediaGenerationTask {
    val taskIdPath = mappingPath(setting.taskIdPath, submitted)
    val statusPath = mappingPath(setting.statusPath, submitted)
    val outputUrlPath = mappingPath(setting.outputUrlPath, submitted)
    val taskId = jsonPathValue(body, taskIdPath).asText() ?: knownTaskId?.takeIf { it.isNotBlank() }
    val statusText = jsonPathValue(body, statusPath).asText()?.lowercase()
    val outputUrls = jsonPathValues(body, outputUrlPath)
        .map { resolveOutputUrl(setting.baseUrl, it) }
        .let { urls -> if (expectedCount != null && expectedCount > 0) urls.take(expectedCount) else urls }
    val success = setting.successValues.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
    val failure = setting.failureValues.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
    val status = when {
        statusText != null && statusText in success -> MediaGenerationStatus.SUCCEEDED
        statusText != null && statusText in failure -> MediaGenerationStatus.FAILED
        statusText != null -> MediaGenerationStatus.RUNNING
        outputUrls.isNotEmpty() -> MediaGenerationStatus.SUCCEEDED
        submitted && setting.pollPath.isNotBlank() -> MediaGenerationStatus.QUEUED
        else -> MediaGenerationStatus.UNKNOWN
    }
    if (submitted && taskId == null && outputUrls.isEmpty() &&
        status != MediaGenerationStatus.FAILED
    ) {
        throw IllegalStateException(
            "自定义供应商响应里既没有任务 id（路径 $taskIdPath）也没有产物地址" +
                "（路径 $outputUrlPath），请核对字段映射",
        )
    }
    val outputs = if (status == MediaGenerationStatus.SUCCEEDED) {
        outputUrls.map { url ->
            MediaGenerationOutput(
                url = url,
                mimeType = if (model.kind == MediaKind.IMAGE) "image/png" else "video/mp4",
            )
        }
    } else {
        emptyList()
    }
    val partial = status == MediaGenerationStatus.SUCCEEDED &&
        expectedCount != null && expectedCount > 1 && outputs.size < expectedCount
    return MediaGenerationTask(
        id = taskId ?: "custom-${Uuid.random()}",
        provider = setting.name,
        model = model.modelId,
        status = status,
        outputs = outputs,
        error = if (status == MediaGenerationStatus.FAILED) {
            MediaGenerationError(
                code = statusText,
                message = jsonPathValue(body, "error.message").asText()
                    ?: jsonPathValue(body, "message").asText()
                    ?: "供应商返回失败状态: $statusText",
            )
        } else {
            null
        },
        metadata = if (partial) {
            buildJsonObject {
                put("partial", true)
                put("expectedCount", expectedCount)
                put("actualCount", outputs.size)
            }
        } else {
            JsonObject(emptyMap())
        },
    )
}
