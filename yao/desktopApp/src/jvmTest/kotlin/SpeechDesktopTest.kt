import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import speech.AsrConfig
import speech.AsrClient
import speech.MAX_ASR_FILE_BYTES
import speech.SpeechConfigStore
import speech.SpeechSettings
import speech.TtsClient
import speech.TtsConfig
import speech.buildAsrRequest
import speech.buildTtsRequest
import speech.defaultAsrConfig
import speech.defaultTtsConfig
import speech.pcmToWavBytes
import speech.recordWav
import speech.sniffAudioFormat
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpeechDesktopTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun ttsOpenAiCompatibleRequest() {
        val spec = buildTtsRequest(TtsConfig(), "你好，世界")
        assertEquals("https://api.openai.com/v1/audio/speech", spec.url)
        assertEquals("Authorization", spec.authHeader)
        assertEquals("Bearer ", spec.authPrefix)
        // 请求描述不含密钥值，可安全打印。
        assertFalse(spec.headers.values.any { it.contains("sk-") })
        assertFalse(spec.bodyJson.contains("sk-"))
        val body = json.parseToJsonElement(spec.bodyJson).jsonObject
        assertEquals("gpt-4o-mini-tts", body["model"]?.jsonPrimitive?.content)
        assertEquals("你好，世界", body["input"]?.jsonPrimitive?.content)
        assertEquals("alloy", body["voice"]?.jsonPrimitive?.content)
        assertEquals("mp3", body["response_format"]?.jsonPrimitive?.content)

        // groq / xai 走同一兼容形态，只换地址与模型。
        val groq = buildTtsRequest(defaultTtsConfig("groq"), "hi")
        assertEquals("https://api.groq.com/openai/v1/audio/speech", groq.url)
        val xai = buildTtsRequest(defaultTtsConfig("xai"), "hi")
        assertEquals("https://api.x.ai/v1/audio/speech", xai.url)
        assertFalse(xai.bodyJson.contains("\"model\""), "xai 未填模型时不应下发空 model")
    }

    @Test
    fun ttsGeminiMinimaxElevenLabsRequests() {
        val gemini = buildTtsRequest(defaultTtsConfig("gemini"), "你好")
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta" +
                "/models/gemini-2.5-flash-preview-tts:generateContent",
            gemini.url,
        )
        assertEquals("x-goog-api-key", gemini.authHeader)
        assertEquals("", gemini.authPrefix)
        assertTrue(gemini.bodyJson.contains("\"AUDIO\""))
        assertTrue(gemini.bodyJson.contains("\"voiceName\":\"Kore\""))
        assertTrue(gemini.bodyJson.contains("你好"))

        val minimax = buildTtsRequest(defaultTtsConfig("minimax"), "你好")
        assertEquals("https://api.minimaxi.com/v1/t2a_v2", minimax.url)
        assertEquals("Authorization", minimax.authHeader)
        val mmBody = json.parseToJsonElement(minimax.bodyJson).jsonObject
        assertEquals("speech-2.8-hd", mmBody["model"]?.jsonPrimitive?.content)
        assertEquals("hex", mmBody["output_format"]?.jsonPrimitive?.content)
        assertEquals(
            "female-shaonv",
            mmBody["voice_setting"]?.jsonObject?.get("voice_id")?.jsonPrimitive?.content,
        )

        val eleven = buildTtsRequest(defaultTtsConfig("elevenlabs"), "hello")
        assertEquals(
            "https://api.elevenlabs.io/v1/text-to-speech/JBFqnCBsd6RMkjVDRZzb" +
                "?output_format=mp3_44100_128",
            eleven.url,
        )
        assertEquals("xi-api-key", eleven.authHeader)
        val elBody = json.parseToJsonElement(eleven.bodyJson).jsonObject
        assertEquals("eleven_multilingual_v2", elBody["model_id"]?.jsonPrimitive?.content)
        assertEquals("hello", elBody["text"]?.jsonPrimitive?.content)
        // baseUrl 已带 /v1 时不重复拼接。
        val elevenV1 = buildTtsRequest(
            defaultTtsConfig("elevenlabs").copy(baseUrl = "https://api.elevenlabs.io/v1"),
            "hello",
        )
        assertTrue(elevenV1.url.startsWith("https://api.elevenlabs.io/v1/text-to-speech/"))
    }

    @Test
    fun ttsAllProvidersConnected() {
        // 0.8.0 起全部 TTS 家已接通；system 走本地合成，构造入口显式指引。
        for (provider in listOf("fish", "step", "qwen", "deepseek", "mimo", "volcengine")) {
            val spec = buildTtsRequest(defaultTtsConfig(provider), "你好")
            assertTrue(spec.url.startsWith("http"), "$provider 请求地址应为 http: ${spec.url}")
        }
        val error = assertFailsWith<UnsupportedOperationException> {
            buildTtsRequest(defaultTtsConfig("system"), "你好")
        }
        assertTrue(error.message.orEmpty().contains("system"))
        assertFailsWith<IllegalArgumentException> {
            buildTtsRequest(TtsConfig(provider = "nope"), "你好")
        }
        assertFailsWith<IllegalArgumentException> { buildTtsRequest(TtsConfig(), "  ") }
    }

    @Test
    fun asrOpenAiCompatibleRequest() {
        val spec = buildAsrRequest(AsrConfig(language = "zh"), "clip.wav")
        assertEquals("https://api.openai.com/v1/audio/transcriptions", spec.url)
        assertEquals("Authorization", spec.authHeader)
        assertEquals("Bearer ", spec.authPrefix)
        assertEquals("file", spec.fileField)
        assertEquals("clip.wav", spec.fileName)
        assertEquals("whisper-1", spec.formFields["model"])
        assertEquals("zh", spec.formFields["language"])
        assertEquals("json", spec.formFields["response_format"])
        assertFalse(spec.headers.values.any { it.contains("sk-") })

        // language 留空时不下发，交服务端自动判断。
        val auto = buildAsrRequest(AsrConfig(), "clip.mp3")
        assertFalse(auto.formFields.containsKey("language"))

        val groq = buildAsrRequest(defaultAsrConfig("groq"), "clip.wav")
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", groq.url)
    }

    @Test
    fun asrAllProvidersConnectedWithTransportGuidance() {
        // 0.8.0 起全部 ASR 家已接通；JSON/WS 家经 multipart 构造入口时显式指引正确入口。
        for (provider in listOf("openai_realtime", "dashscope", "volcengine", "mimo", "step")) {
            val error = assertFailsWith<UnsupportedOperationException> {
                buildAsrRequest(defaultAsrConfig(provider), "clip.wav")
            }
            assertTrue(error.message.orEmpty().contains(provider), "报错须点名 provider: $provider")
            assertFalse(error.message.orEmpty().contains("未接通"), "$provider 已接通，不应报未接")
        }
        val spec = buildAsrRequest(defaultAsrConfig("deepseek"), "clip.wav")
        assertTrue(spec.url.endsWith("/v1/tools/asr"))
    }

    @Test
    fun speechConfigRoundTripAndValidation() {
        val dir = Files.createTempDirectory("yao-speech-test")
        val file = dir.resolve(".yao/speech.json")
        val store = SpeechConfigStore(file)
        assertEquals(SpeechSettings(), store.load(), "文件不存在应回退默认")

        val settings = SpeechSettings(
            tts = defaultTtsConfig("minimax"),
            asr = AsrConfig(language = "zh"),
            autoReadAloud = true,
        )
        store.save(settings)
        assertEquals(settings, store.load())
        val onDisk = Files.readString(file)
        assertTrue(onDisk.contains("\$\$MINIMAX_API_KEY"))
        assertFalse(onDisk.contains("sk-"))

        // 明文密钥拒绝落盘。
        assertFailsWith<IllegalArgumentException> {
            store.save(SpeechSettings(tts = TtsConfig(credentialRef = "sk-plaintext")))
        }
        assertFailsWith<IllegalArgumentException> {
            AsrConfig(credentialRef = "plaintext").validated()
        }
        // 非本地 http 拒绝，localhost http 放行。
        assertFailsWith<IllegalArgumentException> {
            TtsConfig(baseUrl = "http://api.example.com/v1").validated()
        }
        assertEquals(
            "http://localhost:8080/v1",
            TtsConfig(baseUrl = "http://localhost:8080/v1/").validated().baseUrl,
        )
        // 默认引用形如 \$\$NAME。
        assertEquals("\$\$OPENAI_API_KEY", TtsConfig().credentialRef)
        assertEquals("\$\$OPENAI_API_KEY", AsrConfig().credentialRef)
    }

    @Test
    fun speechConfigCorruptFallsBackWithBackup() {
        val dir = Files.createTempDirectory("yao-speech-corrupt")
        val file = dir.resolve("speech.json")
        Files.writeString(file, "{这不是合法 JSON")
        val store = SpeechConfigStore(file)
        assertEquals(SpeechSettings(), store.load(), "损坏应回退默认配置")
        val backups = Files.list(dir).use { stream ->
            stream.filter { it.fileName.toString().contains(".corrupt-") }.toList()
        }
        assertEquals(1, backups.size, "损坏原件应被备份留存")
        assertEquals("{这不是合法 JSON", Files.readString(backups.single()))
        // 备份后可正常保存新配置。
        store.save(SpeechSettings(autoReadAloud = true))
        assertTrue(store.load().autoReadAloud)
    }

    @Test
    fun asrOversizeAndMissingFileRejectedBeforeRequest() {
        val dir = Files.createTempDirectory("yao-asr-test")
        val big = dir.resolve("big.wav")
        RandomAccessFile(big.toFile(), "rw").use { it.setLength(MAX_ASR_FILE_BYTES + 1) }
        val error = assertFailsWith<IllegalArgumentException> {
            runBlocking { AsrClient().transcribeFile(AsrConfig(), big, "dummy") }
        }
        assertTrue(error.message.orEmpty().contains("过大"))

        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                AsrClient().transcribeFile(AsrConfig(), dir.resolve("missing.wav"), "dummy")
            }
        }
        val empty = dir.resolve("empty.wav")
        Files.write(empty, ByteArray(0))
        assertFailsWith<IllegalArgumentException> {
            runBlocking { AsrClient().transcribeFile(AsrConfig(), empty, "dummy") }
        }
        val weird = dir.resolve("clip.xyz")
        Files.write(weird, byteArrayOf(1, 2, 3))
        assertFailsWith<IllegalArgumentException> {
            runBlocking { AsrClient().transcribeFile(AsrConfig(), weird, "dummy") }
        }
    }

    @Test
    fun wavEncodingAndFormatSniffing() {
        val pcm = ByteArray(3200) // 16kHz/16bit/单声道 0.1 秒
        val wav = pcmToWavBytes(pcm, sampleRate = 16000)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav.copyOfRange(0, 4), Charsets.US_ASCII))
        assertEquals("WAVE", String(wav.copyOfRange(8, 12), Charsets.US_ASCII))
        assertEquals("wav", sniffAudioFormat(wav))
        assertEquals("mp3", sniffAudioFormat("ID3".toByteArray() + ByteArray(16)))
        assertEquals(null, sniffAudioFormat(byteArrayOf(1, 2, 3)))
        assertFailsWith<IllegalArgumentException> { recordWav(50) }
        assertFailsWith<IllegalArgumentException> { recordWav(600_001) }
    }
}
