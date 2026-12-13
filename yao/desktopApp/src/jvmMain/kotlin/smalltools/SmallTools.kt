package smalltools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import yao.CorruptFileBackup
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * 翻译 / OCR 小工具（零新依赖，借鉴思路不抄代码）。
 *
 * 路线：默认走已配提供商（OpenAI 兼容 chat completions，视觉模型做 OCR），
 * 也可配自定义服务地址 + 凭证引用（密钥只存 `$$凭证名`，明文拒绝落盘）。
 * OCR 另有本地 tesseract 可选：探测到才用，探测不到显式提示走云端，
 * 不静默降级。请求构造为纯函数（不含密钥值），便于单测与日志。
 */

/** 常用目标语言（代码 -> 展示名），工具入参可填代码或名称。 */
val TRANSLATE_LANGUAGES: List<Pair<String, String>> = listOf(
    "zh" to "中文", "en" to "English", "ja" to "日本語", "ko" to "한국어",
    "fr" to "Français", "de" to "Deutsch", "es" to "Español", "ru" to "Русский",
    "ar" to "العربية", "pt" to "Português", "it" to "Italiano", "vi" to "Tiếng Việt",
    "th" to "ไทย", "id" to "Bahasa Indonesia", "hi" to "हिन्दी", "tr" to "Türkçe",
)

/** 语言入参规范化：代码/中文名/英文名都认，未知原样透传给模型理解。 */
fun normalizeLanguage(raw: String): String {
    val value = raw.trim()
    if (value.isEmpty()) return "zh"
    TRANSLATE_LANGUAGES.firstOrNull {
        it.first.equals(value, ignoreCase = true) || it.second == value
    }?.let { return it.first }
    return when (value.lowercase()) {
        "中文", "简体中文", "chinese" -> "zh"
        "英文", "英语" -> "en"
        "日文", "日语", "japanese" -> "ja"
        "韩文", "韩语", "korean" -> "ko"
        else -> value
    }
}

fun languageLabel(code: String): String =
    TRANSLATE_LANGUAGES.firstOrNull { it.first == code }?.second ?: code

private val credentialRefPattern = Regex("""\$\$[A-Za-z0-9_.-]+""")

internal fun validateSmallToolCredentialRef(ref: String, label: String): String {
    val trimmed = ref.trim()
    if (trimmed.isEmpty()) return ""
    require(credentialRefPattern.matches(trimmed)) {
        "$label 密钥只能填凭证库引用（\$\$凭证名），禁止填明文密钥"
    }
    return trimmed
}

internal fun validateSmallToolBaseUrl(baseUrl: String, label: String): String {
    val url = baseUrl.trim().trimEnd('/')
    require(url.isNotBlank()) { "$label 服务地址不能为空" }
    val uri = runCatching { URI(url) }.getOrNull()
        ?: throw IllegalArgumentException("$label 服务地址格式不正确: $baseUrl")
    val host = uri.host?.lowercase()
        ?: throw IllegalArgumentException("$label 服务地址缺少主机名: $baseUrl")
    require(uri.userInfo == null) { "$label 服务地址不得内嵌账号密码: $baseUrl" }
    val isLocal = host == "localhost" || host == "127.0.0.1" || host == "::1"
    require(uri.scheme == "https" || (uri.scheme == "http" && isLocal)) {
        "$label 服务地址必须使用 https（本地 localhost 可用 http），避免密钥明文出网: $baseUrl"
    }
    return url
}

@Serializable
data class TranslateConfig(
    /** provider 走已配提供商 / custom 自定义服务。 */
    val mode: String = "provider",
    val baseUrl: String = "",
    val model: String = "",
    val credentialRef: String = "",
    /** 默认目标语言代码。 */
    val targetLanguage: String = "zh",
) {
    fun validated(): TranslateConfig {
        val m = mode.trim().lowercase()
        require(m in setOf("provider", "custom")) { "未知翻译模式: $mode（可选 provider/custom）" }
        return copy(
            mode = m,
            baseUrl = if (m == "custom") validateSmallToolBaseUrl(baseUrl, "翻译") else baseUrl.trim().trimEnd('/'),
            model = model.trim(),
            credentialRef = validateSmallToolCredentialRef(credentialRef, "翻译"),
            targetLanguage = normalizeLanguage(targetLanguage),
        )
    }
}

