package oauth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.awt.Desktop
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 三家服务商的客户端标识与端点。
 *
 * Gemini 为 installed-app 类型客户端：其标识按该类型设计即非保密
 * （随每个安装包分发），仍只写在代码里，不进日志与界面文案。
 */
object OAuthEndpoints {

    // Codex：授权码 + PKCE，回调 http://localhost:{port}/auth/callback。
    const val CODEX_CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
    const val CODEX_AUTHORIZE_URL = "https://auth.openai.com/oauth/authorize"
    const val CODEX_TOKEN_URL = "https://auth.openai.com/oauth/token"
    const val CODEX_SCOPES = "openid profile email offline_access"
    const val CODEX_REFRESH_SCOPES = "openid profile email"
    const val CODEX_CALLBACK_PATH = "/auth/callback"
    val CODEX_CALLBACK_PORTS = listOf(1455, 1457)

    // Gemini：installed-app 客户端，授权码流程（无 PKCE 腿），
    // access_type=offline + prompt=consent 才会回发 refresh token。
    const val GEMINI_CLIENT_ID =
        "ci-placeholder.apps.googleusercontent.com"
    const val GEMINI_CLIENT_SECRET = "ci-placeholder"
    const val GEMINI_AUTHORIZE_URL = "https://accounts.google.com/o/oauth2/v2/auth"
    const val GEMINI_TOKEN_URL = "https://oauth2.googleapis.com/token"
    const val GEMINI_SCOPES =
        "https://www.googleapis.com/auth/cloud-platform " +
            "https://www.googleapis.com/auth/userinfo.email " +
            "https://www.googleapis.com/auth/userinfo.profile " +
            "https://www.googleapis.com/auth/cclog " +
            "https://www.googleapis.com/auth/experimentsandconfigs"
    const val GEMINI_CALLBACK_PATH = "/oauth-callback"
    val GEMINI_CALLBACK_PORTS = listOf(51121)

    // Grok：设备码流程（RFC 8628），无 loopback 回调。
    const val GROK_CLIENT_ID = "b1a00492-073a-47ea-816f-4c329264a828"
    const val GROK_DEVICE_CODE_URL = "https://auth.x.ai/oauth2/device/code"
    const val GROK_TOKEN_URL = "https://auth.x.ai/oauth2/token"
    const val GROK_SCOPES = "openid profile email offline_access grok-cli:access api:access"
    const val GROK_DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"
    const val GROK_USER_AGENT = "grok-cli"

    // Gemini 订阅请求走 Cloud Code Assist：生成端点依次尝试 daily 档、
    // 其 sandbox 档，最后回落正式端点；项目发现只走正式端点。
    const val GEMINI_CODE_ASSIST_URL = "https://cloudcode-pa.googleapis.com"
    val GEMINI_GENERATE_URLS = listOf(
        "https://daily-cloudcode-pa.googleapis.com",
        "https://daily-cloudcode-pa.sandbox.googleapis.com",
        GEMINI_CODE_ASSIST_URL,
    )

    // Code Assist 按客户端标识做模型路由与配额判定，请求须带此形态的 UA。
    const val GEMINI_USER_AGENT =
        "antigravity/hub/2.8.0 (aidev_client; os_type=darwin; arch=arm64; cl=963137146)"

    fun tokenUrl(provider: OAuthProvider): String = when (provider) {
        OAuthProvider.CODEX -> CODEX_TOKEN_URL
        OAuthProvider.GEMINI -> GEMINI_TOKEN_URL
        OAuthProvider.GROK -> GROK_TOKEN_URL
    }

    fun callbackPath(provider: OAuthProvider): String = when (provider) {
        OAuthProvider.CODEX -> CODEX_CALLBACK_PATH
        OAuthProvider.GEMINI -> GEMINI_CALLBACK_PATH
        OAuthProvider.GROK ->
            throw IllegalArgumentException("Grok 使用设备码流程，没有 loopback 回调路径")
    }

    fun callbackPorts(provider: OAuthProvider): List<Int> = when (provider) {
        OAuthProvider.CODEX -> CODEX_CALLBACK_PORTS
        OAuthProvider.GEMINI -> GEMINI_CALLBACK_PORTS
        OAuthProvider.GROK ->
            throw IllegalArgumentException("Grok 使用设备码流程，没有 loopback 回调端口")
    }
}

