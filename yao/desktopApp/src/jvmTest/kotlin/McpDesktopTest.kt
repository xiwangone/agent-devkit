import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mcp.McpBook
import mcp.McpManager
import mcp.McpServerConfig
import mcp.McpStore
import mcp.McpTransport
import mcp.createMcpTools
import mcp.mcpInputSchema
import mcp.mcpResultToParts
import mcp.mcpToolName
import mcp.parseArgsLines
import mcp.parseKeyValueLines
import mcp.resolveEnv
import mcp.resolveHeaders
import mcp.resolveStdioCommand
import mcp.secretValueViolation
import me.rerere.ai.ui.UIMessagePart
import vault.CredentialDestination
import vault.CredentialPurpose
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpDesktopTest {

    private fun tempStore(): McpStore =
        McpStore(Files.createTempDirectory("yao-mcp").resolve("mcp.json"))

    private fun stdioServer() = McpServerConfig(
        name = "files",
        transport = McpTransport.STDIO,
        command = "npx",
        args = listOf("-y", "@modelcontextprotocol/server-filesystem", "."),
        env = mapOf("NODE_ENV" to "production", "API_KEY" to "\$\$FILES_API_KEY"),
    )

    private fun httpServer() = McpServerConfig(
        name = "remote",
        transport = McpTransport.STREAMABLE_HTTP,
        url = "https://mcp.example.com/mcp",
        headers = mapOf("Authorization" to "Bearer \$\$REMOTE_TOKEN", "X-Client" to "yao"),
    )

    @Test
    fun configRoundTripBothTransports() {
        val store = tempStore()
        val saved = store.save(McpBook(listOf(stdioServer(), httpServer())))
        val loaded = store.load()
        assertEquals(saved, loaded)
        assertEquals(2, loaded.servers.size)
        assertEquals(McpTransport.STDIO, loaded.servers[0].transport)
        assertEquals("\$\$FILES_API_KEY", loaded.servers[0].env["API_KEY"])
        assertEquals("Bearer \$\$REMOTE_TOKEN", loaded.servers[1].headers["Authorization"])
        // 启停与删除走同一存储
        store.setEnabled(loaded.servers[0].id, false)
        assertEquals(false, store.load().servers[0].enabled)
        store.delete(loaded.servers[0].id)
        assertEquals(listOf("remote"), store.load().servers.map { it.name })
    }

    @Test
    fun plaintextSecretsRejected() {
        val store = tempStore()
        // 键名像密钥 + 明文值
        assertFailsWith<IllegalArgumentException> {
            store.save(
                McpBook(
                    listOf(
                        stdioServer().copy(env = mapOf("API_KEY" to "plain-secret-value")),
                    ),
                ),
            )
        }
        // 值命中已知密钥形态（键名不敏感也拦）
        assertFailsWith<IllegalArgumentException> {
            store.save(
                McpBook(
                    listOf(
                        stdioServer().copy(
                            env = mapOf("SETTING" to "sk-1234567890abcdefghijklmnop"),
                        ),
                    ),
                ),
            )
        }
        // Authorization 明文 Bearer
        assertFailsWith<IllegalArgumentException> {
            store.save(
                McpBook(
                    listOf(
                        httpServer().copy(
                            headers = mapOf("Authorization" to "Bearer abcdefghijklmnopqrstuvwxyz"),
                        ),
                    ),
                ),
            )
        }
        // 启动参数里塞明文密钥
        assertFailsWith<IllegalArgumentException> {
            store.save(
                McpBook(
                    listOf(stdioServer().copy(args = listOf("--api-key=plain-secret-value"))),
                ),
            )
        }
        // URL 内嵌口令
        assertFailsWith<IllegalArgumentException> {
            store.save(
                McpBook(
                    listOf(httpServer().copy(url = "https://user:pass@mcp.example.com/mcp")),
                ),
            )
        }
        // 普通非密钥值与凭证引用放行
        assertNull(secretValueViolation("NODE_ENV", "production"))
        assertNull(secretValueViolation("API_KEY", "\$\$MY_KEY"))
        assertNull(secretValueViolation("Authorization", "Bearer \$\$MY_TOKEN"))
        assertNotNull(secretValueViolation("API_KEY", "plain"))
    }

    @Test
    fun transportValidation() {
        val store = tempStore()
        // stdio 缺命令
        assertFailsWith<IllegalArgumentException> {
            store.save(McpBook(listOf(stdioServer().copy(command = ""))))
        }
        // stdio 混填 URL
        assertFailsWith<IllegalArgumentException> {
            store.save(McpBook(listOf(stdioServer().copy(url = "https://mcp.example.com"))))
        }
        // HTTP 混填命令
        assertFailsWith<IllegalArgumentException> {
            store.save(McpBook(listOf(httpServer().copy(command = "npx"))))
        }
        // HTTP 明文 http 非本地拒绝，本地放行
        assertFailsWith<IllegalArgumentException> {
            store.save(McpBook(listOf(httpServer().copy(url = "http://mcp.example.com/mcp"))))
        }
        store.save(McpBook(listOf(httpServer().copy(url = "http://localhost:8080/mcp"))))
        // 名称非法与重名
        assertFailsWith<IllegalArgumentException> {
            store.save(McpBook(listOf(stdioServer().copy(name = "bad name!"))))
        }
        assertFailsWith<IllegalArgumentException> {
            store.save(McpBook(listOf(stdioServer(), stdioServer().copy(command = "uvx"))))
        }
        // 超时越界
        assertFailsWith<IllegalArgumentException> {
            store.save(McpBook(listOf(stdioServer().copy(timeoutSeconds = 0))))
        }
    }

    @Test
    fun corruptConfigFileBacksUpAndFallsBack() {
        val dir = Files.createTempDirectory("yao-mcp-corrupt")
        val file = dir.resolve("mcp.json")
        Files.writeString(file, "{not json")
        // 损坏时备份原件并回退空表继续运行，原件在保存前不被覆盖。
        assertEquals(emptyList(), McpStore(file).load().servers)
        assertEquals("{not json", Files.readString(file))
        val backups = Files.list(dir).use { stream ->
            stream.filter { it.fileName.toString().contains(".corrupt-") }.toList()
        }
        assertEquals(1, backups.size)
        assertEquals("{not json", Files.readString(backups[0]))
    }

    @Test
    fun credentialRefsResolveThroughPurposeGate() {
        val seen = mutableListOf<Pair<String, CredentialPurpose>>()
        val resolver = { name: String, purpose: CredentialPurpose, _: CredentialDestination? ->
            seen += name to purpose
            if (name == "FILES_API_KEY" || name == "REMOTE_TOKEN") "resolved-value" else null
        }
        val env = stdioServer().resolveEnvForTest(resolver)
        assertEquals("production", env["NODE_ENV"])
        assertEquals("resolved-value", env["API_KEY"])
        val headers = httpServer().resolveHeadersForTest(resolver)
        assertEquals("Bearer resolved-value", headers["Authorization"])
        assertEquals("yao", headers["X-Client"])
        assertEquals(
            listOf(
                "FILES_API_KEY" to CredentialPurpose.ENV_INJECT,
                "REMOTE_TOKEN" to CredentialPurpose.HTTP_HEADER,
            ),
            seen,
        )
        // 未授权引用抛错，只报凭证名
        val error = assertFailsWith<IllegalStateException> {
            stdioServer().copy(env = mapOf("API_KEY" to "\$\$MISSING_KEY"))
                .resolveEnvForTest(resolver)
        }
        assertTrue(error.message.orEmpty().contains("MISSING_KEY"))
    }

    @Test
    fun formLineParsing() {
        assertEquals(listOf("-y", "pkg"), parseArgsLines("-y\n\n pkg \n"))
        assertEquals(
            mapOf("A" to "1", "B" to "\$\$KEY"),
            parseKeyValueLines("A=1\nB=\$\$KEY", '='),
        )
        assertEquals(
            mapOf("Authorization" to "Bearer \$\$TOKEN"),
            parseKeyValueLines("Authorization: Bearer \$\$TOKEN", ':'),
        )
        assertFailsWith<IllegalArgumentException> { parseKeyValueLines("no-separator", '=') }
    }

    @Test
    fun inputSchemaInlinesLocalRefs() {
        val properties = Json.parseToJsonElement(
            """{"path":{"${'$'}ref":"#/${'$'}defs/Path"},"mode":{"type":"string","enum":["a","b"]}}""",
        ).jsonObject
        val defs = Json.parseToJsonElement(
            """{"Path":{"type":"string","description":"文件路径"}}""",
        ).jsonObject
        val schema = mcpInputSchema(properties, listOf("path"), defs)
        val path = schema.properties["path"]!!.jsonObject
        assertEquals("string", path["type"]!!.jsonPrimitive.content)
        assertEquals("文件路径", path["description"]!!.jsonPrimitive.content)
        assertEquals(listOf("path"), schema.required)
        // enum 字面数据不动
        assertTrue(schema.properties["mode"].toString().contains("\"a\""))
        // 空 schema 不炸
        assertEquals(0, mcpInputSchema(null, null, null).properties.size)
    }

    @Test
    fun toolNamingSanitizedAndUnique() {
        assertEquals("mcp__files__read_file", mcpToolName("files", "read_file"))
        assertEquals("mcp__files__read_file", mcpToolName("files", "read.file"))
        val longA = mcpToolName("server", "a".repeat(80))
        val longB = mcpToolName("server", "a".repeat(79) + "b")
        assertTrue(longA.length <= 64)
        assertTrue(longA != longB)
    }

    @Test
    fun windowsStdioCommandResolution() {
        val lookup = { name: String -> name == "npx.cmd" }
        assertEquals("npx.cmd", resolveStdioCommand("npx", "Windows 11", lookup))
        assertEquals("npx", resolveStdioCommand("npx", "Linux", lookup))
        assertEquals(
            "C:\\tools\\server.exe",
            resolveStdioCommand("C:\\tools\\server.exe", "Windows 11", lookup),
        )
        assertEquals("uvx", resolveStdioCommand("uvx", "Windows 11") { false })
    }

    @Test
    fun resultPartsEnvelopeAndEmpty() {
        val ok = mcpResultToParts(
            "files", "read_file",
            CallToolResult(listOf(TextContent("hello", null, null)), false, null, null),
        )
        assertEquals("hello", (ok.single() as UIMessagePart.Text).text)

        val failed = mcpResultToParts(
            "files", "read_file",
            CallToolResult(listOf(TextContent("boom", null, null)), true, null, null),
        )
        assertEquals(2, failed.size)
        val envelope = Json.parseToJsonElement(
            (failed.first() as UIMessagePart.Text).text,
        ).jsonObject
        assertNotNull(envelope["error"])
        assertEquals("files", envelope["server"]!!.jsonPrimitive.content)

        val empty = mcpResultToParts(
            "files", "noop",
            CallToolResult(emptyList(), false, null, null),
        )
        assertTrue((empty.single() as UIMessagePart.Text).text.contains("无返回内容"))
    }

    @Test
    fun managerCallFailuresAreVisibleEnvelopes() = runBlocking {
        val store = tempStore()
        val disabled = stdioServer().copy(enabled = false)
        store.save(McpBook(listOf(disabled)))
        val manager = McpManager(store, { _, _, _ -> null }) {
            Files.createTempDirectory("yao-mcp-ws")
        }
        // 未配置的服务器
        val missing = manager.call("no-such-id", "read_file", JsonObject(emptyMap()))
        assertTrue((missing.single() as UIMessagePart.Text).text.contains("\"error\""))
        // 已停用的服务器不连接、不静默
        val stopped = manager.call(disabled.id, "read_file", JsonObject(emptyMap()))
        assertTrue((stopped.single() as UIMessagePart.Text).text.contains("已停用"))
        // 冷启动工具集只有刷新工具，且走审批
        val tools = createMcpTools(manager)
        assertEquals(listOf("mcp_refresh"), tools.map { it.name })
        assertTrue(tools.single().needsApproval(JsonObject(emptyMap())))
    }
}

// 测试里借用配置的解析入口（与连接层同一路径）
private fun McpServerConfig.resolveEnvForTest(
    resolver: (String, CredentialPurpose, CredentialDestination?) -> String?,
): Map<String, String> = resolveEnv(resolver)

private fun McpServerConfig.resolveHeadersForTest(
    resolver: (String, CredentialPurpose, CredentialDestination?) -> String?,
): Map<String, String> = resolveHeaders(resolver)
