package media

import ui.uiTextFormat

import yao.CorruptFileBackup

import FileSystemWorkspaceIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.mediagen.model.ImageRole
import me.rerere.mediagen.model.MediaGenerationInput
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaGenerationOutput
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaGenerationTask
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationCustomHeader
import me.rerere.mediagen.provider.MediaGenerationManager
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.io.path.isSymbolicLink
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * 媒体生成工具（图像 / 视频）：配置存工作区 `.yao/media.json`，密钥字段只存
 * 凭证库引用（`$$凭证名`），运行时经凭证授权门解析后才交给供应商适配器，
 * 明文不落盘、不进工具结果与历史。生成是付费且写文件的操作，一律走审批。
 * 产物下载到工作区 `media/` 子目录，结果只回显相对路径，不回显带签名的地址。
 */

/** 媒体配置落盘形态：供应商列表 + 选中供应商 + 两类媒体的默认模型与尺寸。 */
@Serializable
data class MediaConfig(
    val providers: List<MediaGenerationProviderSetting> = emptyList(),
    val selectedProviderId: String = "",
    val defaultImageModelId: String = "",
    val defaultVideoModelId: String = "",
    /** 图像默认尺寸：像素尺寸（如 1536x1024）或档位（1K/2K/4K），空 = 不下发。 */
    val defaultImageSize: String = "",
    /** 视频默认清晰度：档位（如 1080p/2K）或像素尺寸，空 = 不下发。 */
    val defaultVideoResolution: String = "",
    val defaultAspectRatio: String = "",
    val defaultDurationSeconds: Int? = null,
)

/** 供应商类型键，与配置序列化判别值一致。 */
fun MediaGenerationProviderSetting.typeKey(): String = when (this) {
    is MediaGenerationProviderSetting.OpenAI -> "openai"
    is MediaGenerationProviderSetting.Aliyun -> "aliyun"
    is MediaGenerationProviderSetting.Volcengine -> "volcengine"
    is MediaGenerationProviderSetting.MiniMax -> "minimax"
    is MediaGenerationProviderSetting.OpenRouter -> "openrouter"
    is MediaGenerationProviderSetting.ApiMart -> "apimart"
    is MediaGenerationProviderSetting.Custom -> "custom"
}

val MEDIA_PROVIDER_TYPES = listOf("openai", "aliyun", "volcengine", "minimax", "openrouter", "apimart", "custom")

private val CREDENTIAL_REF_PATTERN = Regex("""\$\$[A-Za-z0-9_][A-Za-z0-9_.\-]*""")

/** 敏感请求头名：值只允许凭证库引用，明文不落盘。 */
private val SENSITIVE_HEADER_NAMES = setOf(
    "authorization", "api-key", "x-api-key", "cookie", "x-auth-token", "proxy-authorization",
)

/** 校验单个供应商配置可否落盘：密钥只存引用、端点 https（本地除外）、模型名非空。 */
fun MediaGenerationProviderSetting.validatedForMediaConfig(): MediaGenerationProviderSetting {
    require(name.isNotBlank()) { "供应商名称不能为空" }
    val key = apiKey.trim()
    require(key.isEmpty() || CREDENTIAL_REF_PATTERN.matches(key)) {
        "密钥只能填凭证库引用（\$\$凭证名），明文密钥不落盘"
    }
    val url = baseUrl.trim().trimEnd('/')
    require(url.isNotBlank()) { "API 地址不能为空" }
    // 百炼地址含 {WorkspaceId} 占位符，校验时先换成普通主机段再解析
    val probe = url.replace(MediaGenerationProviderSetting.WORKSPACE_PLACEHOLDER, "workspace")
    val uri = runCatching { URI(probe) }.getOrNull()
        ?: throw IllegalArgumentException("API 地址格式不正确: $url")
    val host = uri.host?.lowercase()
        ?: throw IllegalArgumentException("API 地址缺少主机名: $url")
    val isLocal = host == "localhost" || host == "127.0.0.1" || host == "::1"
    require(uri.scheme == "https" || (uri.scheme == "http" && isLocal)) {
        "API 地址必须使用 https（本地 localhost 可用 http）: $url"
    }
    for (header in customHeaders) {
        require(header.name.isNotBlank()) { "自定义请求头名称不能为空" }
        if (header.name.trim().lowercase() in SENSITIVE_HEADER_NAMES) {
            require(CREDENTIAL_REF_PATTERN.matches(header.value.trim())) {
                "敏感请求头 ${header.name} 的值只能填凭证库引用（\$\$凭证名），明文不落盘"
            }
        }
    }
    if (this is MediaGenerationProviderSetting.Custom) {
        require(templateMode in setOf(
            MediaGenerationProviderSetting.Custom.TEMPLATE_OPENAI,
            MediaGenerationProviderSetting.Custom.TEMPLATE_CUSTOM,
        )) { "自定义供应商协议模板只能是 openai 或 custom" }
        if (templateMode == MediaGenerationProviderSetting.Custom.TEMPLATE_CUSTOM) {
            require(submitPathImage.startsWith("/") && submitPathVideo.startsWith("/")) {
                "自定义供应商提交路径须以 / 开头"
            }
            require(pollPath.isBlank() || pollPath.startsWith("/")) {
                "自定义供应商轮询路径须以 / 开头（同步返回可留空）"
            }
            require(requestTemplate.isNotBlank()) { "自定义供应商请求模板不能为空" }
            // 模板试渲染严格校验：未知占位符、文本占位符未加引号（如裸写 {{prompt}}）、
            // 非 JSON 都在保存时拒绝；再以可选参数缺失试渲染一遍，确认省略字段后仍合法。
            val placeholders =
                me.rerere.mediagen.provider.providers.custom.MEDIA_TEMPLATE_PLACEHOLDERS
            me.rerere.mediagen.provider.providers.custom.renderMediaTemplate(
                requestTemplate, placeholders.associateWith { "1" },
            )
            me.rerere.mediagen.provider.providers.custom.renderMediaTemplate(
                requestTemplate,
                placeholders.associateWith { key ->
                    if (key in setOf("seed", "durationSeconds", "size", "aspectRatio")) null else "1"
                },
            )
            // 字段映射可写「提交路径|轮询路径」分开配，两侧都不能为空段
            for ((label, path) in listOf(
                "任务 id" to taskIdPath, "状态" to statusPath, "产物地址" to outputUrlPath,
            )) {
                val (submitSide, pollSide) =
                    me.rerere.mediagen.provider.providers.custom.splitMappingPath(path)
                require(submitSide.isNotBlank() && pollSide.isNotBlank()) {
                    "自定义供应商${label}字段映射路径不能为空"
                }
            }
            require(successValues.split(',').any { it.isNotBlank() }) {
                "自定义供应商成功状态值不能为空"
            }
            require(failureValues.split(',').any { it.isNotBlank() }) {
                "自定义供应商失败状态值不能为空"
            }
        }
    }
    require(models.all { it.modelId.isNotBlank() }) { "模型名不能为空" }
    return this
}