// ---------------------------------------------------------------- PKCE

/** PKCE 参数对：[verifier] 只在本机内存，[challenge] 进授权 URL。 */
data class PkcePair(val verifier: String, val challenge: String)

/** URL-safe 随机串（Base64url 无填充），[bytes] 为随机字节数。 */
fun randomUrlSafe(bytes: Int): String {
    require(bytes > 0) { "bytes must be positive" }
    val raw = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
}

/** S256 challenge：Base64url(SHA-256(verifier))，无填充。 */
fun codeChallenge(verifier: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8)),
    )

/** 生成 PKCE 参数对（verifier 为 64 随机字节的 Base64url）。 */
fun generatePkce(): PkcePair {
    val verifier = randomUrlSafe(64)
    return PkcePair(verifier, codeChallenge(verifier))
}

// ------------------------------------------------------- 授权 URL 构造

/**
 * 构造授权 URL（纯函数）。Codex 必须带 [pkceChallenge]；
 * Gemini 不走 PKCE；Grok 为设备码流程，调用本函数直接抛错，
 * 其验证 URL 由设备码响应给出。
 */
fun buildAuthorizeUrl(
    provider: OAuthProvider,
    redirectUri: String,
    state: String,
    pkceChallenge: String? = null,
): String {
    require(state.isNotBlank()) { "state must not be blank" }
    require(redirectUri.isNotBlank()) { "redirectUri must not be blank" }
    val params: List<Pair<String, String>> = when (provider) {
        OAuthProvider.CODEX -> {
            require(!pkceChallenge.isNullOrBlank()) { "Codex 授权必须带 PKCE challenge" }
            listOf(
                "response_type" to "code",
                "client_id" to OAuthEndpoints.CODEX_CLIENT_ID,
                "redirect_uri" to redirectUri,
                "scope" to OAuthEndpoints.CODEX_SCOPES,
                "state" to state,
                "code_challenge" to pkceChallenge,
                "code_challenge_method" to "S256",
                "id_token_add_organizations" to "true",
                "codex_cli_simplified_flow" to "true",
                "originator" to "codex_cli_rs",
            )
        }
        OAuthProvider.GEMINI -> listOf(
            "response_type" to "code",
            "client_id" to OAuthEndpoints.GEMINI_CLIENT_ID,
            "redirect_uri" to redirectUri,
            "scope" to OAuthEndpoints.GEMINI_SCOPES,
            "state" to state,
            "access_type" to "offline",
            "prompt" to "consent",
        )
        OAuthProvider.GROK ->
            throw IllegalArgumentException("Grok 使用设备码流程，没有授权 URL；请走 requestDeviceCode")
    }
    val base = when (provider) {
        OAuthProvider.CODEX -> OAuthEndpoints.CODEX_AUTHORIZE_URL
        OAuthProvider.GEMINI -> OAuthEndpoints.GEMINI_AUTHORIZE_URL
        OAuthProvider.GROK -> error("unreachable")
    }
    return base + "?" + params.joinToString("&") { (k, v) ->
        "${percentEncode(k)}=${percentEncode(v)}"
    }
}

/** RFC 3986 百分号编码（空格为 %20，不用表单式 +）。 */
internal fun percentEncode(value: String): String {
    val sb = StringBuilder()
    for (byte in value.toByteArray(Charsets.UTF_8)) {
        val c = byte.toInt().toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
            c == '-' || c == '_' || c == '.' || c == '~'
        ) {
            sb.append(c)
        } else {
            sb.append('%').append("%02X".format(byte.toInt() and 0xFF))
        }
    }
    return sb.toString()
}

// ---------------------------------------------------------- 浏览器打开

/** 系统浏览器打开失败；[url] 供界面展示、让用户手动打开。 */
class BrowserOpenException(
    val url: String,
    cause: Throwable? = null,
) : Exception("无法在本机系统浏览器打开授权链接，请手动打开：$url", cause)

/**
 * 在本机系统浏览器打开 [url]。环境不支持或打开失败时抛
 * [BrowserOpenException]（含 URL），不静默吞掉。
 */
fun openInSystemBrowser(url: String) {
    val uri = runCatching { URI(url) }.getOrElse { throw BrowserOpenException(url, it) }
    if (!Desktop.isDesktopSupported() ||
        !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)
    ) {
        throw BrowserOpenException(url)
    }
    runCatching { Desktop.getDesktop().browse(uri) }
        .getOrElse { throw BrowserOpenException(url, it) }
}

