package speech

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * ASR 转写客户端。请求构造是纯函数，描述里不含密钥值；
 * 密钥只在 [AsrClient.transcribeFile] 发请求时注入，不落盘、不进错误消息。
 *
 * 已接通形态（全部 8 家）：
 * - openai / groq：OpenAI 兼容 `POST {base}/audio/transcriptions` multipart。
 * - deepseek：`POST {base}/v1/tools/asr` multipart（仅 WAV / Ogg，上限 8MiB）。
 * - mimo：`POST {base}/chat/completions`，音频 base64 内嵌
 *   `messages[].content[].input_audio.data`（仅 WAV / MP3，上限约 7.5MiB），
 *   `api-key` 头，文本在 `choices[0].message.content`。
 * - step：`POST {base}/v1/audio/asr/sse`，PCM base64 + SSE 响应
 *   （transcript.text.delta / done / error）；输入须 WAV，内部抽 PCM。
 * - openai_realtime / dashscope：WebSocket 实时协议，WAV 抽 PCM 分片
 *   `input_audio_buffer.append` 推送，收集 completed 转写。
 * - volcengine：WebSocket 二进制帧协议（gzip JSON 首帧 + PCM 音频帧），
 *   WAV 抽 PCM 推送，取全量结果 `result.text`。
 *
 * 格式 / 大小不合某家要求时在发请求前显式报错，不静默转码丢弃或假装成功；
 * 需要 PCM 的家只接受 WAV 输入（桌面录音产物即 WAV），其余格式请先转换
 * 或改选支持文件直传的 provider。
 */

/** 转写文件大小上限（与兼容端点常见的 25MB 限制对齐），超限在发请求前拒绝。 */
const val MAX_ASR_FILE_BYTES: Long = 25L * 1024 * 1024

/** deepseek 单次上传上限（服务端 8MiB / 120 秒）。 */
const val MAX_DEEPSEEK_ASR_BYTES: Long = 8L * 1024 * 1024

/** mimo 单次请求音频上限（约 7.5MiB，base64 后还会膨胀）。 */
const val MAX_MIMO_ASR_BYTES: Long = 7L * 1024 * 1024 + 512L * 1024

/** 各 provider 的传输形态。 */
enum class AsrTransport {
    /** multipart 文件上传（openai / groq / deepseek）。 */
    MULTIPART,

    /** HTTP JSON 请求体（mimo / step）。 */
    JSON,

    /** WebSocket 实时协议文件转写（openai_realtime / dashscope / volcengine）。 */
    WEBSOCKET,
}

fun asrTransport(provider: String): AsrTransport = when (provider.trim().lowercase()) {
    "openai", "groq", "deepseek", "custom" -> AsrTransport.MULTIPART
    "mimo", "step" -> AsrTransport.JSON
    "openai_realtime", "dashscope", "volcengine" -> AsrTransport.WEBSOCKET
    else -> throw IllegalArgumentException(
        "未知 ASR provider: $provider（可选: ${ASR_PROVIDERS.joinToString()}）"
    )
}

/**
 * 一次 ASR multipart 请求的描述：表单字段与文件字段名分开给出，
 * 文件内容由发送方按 [fileField] 附上；[headers] 不含密钥。
 */
data class AsrHttpRequest(
    val url: String,
    val headers: Map<String, String>,
    /** 非文件表单字段（model / language / response_format）。 */
    val formFields: Map<String, String>,
    val fileField: String = "file",
    val fileName: String,
    val authHeader: String = "Authorization",
    val authPrefix: String = "Bearer ",
)

/**
 * 纯函数：构造 multipart 形态（openai / groq / deepseek）的请求描述。
 * JSON / WebSocket 形态的 provider 在此显式报错并指引对应构造入口，
 * 不返回一个看似可用实则发不出去的描述。
 */
fun buildAsrRequest(config: AsrConfig, fileName: String): AsrHttpRequest {
    val cfg = config.validated()
    require(fileName.isNotBlank()) { "转写文件名不能为空" }
    return when (cfg.provider) {
        "openai", "groq", "custom" -> AsrHttpRequest(
            url = "${cfg.baseUrl}/audio/transcriptions",
            headers = emptyMap(),
            formFields = buildMap {
                put("model", cfg.model)
                if (cfg.language.isNotBlank()) put("language", cfg.language)
                put("response_format", "json")
            },
            fileName = fileName,
        )
        "deepseek" -> AsrHttpRequest(
            url = joinSpeechUrl(cfg.baseUrl, "/v1/tools/asr"),
            headers = emptyMap(),
            // 该端点无模型 / 语言参数，语种自动识别。
            formFields = emptyMap(),
            fileName = fileName,
        )
        "mimo", "step" -> throw UnsupportedOperationException(
            "ASR provider '${cfg.provider}' 是 HTTP JSON 形态，不走 multipart 请求构造；" +
                "请用 buildAsrJsonRequest 或直接 AsrClient.transcribeFile"
        )
        "openai_realtime", "dashscope", "volcengine" -> throw UnsupportedOperationException(
            "ASR provider '${cfg.provider}' 是 WebSocket 实时形态，不走 multipart 请求构造；" +
                "请用 buildAsrWsRequest 或直接 AsrClient.transcribeFile"
        )
        else -> throw UnsupportedOperationException(
            "ASR provider '${cfg.provider}' 未接通" +
                "（已接通: ${SUPPORTED_ASR_PROVIDERS.joinToString()}），请改选已接通的 provider"
        )
    }
}

/** 纯函数重载：从文件路径取文件名构造请求描述，不读文件内容。 */
fun buildAsrRequest(config: AsrConfig, file: Path): AsrHttpRequest =
    buildAsrRequest(config, file.fileName?.toString().orEmpty())

