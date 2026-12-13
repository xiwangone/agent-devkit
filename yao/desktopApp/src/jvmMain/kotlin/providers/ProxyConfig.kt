package providers

import kotlinx.serialization.Serializable
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** 代理模式：inherit 跟随全局 / direct 直连 / http / socks5。 */
object ProxyMode {
    const val INHERIT = "inherit"
    const val DIRECT = "direct"
    const val HTTP = "http"
    const val SOCKS5 = "socks5"
    val ALL = setOf(INHERIT, DIRECT, HTTP, SOCKS5)
}

/**
 * 代理配置（提供商级与全局共用同一形态）。
 * 账号密码：用户名明文可存，密码只存凭证库引用（`$$凭证名`），明文拒绝落盘。
 * 不做全局分流规则：尊重系统路由，只决定该提供商请求走哪条出口。
 */
@Serializable
data class ProxyConfig(
    val mode: String = ProxyMode.INHERIT,
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val passwordRef: String = "",
) {
    fun validated(): ProxyConfig {
        val m = mode.trim().lowercase()
        require(m in ProxyMode.ALL) { "代理模式不合法: $mode（inherit/direct/http/socks5）" }
        val ref = passwordRef.trim()
        require(ref.isEmpty() || ref.startsWith("$$")) {
            "代理密码只能填凭证库引用（\$\$凭证名），明文不落盘"
        }
        if (m == ProxyMode.HTTP || m == ProxyMode.SOCKS5) {
            require(host.isNotBlank()) { "代理主机不能为空" }
            require(port in 1..65535) { "代理端口不合法: $port" }
            require(!host.contains("://") && !host.contains("/") && !host.contains("@")) {
                "代理主机只填主机名或 IP，不要带协议/路径/账号: $host"
            }
        }
        return copy(
            mode = m, host = host.trim(), username = username.trim(), passwordRef = ref,
        )
    }

    val isProxy: Boolean get() = mode == ProxyMode.HTTP || mode == ProxyMode.SOCKS5

    /** 展示用摘要：不含密码。 */
    fun summary(): String = when (mode) {
        ProxyMode.DIRECT -> "直连"
        ProxyMode.HTTP -> "HTTP 代理 $host:$port"
        ProxyMode.SOCKS5 -> "SOCKS5 代理 $host:$port"
        else -> "跟随全局"
    }
}

/** 有效代理：提供商设了非 inherit 用提供商的，否则用全局；全局 inherit 视为直连。 */
fun effectiveProxy(provider: ProxyConfig?, global: ProxyConfig?): ProxyConfig {
    val p = provider?.validated()
    if (p != null && p.mode != ProxyMode.INHERIT) return p
    val g = global?.validated()
    if (g != null && g.mode != ProxyMode.INHERIT) return g
    return ProxyConfig(mode = ProxyMode.DIRECT)
}

/** 解析 `$$凭证名` 密码引用；无引用返回 null，解析不到抛错不静默降级。 */
fun resolveProxyPassword(
    config: ProxyConfig,
    resolveRef: (String) -> String?,
): String? {
    val ref = config.passwordRef.trim()
    if (ref.isEmpty()) return null
    require(ref.startsWith("$$")) { "代理密码只能填凭证库引用（\$\$凭证名）" }
    return resolveRef(ref.removePrefix("$$"))
        ?: throw IllegalStateException("代理密码凭证未取到: $ref（检查凭证库与授权）")
}

fun ProxyConfig.toJavaProxy(): Proxy = when (mode) {
    ProxyMode.HTTP -> Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
    ProxyMode.SOCKS5 -> Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
    else -> Proxy.NO_PROXY
}

/**
 * 把代理装到 OkHttp Builder。
 * HTTP 代理鉴权走 proxyAuthenticator；SOCKS5 鉴权在 JDK 里只能走
 * 全局 Authenticator，这里按主机:端口匹配返回，避免串到其他连接。
 */
fun OkHttpClient.Builder.applyProxy(
    config: ProxyConfig,
    password: String?,
): OkHttpClient.Builder {
    if (!config.isProxy) {
        proxy(Proxy.NO_PROXY)
        return this
    }
    proxy(config.toJavaProxy())
    if (config.username.isNotBlank() && password != null) {
        if (config.mode == ProxyMode.HTTP) {
            proxyAuthenticator { _, response ->
                if (response.request.header("Proxy-Authorization") != null) {
                    null // 已带鉴权仍被拒，不无限重试
                } else {
                    response.request.newBuilder()
                        .header(
                            "Proxy-Authorization",
                            Credentials.basic(config.username, password),
                        )
                        .build()
                }
            }
        } else {
            installSocksAuthenticator(config, password)
        }
    }
    return this
}

private val socksCredentials = mutableMapOf<String, Pair<String, String>>()

private fun installSocksAuthenticator(config: ProxyConfig, password: String) {
    synchronized(socksCredentials) {
        socksCredentials["${config.host}:${config.port}"] = config.username to password
    }
    Authenticator.setDefault(object : Authenticator() {
        override fun getPasswordAuthentication(): PasswordAuthentication? {
            val key = "$requestingHost:$requestingPort"
            val cred = synchronized(socksCredentials) { socksCredentials[key] }
                ?: return null
            return PasswordAuthentication(cred.first, cred.second.toCharArray())
        }
    })
}

/**
 * 代理连通性测试：经该代理对目标发 HEAD（短超时），
 * 成功返回状态码摘要，失败抛错由 UI 显式展示，不静默。
 */
fun testProxyConnectivity(
    config: ProxyConfig,
    password: String?,
    targetUrl: String = "https://api.openai.com/v1/models",
): String {
    val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .applyProxy(config.validated(), password)
        .build()
    val request = Request.Builder().url(targetUrl).head().build()
    client.newCall(request).execute().use { response ->
        return "连通（${config.summary()} → $targetUrl 返回 HTTP ${response.code}）"
    }
}
