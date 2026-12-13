import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationCustomHeader
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import media.MediaConfig
import media.MediaConfigStore
import media.createMediaTools
import media.listMediaArtifacts
import media.mediaOutputRelativePath
import media.newMediaProviderSetting
import media.pickModel
import media.pickProvider
import media.resolveMediaSetting
import media.scrubSecret
import media.validateMediaParams
import java.nio.file.Files
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MediaDesktopTest {

    @Test
    fun imageParamBoundaries() {
        validateMediaParams(MediaKind.IMAGE, "一只猫", count = 1, resolution = "1536x1024")
        validateMediaParams(MediaKind.IMAGE, "一只猫", count = 10, resolution = "2K")
        validateMediaParams(MediaKind.IMAGE, "一只猫", resolution = "auto", aspectRatio = "16:9")
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.IMAGE, " ", count = 1)
        }
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.IMAGE, "猫", count = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.IMAGE, "猫", count = 11)
        }
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.IMAGE, "猫", resolution = "32x32")
        }
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.IMAGE, "猫", resolution = "9000x100")
        }
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.IMAGE, "猫", resolution = "big")
        }
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.IMAGE, "猫", aspectRatio = "16-9")
        }
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.IMAGE, "猫", durationSeconds = 5)
        }
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.IMAGE, "猫", seed = -1)
        }
    }

    @Test
    fun videoParamBoundaries() {
        validateMediaParams(
            MediaKind.VIDEO, "海浪", count = 1, resolution = "1080p",
            aspectRatio = "9:16", durationSeconds = 5,
        )
        validateMediaParams(MediaKind.VIDEO, "海浪", durationSeconds = -1)
        validateMediaParams(MediaKind.VIDEO, "海浪", durationSeconds = 600)
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.VIDEO, "海浪", count = 2)
        }
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.VIDEO, "海浪", durationSeconds = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.VIDEO, "海浪", durationSeconds = 601)
        }
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.VIDEO, "海浪", durationSeconds = -2)
        }
        assertFailsWith<IllegalArgumentException> {
            validateMediaParams(MediaKind.VIDEO, "海浪", resolution = "auto")
        }
    }

    @Test
    fun configRoundTrip() {
        val dir = Files.createTempDirectory("yao-media-config")
        val store = MediaConfigStore(dir.resolve("media.json"))
        assertEquals(MediaConfig(), store.load())

        val openai = newMediaProviderSetting(
            "openai", "网关", "https://example.com/v1", "\$\$MEDIA_KEY",
        )
        val aliyun = newMediaProviderSetting(
            "aliyun", "百炼", "", "\$\$DASHSCOPE_KEY", workspaceId = "ws-123",
        )
        val config = MediaConfig(
            providers = listOf(openai, aliyun),
            selectedProviderId = aliyun.id.toString(),
            defaultImageModelId = "wan2.7-image-pro",
            defaultVideoModelId = "wan3.0-video",
            defaultImageSize = "1536x1024",
            defaultVideoResolution = "1080p",
            defaultAspectRatio = "16:9",
            defaultDurationSeconds = 5,
        )
        store.save(config)
        val loaded = store.load()
        assertEquals(config, loaded)
        val text = Files.readString(dir.resolve("media.json"))
        assertTrue(text.contains("\$\$MEDIA_KEY"))
        assertTrue(text.contains("ws-123"))
    }

    @Test
    fun plaintextSecretsRejected() {
        val dir = Files.createTempDirectory("yao-media-plain")
        val store = MediaConfigStore(dir.resolve("media.json"))
        val plain = MediaGenerationProviderSetting.OpenAI(apiKey = "sk-plain-secret")
        assertFailsWith<IllegalArgumentException> {
            store.save(MediaConfig(providers = listOf(plain)))
        }
        assertTrue(!Files.exists(dir.resolve("media.json")))

        val headerPlain = MediaGenerationProviderSetting.OpenAI(
            apiKey = "\$\$MEDIA_KEY",
            customHeaders = listOf(MediaGenerationCustomHeader("Authorization", "Bearer plain")),
        )
        assertFailsWith<IllegalArgumentException> {
            store.save(MediaConfig(providers = listOf(headerPlain)))
        }

        val httpRemote = MediaGenerationProviderSetting.OpenAI(
            apiKey = "\$\$MEDIA_KEY",
            baseUrl = "http://example.com/v1",
        )
        assertFailsWith<IllegalArgumentException> {
            store.save(MediaConfig(providers = listOf(httpRemote)))
        }

        // 本地 http 与非敏感自定义头放行
        val local = MediaGenerationProviderSetting.OpenAI(
            apiKey = "\$\$MEDIA_KEY",
            baseUrl = "http://localhost:8080/v1",
            customHeaders = listOf(MediaGenerationCustomHeader("X-Trace", "on")),
        )
        store.save(MediaConfig(providers = listOf(local)))
        assertEquals(1, store.load().providers.size)
    }

    @Test
    fun corruptConfigBacksUpAndFallsBack() {
        val dir = Files.createTempDirectory("yao-media-corrupt")
        val file = dir.resolve("media.json")
        Files.writeString(file, "{not json")
        assertEquals(emptyList(), MediaConfigStore(file).load().providers)
        val backups = Files.list(dir).use { stream ->
            stream.filter { it.fileName.toString().contains(".corrupt-") }.toList()
        }
        assertEquals(1, backups.size)
        assertEquals("{not json", Files.readString(backups[0]))
    }

    @Test
    fun outputPathGeneration() {
        val zone = ZoneId.of("Asia/Shanghai")
        val millis = java.time.ZonedDateTime.of(2026, 12, 13, 20, 30, 5, 0, zone)
            .toInstant().toEpochMilli()
        assertEquals(
            "media/20261213-203005-task-abcdef-1.png",
            mediaOutputRelativePath(MediaKind.IMAGE, "task-abc/def", 0, "image/png", null, millis, zone),
        )
        assertEquals(
            "media/20261213-203005-xyz-2.mp4",
            mediaOutputRelativePath(
                MediaKind.VIDEO, "xyz", 1, "video/mp4",
                "https://cdn.example.com/a.mov?sig=1", millis, zone,
            ),
        )
        assertEquals(
            "media/20261213-203005-xyz-1.webm",
            mediaOutputRelativePath(
                MediaKind.VIDEO, "xyz", 0, "application/octet-stream",
                "https://cdn.example.com/a.webm?sig=1", millis, zone,
            ),
        )
        assertEquals(
            "media/20261213-203005-task-1.jpg",
            mediaOutputRelativePath(MediaKind.IMAGE, "///", 0, "image/jpeg", null, millis, zone),
        )
    }

    @Test
    fun providerAndModelSelection() {
        val minimax = newMediaProviderSetting("minimax", "MiniMax", "", "\$\$MM_KEY")
        val openai = newMediaProviderSetting("openai", "网关", "", "\$\$MEDIA_KEY")
        val config = MediaConfig(
            providers = listOf(minimax, openai),
            selectedProviderId = minimax.id.toString(),
            defaultImageModelId = "custom-image-model",
        )
        // 选中项不支持图像时回退到支持图像的供应商
        assertEquals("网关", config.pickProvider(MediaKind.IMAGE).name)
        assertEquals("MiniMax", config.pickProvider(MediaKind.VIDEO).name)
        assertEquals("网关", config.pickProvider(MediaKind.VIDEO, "网关").name)
        assertFailsWith<IllegalArgumentException> {
            config.pickProvider(MediaKind.IMAGE, "不存在的")
        }
        assertFailsWith<IllegalStateException> {
            MediaConfig().pickProvider(MediaKind.IMAGE)
        }
        // 默认模型不在列表里也按名下发，不静默换模型
        assertEquals(
            "custom-image-model",
            config.pickModel(openai, MediaKind.IMAGE).modelId,
        )
        assertEquals(
            "MiniMax-H3",
            config.pickModel(minimax, MediaKind.VIDEO).modelId,
        )
        val withModel = openai.copyProvider(
            models = listOf(MediaGenerationModel("m1", MediaKind.IMAGE)),
        )
        assertEquals("m1", MediaConfig().pickModel(withModel, MediaKind.IMAGE).modelId)
    }

    @Test
    fun credentialResolutionAndScrub() {
        val setting = newMediaProviderSetting("openai", "网关", "", "\$\$MEDIA_KEY")
        val runtime = resolveMediaSetting(setting) { name ->
            if (name == "MEDIA_KEY") "resolved-value" else null
        }
        assertEquals("resolved-value", runtime.apiKey)
        assertEquals("\$\$MEDIA_KEY", setting.apiKey)
        assertFailsWith<IllegalStateException> {
            resolveMediaSetting(setting) { null }
        }
        val noRef = newMediaProviderSetting("openai", "网关", "", "")
        assertFailsWith<IllegalArgumentException> {
            resolveMediaSetting(noRef) { "x" }
        }
        assertEquals("key is *** ok", scrubSecret("key is resolved-value ok", "resolved-value"))
        assertEquals("unchanged", scrubSecret("unchanged", null))
    }

    @Test
    fun toolsRequireApprovalAndFailVisiblyWithoutConfig() = runBlocking {
        val root = Files.createTempDirectory("yao-media-tools")
        val io = FileSystemWorkspaceIO(root)
        val store = MediaConfigStore(root.resolve(".yao/media.json"))
        val tools = createMediaTools(io, store, credentialResolver = { null })
        assertEquals(
            listOf("image_generate", "video_generate", "media_task_status"),
            tools.map { it.name },
        )
        val input = buildJsonObject { put("prompt", "一只猫") }
        for (tool in tools.filter { it.name != "media_task_status" }) {
            assertTrue(tool.needsApproval(input), "${tool.name} 须走审批")
            val result = tool.execute(input)
            val text = (result.single() as UIMessagePart.Text).text
            val payload = Json.parseToJsonElement(text) as JsonObject
            assertTrue(payload.containsKey("error"), "无配置时应可见报错: $text")
            assertTrue(text.contains("媒体供应商"), text)
        }
    }

    @Test
    fun artifactListing() {
        val root = Files.createTempDirectory("yao-media-artifacts")
        assertTrue(listMediaArtifacts(root).isEmpty())
        val dir = Files.createDirectories(root.resolve("media"))
        Files.write(dir.resolve("a.png"), byteArrayOf(1, 2, 3))
        Files.write(dir.resolve("b.mp4"), byteArrayOf(1))
        val artifacts = listMediaArtifacts(root)
        assertEquals(2, artifacts.size)
        assertTrue(artifacts.all { it.relativePath.startsWith("media/") })
        assertEquals(3L, artifacts.first { it.relativePath == "media/a.png" }.sizeBytes)
    }
}
