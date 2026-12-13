import FileSystemWorkspaceIO
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.providers.custom.joinMappingPath
import me.rerere.mediagen.provider.providers.custom.jsonPathValues
import me.rerere.mediagen.provider.providers.custom.parseCustomTask
import me.rerere.mediagen.provider.providers.custom.renderMediaTemplate
import me.rerere.mediagen.provider.providers.custom.resolveOutputUrl
import me.rerere.mediagen.provider.providers.custom.retryCustomPoll
import me.rerere.mediagen.provider.providers.custom.splitMappingPath
import me.rerere.mediagen.provider.providers.custom.templateVars
import media.MediaConfigStore
import media.MediaTaskRegistry
import media.createMediaTools
import media.isLocalHttpBaseUrl
import media.mediaBatchStatus
import media.mediaResultPreviewParts
import media.newMediaProviderSetting
import media.resolveMediaSetting
import media.scrubSecret
import media.validatedForMediaConfig
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaReviewFixDesktopTest {

    private fun customSetting() = MediaGenerationProviderSetting.Custom(
        templateMode = "custom",
        baseUrl = "https://api.example.com/v1",
        pollPath = "/tasks/{taskId}",
    )

    private val imageModel = MediaGenerationModel(modelId = "img1", kind = MediaKind.IMAGE)

    @Test
    fun templateMissingOptionalOmitsInsteadOfZero() {
        val vars = templateVars(imageModel, MediaGenerationRequest(prompt = "猫", count = 2))
        assertNull(vars["seed"])
        assertNull(vars["durationSeconds"])
        val rendered = renderMediaTemplate(
            """{"model":"{{model}}","prompt":"{{prompt}}","n":{{count}},"seed":{{seed}},"duration":{{durationSeconds}},"size":"{{size}}"}""",
            vars,
        )
        val obj = Json.parseToJsonElement(rendered).jsonObject
        assertFalse(obj.containsKey("seed"), rendered)
        assertFalse(obj.containsKey("duration"), rendered)
        assertFalse(obj.containsKey("size"), rendered)
        assertFalse(rendered.contains(":0"), rendered)
        // 首字段/尾字段省略后逗号仍合法
        val head = renderMediaTemplate(
            """{"seed":{{seed}},"prompt":"{{prompt}}"}""", vars,
        )
        assertEquals(setOf("prompt"), Json.parseToJsonElement(head).jsonObject.keys)
        // 数组元素缺失写 null，字符串内嵌缺失写空串
        val embedded = renderMediaTemplate(
            """{"arr":[{{seed}}],"label":"s{{seed}}x","prompt":"{{prompt}}"}""", vars,
        )
        assertTrue(embedded.contains("[null]"), embedded)
        assertTrue(embedded.contains("\"sx\""), embedded)
        // 有值时照常发送
        val withSeed = templateVars(
            imageModel, MediaGenerationRequest(prompt = "猫", seed = 42),
        )
        assertTrue(
            renderMediaTemplate("""{"seed":{{seed}},"prompt":"{{prompt}}"}""", withSeed)
                .contains("\"seed\":42"),
        )
    }

    @Test
    fun templateUnquotedTextPlaceholderRejected() {
        val vars = templateVars(imageModel, MediaGenerationRequest(prompt = "猫"))
        assertFailsWith<IllegalArgumentException> {
            renderMediaTemplate("""{"prompt":{{prompt}}}""", vars)
        }
        assertFailsWith<IllegalArgumentException> {
            renderMediaTemplate("""{"model":{{model}},"prompt":"{{prompt}}"}""", vars)
        }
        // 保存试渲染同样拒绝裸写 prompt
        assertFailsWith<IllegalArgumentException> {
            customSetting().copy(
                apiKey = "\$\$KEY",
                requestTemplate = """{"prompt":{{prompt}}}""",
            ).validatedForMediaConfig()
        }
        // 裸写数值占位符的值夹带结构字符也拒绝
        assertFailsWith<IllegalArgumentException> {
            renderMediaTemplate(
                """{"n":{{count}},"prompt":"{{prompt}}"}""",
                mapOf("count" to "1,\"x\":2", "prompt" to "猫"),
            )
        }
    }

    @Test
    fun pollMissingTaskIdUsesKnownIdAndSubmitStillChecks() {
        val setting = customSetting()
        val running = parseCustomTask(
            setting, imageModel,
            Json.parseToJsonElement("""{"status":"running"}""").jsonObject,
            submitted = false, knownTaskId = "t-known",
        )
        assertEquals("t-known", running.id)
        assertEquals(MediaGenerationStatus.RUNNING, running.status)
        val unknown = parseCustomTask(
            setting, imageModel,
            Json.parseToJsonElement("""{"foo":1}""").jsonObject,
            submitted = false, knownTaskId = "t-known",
        )
        assertEquals("t-known", unknown.id)
        assertEquals(MediaGenerationStatus.UNKNOWN, unknown.status)
        // 提交时无 id 无产物仍显式报错
        assertFailsWith<IllegalStateException> {
            parseCustomTask(
                setting, imageModel,
                Json.parseToJsonElement("""{"status":"queued"}""").jsonObject,
                submitted = true,
            )
        }
    }

    @Test
    fun pollRetriesThreeTimesThenGivesUp() = runBlocking {
        var attempts = 0
        val ok = retryCustomPoll(delayMillis = { 0 }) {
            attempts++
            if (attempts < 3) throw IllegalStateException("boom$attempts")
            "done"
        }
        assertEquals("done", ok)
        assertEquals(3, attempts)
        var failures = 0
        assertFailsWith<IllegalStateException> {
            retryCustomPoll(delayMillis = { 0 }) {
                failures++
                throw IllegalStateException("always")
            }
        }
        assertEquals(3, failures)
    }

    @Test
    fun multiOutputExpansionPartialAndRelativeUrl() {
        val setting = customSetting()
        val body = Json.parseToJsonElement(
            """{"id":"t1","status":"succeeded","data":[
                {"url":"https://cdn.example.com/a.png"},
                {"url":"/files/b.png"},
                {"url":"files/c.png"}]}""",
        ).jsonObject
        // 默认 data.0.url 展开多图，相对地址用 baseUrl 补全
        val multi = parseCustomTask(
            setting, imageModel, body, submitted = true, expectedCount = 3,
        )
        assertEquals(
            listOf(
                "https://cdn.example.com/a.png",
                "https://api.example.com/files/b.png",
                "https://api.example.com/v1/files/c.png",
            ),
            multi.outputs.map { it.url },
        )
        assertFalse(multi.metadata.containsKey("partial"))
        // data.*.url 显式通配同样展开
        assertEquals(3, jsonPathValues(body, "data.*.url").size)
        assertEquals(3, jsonPathValues(body, "data.url").size)
        // 只拿到一张但请求三张：标注 partial，不冒充齐全
        val single = parseCustomTask(
            setting, imageModel,
            Json.parseToJsonElement(
                """{"id":"t2","status":"succeeded","data":[{"url":"https://cdn.example.com/a.png"}]}""",
            ).jsonObject,
            submitted = true, expectedCount = 3,
        )
        assertEquals(1, single.outputs.size)
        assertTrue(single.metadata.toString().contains("\"partial\":true"))
        assertTrue(single.metadata.toString().contains("\"expectedCount\":3"))
        assertEquals(
            "https://api.example.com/v1/x.png",
            resolveOutputUrl("https://api.example.com/v1", "x.png"),
        )
    }

    @Test
    fun separateSubmitPollMapping() {
        assertEquals("a" to "b", splitMappingPath("a|b"))
        assertEquals("a" to "a", splitMappingPath("a"))
        assertEquals("a", joinMappingPath("a", ""))
        assertEquals("a", joinMappingPath("a", "a"))
        assertEquals("a|b", joinMappingPath("a", "b"))
        val setting = customSetting().copy(
            taskIdPath = "task.id|id",
            statusPath = "state|status",
            outputUrlPath = "result.url|data.0.url",
        )
        val submitted = parseCustomTask(
            setting, imageModel,
            Json.parseToJsonElement("""{"task":{"id":"t9"},"state":"queued"}""").jsonObject,
            submitted = true,
        )
        assertEquals("t9", submitted.id)
        val polled = parseCustomTask(
            setting, imageModel,
            Json.parseToJsonElement(
                """{"status":"succeeded","data":[{"url":"https://cdn.example.com/a.png"}]}""",
            ).jsonObject,
            submitted = false, knownTaskId = "t9",
        )
        assertEquals("t9", polled.id)
        assertEquals(MediaGenerationStatus.SUCCEEDED, polled.status)
        assertEquals(1, polled.outputs.size)
    }

    @Test
    fun scrubAndLocalNoCredential() {
        assertEquals(
            "Authorization: Bearer *** failed",
            scrubSecret("Authorization: Bearer abc.def-123 failed", null),
        )
        assertFalse(scrubSecret("api_key=sekrit-value oops", null).contains("sekrit-value"))
        assertEquals("key is ***", scrubSecret("key is resolved", "resolved"))
        assertTrue(isLocalHttpBaseUrl("http://localhost:8080/v1"))
        assertTrue(isLocalHttpBaseUrl("http://127.0.0.1:11434/v1"))
        assertFalse(isLocalHttpBaseUrl("http://example.com/v1"))
        assertFalse(isLocalHttpBaseUrl("https://localhost:8080/v1"))
        val local = newMediaProviderSetting("custom", "本机", "http://localhost:8080/v1", "")
        assertEquals("", resolveMediaSetting(local) { null }.apiKey)
        val remote = newMediaProviderSetting("custom", "远端", "https://example.com/v1", "")
        assertFailsWith<IllegalArgumentException> {
            resolveMediaSetting(remote) { null }
        }
    }

    @Test
    fun batchStatusAllFailedIsFailed() {
        assertEquals("failed", mediaBatchStatus(0, 0, 3))
        assertEquals("succeeded", mediaBatchStatus(3, 0, 3))
        assertEquals("partial", mediaBatchStatus(1, 0, 3))
        assertEquals("partial", mediaBatchStatus(0, 1, 3))
    }

    @Test
    fun videoPreviewIsTextPlaceholder() {
        val parts = mediaResultPreviewParts(
            MediaKind.VIDEO, listOf("media/a.mp4"),
        ) { "file:///tmp/$it" }
        assertTrue(parts.single() is UIMessagePart.Text)
        assertTrue((parts.single() as UIMessagePart.Text).text.contains("media/a.mp4"))
        assertFalse(parts.any { it is UIMessagePart.Video })
        val images = mediaResultPreviewParts(
            MediaKind.IMAGE, listOf("media/a.png"),
        ) { "file:///tmp/$it" }
        assertTrue(images.single() is UIMessagePart.Image)
    }

    @Test
    fun batchValidationAndSchema() = runBlocking {
        val root = Files.createTempDirectory("yao-media-batch")
        val io = FileSystemWorkspaceIO(root)
        val registry = MediaTaskRegistry(root.resolve(".yao/media-tasks.json"))
        val tools = createMediaTools(
            io, MediaConfigStore(root.resolve(".yao/media.json")),
            credentialResolver = { null }, registry = registry,
        )
        val image = tools.first { it.name == "image_generate" }
        val video = tools.first { it.name == "video_generate" }
        // schema: prompt 非 required（prompts 二选一），视频也有 prompts
        for (tool in listOf(image, video)) {
            val params = tool.parameters() as me.rerere.ai.core.InputSchema.Obj
            assertTrue(params.required.isNullOrEmpty(), "${tool.name} required 应为空")
            assertTrue(params.properties.containsKey("prompts"))
            assertTrue(params.properties.containsKey("prompt"))
        }
        suspend fun textOf(tool: me.rerere.ai.core.Tool, input: kotlinx.serialization.json.JsonObject): String =
            (tool.execute(input).first() as UIMessagePart.Text).text
        // prompt 与 prompts 同给：显式 error
        val both = textOf(image, buildJsonObject {
            put("prompt", "猫")
            put("prompts", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("狗")) })
        })
        assertTrue(both.contains("\"error\"") && both.contains("二选一"), both)
        // 超 10 条：error 结果而非抛异常
        val tooMany = textOf(image, buildJsonObject {
            put("prompts", buildJsonArray {
                repeat(11) { add(kotlinx.serialization.json.JsonPrimitive("p$it")) }
            })
        })
        assertTrue(tooMany.contains("\"error\"") && tooMany.contains("上限"), tooMany)
        // 批量全败（无供应商配置）：status=failed 不是 partial
        val allFailed = textOf(image, buildJsonObject {
            put("prompts", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("猫"))
                add(kotlinx.serialization.json.JsonPrimitive("狗"))
            })
        })
        val payload = Json.parseToJsonElement(allFailed).jsonObject
        assertEquals("\"failed\"", payload["status"].toString())
        assertEquals("2", payload["failed"].toString())
        // media_task_status: 普通查询不审批，refresh/redownload 审批；未知任务续查显式 error
        val status = tools.first { it.name == "media_task_status" }
        assertFalse(status.needsApproval(buildJsonObject { put("taskId", "t1") }))
        assertTrue(status.needsApproval(buildJsonObject {
            put("taskId", "t1"); put("refresh", true)
        }))
        assertTrue(status.needsApproval(buildJsonObject {
            put("taskId", "t1"); put("redownload", true)
        }))
        val unknown = textOf(status, buildJsonObject {
            put("taskId", "nope"); put("refresh", true)
        })
        assertTrue(unknown.contains("\"error\"") && unknown.contains("未找到"), unknown)
    }
}
