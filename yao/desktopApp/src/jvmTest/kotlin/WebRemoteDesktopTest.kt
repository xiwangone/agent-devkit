import web.PendingApprovalInfo
import web.RateLimiter
import web.RemoteHandlers
import web.RemoteSendResult
import web.WebServerConfig
import web.YaoWebServer
import web.accessibleAddresses
import web.validateWebBind
import web.webBindHost
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebRemoteDesktopTest {

    private class FakeHandlers : RemoteHandlers {
        var busyFlag = false
        var pending: PendingApprovalInfo? = null
        val sent = mutableListOf<Pair<String, String>>()
        var stopped = 0
        val decisions = mutableListOf<Triple<String, Boolean, Boolean>>()

        override fun busy(): Boolean = busyFlag
        override fun send(sessionId: String, text: String): RemoteSendResult = when {
            busyFlag -> RemoteSendResult.BUSY
            sessionId != "s1" -> RemoteSendResult.NO_SESSION
            else -> {
                sent += sessionId to text
                RemoteSendResult.ACCEPTED
            }
        }
        override fun stop(): Boolean {
            stopped++
            return busyFlag
        }
        override fun pendingApproval(): PendingApprovalInfo? = pending
        override fun resolveApproval(
            id: String,
            allowed: Boolean,
            allowSession: Boolean,
        ): Boolean {
            if (pending?.id != id) return false
            decisions += Triple(id, allowed, allowSession)
            pending = null
            return true
        }
    }

    private fun tempStore(): SessionStore {
        val root: Path = Files.createTempDirectory("yao-web-remote-test")
        val store = SessionStore(root.resolve("sessions.json"))
        store.save(listOf(ChatSession(id = "s1", title = "远程会话")))
        return store
    }

    @Test
    fun bindValidationAndAddresses() {
        assertEquals("127.0.0.1", webBindHost(lan = false))
        assertEquals("0.0.0.0", webBindHost(lan = true))
        assertFailsWith<IllegalArgumentException> {
            validateWebBind(WebServerConfig(port = 0, token = "t"))
        }
        assertFailsWith<IllegalArgumentException> {
            validateWebBind(WebServerConfig(port = 8765, token = " "))
        }
        val local = accessibleAddresses(WebServerConfig(port = 8765, lan = false, token = "t"))
        assertEquals(listOf("http://127.0.0.1:8765/"), local)
        val lan = accessibleAddresses(WebServerConfig(port = 8765, lan = true, token = "t"))
        assertTrue(lan.first().contains("127.0.0.1"))
    }

    @Test
    fun writeEndpointsAuthApprovalAndAudit() {
        val handlers = FakeHandlers()
        val audit = mutableListOf<String>()
        val server = YaoWebServer(
            tempStore(),
            RateLimiter(maxPerWindow = 100),
            writeRateLimiter = RateLimiter(maxPerWindow = 100),
            handlersProvider = { handlers },
            auditSink = { audit += it },
        )
        val port = 18771
        server.start(WebServerConfig(port = port, lan = false, token = "tok-remote"))
        try {
            // 写接口无 token / 错 token 一律 401，且不触达 handlers。
            assertEquals(
                401,
                http(port, "POST", "/api/sessions/s1/messages", null, """{"text":"hi"}""").first,
            )
            assertEquals(
                401,
                http(port, "POST", "/api/stop", "bad", "{}").first,
            )
            assertTrue(handlers.sent.isEmpty())

            // 发消息接受；不存在的会话 404；空文本 400。
            assertEquals(
                202,
                http(
                    port, "POST", "/api/sessions/s1/messages", "tok-remote",
                    """{"text":"远程你好"}""",
                ).first,
            )
            assertEquals(listOf("s1" to "远程你好"), handlers.sent)
            assertEquals(
                404,
                http(
                    port, "POST", "/api/sessions/nope/messages", "tok-remote",
                    """{"text":"hi"}""",
                ).first,
            )
            assertEquals(
                400,
                http(
                    port, "POST", "/api/sessions/s1/messages", "tok-remote",
                    """{"text":"  "}""",
                ).first,
            )

            // 忙碌时 409。
            handlers.busyFlag = true
            assertEquals(
                409,
                http(
                    port, "POST", "/api/sessions/s1/messages", "tok-remote",
                    """{"text":"hi"}""",
                ).first,
            )

            // 待审批查询与决定流转；过期 id 404。
            handlers.pending = PendingApprovalInfo("call-1", "terminal_exec", "ls", "SESSION")
            val (pendingCode, pendingBody) =
                http(port, "GET", "/api/approvals/pending", "tok-remote", null)
            assertEquals(200, pendingCode)
            assertTrue(pendingBody.contains("terminal_exec"))
            assertEquals(
                404,
                http(
                    port, "POST", "/api/approvals/stale/decision", "tok-remote",
                    """{"allowed":true}""",
                ).first,
            )
            assertEquals(
                200,
                http(
                    port, "POST", "/api/approvals/call-1/decision", "tok-remote",
                    """{"allowed":true,"allowSession":true}""",
                ).first,
            )
            assertEquals(
                listOf(Triple("call-1", true, true)),
                handlers.decisions,
            )
            val (_, emptyBody) =
                http(port, "GET", "/api/approvals/pending", "tok-remote", null)
            assertTrue(emptyBody.contains("\"pending\":null"))

            // 停止生成。
            val (stopCode, stopBody) =
                http(port, "POST", "/api/stop", "tok-remote", "{}")
            assertEquals(200, stopCode)
            assertTrue(stopBody.contains("\"stopped\":true"))

            // 审计记录来源与动作，不含 token 与消息正文。
            assertTrue(audit.any { it.contains("action=send") && it.contains("accepted") })
            assertTrue(audit.any { it.contains("action=approval") })
            assertTrue(audit.any { it.contains("action=stop") })
            assertTrue(audit.none { it.contains("tok-remote") })
            assertTrue(audit.none { it.contains("远程你好") })
        } finally {
            server.stop()
        }
    }

    @Test
    fun writeRateLimitStricterThanRead() {
        val handlers = FakeHandlers()
        val server = YaoWebServer(
            tempStore(),
            RateLimiter(maxPerWindow = 100),
            writeRateLimiter = RateLimiter(maxPerWindow = 2),
            handlersProvider = { handlers },
            auditSink = {},
        )
        val port = 18772
        server.start(WebServerConfig(port = port, lan = false, token = "tok-rl"))
        try {
            repeat(2) {
                assertEquals(
                    202,
                    http(
                        port, "POST", "/api/sessions/s1/messages", "tok-rl",
                        """{"text":"hi"}""",
                    ).first,
                )
            }
            assertEquals(
                429,
                http(
                    port, "POST", "/api/sessions/s1/messages", "tok-rl",
                    """{"text":"hi"}""",
                ).first,
            )
            // 读接口不受写限速影响。
            assertEquals(200, http(port, "GET", "/api/status", "tok-rl", null).first)
            assertFalse(handlers.busyFlag)
        } finally {
            server.stop()
        }
    }

    private fun http(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String?,
    ): Pair<Int, String> {
        var last: Exception? = null
        repeat(20) {
            try {
                val conn = URI("http://127.0.0.1:$port$path").toURL()
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 2_000
                conn.readTimeout = 2_000
                conn.requestMethod = method
                if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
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
