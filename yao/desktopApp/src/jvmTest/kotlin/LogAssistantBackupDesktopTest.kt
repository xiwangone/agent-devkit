import applog.AppLog
import applog.LogBuffer
import applog.LogEntry
import applog.LogLevel
import applog.LogRedactor
import assistant.AssistantProfile
import assistant.AssistantStore
import assistant.composeSystemPrompt
import assistant.exportAssistants
import assistant.importAssistants
import assistant.switchSessionAssistant
import backup.AutoBackup
import backup.AutoBackupMode
import backup.BackupReport
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.log.AppLogger

class LogAssistantBackupDesktopTest {

    @Test
    fun logLevelFilterDDefaultOffLazyNotEvaluated() {
        val previous = AppLogger.debugEnabled
        try {
            AppLogger.debugEnabled = false
            assertFalse(AppLogger.isEnabled('D'))
            assertTrue(AppLogger.isEnabled('I'))
            assertTrue(AppLogger.isEnabled('W'))
            assertTrue(AppLogger.isEnabled('E'))
            var evaluated = false
            AppLogger.d("test") { evaluated = true; "x" }
            assertFalse(evaluated, "D 级过滤时懒求值不应执行")
            AppLog.d("test") { evaluated = true; "x" }
            assertFalse(evaluated)
            AppLogger.debugEnabled = true
            AppLogger.d("test") { evaluated = true; "x" }
            assertTrue(evaluated)
        } finally {
            AppLogger.debugEnabled = previous
        }
    }

    @Test
    fun logRedactorMasksSecretsKeepsRefs() {
        val masked = LogRedactor.redact(
            "Authorization: Bearer abcdefgh12345678 api_key=sk-1234567890abcdef " +
                "\"password\":\"hunter2\" token=xyz123 ref=\$\$MY_KEY normal=hello " +
                "url=https://example.com/?access_token=tok123&x=1",
        )
        assertFalse(masked.contains("abcdefgh12345678"), masked)
        assertFalse(masked.contains("sk-1234567890abcdef"), masked)
        assertFalse(masked.contains("hunter2"), masked)
        assertFalse(masked.contains("xyz123"), masked)
        assertFalse(masked.contains("tok123"), masked)
        assertTrue(masked.contains("\$\$MY_KEY"), masked)
        assertTrue(masked.contains("normal=hello"), masked)
    }

    @Test
    fun logBufferFilterAndExportMasked() {
        val buffer = LogBuffer(capacity = 3)
        buffer.add(LogEntry(1, LogLevel.I, "chat", "hello world"))
        buffer.add(LogEntry(2, LogLevel.E, "backup", "failed token=abc12345"))
        buffer.add(LogEntry(3, LogLevel.W, "chat", "slow"))
        buffer.add(LogEntry(4, LogLevel.I, "chat", "again"))
        // 环形容量封顶：最旧一条被挤掉
        assertEquals(3, buffer.snapshot().size)
        assertEquals(1, buffer.filter(levels = setOf(LogLevel.E)).size)
        assertEquals(2, buffer.filter(module = "chat").size)
        assertEquals(1, buffer.filter(keyword = "slow").size)
        val exported = AppLog.exportText(buffer.snapshot())
        assertFalse(exported.contains("abc12345"), exported)
    }

    @Test
    fun assistantCrudTemplatesAndValidation() {
        val dir = Files.createTempDirectory("yao-assistant-test")
        val store = AssistantStore(dir.resolve("assistants.json"))
        val seeded = store.load()
        assertEquals(3, seeded.assistants.size)
        assertEquals("通用助手", seeded.resolve("")?.name)

        val custom = AssistantProfile(
            name = "翻译助手", systemPrompt = "只做翻译",
            disabledTools = listOf("terminal_exec"), temperature = 0.3f,
        )
        var book = seeded.upsert(custom)
        book = book.withDefault(custom.id)
        store.save(book)
        val reloaded = AssistantStore(dir.resolve("assistants.json")).load()
        assertEquals("翻译助手", reloaded.resolve("")?.name)
        assertFalse(reloaded.resolve(custom.id)!!.toolEnabled("terminal_exec"))
        assertTrue(reloaded.resolve(custom.id)!!.toolEnabled("file_read"))
        assertEquals("翻", reloaded.resolve(custom.id)!!.avatarText())

        book = reloaded.delete(custom.id)
        assertEquals(3, book.assistants.size)
        // 默认被删后回退第一个；删到最后一个拒绝
        var single = book
        while (single.assistants.size > 1) {
            single = single.delete(single.assistants.first().id)
        }
        assertFailsWith<IllegalArgumentException> {
            single.delete(single.assistants.first().id)
        }
        assertFailsWith<IllegalArgumentException> {
            AssistantProfile(name = " ").validated()
        }
        assertFailsWith<IllegalArgumentException> {
            AssistantProfile(name = "x", temperature = 3f).validated()
        }
    }

    @Test
    fun assistantCorruptFileBackedUpNotSilentlyOverwritten() {
        val dir = Files.createTempDirectory("yao-assistant-corrupt")
        val file = dir.resolve("assistants.json")
        Files.writeString(file, "{broken json")
        val store = AssistantStore(file)
        val book = store.load()
        assertEquals(3, book.assistants.size)
        // 损坏原件已备份留存
        val backups = Files.list(dir).use { stream ->
            stream.filter { it.fileName.toString().contains(".corrupt-") }.toList()
        }
        assertEquals(1, backups.size)
        // 保存后文件可正常读回
        store.save(book)
        assertEquals(3, AssistantStore(file).load().assistants.size)
    }