/**
 * 纯函数：构造 JSON 形态（mimo / step）的请求描述，音频字节 base64 内嵌请求体。
 * step 需要裸 PCM：传入的必须是 WAV 字节，内部抽 PCM 并重采样到 16kHz 单声道；
 * mimo 接受 WAV / MP3 原文件字节。格式不合时显式抛 [IllegalArgumentException]。
 * 返回描述不含密钥值，可安全打印与断言。
 */
fun buildAsrJsonRequest(
    config: AsrConfig,
    audioBytes: ByteArray,
    fileName: String,
): SpeechHttpRequest {
    val cfg = config.validated()
    require(audioBytes.isNotEmpty()) { "转写音频为空" }
    require(fileName.isNotBlank()) { "转写文件名不能为空" }
    return when (cfg.provider) {
        "mimo" -> {
            val ext = fileExtension(fileName)
            require(ext == "wav" || ext == "mp3") {
                "MiMo ASR 只接受 WAV / MP3 文件，实际为 .$ext，请先转换或改选其他 provider"
            }
            val mime = if (ext == "wav") "audio/wav" else "audio/mpeg"
            val encoded = Base64.getEncoder().encodeToString(audioBytes)
            SpeechHttpRequest(
                url = joinSpeechUrl(cfg.baseUrl, "/v1/chat/completions"),
                headers = mapOf("Content-Type" to "application/json"),
                bodyJson = buildJsonObject {
                    put("model", cfg.model)
                    put("messages", buildJsonArray {
                        add(buildJsonObject {
                            put("role", "user")
                            put("content", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "input_audio")
                                    put("input_audio", buildJsonObject {
                                        put("data", "data:$mime;base64,$encoded")
                                    })
                                })
                            })
                        })
                    })
                    if (cfg.language.isNotBlank()) {
                        put("asr_options", buildJsonObject {
                            put("language", cfg.language)
                        })
                    }
                }.toString(),
                authHeader = "api-key",
            )
        }
        "step" -> {
            require(fileExtension(fileName) == "wav") {
                "Step ASR 需要裸 PCM 输入，只接受 WAV 文件（内部抽 PCM），" +
                    "实际为 ${fileName}，请先转换或改选其他 provider"
            }
            val pcm = extractWavPcm16Mono(audioBytes, fileName)
            val pcm16k = resamplePcm16Mono(pcm.pcm, pcm.sampleRate, 16000)
            SpeechHttpRequest(
                url = joinSpeechUrl(cfg.baseUrl, "/v1/audio/asr/sse"),
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "text/event-stream",
                ),
                bodyJson = buildJsonObject {
                    put("audio", buildJsonObject {
                        put("data", Base64.getEncoder().encodeToString(pcm16k))
                        put("input", buildJsonObject {
                            put("transcription", buildJsonObject {
                                put("model", cfg.model)
                                put("enable_itn", true)
                                put("enable_timestamp", false)
                                if (cfg.language.isNotBlank()) {
                                    put("language", cfg.language)
                                }
                            })
                            put("format", buildJsonObject {
                                put("type", "pcm")
                                put("codec", "pcm_s16le")
                                put("rate", 16000)
                                put("bits", 16)
                                put("channel", 1)
                            })
                        })
                    })
                }.toString(),
                authHeader = "Authorization",
                authPrefix = "Bearer ",
            )
        }
        else -> throw UnsupportedOperationException(
            "ASR provider '${cfg.provider}' 不是 HTTP JSON 形态；" +
                "multipart 家用 buildAsrRequest，WebSocket 家用 buildAsrWsRequest，" +
                "或直接 AsrClient.transcribeFile"
        )
    }
}

/**
 * 一次 ASR WebSocket 会话的描述。[headers] 只含非敏感头，鉴权头名与前缀
 * 单独给出；[sessionUpdateJson] 为建连后首发的会话配置事件
 * （volcengine 走二进制首帧，为 null）；[sampleRate] 为推送 PCM 的采样率。
 */
data class AsrWsRequest(
    val url: String,
    val headers: Map<String, String>,
    val authHeader: String,
    val authPrefix: String = "",
    val sessionUpdateJson: String?,
    val sampleRate: Int,
)

/**
 * 纯函数：构造 WebSocket 形态（openai_realtime / dashscope / volcengine）
 * 的会话描述。地址由 baseUrl 的 https 地址推导为 wss；用户也可直接在
 * baseUrl 填 wss 地址（配置校验只放行 https / 本地 http，故 wss 须经
 * https 形式填写后在此转换）。描述不含密钥值。
 */
