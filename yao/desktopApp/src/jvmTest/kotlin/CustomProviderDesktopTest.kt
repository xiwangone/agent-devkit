import FileSystemWorkspaceIO
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.providers.custom.jsonPathValue
import me.rerere.mediagen.provider.providers.custom.parseCustomTask
import me.rerere.mediagen.provider.providers.custom.renderMediaTemplate
import me.rerere.mediagen.provider.providers.custom.templateVars
import media.MediaConfig
import media.MediaConfigStore
import media.MediaTaskRegistry
import media.createMediaTools
import media.newMediaProviderSetting
import media.validatedForMediaConfig
import speech.AsrConfig
import speech.SpeechConfigStore
import speech.SpeechSettings
import speech.TtsConfig
import speech.buildAsrRequest
import speech.buildTtsRequest
import speech.defaultAsrConfig
import speech.defaultTtsConfig
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CustomProviderDesktopTest {

    @Test
    fun customTemplateRenderingEscapesAndRejectsUnknown() {
        val rendered = renderMediaTemplate(
            """{"model":"{{model}}","prompt":"{{prompt}}","n":{{count}}}""",
            mapOf("model" to "m1", "prompt" to "a \"cat\"\nline", "count" to "2"),
        )
        val obj = Json.parseToJsonElement(rendered).jsonObject
        assertEquals("m1", obj["model"].toString().trim('"'))
        assertTrue(rendered.contains("\\\"cat\\\""))
        assertFailsWith<IllegalArgumentException> {
            renderMediaTemplate("""{"x":"{{nope}}"}""", mapOf("model" to "m"))
        }
        assertFailsWith<IllegalArgumentException> {
            renderMediaTemplate("not json {{model}}", mapOf("model" to "m"))
        }
        val vars = templateVars(
            MediaGenerationModel(modelId = "v1", kind = MediaKind.VIDEO),
            MediaGenerationRequest(prompt = "海浪", durationSeconds = 5),
        )
        assertEquals("v1", vars["model"])
        assertEquals("5", vars["durationSeconds"])
    }

    @Test
    fun customTaskParsingStateMachine() {
        val setting = MediaGenerationProviderSetting.Custom(
            templateMode = "custom", pollPath = "/tasks/{taskId}",
        )
        val model = MediaGenerationModel(modelId = "v1", kind = MediaKind.VIDEO)
        val queued = parseCustomTask(
            setting, model,
            Json.parseToJsonElement("""{"id":"t1","status":"queued"}""").jsonObject,
            submitted = true,
        )
        assertEquals(MediaGenerationStatus.RUNNING, queued.status)
        assertFalse(queued.isTerminal)
        val done = parseCustomTask(
            setting, model,
            Json.parseToJsonElement(
                """{"id":"t1","status":"succeeded","data":[{"url":"https://cdn.example.com/a.mp4"}]}""",
            ).jsonObject,
            submitted = false,
        )
        assertEquals(MediaGenerationStatus.SUCCEEDED, done.status)
        assertEquals("https://cdn.example.com/a.mp4", done.outputs.single().url)
        val failed = parseCustomTask(
            setting, model,
            Json.parseToJsonElement(
                """{"id":"t1","status":"failed","error":{"message":"boom"}}""",
            ).jsonObject,
            submitted = false,
        )
        assertEquals(MediaGenerationStatus.FAILED, failed.status)
        assertEquals("boom", failed.error?.message)
        assertFailsWith<IllegalStateException> {
            parseCustomTask(
                setting, model,
                Json.parseToJsonElement("""{"foo":1}""").jsonObject,
                submitted = true,
            )
        }
        assertEquals(
            "x",
            jsonPathValue(
                Json.parseToJsonElement("""{"a":{"b":["x"]}}"""), "a.b.0",
            ).toString().trim('"'),
        )
    }

    @Test
    fun customProviderConfigRoundTripNoPlaintext() {
        val dir = Files.createTempDirectory("yao-custom-media")
        val file = dir.resolve("media.json")
        val store = MediaConfigStore(file)
        val custom = (newMediaProviderSetting(
            "custom", "我的视频", "https://video.example.com/v1", "\$\$MY_VIDEO_KEY",
        ) as MediaGenerationProviderSetting.Custom).copy(
            templateMode = "custom",
            submitPathVideo = "/gen/video",
            pollPath = "/gen/video/{taskId}",
            requestTemplate = """{"model":"{{model}}","prompt":"{{prompt}}"}""",
        )
        store.save(MediaConfig(providers = listOf(custom), selectedProviderId = custom.id.toString()))
        val text = Files.readString(file)
        assertTrue(text.contains("\$\$MY_VIDEO_KEY"))
        assertFalse(text.contains("sk-"))
        val loaded = store.load().providers.single() as MediaGenerationProviderSetting.Custom
        assertEquals("custom", loaded.templateMode)
        assertEquals("/gen/video/{taskId}", loaded.pollPath)
        // 明文密钥与坏模板在保存校验阶段拒绝
        assertFailsWith<IllegalArgumentException> {
            custom.copy(apiKey = "sk-plaintext").validatedForMediaConfig()
        }
        assertFailsWith<IllegalArgumentException> {
            custom.copy(requestTemplate = """{"x":"{{unknown}}"}""").validatedForMediaConfig()
        }
        assertFailsWith<IllegalArgumentException> {
            custom.copy(templateMode = "weird").validatedForMediaConfig()
        }
    }

    @Test
    fun taskRegistryProgressAndStatusTool() = runBlocking {
        val dir = Files.createTempDirectory("yao-media-registry")
        val registry = MediaTaskRegistry(dir.resolve("media-tasks.json"))
        registry.record("t1", "video", "自定义", "v1", "QUEUED", nowMillis = 1000)
        registry.record("t1", "video", "自定义", "v1", "RUNNING", nowMillis = 2000)
        registry.record("t1", "video", "自定义", "v1", "RUNNING", nowMillis = 3000)
        registry.record(
            "t1", "video", "自定义", "v1", "SUCCEEDED",
            files = listOf("media/a.mp4"), nowMillis = 4000,
        )
        val record = registry.find("t1")!!
        assertEquals(listOf("QUEUED", "RUNNING", "SUCCEEDED"), record.statusHistory)
        assertEquals(listOf("media/a.mp4"), record.files)

        val io = FileSystemWorkspaceIO(dir)
        val tools = createMediaTools(
            io, MediaConfigStore(dir.resolve("media.json")),
            credentialResolver = { null }, registry = registry,
        )
        assertEquals(
            listOf("image_generate", "video_generate", "media_task_status"),
            tools.map { it.name },
        )
        val statusTool = tools.first { it.name == "media_task_status" }
        val out = statusTool.execute(buildJsonObject { put("taskId", "t1") })
        val text = (out.single() as UIMessagePart.Text).text
        assertTrue(text.contains("SUCCEEDED"))
        assertTrue(text.contains("media/a.mp4"))
    }

    @Test
    fun speechCustomProviderTemplateAndNoPlaintext() {
        val tts = buildTtsRequest(
            defaultTtsConfig("custom").copy(
                baseUrl = "https://tts.example.com/v1", model = "my-tts", voice = "v9",
            ),
            "你好",
        )
        assertEquals("https://tts.example.com/v1/audio/speech", tts.url)
        assertTrue(tts.bodyJson.contains("my-tts"))
        assertTrue(tts.bodyJson.contains("v9"))
        assertEquals("Authorization", tts.authHeader)

        val asr = buildAsrRequest(
            defaultAsrConfig("custom").copy(
                baseUrl = "https://asr.example.com/v1", model = "my-asr", language = "zh",
            ),
            "clip.wav",
        )
        assertEquals("https://asr.example.com/v1/audio/transcriptions", asr.url)
        assertEquals("my-asr", asr.formFields["model"])
        assertEquals("zh", asr.formFields["language"])

        val dir = Files.createTempDirectory("yao-speech-custom")
        val file = dir.resolve("speech.json")
        val store = SpeechConfigStore(file)
        store.save(
            SpeechSettings(
                tts = TtsConfig(
                    provider = "custom", baseUrl = "https://tts.example.com/v1",
                    model = "my-tts", voice = "v9", credentialRef = "\$\$MY_TTS_KEY",
                ),
                asr = AsrConfig(
                    provider = "custom", baseUrl = "https://asr.example.com/v1",
                    model = "my-asr", credentialRef = "\$\$MY_ASR_KEY",
                ),
            ),
        )
        val text = Files.readString(file)
        assertTrue(text.contains("\$\$MY_TTS_KEY"))
        assertFalse(text.contains("sk-"))
        assertEquals("custom", store.load().tts.provider)
        assertFailsWith<IllegalArgumentException> {
            TtsConfig(provider = "custom", credentialRef = "sk-plaintext").validated()
        }
        assertFailsWith<IllegalArgumentException> {
            AsrConfig(provider = "custom", credentialRef = "sk-plaintext").validated()
        }
    }
}
