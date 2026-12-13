import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import skill.MemoryStore
import skill.SkillStore
import skill.createSkillMemoryTools
import skill.detectSecretStyle
import skill.parseSkillMarkdown
import skill.skillCatalogPrompt
import skill.skillMemorySystemPrompt
import java.nio.file.Files
import java.nio.file.Path

class SkillMemoryDesktopTest {

    private fun tempDir(): Path = Files.createTempDirectory("yao-skill-test")

    @Test
    fun skillParseCreateReadUpdate() {
        val root = tempDir().resolve("skills")
        val store = SkillStore(root)
        store.create("deploy-check", "部署前检查清单", "1. 跑测试\n2. 看日志")
        val entry = store.read("deploy-check")
        assertEquals("部署前检查清单", entry.description)
        assertTrue(entry.body.contains("跑测试"))
        store.update("deploy-check", "新描述", "新正文")
        assertEquals("新描述", store.read("deploy-check").description)
        // 重复创建 / 更新不存在显式报错
        runCatching { store.create("deploy-check", "x", "y") }
            .onSuccess { fail("重复创建应报错") }
        runCatching { store.update("nope", "x", "y") }
            .onSuccess { fail("更新不存在应报错") }
        // frontmatter 解析
        val parsed = parseSkillMarkdown(
            "---\nname: a-b\ndescription: \"带引号\"\n---\n正文", "a-b",
        )
        assertEquals("带引号", parsed.description)
    }

    @Test
    fun skillCorruptAndDisabled() {
        val root = tempDir().resolve("skills")
        Files.createDirectories(root.resolve("broken"))
        Files.writeString(root.resolve("broken/SKILL.md"), "没有 frontmatter")
        Files.createDirectories(root.resolve("empty-dir"))
        var disabled = emptySet<String>()
        val store = SkillStore(root) { disabled }
        store.create("good-one", "好技能", "正文")
        val list = store.list()
        assertEquals(3, list.size)
        assertTrue(list.first { it.name == "broken" }.error != null)
        assertTrue(list.first { it.name == "empty-dir" }.error != null)
        assertTrue(list.first { it.name == "good-one" }.enabled)
        // 清单注入只含启用完好技能的名称+描述，不含正文
        val catalog = skillCatalogPrompt(list)
        assertTrue(catalog.contains("good-one"))
        assertFalse(catalog.contains("broken"))
        assertFalse(catalog.contains("正文"))
        // 停用后不进清单、不可读
        disabled = setOf("good-one")
        assertFalse(store.list().first { it.name == "good-one" }.enabled)
        assertEquals("", skillCatalogPrompt(store.list()))
        runCatching { store.read("good-one") }.onSuccess { fail("停用技能应拒绝读") }
    }

    @Test
    fun skillPathTraversalRejected() {
        val store = SkillStore(tempDir().resolve("skills"))
        listOf("../evil", "a/b", "a\\b", "..", "UPPER", "-lead", "").forEach { bad ->
            runCatching { store.create(bad, "x", "y") }
                .onSuccess { fail("越界/非法技能名应拒绝: $bad") }
            runCatching { store.read(bad) }
                .onSuccess { fail("越界/非法技能名应拒绝读: $bad") }
        }
    }

    @Test
    fun memoryAppendSearchCapAndSecretReject() {
        val file = tempDir().resolve("memory.md")
        val store = MemoryStore(file)
        store.append("用户偏好深色主题")
        store.append("项目用 Gradle 9.5 构建")
        assertTrue(store.readAll().contains("深色主题"))
        assertEquals(1, store.search("gradle").size)
        assertEquals(0, store.search("不存在的词").size)
        // 封顶摘要保留尾部并标注截断
        repeat(200) { store.append("填充条目 $it " + "x".repeat(40)) }
        val summary = store.injectSummary(maxChars = 500)
        assertTrue(summary.contains("已截断"))
        assertTrue(summary.length < 700)
        // 密钥样式拒绝且不落盘
        val before = store.readAll()
        listOf(
            "key 是 sk-1234567890abcdefghij",
            "password: hunter2hunter2",
            "-----BEGIN RSA PRIVATE KEY-----",
            "Authorization: Bearer abcdefghijklmnopqrstuvwxyz012345",
        ).forEach { secret ->
            assertTrue(detectSecretStyle(secret) != null)
            runCatching { store.append(secret) }
                .onSuccess { fail("密钥样式应拒绝写入: $secret") }
        }
        assertEquals(before, store.readAll())
        assertEquals(null, detectSecretStyle("凭证名 YAO_API_KEY 在凭证库里"))
    }

    @Test
    fun memoryCorruptBackedUpNotOverwritten() {
        val dir = tempDir()
        val file = dir.resolve("memory.md")
        Files.write(file, byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x01))
        val store = MemoryStore(file)
        assertEquals("", store.readAll())
        // 原件未被覆盖，备份已生成
        assertTrue(Files.exists(file))
        val backups = Files.list(dir).use { s ->
            s.filter { it.fileName.toString().contains(".corrupt-") }.count()
        }
        assertTrue(backups >= 1)
    }

    @Test
    fun toolsRegisteredWithApprovalTiers() = runBlocking {
        val dir = tempDir()
        val skillStore = SkillStore(dir.resolve("skills"))
        val memoryStore = MemoryStore(dir.resolve("memory.md"))
        val tools = createSkillMemoryTools(skillStore, memoryStore)
        val byName = tools.associateBy { it.name }
        assertEquals(
            setOf(
                "skill_list", "skill_read", "skill_create", "skill_update",
                "memory_read", "memory_append", "memory_search",
            ),
            byName.keys,
        )
        // 免审：list/read/search；会话级：其余
        val empty = JsonObject(emptyMap())
        assertFalse(byName.getValue("skill_list").needsApproval(empty))
        assertFalse(byName.getValue("memory_read").needsApproval(empty))
        assertFalse(byName.getValue("memory_search").needsApproval(empty))
        assertTrue(byName.getValue("skill_read").needsApproval(empty))
        assertTrue(byName.getValue("skill_create").needsApproval(empty))
        assertTrue(byName.getValue("memory_append").needsApproval(empty))
        // 端到端：建技能→清单→读；写记忆→检索；密钥写入被拒
        byName.getValue("skill_create").execute(
            buildJsonObject {
                put("name", "demo"); put("description", "演示"); put("body", "步骤一")
            },
        )
        val prompt = skillMemorySystemPrompt(skillStore, memoryStore)
        assertTrue(prompt.contains("demo"))
        assertFalse(prompt.contains("步骤一"))
        byName.getValue("memory_append").execute(
            buildJsonObject { put("content", "记住这件事") },
        )
        assertTrue(skillMemorySystemPrompt(skillStore, memoryStore).contains("记住这件事"))
        val rejected = byName.getValue("memory_append").execute(
            buildJsonObject { put("content", "token=abcdefghijklmnop") },
        )
        val text = (rejected.first() as me.rerere.ai.ui.UIMessagePart.Text).text
        assertTrue(text.contains("error"))
    }
}