/** 校验整份配置（含默认值边界），保存与读回都过一遍，坏配置直接报错不静默重置。 */
fun MediaConfig.validated(): MediaConfig {
    providers.forEach { it.validatedForMediaConfig() }
    if (defaultImageSize.isNotBlank()) {
        validateResolution(MediaKind.IMAGE, defaultImageSize)
    }
    if (defaultVideoResolution.isNotBlank()) {
        validateResolution(MediaKind.VIDEO, defaultVideoResolution)
    }
    if (defaultAspectRatio.isNotBlank()) validateAspectRatio(defaultAspectRatio)
    defaultDurationSeconds?.let { validateDuration(it) }
    return this
}

class MediaConfigStore(private val file: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private companion object {
        const val LABEL = "媒体配置"
    }

    /** 文件不存在返回空配置；损坏或含明文密钥时备份原件并显式提示，再回退空配置继续运行。 */
    @Synchronized
    fun load(): MediaConfig {
        if (!Files.exists(file)) return MediaConfig()
        return runCatching {
            json.decodeFromString<MediaConfig>(Files.readString(file)).validated()
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, LABEL, cause = error)
            MediaConfig()
        }
    }

    @Synchronized
    fun save(config: MediaConfig) {
        val valid = config.validated()
        load()
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".media.json.tmp")
        Files.writeString(tmp, json.encodeToString(MediaConfig.serializer(), valid))
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/** 新建供应商配置（UI 新增用）；默认值取各适配器的默认地址与模型，密钥只收引用。 */
fun newMediaProviderSetting(
    type: String,
    name: String,
    baseUrl: String,
    apiKeyRef: String,
    workspaceId: String = "",
): MediaGenerationProviderSetting {
    val setting: MediaGenerationProviderSetting = when (type) {
        "openai" -> MediaGenerationProviderSetting.OpenAI()
        "aliyun" -> MediaGenerationProviderSetting.Aliyun(workspaceId = workspaceId.trim())
        "volcengine" -> MediaGenerationProviderSetting.Volcengine()
        "minimax" -> MediaGenerationProviderSetting.MiniMax()
        "openrouter" -> MediaGenerationProviderSetting.OpenRouter()
        "apimart" -> MediaGenerationProviderSetting.ApiMart()
        "custom" -> MediaGenerationProviderSetting.Custom()
        else -> throw IllegalArgumentException("未知供应商类型: $type")
    }
    return setting.copyProvider(
        name = name.trim().ifEmpty { setting.name },
        apiKey = apiKeyRef.trim(),
        baseUrl = baseUrl.trim().ifEmpty { setting.baseUrl },
    ).validatedForMediaConfig()
}

/**
 * 选供应商：[providerRef] 可为名称或 id；未给时用选中项，再回退第一个支持该 kind 的。
 * 找不到直接报错并列出可用项，不静默换一家。
 */
fun MediaConfig.pickProvider(kind: MediaKind, providerRef: String? = null): MediaGenerationProviderSetting {
    if (providers.isEmpty()) {
        throw IllegalStateException("尚未配置媒体供应商：请先在媒体设置里添加供应商并填凭证库引用（\$\$凭证名）")
    }
    val picked = when {
        !providerRef.isNullOrBlank() -> providers.firstOrNull {
            it.name.equals(providerRef.trim(), ignoreCase = true) || it.id.toString() == providerRef.trim()
        } ?: throw IllegalArgumentException(
            "未找到媒体供应商「$providerRef」，可用: ${providers.joinToString("、") { it.name }}",
        )
        else -> providers.firstOrNull { it.id.toString() == selectedProviderId && kind in it.supportedKinds }
            ?: providers.firstOrNull { kind in it.supportedKinds }
            ?: throw IllegalStateException("已配置的供应商都不支持${kindLabel(kind)}生成")
    }
    require(kind in picked.supportedKinds) {
        "供应商「${picked.name}」不支持${kindLabel(kind)}生成"
    }
    return picked
}

/** 选模型：显式指定 > 配置默认值 > 该供应商该 kind 的第一个模型。 */
fun MediaConfig.pickModel(
    setting: MediaGenerationProviderSetting,
    kind: MediaKind,
    modelRef: String? = null,
): MediaGenerationModel {
    val candidates = setting.models.filter { it.kind == kind }
    if (!modelRef.isNullOrBlank()) {
        return candidates.firstOrNull { it.modelId == modelRef.trim() }
            ?: MediaGenerationModel(modelId = modelRef.trim(), kind = kind)
    }
    val defaultId = if (kind == MediaKind.IMAGE) defaultImageModelId else defaultVideoModelId
    if (defaultId.isNotBlank()) {
        candidates.firstOrNull { it.modelId == defaultId.trim() }?.let { return it }
        return MediaGenerationModel(modelId = defaultId.trim(), kind = kind)
    }
    return candidates.firstOrNull()
        ?: throw IllegalStateException("供应商「${setting.name}」未配置${kindLabel(kind)}模型")
}

fun kindLabel(kind: MediaKind): String = if (kind == MediaKind.IMAGE) "图像" else "视频"

const val MAX_IMAGE_COUNT = 10
const val MAX_BATCH_PROMPTS = 10
const val MAX_PROMPT_CHARS = 20_000
const val MAX_DURATION_SECONDS = 600

