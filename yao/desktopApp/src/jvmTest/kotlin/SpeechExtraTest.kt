import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import speech.ASR_PROVIDERS
import speech.AsrClient
import speech.AsrTransport
import speech.SUPPORTED_ASR_PROVIDERS
import speech.SUPPORTED_TTS_PROVIDERS
import speech.TTS_PROVIDERS
import speech.TtsClient
import speech.asrTransport
import speech.buildAsrJsonRequest
import speech.buildAsrRequest
import speech.buildAsrWsRequest
import speech.buildSystemTtsPlan
import speech.buildTtsRequest
import speech.decodeVolcengineAsrFrame
import speech.defaultAsrConfig
import speech.defaultTtsConfig
import speech.extractWavPcm16Mono
import speech.joinSpeechUrl
import speech.parseMimoAsrText
import speech.parseMimoTtsAudio
import speech.parseQwenTtsAudio
import speech.parseStepAsrSse
import speech.parseVolcengineTtsAudio
import speech.pcmToWavBytes
import speech.requireRawAudio
import speech.resamplePcm16Mono
import speech.volcengineAsrAudioFrame
import speech.volcengineAsrFrame
import speech.volcengineAsrInitialFrame
import speech.wsUrl
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 0.8.0 补接批次单测：TTS fish/step/qwen/deepseek/mimo/volcengine/system 与
 * ASR mimo/step/deepseek/dashscope/volcengine/openai_realtime 的请求构造
 * （描述不含密钥明文）、响应解析与格式不合时的显式报错。
 */
class SpeechExtraTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun assertNoSecret(headers: Map<String, String>, body: String = "") {
        assertFalse(headers.values.any { it.contains("sk-") }, "头里不得含密钥明文")
        assertFalse(body.contains("sk-"), "请求体里不得含密钥明文")
    }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    @Test
    fun supportedSetsCoverAllProviders() {
        assertEquals(TTS_PROVIDERS.toSet(), SUPPORTED_TTS_PROVIDERS)
        assertEquals(ASR_PROVIDERS.toSet(), SUPPORTED_ASR_PROVIDERS)
        assertEquals(AsrTransport.MULTIPART, asrTransport("deepseek"))
        assertEquals(AsrTransport.JSON, asrTransport("mimo"))
        assertEquals(AsrTransport.JSON, asrTransport("step"))
        assertEquals(AsrTransport.WEBSOCKET, asrTransport("dashscope"))
        assertEquals(AsrTransport.WEBSOCKET, asrTransport("volcengine"))
        assertEquals(AsrTransport.WEBSOCKET, asrTransport("openai_realtime"))
        assertFailsWith<IllegalArgumentException> { asrTransport("nope") }
    }

    @Test
    fun ttsFishStepDeepseekRequests() {
        val fish = buildTtsRequest(defaultTtsConfig("fish"), "你好")
        assertEquals("https://api.fish.audio/v1/tts", fish.url)
        assertEquals("Authorization", fish.authHeader)
        assertEquals("Bearer ", fish.authPrefix)
        assertEquals("s2.1-pro", fish.headers["model"])
        assertNoSecret(fish.headers, fish.bodyJson)
        val fishBody = json.parseToJsonElement(fish.bodyJson).jsonObject
        assertEquals("你好", fishBody["text"]?.jsonPrimitive?.content)
        assertEquals("mp3", fishBody["format"]?.jsonPrimitive?.content)
        assertFalse(fishBody.containsKey("reference_id"), "音色留空时不下发 reference_id")
        val fishVoice = buildTtsRequest(
            defaultTtsConfig("fish").copy(voice = "ref-123"), "你好",
        )
        assertEquals(
            "ref-123",
            json.parseToJsonElement(fishVoice.bodyJson).jsonObject["reference_id"]
                ?.jsonPrimitive?.content,
        )
        // baseUrl 已带 /v1 时不重复拼。
        val fishV1 = buildTtsRequest(
            defaultTtsConfig("fish").copy(baseUrl = "https://api.fish.audio/v1"), "你好",
        )
        assertEquals("https://api.fish.audio/v1/tts", fishV1.url)

        val step = buildTtsRequest(defaultTtsConfig("step"), "你好")
        assertEquals("https://api.stepfun.com/v1/audio/speech", step.url)
        assertEquals("Authorization", step.authHeader)
        assertNoSecret(step.headers, step.bodyJson)
        val stepBody = json.parseToJsonElement(step.bodyJson).jsonObject
        assertEquals("step-tts-mini", stepBody["model"]?.jsonPrimitive?.content)
        assertEquals("你好", stepBody["input"]?.jsonPrimitive?.content)
        assertEquals("elegantgentle-female", stepBody["voice"]?.jsonPrimitive?.content)
        assertEquals("mp3", stepBody["responseFormat"]?.jsonPrimitive?.content)

        val deepseek = buildTtsRequest(defaultTtsConfig("deepseek"), "你好")
        assertEquals("https://api.deepseek.com/v1/tools/tts", deepseek.url)
        assertEquals("Authorization", deepseek.authHeader)
        assertNoSecret(deepseek.headers, deepseek.bodyJson)
        val dsBody = json.parseToJsonElement(deepseek.bodyJson).jsonObject
        assertEquals("你好", dsBody["text"]?.jsonPrimitive?.content)
        assertEquals("stella", dsBody["voice_id"]?.jsonPrimitive?.content)
        assertEquals("wav", dsBody["format"]?.jsonPrimitive?.content)
        assertFalse(dsBody.containsKey("model"), "deepseek 无模型参数")
    }

    @Test
    fun ttsQwenMimoVolcengineRequests() {
        val qwen = buildTtsRequest(defaultTtsConfig("qwen"), "你好")
        assertEquals(
            "https://dashscope.aliyuncs.com/api/v1/services/audio/tts/SpeechSynthesizer",
            qwen.url,
        )
        assertEquals("Authorization", qwen.authHeader)
        assertEquals("enable", qwen.headers["X-DashScope-SSE"])
        assertNoSecret(qwen.headers, qwen.bodyJson)
        val qwenBody = json.parseToJsonElement(qwen.bodyJson).jsonObject
        assertEquals("qwen-audio-3.0-tts-flash", qwenBody["model"]?.jsonPrimitive?.content)
        val qwenInput = qwenBody["input"]?.jsonObject
        assertEquals("你好", qwenInput?.get("text")?.jsonPrimitive?.content)
        assertEquals("longanhuan_v3.6", qwenInput?.get("voice")?.jsonPrimitive?.content)
        assertEquals("mp3", qwenInput?.get("format")?.jsonPrimitive?.content)

        val mimo = buildTtsRequest(defaultTtsConfig("mimo"), "你好")
        assertEquals("https://api.xiaomimimo.com/v1/chat/completions", mimo.url)
        assertEquals("api-key", mimo.authHeader)
        assertEquals("", mimo.authPrefix)
        assertNoSecret(mimo.headers, mimo.bodyJson)
        val mimoBody = json.parseToJsonElement(mimo.bodyJson).jsonObject
        assertEquals("mimo-v2.5-tts", mimoBody["model"]?.jsonPrimitive?.content)
        assertEquals(true, mimoBody["stream"]?.jsonPrimitive?.content?.toBoolean())
        val mimoAudio = mimoBody["audio"]?.jsonObject
        assertEquals("pcm16", mimoAudio?.get("format")?.jsonPrimitive?.content)
        assertEquals("mimo_default", mimoAudio?.get("voice")?.jsonPrimitive?.content)
        val mimoMessage = mimoBody["messages"]?.jsonArray?.firstOrNull()?.jsonObject
        assertEquals("assistant", mimoMessage?.get("role")?.jsonPrimitive?.content)
        assertEquals("你好", mimoMessage?.get("content")?.jsonPrimitive?.content)

        val volc = buildTtsRequest(defaultTtsConfig("volcengine"), "你好")
        assertEquals(
            "https://openspeech.bytedance.com/api/v3/tts/unidirectional/sse",
            volc.url,
        )
        assertEquals("X-Api-Key", volc.authHeader)
        assertEquals("", volc.authPrefix)
        assertEquals("seed-tts-2.0", volc.headers["X-Api-Resource-Id"])
        assertTrue(volc.headers["X-Api-Request-Id"].orEmpty().isNotBlank())
        assertNoSecret(volc.headers, volc.bodyJson)
        val volcBody = json.parseToJsonElement(volc.bodyJson).jsonObject
        val reqParams = volcBody["req_params"]?.jsonObject
        assertEquals("你好", reqParams?.get("text")?.jsonPrimitive?.content)
        assertEquals(
            "zh_female_vv_uranus_bigtts",
            reqParams?.get("speaker")?.jsonPrimitive?.content,
        )
        assertEquals(
            "mp3",
            reqParams?.get("audio_params")?.jsonObject?.get("format")
                ?.jsonPrimitive?.content,
        )
    }

    @Test
    fun ttsSseParsersAndRawAudioGuard() {
        val chunk1 = byteArrayOf(1, 2, 3)
        val chunk2 = byteArrayOf(4, 5)
        val qwenSse = (
            "data: {\"output\":{\"audio\":{\"data\":\"${b64(chunk1)}\"}}}\n\n" +
                "data: {\"output\":{\"audio\":{\"data\":\"${b64(chunk2)}\"},\"finish_reason\":\"stop\"}}\n\n"
            ).toByteArray()
        assertTrue(parseQwenTtsAudio(qwenSse, "k").contentEquals(chunk1 + chunk2))
        assertFailsWith<IOException> {
            parseQwenTtsAudio(
                "data: {\"code\":\"InvalidApiKey\",\"message\":\"bad key\"}\n\n".toByteArray(),
                "k",
            )
        }
        assertFailsWith<IOException> {
            parseQwenTtsAudio("data: {\"output\":{}}\n\n".toByteArray(), "k")
        }

        val pcm = ByteArray(4800) { (it % 127).toByte() }
        val mimoSse = (
            "data: {\"choices\":[{\"delta\":{\"audio\":{\"data\":\"${b64(pcm)}\"}}}]}\n\n" +
                "data: [DONE]\n\n"
            ).toByteArray()
        val mimoWav = parseMimoTtsAudio(mimoSse, "k")
        assertEquals(44 + pcm.size, mimoWav.size)
        assertEquals("RIFF", String(mimoWav.copyOfRange(0, 4), Charsets.US_ASCII))
        assertFailsWith<IOException> {
            parseMimoTtsAudio(
                "data: {\"error\":{\"message\":\"quota\"}}\n\n".toByteArray(), "k",
            )
        }
        assertFailsWith<IOException> {
            parseMimoTtsAudio("data: [DONE]\n\n".toByteArray(), "k")
        }

        val volcSse = (
            "data: {\"code\":0,\"message\":\"\",\"data\":\"${b64(chunk1)}\"}\n\n" +
                "data: {\"code\":20000000,\"message\":\"ok\",\"data\":\"${b64(chunk2)}\"}\n\n"
            ).toByteArray()
        assertTrue(parseVolcengineTtsAudio(volcSse, "k").contentEquals(chunk1 + chunk2))
        assertFailsWith<IOException> {
            parseVolcengineTtsAudio(
                "data: {\"code\":45000001,\"message\":\"bad speaker\"}\n\n".toByteArray(),
                "k",
            )
        }
        assertFailsWith<IOException> {
            parseVolcengineTtsAudio(
                "data: {\"code\":20000000,\"message\":\"ok\"}\n\n".toByteArray(), "k",
            )
        }

        // 原始音频家在 200 时回 JSON 错误体也要显式报错，不当音频播。
        assertFailsWith<IOException> {
            requireRawAudio("{\"error\":\"nope\"}".toByteArray(), "fish", "k")
        }
        val mp3 = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 1, 2)
        assertTrue(requireRawAudio(mp3, "fish", "k").contentEquals(mp3))
    }

    @Test
    fun ttsSystemPlanAndExplicitErrors() {
        val wav = Path.of("speech.wav")
        val text = Path.of("speech.txt")
        val script = Path.of("speech.ps1")

        val windows = buildSystemTtsPlan(
            "Windows 11", "Microsoft Huihui", wav, text, script, setOf("powershell"),
        )
        assertTrue(windows != null && windows.engine.contains("SAPI"))
        assertEquals("powershell.exe", windows!!.command.first())
        assertTrue(windows.command.contains("Microsoft Huihui"))
        assertTrue(windows.scriptContent.orEmpty().contains("SpeechSynthesizer"))
        assertNull(
            buildSystemTtsPlan("Windows 11", "", wav, text, script, emptySet()),
            "无 PowerShell 时应返回 null 供调用方显式报错",
        )

        val linux = buildSystemTtsPlan(
            "Linux", "", wav, text, script, setOf("espeak", "espeak-ng"),
        )
        assertEquals("espeak-ng", linux?.command?.first(), "优先 espeak-ng")
        assertTrue(linux?.textViaStdin == true)
        assertNull(buildSystemTtsPlan("Linux", "", wav, text, script, emptySet()))

        val mac = buildSystemTtsPlan("Mac OS X", "Tingting", wav, text, script, setOf("say"))
        assertEquals("say", mac?.command?.first())
        assertTrue(mac?.command?.contains("Tingting") == true)
        assertNull(buildSystemTtsPlan("Mac OS X", "", wav, text, script, emptySet()))

        // system 不走 HTTP 构造，报错须指引本地合成入口。
        val error = assertFailsWith<UnsupportedOperationException> {
            buildTtsRequest(defaultTtsConfig("system"), "你好")
        }
        assertTrue(error.message.orEmpty().contains("system"))
        assertTrue(error.message.orEmpty().contains("synthesize"))
        // 空文本在本地合成前显式拒绝，不启动合成器。
        assertFailsWith<IllegalArgumentException> {
            runBlocking { TtsClient().synthesize(defaultTtsConfig("system"), "  ", "") }
        }
        // 在线家密钥为空显式拒绝，不发请求。
        assertFailsWith<IllegalArgumentException> {
            runBlocking { TtsClient().synthesize(defaultTtsConfig("fish"), "你好", "") }
        }
    }

    @Test
    fun ttsConfigValidationPerProvider() {
        // fish 音色可空、system 全可空、deepseek 模型可空。
        defaultTtsConfig("fish").validated()
        defaultTtsConfig("system").validated()
        defaultTtsConfig("deepseek").validated()
        defaultTtsConfig("volcengine").validated()
        assertFailsWith<IllegalArgumentException> {
            defaultTtsConfig("volcengine").copy(model = "").validated()
        }
        assertFailsWith<IllegalArgumentException> {
            defaultTtsConfig("volcengine").copy(voice = "").validated()
        }
        assertFailsWith<IllegalArgumentException> {
            defaultTtsConfig("qwen").copy(voice = "").validated()
        }
        assertFailsWith<IllegalArgumentException> {
            defaultAsrConfig("dashscope").copy(model = "").validated()
        }
        defaultAsrConfig("deepseek").validated()
    }

    @Test
    fun asrDeepseekMultipartAndJsonRequests() {
        val deepseek = buildAsrRequest(defaultAsrConfig("deepseek"), "clip.wav")
        assertEquals("https://api.deepseek.com/v1/tools/asr", deepseek.url)
        assertEquals("Authorization", deepseek.authHeader)
        assertEquals("Bearer ", deepseek.authPrefix)
        assertEquals("file", deepseek.fileField)
        assertTrue(deepseek.formFields.isEmpty(), "deepseek 无模型 / 语言表单字段")
        assertNoSecret(deepseek.headers)

        val wav = pcmToWavBytes(ByteArray(3200), sampleRate = 16000)
        val mimo = buildAsrJsonRequest(defaultAsrConfig("mimo"), wav, "clip.wav")
        assertEquals("https://api.xiaomimimo.com/v1/chat/completions", mimo.url)
        assertEquals("api-key", mimo.authHeader)
        assertNoSecret(mimo.headers, mimo.bodyJson.replace(b64(wav), ""))
        val mimoBody = json.parseToJsonElement(mimo.bodyJson).jsonObject
        assertEquals("mimo-v2.5-asr", mimoBody["model"]?.jsonPrimitive?.content)
        val mimoContent = mimoBody["messages"]?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("content")?.jsonArray?.firstOrNull()?.jsonObject
        assertEquals("input_audio", mimoContent?.get("type")?.jsonPrimitive?.content)
        val mimoData = mimoContent?.get("input_audio")?.jsonObject
            ?.get("data")?.jsonPrimitive?.content.orEmpty()
        assertTrue(mimoData.startsWith("data:audio/wav;base64,"))
        assertFalse(mimoBody.containsKey("asr_options"), "语言留空不下发 asr_options")
        val mimoZh = buildAsrJsonRequest(
            defaultAsrConfig("mimo").copy(language = "zh"), wav, "clip.wav",
        )
        assertTrue(mimoZh.bodyJson.contains("\"asr_options\""))
        // mimo 只收 wav/mp3，其余格式显式拒绝。
        assertFailsWith<IllegalArgumentException> {
            buildAsrJsonRequest(defaultAsrConfig("mimo"), wav, "clip.flac")
        }
        buildAsrJsonRequest(defaultAsrConfig("mimo"), byteArrayOf(1, 2, 3), "clip.mp3")

        val step = buildAsrJsonRequest(defaultAsrConfig("step"), wav, "clip.wav")
        assertEquals("https://api.stepfun.com/v1/audio/asr/sse", step.url)
        assertEquals("Authorization", step.authHeader)
        assertEquals("text/event-stream", step.headers["Accept"])
        val stepBody = json.parseToJsonElement(step.bodyJson).jsonObject
        val stepAudio = stepBody["audio"]?.jsonObject
        assertEquals(b64(ByteArray(3200)), stepAudio?.get("data")?.jsonPrimitive?.content)
        val stepTranscription = stepAudio?.get("input")?.jsonObject
            ?.get("transcription")?.jsonObject
        assertEquals("stepaudio-2.5-asr", stepTranscription?.get("model")?.jsonPrimitive?.content)
        val stepFormat = stepAudio?.get("input")?.jsonObject
            ?.get("format")?.jsonObject
        assertEquals("pcm_s16le", stepFormat?.get("codec")?.jsonPrimitive?.content)
        assertEquals("16000", stepFormat?.get("rate")?.jsonPrimitive?.content)
        // step 需要 WAV 抽 PCM，非 WAV 显式拒绝。
        assertFailsWith<IllegalArgumentException> {
            buildAsrJsonRequest(defaultAsrConfig("step"), wav, "clip.mp3")
        }

        // 形态不匹配的构造入口显式报错并指引正确入口，不假装可用。
        assertFailsWith<UnsupportedOperationException> {
            buildAsrRequest(defaultAsrConfig("mimo"), "clip.wav")
        }
        assertFailsWith<UnsupportedOperationException> {
            buildAsrRequest(defaultAsrConfig("dashscope"), "clip.wav")
        }
        assertFailsWith<UnsupportedOperationException> {
            buildAsrJsonRequest(defaultAsrConfig("openai"), wav, "clip.wav")
        }
        assertFailsWith<UnsupportedOperationException> {
            buildAsrWsRequest(defaultAsrConfig("openai"))
        }
    }

    @Test
    fun asrWebSocketSpecs() {
        val openai = buildAsrWsRequest(defaultAsrConfig("openai_realtime"))
        assertEquals("wss://api.openai.com/v1/realtime?intent=transcription", openai.url)
        assertEquals("Authorization", openai.authHeader)
        assertEquals("Bearer ", openai.authPrefix)
        assertEquals(24000, openai.sampleRate)
        assertNoSecret(openai.headers, openai.sessionUpdateJson.orEmpty())
        val openaiSession = json.parseToJsonElement(openai.sessionUpdateJson!!).jsonObject
        assertEquals("session.update", openaiSession["type"]?.jsonPrimitive?.content)
        assertTrue(openai.sessionUpdateJson.contains("gpt-4o-transcribe"))
        assertTrue(openai.sessionUpdateJson.contains("server_vad"))

        val dash = buildAsrWsRequest(defaultAsrConfig("dashscope"))
        assertEquals(
            "wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen3-asr-flash-realtime",
            dash.url,
        )
        assertEquals(16000, dash.sampleRate)
        assertNoSecret(dash.headers, dash.sessionUpdateJson.orEmpty())
        assertTrue(dash.sessionUpdateJson.orEmpty().contains("\"input_audio_format\":\"pcm\""))

        val volc = buildAsrWsRequest(defaultAsrConfig("volcengine"))
        assertEquals("wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async", volc.url)
        assertEquals("X-Api-Key", volc.authHeader)
        assertEquals("", volc.authPrefix)
        assertEquals("volc.seedasr.sauc.duration", volc.headers["X-Api-Resource-Id"])
        assertTrue(volc.headers["X-Api-Request-Id"].orEmpty().isNotBlank())
        assertNull(volc.sessionUpdateJson, "volcengine 走二进制首帧，无 JSON 会话事件")
        assertEquals(16000, volc.sampleRate)
        assertNoSecret(volc.headers)

        assertEquals(
            "https://api.fish.audio/v1/tts",
            joinSpeechUrl("https://api.fish.audio/v1", "/v1/tts"),
        )
        assertEquals(
            "wss://api.openai.com/v1/realtime?intent=transcription",
            wsUrl("https://api.openai.com/v1", "/realtime?intent=transcription"),
        )
    }

    @Test
    fun asrResponseParsers() {
        val mimoBody = (
            "{\"choices\":[{\"message\":{\"content\":\" 你好世界 \"}}]}"
            ).toByteArray()
        assertEquals("你好世界", parseMimoAsrText(mimoBody, "k"))
        assertFailsWith<IOException> {
            parseMimoAsrText("{\"error\":{\"message\":\"quota\"}}".toByteArray(), "k")
        }
        assertFailsWith<IOException> {
            parseMimoAsrText("{\"choices\":[]}".toByteArray(), "k")
        }

        val stepSse = (
            "event: transcript.text.delta\ndata: {\"delta\":\"你好\"}\n\n" +
                "event: transcript.text.delta\ndata: {\"delta\":\"世界\"}\n\n" +
                "event: transcript.text.done\ndata: {\"text\":\"你好，世界\"}\n\n"
            ).toByteArray()
        assertEquals("你好，世界", parseStepAsrSse(stepSse, "k"), "done 全文优先于 delta 拼接")
        val stepDeltaOnly = (
            "data: {\"type\":\"transcript.text.delta\",\"delta\":\"你好\"}\n\n" +
                "data: [DONE]\n\n"
            ).toByteArray()
        assertEquals("你好", parseStepAsrSse(stepDeltaOnly, "k"))
        assertFailsWith<IOException> {
            parseStepAsrSse(
                "event: error\ndata: {\"error\":{\"message\":\"bad audio\"}}\n\n".toByteArray(),
                "k",
            )
        }
        assertFailsWith<IOException> { parseStepAsrSse(ByteArray(0), "k") }
    }

    @Test
    fun wavPcmExtractionAndResample() {
        // 16kHz 单声道直抽。
        val pcm = ByteArray(3200) { (it % 100).toByte() }
        val wav = pcmToWavBytes(pcm, sampleRate = 16000)
        val extracted = extractWavPcm16Mono(wav, "clip.wav")
        assertEquals(16000, extracted.sampleRate)
        assertTrue(extracted.pcm.contentEquals(pcm))

        // 双声道下混取平均。
        val stereoPcm = byteArrayOf(
            0x00, 0x10, 0x00, 0x20, // L=4096 R=8192 -> 6144=0x1800
            0x00, 0xF0.toByte(), 0x00, 0xE0.toByte(), // L=-4096 R=-8192 -> -6144
        )
        val stereoWav = pcmToWavBytes(stereoPcm, sampleRate = 16000, channels = 2)
        val mono = extractWavPcm16Mono(stereoWav, "stereo.wav")
        assertEquals(4, mono.pcm.size)
        assertEquals(0x00, mono.pcm[0].toInt() and 0xFF)
        assertEquals(0x18, mono.pcm[1].toInt() and 0xFF)

        // 8 位无符号转 16 位。
        val pcm8 = byteArrayOf(128.toByte(), 255.toByte(), 0)
        val wav8 = pcmToWavBytes(pcm8, sampleRate = 8000, bitsPerSample = 8)
        val extracted8 = extractWavPcm16Mono(wav8, "clip8.wav")
        assertEquals(6, extracted8.pcm.size)
        assertEquals(0, extracted8.pcm[1].toInt(), "128 为静音中点")

        // 重采样 8k -> 16k 帧数翻倍；同率原样返回。
        val resampled = resamplePcm16Mono(ByteArray(1600), 8000, 16000)
        assertEquals(3200, resampled.size)
        assertTrue(resamplePcm16Mono(pcm, 16000, 16000).contentEquals(pcm))

        // 非 WAV / 损坏 WAV 显式报错。
        assertFailsWith<IllegalArgumentException> {
            extractWavPcm16Mono(byteArrayOf(1, 2, 3), "clip.wav")
        }
        assertFailsWith<IllegalArgumentException> {
            extractWavPcm16Mono("not a wav file at all, padding padding".toByteArray(), "clip.wav")
        }
    }

    @Test
    fun volcengineAsrFrames() {
        val initial = volcengineAsrInitialFrame("zh")
        assertEquals(0x11, initial[0].toInt() and 0xFF)
        assertEquals(0x10, initial[1].toInt() and 0xFF, "首帧 type=1 flags=0")
        assertEquals(0x11, initial[2].toInt() and 0xFF, "JSON + gzip")

        val audio = volcengineAsrAudioFrame(byteArrayOf(1, 2, 3, 4))
        assertEquals(0x20, audio[1].toInt() and 0xFF, "音频帧 type=2 flags=0")
        val last = volcengineAsrAudioFrame(ByteArray(0), last = true)
        assertEquals(0x22, last[1].toInt() and 0xFF, "末帧 flags=2")

        // 构造服务端结果帧（type=9 flags=2 末帧，JSON 无压缩）验证解码。
        val payload = "{\"result\":{\"text\":\"你好世界\"}}".toByteArray()
        val response = volcengineAsrFrame(9, 2, 1, 0, payload)
        val decoded = decodeVolcengineAsrFrame(response)
        assertEquals("你好世界", decoded.text)
        assertTrue(decoded.isLast)
        assertNull(decoded.error)

        // 错误帧 type=15 带错误码。
        val errorPayload = "bad resource".toByteArray()
        val errorFrame = byteArrayOf(0x11, 0xF0.toByte(), 0x10, 0) +
            byteArrayOf(0, 0, 0x11, 0x70) + // code 4464 占位
            byteArrayOf(
                0, 0, 0, errorPayload.size.toByte(),
            ) + errorPayload
        val decodedError = decodeVolcengineAsrFrame(errorFrame)
        assertTrue(decodedError.error.orEmpty().contains("bad resource"))
        assertTrue(decodedError.isLast)

        assertFailsWith<IOException> { decodeVolcengineAsrFrame(byteArrayOf(1, 2)) }
    }

    @Test
    fun asrFormatAndSizeRejectedBeforeRequest() {
        val dir = Files.createTempDirectory("yao-asr-extra-test")
        val mp3 = dir.resolve("clip.mp3")
        Files.write(mp3, byteArrayOf(1, 2, 3, 4))
        // deepseek / step / 实时家格式不合时发请求前显式拒绝。
        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                AsrClient().transcribeFile(defaultAsrConfig("deepseek"), mp3, "dummy")
            }
        }
        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                AsrClient().transcribeFile(defaultAsrConfig("step"), mp3, "dummy")
            }
        }
        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                AsrClient().transcribeFile(defaultAsrConfig("dashscope"), mp3, "dummy")
            }
        }
        val flac = dir.resolve("clip.flac")
        Files.write(flac, byteArrayOf(1, 2, 3, 4))
        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                AsrClient().transcribeFile(defaultAsrConfig("mimo"), flac, "dummy")
            }
        }
        // deepseek 超 8MiB 在发请求前拒绝。
        val big = dir.resolve("big.wav")
        RandomAccessFile(big.toFile(), "rw").use {
            it.setLength(8L * 1024 * 1024 + 1)
        }
        val error = assertFailsWith<IllegalArgumentException> {
            runBlocking {
                AsrClient().transcribeFile(defaultAsrConfig("deepseek"), big, "dummy")
            }
        }
        assertTrue(error.message.orEmpty().contains("DeepSeek"))
    }
}