fun buildAsrWsRequest(config: AsrConfig): AsrWsRequest {
    val cfg = config.validated()
    return when (cfg.provider) {
        "openai_realtime" -> AsrWsRequest(
            url = wsUrl(cfg.baseUrl, "/realtime?intent=transcription"),
            headers = emptyMap(),
            authHeader = "Authorization",
            authPrefix = "Bearer ",
            sessionUpdateJson = buildJsonObject {
                put("type", "session.update")
                put("session", buildJsonObject {
                    put("type", "transcription")
                    put("audio", buildJsonObject {
                        put("input", buildJsonObject {
                            put("format", buildJsonObject {
                                put("type", "audio/pcm")
                                put("rate", 24000)
                            })
                            put("transcription", buildJsonObject {
                                put("model", cfg.model)
                                if (cfg.language.isNotBlank()) {
                                    put("language", cfg.language)
                                }
                            })
                            put("noise_reduction", buildJsonObject {
                                put("type", "near_field")
                            })
                            put("turn_detection", buildJsonObject {
                                put("type", "server_vad")
                                put("threshold", 0.5)
                                put("prefix_padding_ms", 300)
                                put("silence_duration_ms", 500)
                            })
                        })
                    })
                })
            }.toString(),
            sampleRate = 24000,
        )
        "dashscope" -> AsrWsRequest(
            url = wsUrl(cfg.baseUrl, "/api-ws/v1/realtime") +
                "?model=" + java.net.URLEncoder.encode(cfg.model, Charsets.UTF_8),
            headers = emptyMap(),
            authHeader = "Authorization",
            authPrefix = "Bearer ",
            sessionUpdateJson = buildJsonObject {
                put("event_id", "evt_session_update")
                put("type", "session.update")
                put("session", buildJsonObject {
                    put("input_audio_format", "pcm")
                    put("sample_rate", 16000)
                    put("input_audio_transcription", buildJsonObject {
                        if (cfg.language.isNotBlank()) put("language", cfg.language)
                    })
                    put("turn_detection", buildJsonObject {
                        put("type", "server_vad")
                        put("threshold", 0.0)
                        put("silence_duration_ms", 400)
                    })
                })
            }.toString(),
            sampleRate = 16000,
        )
        "volcengine" -> AsrWsRequest(
            url = wsUrl(cfg.baseUrl, "/api/v3/sauc/bigmodel_async"),
            headers = mapOf(
                "X-Api-Resource-Id" to cfg.model,
                "X-Api-Request-Id" to UUID.randomUUID().toString(),
            ),
            authHeader = "X-Api-Key",
            sessionUpdateJson = null,
            sampleRate = 16000,
        )
        else -> throw UnsupportedOperationException(
            "ASR provider '${cfg.provider}' 不是 WebSocket 形态；" +
                "multipart 家用 buildAsrRequest，JSON 家用 buildAsrJsonRequest，" +
                "或直接 AsrClient.transcribeFile"
        )
    }
}

/** https 地址转 wss 并拼路径；base 已带该路径时不重复拼。 */
internal fun wsUrl(baseUrl: String, path: String): String {
    val base = baseUrl.trimEnd('/')
    val wsBase = when {
        base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
        base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
        else -> base
    }
    val pathOnly = path.substringBefore('?')
    return if (wsBase.endsWith(pathOnly)) {
        wsBase + path.removePrefix(pathOnly)
    } else {
        wsBase + path
    }
}

private fun fileExtension(fileName: String): String =
    fileName.substringAfterLast('.', "").lowercase()