    @Test
    fun sessionSwitchAssistantKeepsHistoryAndPromptComposes() {
        val history = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("你好"))),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("你好！"))),
        )
        val session = ChatSession(title = "t", messages = history, assistantId = "a1")
        val switched = switchSessionAssistant(session, "a2")
        assertEquals("a2", switched.assistantId)
        assertEquals(history, switched.messages)

        val profile = AssistantProfile(name = "代码助手", systemPrompt = "写代码")
        val prompt = composeSystemPrompt(profile, "技能清单", listOf("旧系统消息"))
        assertTrue(prompt.startsWith("写代码"))
        assertTrue(prompt.contains("技能清单"))
        assertTrue(prompt.contains("旧系统消息"))
        assertEquals("", composeSystemPrompt(null, "", emptyList()))
    }

    @Test
    fun assistantExportHasNoSecretsImportValidates() {
        val profiles = listOf(
            AssistantProfile(name = "甲", systemPrompt = "提示", defaultModelId = "m1"),
        )
        val exported = exportAssistants(profiles)
        assertFalse(exported.lowercase().contains("apikey"), exported)
        assertFalse(exported.lowercase().contains("password"), exported)
        assertFalse(exported.lowercase().contains("\"token\""), exported)

        val imported = importAssistants(exported, existingIds = setOf(profiles.first().id))
        assertEquals(1, imported.size)
        // id 撞车换新 id，不覆盖
        assertTrue(imported.first().id != profiles.first().id)

        assertFailsWith<IllegalArgumentException> {
            importAssistants("""{"format":"nope","assistants":[]}""", emptySet())
        }
        assertFailsWith<IllegalArgumentException> {
            importAssistants(
                """[{"name":"x","apiKey":"sk-secret"}]""", emptySet(),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            importAssistants("""[{"name":""}]""", emptySet())
        }
        assertFailsWith<IllegalArgumentException> {
            importAssistants("not json", emptySet())
        }
    }

    @Test
    fun autoBackupDueAndRotationKeepsN() {
        assertFalse(AutoBackup.isDue(AutoBackupMode.OFF, 0, Long.MAX_VALUE / 2))
        assertTrue(AutoBackup.isDue(AutoBackupMode.DAILY, 0, 1_000))
        val day = 24L * 60 * 60 * 1000
        assertFalse(AutoBackup.isDue(AutoBackupMode.DAILY, 1_000, 1_000 + day - 1))
        assertTrue(AutoBackup.isDue(AutoBackupMode.DAILY, 1_000, 1_000 + day))
        assertFalse(AutoBackup.isDue(AutoBackupMode.WEEKLY, 1_000, 1_000 + day))

        val dir = Files.createTempDirectory("yao-auto-backup")
        val backupDir = dir.resolve("auto")
        Files.createDirectories(backupDir)
        // 预置 5 份旧自动备份 + 1 份手动备份（不许删）
        (1..5).forEach { index ->
            Files.writeString(
                backupDir.resolve("yao-auto-2026010$index-000000.zip"), "old$index",
            )
        }
        Files.writeString(backupDir.resolve("manual.zip"), "keep")
        val deleted = AutoBackup.rotate(backupDir, keep = 2)
        assertEquals(3, deleted)
        val remaining = Files.list(backupDir).use { it.toList() }
            .map { it.fileName.toString() }.sorted()
        assertEquals(
            listOf("manual.zip", "yao-auto-20260104-000000.zip", "yao-auto-20260105-000000.zip"),
            remaining,
        )
    }

    @Test
    fun autoBackupRunOnceAndFailureExplicit() {
        val root = Files.createTempDirectory("yao-auto-root")
        Files.createDirectories(root.resolve(".yao"))
        Files.writeString(root.resolve(".yao/settings.json"), "{}")
        val result = AutoBackup.runOnce(
            workspaceRoot = root, keep = 7, configuredDir = "",
            includeWorkspace = false,
        )
        assertTrue(result.ran)
        assertEquals(null, result.error)
        assertTrue(Files.exists(result.file!!))

        // 未到期不跑
        val notDue = AutoBackup.runIfDue(
            workspaceRoot = root, mode = AutoBackupMode.DAILY,
            lastSuccessAt = System.currentTimeMillis(), keep = 7,
            configuredDir = "", includeWorkspace = false,
        )
        assertFalse(notDue.ran)

        // 失败显式返回 error（不抛、不静默）
        val failed = AutoBackup.runOnce(
            workspaceRoot = root, keep = 7, configuredDir = "",
            includeWorkspace = false,
            exporter = { _, _, _ -> error("disk full") },
        )
        assertTrue(failed.ran)
        assertTrue(failed.error!!.contains("disk full"))
        // 注入 exporter 成功路径计数
        val injected = AutoBackup.runOnce(
            workspaceRoot = root, keep = 1, configuredDir = "custom-auto",
            includeWorkspace = false,
            exporter = { _, target, _ ->
                Files.createDirectories(target.parent)
                Files.writeString(target, "zip")
                BackupReport(fileCount = 1, encrypted = false)
            },
        )
        assertEquals(null, injected.error)
        assertTrue(Files.exists(injected.file!!))
    }

    @Test
    fun settingsLogAndAutoBackupDefaultsPersistShape() {
        val settings = YaoSettings()
        assertFalse(settings.debugLogEnabled)
        assertFalse(settings.requestLogEnabled)
        assertEquals("off", settings.autoBackupMode)
        val clamped = settings.copy(
            autoBackupMode = "bogus", autoBackupKeep = 999,
        ).validated()
        assertEquals("off", clamped.autoBackupMode)
        assertEquals(50, clamped.autoBackupKeep)
        assertEquals(
            "daily",
            settings.copy(autoBackupMode = "DAILY").validated().autoBackupMode,
        )
    }
}