/** 参数边界校验：只拦明显无效的取值，模型级限制由服务端判定并原样报回。 */
fun validateMediaParams(
    kind: MediaKind,
    prompt: String,
    count: Int? = null,
    resolution: String? = null,
    aspectRatio: String? = null,
    durationSeconds: Int? = null,
    seed: Long? = null,
) {
    require(prompt.isNotBlank()) { "prompt 不能为空" }
    require(prompt.length <= MAX_PROMPT_CHARS) { "prompt 过长（上限 $MAX_PROMPT_CHARS 字符）" }
    if (kind == MediaKind.IMAGE) {
        require(count == null || count in 1..MAX_IMAGE_COUNT) {
            "count 须在 1..$MAX_IMAGE_COUNT 之间"
        }
        require(durationSeconds == null) { "图像生成不支持 durationSeconds" }
    } else {
        require(count == null || count == 1) { "视频生成每次产出一段，count 只能为 1" }
        durationSeconds?.let { validateDuration(it) }
    }
    resolution?.takeIf { it.isNotBlank() }?.let { validateResolution(kind, it) }
    aspectRatio?.takeIf { it.isNotBlank() }?.let { validateAspectRatio(it) }
    require(seed == null || seed >= 0) { "seed 不能为负数" }
}

fun validateDuration(durationSeconds: Int) {
    require(durationSeconds == -1 || durationSeconds in 1..MAX_DURATION_SECONDS) {
        "durationSeconds 须为 -1（智能时长）或 1..$MAX_DURATION_SECONDS"
    }
}

private val PIXEL_SIZE_PATTERN = Regex("""(\d{2,5})x(\d{2,5})""", RegexOption.IGNORE_CASE)
private val TIER_PATTERN = Regex("""(480|720|1080|1440|2160)p|[1248]k""", RegexOption.IGNORE_CASE)

fun validateResolution(kind: MediaKind, resolution: String) {
    val value = resolution.trim()
    if (kind == MediaKind.IMAGE && value.equals("auto", ignoreCase = true)) return
    val pixel = PIXEL_SIZE_PATTERN.matchEntire(value)
    if (pixel != null) {
        val (w, h) = pixel.destructured
        require(w.toInt() in 64..8192 && h.toInt() in 64..8192) {
            "尺寸每边须在 64..8192 像素之间: $resolution"
        }
        return
    }
    require(TIER_PATTERN.matches(value)) {
        "尺寸格式不正确: $resolution（像素尺寸如 1536x1024，档位如 2K / 1080p）"
    }
}

private val ASPECT_PATTERN = Regex("""(\d{1,3}):(\d{1,3})""")

fun validateAspectRatio(aspectRatio: String) {
    val value = aspectRatio.trim()
    if (value.equals("adaptive", ignoreCase = true)) return
    val match = ASPECT_PATTERN.matchEntire(value)
        ?: throw IllegalArgumentException("比例格式不正确: $aspectRatio（如 16:9）")
    val (w, h) = match.destructured
    require(w.toInt() in 1..100 && h.toInt() in 1..100) { "比例每项须在 1..100 之间: $aspectRatio" }
}

private val MIME_EXTENSIONS = mapOf(
    "image/png" to "png",
    "image/jpeg" to "jpg",
    "image/webp" to "webp",
    "image/gif" to "gif",
    "image/svg+xml" to "svg",
    "video/mp4" to "mp4",
    "video/webm" to "webm",
    "video/quicktime" to "mov",
    "video/x-matroska" to "mkv",
)

private val TIMESTAMP_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

/**
 * 产物相对路径：`media/<时间戳>-<任务 id 前段>-<序号>.<扩展名>`。
 * 扩展名优先取 mimeType，其次取地址路径后缀，最后按 kind 兜底。
 */
fun mediaOutputRelativePath(
    kind: MediaKind,
    taskId: String,
    index: Int,
    mimeType: String?,
    url: String?,
    timestampMillis: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val stamp = TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(timestampMillis).atZone(zone))
    val safeTask = taskId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        .take(12).ifEmpty { "task" }
    val ext = MIME_EXTENSIONS[mimeType?.substringBefore(';')?.trim()?.lowercase()]
        ?: url?.substringBefore('?')?.substringAfterLast('.', "")
            ?.lowercase()?.takeIf { it.length in 2..5 && it.all { c -> c.isLetterOrDigit() } }
        ?: if (kind == MediaKind.IMAGE) "png" else "mp4"
    return "media/$stamp-$safeTask-${index + 1}.$ext"
}

private val BEARER_PATTERN = Regex("""(?i)(Bearer\s+)[A-Za-z0-9._~+/=-]+""")
private val KEY_VALUE_PATTERN =
    Regex("""(?i)((?:api[_-]?key|authorization|x-api-key)\s*[:=]\s*)(?!Bearer\s)[^\s,;"']+""")

/** 把错误文本里的密钥值擦掉再回显，防止服务端回声把密钥带进历史。 */
fun scrubSecret(text: String, secret: String?): String {
    var out = if (secret.isNullOrEmpty()) text else text.replace(secret, "***")
    out = BEARER_PATTERN.replace(out, "$1***")
    out = KEY_VALUE_PATTERN.replace(out, "$1***")
    return out
}

/** 本机 http 地址（自建服务）：允许不填凭证。 */
fun isLocalHttpBaseUrl(baseUrl: String): Boolean {
    val uri = runCatching { URI(baseUrl.trim()) }.getOrNull() ?: return false
    val host = uri.host?.lowercase()
    return uri.scheme == "http" && (host == "localhost" || host == "127.0.0.1" || host == "::1")
}

/**
 * 把配置里的凭证引用解析成运行时设置：只在内存里持有明文，不回写配置。
 * 引用为空或解析不到（未授权/不存在）直接报错并点名凭证，不静默降级。
 */
