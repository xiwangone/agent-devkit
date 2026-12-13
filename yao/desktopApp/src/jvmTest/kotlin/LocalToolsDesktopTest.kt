import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import localtools.CommandClass
import localtools.classifyCommand
import localtools.createFileTools
import localtools.detectShell
import localtools.restrictedViolation
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import providers.ProviderBook
import providers.ProviderStore
import providers.newProviderSetting
import providers.selected
import providers.selectedModel
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalToolsDesktopTest {

    @Test
    fun readOnlyCommandsSkipApproval() {
        assertEquals(CommandClass.READ_ONLY, classifyCommand("ls -la"))
        assertEquals(CommandClass.READ_ONLY, classifyCommand("git status"))
        assertEquals(CommandClass.READ_ONLY, classifyCommand("Get-ChildItem"))
        assertEquals(CommandClass.READ_ONLY, classifyCommand("rg TODO src"))
    }

    @Test
    fun writeAndCompoundCommandsNeedApproval() {
        assertEquals(CommandClass.NEEDS_APPROVAL, classifyCommand("rm -rf build"))
        assertEquals(CommandClass.NEEDS_APPROVAL, classifyCommand("ls > out.txt"))
        assertEquals(CommandClass.NEEDS_APPROVAL, classifyCommand("ls && rm x"))
        assertEquals(CommandClass.NEEDS_APPROVAL, classifyCommand("git commit -m x"))
        assertEquals(CommandClass.NEEDS_APPROVAL, classifyCommand("echo \$(whoami)"))
        assertEquals(CommandClass.NEEDS_APPROVAL, classifyCommand("unknown-tool --go"))
        assertEquals(CommandClass.NEEDS_APPROVAL, classifyCommand(""))
    }

    @Test
    fun restrictedModeBlocksNetworkAndOutsidePaths() {
        val root = Files.createTempDirectory("yao-restricted")
        assertNotNull(restrictedViolation("curl https://example.com", root))
        assertNotNull(restrictedViolation("cat /etc/passwd", root))
        assertNotNull(restrictedViolation("cat ../secret.txt", root))
        assertNotNull(restrictedViolation("git pull", root))
        assertNull(restrictedViolation("ls -la", root))
        assertNull(restrictedViolation("cat notes/todo.md", root))
        assertNull(restrictedViolation("cat ${root}/notes.md", root))
    }

    @Test
    fun shellDetectionPrefersPwshOnWindows() {
        assertEquals("pwsh", detectShell("Windows 11") { it == "pwsh" }.first())
        assertEquals("powershell", detectShell("Windows 11") { it == "powershell" }.first())
        assertEquals("cmd", detectShell("Windows 11") { false }.first())
        assertEquals("sh", detectShell("Linux") { false }.first())
    }

    @Test
    fun providerBookRoundTripsAndRejectsPlaintextKey() {
        val dir = Files.createTempDirectory("yao-providers")
        val store = ProviderStore(dir.resolve("providers.json"))
        val setting = newProviderSetting(
            protocol = "claude",
            name = "Claude 主力",
            baseUrl = "https://api.anthropic.com/v1",
            apiKeyRef = "\$\$ANTHROPIC_API_KEY",
            modelId = "claude-sonnet-4-5",
        )
        val book = ProviderBook(
            providers = listOf(setting),
            selectedProviderId = setting.id.toString(),
            selectedModelId = "claude-sonnet-4-5",
        )
        store.save(book)
        val loaded = store.load { ProviderBook() }
        assertEquals(1, loaded.providers.size)
        assertEquals("claude", loaded.selected()?.providerKey)
        assertEquals("claude-sonnet-4-5", loaded.selectedModel(loaded.selected()!!)?.modelId)
        // 落盘文件只含引用，不含明文密钥形态
        val text = Files.readString(dir.resolve("providers.json"))
        assertTrue(text.contains("\$\$ANTHROPIC_API_KEY"))
        assertFailsWith<IllegalArgumentException> {
            store.save(
                ProviderBook(
                    providers = listOf(
                        ProviderSetting.OpenAI(name = "x", apiKey = "sk-plaintext"),
                    ),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            newProviderSetting("openai", "x", "http://example.com/v1", "", "m")
        }
    }

    @Test
    fun fileToolsStayInJailAndEditRequiresUniqueMatch() = runBlocking {
        val root = Files.createTempDirectory("yao-filetools")
        val io = FileSystemWorkspaceIO(root)
        val tools = createFileTools(io).associateBy { it.name }
        suspend fun call(name: String, json: String): String {
            val parts = tools.getValue(name).execute(Json.parseToJsonElement(json))
            return (parts.first() as UIMessagePart.Text).text
        }
        assertTrue(call("file_write", """{"path":"a/b.txt","content":"hello\nworld\nhello"}""").contains("bytes"))
        assertTrue(call("file_read", """{"path":"a/b.txt"}""").contains("hello"))
        // edit 不唯一拒绝
        assertTrue(
            call("file_edit", """{"path":"a/b.txt","oldText":"hello","newText":"hi"}""")
                .contains("不唯一"),
        )
        assertTrue(
            call("file_edit", """{"path":"a/b.txt","oldText":"world","newText":"yao"}""")
                .contains("replaced"),
        )
        // jail：逃逸与绝对路径都报错且不落盘
        assertTrue(call("file_write", """{"path":"../escape.txt","content":"x"}""").contains("error"))
        assertTrue(call("file_read", """{"path":"/etc/passwd"}""").contains("error"))
        assertTrue(Files.notExists(root.parent.resolve("escape.txt")))
        // search 命中
        assertTrue(call("file_search", """{"query":"yao"}""").contains("b.txt"))
        // list
        assertTrue(call("file_list", """{"path":"a"}""").contains("b.txt"))
        // 写工具声明审批、读工具免审
        assertTrue(tools.getValue("file_write").needsApproval(JsonObject(emptyMap())))
        assertTrue(!tools.getValue("file_read").needsApproval(JsonObject(emptyMap())))
        Unit
    }

    @Test
    fun providerSettingModelsSurviveSerialization() {
        val setting = ProviderSetting.Google(
            name = "Gemini",
            apiKey = "\$\$GEMINI_API_KEY",
            models = listOf(Model(modelId = "gemini-2.5-pro", displayName = "Gemini 2.5 Pro")),
        )
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val decoded = json.decodeFromString<ProviderBook>(
            json.encodeToString(
                ProviderBook.serializer(),
                ProviderBook(providers = listOf(setting)),
            ),
        )
        assertEquals("google", decoded.providers.first().providerKey)
        assertEquals("gemini-2.5-pro", decoded.providers.first().models.first().modelId)
    }
}
