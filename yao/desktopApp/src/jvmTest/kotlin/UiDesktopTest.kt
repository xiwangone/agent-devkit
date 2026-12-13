import androidx.compose.ui.graphics.Color
import ui.MdBlock
import ui.inlineAnnotated
import ui.parseMarkdown
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UiDesktopTest {

    @Test
    fun settingsThemeAndShortcutRoundTrip() {
        val dir = Files.createTempDirectory("yao-ui-test")
        val store = YaoSettingsStore(dir.resolve("settings.json"))
        store.save(
            YaoSettings(
                themeMode = "dark", sendShortcut = "ctrlEnter",
                windowWidth = 1600, windowHeight = 900,
                leftPanelVisible = false, rightPanelVisible = true,
                terminalPanelVisible = true,
            ),
        )
        val loaded = store.load()
        assertEquals("dark", loaded.themeMode)
        assertEquals("ctrlEnter", loaded.sendShortcut)
        assertEquals(1600, loaded.windowWidth)
        assertEquals(900, loaded.windowHeight)
        assertEquals(false, loaded.leftPanelVisible)
        assertEquals(true, loaded.terminalPanelVisible)
    }

    @Test
    fun settingsInvalidUiValuesFallBackNotCrash() {
        val fixed = YaoSettings(
            themeMode = "neon", sendShortcut = "altEnter",
            windowWidth = 10, windowHeight = 99999,
        ).validated()
        assertEquals("system", fixed.themeMode)
        assertEquals("enter", fixed.sendShortcut)
        assertEquals(720, fixed.windowWidth)
        assertEquals(3200, fixed.windowHeight)
    }

    @Test
    fun markdownParsesCoreBlocks() {
        val blocks = parseMarkdown(
            """
            # 标题
            一段 **粗体** 与 [链接](https://example.com) 和 `code`。
            - 甲
            - 乙
            1. 一
            2. 二
            > 引用行
            ```kotlin
            fun main() { println("hi") }
            ```
            | 名 | 值 |
            |---|---|
            | a | 1 |
            ---
            """.trimIndent(),
        )
        assertTrue(blocks[0] is MdBlock.Heading)
        assertTrue(blocks.any { it is MdBlock.Paragraph })
        assertEquals(2, blocks.filterIsInstance<MdBlock.ListBlock>().size)
        assertTrue(blocks.any { it is MdBlock.Quote })
        val code = blocks.filterIsInstance<MdBlock.Code>().single()
        assertEquals("kotlin", code.language)
        assertTrue(code.code.contains("println"))
        val table = blocks.filterIsInstance<MdBlock.Table>().single()
        assertEquals(listOf("名", "值"), table.header)
        assertEquals(listOf(listOf("a", "1")), table.rows)
        assertTrue(blocks.any { it is MdBlock.Rule })
    }

    @Test
    fun markdownUnclosedFenceAndInlineLinkAnnotation() {
        val blocks = parseMarkdown("```\n未闭合代码")
        assertTrue(blocks.single() is MdBlock.Code)
        val annotated = inlineAnnotated(
            "看 [文档](https://example.com/x) 与 **重点**",
            Color.Blue, Color.Gray,
        )
        val urls = annotated.getStringAnnotations("URL", 0, annotated.length)
        assertEquals(listOf("https://example.com/x"), urls.map { it.item })
        assertTrue(annotated.text.contains("重点"))
    }

    @Test
    fun attachmentCopyDedupesAndRejectsOversize() {
        val root = Files.createTempDirectory("yao-attach")
        val srcDir = Files.createTempDirectory("yao-attach-src")
        val src = File(srcDir.toFile(), "note.txt").apply { writeText("hello") }
        val first = copyAttachment(src, root, "s1")
        val second = copyAttachment(src, root, "s1")
        assertEquals("attachments/s1/note.txt", first)
        assertEquals("attachments/s1/note-1.txt", second)
        assertEquals("hello", Files.readString(root.resolve(first)))
        val big = File(srcDir.toFile(), "big.bin")
        Files.newOutputStream(big.toPath()).use { out ->
            val chunk = ByteArray(1024 * 1024)
            repeat(51) { out.write(chunk) }
        }
        assertFailsWith<IllegalArgumentException> { copyAttachment(big, root, "s1") }
    }
}