class AsrClient(
    private val http: OkHttpClient = defaultSpeechHttpClient(),
) {
    /**
     * 转写一个音频文件，返回识别文本（可能为空串，表示未识别出内容）。
     * 文件不存在、为空、超过上限或格式不合该 provider 要求时，
     * 在发请求前显式抛 [IllegalArgumentException]；接口失败抛 [IOException]，
     * 消息含状态码与截断后的响应摘要（已抹除密钥）。
     * [apiKey] 为调用方经凭证授权门解析出的明文，只用于本次请求头。
     */
    suspend fun transcribeFile(config: AsrConfig, file: Path, apiKey: String): String {
        val cfg = config.validated()
        require(apiKey.isNotBlank()) {
            "ASR 密钥为空：请先在凭证库配置 ${cfg.credentialRef.ifBlank { "对应凭证" }} 并授权"
        }
        require(Files.isRegularFile(file)) { "转写文件不存在或不是普通文件: $file" }
        val size = Files.size(file)
        require(size > 0) { "转写文件为空: $file" }
        require(size <= MAX_ASR_FILE_BYTES) {
            "转写文件过大: ${size / (1024 * 1024)}MB，超过上限 " +
                "${MAX_ASR_FILE_BYTES / (1024 * 1024)}MB，请切分后重试"
        }
        val fileName = file.fileName?.toString().orEmpty()
        return when (asrTransport(cfg.provider)) {
            AsrTransport.MULTIPART -> transcribeMultipart(cfg, file, fileName, size, apiKey)
            AsrTransport.JSON -> transcribeJson(cfg, file, fileName, size, apiKey)
            AsrTransport.WEBSOCKET -> transcribeWebSocket(cfg, file, fileName, apiKey)
        }
    }

    private suspend fun transcribeMultipart(
        cfg: AsrConfig,
        file: Path,
        fileName: String,
        size: Long,
        apiKey: String,
    ): String {
        val spec = buildAsrRequest(cfg, fileName)
        if (cfg.provider == "deepseek") {
            require(size <= MAX_DEEPSEEK_ASR_BYTES) {
                "DeepSeek ASR 单次上限 ${MAX_DEEPSEEK_ASR_BYTES / (1024 * 1024)}MiB / 120 秒，" +
                    "实际 ${size / (1024 * 1024)}MB，请切分后重试"
            }
            require(fileExtension(fileName) in setOf("wav", "ogg")) {
                "DeepSeek ASR 只接受 WAV / Ogg Opus 文件，实际为 $fileName，" +
                    "请先转换或改选其他 provider"
            }
        }
        val mediaType = asrMediaType(spec.fileName)
            ?: throw IllegalArgumentException(
                "不支持的音频格式: ${spec.fileName}" +
                    "（支持: ${ASR_FILE_EXTENSIONS.joinToString()}）"
            )
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .apply { spec.formFields.forEach { (name, value) -> addFormDataPart(name, value) } }
            .addFormDataPart(spec.fileField, spec.fileName, file.toFile().asRequestBody(mediaType))
            .build()
        val request = Request.Builder()
            .url(spec.url)
            .apply { spec.headers.forEach { (name, value) -> header(name, value) } }
            .header(spec.authHeader, spec.authPrefix + apiKey)
            .post(multipart)
            .build()
        val body = executeForBytes(request, cfg.provider, apiKey)
        return parseAsrTextField(body, cfg.provider, apiKey)
    }

    private suspend fun transcribeJson(
        cfg: AsrConfig,
        file: Path,
        fileName: String,
        size: Long,
        apiKey: String,
    ): String {
        if (cfg.provider == "mimo") {
            require(size <= MAX_MIMO_ASR_BYTES) {
                "MiMo ASR 单次上限约 7.5MiB，实际 ${size / (1024 * 1024)}MB，请切分后重试"
            }
        }
        val audioBytes = withContext(Dispatchers.IO) { Files.readAllBytes(file) }
        val spec = buildAsrJsonRequest(cfg, audioBytes, fileName)
        val request = Request.Builder()
            .url(spec.url)
            .apply { spec.headers.forEach { (name, value) -> header(name, value) } }
            .header(spec.authHeader, spec.authPrefix + apiKey)
            .post(spec.bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = executeForBytes(request, cfg.provider, apiKey)
        return when (cfg.provider) {
            "mimo" -> parseMimoAsrText(body, apiKey)
            "step" -> parseStepAsrSse(body, apiKey)
            else -> throw UnsupportedOperationException(
                "ASR provider '${cfg.provider}' 不是 HTTP JSON 形态"
            )
        }
    }

    private suspend fun transcribeWebSocket(
        cfg: AsrConfig,
        file: Path,
        fileName: String,
        apiKey: String,
    ): String {
        require(fileExtension(fileName) == "wav") {
            "ASR provider '${cfg.provider}' 为实时流式协议，需要裸 PCM 输入，" +
                "只接受 WAV 文件（内部抽 PCM），实际为 $fileName，" +
                "请先转换或改选支持文件直传的 provider"
        }
        val audioBytes = withContext(Dispatchers.IO) { Files.readAllBytes(file) }
        val spec = buildAsrWsRequest(cfg)
        val extracted = extractWavPcm16Mono(audioBytes, fileName)
        val pcm = resamplePcm16Mono(extracted.pcm, extracted.sampleRate, spec.sampleRate)
        return withContext(Dispatchers.IO) {
            RealtimeAsrSession(http, cfg, spec, apiKey).run(pcm)
        }
    }

    private suspend fun executeForBytes(
        request: Request,
        provider: String,
        apiKey: String,
    ): ByteArray = withContext(Dispatchers.IO) {
        http.newCall(request).execute().use { response ->
            val bytes = readBoundedBytes(response, MAX_SPEECH_RESPONSE_BYTES)
            if (!response.isSuccessful) {
                throw IOException(
                    "ASR 请求失败（$provider）HTTP ${response.code}: " +
                        errorSnippet(bytes, apiKey)
                )
            }
            bytes
        }
    }
}

/** 便捷入口：用默认 HTTP 客户端转写，语义同 [AsrClient.transcribeFile]。 */
suspend fun transcribeFile(config: AsrConfig, file: Path, apiKey: String): String =
    AsrClient().transcribeFile(config, file, apiKey)

/** multipart 转写端点接受的音频扩展名。 */
val ASR_FILE_EXTENSIONS: List<String> = listOf(
    "wav", "mp3", "m4a", "ogg", "flac", "webm", "mp4", "mpeg", "mpga",
)

private fun asrMediaType(fileName: String) =
    when (fileExtension(fileName)) {
        "wav" -> "audio/wav".toMediaType()
        "mp3", "mpeg", "mpga" -> "audio/mpeg".toMediaType()
        "m4a" -> "audio/mp4".toMediaType()
        "ogg" -> "audio/ogg".toMediaType()
        "flac" -> "audio/flac".toMediaType()
        "webm" -> "audio/webm".toMediaType()
        "mp4" -> "video/mp4".toMediaType()
        else -> null
    }

/** multipart 家响应：解析 `text` 字段，缺失显式报错。 */
internal fun parseAsrTextField(body: ByteArray, provider: String, apiKey: String): String {
    val root = runCatching {
        speechJson.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
    }.getOrElse {
        throw IOException("ASR 响应不是合法 JSON（$provider）: ${errorSnippet(body, apiKey)}")
    }
    return root.stringField("text")
        ?: throw IOException("ASR 响应缺少 text 字段（$provider）: ${errorSnippet(body, apiKey)}")
}

/** mimo 响应：文本在 choices[0].message.content，缺失或含 error 时显式报错。 */
internal fun parseMimoAsrText(body: ByteArray, apiKey: String): String {
    val root = runCatching {
        speechJson.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
    }.getOrElse {
        throw IOException("MiMo ASR 响应不是合法 JSON: ${errorSnippet(body, apiKey)}")
    }
    root["error"]?.jsonObject?.let { error ->
        val message = error.stringField("message").orEmpty()
        throw IOException("MiMo ASR 失败: ${errorSnippet(message.toByteArray(), apiKey)}")
    }
    val content = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
        ?.get("message")?.jsonObject
        ?.stringField("content")
        ?: throw IOException("MiMo ASR 响应缺少识别文本: ${errorSnippet(body, apiKey)}")
    return content.trim()
}

/**
 * step SSE 响应：delta 增量拼接，done 事件的全文优先，error 事件显式报错。
 * 事件类型可来自 SSE `event:` 行或载荷 `type` 字段。
 */
internal fun parseStepAsrSse(body: ByteArray, apiKey: String): String {
    val transcript = StringBuilder()
    var sawEvent = false
    for ((eventType, payload) in sseEvents(body)) {
        if (payload == "[DONE]") break
        sawEvent = true
        val root = runCatching {
            speechJson.parseToJsonElement(payload).jsonObject
        }.getOrNull()
        val type = eventType?.takeIf { it.isNotBlank() } ?: root?.stringField("type")
        when (type) {
            "transcript.text.delta" -> {
                transcript.append(stepTranscriptText(root, payload))
            }
            "transcript.text.done" -> {
                val finalText = stepTranscriptText(root, "")
                if (finalText.isNotBlank()) {
                    transcript.clear()
                    transcript.append(finalText)
                }
                return transcript.toString().trim()
            }
            "error" -> {
                val message = root?.get("error")?.jsonObject?.stringField("message")
                    ?: root?.stringField("message")
                    ?: payload
                throw IOException(
                    "Step ASR 失败: ${errorSnippet(message.toByteArray(), apiKey)}"
                )
            }
            else -> {
                val text = stepTranscriptText(root, "")
                if (text.isNotBlank()) transcript.append(text)
            }
        }
    }
    if (!sawEvent) {
        throw IOException("Step ASR 响应为空或不是 SSE: ${errorSnippet(body, apiKey)}")
    }
    return transcript.toString().trim()
}

/** 从 step 事件载荷里取文本：直字段优先，其次嵌套对象。 */
private fun stepTranscriptText(root: JsonObject?, fallback: String): String {
    if (root == null) return fallback
    for (key in listOf("delta", "text", "content", "transcript")) {
        val value = root[key] ?: continue
        val nested = runCatching { value.jsonObject }.getOrNull()
        if (nested != null) {
            val text = stepTranscriptText(nested, "")
            if (text.isNotBlank()) return text
        } else {
            val text = runCatching { value.jsonPrimitive.content }.getOrNull()
            if (!text.isNullOrBlank()) return text
        }
    }
    for (key in listOf("data", "result")) {
        val nested = runCatching { root[key]?.jsonObject }.getOrNull() ?: continue
        val text = stepTranscriptText(nested, "")
        if (text.isNotBlank()) return text
    }
    return fallback
}

/** 提取 SSE 全部事件（event 类型可为 null，data 载荷）。 */
internal fun sseEvents(body: ByteArray): List<Pair<String?, String>> {
    val events = mutableListOf<Pair<String?, String>>()
    var eventType: String? = null
    val data = StringBuilder()
    fun flush() {
        if (eventType != null || data.isNotEmpty()) {
            events += eventType to data.toString()
        }
        eventType = null
        data.clear()
    }
    for (line in String(body, Charsets.UTF_8).lines()) {
        when {
            line.isEmpty() -> flush()
            line.startsWith(":") -> Unit
            line.startsWith("event:") ->
                eventType = line.removePrefix("event:").removePrefix(" ").trim()
            line.startsWith("data:") -> {
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.removePrefix("data:").removePrefix(" "))
            }
        }
    }
    flush()
    return events
}