@Serializable
data class OcrConfig(
    /** auto 本地优先无则云端 / cloud 只云端 / local 只本地 tesseract。 */
    val mode: String = "auto",
    /** 云端形态：provider 走已配视觉模型 / custom 自定义服务。 */
    val cloudMode: String = "provider",
    val baseUrl: String = "",
    val model: String = "",
    val credentialRef: String = "",
    /** tesseract 可执行文件路径，空为 PATH 探测。 */
    val tesseractPath: String = "",
    /** tesseract 语言包，如 chi_sim+eng。 */
    val tesseractLanguages: String = "chi_sim+eng",
) {
    fun validated(): OcrConfig {
        val m = mode.trim().lowercase()
        require(m in setOf("auto", "cloud", "local")) { "未知 OCR 模式: $mode（可选 auto/cloud/local）" }
        val cm = cloudMode.trim().lowercase()
        require(cm in setOf("provider", "custom")) { "未知 OCR 云端模式: $cloudMode（可选 provider/custom）" }
        require(tesseractLanguages.trim().matches(Regex("[A-Za-z0-9_+.-]+"))) {
            "tesseract 语言包格式不正确: $tesseractLanguages"
        }
        return copy(
            mode = m,
            cloudMode = cm,
            baseUrl = if (cm == "custom") validateSmallToolBaseUrl(baseUrl, "OCR")
            else baseUrl.trim().trimEnd('/'),
            model = model.trim(),
            credentialRef = validateSmallToolCredentialRef(credentialRef, "OCR"),
            tesseractPath = tesseractPath.trim(),
            tesseractLanguages = tesseractLanguages.trim().ifBlank { "eng" },
        )
    }
}

@Serializable
data class SmallToolsSettings(
    val translate: TranslateConfig = TranslateConfig(),
    val ocr: OcrConfig = OcrConfig(),
) {
    fun validated(): SmallToolsSettings =
        copy(translate = translate.validated(), ocr = ocr.validated())
}

/** 配置读写：工作区 `.yao/small-tools.json`，损坏备份+提示回退默认。 */
class SmallToolsStore(private val file: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    @Synchronized
    fun load(): SmallToolsSettings {
        if (!Files.exists(file)) return SmallToolsSettings()
        return runCatching {
            json.decodeFromString<SmallToolsSettings>(Files.readString(file)).validated()
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, LABEL, cause = error)
            SmallToolsSettings()
        }
    }

    @Synchronized
    fun save(settings: SmallToolsSettings) {
        val valid = settings.validated()
        load()
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".small-tools.json.tmp")
        Files.writeString(tmp, json.encodeToString(SmallToolsSettings.serializer(), valid))
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val LABEL = "翻译/OCR 配置"
    }
}

/** 一次小工具 HTTP 请求描述：不含密钥值，可安全打印与断言。 */
data class SmallToolHttpRequest(
    val url: String,
    val bodyJson: String,
)

/** 翻译系统提示：只输出译文，保留格式/占位符/代码不译。 */
fun translateSystemPrompt(targetLanguage: String, sourceLanguage: String = ""): String {
    val target = languageLabel(normalizeLanguage(targetLanguage))
    val source = sourceLanguage.trim().takeIf { it.isNotEmpty() }
        ?.let { "源语言为 ${languageLabel(normalizeLanguage(it))}。" } ?: "自动识别源语言。"
    return "你是专业翻译。$source 把用户文本翻译成$target。" +
        "只输出译文，不要解释、不要加引号；保留原文的段落、列表、Markdown 结构、" +
        "占位符（如 %1\$s、{name}）与代码片段不译；专有名词无通行译名时保留原文。"
}

/** 纯函数：构造 OpenAI 兼容翻译请求（chat completions）。 */
fun buildTranslateRequest(
    baseUrl: String,
    model: String,
    text: String,
    targetLanguage: String,
    sourceLanguage: String = "",
): SmallToolHttpRequest {
    require(text.isNotBlank()) { "待翻译文本不能为空" }
    require(text.length <= MAX_TRANSLATE_CHARS) {
        "待翻译文本超过 $MAX_TRANSLATE_CHARS 字，请分段翻译"
    }
    require(model.isNotBlank()) { "翻译模型名不能为空" }
    val body = buildJsonObject {
        put("model", model.trim())
        put("temperature", 0.2)
        put("messages", buildJsonArray {
            add(buildJsonObject {
                put("role", "system")
                put("content", translateSystemPrompt(targetLanguage, sourceLanguage))
            })
            add(buildJsonObject {
                put("role", "user")
                put("content", text)
            })
        })
    }
    return SmallToolHttpRequest(
        url = "${baseUrl.trim().trimEnd('/')}/chat/completions",
        bodyJson = body.toString(),
    )
}