fun resolveMediaSetting(
    setting: MediaGenerationProviderSetting,
    credentialResolver: (name: String) -> String?,
): MediaGenerationProviderSetting {
    val ref = setting.apiKey.trim()
    // 本机 http 自建服务允许不填凭证；其余地址仍必须填凭证库引用。
    if (ref.isEmpty()) {
        require(isLocalHttpBaseUrl(setting.baseUrl)) {
            "供应商「${setting.name}」未填凭证库引用（\$\$凭证名），请先在媒体设置里补上" +
                "（仅本机 http 自建服务可不填）"
        }
        val localHeaders = setting.customHeaders.map { header ->
            val v = header.value.trim()
            if (CREDENTIAL_REF_PATTERN.matches(v)) {
                val headerName = v.removePrefix("\$\$")
                val resolved = credentialResolver(headerName)
                    ?: throw IllegalStateException("请求头 ${header.name} 的凭证 $headerName 解析失败")
                MediaGenerationCustomHeader(header.name, resolved)
            } else {
                header
            }
        }
        return setting.copyProvider(apiKey = "", customHeaders = localHeaders)
    }
    require(CREDENTIAL_REF_PATTERN.matches(ref)) {
        "供应商「${setting.name}」的密钥不是凭证库引用，拒绝使用明文"
    }
    val name = ref.removePrefix("\$\$")
    val value = credentialResolver(name)
        ?: throw IllegalStateException(
            "凭证 $name 解析失败：不存在或未授权（HTTP_HEADER 用途），请在凭证库里确认",
        )
    val headers = setting.customHeaders.map { header ->
        val v = header.value.trim()
        if (CREDENTIAL_REF_PATTERN.matches(v)) {
            val headerName = v.removePrefix("\$\$")
            val resolved = credentialResolver(headerName)
                ?: throw IllegalStateException("请求头 ${header.name} 的凭证 $headerName 解析失败")
            MediaGenerationCustomHeader(header.name, resolved)
        } else {
            header
        }
    }
    return setting.copyProvider(apiKey = value, customHeaders = headers)
}

private fun textResult(payload: JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(payload.toString()))

private fun errorResult(message: String): List<UIMessagePart> =
    textResult(buildJsonObject { put("error", message) })

private suspend fun guarded(
    secret: () -> String?,
    block: suspend () -> List<UIMessagePart>,
): List<UIMessagePart> = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    errorResult(scrubSecret(e.message ?: e.javaClass.simpleName, secret()))
}

private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun schema(props: Map<String, JsonObject>, required: List<String>): InputSchema.Obj =
    InputSchema.Obj(properties = JsonObject(props), required = required)

private fun JsonElement.obj(): JsonObject = (this as? JsonObject) ?: JsonObject(emptyMap())
private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
private fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull
private fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull
private fun JsonObject.bool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull
private fun JsonObject.stringList(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull {
        (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() }
    } ?: emptyList()

/** 产物下载上限：图像 64MB、视频 512MB，超限报错不落半成品。 */
const val MAX_IMAGE_BYTES = 64L * 1024 * 1024
const val MAX_VIDEO_BYTES = 512L * 1024 * 1024

/** 媒体生成用 HTTP 客户端：同步图像接口可能跑数分钟，读超时放宽。 */
fun mediaHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(600, TimeUnit.SECONDS)
    .writeTimeout(120, TimeUnit.SECONDS)
    .followRedirects(false)
    .build()

/**
 * 下载一个产物地址到 [target]：只接受 https（本地 http 除外），逐跳重定向且
 * 每跳按同源规则重算鉴权头，跨源不带密钥。流式落盘并封顶字节数。
 */
internal fun downloadMediaOutput(
    client: OkHttpClient,
    setting: MediaGenerationProviderSetting,
    url: String,
    target: Path,
    maxBytes: Long,
) {
    var current = url
    repeat(6) {
        val uri = runCatching { URI(current) }.getOrNull()
            ?: throw IOException("产物地址格式不正确")
        val host = uri.host?.lowercase()
        val isLocal = host == "localhost" || host == "127.0.0.1" || host == "::1"
        require(uri.scheme == "https" || (uri.scheme == "http" && isLocal)) {
            "产物地址必须使用 https"
        }
        val request = Request.Builder().url(current).apply {
            setting.downloadHeaders(current).forEach { (name, value) -> header(name, value) }
        }.build()
        client.newCall(request).execute().use { response ->
            if (response.code in 300..399) {
                val location = response.header("Location")
                    ?: throw IOException("产物下载重定向缺少 Location（HTTP ${response.code}）")
                current = URI(current).resolve(location).toString()
                return@use
            }
            if (!response.isSuccessful) {
                throw IOException("产物下载失败（HTTP ${response.code}）")
            }
            val body = response.body
            val declared = body.contentLength()
            require(declared < 0 || declared <= maxBytes) {
                "产物过大（$declared 字节，上限 $maxBytes）"
            }
            val tmp = target.resolveSibling(".${target.fileName}.tmp")
            try {
                body.byteStream().use { input ->
                    Files.newOutputStream(tmp).use { output ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            total += read
                            require(total <= maxBytes) { "产物过大（上限 $maxBytes 字节）" }
                            output.write(buf, 0, read)
                        }
                    }
                }
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(tmp)
            }
            return
        }
    }
    throw IOException("产物下载重定向次数过多")
}

/** 最近产物（工作区 media/ 下的文件），供 UI 列表；目录不存在返回空表。 */
data class MediaArtifact(val relativePath: String, val sizeBytes: Long, val modifiedMillis: Long)

fun listMediaArtifacts(workspaceRoot: Path, limit: Int = 50): List<MediaArtifact> {
    val dir = workspaceRoot.resolve("media")
    if (!Files.isDirectory(dir) || dir.isSymbolicLink()) return emptyList()
    return Files.list(dir).use { stream ->
        stream.filter { Files.isRegularFile(it) && !it.isSymbolicLink() }
            .map {
                MediaArtifact(
                    relativePath = "media/${it.fileName}",
                    sizeBytes = Files.size(it),
                    modifiedMillis = Files.getLastModifiedTime(it).toMillis(),
                )
            }
            .sorted(compareByDescending { it.modifiedMillis })
            .limit(limit.toLong())
            .toList()
    }
}

/** 批量汇总状态：全成 succeeded、全败 failed、其余 partial（全败不报 partial）。 */
fun mediaBatchStatus(succeeded: Int, partial: Int, total: Int): String = when {
    total > 0 && succeeded == total -> "succeeded"
    succeeded == 0 && partial == 0 -> "failed"
    else -> "partial"
}

/**
 * 产物预览部件：图像给图片部件；视频只给文字占位（相对路径），不给视频部件，
 * 避免后续发给模型时把整段视频编码进请求。产物文件本身照常落盘。
 */
fun mediaResultPreviewParts(
    kind: MediaKind,
    relativePaths: List<String>,
    uriFor: (String) -> String,
): List<UIMessagePart> = relativePaths.map { relative ->
    if (kind == MediaKind.IMAGE) {
        UIMessagePart.Image(uriFor(relative))
    } else {
        UIMessagePart.Text(uiTextFormat("[视频产物: {0}]", relative))
    }
}