/** WAV 抽取结果：单声道 PCM16 小端字节与采样率。 */
internal data class PcmAudio(val pcm: ByteArray, val sampleRate: Int) {
    override fun equals(other: Any?): Boolean =
        other is PcmAudio && sampleRate == other.sampleRate && pcm.contentEquals(other.pcm)

    override fun hashCode(): Int = 31 * pcm.contentHashCode() + sampleRate
}

/**
 * 从 WAV 字节抽单声道 PCM16：支持 PCM 整数 8/16/24/32 位、多声道下混、
 * WAVE_FORMAT_EXTENSIBLE 的 PCM 子格式。压缩格式、浮点格式、结构损坏
 * 一律显式抛 [IllegalArgumentException] 说明原因，不返回半截音频。
 */
internal fun extractWavPcm16Mono(bytes: ByteArray, fileName: String): PcmAudio {
    fun fail(reason: String): Nothing =
        throw IllegalArgumentException("WAV 解析失败（$fileName）：$reason")
    if (bytes.size < 44) fail("文件过小，不是完整 WAV")
    fun ascii(offset: Int, length: Int): String =
        String(bytes, offset, length, Charsets.US_ASCII)
    fun u16(offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    fun u32(offset: Int): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    if (ascii(0, 4) != "RIFF" || ascii(8, 4) != "WAVE") fail("缺少 RIFF/WAVE 头")

    var audioFormat = -1
    var channels = 0
    var sampleRate = 0
    var bitsPerSample = 0
    var dataOffset = -1
    var dataSize = 0L
    var offset = 12
    while (offset + 8 <= bytes.size) {
        val chunkId = ascii(offset, 4)
        val chunkSize = u32(offset + 4)
        val chunkStart = offset + 8
        if (chunkStart + chunkSize > bytes.size && chunkId != "data") {
            fail("块 $chunkId 长度超出文件")
        }
        when (chunkId) {
            "fmt " -> {
                if (chunkSize < 16) fail("fmt 块过小")
                audioFormat = u16(chunkStart)
                channels = u16(chunkStart + 2)
                sampleRate = u32(chunkStart + 4).toInt()
                bitsPerSample = u16(chunkStart + 14)
                // WAVE_FORMAT_EXTENSIBLE：子格式 GUID 前两字节为实际格式。
                if (audioFormat == 0xFFFE && chunkSize >= 40) {
                    audioFormat = u16(chunkStart + 24)
                }
            }
            "data" -> {
                dataOffset = chunkStart
                dataSize = minOf(chunkSize, (bytes.size - chunkStart).toLong())
            }
        }
        // 块按偶数对齐。
        val advance = 8 + chunkSize + (chunkSize % 2)
        if (advance <= 0 || offset + advance > Int.MAX_VALUE) break
        offset += advance.toInt()
        if (dataOffset >= 0 && audioFormat >= 0) break
    }
    if (audioFormat < 0) fail("缺少 fmt 块")
    if (dataOffset < 0) fail("缺少 data 块")
    if (audioFormat != 1) {
        fail("只支持 PCM 整数 WAV（格式码 $audioFormat），压缩 / 浮点 WAV 请先转换")
    }
    if (channels <= 0 || sampleRate <= 0) fail("声道数 / 采样率不合法")
    if (bitsPerSample !in setOf(8, 16, 24, 32)) {
        fail("只支持 8/16/24/32 位采样，实际 $bitsPerSample 位")
    }
    val bytesPerSample = bitsPerSample / 8
    val frameSize = bytesPerSample * channels
    val frames = (dataSize / frameSize).toInt()
    if (frames <= 0) fail("音频数据为空")
    val out = ByteArray(frames * 2)
    for (frame in 0 until frames) {
        var sum = 0L
        for (channel in 0 until channels) {
            val pos = dataOffset + frame * frameSize + channel * bytesPerSample
            sum += when (bitsPerSample) {
                8 -> ((bytes[pos].toInt() and 0xFF) - 128) shl 8
                16 -> (bytes[pos].toInt() and 0xFF) or (bytes[pos + 1].toInt() shl 8)
                24 -> {
                    val value = (bytes[pos].toInt() and 0xFF) or
                        ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
                        (bytes[pos + 2].toInt() shl 16)
                    value shr 8
                }
                else -> {
                    val value = (bytes[pos].toInt() and 0xFF) or
                        ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
                        ((bytes[pos + 2].toInt() and 0xFF) shl 16) or
                        (bytes[pos + 3].toInt() shl 24)
                    value shr 16
                }
            }
        }
        val mixed = (sum / channels).toInt().coerceIn(-32768, 32767)
        out[frame * 2] = (mixed and 0xFF).toByte()
        out[frame * 2 + 1] = ((mixed shr 8) and 0xFF).toByte()
    }
    return PcmAudio(out, sampleRate)
}

/** 单声道 PCM16 线性重采样；采样率相同直接返回原字节。 */
internal fun resamplePcm16Mono(pcm: ByteArray, fromRate: Int, toRate: Int): ByteArray {
    require(fromRate > 0 && toRate > 0) { "采样率不合法: $fromRate -> $toRate" }
    if (fromRate == toRate) return pcm
    val inFrames = pcm.size / 2
    if (inFrames == 0) return ByteArray(0)
    fun sample(frame: Int): Int {
        val pos = frame.coerceIn(0, inFrames - 1) * 2
        return (pcm[pos].toInt() and 0xFF) or (pcm[pos + 1].toInt() shl 8)
    }
    val outFrames = maxOf(1, (inFrames.toLong() * toRate / fromRate).toInt())
    val out = ByteArray(outFrames * 2)
    for (frame in 0 until outFrames) {
        val sourcePos = frame.toDouble() * fromRate / toRate
        val index = sourcePos.toInt()
        val fraction = sourcePos - index
        val value = (sample(index) * (1 - fraction) + sample(index + 1) * fraction)
            .toInt().coerceIn(-32768, 32767)
        out[frame * 2] = (value and 0xFF).toByte()
        out[frame * 2 + 1] = ((value shr 8) and 0xFF).toByte()
    }
    return out
}

/** volcengine ASR 首帧请求 JSON（gzip 后装帧）。 */
internal fun volcengineAsrRequestJson(language: String): String = buildJsonObject {
    put("user", buildJsonObject { put("uid", "yao") })
    put("audio", buildJsonObject {
        put("format", "pcm")
        put("codec", "raw")
        put("rate", 16000)
        put("bits", 16)
        put("channel", 1)
        if (language.isNotBlank()) put("language", language)
    })
    put("request", buildJsonObject {
        put("model_name", "bigmodel")
        put("enable_itn", true)
        put("enable_punc", true)
        put("show_utterances", true)
        put("result_type", "full")
        put("enable_nonstream", true)
        put("end_window_size", 800)
    })
}.toString()

/**
 * volcengine ASR 二进制帧：4 字节头（版本/头长、类型/标志、序列化/压缩、保留）
 * + 4 字节大端载荷长度 + 载荷。首帧 type=1 JSON+gzip，音频帧 type=2 原始 PCM，
 * 末帧标志 2。
 */
internal fun volcengineAsrFrame(
    type: Int,
    flags: Int,
    serialization: Int,
    compression: Int,
    payload: ByteArray,
): ByteArray {
    val header = byteArrayOf(
        0x11,
        ((type shl 4) or flags).toByte(),
        ((serialization shl 4) or compression).toByte(),
        0,
    )
    val length = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
        .putInt(payload.size).array()
    return header + length + payload
}

internal fun volcengineAsrInitialFrame(language: String): ByteArray =
    volcengineAsrFrame(1, 0, 1, 1, gzipBytes(volcengineAsrRequestJson(language).toByteArray(Charsets.UTF_8)))

internal fun volcengineAsrAudioFrame(pcm: ByteArray, last: Boolean = false): ByteArray =
    volcengineAsrFrame(2, if (last) 2 else 0, 0, 0, pcm)

internal data class VolcengineAsrResponse(
    val text: String?,
    val isLast: Boolean,
    val error: String? = null,
)

/** 解码 volcengine ASR 响应帧；结构不合法显式抛 [IOException]。 */
internal fun decodeVolcengineAsrFrame(data: ByteArray): VolcengineAsrResponse {
    fun fail(reason: String): Nothing =
        throw IOException("Volcengine ASR 响应帧不合法：$reason")
    if (data.size < 4) fail("帧头截断")
    val headerSize = (data[0].toInt() and 15) * 4
    if ((data[0].toInt() ushr 4) != 1 || headerSize < 4 || headerSize > data.size) {
        fail("帧头版本 / 长度不合法")
    }
    val type = (data[1].toInt() and 255) ushr 4
    val flags = data[1].toInt() and 15
    val compression = data[2].toInt() and 15
    val buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
    buffer.position(headerSize)
    fun readInt(): Int {
        if (buffer.remaining() < 4) fail("帧体截断")
        return buffer.int
    }
    if (type != 9 && type != 15) fail("未知响应类型 $type")
    val code = if (type == 15) readInt() else 0
    val sequence = if (type == 9 && flags and 1 != 0) readInt() else 0
    if (type == 9 && flags and 4 != 0) readInt()
    val size = readInt()
    if (size < 0 || size > buffer.remaining()) fail("载荷长度不合法")
    var payload = ByteArray(size).also { buffer.get(it) }
    payload = when (compression) {
        0 -> payload
        1 -> gunzipBounded(payload, 16 * 1024 * 1024)
        else -> fail("未知压缩方式 $compression")
    }
    val text = String(payload, Charsets.UTF_8)
    if (type == 15) {
        return VolcengineAsrResponse(null, true, "Volcengine ASR 错误（code=$code）: $text")
    }
    val resultText = if (text.isBlank()) {
        null
    } else {
        val root = runCatching {
            speechJson.parseToJsonElement(text).jsonObject
        }.getOrElse { fail("结果不是合法 JSON") }
        root["result"]?.jsonObject?.stringField("text")
    }
    return VolcengineAsrResponse(resultText, flags and 2 != 0 || sequence < 0)
}

private fun gzipBytes(data: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(data) }
    return out.toByteArray()
}

