package speech

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * TTS 合成客户端。请求构造（[buildTtsRequest]）是纯函数，描述里不含密钥值，
 * 便于单测与日志；密钥只在 [TtsClient.synthesize] 发请求时按
 * [SpeechHttpRequest.authHeader] 注入，不落盘、不进错误消息。
 *
 * 已接通形态：
 * - openai / groq / xai：OpenAI 兼容 `POST {base}/audio/speech`，响应为音频字节。
 * - gemini：`POST {base}/models/{model}:generateContent`，AUDIO 模态，
 *   解析 inlineData base64（裸 PCM 时封装为 WAV 返回）。
 * - minimax：`POST {base}/t2a_v2` 非流式 hex 输出，解码 `data.audio`。
 * - elevenlabs：`POST {base}/v1/text-to-speech/{voice}`，`xi-api-key` 头。
 * - fish：`POST {base}/v1/tts`，模型走 `model` 头，响应为原始音频字节；
 *   voice 字段为 reference_id，留空用默认音色。
 * - step：`POST {base}/v1/audio/speech`，字段为驼峰命名，响应为原始音频字节。
 * - qwen：`POST {base}/services/audio/tts/SpeechSynthesizer` + SSE，
 *   拼接各事件 `output.audio.data` 的 base64 音频。
 * - deepseek：`POST {base}/v1/tools/tts`，响应为原始 WAV 字节。
 * - mimo：`POST {base}/chat/completions` + SSE，`api-key` 头，拼接
 *   `choices[].delta.audio.data` 的 base64 PCM（24kHz）并封装为 WAV。
 * - volcengine：`POST {base}/api/v3/tts/unidirectional/sse` + SSE，
 *   `X-Api-Key` 头，model 字段为资源 ID、voice 字段为 speaker，
 *   拼接各事件 `data` 的 base64 音频。
 * - system：桌面系统合成（见 [SystemTts]），不走 HTTP，[buildTtsRequest]
 *   对其显式报错指引改走 [TtsClient.synthesize]。
 * 未知 provider 在配置校验阶段显式报错，不假装成功。
 */

/** 语音接口响应体上限：音频与 base64/hex 封装都按此封顶，超限显式报错。 */
const val MAX_SPEECH_RESPONSE_BYTES: Int = 32 * 1024 * 1024

/**
 * 一次语音 HTTP 请求的描述。[headers] 只含非敏感头；鉴权头名与前缀单独给出，
 * 密钥值由发送方拼接，因此本描述可安全打印与断言。
 */
data class SpeechHttpRequest(
    val url: String,
    val headers: Map<String, String>,
    val bodyJson: String,
    /** 鉴权头名，如 Authorization / xi-api-key / x-goog-api-key。 */
    val authHeader: String,
    /** 鉴权值前缀，如 "Bearer "；无前缀时为空串。 */
    val authPrefix: String = "",
)