/**
 * 图像 / 视频生成工具。两者都走审批（付费 + 写文件）。
 * [credentialResolver] 按凭证名经授权门取明文，只在单次执行内存里使用。
 */
fun createMediaTools(
    io: FileSystemWorkspaceIO,
    store: MediaConfigStore,
    credentialResolver: (name: String) -> String?,
    httpClient: OkHttpClient = mediaHttpClient(),
    registry: MediaTaskRegistry? = null,
): List<Tool> {
    val manager = MediaGenerationManager(httpClient)

    suspend fun executeOne(kind: MediaKind, args: JsonObject): List<UIMessagePart> {
        var secret: String? = null
        return guarded({ secret }) {
            val prompt = args.str("prompt") ?: throw IllegalArgumentException("prompt 不能为空")
            val config = store.load()
            val setting = config.pickProvider(kind, args.str("provider"))
            val model = config.pickModel(setting, kind, args.str("model"))
            val count = args.int("count")
            val resolution = args.str("size") ?: args.str("resolution")
                ?: if (kind == MediaKind.IMAGE) config.defaultImageSize.takeIf { it.isNotBlank() }
                else config.defaultVideoResolution.takeIf { it.isNotBlank() }
            val aspectRatio = args.str("aspectRatio")
                ?: config.defaultAspectRatio.takeIf { it.isNotBlank() }
            val duration = if (kind == MediaKind.VIDEO) {
                args.int("durationSeconds") ?: config.defaultDurationSeconds
            } else {
                args.int("durationSeconds")
            }
            val seed = args.long("seed")
            validateMediaParams(kind, prompt, count, resolution, aspectRatio, duration, seed)
            val timeoutSeconds = args.int("timeoutSeconds")
            require(timeoutSeconds == null || timeoutSeconds in 30..7200) {
                "timeoutSeconds 须在 30..7200 之间"
            }

            val inputs = buildInputs(kind, args, io)
            val runtime = resolveMediaSetting(setting, credentialResolver)
            secret = runtime.apiKey

            val request = MediaGenerationRequest(
                prompt = prompt,
                inputs = inputs,
                count = count,
                resolution = resolution,
                aspectRatio = aspectRatio,
                durationSeconds = duration,
                generateAudio = if (kind == MediaKind.VIDEO) args.bool("generateAudio") else null,
                watermark = args.bool("watermark"),
                seed = seed,
                promptEnhancement = args.bool("promptEnhancement"),
            )
            // 异步任务：提交后轮询到终态，每次状态流转登记进度，超时显式失败
            val startedAt = System.currentTimeMillis()
            var lastTask: MediaGenerationTask? = null
            val history = mutableListOf<String>()
            try {
                manager.generate(
                    setting = runtime,
                    model = model,
                    request = request,
                    interval = 10.seconds,
                    timeout = (timeoutSeconds?.seconds)
                        ?: if (kind == MediaKind.IMAGE) 20.minutes else 60.minutes,
                ).collect { task ->
                    lastTask = task
                    if (history.lastOrNull() != task.status.name) history += task.status.name
                    registry?.record(
                        taskId = task.id, kind = kind.name.lowercase(),
                        provider = setting.name, model = model.modelId,
                        status = task.status.name,
                        error = task.error?.message?.let { scrubSecret(it, secret) },
                    )
                }
            } catch (e: CancellationException) {
                // 取消先登记 CANCELLED 再重抛，登记失败不掩盖取消本身
                lastTask?.let { task ->
                    runCatching {
                        registry?.record(
                            taskId = task.id, kind = kind.name.lowercase(),
                            provider = setting.name, model = model.modelId,
                            status = "CANCELLED",
                            error = scrubSecret(e.message ?: "已取消", secret),
                        )
                    }.onFailure { error -> applog.AppLog.w("媒体") { "媒体任务登记失败: ${error.message}" } }
                }
                throw e
            } catch (e: Exception) {
                // 轮询超时/网络/解析等一切失败：先登记 FAILED（错误擦除密钥）再报出
                lastTask?.let { task ->
                    runCatching {
                        registry?.record(
                            taskId = task.id, kind = kind.name.lowercase(),
                            provider = setting.name, model = model.modelId,
                            status = "FAILED",
                            error = scrubSecret(e.message ?: e.javaClass.simpleName, secret),
                        )
                    }.onFailure { error -> applog.AppLog.w("媒体") { "媒体任务登记失败: ${error.message}" } }
                }
                throw e
            }
            val task = lastTask ?: throw IllegalStateException("媒体生成未返回任何任务状态")
            val elapsedSeconds = (System.currentTimeMillis() - startedAt) / 1000
            val finished = try {
                finishTask(
                    kind, setting.name, model.modelId, runtime, task, io, httpClient,
                    expectedCount = count,
                )
            } catch (e: CancellationException) {
                runCatching {
                    registry?.record(
                        taskId = task.id, kind = kind.name.lowercase(),
                        provider = setting.name, model = model.modelId,
                        status = "CANCELLED",
                        error = scrubSecret(e.message ?: "已取消", secret),
                    )
                }.onFailure { error -> applog.AppLog.w("媒体") { "媒体任务登记失败: ${error.message}" } }
                throw e
            } catch (e: Exception) {
                // 下载/落盘失败同样登记，不让任务停在成功状态无产物
                runCatching {
                    registry?.record(
                        taskId = task.id, kind = kind.name.lowercase(),
                        provider = setting.name, model = model.modelId,
                        status = "FAILED",
                        error = scrubSecret(e.message ?: e.javaClass.simpleName, secret),
                    )
                }.onFailure { error -> applog.AppLog.w("媒体") { "媒体任务登记失败: ${error.message}" } }
                throw e
            }
            finished
                .let { parts ->
                    val files = (parts.firstOrNull() as? UIMessagePart.Text)?.text
                        ?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
                        ?.let { obj ->
                            (obj["files"] as? JsonArray)?.mapNotNull { f ->
                                (f as? JsonObject)?.str("path")
                            }
                        } ?: emptyList()
                    val headStatus = (parts.firstOrNull() as? UIMessagePart.Text)?.text
                        ?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
                        ?.str("status")
                    registry?.record(
                        taskId = task.id, kind = kind.name.lowercase(),
                        provider = setting.name, model = model.modelId,
                        status = if (headStatus == "partial") "PARTIAL" else task.status.name,
                        files = files,
                        error = task.error?.message?.let { scrubSecret(it, secret) },
                    )
                    // 文本结果补进度信息，预览部件原样保留在后面
                    val head = parts.firstOrNull() as? UIMessagePart.Text
                    if (head == null) {
                        parts
                    } else {
                        val obj = runCatching {
                            Json.parseToJsonElement(head.text).jsonObject
                        }.getOrNull()
                        if (obj == null) {
                            parts
                        } else {
                            val enriched = JsonObject(obj + mapOf(
                                "progress" to buildJsonArray { history.forEach { add(JsonPrimitive(it)) } },
                                "elapsedSeconds" to JsonPrimitive(elapsedSeconds),
                            ))
                            listOf(UIMessagePart.Text(enriched.toString())) + parts.drop(1)
                        }
                    }
                }
        }
    }

    suspend fun execute(kind: MediaKind, input: JsonElement): List<UIMessagePart> {
        val args = input.obj()
        val rawPrompts = args["prompts"]
        if (rawPrompts == null) return executeOne(kind, args)
        // prompt 与 prompts 同给、超上限、空数组等都走显式 error 结果，不抛异常不静默取舍
        if (args.str("prompt") != null) {
            return errorResult("prompt 与 prompts 只能二选一，不能同时提供")
        }
        val rawList = rawPrompts as? JsonArray
            ?: return errorResult("prompts 须为字符串数组")
        if (rawList.isEmpty()) return errorResult("prompts 不能为空数组")
        if (rawList.size > MAX_BATCH_PROMPTS) {
            return errorResult("批量 prompts 上限 $MAX_BATCH_PROMPTS 条，实际 ${rawList.size} 条")
        }
        val prompts = args.stringList("prompts")
        if (prompts.size != rawList.size) {
            return errorResult("prompts 每条都须为非空字符串")
        }
        // 批量：逐条顺序执行，单条失败不吞掉其余结果，汇总里逐条标注
        val summaries = mutableListOf<JsonObject>()
        val previews = mutableListOf<UIMessagePart>()
        for ((index, prompt) in prompts.withIndex()) {
            val single = JsonObject(args - "prompts" + ("prompt" to JsonPrimitive(prompt)))
            val parts = executeOne(kind, single)
            val head = (parts.firstOrNull() as? UIMessagePart.Text)?.text
                ?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
            summaries += buildJsonObject {
                put("index", index)
                put("prompt", prompt.take(200))
                if (head != null) {
                    head.forEach { (k, v) -> put(k, v) }
                } else {
                    put("error", "无结果")
                }
            }
            previews += parts.drop(1)
        }
        val succeeded = summaries.count { it.str("status") == "succeeded" }
        val partial = summaries.count { it.str("status") == "partial" }
        return listOf(
            UIMessagePart.Text(buildJsonObject {
                put("status", mediaBatchStatus(succeeded, partial, summaries.size))
                put("batch", summaries.size)
                put("succeeded", succeeded)
                put("partial", partial)
                put("failed", summaries.size - succeeded - partial)
                put("results", JsonArray(summaries))
            }.toString()),
        ) + previews
    }

    val imageTool = Tool(
        name = "image_generate",
        description = "生成或编辑图像，产物保存到工作区 media/ 目录并回显相对路径。" +
            "referenceImages 可填工作区内相对路径或 https 地址（参考图生图/编辑）。" +
            "供应商与模型默认取媒体设置，可用 provider/model 覆盖。执行前需用户审批。",
        parameters = {
            schema(
                mapOf(
                    "prompt" to stringProp("图像描述或编辑指令（与 prompts 二选一）"),
                    "provider" to stringProp("供应商名称（可选，默认用媒体设置选中项）"),
                    "model" to stringProp("模型名（可选，默认用媒体设置默认图像模型）"),
                    "size" to stringProp("尺寸：像素尺寸如 1536x1024，或档位 1K/2K/4K（可选）"),
                    "aspectRatio" to stringProp("比例如 16:9（可选，部分供应商支持）"),
                    "count" to buildJsonObject {
                        put("type", "integer"); put("description", "生成数量 1..$MAX_IMAGE_COUNT，默认 1")
                    },
                    "referenceImages" to buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put("description", "参考图：工作区相对路径或 https 地址数组（可选）")
                    },
                    "seed" to buildJsonObject {
                        put("type", "integer"); put("description", "随机种子（可选，部分供应商支持）")
                    },
                    "watermark" to buildJsonObject {
                        put("type", "boolean"); put("description", "是否加水印（可选）")
                    },
                    "promptEnhancement" to buildJsonObject {
                        put("type", "boolean"); put("description", "提示词增强（可选，部分供应商支持）")
                    },
                    "prompts" to buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put("description", "批量提示词数组（可选，与 prompt 二选一，上限 $MAX_BATCH_PROMPTS 条）")
                    },
                    "timeoutSeconds" to buildJsonObject {
                        put("type", "integer"); put("description", "轮询超时秒数 30..7200（可选）")
                    },
                ),
                emptyList(),
            )
        },
        needsApproval = { true },
        execute = { input -> execute(MediaKind.IMAGE, input) },
    )

    val videoTool = Tool(
        name = "video_generate",
        description = "生成视频，产物保存到工作区 media/ 目录并回显相对路径。" +
            "firstFrame/lastFrame/referenceImages 须为公网 https 地址。" +
            "供应商与模型默认取媒体设置，可用 provider/model 覆盖。执行前需用户审批。",
        parameters = {
            schema(
                mapOf(
                    "prompt" to stringProp("视频描述（与 prompts 二选一）"),
                    "provider" to stringProp("供应商名称（可选，默认用媒体设置选中项）"),
                    "model" to stringProp("模型名（可选，默认用媒体设置默认视频模型）"),
                    "resolution" to stringProp("清晰度档位如 720p/1080p/2K，或像素尺寸（可选）"),
                    "aspectRatio" to stringProp("比例如 16:9 / 9:16（可选）"),
                    "durationSeconds" to buildJsonObject {
                        put("type", "integer")
                        put("description", "时长秒数 1..$MAX_DURATION_SECONDS，-1 为智能时长（可选）")
                    },
                    "firstFrame" to stringProp("首帧图 https 地址（可选）"),
                    "lastFrame" to stringProp("尾帧图 https 地址（可选）"),
                    "referenceImages" to buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put("description", "参考图 https 地址数组（可选）")
                    },
                    "generateAudio" to buildJsonObject {
                        put("type", "boolean"); put("description", "是否生成音频（可选）")
                    },
                    "watermark" to buildJsonObject {
                        put("type", "boolean"); put("description", "是否加水印（可选）")
                    },
                    "seed" to buildJsonObject {
                        put("type", "integer"); put("description", "随机种子（可选，部分供应商支持）")
                    },
                    "prompts" to buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put("description", "批量提示词数组（可选，与 prompt 二选一，上限 $MAX_BATCH_PROMPTS 条）")
                    },
                    "timeoutSeconds" to buildJsonObject {
                        put("type", "integer"); put("description", "轮询超时秒数 30..7200（可选，默认 3600）")
                    },
                ),
                emptyList(),
            )
        },
        needsApproval = { true },
        execute = { input -> execute(MediaKind.VIDEO, input) },
    )

    // 未结束任务续查 / 重新下载：按登记的供应商与模型向服务端查一次，
    // 成功且尚无产物（或显式 redownload）时下载落盘并更新登记。
    suspend fun refreshTask(args: JsonObject): List<UIMessagePart> {
        var secret: String? = null
        return guarded({ secret }) {
            val taskId = args.str("taskId")
                ?: return@guarded errorResult("refresh/redownload 须带 taskId")
            val reg = registry ?: return@guarded errorResult("任务登记不可用，无法续查")
            val record = reg.find(taskId)
                ?: return@guarded errorResult("未找到任务登记: $taskId")
            val kind = if (record.kind == "video") MediaKind.VIDEO else MediaKind.IMAGE
            val config = store.load()
            val setting = config.pickProvider(kind, record.provider)
            val model = config.pickModel(setting, kind, record.model)
            val runtime = resolveMediaSetting(setting, credentialResolver)
            secret = runtime.apiKey
            val task = try {
                manager.query(runtime, model, taskId).getOrThrow()
            } catch (e: CancellationException) {
                runCatching {
                    reg.record(
                        taskId = taskId, kind = record.kind, provider = setting.name,
                        model = model.modelId, status = "CANCELLED",
                        error = scrubSecret(e.message ?: "已取消", secret),
                    )
                }.onFailure { error -> applog.AppLog.w("媒体") { "媒体任务登记失败: ${error.message}" } }
                throw e
            } catch (e: Exception) {
                runCatching {
                    reg.record(
                        taskId = taskId, kind = record.kind, provider = setting.name,
                        model = model.modelId, status = "FAILED",
                        error = scrubSecret(e.message ?: e.javaClass.simpleName, secret),
                    )
                }.onFailure { error -> applog.AppLog.w("媒体") { "媒体任务登记失败: ${error.message}" } }
                throw e
            }
            val redownload = args.bool("redownload") == true
            if (task.status == MediaGenerationStatus.SUCCEEDED &&
                (redownload || record.files.isEmpty())
            ) {
                val parts = try {
                    finishTask(
                        kind, setting.name, model.modelId, runtime, task, io, httpClient,
                    )
                } catch (e: CancellationException) {
                    runCatching {
                        reg.record(
                            taskId = taskId, kind = record.kind, provider = setting.name,
                            model = model.modelId, status = "CANCELLED",
                            error = scrubSecret(e.message ?: "已取消", secret),
                        )
                    }.onFailure { error -> applog.AppLog.w("媒体") { "媒体任务登记失败: ${error.message}" } }
                    throw e
                } catch (e: Exception) {
                    runCatching {
                        reg.record(
                            taskId = taskId, kind = record.kind, provider = setting.name,
                            model = model.modelId, status = "FAILED",
                            error = scrubSecret(e.message ?: e.javaClass.simpleName, secret),
                        )
                    }.onFailure { error -> applog.AppLog.w("媒体") { "媒体任务登记失败: ${error.message}" } }
                    throw e
                }
                val files = (parts.firstOrNull() as? UIMessagePart.Text)?.text
                    ?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
                    ?.let { obj ->
                        (obj["files"] as? JsonArray)?.mapNotNull { f ->
                            (f as? JsonObject)?.str("path")
                        }
                    } ?: emptyList()
                reg.record(
                    taskId = taskId, kind = record.kind, provider = setting.name,
                    model = model.modelId,
                    status = if (files.isEmpty()) "FAILED" else task.status.name,
                    files = files,
                    error = if (files.isEmpty()) "续查成功但无产物可下载" else null,
                )
                parts
            } else {
                reg.record(
                    taskId = taskId, kind = record.kind, provider = setting.name,
                    model = model.modelId, status = task.status.name,
                    files = record.files,
                    error = task.error?.message?.let { scrubSecret(it, secret) },
                )
                textResult(buildJsonObject {
                    put("taskId", taskId)
                    put("status", task.status.name.lowercase())
                    put("refreshed", true)
                    put("files", buildJsonArray {
                        record.files.forEach { add(JsonPrimitive(it)) }
                    })
                    task.error?.let {
                        put("error", scrubSecret(it.message, secret))
                    }
                })
            }
        }
    }

    val statusTool = Tool(
        name = "media_task_status",
        description = "查询媒体生成任务登记：不带 taskId 列最近任务，带 taskId 查单个任务的状态流转与产物路径。" +
            "refresh=true 时向供应商续查未结束任务，redownload=true 时重新下载产物（两者需审批）。",
        parameters = {
            schema(
                mapOf(
                    "taskId" to stringProp("任务 id（可选）"),
                    "limit" to buildJsonObject {
                        put("type", "integer"); put("description", "最近任务条数 1..50（可选，默认 20）")
                    },
                    "refresh" to buildJsonObject {
                        put("type", "boolean")
                        put("description", "向供应商续查该任务最新状态（可选，须带 taskId）")
                    },
                    "redownload" to buildJsonObject {
                        put("type", "boolean")
                        put("description", "续查并重新下载产物到 media/（可选，须带 taskId）")
                    },
                ),
                emptyList(),
            )
        },
        needsApproval = { input ->
            val a = input.obj()
            a.bool("refresh") == true || a.bool("redownload") == true
        },
        execute = { input ->
            val args = input.obj()
            if (args.bool("refresh") == true || args.bool("redownload") == true) {
                refreshTask(args)
            } else {
                val records = when {
                    registry == null -> emptyList()
                    args.str("taskId") != null -> listOfNotNull(registry.find(args.str("taskId")!!))
                    else -> registry.list(args.int("limit")?.coerceIn(1, 50) ?: 20)
                }
                textResult(buildJsonObject {
                    put("tasks", buildJsonArray {
                        records.forEach { r ->
                            add(buildJsonObject {
                                put("taskId", r.taskId)
                                put("kind", r.kind)
                                put("provider", r.provider)
                                put("model", r.model)
                                put("status", r.status)
                                put("statusHistory", buildJsonArray {
                                    r.statusHistory.forEach { add(JsonPrimitive(it)) }
                                })
                                put("files", buildJsonArray {
                                    r.files.forEach { add(JsonPrimitive(it)) }
                                })
                                r.error?.let { put("error", scrubSecret(it, null)) }
                                put("updatedAtMillis", r.updatedAtMillis)
                            })
                        }
                    })
                })
            }
        },
    )

    return listOf(imageTool, videoTool, statusTool)
}