private fun gunzipBounded(data: ByteArray, capBytes: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    try {
        GZIPInputStream(data.inputStream()).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                out.write(buf, 0, read)
                if (out.size() > capBytes) {
                    throw IOException("Volcengine ASR 响应解压后超过上限 ${capBytes / (1024 * 1024)}MB")
                }
            }
        }
    } catch (e: IOException) {
        if (e.message?.contains("超过上限") == true) throw e
        throw IOException("Volcengine ASR 响应 gzip 解压失败: ${e.message}")
    }
    return out.toByteArray()
}

/**
 * WebSocket 实时 ASR 的文件转写会话：建连后把整段 PCM 分片推送，
 * 发送结束信号后等服务端给出最终转写。超时、连接失败、服务端错误、
 * 连接提前关闭一律显式抛 [IOException]，不把部分结果冒充完整结果返回。
 * 阻塞当前线程，调用方应在 IO 线程调用。
 */
private class RealtimeAsrSession(
    private val http: OkHttpClient,
    private val cfg: AsrConfig,
    private val spec: AsrWsRequest,
    private val apiKey: String,
) {
    private val openLatch = CountDownLatch(1)
    private val doneLatch = CountDownLatch(1)
    private val result = AtomicReference<String?>(null)
    private val failure = AtomicReference<IOException?>(null)

    // 以下状态只在 synchronized(lock) 内访问（监听回调在 OkHttp 线程）。
    private val lock = Any()
    private val completedTranscripts = mutableListOf<String>()
    private val partialTranscripts = mutableMapOf<String, String>()
    private val speechStoppedIds = mutableSetOf<String>()
    private val committedIds = mutableSetOf<String>()
    private val completedIds = mutableSetOf<String>()
    private var latestVolcText: String? = null
    private var commitSent = false
    private var commitAnswered = false

    fun run(pcm: ByteArray): String {
        val request = Request.Builder()
            .url(spec.url)
            .apply { spec.headers.forEach { (name, value) -> header(name, value) } }
            .header(spec.authHeader, spec.authPrefix + apiKey)
            .build()
        val webSocket = http.newWebSocket(request, listener())
        try {
            if (!openLatch.await(30, TimeUnit.SECONDS)) {
                throw IOException("ASR WebSocket 建连超时（${cfg.provider}，30s）")
            }
            failure.get()?.let { throw it }
            spec.sessionUpdateJson?.let { sendText(webSocket, it) }
            if (cfg.provider == "volcengine") {
                sendBytes(webSocket, volcengineAsrInitialFrame(cfg.language))
            }
            sendAudio(webSocket, pcm)
            sendFinish(webSocket)
            val audioSeconds = pcm.size / (spec.sampleRate * 2)
            val timeoutSeconds = minOf(600L, 60L + audioSeconds * 2L)
            if (!doneLatch.await(timeoutSeconds, TimeUnit.SECONDS)) {
                val partialChars = synchronized(lock) {
                    completedTranscripts.sumOf { it.length } +
                        partialTranscripts.values.sumOf { it.length }
                }
                throw IOException(
                    "ASR 转写超时（${cfg.provider}，${timeoutSeconds}s 未收到最终结果" +
                        if (partialChars > 0) "，已收到约 $partialChars 字部分结果但未确认完整）"
                        else "）"
                )
            }
            failure.get()?.let { throw it }
            return result.get()
                ?: throw IOException("ASR 转写未返回结果（${cfg.provider}）")
        } finally {
            runCatching { webSocket.close(1000, "done") }
            runCatching { webSocket.cancel() }
        }
    }

    private fun sendAudio(webSocket: WebSocket, pcm: ByteArray) {
        // JSON 家每片 100ms，volcengine 每片 200ms。
        val chunkBytes = if (cfg.provider == "volcengine") {
            spec.sampleRate * 2 / 5
        } else {
            spec.sampleRate * 2 / 10
        }
        var offset = 0
        while (offset < pcm.size) {
            val end = minOf(pcm.size, offset + chunkBytes)
            val chunk = pcm.copyOfRange(offset, end)
            if (cfg.provider == "volcengine") {
                sendBytes(webSocket, volcengineAsrAudioFrame(chunk))
            } else {
                val event = buildJsonObject {
                    put("event_id", "evt_${System.currentTimeMillis()}_$offset")
                    put("type", "input_audio_buffer.append")
                    put("audio", Base64.getEncoder().encodeToString(chunk))
                }.toString()
                sendText(webSocket, event)
            }
            offset = end
            paceSendQueue(webSocket)
        }
    }

    private fun sendFinish(webSocket: WebSocket) {
        when (cfg.provider) {
            "openai_realtime" -> {
                synchronized(lock) { commitSent = true }
                sendText(
                    webSocket,
                    buildJsonObject { put("type", "input_audio_buffer.commit") }.toString(),
                )
            }
            "dashscope" -> sendText(
                webSocket,
                buildJsonObject {
                    put("event_id", "evt_session_finish_${System.currentTimeMillis()}")
                    put("type", "session.finish")
                }.toString(),
            )
            "volcengine" -> sendBytes(
                webSocket,
                volcengineAsrAudioFrame(ByteArray(0), last = true),
            )
        }
    }

    private fun sendText(webSocket: WebSocket, text: String) {
        failure.get()?.let { throw it }
        if (!webSocket.send(text)) {
            throw IOException("ASR WebSocket 发送失败（${cfg.provider}）：连接已关闭或队列已满")
        }
    }

    private fun sendBytes(webSocket: WebSocket, bytes: ByteArray) {
        failure.get()?.let { throw it }
        if (!webSocket.send(bytes.toByteString())) {
            throw IOException("ASR WebSocket 发送失败（${cfg.provider}）：连接已关闭或队列已满")
        }
    }

    /** 发送队列超过 1MB 时稍等，避免大文件一次性塞满 OkHttp 队列被拒。 */
    private fun paceSendQueue(webSocket: WebSocket) {
        val deadline = System.currentTimeMillis() + 60_000
        while (webSocket.queueSize() > 1024 * 1024) {
            failure.get()?.let { throw it }
            if (System.currentTimeMillis() > deadline) {
                throw IOException("ASR WebSocket 发送队列长时间未排空（${cfg.provider}）")
            }
            Thread.sleep(50)
        }
    }

    private fun complete(text: String) {
        if (result.compareAndSet(null, text)) {
            doneLatch.countDown()
        }
    }

    private fun fail(error: IOException) {
        if (failure.compareAndSet(null, error)) {
            openLatch.countDown()
            doneLatch.countDown()
        }
    }

    private fun joinedTranscriptLocked(): String {
        val completed = completedTranscripts.joinToString(" ")
        val partial = partialTranscripts.values.joinToString(" ")
        return when {
            completed.isEmpty() -> partial
            partial.isEmpty() -> completed
            else -> "$completed $partial"
        }
    }

    /** openai_realtime 收尾判定：最终 commit 已答复且无未完成条目。 */
    private fun checkOpenAiSettledLocked() {
        if (!commitSent || !commitAnswered) return
        val pending = (committedIds + speechStoppedIds) - completedIds
        if (pending.isEmpty()) {
            complete(joinedTranscriptLocked())
        }
    }

    private fun onJsonEvent(text: String) {
        val event = runCatching {
            speechJson.parseToJsonElement(text).jsonObject
        }.getOrElse {
            fail(IOException("ASR 实时事件不是合法 JSON（${cfg.provider}）"))
            return
        }
        val itemId = event.stringField("item_id") ?: "default"
        synchronized(lock) {
            when (event.stringField("type")) {
                "input_audio_buffer.speech_stopped" -> speechStoppedIds += itemId
                "input_audio_buffer.committed" -> {
                    committedIds += itemId
                    // 非 VAD 自动提交的条目才算最终 commit 的答复。
                    if (itemId !in speechStoppedIds) commitAnswered = true
                    checkOpenAiSettledLocked()
                }
                "conversation.item.input_audio_transcription.delta" -> {
                    val delta = event.stringField("delta").orEmpty()
                    if (delta.isNotEmpty()) {
                        partialTranscripts[itemId] =
                            (partialTranscripts[itemId] ?: "") + delta
                    }
                }
                "conversation.item.input_audio_transcription.text" -> {
                    val preview = event.stringField("text").orEmpty() +
                        event.stringField("stash").orEmpty()
                    if (preview.isNotEmpty()) partialTranscripts[itemId] = preview
                }
                "conversation.item.input_audio_transcription.completed" -> {
                    val transcript = event.stringField("transcript").orEmpty().trim()
                    partialTranscripts.remove(itemId)
                    completedIds += itemId
                    if (transcript.isNotEmpty()) completedTranscripts += transcript
                    checkOpenAiSettledLocked()
                }
                "conversation.item.input_audio_transcription.failed" -> {
                    val message = event["error"]?.jsonObject?.stringField("message")
                    fail(
                        IOException(
                            "ASR 转写失败（${cfg.provider}）: " +
                                errorSnippet((message ?: "服务端未给出原因").toByteArray(), apiKey)
                        )
                    )
                }
                "error" -> {
                    val error = event["error"]?.jsonObject
                    if (error?.stringField("code") == "input_audio_buffer_commit_empty") {
                        // 服务端 VAD 已提交全部音频，最终 commit 无内容可提交。
                        commitAnswered = true
                        checkOpenAiSettledLocked()
                    } else {
                        val message = error?.stringField("message") ?: "服务端未给出原因"
                        fail(
                            IOException(
                                "ASR 实时错误（${cfg.provider}）: " +
                                    errorSnippet(message.toByteArray(), apiKey)
                            )
                        )
                    }
                }
                "session.finished" -> complete(joinedTranscriptLocked())
                else -> Unit
            }
        }
    }

    private fun listener(): WebSocketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            openLatch.countDown()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            onJsonEvent(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val decoded = runCatching {
                decodeVolcengineAsrFrame(bytes.toByteArray())
            }.getOrElse { error ->
                fail(
                    error as? IOException
                        ?: IOException("Volcengine ASR 响应处理失败: ${error.message}")
                )
                return
            }
            if (decoded.error != null) {
                fail(IOException(errorSnippet(decoded.error.toByteArray(), apiKey)))
                return
            }
            synchronized(lock) {
                if (decoded.text != null) latestVolcText = decoded.text
                if (decoded.isLast) complete(latestVolcText.orEmpty())
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (result.get() == null && failure.get() == null) {
                fail(
                    IOException(
                        "ASR WebSocket 在转写完成前关闭（${cfg.provider}，code=$code" +
                            if (reason.isNotBlank()) "，$reason）" else "）"
                    )
                )
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (result.get() != null) return
            val detail = when {
                response != null -> "HTTP ${response.code}"
                !t.message.isNullOrBlank() -> t.message.orEmpty()
                else -> t.javaClass.simpleName
            }
            fail(
                IOException(
                    "ASR WebSocket 连接失败（${cfg.provider}）: " +
                        errorSnippet(detail.toByteArray(), apiKey)
                )
            )
        }
    }
}