/** 纯函数：构造 OpenAI 兼容视觉 OCR 请求（图片 data URL + 提取文字指令）。 */
fun buildOcrRequest(
    baseUrl: String,
    model: String,
    imageBytes: ByteArray,
    mimeType: String,
    languageHint: String = "",
): SmallToolHttpRequest {
    require(imageBytes.isNotEmpty()) { "图片内容为空" }
    require(imageBytes.size <= MAX_OCR_IMAGE_BYTES) {
        "图片超过 ${MAX_OCR_IMAGE_BYTES / 1024 / 1024}MB，请压缩后重试"
    }
    require(model.isNotBlank()) { "OCR 模型名不能为空" }
    val mime = mimeType.trim().lowercase().ifBlank { "image/png" }
    require(mime in OCR_MIME_TYPES) { "不支持的图片类型: $mimeType（可选 ${OCR_MIME_TYPES.joinToString()}）" }
    val dataUrl = "data:$mime;base64," + Base64.getEncoder().encodeToString(imageBytes)
    val hint = languageHint.trim().takeIf { it.isNotEmpty() }
        ?.let { "图片主要语言为 ${languageLabel(normalizeLanguage(it))}。" } ?: ""
    val body = buildJsonObject {
        put("model", model.trim())
        put("temperature", 0)
        put("messages", buildJsonArray {
            add(buildJsonObject {
                put("role", "user")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put(
                            "text",
                            "提取图片中的全部文字。$hint 只输出文字内容，保留换行与段落顺序，" +
                                "不要解释、不要描述图片；无文字时输出空。",
                        )
                    })
                    add(buildJsonObject {
                        put("type", "image_url")
                        put("image_url", buildJsonObject { put("url", dataUrl) })
                    })
                })
            })
        })
    }
    return SmallToolHttpRequest(
        url = "${baseUrl.trim().trimEnd('/')}/chat/completions",
        bodyJson = body.toString(),
    )
}

const val MAX_TRANSLATE_CHARS = 20_000
const val MAX_OCR_IMAGE_BYTES = 10 * 1024 * 1024
val OCR_MIME_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif", "image/bmp")

/** 按扩展名判定图片 MIME，未知返回空串由调用方显式报错。 */
fun ocrMimeType(fileName: String): String = when (
    fileName.substringAfterLast('.', "").lowercase()
) {
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    "bmp" -> "image/bmp"
    else -> ""
}

/**
 * 解析 chat completions 响应文本：choices[0].message.content（字符串或
 * 分段数组）；也认顶层 text / result 字段（部分自定义服务形态）。
 * 解析不到显式报错并带响应摘要，不静默返回空。
 */
fun parseChatTextResponse(body: String): String {
    val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrElse {
        throw IllegalStateException("服务响应不是 JSON: ${body.take(200)}")
    }
    root["error"]?.let { error ->
        val message = (error as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
            ?: error.toString()
        throw IllegalStateException("服务返回错误: ${message.take(300)}")
    }
    val content = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
        ?.get("message")?.jsonObject?.get("content")
    val text = when {
        content == null -> root["text"]?.jsonPrimitive?.contentOrNull
            ?: root["result"]?.jsonPrimitive?.contentOrNull
        content is kotlinx.serialization.json.JsonPrimitive -> content.contentOrNull
        else -> runCatching {
            content.jsonArray.joinToString("") { part ->
                part.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }
        }.getOrNull()
    }
    return text?.trim()?.takeIf { it.isNotEmpty() }
        ?: throw IllegalStateException("服务响应无文本结果: ${body.take(200)}")
}

enum class OcrRoute { LOCAL, CLOUD }

data class OcrRouteDecision(val route: OcrRoute, val reason: String)

/**
 * OCR 路线判定（纯函数）：local 只本地（无 tesseract 显式报错）、
 * cloud 只云端、auto 本地探测到优先本地、否则云端并在 reason 明示。
 */
fun decideOcrRoute(mode: String, tesseractAvailable: Boolean): OcrRouteDecision =
    when (mode.trim().lowercase()) {
        "local" -> {
            require(tesseractAvailable) {
                "本地 OCR 不可用：未探测到 tesseract，请安装 tesseract 或在设置里填路径，" +
                    "或把 OCR 模式改 auto/cloud 走云端"
            }
            OcrRouteDecision(OcrRoute.LOCAL, "模式 local，使用本地 tesseract")
        }
        "cloud" -> OcrRouteDecision(OcrRoute.CLOUD, "模式 cloud，使用云端识别")
        else -> if (tesseractAvailable) {
            OcrRouteDecision(OcrRoute.LOCAL, "模式 auto，探测到本地 tesseract，优先本地")
        } else {
            OcrRouteDecision(
                OcrRoute.CLOUD,
                "模式 auto，未探测到本地 tesseract，走云端识别（装 tesseract 后可本地识别）",
            )
        }
    }

/** 探测 tesseract：配置路径优先，其次 PATH；返回可执行文件或 null。 */
fun probeTesseract(configuredPath: String): File? {
    val configured = configuredPath.trim()
    if (configured.isNotEmpty()) {
        val file = File(configured)
        return if (file.isFile) file else null
    }
    val pathEnv = System.getenv("PATH").orEmpty()
    val names = if (System.getProperty("os.name").orEmpty().contains("win", ignoreCase = true)) {
        listOf("tesseract.exe", "tesseract")
    } else {
        listOf("tesseract")
    }
    for (dir in pathEnv.split(File.pathSeparator)) {
        if (dir.isBlank()) continue
        for (name in names) {
            val candidate = File(dir, name)
            if (candidate.isFile && candidate.canExecute()) return candidate
        }
    }
    return null
}

/** 本地 tesseract 识别：stdout 输出文本；失败显式报错带 stderr 摘要。 */
fun runTesseract(executable: File, imageFile: File, languages: String): String {
    val process = ProcessBuilder(
        executable.absolutePath, imageFile.absolutePath, "stdout",
        "-l", languages.ifBlank { "eng" },
    ).redirectErrorStream(false).start()
    val stdout = process.inputStream.readBytes().toString(Charsets.UTF_8)
    val stderr = process.errorStream.readBytes().toString(Charsets.UTF_8)
    val finished = process.waitFor(120, TimeUnit.SECONDS)
    if (!finished) {
        process.destroyForcibly()
        throw IllegalStateException("tesseract 识别超时（120 秒）")
    }
    if (process.exitValue() != 0) {
        throw IllegalStateException(
            "tesseract 识别失败（exit ${process.exitValue()}）: ${stderr.take(300)}" +
                "（语言包 $languages 未装时改设置里的语言包）",
        )
    }
    return stdout.trim()
}

/** 发送小工具请求并解析文本；密钥只在请求头注入，不进错误消息。 */
class SmallToolClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build(),
) {
    suspend fun execute(request: SmallToolHttpRequest, apiKey: String?): String =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(request.url)
                .post(request.bodyJson.toRequestBody("application/json".toMediaType()))
            if (!apiKey.isNullOrBlank()) {
                builder.header("Authorization", "Bearer $apiKey")
            }
            http.newCall(builder.build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException(
                        "服务请求失败 HTTP ${response.code}: ${body.take(300)}",
                    )
                }
                parseChatTextResponse(body)
            }
        }
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun schema(props: Map<String, JsonObject>, required: List<String>): InputSchema.Obj =
    InputSchema.Obj(
        properties = JsonObject(props),
        required = required,
    )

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

