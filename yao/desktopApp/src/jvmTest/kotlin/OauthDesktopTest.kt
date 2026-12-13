import oauth.LoopbackCallbackServer
import oauth.OAuthAccount
import oauth.OAuthException
import oauth.OAuthProvider
import oauth.OAuthStore
import oauth.buildAuthorizeUrl
import oauth.codeChallenge
import oauth.generatePkce
import oauth.needsRefresh
import oauth.parseTokenResponse
import vault.LocalKeyCipher
import vault.VaultLock
import vault.VaultStore
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OauthDesktopTest {

    // ------------------------------------------------ needsRefresh

    @Test
    fun needsRefreshBoundaries() {
        val account = OAuthAccount(
            provider = OAuthProvider.CODEX,
            accessToken = "access-demo",
            expiresAtMillis = 1_000_000,
        )
        // 远未到期、且不在提前窗口内。
        assertFalse(needsRefresh(account, nowMillis = 0))
        // 提前窗口边界前一毫秒：不需要。
        assertFalse(needsRefresh(account, nowMillis = 1_000_000 - 300_000 - 1))
        // 恰好进入提前窗口（边界含等号）：需要。
        assertTrue(needsRefresh(account, nowMillis = 1_000_000 - 300_000))
        // 已过期：需要。
        assertTrue(needsRefresh(account, nowMillis = 1_000_001))
        // 自定义 skew=0：过期时刻才需要。
        assertFalse(needsRefresh(account, nowMillis = 999_999, skewMs = 0))
        assertTrue(needsRefresh(account, nowMillis = 1_000_000, skewMs = 0))
        // 未知有效期（0）：按需要刷新处理。
        assertTrue(needsRefresh(account.copy(expiresAtMillis = 0), nowMillis = 0))
    }

    // --------------------------------------------- parseTokenResponse

    @Test
    fun parseTokenResponseFull() {
        val account = parseTokenResponse(
            json = """{"access_token":"a1","refresh_token":"r1","expires_in":3600,"scope":"openid profile"}""",
            provider = OAuthProvider.CODEX,
            nowMillis = 10_000,
            accountLabel = "demo@example.com",
        )
        assertEquals(OAuthProvider.CODEX, account.provider)
        assertEquals("a1", account.accessToken)
        assertEquals("r1", account.refreshToken)
        assertEquals(10_000 + 3_600_000, account.expiresAtMillis)
        assertEquals("openid profile", account.scopes)
        assertEquals("demo@example.com", account.accountLabel)
    }

    @Test
    fun parseTokenResponseKeepsPreviousWhenFieldsMissing() {
        val previous = OAuthAccount(
            provider = OAuthProvider.GEMINI,
            accountLabel = "old@example.com",
            accessToken = "old-access",
            refreshToken = "old-refresh",
            expiresAtMillis = 555_000,
            scopes = "openid",
        )
        // 刷新响应常不回发 refresh_token / expires_in / scope：保留旧值。
        val refreshed = parseTokenResponse(
            json = """{"access_token":"new-access"}""",
            provider = OAuthProvider.GEMINI,
            nowMillis = 20_000,
            previous = previous,
        )
        assertEquals("new-access", refreshed.accessToken)
        assertEquals("old-refresh", refreshed.refreshToken)
        assertEquals(555_000, refreshed.expiresAtMillis)
        assertEquals("openid", refreshed.scopes)
        assertEquals("old@example.com", refreshed.accountLabel)

        // 无旧值且缺 expires_in：过期时刻记为未知（0）。
        val fresh = parseTokenResponse(
            json = """{"access_token":"only"}""",
            provider = OAuthProvider.GROK,
            nowMillis = 20_000,
        )
        assertNull(fresh.refreshToken)
        assertEquals(0, fresh.expiresAtMillis)
    }

    @Test
    fun parseTokenResponseRejectsErrorAndMissingAccess() {
        val error = assertFailsWith<OAuthException> {
            parseTokenResponse(
                json = """{"error":"invalid_grant"}""",
                provider = OAuthProvider.CODEX,
                nowMillis = 0,
            )
        }
        assertEquals("invalid_grant", error.errorCode)

        assertFailsWith<OAuthException> {
            parseTokenResponse(
                json = """{"refresh_token":"r-only"}""",
                provider = OAuthProvider.CODEX,
                nowMillis = 0,
            )
        }
        assertFailsWith<OAuthException> {
            parseTokenResponse(
                json = "not json",
                provider = OAuthProvider.CODEX,
                nowMillis = 0,
            )
        }
    }

    // ------------------------------------------------------ PKCE / URL

    @Test
    fun pkceChallengeMatchesRfc7636Vector() {
        // RFC 7636 附录 B 的已知向量。
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            codeChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        )
        val pair = generatePkce()
        assertEquals(codeChallenge(pair.verifier), pair.challenge)
        assertFalse(pair.verifier.contains('='))
        assertFalse(pair.challenge.contains('='))
    }

    @Test
    fun codexAuthorizeUrlParams() {
        val url = buildAuthorizeUrl(
            provider = OAuthProvider.CODEX,
            redirectUri = "http://localhost:1455/auth/callback",
            state = "state-demo",
            pkceChallenge = "challenge-demo",
        )
        assertTrue(url.startsWith("https://auth.openai.com/oauth/authorize?"))
        val params = queryParams(url)
        assertEquals("code", params["response_type"])
        assertEquals("http://localhost:1455/auth/callback", params["redirect_uri"])
        assertEquals("state-demo", params["state"])
        assertEquals("challenge-demo", params["code_challenge"])
        assertEquals("S256", params["code_challenge_method"])
        assertTrue(params["scope"]!!.contains("offline_access"))
        assertTrue(params["client_id"]!!.isNotBlank())

        // Codex 缺 PKCE challenge 显式拒绝。
        assertFailsWith<IllegalArgumentException> {
            buildAuthorizeUrl(
                provider = OAuthProvider.CODEX,
                redirectUri = "http://localhost:1455/auth/callback",
                state = "state-demo",
            )
        }
    }

    @Test
    fun geminiAuthorizeUrlParams() {
        val url = buildAuthorizeUrl(
            provider = OAuthProvider.GEMINI,
            redirectUri = "http://localhost:51121/oauth-callback",
            state = "state-demo",
        )
        assertTrue(url.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"))
        val params = queryParams(url)
        assertEquals("code", params["response_type"])
        assertEquals("http://localhost:51121/oauth-callback", params["redirect_uri"])
        assertEquals("state-demo", params["state"])
        assertEquals("offline", params["access_type"])
        assertEquals("consent", params["prompt"])
        assertTrue(params["client_id"]!!.isNotBlank())
        assertFalse(params.containsKey("code_challenge"))
    }

    @Test
    fun grokHasNoAuthorizeUrl() {
        // Grok 走设备码流程，构造授权 URL 显式拒绝而非编造端点。
        assertFailsWith<IllegalArgumentException> {
            buildAuthorizeUrl(
                provider = OAuthProvider.GROK,
                redirectUri = "http://localhost:1455/auth/callback",
                state = "state-demo",
            )
        }
    }

    // ------------------------------------------- loopback state 校验

    @Test
    fun loopbackRejectsStateMismatch() {
        val server = LoopbackCallbackServer(
            expectedState = "expected-state",
            callbackPath = "/auth/callback",
            candidatePorts = listOf(0),
            timeoutMs = 10_000,
        ).start()
        val failure = arrayOfNulls<Throwable>(1)
        val waiter = thread {
            runCatching { server.awaitCode() }
                .onFailure { failure[0] = it }
        }
        val status = httpGet(
            "http://127.0.0.1:${server.port}/auth/callback?code=demo-code&state=wrong-state",
        )
        assertEquals(200, status)
        waiter.join(10_000)
        assertFalse(waiter.isAlive)
        val error = failure[0]
        assertTrue(error is OAuthException, "expected OAuthException, got $error")
        assertTrue(error.message!!.contains("state"))
    }

    @Test
    fun loopbackAcceptsMatchingState() {
        val server = LoopbackCallbackServer(
            expectedState = "expected-state",
            callbackPath = "/oauth-callback",
            candidatePorts = listOf(0),
            timeoutMs = 10_000,
        ).start()
        assertEquals(
            "http://localhost:${server.port}/oauth-callback",
            server.redirectUri,
        )
        var received: String? = null
        val waiter = thread {
            received = server.awaitCode()
        }
        val status = httpGet(
            "http://127.0.0.1:${server.port}/oauth-callback?code=demo-code&state=expected-state",
        )
        assertEquals(200, status)
        waiter.join(10_000)
        assertFalse(waiter.isAlive)
        assertEquals("demo-code", received)
    }

    @Test
    fun loopbackTimesOutExplicitly() {
        val server = LoopbackCallbackServer(
            expectedState = "expected-state",
            callbackPath = "/auth/callback",
            candidatePorts = listOf(0),
            timeoutMs = 300,
        ).start()
        val error = assertFailsWith<OAuthException> { server.awaitCode() }
        assertTrue(error.message!!.contains("超时"))
    }

    // -------------------------------------------------------- 存储

    @Test
    fun storeRoundTripAndNoPlaintextOnDisk() {
        val dir = Files.createTempDirectory("yao-oauth-test")
        val store = newStore(dir)
        val account = OAuthAccount(
            provider = OAuthProvider.CODEX,
            accountLabel = "demo@example.com",
            accessToken = "access-plain-must-not-appear",
            refreshToken = "refresh-plain-must-not-appear",
            expiresAtMillis = 1_234_567_890,
            scopes = "openid profile email offline_access",
        )
        store.save(account)
        assertTrue(store.exists(OAuthProvider.CODEX))
        assertFalse(store.exists(OAuthProvider.GEMINI))

        store.grantSession(OAuthProvider.CODEX)
        assertEquals(account, store.load(OAuthProvider.CODEX))
        assertNull(store.load(OAuthProvider.GEMINI))

        // 落盘文件（凭证表）不得含令牌明文。
        val onDisk = Files.readString(dir.resolve(VaultStore.CREDENTIALS_FILE))
        assertFalse(onDisk.contains("access-plain-must-not-appear"))
        assertFalse(onDisk.contains("refresh-plain-must-not-appear"))

        // 列表脱敏：不含令牌。
        val listed = store.list()
        assertEquals(1, listed.size)
        assertEquals(OAuthProvider.CODEX, listed[0].provider)
        assertEquals("demo@example.com", listed[0].accountLabel)
        assertEquals(1_234_567_890, listed[0].expiresAtMillis)
        assertFalse(listed.toString().contains("must-not-appear"))

        // 覆盖保存后读到新值；删除后不存在。
        val updated = account.copy(accessToken = "access-v2-must-not-appear")
        store.save(updated)
        store.grantSession(OAuthProvider.CODEX)
        assertEquals(updated, store.load(OAuthProvider.CODEX))
        assertFalse(
            Files.readString(dir.resolve(VaultStore.CREDENTIALS_FILE))
                .contains("access-v2-must-not-appear"),
        )
        assertTrue(store.delete(OAuthProvider.CODEX))
        assertFalse(store.exists(OAuthProvider.CODEX))
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun storeLoadWithoutGrantFailsExplicitly() {
        val dir = Files.createTempDirectory("yao-oauth-test")
        val store = newStore(dir)
        store.save(
            OAuthAccount(
                provider = OAuthProvider.GROK,
                accessToken = "access-demo",
                refreshToken = "refresh-demo",
            ),
        )
        // 未授予会话授权：显式失败，与「不存在」区分，不静默返回 null。
        assertFailsWith<OAuthException> { store.load(OAuthProvider.GROK) }
        store.grantSession(OAuthProvider.GROK)
        assertEquals("access-demo", store.load(OAuthProvider.GROK)?.accessToken)
        store.revokeSession(OAuthProvider.GROK)
        assertFailsWith<OAuthException> { store.load(OAuthProvider.GROK) }
    }

    // ------------------------------------------------------------ 辅助

    private fun newStore(dir: Path): OAuthStore {
        val lock = VaultLock(dir)
        return OAuthStore(VaultStore(dir, LocalKeyCipher(dir), lock))
    }

    private fun queryParams(url: String): Map<String, String> {
        val query = URI(url).rawQuery ?: return emptyMap()
        return query.split('&').associate { pair ->
            val idx = pair.indexOf('=')
            URLDecoder.decode(pair.substring(0, idx), Charsets.UTF_8) to
                URLDecoder.decode(pair.substring(idx + 1), Charsets.UTF_8)
        }
    }

    private fun httpGet(url: String): Int {
        val connection = URI(url).toURL().openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        return try {
            val status = connection.responseCode
            connection.inputStream.use { it.readBytes() }
            status
        } finally {
            connection.disconnect()
        }
    }
}
