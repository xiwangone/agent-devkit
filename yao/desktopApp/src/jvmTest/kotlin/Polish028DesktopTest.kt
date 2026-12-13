import backup.BackupDrill
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import ui.LEFT_RAIL_GROUPS
import ui.SETTINGS_GROUPS
import ui.filterSettingsGroups
import ui.settingsGroupVisible
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/** 0.28.0 收尾：会话导入导出、设置搜索、左栏分组、备份演练、静默失败守卫。 */
class Polish028DesktopTest {

    private fun session(id: String, title: String, text: String): ChatSession =
        ChatSession(
            id = id,
            title = title,
            updatedAt = 123L,
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text(text)),
                ),
            ),
        )

    @Test
    fun singleSessionJsonRoundTrip() {
        val original = session("s1", "部署讨论", "聊聊部署")
        val text = exportSessionJsonText(original, exportedAt = 999L)
        assertTrue(text.contains(SESSION_EXPORT_FORMAT))
        val result = importSessionsJsonText(text, existingIds = emptySet())
        assertEquals(1, result.sessions.size)
        assertEquals("s1", result.sessions[0].id)
        assertEquals("部署讨论", result.sessions[0].title)
        assertTrue(result.notes.isEmpty())
    }

    @Test
    fun importRejectsCorruptAndWrongFormatWithoutPartial() {
        assertFailsWith<IllegalArgumentException> {
            importSessionsJsonText("{not json", emptySet())
        }
        assertFailsWith<IllegalArgumentException> {
            importSessionsJsonText("""{"format":"other","version":1,"session":{}}""", emptySet())
        }
        assertFailsWith<IllegalArgumentException> {
            importSessionsJsonText(
                """{"format":"yao-session","version":99,"exportedAt":0,"session":{}}""",
                emptySet(),
            )
        }
        // 结构损坏（messages 类型不对）整包拒绝，不产出半成品
        assertFailsWith<IllegalArgumentException> {
            importSessionsJsonText(
                """{"format":"yao-sessions","version":1,"exportedAt":0,""" +
                    """"sessions":[{"id":"a","title":"t","messages":"bad"}]}""",
                emptySet(),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            importSessionsJsonText(
                """{"format":"yao-sessions","version":1,"exportedAt":0,"sessions":[]}""",
                emptySet(),
            )
        }
    }

    @Test
    fun importIdConflictGeneratesNewIdWithNote() {
        val text = exportSessionsJsonText(
            listOf(session("dup", "甲", "一"), session("dup", "乙", "二")),
            exportedAt = 1L,
        )
        var seq = 0
        val result = importSessionsJsonText(
            text,
            existingIds = setOf("dup"),
            newId = { "fresh-${++seq}" },
        )
        assertEquals(listOf("fresh-1", "fresh-2"), result.sessions.map { it.id })
        assertEquals(2, result.notes.size)
        assertTrue(result.notes.all { it.contains("冲突") })
    }

    @Test
    fun batchExportMasksSecrets() {
        val secret = "sk-1234567890abcdef"
        val withTool = ChatSession(
            id = "s9",
            title = "密钥 $secret",
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(
                        UIMessagePart.Text("我的 key 是 $secret 别外传"),
                        UIMessagePart.Tool(
                            toolCallId = "t1",
                            toolName = "vault_create",
                            input = """{"name":"K","value":"plain-secret-value"}""",
                        ),
                    ),
                ),
            ),
        )
        val text = exportSessionsJsonText(listOf(withTool, session("s2", "普通", "你好")))
        assertFalse(text.contains(secret), "批量导出不得含明文密钥形态")
        assertFalse(text.contains("plain-secret-value"), "工具密钥入参必须遮罩")
        assertTrue(text.contains("***"))
        // 批量包可再导入
        val back = importSessionsJsonText(text, existingIds = emptySet())
        assertEquals(2, back.sessions.size)
        assertFailsWith<IllegalArgumentException> {
            exportSessionsJsonText(emptyList())
        }
    }

    @Test
    fun settingsSearchFiltersGroupsAndEntries() {
        assertEquals(SETTINGS_GROUPS.size, filterSettingsGroups("").size)
        assertEquals(SETTINGS_GROUPS.size, filterSettingsGroups("  ").size)
        val hotkey = filterSettingsGroups("热键")
        assertEquals(listOf("发版与系统"), hotkey.map { it.title })
        assertTrue(hotkey[0].entries.any { it.label.contains("热键") })
        assertTrue(hotkey[0].entries.none { it.label.contains("托盘") })
        // 英文关键词命中
        assertTrue(filterSettingsGroups("cdp").any { it.title == "浏览器" })
        assertTrue(filterSettingsGroups("backup").any { it.title == "备份" })
        // 分组标题命中带全部条目
        val connection = filterSettingsGroups("连接")
        assertTrue(connection.any { it.title == "连接" && it.entries.size == 4 })
        // 无结果为空清单（界面显式提示）
        assertTrue(filterSettingsGroups("不存在的设置词xyz").isEmpty())
        assertTrue(settingsGroupVisible("热键", "发版与系统"))
        assertFalse(settingsGroupVisible("热键", "连接"))
        assertTrue(settingsGroupVisible("", "备份"))
    }

    @Test
    fun leftRailGroupsCoverAllEntriesWithoutDuplicates() {
        val keys = LEFT_RAIL_GROUPS.flatMap { group -> group.entries.map { it.key } }
        assertEquals(keys.size, keys.toSet().size, "左栏入口 key 不得重复")
        assertEquals(
            setOf(
                "ssh", "vault", "providers", "search", "media", "backup",
                "speech", "oauth", "workflow", "assistants", "knowledge",
                "logs", "browser", "usage", "smalltools", "web", "release",
                "settings",
            ),
            keys.toSet(),
            "左栏分组不得丢既有入口（MCP 为独立按钮不在清单内）",
        )
        assertTrue(LEFT_RAIL_GROUPS.all { it.entries.isNotEmpty() })
    }

    @Test
    fun backupDrillRoundTripInTempDir() {
        val temp = Files.createTempDirectory("yao-drill-test")
        try {
            val result = BackupDrill.run(temp)
            assertEquals(3, result.fileCount)
            assertTrue(result.verifiedFiles.contains(".yao/sessions.json"))
            assertTrue(Files.isRegularFile(temp.resolve("drill-backup.zip")))
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    /**
     * 静默失败守卫：全仓源码不得有空 catch 块 / 空 onFailure /
     * JS 空 catch。带注释说明的 catch（合理降级理由）放行；
     * 白名单条目须写理由，新增静默吞异常直接红。
     */
    @Test
    fun noSilentEmptyCatchBlocks() {
        val root = projectRoot()
        val offenders = mutableListOf<String>()
        listOf("desktopApp/src/jvmMain", "core/src").forEach { rel ->
            File(root, rel).walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    val text = file.readText()
                    catchBodies(text).forEach { (offset, body) ->
                        val stripped = body
                            .replace(Regex("""//[^\n]*"""), "")
                            .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
                            .trim()
                        val hasReasonComment = body.contains("//") || body.contains("/*")
                        if (stripped.isEmpty() && !hasReasonComment) {
                            val line = text.take(offset).count { it == '\n' } + 1
                            offenders += "${file.relativeTo(root).path}:$line 空 catch"
                        }
                    }
                    Regex("""\.onFailure\s*\{\s*\}""").findAll(text).forEach { match ->
                        val line = text.take(match.range.first).count { it == '\n' } + 1
                        offenders += "${file.relativeTo(root).path}:$line 空 onFailure"
                    }
                    Regex("""\.catch\(\(\)\s*=>\s*\{\s*\}\)""").findAll(text).forEach { match ->
                        val line = text.take(match.range.first).count { it == '\n' } + 1
                        offenders += "${file.relativeTo(root).path}:$line JS 空 catch"
                    }
                }
        }
        assertTrue(
            offenders.isEmpty(),
            "静默吞异常（须显式提示/日志/登记或注释说明降级理由）:\n" +
                offenders.joinToString("\n"),
        )
    }

    /** 提取 catch (...) { ... } 的块体（括号/花括号配平，够守卫用）。 */
    private fun catchBodies(text: String): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        val regex = Regex("""catch\s*\(""")
        regex.findAll(text).forEach { match ->
            var i = match.range.last + 1
            var paren = 1
            while (i < text.length && paren > 0) {
                if (text[i] == '(') paren++
                if (text[i] == ')') paren--
                i++
            }
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length || text[i] != '{') return@forEach
            var depth = 0
            var j = i
            while (j < text.length) {
                if (text[j] == '{') depth++
                if (text[j] == '}') {
                    depth--
                    if (depth == 0) break
                }
                j++
            }
            if (j < text.length) out += match.range.first to text.substring(i + 1, j)
        }
        return out
    }

    private fun projectRoot(): File {
        var dir = File(System.getProperty("user.dir")).absoluteFile
        repeat(6) {
            if (File(dir, "settings.gradle.kts").isFile &&
                File(dir, "desktopApp/build.gradle.kts").isFile
            ) return dir
            dir = dir.parentFile ?: fail("找不到项目根")
        }
        fail("找不到项目根")
    }
}
