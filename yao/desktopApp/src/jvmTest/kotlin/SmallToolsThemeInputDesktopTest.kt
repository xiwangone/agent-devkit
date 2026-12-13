import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import smalltools.OcrConfig
import smalltools.OcrRoute
import smalltools.SmallToolsSettings
import smalltools.SmallToolsStore
import smalltools.TranslateConfig
import smalltools.buildOcrRequest
import smalltools.buildTranslateRequest
import smalltools.createSmallTools
import smalltools.decideOcrRoute
import smalltools.normalizeLanguage
import smalltools.ocrMimeType
import smalltools.parseChatTextResponse
import smalltools.probeTesseract
import ui.THEME_PRESETS
import ui.ThemeBook
import ui.ThemeStore
import ui.YaoTheme
import ui.applyAtCompletion
import ui.colorToHex
import ui.contrastRatio
import ui.exportThemeJson
import ui.extractAtReferences
import ui.fileCompletionCandidates
import ui.parseHexColor
import ui.parseSlashCommand
import ui.parseThemeImport
import ui.parseTranslateArgs
import ui.resolveTheme
import ui.shouldAttachPastedImage
import ui.themeColorScheme
import ui.trailingAtQuery
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmallToolsThemeInputDesktopTest {

    @Test
    fun translateRequestConstruction() {
        val request = buildTranslateRequest(
            "https://api.example.com/v1/", "model-x", "你好 %1\$s", "English",
        )
        assertEquals("https://api.example.com/v1/chat/completions", request.url)
        assertTrue(request.bodyJson.contains("\"model\":\"model-x\""))
        assertTrue(request.bodyJson.contains("你好 %1\$s"))
        assertTrue(request.bodyJson.contains("English"))
        assertTrue(request.bodyJson.contains("只输出译文"))
        // 请求描述不含密钥形态
        assertTrue(!request.bodyJson.contains("Bearer"))
        assertEquals("en", normalizeLanguage("英语"))
        assertEquals("ja", normalizeLanguage("日本語"))
        assertEquals("zh", normalizeLanguage(""))
        assertFailsWith<IllegalArgumentException> {
            buildTranslateRequest("https://x.example.com", "m", " ", "en")
        }
        assertFailsWith<IllegalArgumentException> {
            buildTranslateRequest("https://x.example.com", "", "hi", "en")
        }
    }

    @Test
    fun translateConfigValidation() {
        // 自定义服务：https 必需、明文密钥拒绝、凭证引用通过
        assertFailsWith<IllegalArgumentException> {
            TranslateConfig(mode = "custom", baseUrl = "http://api.example.com").validated()
        }
        val local = TranslateConfig(
            mode = "custom", baseUrl = "http://127.0.0.1:11434/v1",
            model = "m", credentialRef = "",
        ).validated()
        assertEquals("http://127.0.0.1:11434/v1", local.baseUrl)
        assertFailsWith<IllegalArgumentException> {
            TranslateConfig(mode = "custom", baseUrl = "https://api.example.com", credentialRef = "sk-plain")
                .validated()
        }
        val ok = TranslateConfig(
            mode = "custom", baseUrl = "https://api.example.com/",
            credentialRef = "\$\$TRANSLATE_KEY", targetLanguage = "日语",
        ).validated()
        assertEquals("ja", ok.targetLanguage)
        assertEquals("https://api.example.com", ok.baseUrl)
    }

    @Test
    fun ocrRequestAndRouteDecision() {
        val request = buildOcrRequest(
            "https://api.example.com/v1", "vision-x",
            byteArrayOf(1, 2, 3), "image/png", "zh",
        )
        assertTrue(request.bodyJson.contains("data:image/png;base64,"))
        assertTrue(request.bodyJson.contains("提取图片中的全部文字"))
        assertEquals("image/jpeg", ocrMimeType("a.JPG"))
        assertEquals("", ocrMimeType("a.txt"))
        assertFailsWith<IllegalArgumentException> {
            buildOcrRequest("https://x.example.com", "m", byteArrayOf(1), "image/tiff")
        }
        // 路线判定：auto 本地优先/无本地走云端并明示，local 无 tesseract 显式报错
        assertEquals(OcrRoute.LOCAL, decideOcrRoute("auto", true).route)
        val cloud = decideOcrRoute("auto", false)
        assertEquals(OcrRoute.CLOUD, cloud.route)
        assertTrue(cloud.reason.contains("未探测到"))
        assertEquals(OcrRoute.CLOUD, decideOcrRoute("cloud", true).route)
        assertFailsWith<IllegalArgumentException> { decideOcrRoute("local", false) }
        assertEquals(OcrRoute.LOCAL, decideOcrRoute("local", true).route)
        // 配置路径不存在时探测为 null（不假装可用）
        assertNull(probeTesseract("/nonexistent/tesseract-xyz"))
        assertFailsWith<IllegalArgumentException> {
            OcrConfig(tesseractLanguages = "chi_sim; rm").validated()
        }
    }

    @Test
    fun chatResponseParsing() {
        val body = """{"choices":[{"message":{"content":"Hello"}}]}"""
        assertEquals("Hello", parseChatTextResponse(body))
        val segmented =
            """{"choices":[{"message":{"content":[{"type":"text","text":"Hel"},{"type":"text","text":"lo"}]}}]}"""
        assertEquals("Hello", parseChatTextResponse(segmented))
        assertEquals("plain", parseChatTextResponse("""{"text":"plain"}"""))
        assertFailsWith<IllegalStateException> {
            parseChatTextResponse("""{"error":{"message":"bad key"}}""")
        }
        assertFailsWith<IllegalStateException> { parseChatTextResponse("""{"choices":[]}""") }
        assertFailsWith<IllegalStateException> { parseChatTextResponse("not json") }
    }

    @Test
    fun smallToolsStoreRoundTripAndTools() = runBlocking {
        val dir = Files.createTempDirectory("yao-smalltools-test")
        try {
            val store = SmallToolsStore(dir.resolve("small-tools.json"))
            store.save(
                SmallToolsSettings(
                    translate = TranslateConfig(targetLanguage = "en"),
                    ocr = OcrConfig(mode = "cloud"),
                ),
            )
            val loaded = store.load()
            assertEquals("en", loaded.translate.targetLanguage)
            assertEquals("cloud", loaded.ocr.mode)
            val onDisk = Files.readString(dir.resolve("small-tools.json"))
            assertTrue(!onDisk.contains("sk-"))

            val tools = createSmallTools(
                translate = { text, target, _ -> "[$target]$text" },
                ocr = { path, _ -> "识别文本" to "云端 $path" },
            )
            assertEquals(listOf("translate", "ocr"), tools.map { it.name })
            assertTrue(tools.all { it.needsApproval(buildJsonObject { }) })
            val translated = tools[0].execute(
                buildJsonObject { put("text", "你好"); put("target", "英语") },
            ).toString()
            assertTrue(translated.contains("[en]你好"))
            val empty = tools[0].execute(buildJsonObject { put("text", " ") }).toString()
            assertTrue(empty.contains("error"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun themePresetsAndScheme() {
        assertTrue(THEME_PRESETS.count { it.dark } >= 3)
        assertTrue(THEME_PRESETS.count { !it.dark } >= 3)
        for (theme in THEME_PRESETS) {
            val scheme = themeColorScheme(theme)
            assertTrue(
                contrastRatio(scheme.onBackground, scheme.background) >= 4.5,
                "预设 ${theme.id} 正文对比度不足",
            )
            theme.validated()
        }
        // 自定义强调色覆盖 primary，非法强调色回退主题色不崩
        val mint = THEME_PRESETS.first { it.id == "mint-light" }
        val custom = themeColorScheme(mint, "#B03A5B")
        assertEquals("#B03A5B", colorToHex(custom.primary))
        val fallback = themeColorScheme(mint, "not-a-color")
        assertEquals("#0E7A5F", colorToHex(fallback.primary))
        assertEquals(mint, resolveTheme("mint-light", emptyList()))
        assertNull(resolveTheme("nope", emptyList()))
    }

    @Test
    fun themeImportValidation() {
        val theme = YaoTheme(
            id = "my-theme", name = "我的主题", dark = true,
            accent = "#7fd8a8", background = "#101418", surface = "#182028",
        )
        val json = exportThemeJson(theme)
        val parsed = parseThemeImport(json)
        assertEquals("my-theme", parsed.id)
        assertEquals("#7FD8A8", parsed.accent)
        // 格式错误 / id 非法 / 低对比度背景都显式拒绝
        assertFailsWith<IllegalArgumentException> { parseThemeImport("not json") }
        assertFailsWith<IllegalArgumentException> { parseThemeImport("") }
        assertFailsWith<IllegalArgumentException> {
            parseThemeImport(
                """{"id":"Bad Id","name":"x","dark":false,"accent":"#112233"}""",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            // 浅色主题配深背景：正文深色对深背景对比度不足
            parseThemeImport(
                """{"id":"bad-contrast","name":"x","dark":false,"accent":"#112233","background":"#111111"}""",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ThemeBook(listOf(YaoTheme("mint-light", "撞预设", false, "#112233"))).validated()
        }
        // 存储往返 + 导入合并
        val dir = Files.createTempDirectory("yao-theme-test")
        try {
            val store = ThemeStore(dir.resolve("themes.json"))
            val imported = store.importTheme(json)
            assertEquals("my-theme", imported.id)
            assertEquals(1, store.load().customThemes.size)
            store.importTheme(json)
            assertEquals(1, store.load().customThemes.size)
        } finally {
            dir.toFile().deleteRecursively()
        }
        assertNull(parseHexColor("#12345"))
        assertEquals("#112233", colorToHex(parseHexColor("#112233")!!))
    }

    @Test
    fun slashCommandParsing() {
        assertEquals("new", parseSlashCommand("/new")?.name)
        assertEquals("gpt", parseSlashCommand("/model gpt")?.args)
        assertEquals("theme", parseSlashCommand("  /theme mint-light ")?.name)
        // 未知命令不拦截（路径/代码片段按普通消息）
        assertNull(parseSlashCommand("/usr/bin/ls"))
        assertNull(parseSlashCommand("hello /new"))
        assertNull(parseSlashCommand("/"))
        val (target, text) = parseTranslateArgs("en 你好世界", "zh")
        assertEquals("en", target)
        assertEquals("你好世界", text)
        val (defaultTarget, whole) = parseTranslateArgs("你好世界", "ja")
        assertEquals("ja", defaultTarget)
        assertEquals("你好世界", whole)
    }

    @Test
    fun atCompletionAndPaste() {
        assertEquals("src/Ma", trailingAtQuery("看一下 @src/Ma"))
        assertEquals("", trailingAtQuery("@"))
        assertNull(trailingAtQuery("邮箱 a@b.com"))
        assertNull(trailingAtQuery("@file.txt 后面"))
        assertNull(trailingAtQuery("没有引用"))
        assertEquals(
            "看一下 @src/Main.kt ",
            applyAtCompletion("看一下 @src/Ma", "src/Main.kt"),
        )
        assertEquals(
            listOf("src/Main.kt", "README.md"),
            extractAtReferences("对比 @src/Main.kt 和 @README.md，重复 @src/Main.kt"),
        )
        assertTrue(shouldAttachPastedImage(hasImageFlavor = true, hasTextFlavor = false))
        assertTrue(shouldAttachPastedImage(hasImageFlavor = true, hasTextFlavor = true))
        assertTrue(!shouldAttachPastedImage(hasImageFlavor = false, hasTextFlavor = true))

        val dir = Files.createTempDirectory("yao-at-test").toFile()
        try {
            File(dir, "src").mkdirs()
            File(dir, "src/Main.kt").writeText("fun main() {}")
            File(dir, "src/Util.kt").writeText("")
            File(dir, "README.md").writeText("")
            File(dir, ".git").mkdirs()
            File(dir, ".git/config").writeText("")
            val all = fileCompletionCandidates(dir, "")
            assertTrue("src/Main.kt" in all && "README.md" in all)
            assertTrue(all.none { it.startsWith(".git") })
            assertEquals(listOf("src/Main.kt"), fileCompletionCandidates(dir, "main"))
            assertTrue(fileCompletionCandidates(dir, "不存在").isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
