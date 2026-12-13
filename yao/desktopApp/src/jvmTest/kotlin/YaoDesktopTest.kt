import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class YaoDesktopTest {

    @Test
    fun absolutePathsAreRejectedNotDowngraded() = runBlocking {
        val root = Files.createTempDirectory("yao-test")
        val io = FileSystemWorkspaceIO(root)
        assertFailsWith<IllegalArgumentException> { io.writeText("/etc/passwd", "x", true) }
        assertFailsWith<IllegalArgumentException> { io.writeText("\\\\server\\share\\a.txt", "x", true) }
        assertFailsWith<IllegalArgumentException> { io.writeText("C:/Windows/win.ini", "x", true) }
        assertFailsWith<IllegalArgumentException> { io.readText("/etc/passwd") }
        Unit
    }

    @Test
    fun windowsReservedNamesAndTrailingDotSpaceAreRejected() = runBlocking {
        val root = Files.createTempDirectory("yao-test")
        val io = FileSystemWorkspaceIO(root)
        assertFailsWith<IllegalArgumentException> { io.writeText("CON.txt", "x", true) }
        assertFailsWith<IllegalArgumentException> { io.writeText("config./x.txt", "x", true) }
        assertFailsWith<IllegalArgumentException> { io.writeText("dir /x.txt", "x", true) }
        assertFailsWith<IllegalArgumentException> { io.writeText("aux", "x", true) }
        // 正常名字不受影响
        io.writeText("config/settings.json", "{}", true)
        assertEquals("{}", io.readText("config/settings.json"))
        Unit
    }

    @Test
    fun symlinkAncestorIsRejectedBeforeCreatingDirectories() = runBlocking {
        val root = Files.createTempDirectory("yao-test")
        val outside = Files.createTempDirectory("yao-outside")
        val io = FileSystemWorkspaceIO(root)
        Files.createSymbolicLink(root.resolve("link"), outside)
        assertFailsWith<Exception> { io.writeText("link/sub/a.txt", "x", true) }
        // 关键断言：根外不能先被建出目录
        assertTrue(Files.notExists(outside.resolve("sub")))
        Unit
    }

    @Test
    fun readTextRejectsOversizedFile() = runBlocking {
        val root = Files.createTempDirectory("yao-test")
        val io = FileSystemWorkspaceIO(root)
        val big = root.resolve("big.bin")
        Files.write(big, ByteArray(FileSystemWorkspaceIO.MAX_READ_BYTES + 1))
        assertFailsWith<IllegalArgumentException> { io.readText("big.bin") }
        Unit
    }

    @Test
    fun sessionStoreRoundTrip() {
        val dir = Files.createTempDirectory("yao-test")
        val store = SessionStore(dir.resolve(".yao/sessions.json"))
        val session = ChatSession(
            title = "测试会话",
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text("你好")),
                ),
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("你好，有什么可以帮你")),
                ),
            ),
        )
        store.save(listOf(session))
        val loaded = store.load()
        assertEquals(1, loaded.size)
        assertEquals(session.id, loaded[0].id)
        assertEquals("测试会话", loaded[0].title)
        assertEquals(2, loaded[0].messages.size)
        val firstText = (loaded[0].messages[0].parts[0] as UIMessagePart.Text).text
        assertEquals("你好", firstText)
    }

    @Test
    fun sessionStoreRedactsSecretToolInputsOnDiskAndOnLoad() {
        val dir = Files.createTempDirectory("yao-test")
        val file = dir.resolve(".yao/sessions.json")
        val store = SessionStore(file)
        val session = ChatSession(
            title = "密钥入参",
            messages = listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(
                            toolCallId = "c1",
                            toolName = "vault_create",
                            input = "{\"name\":\"DEMO_KEY\",\"value\":\"plain-secret-1\"}",
                        ),
                        UIMessagePart.Tool(
                            toolCallId = "c2",
                            toolName = "ssh_hosts",
                            input = "{\"action\":\"save\",\"name\":\"h\",\"password\":\"plain-secret-2\"," +
                                "\"privateKey\":\"plain-secret-3\",\"passphrase\":\"\"}",
                        ),
                        UIMessagePart.Tool(
                            toolCallId = "c3",
                            toolName = "config_set",
                            input = "{\"key\":\"a.b\",\"value\":\"keep-me\"}",
                        ),
                    ),
                ),
            ),
        )
        store.save(listOf(session))
        val onDisk = Files.readString(file)
        assertTrue(!onDisk.contains("plain-secret-1"), "vault value must not persist")
        assertTrue(!onDisk.contains("plain-secret-2"), "ssh password must not persist")
        assertTrue(!onDisk.contains("plain-secret-3"), "ssh privateKey must not persist")
        assertTrue(onDisk.contains("keep-me"), "non-secret tool input stays intact")
        assertTrue(onDisk.contains("DEMO_KEY"), "non-secret fields stay intact")

        val loaded = store.load()
        val inputs = loaded[0].messages[0].parts
            .filterIsInstance<UIMessagePart.Tool>().map { it.input }
        assertTrue(inputs.none { it.contains("plain-secret") }, "loaded history is redacted")
        assertTrue(inputs[0].contains("***"))
        // 空 passphrase 保持空串（清除语义），不被遮成 ***。
        assertTrue(inputs[1].contains("\"passphrase\":\"\""))

        // 界面/审批展示走同一遮罩；坏 JSON 整段遮掉。
        assertTrue(!redactToolInput("vault_create", "{\"value\":\"x-secret\"}").contains("x-secret"))
        assertEquals("{\"redacted\":true}", redactToolInput("vault_create", "not-json-secret"))
    }

    @Test
    fun settingsValidationRejectsPlainHttpRemote() {
        assertFailsWith<IllegalArgumentException> {
            YaoSettings(baseUrl = "http://example.com/v1").validated()
        }
        // https 与本地 http 放行
        YaoSettings(baseUrl = "https://example.com/v1").validated()
        YaoSettings(baseUrl = "http://localhost:11434/v1").validated()
        YaoSettings(baseUrl = "http://127.0.0.1:8080/v1").validated()
    }

    @Test
    fun settingsStoreRoundTripWithoutSecret() {
        val dir = Files.createTempDirectory("yao-test")
        val file = dir.resolve(".yao/settings.json")
        val store = YaoSettingsStore(file)
        store.save(
            YaoSettings(
                baseUrl = "https://example.com/v1/",
                modelId = "some-model",
                keyFilePath = "C:/keys/yao.key",
                useWireStream = true,
            ),
        )
        val loaded = store.load()
        assertEquals("https://example.com/v1", loaded.baseUrl)
        assertEquals("some-model", loaded.modelId)
        assertEquals("C:/keys/yao.key", loaded.keyFilePath)
        assertTrue(loaded.useWireStream)
        // 设置文件只存路径，不出现密钥字段
        val text = Files.readString(file)
        assertTrue(!text.contains("apiKey"))
    }
}