/** 纯函数：按 provider 形态构造 TTS 请求描述。未接通的 provider 显式报错。 */
fun buildTtsRequest(config: TtsConfig, text: String): SpeechHttpRequest {
    val cfg = config.validated()
    require(text.isNotBlank()) { "合成文本不能为空" }
    return when (cfg.provider) {
        "openai", "groq", "xai", "custom" -> SpeechHttpRequest(
            url = "${cfg.baseUrl}/audio/speech",
            headers = mapOf("Content-Type" to "application/json"),
            bodyJson = buildJsonObject {
                if (cfg.model.isNotBlank()) put("model", cfg.model)
                put("input", text)
                put("voice", cfg.voice)
                put("response_format", "mp3")
            }.toString(),
            authHeader = "Authorization",
            authPrefix = "Bearer ",
        )
        "gemini" -> SpeechHttpRequest(
            url = "${cfg.baseUrl}/models/${cfg.model}:generateContent",
            headers = mapOf("Content-Type" to "application/json"),
            bodyJson = buildJsonObject {
                put("contents", buildJsonArray {
                    add(buildJsonObject {
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", text) })
                        })
                    })
                })
                put("generationConfig", buildJsonObject {
                    put("responseModalities", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("AUDIO")) })
                    put("speechConfig", buildJsonObject {
                        put("voiceConfig", buildJsonObject {
                            put("prebuiltVoiceConfig", buildJsonObject {
                                put("voiceName", cfg.voice)
                            })
                        })
                    })
                })
            }.toString(),
            authHeader = "x-goog-api-key",
        )
        "minimax" -> SpeechHttpRequest(
            url = "${cfg.baseUrl}/t2a_v2",
            headers = mapOf("Content-Type" to "application/json"),
            bodyJson = buildJsonObject {
                put("model", cfg.model)
                put("text", text)
                put("stream", false)
                put("output_format", "hex")
                put("voice_setting", buildJsonObject {
                    put("voice_id", cfg.voice)
                    put("speed", 1.0)
                })
                put("audio_setting", buildJsonObject {
                    put("format", "mp3")
                })
            }.toString(),
            authHeader = "Authorization",
            authPrefix = "Bearer ",
        )
        "elevenlabs" -> {
            val base = if (cfg.baseUrl.endsWith("/v1")) cfg.baseUrl else "${cfg.baseUrl}/v1"
            val voice = URLEncoder.encode(cfg.voice, Charsets.UTF_8).replace("+", "%20")
            SpeechHttpRequest(
                url = "$base/text-to-speech/$voice?output_format=mp3_44100_128",
                headers = mapOf("Content-Type" to "application/json", "Accept" to "audio/mpeg"),
                bodyJson = buildJsonObject {
                    put("text", text)
                    put("model_id", cfg.model)
                }.toString(),
                authHeader = "xi-api-key",
            )
        }
        "fish" -> SpeechHttpRequest(
            url = joinSpeechUrl(cfg.baseUrl, "/v1/tts"),
            headers = mapOf(
                "Content-Type" to "application/json",
                "model" to cfg.model,
            ),
            bodyJson = buildJsonObject {
                put("text", text)
                if (cfg.voice.isNotBlank()) put("reference_id", cfg.voice)
                put("format", "mp3")
                put("normalize", true)
                put("latency", "normal")
            }.toString(),
            authHeader = "Authorization",
            authPrefix = "Bearer ",
        )
        "step" -> SpeechHttpRequest(
            url = joinSpeechUrl(cfg.baseUrl, "/v1/audio/speech"),
            headers = mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/octet-stream",
            ),
            bodyJson = buildJsonObject {
                put("model", cfg.model)
                put("input", text)
                put("voice", cfg.voice)
                put("responseFormat", "mp3")
                put("speed", 1.0)
                put("volume", 1.0)
                put("sampleRate", 24000)
            }.toString(),
            authHeader = "Authorization",
            authPrefix = "Bearer ",
        )
        "qwen" -> SpeechHttpRequest(
            url = joinSpeechUrl(cfg.baseUrl, "/services/audio/tts/SpeechSynthesizer"),
            headers = mapOf(
                "Content-Type" to "application/json",
                "Accept" to "text/event-stream",
                "X-DashScope-SSE" to "enable",
            ),
            bodyJson = buildJsonObject {
                put("model", cfg.model)
                put("input", buildJsonObject {
                    put("text", text)
                    put("voice", cfg.voice)
                    // mp3 分片可直接拼接；wav 分片各自带头，拼接后不可播。
                    put("format", "mp3")
                    put("sample_rate", 24000)
                })
            }.toString(),
            authHeader = "Authorization",
            authPrefix = "Bearer ",
        )
        "deepseek" -> SpeechHttpRequest(
            url = joinSpeechUrl(cfg.baseUrl, "/v1/tools/tts"),
            headers = mapOf("Content-Type" to "application/json"),
            bodyJson = buildJsonObject {
                put("text", text)
                if (cfg.voice.isNotBlank()) put("voice_id", cfg.voice)
                put("format", "wav")
            }.toString(),
            authHeader = "Authorization",
            authPrefix = "Bearer ",
        )
        "mimo" -> SpeechHttpRequest(
            url = joinSpeechUrl(cfg.baseUrl, "/v1/chat/completions"),
            headers = mapOf(
                "Content-Type" to "application/json",
                "Accept" to "text/event-stream",
            ),
            bodyJson = buildJsonObject {
                put("model", cfg.model)
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "assistant")
                        put("content", text)
                    })
                })
                put("audio", buildJsonObject {
                    put("format", "pcm16")
                    put("voice", cfg.voice)
                })
                put("stream", true)
            }.toString(),
            authHeader = "api-key",
        )
        "volcengine" -> SpeechHttpRequest(
            url = joinSpeechUrl(cfg.baseUrl, "/api/v3/tts/unidirectional/sse"),
            headers = mapOf(
                "Content-Type" to "application/json",
                "Accept" to "text/event-stream",
                "X-Api-Resource-Id" to cfg.model,
                "X-Api-Request-Id" to java.util.UUID.randomUUID().toString(),
            ),
            bodyJson = buildJsonObject {
                put("user", buildJsonObject { put("uid", "yao") })
                put("req_params", buildJsonObject {
                    put("text", text)
                    put("speaker", cfg.voice)
                    put("audio_params", buildJsonObject {
                        put("format", "mp3")
                        put("speech_rate", 0)
                    })
                })
            }.toString(),
            authHeader = "X-Api-Key",
        )
        "system" -> throw UnsupportedOperationException(
            "TTS provider 'system' 不走 HTTP 请求构造：它由桌面系统合成器本地合成" +
                "（Windows SAPI / Linux espeak / macOS say），请经 TtsClient.synthesize 调用"
        )
        else -> throw UnsupportedOperationException(
            "TTS provider '${cfg.provider}' 未接通" +
                "（已接通: ${SUPPORTED_TTS_PROVIDERS.joinToString()}），请改选已接通的 provider"
        )
    }
}