/** 组装多模态输入：图像参考图接受工作区路径；视频素材只接受公网 https 地址。 */
private fun buildInputs(
    kind: MediaKind,
    args: JsonObject,
    io: FileSystemWorkspaceIO,
): List<MediaGenerationInput> {
    val inputs = mutableListOf<MediaGenerationInput>()
    if (kind == MediaKind.IMAGE) {
        for (ref in args.stringList("referenceImages")) {
            inputs += MediaGenerationInput.Image(url = resolveImageReference(ref, io))
        }
        return inputs
    }
    args.str("firstFrame")?.let {
        inputs += MediaGenerationInput.Image(url = requireRemoteUrl(it, "firstFrame"), role = ImageRole.FIRST_FRAME)
    }
    args.str("lastFrame")?.let {
        inputs += MediaGenerationInput.Image(url = requireRemoteUrl(it, "lastFrame"), role = ImageRole.LAST_FRAME)
    }
    for (ref in args.stringList("referenceImages")) {
        inputs += MediaGenerationInput.Image(url = requireRemoteUrl(ref, "referenceImages"))
    }
    return inputs
}

private fun resolveImageReference(ref: String, io: FileSystemWorkspaceIO): String {
    if (ref.startsWith("https://") || ref.startsWith("data:")) return ref
    val path = io.resolveToolPath(ref)
    require(Files.isRegularFile(path)) { "参考图不存在: $ref" }
    return path.toFile().absolutePath
}

