import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import providers.ProviderBook
import web.DEBUG_LOG_TAIL_CAP
import web.DebugDataProvider
import web.DebugSelfTestCheck
import web.DebugToolInfo
import web.DebugVaultMeta
import web.PendingApprovalInfo
import web.RateLimiter
import web.RemoteHandlers
import web.RemoteSendResult
import web.WebServerConfig
import web.YaoWebServer
import web.buildMaskedConfig
import web.isLoopbackAddress
import web.maskDebugText
import web.maskSecretRef
import web.validateWebBind
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DebugApiDesktopTest {

    private class FakeHandlers : RemoteHandlers {
        var busyFlag = false
        var stopped = 0
        val switched = mutableListOf<String>()
        override fun busy(): Boolean = busyFlag
        override fun send(sessionId: String, text: String): RemoteSendResult =
            RemoteSendResult.ACCEPTED
        override fun stop(): Boolean {
            stopped++
            return busyFlag
        }
        override fun pendingApproval(): PendingApprovalInfo? = null
        override fun resolveApproval(id: String, allowed: Boolean, allowSession: Boolean) = false
        override fun switchSession(sessionId: String): Boolean {
            if (busyFlag) return false
            switched += sessionId
            return true
        }
    }

    private class FakeProvider : DebugDataProvider {
        override fun tools() = listOf(
            DebugToolInfo("terminal_exec", "SESSION", true),
            DebugToolInfo("vault_export_file", "SPECIAL_SINGLE", true),
            DebugToolInfo("search", "SESSION", false),
        )
        override fun providerCount() = 2
        override fun tailnetState() = "RUNNING" to listOf("100.66.66.9")
        override fun maskedConfig() = buildJsonObject {
            put("apiKeyRef", "\$\$MY_KEY")
            put("debugTokenSet", true)
        }
        override fun vaultMeta() = listOf(
            DebugVaultMeta(
                name = "MY_KEY", type = "api-key", group = "AI",
                description = "demo", createdAt = 1, updatedAt = 2,
                authorizedPurposes = mapOf("http_exec" to 999L),
            ),
        )
        override fun logTail(tail: Int) = listOf(
            "debug-audit.log" to (1..600).map { "line-$it token=should-not-appear" }
                .takeLast(tail.coerceAtMost(DEBUG_LOG_TAIL_CAP))
                .map(::maskDebugText),
        )
        override fun selfTest() = listOf(
            DebugSelfTestCheck("settings-valid", true, "ok"),
            DebugSelfTestCheck("tools-registered", true, "count=3"),
        )
    }

    private fun tempStore(): SessionStore {
        val root: Path = Files.createTempDirectory("yao-debug-test")
        val store = SessionStore(root.resolve("sessions.json"))
        store.save(
            listOf(
                ChatSession(
                    id = "s1",
                    title = "调试会话",
                    messages = listOf(
                        UIMessage(
                            role = MessageRole.USER,
                            parts = listOf(
                                UIMessagePart.Text(
                                    "key is sk-1234567890abcdef and Bearer abcdefghijklmnop",
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        return store
    }

    private fun server(
        handlers: FakeHandlers,
        audit: MutableList<String>,
        debugLimiter: RateLimiter = RateLimiter(maxPerWindow = 100),
        remote: (String) -> String = { it },
    ) = YaoWebServer(
        tempStore(),
        RateLimiter(maxPerWindow = 100),
        writeRateLimiter = RateLimiter(maxPerWindow = 100),
        handlersProvider = { handlers },
        auditSink = {},
        debugRateLimiter = debugLimiter,
        debugWriteRateLimiter = RateLimiter(maxPerWindow = 100),
        debugProvider = FakeProvider(),
        debugAuditSink = { audit += it },
        remoteAddressProvider = remote,
    )

    @Test
    fun loopbackAndMaskingUnits() {
        assertTrue(isLoopbackAddress("127.0.0.1"))
        assertTrue(isLoopbackAddress("127.5.6.7"))
        assertTrue(isLoopbackAddress("::1"))
        assertTrue(isLoopbackAddress("[::1]"))
        assertFalse(isLoopbackAddress("192.168.1.10"))
        assertFalse(isLoopbackAddress("100.66.66.9"))
        assertFalse(isLoopbackAddress(null))
        assertFalse(isLoopbackAddress("127.0.0.999"))

        val masked = maskDebugText(
            "Authorization: Bearer abcdefghij api_key=plainsecret " +
                "sk-1234567890abcdef ref=\$\$MY_KEY",
        )
        assertFalse(masked.contains("abcdefghij"))
        assertFalse(masked.contains("plainsecret"))
        assertFalse(masked.contains("sk-1234567890abcdef"))
        assertTrue(masked.contains("\$\$MY_KEY"))
        assertEquals("\$\$MY_KEY", maskSecretRef("\$\$MY_KEY"))
        assertEquals("***", maskSecretRef("plainsecret"))
        assertEquals("", maskSecretRef(""))

        // 配置遮罩：明文密钥与 token 值都不出现，引用名保留。
        val settings = YaoSettings(
            webToken = "web-token-value-123456",
            debugEnabled = true,
            debugToken = "debug-token-value-123456",
            keyFilePath = "/home/user/secret/key.txt",
        )
        val book = ProviderBook(
            providers = listOf(
                ProviderSetting.OpenAI(name = "A", apiKey = "\$\$MY_KEY"),
                ProviderSetting.OpenAI(name = "B", apiKey = "sk-plainsecretvalue"),
            ),
        )
        val config = buildMaskedConfig(settings, book).toString()
        assertTrue(config.contains("\$\$MY_KEY"))
        assertFalse(config.contains("sk-plainsecretvalue"))
        assertFalse(config.contains("web-token-value-123456"))
        assertFalse(config.contains("debug-token-value-123456"))
        assertFalse(config.contains("/home/user/secret"))
        assertTrue(config.contains("key.txt"))

        // 开启校验：token 未设/太短/与 Web token 相同都拒绝，不静默。
        assertFailsWith<IllegalArgumentException> {
            validateWebBind(
                WebServerConfig(token = "webtok", debugEnabled = true, debugToken = ""),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            validateWebBind(
                WebServerConfig(
                    token = "same-token-value-123",
                    debugEnabled = true,
                    debugToken = "same-token-value-123",
                ),
            )
        }
        // 调试配置不合法只关调试接口，整份设置不重置。
        assertFalse(YaoSettings(debugEnabled = true, debugToken = "short").validated().debugEnabled)
    }

    @Test
    fun disabledByDefaultRejectsExplicitly() {
        val audit = mutableListOf<String>()
        val server = server(FakeHandlers(), audit)
        val port = 18781
        server.start(WebServerConfig(port = port, token = "web-token-123456"))
        try {
            val (code, body) = http(port, "GET", "/debug/status", "anything", null)
            assertEquals(403, code)
            assertTrue(body.contains("debug interface disabled"))
            assertEquals(403, http(port, "POST", "/debug/selftest", "anything", "{}").first)
            assertTrue(audit.any { it.contains("rejected:disabled") })
            assertTrue(audit.none { it.contains("anything") })
        } finally {
            server.stop()
        }
    }

    @Test
    fun enabledAuthEndpointsAndAudit() {
        val handlers = FakeHandlers()
        val audit = mutableListOf<String>()
        val server = server(handlers, audit)
        val port = 18782
        val debugToken = "debug-token-value-123456"
        server.start(
            WebServerConfig(
                port = port,
                token = "web-token-value-123456",
                debugEnabled = true,
                debugToken = debugToken,
            ),
        )
        try {
            // 无 token / 错 token / Web token 都不通用。
            assertEquals(401, http(port, "GET", "/debug/status", null, null).first)
            assertEquals(401, http(port, "GET", "/debug/status", "wrong", null).first)
            assertEquals(
                401,
                http(port, "GET", "/debug/status", "web-token-value-123456", null).first,
            )

            // X-Yao-Debug-Token 头与 Bearer 两种鉴权都通。
            val (statusCode, statusBody) =
                http(port, "GET", "/debug/status", debugToken, null, header = true)
            assertEquals(200, statusCode)
            assertTrue(statusBody.contains("\"version\":\"0.30.0\""))
            assertTrue(statusBody.contains("\"toolCount\":3"))
            assertTrue(statusBody.contains("\"sessionCount\":1"))
            assertTrue(statusBody.contains("\"providerCount\":2"))
            assertTrue(statusBody.contains("\"state\":\"RUNNING\""))
            assertFalse(statusBody.contains(debugToken))

            val (_, toolsBody) = http(port, "GET", "/debug/tools", debugToken, null)
            assertTrue(toolsBody.contains("vault_export_file"))
            assertTrue(toolsBody.contains("SPECIAL_SINGLE"))

            // 会话导出遮罩密钥形状；不存在 404。
            val (exportCode, exportBody) =
                http(port, "GET", "/debug/sessions/s1/export", debugToken, null)
            assertEquals(200, exportCode)
            assertFalse(exportBody.contains("sk-1234567890abcdef"))
            assertFalse(exportBody.contains("abcdefghijklmnop"))
            assertEquals(
                404,
                http(port, "GET", "/debug/sessions/nope/export", debugToken, null).first,
            )

            // 日志 tail 封顶且遮罩。
            val (_, logsBody) =
                http(port, "GET", "/debug/logs?tail=10000", debugToken, null)
            assertTrue(logsBody.contains("\"tail\":$DEBUG_LOG_TAIL_CAP"))
            assertFalse(logsBody.contains("should-not-appear"))
            assertEquals(
                DEBUG_LOG_TAIL_CAP,
                Regex("line-").findAll(logsBody).count(),
            )

            val (_, configBody) = http(port, "GET", "/debug/config", debugToken, null)
            assertTrue(configBody.contains("\$\$MY_KEY"))
            assertFalse(configBody.contains(debugToken))

            val (_, vaultBody) = http(port, "GET", "/debug/vault/meta", debugToken, null)
            assertTrue(vaultBody.contains("MY_KEY"))
            assertTrue(vaultBody.contains("http_exec"))
            assertFalse(vaultBody.contains("valueEncrypted"))

            // 自检与最小写动作。
            val (selfCode, selfBody) =
                http(port, "POST", "/debug/selftest", debugToken, "{}")
            assertEquals(200, selfCode)
            assertTrue(selfBody.contains("\"passed\":2"))

            assertEquals(
                200,
                http(
                    port, "POST", "/debug/action", debugToken,
                    """{"action":"switch_session","sessionId":"s1"}""",
                ).first,
            )
            assertEquals(listOf("s1"), handlers.switched)
            assertEquals(
                404,
                http(
                    port, "POST", "/debug/action", debugToken,
                    """{"action":"switch_session","sessionId":"nope"}""",
                ).first,
            )
            handlers.busyFlag = true
            assertEquals(
                409,
                http(
                    port, "POST", "/debug/action", debugToken,
                    """{"action":"switch_session","sessionId":"s1"}""",
                ).first,
            )
            val (_, stopBody) = http(
                port, "POST", "/debug/action", debugToken, """{"action":"stop"}""",
            )
            assertTrue(stopBody.contains("\"stopped\":true"))
            assertEquals(
                400,
                http(
                    port, "POST", "/debug/action", debugToken,
                    """{"action":"delete_everything"}""",
                ).first,
            )

            // 审计记来源/动作/结果，不记 token 与消息正文。
            assertTrue(audit.any { it.contains("action=debug:status") && it.contains("ok") })
            assertTrue(audit.any { it.contains("rejected:unauthorized") })
            assertTrue(audit.none { it.contains(debugToken) })
            assertTrue(audit.none { it.contains("sk-1234567890abcdef") })
        } finally {
            server.stop()
        }
    }

    @Test
    fun nonLoopbackRejectedAndRateLimited() {
        val audit = mutableListOf<String>()
        val debugToken = "debug-token-value-123456"
        // 模拟局域网来源：即使 token 正确也拒绝（LAN 绑定不开放调试端点）。
        val lanServer = server(FakeHandlers(), audit, remote = { "192.168.1.10" })
        lanServer.start(
            WebServerConfig(
                port = 18783, lan = true, token = "web-token-value-123456",
                debugEnabled = true, debugToken = debugToken,
            ),
        )
        try {
            val (code, body) = http(18783, "GET", "/debug/status", debugToken, null)
            assertEquals(403, code)
            assertTrue(body.contains("loopback only"))
            assertTrue(audit.any { it.contains("rejected:non-loopback") })
        } finally {
            lanServer.stop()
        }

        val audit2 = mutableListOf<String>()
        val limited = server(
            FakeHandlers(), audit2,
            debugLimiter = RateLimiter(maxPerWindow = 2),
        )
        limited.start(
            WebServerConfig(
                port = 18784, token = "web-token-value-123456",
                debugEnabled = true, debugToken = debugToken,
            ),
        )
        try {
            repeat(2) {
                assertEquals(200, http(18784, "GET", "/debug/status", debugToken, null).first)
            }
            assertEquals(429, http(18784, "GET", "/debug/status", debugToken, null).first)
            assertTrue(audit2.any { it.contains("rejected:rate-limited") })
        } finally {
            limited.stop()
        }
    }

    private fun http(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String?,
        header: Boolean = false,
    ): Pair<Int, String> {
        var last: Exception? = null
        repeat(20) {
            try {
                val conn = URI("http://127.0.0.1:$port$path").toURL()
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 2_000
                conn.readTimeout = 2_000
                conn.requestMethod = method
                if (token != null) {
                    if (header) conn.setRequestProperty("X-Yao-Debug-Token", token)
                    else conn.setRequestProperty("Authorization", "Bearer $token")
                }
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write(body.encodeToByteArray()) }
                }
                val code = conn.responseCode
                val text = (if (code < 400) conn.inputStream else conn.errorStream)
                    ?.readBytes()?.decodeToString() ?: ""
                return code to text
            } catch (e: Exception) {
                last = e
                Thread.sleep(250)
            }
        }
        throw last ?: IllegalStateException("http failed")
    }
}