/**
 * 拼接接口路径：baseUrl 已以路径首段结尾（如 `.../v1`）时不重复拼该段，
 * 已以完整路径结尾时原样使用。供各 provider 容忍用户填带或不带版本段的地址。
 */
internal fun joinSpeechUrl(baseUrl: String, path: String): String {
    val base = baseUrl.trimEnd('/')
    if (base.endsWith(path)) return base
    val firstSegment = path.split('/').firstOrNull { it.isNotEmpty() }
    return if (firstSegment != null && base.endsWith("/$firstSegment")) {
        base + path.removePrefix("/$firstSegment")
    } else {
        base + path
    }
}

class TtsClient(
    private val http: OkHttpClient = defaultSpeechHttpClient(),
) {
    /**
     * 合成一段文本，返回音频字节（mp3；gemini 裸 PCM 时为 WAV）。
     * [apiKey] 为调用方经凭证授权门解析出的明文，只用于本次请求头。
     * 失败抛 [IOException]，消息含状态码与截断后的响应摘要（已抹除密钥）。
     */
    suspend fun synthesize(config: TtsConfig, text: String, apiKey: String): ByteArray {
        val cfg = config.validated()
        require(text.isNotBlank()) { "合成文本不能为空" }
        // system 本地合成不需要密钥，apiKey 可为空。
        if (cfg.provider == "system") {
            return withContext(Dispatchers.IO) { SystemTts.synthesize(text, cfg.voice) }
        }
        val spec = buildTtsRequest(cfg, text)
        require(apiKey.isNotBlank()) {
            "TTS 密钥为空：请先在凭证库配置 ${cfg.credentialRef.ifBlank { "对应凭证" }} 并授权"
        }
        val request = Request.Builder()
            .url(spec.url)
            .apply { spec.headers.forEach { (name, value) -> header(name, value) } }
            .header(spec.authHeader, spec.authPrefix + apiKey)
            .post(spec.bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val bytes = withContext(Dispatchers.IO) {
            http.newCall(request).execute().use { response ->
                val body = readBoundedBytes(response, MAX_SPEECH_RESPONSE_BYTES)
                if (!response.isSuccessful) {
                    throw IOException(
                        "TTS 请求失败（${cfg.provider}）HTTP ${response.code}: " +
                            errorSnippet(body, apiKey)
                    )
                }
                body
            }
        }
        val audio = when (cfg.provider) {
            "gemini" -> parseGeminiAudio(bytes, apiKey)
            "minimax" -> parseMinimaxAudio(bytes, apiKey)
            "qwen" -> parseQwenTtsAudio(bytes, apiKey)
            "mimo" -> parseMimoTtsAudio(bytes, apiKey)
            "volcengine" -> parseVolcengineTtsAudio(bytes, apiKey)
            "fish", "step", "deepseek" -> requireRawAudio(bytes, cfg.provider, apiKey)
            else -> bytes
        }
        if (audio.isEmpty()) {
            throw IOException("TTS 返回了空音频（${cfg.provider}），未生成可播放内容")
        }
        return audio
    }
}

/** 便捷入口：用默认 HTTP 客户端合成，语义同 [TtsClient.synthesize]。 */
suspend fun synthesizeSpeech(config: TtsConfig, text: String, apiKey: String): ByteArray =
    TtsClient().synthesize(config, text, apiKey)

internal val speechJson = Json { ignoreUnknownKeys = true }

internal val JSON_MEDIA_TYPE = "application/json".toMediaType()

internal fun defaultSpeechHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .writeTimeout(60, TimeUnit.SECONDS)
    .build()

/** 有界读取响应体；超过 [capBytes] 显式抛错，不返回截断的半截数据。 */
internal fun readBoundedBytes(response: Response, capBytes: Int): ByteArray {
    val input = response.body.byteStream()
    val out = ByteArrayOutputStream(minOf(capBytes, 64 * 1024))
    val buf = ByteArray(8192)
    var total = 0
    while (total < capBytes) {
        val read = input.read(buf, 0, minOf(buf.size, capBytes - total))
        if (read < 0) break
        out.write(buf, 0, read)
        total += read
    }
    if (input.read() != -1) {
        throw IOException("语音接口响应体超过上限 ${capBytes / (1024 * 1024)}MB，已中止读取")
    }
    return out.toByteArray()
}

/** 错误响应摘要：截断到 512 字符并抹除可能回显的密钥值。 */
internal fun errorSnippet(body: ByteArray, apiKey: String): String {
    var text = String(body, Charsets.UTF_8).replace(Regex("\\s+"), " ").trim()
    if (apiKey.isNotBlank()) text = text.replace(apiKey, "***")
    if (text.isEmpty()) return "（响应体为空）"
    return if (text.length <= 512) text else text.take(512) + "…（已截断，共 ${text.length} 字符）"
}

private fun parseGeminiAudio(body: ByteArray, apiKey: String): ByteArray {
    val root = runCatching {
        speechJson.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
    }.getOrElse {
        throw IOException("Gemini TTS 响应不是合法 JSON: ${errorSnippet(body, apiKey)}")
    }
    val inline = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
        ?.get("content")?.jsonObject
        ?.get("parts")?.jsonArray
        ?.firstNotNullOfOrNull { it.jsonObject["inlineData"]?.jsonObject }
        ?: throw IOException("Gemini TTS 响应缺少音频数据: ${errorSnippet(body, apiKey)}")
    val data = inline["data"]?.jsonPrimitive?.contentOrNull
        ?: throw IOException("Gemini TTS 响应缺少音频数据: ${errorSnippet(body, apiKey)}")
    val decoded = runCatching { Base64.getDecoder().decode(data) }.getOrElse {
        throw IOException("Gemini TTS 音频 base64 解码失败")
    }
    val mime = inline["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
    // 裸 PCM（audio/L16）没有容器头，播放端无法识别，封装为 WAV 再返回；
    // 采样率从 mime 的 rate 参数取，缺省 24000。
    return if (mime.contains("L16", ignoreCase = true) || mime.contains("pcm", ignoreCase = true)) {
        val rate = Regex("rate=(\\d+)").find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 24000
        pcmToWavBytes(decoded, sampleRate = rate)
    } else {
        decoded
    }
}

private fun parseMinimaxAudio(body: ByteArray, apiKey: String): ByteArray {
    val root = runCatching {
        speechJson.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
    }.getOrElse {
        throw IOException("MiniMax TTS 响应不是合法 JSON: ${errorSnippet(body, apiKey)}")
    }
    val baseResp = root["base_resp"]?.jsonObject
    val status = baseResp?.get("status_code")?.jsonPrimitive?.intOrNull
    if (status != null && status != 0) {
        val msg = baseResp["status_msg"]?.jsonPrimitive?.contentOrNull.orEmpty()
        throw IOException("MiniMax TTS 失败（status_code=$status）: ${errorSnippet(msg.toByteArray(), apiKey)}")
    }
    val hex = root["data"]?.jsonObject?.get("audio")?.jsonPrimitive?.contentOrNull
        ?: throw IOException("MiniMax TTS 响应缺少音频数据: ${errorSnippet(body, apiKey)}")
    return decodeHex(hex)
}

private fun decodeHex(hex: String): ByteArray {
    val clean = hex.trim()
    require(clean.length % 2 == 0) { "MiniMax TTS 音频 hex 长度不合法" }
    return ByteArray(clean.length / 2) { i ->
        val hi = Character.digit(clean[i * 2], 16)
        val lo = Character.digit(clean[i * 2 + 1], 16)
        require(hi >= 0 && lo >= 0) { "MiniMax TTS 音频 hex 含非法字符" }
        ((hi shl 4) or lo).toByte()
    }
}

/** 供 ASR 复用的 JSON 字段读取。 */
internal fun JsonObject.stringField(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

/**
 * 原始音频响应校验：个别端点在 HTTP 200 时也会回 JSON 错误体，
 * 若把 JSON 当音频交给播放器只会得到无声失败，这里显式报错。
 */
internal fun requireRawAudio(bytes: ByteArray, provider: String, apiKey: String): ByteArray {
    val first = bytes.firstOrNull { it != ' '.code.toByte() && it != '\n'.code.toByte() &&
        it != '\r'.code.toByte() && it != '\t'.code.toByte() }
    if (first == '{'.code.toByte()) {
        throw IOException(
            "TTS 请求失败（$provider）：服务端返回 JSON 而非音频: ${errorSnippet(bytes, apiKey)}"
        )
    }
    return bytes
}

/** 提取 SSE 响应中全部 `data:` 载荷（多行 data 以换行拼接，注释行忽略）。 */
internal fun sseDataPayloads(body: ByteArray): List<String> {
    val payloads = mutableListOf<String>()
    val current = StringBuilder()
    fun flush() {
        if (current.isNotEmpty()) {
            payloads += current.toString()
            current.clear()
        }
    }
    for (line in String(body, Charsets.UTF_8).lines()) {
        when {
            line.isEmpty() -> flush()
            line.startsWith(":") -> Unit
            line.startsWith("data:") -> {
                if (current.isNotEmpty()) current.append('\n')
                current.append(line.removePrefix("data:").removePrefix(" "))
            }
        }
    }
    flush()
    return payloads
}

private fun decodeBase64Audio(encoded: String, provider: String): ByteArray =
    runCatching { Base64.getDecoder().decode(encoded) }.getOrElse {
        throw IOException("$provider TTS 音频 base64 解码失败")
    }

/** qwen SSE：拼接各事件 `output.audio.data`；无音频时显式报错并带响应摘要。 */
internal fun parseQwenTtsAudio(body: ByteArray, apiKey: String): ByteArray {
    val out = ByteArrayOutputStream()
    for (payload in sseDataPayloads(body)) {
        if (payload == "[DONE]") continue
        val root = runCatching {
            speechJson.parseToJsonElement(payload).jsonObject
        }.getOrElse {
            throw IOException("Qwen TTS SSE 事件不是合法 JSON: ${errorSnippet(payload.toByteArray(), apiKey)}")
        }
        val code = root.stringField("code")
        if (!code.isNullOrBlank()) {
            val message = root.stringField("message").orEmpty()
            throw IOException(
                "Qwen TTS 失败（code=$code）: ${errorSnippet(message.toByteArray(), apiKey)}"
            )
        }
        val data = root["output"]?.jsonObject
            ?.get("audio")?.jsonObject
            ?.stringField("data")
        if (!data.isNullOrBlank()) out.write(decodeBase64Audio(data, "Qwen"))
    }
    if (out.size() == 0) {
        throw IOException("Qwen TTS 响应缺少音频数据: ${errorSnippet(body, apiKey)}")
    }
    return out.toByteArray()
}

/** mimo SSE：拼接 `choices[].delta.audio.data` 的 24kHz PCM16 并封装为 WAV。 */
internal fun parseMimoTtsAudio(body: ByteArray, apiKey: String): ByteArray {
    val pcm = ByteArrayOutputStream()
    for (payload in sseDataPayloads(body)) {
        if (payload == "[DONE]") continue
        val root = runCatching {
            speechJson.parseToJsonElement(payload).jsonObject
        }.getOrElse {
            throw IOException("MiMo TTS SSE 事件不是合法 JSON: ${errorSnippet(payload.toByteArray(), apiKey)}")
        }
        root["error"]?.jsonObject?.let { error ->
            val message = error.stringField("message").orEmpty()
            throw IOException("MiMo TTS 失败: ${errorSnippet(message.toByteArray(), apiKey)}")
        }
        val data = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("delta")?.jsonObject
            ?.get("audio")?.jsonObject
            ?.stringField("data")
        if (!data.isNullOrBlank()) pcm.write(decodeBase64Audio(data, "MiMo"))
    }
    if (pcm.size() == 0) {
        throw IOException("MiMo TTS 响应缺少音频数据: ${errorSnippet(body, apiKey)}")
    }
    return pcmToWavBytes(pcm.toByteArray(), sampleRate = 24000)
}

/**
 * volcengine SSE：事件含 code / message / data，code 0 为音频分片、
 * 20000000 为结束，其余 code 显式报错；拼接各分片 base64 音频。
 */
internal fun parseVolcengineTtsAudio(body: ByteArray, apiKey: String): ByteArray {
    val out = ByteArrayOutputStream()
    for (payload in sseDataPayloads(body)) {
        if (payload == "[DONE]") continue
        val root = runCatching {
            speechJson.parseToJsonElement(payload).jsonObject
        }.getOrElse {
            throw IOException(
                "Volcengine TTS SSE 事件不是合法 JSON: ${errorSnippet(payload.toByteArray(), apiKey)}"
            )
        }
        val code = root["code"]?.jsonPrimitive?.intOrNull
            ?: throw IOException(
                "Volcengine TTS SSE 事件缺少 code: ${errorSnippet(payload.toByteArray(), apiKey)}"
            )
        if (code != 0 && code != 20000000) {
            val message = root.stringField("message").orEmpty()
            throw IOException(
                "Volcengine TTS 失败（code=$code）: ${errorSnippet(message.toByteArray(), apiKey)}"
            )
        }
        val data = root.stringField("data")
        if (!data.isNullOrBlank()) out.write(decodeBase64Audio(data, "Volcengine"))
    }
    if (out.size() == 0) {
        throw IOException("Volcengine TTS 响应缺少音频数据: ${errorSnippet(body, apiKey)}")
    }
    return out.toByteArray()
}