private fun requireRemoteUrl(ref: String, field: String): String {
    require(ref.startsWith("https://")) {
        "$field 须为公网 https 地址（视频接口不接受本地文件）: $ref"
    }
    return ref
}

/** 终态任务落盘：成功逐项保存产物并回显相对路径；失败把供应商错误原样报出。 */
private suspend fun finishTask(
    kind: MediaKind,
    providerName: String,
    modelId: String,
    runtime: MediaGenerationProviderSetting,
    task: MediaGenerationTask,
    io: FileSystemWorkspaceIO,
    httpClient: OkHttpClient,
    expectedCount: Int? = null,
): List<UIMessagePart> {
    if (task.status != MediaGenerationStatus.SUCCEEDED) {
        val detail = task.error?.let { e ->
            listOfNotNull(e.code, e.message).joinToString(": ")
        } ?: "无错误详情"
        return errorResult(
            "${kindLabel(kind)}生成未成功（状态 ${task.status}，任务 ${task.id}）: " +
                scrubSecret(detail, runtime.apiKey),
        )
    }
    if (task.outputs.isEmpty()) {
        return errorResult("${kindLabel(kind)}生成任务 ${task.id} 已完成但没有产物")
    }
    val files = withContext(Dispatchers.IO) {
        task.outputs.mapIndexed { index, output ->
            saveOutput(kind, task.id, index, output, runtime, io, httpClient)
        }
    }
    val previews = mediaResultPreviewParts(kind, files.map { it.first }) { relative ->
        io.resolveToolPath(relative).toUri().toString()
    }
    // 请求多张只拿到更少：标注 partial 与期望/实际数，不报 succeeded 冒充齐全
    val partial = expectedCount != null && expectedCount > 1 && files.size < expectedCount
    return textResult(buildJsonObject {
        put("status", if (partial) "partial" else "succeeded")
        if (partial) {
            put("partial", true)
            put("expectedCount", expectedCount)
            put("actualCount", files.size)
        }
        put("provider", providerName)
        put("model", modelId)
        put("taskId", task.id)
        put("files", buildJsonArray {
            files.forEach { (relative, bytes, mime) ->
                add(buildJsonObject {
                    put("path", relative)
                    put("bytes", bytes)
                    put("mimeType", mime)
                })
            }
        })
    }) + previews
}