// ----------------------------------------------------- loopback 回调

/**
 * loopback 回调服务器：只绑 127.0.0.1，redirect URI 用 localhost。
 *
 * [candidatePorts] 依次尝试绑定（0 = 系统分配随机端口）；
 * 全部失败显式抛错。[awaitCode] 阻塞等待回调：
 * state 不匹配、服务端回 error、缺 code 均显式失败；
 * 超过 [timeoutMs] 未收到回调显式超时失败。回调页提示可关窗。
 */
class LoopbackCallbackServer(
    private val expectedState: String,
    private val callbackPath: String,
    private val candidatePorts: List<Int> = listOf(0),
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    private var server: HttpServer? = null
    private val latch = CountDownLatch(1)
    private val completed = AtomicBoolean(false)
    private val resultCode = AtomicReference<String?>(null)
    private val resultError = AtomicReference<OAuthException?>(null)

    /** 实际绑定的端口，[start] 后有效。 */
    var port: Int = -1
        private set

    val redirectUri: String
        get() {
            check(port > 0) { "callback server not started" }
            return "http://localhost:$port$callbackPath"
        }

    fun start(): LoopbackCallbackServer {
        check(server == null) { "callback server already started" }
        require(expectedState.isNotBlank()) { "expectedState must not be blank" }
        require(candidatePorts.isNotEmpty()) { "candidatePorts must not be empty" }
        var lastError: Throwable? = null
        for (candidate in candidatePorts) {
            try {
                val created = HttpServer.create(
                    InetSocketAddress(InetAddress.getByName(LOOPBACK_HOST), candidate),
                    0,
                )
                created.createContext(callbackPath) { exchange -> handle(exchange) }
                created.executor = null
                created.start()
                server = created
                port = created.address.port
                return this
            } catch (error: Throwable) {
                lastError = error
            }
        }
        throw OAuthException(
            "OAuth 回调端口均不可用（候选：${candidatePorts.joinToString()}），无法开始登录",
            cause = lastError,
        )
    }

    /**
     * 阻塞等待授权码。超时、state 不匹配、服务端错误均抛
     * [OAuthException]；无论成败都关闭服务器。
     */
    fun awaitCode(): String {
        check(server != null) { "callback server not started" }
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw OAuthException(
                    "等待浏览器授权超时（${timeoutMs / 1000} 秒），登录已取消；请重试",
                )
            }
            resultError.get()?.let { throw it }
            return resultCode.get()
                ?: throw OAuthException("授权回调缺少授权码，登录失败")
        } finally {
            stop()
        }
    }

    fun stop() {
        server?.stop(0)
        server = null
    }

    private fun handle(exchange: HttpExchange) {
        try {
            val params = parseQuery(exchange.requestURI.rawQuery)
            val state = params["state"]
            val error = params["error"]
            val code = params["code"]
            val failure: OAuthException? = when {
                state.isNullOrBlank() ||
                    !MessageDigest.isEqual(
                        state.toByteArray(Charsets.UTF_8),
                        expectedState.toByteArray(Charsets.UTF_8),
                    ) ->
                    OAuthException("OAuth state 不匹配，回调已拒绝；请重新开始登录")
                !error.isNullOrBlank() ->
                    OAuthException("授权未完成：$error", errorCode = error)
                code.isNullOrBlank() ->
                    OAuthException("授权回调缺少授权码，登录失败")
                else -> null
            }
            val first = completed.compareAndSet(false, true)
            if (first) {
                if (failure != null) resultError.set(failure) else resultCode.set(code)
            }
            // 先回页面再放行等待方：awaitCode 返回即关服务器，
            // 顺序反了会把浏览器连接重置掉。
            respondPage(exchange, success = failure == null)
            if (first) latch.countDown()
        } catch (ignored: Throwable) {
            // 回调页写出失败不改变已记录的授权结果；连接由 exchange 关闭收尾。
            runCatching { exchange.close() }
        }
    }

    private fun respondPage(exchange: HttpExchange, success: Boolean) {
        val title = if (success) "授权完成" else "授权未完成"
        val body = if (success) {
            "登录已完成，可以关闭此窗口并回到应用。"
        } else {
            "授权未完成，可以关闭此窗口并回到应用查看原因。"
        }
        val html = """
            <!doctype html>
            <html lang="zh-CN">
              <head><meta charset="utf-8"><title>$title</title></head>
              <body><h1>$title</h1><p>$body</p></body>
            </html>
        """.trimIndent()
        val bytes = html.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx < 0) return@mapNotNull null
            val key = URLDecoder.decode(pair.substring(0, idx), Charsets.UTF_8)
            val value = URLDecoder.decode(pair.substring(idx + 1), Charsets.UTF_8)
            key to value
        }.toMap()
    }

    companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val DEFAULT_TIMEOUT_MS = 5 * 60 * 1000L
    }
}