/**
 * 翻译 / OCR 工具集。审批口径：translate 文本出网走会话级；
 * ocr 读本地图片并可能出网，走会话级。执行器由装配层注入
 * （已配提供商/自定义/本地路线在服务层解析），工具层只管入参校验。
 */
fun createSmallTools(
    translate: suspend (text: String, target: String, source: String) -> String,
    ocr: suspend (path: String, languageHint: String) -> Pair<String, String>,
): List<Tool> = listOf(
    Tool(
        name = "translate",
        description = "翻译文本（走已配提供商或自定义翻译服务）。" +
            "target 填语言代码或名称（如 en/English/日语），空用设置默认目标语言。会话级审批。",
        parameters = {
            schema(
                mapOf(
                    "text" to stringProp("待翻译文本（整段或划词）"),
                    "target" to stringProp("目标语言代码或名称，空用默认"),
                    "source" to stringProp("源语言代码或名称，空自动识别"),
                ),
                listOf("text"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input as? JsonObject ?: JsonObject(emptyMap())
                val text = obj.str("text").orEmpty()
                require(text.isNotBlank()) { "待翻译文本不能为空" }
                val target = normalizeLanguage(obj.str("target").orEmpty())
                val source = obj.str("source").orEmpty()
                val result = translate(text, target, source)
                textResult(buildJsonObject {
                    put("translated", result)
                    put("targetLanguage", target)
                    if (source.isNotBlank()) put("sourceLanguage", normalizeLanguage(source))
                })
            }
        },
    ),
    Tool(
        name = "ocr",
        description = "识别图片中的文字（本地 tesseract 探测到优先，或云端视觉模型/自定义服务）。" +
            "path 为本地图片绝对路径（png/jpg/webp/gif/bmp）。会话级审批。",
        parameters = {
            schema(
                mapOf(
                    "path" to stringProp("本地图片绝对路径"),
                    "language" to stringProp("图片主要语言提示，空自动判断"),
                ),
                listOf("path"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input as? JsonObject ?: JsonObject(emptyMap())
                val path = obj.str("path").orEmpty().trim()
                require(path.isNotEmpty()) { "图片路径不能为空" }
                val (text, route) = ocr(path, obj.str("language").orEmpty())
                textResult(buildJsonObject {
                    put("text", text)
                    put("route", route)
                    put("path", path)
                })
            }
        },
    ),
)