private fun saveOutput(
    kind: MediaKind,
    taskId: String,
    index: Int,
    output: MediaGenerationOutput,
    runtime: MediaGenerationProviderSetting,
    io: FileSystemWorkspaceIO,
    httpClient: OkHttpClient,
): Triple<String, Long, String> {
    val relative = mediaOutputRelativePath(
        kind = kind,
        taskId = taskId,
        index = index,
        mimeType = output.mimeType,
        url = output.url,
        timestampMillis = System.currentTimeMillis(),
    )
    var target = io.resolveToolPath(relative)
    Files.createDirectories(target.parent)
    check(!target.parent.isSymbolicLink()) { "media 目录是软链，拒绝写入" }
    // 同秒同任务重跑时避开已有文件，不覆盖旧产物
    var candidate = relative
    var suffix = 2
    while (Files.exists(target)) {
        candidate = relative.replace(Regex("""\.([^.]+)$"""), "-$suffix.$1")
        target = io.resolveToolPath(candidate)
        suffix++
    }
    val maxBytes = if (kind == MediaKind.IMAGE) MAX_IMAGE_BYTES else MAX_VIDEO_BYTES
    val data = output.data
    when {
        data != null -> {
            require(data.size.toLong() <= maxBytes) { "产物过大（上限 $maxBytes 字节）" }
            Files.write(target, data)
        }
        !output.url.isNullOrBlank() ->
            downloadMediaOutput(httpClient, runtime, output.url, target, maxBytes)
        else -> throw IOException("产物既无内联数据也无下载地址")
    }
    return Triple(candidate, Files.size(target), output.mimeType)
}