// ------------------------------------------------------------ 设备码

/** Grok 设备码授权响应（deviceCode 只在本机内存，不展示、不落盘）。 */
data class DeviceAuthorization(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String?,
    val intervalSeconds: Int,
    val expiresAtMillis: Long,
)

// -------------------------------------------------------------- 流程

/**
 * OAuth 登录与刷新流程。全部为阻塞调用，调用方放后台线程执行。
 *
 * [openBrowser] 可注入（界面层或测试）；默认走系统浏览器。
 * 授权链接只在本机打开；打开失败不中止等待——经
 * [loginWithBrowser] 的 onBrowserOpenFailed 回调把 URL 交给界面
 * 展示供手动打开，回调仍在 loopback 等待。
 */
class OAuthFlow(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val openBrowser: (String) -> Unit = ::openInSystemBrowser,
    private val callbackTimeoutMs: Long = LoopbackCallbackServer.DEFAULT_TIMEOUT_MS,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {

    /**
     * 浏览器授权码登录（Codex / Gemini）。
     * [onAuthorizeUrl] 在打开浏览器前收到授权 URL（界面可展示/复制）；
     * [onBrowserOpenFailed] 在自动打开失败时收到 URL 与原因，
     * 流程继续等待手动打开后的回调，直到超时显式失败。
     */
    fun loginWithBrowser(
        provider: OAuthProvider,
        accountLabel: String = "",
        onAuthorizeUrl: (String) -> Unit = {},
        onBrowserOpenFailed: (String, Throwable) -> Unit = { _, _ -> },
    ): OAuthAccount {
        require(provider != OAuthProvider.GROK) {
            "Grok 使用设备码流程，请走 loginWithDeviceCode"
        }
        val state = randomUrlSafe(32)
        val pkce = if (provider == OAuthProvider.CODEX) generatePkce() else null
        val server = LoopbackCallbackServer(
            expectedState = state,
            callbackPath = OAuthEndpoints.callbackPath(provider),
            candidatePorts = OAuthEndpoints.callbackPorts(provider),
            timeoutMs = callbackTimeoutMs,
        ).start()
        try {
            val authorizeUrl = buildAuthorizeUrl(
                provider = provider,
                redirectUri = server.redirectUri,
                state = state,
                pkceChallenge = pkce?.challenge,
            )
            onAuthorizeUrl(authorizeUrl)
            runCatching { openBrowser(authorizeUrl) }
                .onFailure { onBrowserOpenFailed(authorizeUrl, it) }
            val code = server.awaitCode()
            return exchangeCode(
                provider = provider,
                code = code,
                redirectUri = server.redirectUri,
                codeVerifier = pkce?.verifier,
                accountLabel = accountLabel,
            )
        } finally {
            server.stop()
        }
    }

    /** 授权码换令牌。 */
    fun exchangeCode(
        provider: OAuthProvider,
        code: String,
        redirectUri: String,
        codeVerifier: String? = null,
        accountLabel: String = "",
    ): OAuthAccount {
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", redirectUri)
        when (provider) {
            OAuthProvider.CODEX -> {
                require(!codeVerifier.isNullOrBlank()) { "Codex 换令牌必须带 code_verifier" }
                form.add("client_id", OAuthEndpoints.CODEX_CLIENT_ID)
                    .add("code_verifier", codeVerifier)
            }
            OAuthProvider.GEMINI -> form
                .add("client_id", OAuthEndpoints.GEMINI_CLIENT_ID)
                .add("client_secret", OAuthEndpoints.GEMINI_CLIENT_SECRET)
            OAuthProvider.GROK ->
                throw IllegalArgumentException("Grok 使用设备码流程，没有授权码换令牌")
        }
        val body = postForm(OAuthEndpoints.tokenUrl(provider), form.build(), provider)
        return parseTokenResponse(body, provider, nowMillis(), accountLabel = accountLabel)
    }

    /**
     * 用 refresh token 刷新。响应未回发新 refresh token / 有效期时
     * 保留旧值（见 [parseTokenResponse]）。无 refresh token 显式失败。
     */
    fun refresh(account: OAuthAccount): OAuthAccount {
        val refreshToken = account.refreshToken?.takeIf { it.isNotBlank() }
            ?: throw OAuthException(
                "该账号没有 refresh token，无法自动刷新（${account.provider}）；请重新登录",
            )
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
        when (account.provider) {
            OAuthProvider.CODEX -> form
                .add("client_id", OAuthEndpoints.CODEX_CLIENT_ID)
                .add("scope", OAuthEndpoints.CODEX_REFRESH_SCOPES)
            OAuthProvider.GEMINI -> form
                .add("client_id", OAuthEndpoints.GEMINI_CLIENT_ID)
                .add("client_secret", OAuthEndpoints.GEMINI_CLIENT_SECRET)
            OAuthProvider.GROK -> form
                .add("client_id", OAuthEndpoints.GROK_CLIENT_ID)
        }
        val body = postForm(
            OAuthEndpoints.tokenUrl(account.provider),
            form.build(),
            account.provider,
        )
        return parseTokenResponse(
            body,
            account.provider,
            nowMillis(),
            previous = account,
        )
    }

    /**
     * 需要刷新才刷新，否则原样返回。刷新失败显式抛错，
     * 不静默沿用已过期令牌。
     */
    fun refreshIfNeeded(account: OAuthAccount, skewMs: Long = DEFAULT_REFRESH_SKEW_MS): OAuthAccount =
        if (needsRefresh(account, nowMillis(), skewMs)) refresh(account) else account

    /** 请求 Grok 设备码。 */
    fun requestDeviceCode(): DeviceAuthorization {
        val form = FormBody.Builder()
            .add("client_id", OAuthEndpoints.GROK_CLIENT_ID)
            .add("scope", OAuthEndpoints.GROK_SCOPES)
            .build()
        val body = postForm(
            OAuthEndpoints.GROK_DEVICE_CODE_URL,
            form,
            OAuthProvider.GROK,
            userAgent = OAuthEndpoints.GROK_USER_AGENT,
        )
        val obj = runCatching { flowJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw OAuthException("设备码端点返回了无法解析的响应（GROK）")
        val expiresIn = obj.longOrNullCompat("expires_in") ?: DEFAULT_DEVICE_EXPIRES_SECONDS
        return DeviceAuthorization(
            deviceCode = obj.stringOrNull("device_code")?.takeIf { it.isNotBlank() }
                ?: throw OAuthException("设备码响应缺少 device_code（GROK）"),
            userCode = obj.stringOrNull("user_code")?.takeIf { it.isNotBlank() }
                ?: throw OAuthException("设备码响应缺少 user_code（GROK）"),
            verificationUri = obj.stringOrNull("verification_uri")?.takeIf { it.isNotBlank() }
                ?: obj.stringOrNull("verification_uri_complete")?.takeIf { it.isNotBlank() }
                ?: throw OAuthException("设备码响应缺少 verification_uri（GROK）"),
            verificationUriComplete = obj.stringOrNull("verification_uri_complete")
                ?.takeIf { it.isNotBlank() },
            intervalSeconds = (obj.longOrNullCompat("interval") ?: DEFAULT_POLL_INTERVAL_SECONDS)
                .coerceAtLeast(1).toInt(),
            expiresAtMillis = nowMillis() + expiresIn.coerceAtLeast(1) * 1000,
        )
    }

    /**
     * Grok 设备码登录：请求设备码 → 打开验证页 → 轮询令牌端点。
     * [onDeviceCode] 收到用户码与验证 URL 供界面展示；
     * 浏览器打开失败经 [onBrowserOpenFailed] 报告并继续轮询
     * （用户可手动打开）；设备码过期显式失败。
     */
    fun loginWithDeviceCode(
        accountLabel: String = "",
        onDeviceCode: (DeviceAuthorization) -> Unit = {},
        onBrowserOpenFailed: (String, Throwable) -> Unit = { _, _ -> },
    ): OAuthAccount {
        val device = requestDeviceCode()
        onDeviceCode(device)
        val openUrl = device.verificationUriComplete ?: device.verificationUri
        runCatching { openBrowser(openUrl) }
            .onFailure { onBrowserOpenFailed(openUrl, it) }
        return pollDeviceToken(device, accountLabel)
    }

    /**
     * 轮询设备码令牌：authorization_pending 继续等，
     * slow_down 退避加 5 秒，expired_token 与本地过期显式失败，
     * 其他错误码显式失败。
     */
    fun pollDeviceToken(
        device: DeviceAuthorization,
        accountLabel: String = "",
    ): OAuthAccount {
        var intervalMs = device.intervalSeconds * 1000L
        while (true) {
            if (nowMillis() > device.expiresAtMillis) {
                throw OAuthException(
                    "设备码已过期，登录未完成（GROK）；请重新开始登录",
                    errorCode = "expired_token",
                )
            }
            sleep(intervalMs)
            val form = FormBody.Builder()
                .add("grant_type", OAuthEndpoints.GROK_DEVICE_GRANT_TYPE)
                .add("device_code", device.deviceCode)
                .add("client_id", OAuthEndpoints.GROK_CLIENT_ID)
                .build()
            val (status, body) = postFormRaw(
                OAuthEndpoints.GROK_TOKEN_URL,
                form,
                userAgent = OAuthEndpoints.GROK_USER_AGENT,
            )
            if (status in 200..299) {
                return parseTokenResponse(
                    body,
                    OAuthProvider.GROK,
                    nowMillis(),
                    accountLabel = accountLabel,
                )
            }
            when (val code = errorCodeOf(body)) {
                "authorization_pending" -> Unit
                "slow_down" -> intervalMs += SLOW_DOWN_STEP_MS
                "expired_token" -> throw OAuthException(
                    "设备码已过期，登录未完成（GROK）；请重新开始登录",
                    errorCode = code,
                )
                else -> throw OAuthException(
                    "设备码轮询失败：HTTP $status${code?.let { "（$it）" } ?: ""}（GROK）",
                    errorCode = code,
                )
            }
        }
    }

    /**
     * 发现 Gemini 账号的 Code Assist 项目标识（生成请求必须携带）。
     * 先 loadCodeAssist 直接取，取不到再按其给出的档位 onboardUser
     * 开通（长任务通常已完成，未完成时重发同一请求拾取结果）。
     * 失败显式抛 [OAuthException]，只带状态与服务端错误消息，
     * 不带令牌与响应原文。
     */
    fun discoverGeminiProject(accessToken: String): String {
        val metadata = """{"ideType":"ANTIGRAVITY","platform":"PLATFORM_UNSPECIFIED","pluginType":"GEMINI"}"""
        val load = postJson(
            "${OAuthEndpoints.GEMINI_CODE_ASSIST_URL}/v1internal:loadCodeAssist",
            """{"metadata":$metadata}""",
            accessToken,
            "loadCodeAssist",
        )
        readProjectId(load["cloudaicompanionProject"])?.let { return it }
        val tierId = selectOnboardTierId(load) ?: "legacy-tier"
        var last: JsonObject? = null
        repeat(ONBOARD_MAX_ATTEMPTS) { attempt ->
            if (attempt > 0) sleep(ONBOARD_RETRY_INTERVAL_MS)
            val operation = postJson(
                "${OAuthEndpoints.GEMINI_CODE_ASSIST_URL}/v1internal:onboardUser",
                """{"tierId":${jsonString(tierId)},"metadata":$metadata}""",
                accessToken,
                "onboardUser",
            )
            last = operation
            val done = (operation["done"] as? JsonPrimitive)?.content == "true"
            if (done) {
                val response = operation["response"] as? JsonObject
                return readProjectId(response?.get("cloudaicompanionProject"))
                    ?: throw OAuthException(
                        "Gemini 项目开通已完成但响应缺少项目标识；请重新登录后重试",
                    )
            }
        }
        throw OAuthException(
            "Gemini 项目开通未在 ${ONBOARD_MAX_ATTEMPTS} 次尝试内完成" +
                "（最后状态 done=${last?.get("done")}）；请稍后重试或重新登录",
        )
    }

    /** cloudaicompanionProject 可能是裸字符串或带 id 的对象，两种都认。 */
    private fun readProjectId(element: JsonElement?): String? {
        val value = when (element) {
            is JsonObject -> element.stringOrNull("id")
            is JsonPrimitive -> element.contentOrNull
            else -> null
        }
        return value?.takeIf { it.isNotBlank() }
    }

    /** onboard 档位：当前档优先，否则 allowedTiers 中的默认档。 */
    private fun selectOnboardTierId(load: JsonObject): String? {
        (load["currentTier"] as? JsonObject)?.stringOrNull("id")
            ?.takeIf { it.isNotBlank() }?.let { return it }
        val allowed = load["allowedTiers"] as? JsonArray
            ?: return null
        return allowed.filterIsInstance<JsonObject>()
            .firstOrNull {
                (it["isDefault"] as? JsonPrimitive)?.content == "true"
            }
            ?.stringOrNull("id")?.takeIf { it.isNotBlank() }
    }

    private fun jsonString(value: String): String =
        JsonPrimitive(value).toString()

    /** JSON POST（Bearer 鉴权），成功返回解析后的对象；失败显式抛错。 */
    private fun postJson(
        url: String,
        body: String,
        accessToken: String,
        operation: String,
    ): JsonObject {
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody("application/json".toMediaType()))
            .header("Authorization", "Bearer $accessToken")
            .header("User-Agent", OAuthEndpoints.GEMINI_USER_AGENT)
            .header("Accept", "application/json")
            .build()
        val (status, text) = try {
            httpClient.newCall(request).execute().use { response ->
                response.code to (response.body?.string() ?: "")
            }
        } catch (error: Throwable) {
            throw OAuthException(
                "Gemini $operation 网络失败：${error.javaClass.simpleName}: ${error.message}",
                cause = error,
            )
        }
        val obj = runCatching { flowJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (status !in 200..299) {
            val detail = (obj?.get("error") as? JsonObject)?.stringOrNull("message")
            throw OAuthException(
                "Gemini $operation 失败：HTTP $status${detail?.let { "（${it.take(200)}）" } ?: ""}",
            )
        }
        return obj ?: throw OAuthException("Gemini $operation 返回了无法解析的响应")
    }

    /** 表单 POST，成功返回响应体；失败抛 [OAuthException]（只带错误码与状态）。 */
    private fun postForm(
        url: String,
        form: FormBody,
        provider: OAuthProvider,
        userAgent: String? = null,
    ): String {
        val (status, body) = postFormRaw(url, form, userAgent)
        if (status !in 200..299) {
            val code = errorCodeOf(body)
            throw OAuthException(
                "令牌请求失败：HTTP $status${code?.let { "（$it）" } ?: ""}（$provider）",
                errorCode = code,
            )
        }
        return body
    }

    private fun postFormRaw(
        url: String,
        form: FormBody,
        userAgent: String? = null,
    ): Pair<Int, String> {
        val request = Request.Builder()
            .url(url)
            .post(form)
            .header("Accept", "application/json")
            .apply { if (userAgent != null) header("User-Agent", userAgent) }
            .build()
        try {
            httpClient.newCall(request).execute().use { response ->
                return response.code to (response.body?.string() ?: "")
            }
        } catch (error: OAuthException) {
            throw error
        } catch (error: Throwable) {
            // 网络层失败只报类型与消息，不带请求内容（表单含令牌类字段）。
            throw OAuthException(
                "令牌请求网络失败：${error.javaClass.simpleName}: ${error.message}",
                cause = error,
            )
        }
    }

    private fun errorCodeOf(body: String): String? {
        val obj = runCatching { flowJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: return null
        return obj.stringOrNull("error")?.takeIf { it.isNotBlank() }
    }

    companion object {
        private const val DEFAULT_POLL_INTERVAL_SECONDS = 5L
        private const val DEFAULT_DEVICE_EXPIRES_SECONDS = 15 * 60L
        private const val SLOW_DOWN_STEP_MS = 5_000L
        private const val ONBOARD_MAX_ATTEMPTS = 5
        private const val ONBOARD_RETRY_INTERVAL_MS = 2_000L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}

private val flowJson = Json { ignoreUnknownKeys = true }
