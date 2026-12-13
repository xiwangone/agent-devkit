import platform.HostOs
import platform.applyLaunchAtStartup
import platform.buildLaunchCommand
import platform.linuxAutostartDesktopEntry
import platform.linuxAutostartFile
import platform.trayStatusText
import platform.windowsAutostartCommand
import release.CrashLog
import release.ReleaseInfo
import release.UpdateCheckResult
import release.checkForUpdate
import release.compareVersions
import release.downloadUpdateVerified
import release.parseUpdateManifest
import release.shouldShowOnboarding
import release.verifySha256
import web.PairedDevice
import web.PairingManager
import web.PairingResult
import web.PendingApprovalInfo
import web.RateLimiter
import web.RemoteHandlers
import web.RemoteSendResult
import web.WebServerConfig
import web.YaoWebServer
import web.formatSseEvent
import web.formatSseHeartbeat
import web.hashPairedToken
import web.pairedTokenMatches
import web.revokePairedDevice
import web.sseDurationMillis
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReleaseRemoteTrayDesktopTest {

    @Test
    fun versionCompareSemantics() {
        assertTrue(compareVersions("0.26.0", "0.25.0") > 0)
        assertTrue(compareVersions("v1.0", "1.0.0") == 0)
        assertTrue(compareVersions("1.0.0-beta", "1.0.0") < 0)
        assertTrue(compareVersions("2.0.0", "10.0.0") < 0)
        assertTrue(compareVersions("0.26.1", "0.26.0") > 0)
    }

    @Test
    fun manifestParseValidAndInvalid() {
        val sha = "a".repeat(64)
        val manifest = parseUpdateManifest(
            """{"version":"0.27.0","downloadUrl":"https://example.com/yao.zip",""" +
                """"sha256":"$sha","notes":"hi"}""",
        )
        assertEquals("0.27.0", manifest.version)
        assertEquals(sha, manifest.sha256)
        // url 别名字段与大写哈希归一化
        val alias = parseUpdateManifest(
            """{"version":"v0.27.0","url":"https://example.com/y.zip",""" +
                """"sha256":"${"A".repeat(64)}"}""",
        )
        assertEquals(sha, alias.sha256)
        assertFailsWith<IllegalArgumentException> {
            parseUpdateManifest("""{"version":"0.27.0","sha256":"$sha"}""")
        }
        assertFailsWith<IllegalArgumentException> {
            parseUpdateManifest(
                """{"version":"0.27.0","downloadUrl":"http://example.com/y.zip",""" +
                    """"sha256":"$sha"}""",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            parseUpdateManifest(
                """{"version":"0.27.0","downloadUrl":"https://example.com/y.zip",""" +
                    """"sha256":"xyz"}""",
            )
        }
        assertFailsWith<IllegalArgumentException> { parseUpdateManifest("not json") }
    }

    @Test
    fun updateCheckNotConfiguredAndAvailable() {
        var fetched = false
        val notConfigured = checkForUpdate("", fetcher = {
            fetched = true
            "{}"
        })
        assertEquals(UpdateCheckResult.NotConfigured, notConfigured)
        assertFalse(fetched, "未配置地址不得发请求")
        val sha = "b".repeat(64)
        val available = checkForUpdate(
            "https://example.com/manifest.json",
            currentVersion = "0.26.0",
            fetcher = {
                """{"version":"0.27.0","downloadUrl":"https://example.com/y.zip",""" +
                    """"sha256":"$sha"}"""
            },
        )
        assertTrue(available is UpdateCheckResult.Available)
        val upToDate = checkForUpdate(
            "https://example.com/manifest.json",
            currentVersion = "0.26.0",
            fetcher = {
                """{"version":"0.26.0","downloadUrl":"https://example.com/y.zip",""" +
                    """"sha256":"$sha"}"""
            },
        )
        assertTrue(upToDate is UpdateCheckResult.UpToDate)
    }

    @Test
    fun downloadHashVerifyAndMismatchDeletes() {
        val dir = Files.createTempDirectory("yao-update-test")
        val payload = "fake-installer-bytes".encodeToByteArray()
        val goodSha = release.sha256Hex(payload)
        assertTrue(verifySha256(payload, goodSha.uppercase()))
        assertFalse(verifySha256(payload, "0".repeat(64)))
        val manifest = parseUpdateManifest(
            """{"version":"0.27.0","downloadUrl":"https://example.com/yao-0.27.0.zip",""" +
                """"sha256":"$goodSha"}""",
        )
        val downloaded = downloadUpdateVerified(manifest, dir) {
            ByteArrayInputStream(payload)
        }
        assertEquals("yao-0.27.0.zip", downloaded.fileName.toString())
        assertTrue(Files.readAllBytes(downloaded).contentEquals(payload))
        val badManifest = manifest.copy(sha256 = "0".repeat(64))
        assertFailsWith<IllegalArgumentException> {
            downloadUpdateVerified(badManifest, dir) { ByteArrayInputStream(payload) }
        }
        // 校验失败不留 .part 半成品
        assertTrue(
            Files.list(dir).use { stream ->
                stream.noneMatch { it.fileName.toString().endsWith(".part") }
            },
        )
    }

    @Test
    fun pairingCodeLifecycleExpiryAndAttempts() {
        val manager = PairingManager(ttlMillis = 60_000, maxAttempts = 2)
        assertEquals(
            PairingResult.NoActiveCode,
            manager.verify("123456", "phone", now = 1_000),
        )
        val (code, expiresAt) = manager.generate(now = 1_000)
        assertEquals(61_000, expiresAt)
        assertTrue(code.matches(Regex("\\d{6}")))
        val wrong = manager.verify("000000".takeIf { it != code } ?: "111111", "phone", now = 2_000)
        assertTrue(wrong is PairingResult.WrongCode && wrong.attemptsRemaining == 1)
        val success = manager.verify(code, "安卓手机", now = 3_000)
        assertTrue(success is PairingResult.Success)
        assertEquals("安卓手机", success.device.label)
        assertEquals(hashPairedToken(success.rawToken), success.device.tokenHash)
        // 一次性：成功后旧码作废
        assertEquals(
            PairingResult.NoActiveCode,
            manager.verify(code, "phone", now = 4_000),
        )
        // 过期
        val (code2, _) = manager.generate(now = 10_000)
        assertEquals(
            PairingResult.Expired,
            manager.verify(code2, "phone", now = 70_001),
        )
        // 限次：错满作废，之后正确码也拒绝
        val (code3, _) = manager.generate(now = 100_000)
        val wrongCode = if (code3 == "000000") "111111" else "000000"
        manager.verify(wrongCode, "phone", now = 100_001)
        assertEquals(
            PairingResult.Exhausted,
            manager.verify(wrongCode, "phone", now = 100_002),
        )
        assertEquals(
            PairingResult.NoActiveCode,
            manager.verify(code3, "phone", now = 100_003),
        )
    }

    @Test
    fun pairedTokenMatchAndRevoke() {
        val device = PairedDevice("d1", "手机", 1L, hashPairedToken("raw-token-1"))
        val other = PairedDevice("d2", "平板", 2L, hashPairedToken("raw-token-2"))
        val devices = listOf(device, other)
        assertTrue(pairedTokenMatches(devices, "raw-token-1"))
        assertFalse(pairedTokenMatches(devices, "raw-token-x"))
        assertFalse(pairedTokenMatches(devices, null))
        val afterRevoke = revokePairedDevice(devices, "d1")
        assertEquals(listOf(other), afterRevoke)
        assertFalse(pairedTokenMatches(afterRevoke, "raw-token-1"))
        assertTrue(pairedTokenMatches(afterRevoke, "raw-token-2"))
    }

    @Test
    fun crashLogRecordMaskExportClear() {
        val dir = Files.createTempDirectory("yao-crash-test").resolve("crash")
        val error = IllegalStateException("boom api_key=sk-secretvalue123456")
        val file = CrashLog.record(dir, "main", error, version = "0.26.0")
        val text = Files.readString(file)
        assertTrue(text.contains("version: 0.26.0"))
        assertTrue(text.contains("IllegalStateException"))
        assertFalse(text.contains("sk-secretvalue123456"), "落盘须遮罩: $text")
        assertEquals(listOf(file), CrashLog.list(dir))
        val exported = dir.parent.resolve("export.txt")
        CrashLog.exportMasked(dir, exported)
        val exportText = Files.readString(exported)
        assertTrue(exportText.contains(file.fileName.toString()))
        assertFalse(exportText.contains("sk-secretvalue123456"))
        assertEquals(1, CrashLog.clear(dir))
        assertTrue(CrashLog.list(dir).isEmpty())
        assertFailsWith<IllegalArgumentException> {
            CrashLog.exportMasked(dir, exported)
        }
    }

    @Test
    fun sseEventFormatAndDuration() {
        assertEquals(
            "event: message\ndata: {\"a\":1}\n\n",
            formatSseEvent("message", """{"a":1}"""),
        )
        assertEquals(
            "id: 7\nevent: live\ndata: line1\ndata: line2\n\n",
            formatSseEvent("live", "line1\nline2", id = "7"),
        )
        assertEquals(": heartbeat\n\n", formatSseHeartbeat())
        assertEquals(60_000, sseDurationMillis(null))
        assertEquals(1_000, sseDurationMillis("5"))
        assertEquals(120_000, sseDurationMillis("999999"))
    }

    @Test
    fun onboardingVisibilityAndReleaseInfo() {
        assertTrue(shouldShowOnboarding(onboardingDone = false, hasExistingConfig = false))
        assertFalse(shouldShowOnboarding(onboardingDone = true, hasExistingConfig = false))
        assertFalse(shouldShowOnboarding(onboardingDone = false, hasExistingConfig = true))
        assertEquals("0.30.0", ReleaseInfo.version)
        assertTrue(ReleaseInfo.buildTimeText(null).contains("未知"))
        assertTrue(ReleaseInfo.buildTimeText(0L).contains("包文件时间"))
        val summary = ReleaseInfo.licenseSummaryText()
        assertTrue(summary.contains("Apache-2.0"))
        assertTrue(summary.contains("不捆绑"))
        assertTrue(ReleaseInfo.licenses.none { it.license.contains("AGPL") })
    }

    @Test
    fun autostartCommandsAndLinuxEntry() {
        val win = windowsAutostartCommand(true, listOf("C:\\Program Files\\Yao\\Yao.exe"))
        assertTrue(win.contains("reg") && win.contains("add"))
        assertTrue(win.last() == "/f")
        assertTrue(win.any { it.contains("\"C:\\Program Files\\Yao\\Yao.exe\"") })
        val winOff = windowsAutostartCommand(false, emptyList())
        assertTrue(winOff.contains("delete"))
        val entry = linuxAutostartDesktopEntry(listOf("/opt/yao/Yao"))
        assertTrue(entry.contains("Exec=/opt/yao/Yao"))
        assertTrue(entry.contains("[Desktop Entry]"))
        assertEquals(
            listOf("/opt/yao/Yao"),
            buildLaunchCommand("/opt/yao/Yao", null, null),
        )
        assertEquals(
            listOf("/usr/bin/java", "-cp", "a.jar", "MainKt"),
            buildLaunchCommand("/usr/bin/java", null, "a.jar"),
        )
        assertFailsWith<IllegalStateException> {
            buildLaunchCommand(null, null, null)
        }
        // Linux 写入/移除往返（临时 home）
        val home = Files.createTempDirectory("yao-autostart-test")
        val note = applyLaunchAtStartup(
            enabled = true, os = HostOs.LINUX,
            launchCommand = listOf("/opt/yao/Yao"), home = home,
        )
        assertTrue(note.contains("已写入"))
        assertTrue(Files.exists(linuxAutostartFile(home)))
        applyLaunchAtStartup(enabled = false, os = HostOs.LINUX, home = home)
        assertFalse(Files.exists(linuxAutostartFile(home)))
        // 不支持平台显式报错
        assertFailsWith<IllegalStateException> {
            applyLaunchAtStartup(enabled = true, os = HostOs.OTHER, home = home)
        }
        // Windows 写入失败显式报错
        assertFailsWith<IllegalStateException> {
            applyLaunchAtStartup(
                enabled = true, os = HostOs.WINDOWS,
                launchCommand = listOf("C:\\Yao.exe"), home = home,
                runner = { platform.CommandResult(1, "", "denied") },
            )
        }
        assertTrue(trayStatusText(enabled = true, supported = false).contains("不支持"))
        assertTrue(trayStatusText(enabled = true, supported = true).contains("托盘"))
    }

    private class FakeHandlers : RemoteHandlers {
        var pending: PendingApprovalInfo? = null
        var created = 0
        override fun busy(): Boolean = false
        override fun send(sessionId: String, text: String): RemoteSendResult =
            RemoteSendResult.ACCEPTED
        override fun stop(): Boolean = false
        override fun pendingApproval(): PendingApprovalInfo? = pending
        override fun resolveApproval(
            id: String, allowed: Boolean, allowSession: Boolean,
        ): Boolean = false
        override fun createSession(): String {
            created++
            return "created-$created"
        }
        override fun liveText(sessionId: String): String? =
            if (sessionId == "s1") "生成中…" else null
    }

    private fun tempStore(): SessionStore {
        val root: Path = Files.createTempDirectory("yao-release-remote-test")
        val store = SessionStore(root.resolve("sessions.json"))
        store.save(listOf(ChatSession(id = "s1", title = "远程会话")))
        return store
    }

    @Test
    fun pairingEndpointAndPairedTokenAuthAndRevoke() {
        val devices = mutableListOf<PairedDevice>()
        val audit = mutableListOf<String>()
        val server = YaoWebServer(
            tempStore(),
            RateLimiter(maxPerWindow = 100),
            writeRateLimiter = RateLimiter(maxPerWindow = 100),
            handlersProvider = { FakeHandlers() },
            auditSink = { audit += it },
            pairedDevicesProvider = { devices.toList() },
            onPaired = { devices += it },
        )
        val port = 18781
        server.start(WebServerConfig(port = port, lan = false, token = "main-token"))
        try {
            // 未生成配对码时提交显式 403
            assertEquals(
                403,
                http(port, "POST", "/api/pair", null, """{"code":"123456"}""").first,
            )
            val (code, _) = server.pairingManager.generate()
            val wrongCode = if (code == "000000") "111111" else "000000"
            val (wrongStatus, wrongBody) = http(
                port, "POST", "/api/pair", null,
                """{"code":"$wrongCode","label":"手机"}""",
            )
            assertEquals(401, wrongStatus)
            assertTrue(wrongBody.contains("attemptsRemaining"))
            val (okStatus, okBody) = http(
                port, "POST", "/api/pair", null,
                """{"code":"$code","label":"安卓手机"}""",
            )
            assertEquals(201, okStatus)
            val pairedToken = Regex(""""token":"([^"]+)"""")
                .find(okBody)?.groupValues?.get(1)
            assertTrue(!pairedToken.isNullOrBlank())
            assertEquals(1, devices.size)
            // 配对 token 可鉴权读接口；审计不含配对码与 token
            assertEquals(
                200,
                http(port, "GET", "/api/sessions", pairedToken, null).first,
            )
            assertTrue(audit.none { it.contains(code) })
            assertTrue(audit.none { it.contains(pairedToken!!) })
            // 撤销后立即失效，主 token 不受影响
            devices.clear()
            assertEquals(
                401,
                http(port, "GET", "/api/sessions", pairedToken, null).first,
            )
            assertEquals(
                200,
                http(port, "GET", "/api/sessions", "main-token", null).first,
            )
        } finally {
            server.stop()
        }
    }

    @Test
    fun sseEndpointsSnapshotApprovalAndCreateSession() {
        val handlers = FakeHandlers()
        handlers.pending = PendingApprovalInfo("call-9", "terminal_exec", "ls", "SESSION")
        val server = YaoWebServer(
            tempStore(),
            RateLimiter(maxPerWindow = 100),
            writeRateLimiter = RateLimiter(maxPerWindow = 100),
            handlersProvider = { handlers },
            auditSink = {},
        )
        val port = 18782
        server.start(WebServerConfig(port = port, lan = false, token = "tok-sse"))
        try {
            // 状态带协议与能力清单
            val (_, statusBody) = http(port, "GET", "/api/status", "tok-sse", null)
            assertTrue(statusBody.contains("\"protocol\":2"), statusBody)
            assertTrue(statusBody.contains("approval-events-sse"), statusBody)
            // 新建会话
            val (createStatus, createBody) =
                http(port, "POST", "/api/sessions", "tok-sse", "{}")
            assertEquals(201, createStatus)
            assertTrue(createBody.contains("created-1"))
            // 消息 SSE once：snapshot + live + done
            val (sseStatus, sseBody) = http(
                port, "GET", "/api/sessions/s1/events?once=1", "tok-sse", null,
            )
            assertEquals(200, sseStatus)
            assertTrue(sseBody.contains("event: snapshot"), sseBody)
            assertTrue(sseBody.contains("远程会话"), sseBody)
            assertTrue(sseBody.contains("event: live"), sseBody)
            assertTrue(sseBody.contains("生成中"), sseBody)
            assertTrue(sseBody.contains("event: done"), sseBody)
            // 不存在的会话 404，不开流
            assertEquals(
                404,
                http(port, "GET", "/api/sessions/nope/events?once=1", "tok-sse", null).first,
            )
            // 审批 SSE once：approval 事件带待审批项
            val (approvalStatus, approvalBody) = http(
                port, "GET", "/api/approvals/events?once=1", "tok-sse", null,
            )
            assertEquals(200, approvalStatus)
            assertTrue(approvalBody.contains("event: approval"), approvalBody)
            assertTrue(approvalBody.contains("terminal_exec"), approvalBody)
            // 无 token 401
            assertEquals(
                401,
                http(port, "GET", "/api/approvals/events?once=1", null, null).first,
            )
        } finally {
            server.stop()
        }
    }

    private fun http(
        port: Int,
        method: String,
        path: String,
        bearer: String?,
        body: String?,
    ): Pair<Int, String> {
        val connection = URI("http://127.0.0.1:$port$path").toURL()
            .openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 5_000
        connection.readTimeout = 10_000
        if (bearer != null) {
            connection.setRequestProperty("Authorization", "Bearer $bearer")
        }
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.encodeToByteArray()) }
        }
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream
        else connection.errorStream
        val text = stream?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
        connection.disconnect()
        return status to text
    }
}
