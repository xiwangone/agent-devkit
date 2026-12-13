package oauth

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** 支持订阅登录的服务商。 */
@Serializable
enum class OAuthProvider {
    CODEX,
    GEMINI,
    GROK,
}

/**
 * 一个已登录的 OAuth 账号（令牌只在内存与加密存储中出现，不进日志）。
 *
 * [expiresAtMillis] 为 0 表示服务端未给出有效期（未知），
 * [needsRefresh] 对未知有效期按需要刷新处理。
 */
@Serializable
data class OAuthAccount(
    val provider: OAuthProvider,
    /** 展示用标签（邮箱或用户自定义名），可为空。 */
    val accountLabel: String = "",
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAtMillis: Long = 0,
    /** 服务端返回的授权范围（空格分隔），可为空。 */
    val scopes: String = "",
    /**
     * 订阅请求必需的账号标识：Codex 为 id_token 里的 chatgpt_account_id，
     * Gemini 为 Cloud Code Assist 的 cloudaicompanionProject，Grok 不需要。
     * 空表示尚未取得（旧版本登录的账号或发现流程未完成），取用时显式补齐
     * 或报错，不拿空值发请求。旧存档无此字段时按空读入。
     */
    val accountId: String = "",
) {
    /** 脱敏：令牌不进日志与异常链的默认字符串形态。 */
    override fun toString(): String =
        "OAuthAccount(provider=$provider, accountLabel=$accountLabel, " +
            "accessToken=<redacted>, refreshToken=${if (refreshToken.isNullOrBlank()) "none" else "<redacted>"}, " +
            "expiresAtMillis=$expiresAtMillis, scopes=$scopes, " +
            "accountId=${if (accountId.isBlank()) "none" else "<set>"})"
}

/** 脱敏视图：不含任何令牌，供列表与界面展示。 */
@Serializable
data class OAuthAccountInfo(
    val provider: OAuthProvider,
    val accountLabel: String,
    val expiresAtMillis: Long,
    val scopes: String,
    val hasRefreshToken: Boolean,
)

fun OAuthAccount.toInfo(): OAuthAccountInfo = OAuthAccountInfo(
    provider = provider,
    accountLabel = accountLabel,
    expiresAtMillis = expiresAtMillis,
    scopes = scopes,
    hasRefreshToken = !refreshToken.isNullOrBlank(),
)

/**
 * OAuth 流程失败。消息只含错误码与状态说明，不含令牌与响应原文。
 * [errorCode] 为服务端返回的 OAuth error 值（如 invalid_grant），无则为 null。
 */
class OAuthException(
    message: String,
    val errorCode: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/** 默认提前刷新窗口：过期前 5 分钟即视为需要刷新。 */
const val DEFAULT_REFRESH_SKEW_MS: Long = 5 * 60 * 1000L

/**
 * 是否需要刷新：未知有效期（<=0）需要刷新；
 * 否则在 [nowMillis] + [skewMs] 到达过期时刻时需要刷新（边界含等号）。
 */
fun needsRefresh(
    account: OAuthAccount,
    nowMillis: Long,
    skewMs: Long = DEFAULT_REFRESH_SKEW_MS,
): Boolean {
    if (account.expiresAtMillis <= 0) return true
    return nowMillis + skewMs >= account.expiresAtMillis
}

private val tokenJson = Json { ignoreUnknownKeys = true }

/**
 * 解析令牌端点响应（授权码换取、刷新、设备码轮询共用）。
 *
 * - 响应带 `error` 字段或缺 `access_token` 时抛 [OAuthException]，
 *   不返回半成品账号。
 * - `refresh_token` 缺失时保留 [previous] 的旧值（刷新响应常不回发新值）。
 * - `expires_in` 缺失时保留 [previous] 的过期时刻；无旧值则记为 0（未知）。
 * - `scope` 缺失时保留 [previous] 的授权范围。
 * - [accountLabel] 缺省沿用 [previous] 的标签。
 */
fun parseTokenResponse(
    json: String,
    provider: OAuthProvider,
    nowMillis: Long,
    previous: OAuthAccount? = null,
    accountLabel: String? = null,
): OAuthAccount {
    val obj = runCatching { tokenJson.parseToJsonElement(json) as? JsonObject }.getOrNull()
        ?: throw OAuthException("令牌端点返回了无法解析的响应（$provider）")

    obj.stringOrNull("error")?.takeIf { it.isNotBlank() }?.let { code ->
        throw OAuthException("令牌端点返回错误：$code（$provider）", errorCode = code)
    }

    val access = obj.stringOrNull("access_token")?.takeIf { it.isNotBlank() }
        ?: throw OAuthException("令牌端点响应缺少 access_token（$provider）")

    val expiresInSeconds = obj.longOrNullCompat("expires_in")
    val expiresAt = when {
        expiresInSeconds != null && expiresInSeconds > 0 -> nowMillis + expiresInSeconds * 1000
        previous != null -> previous.expiresAtMillis
        else -> 0L
    }

    // id_token 只取账号标识与邮箱标签，令牌本体不保存。
    val claims = obj.stringOrNull("id_token")?.let(::parseIdTokenClaims)
    return OAuthAccount(
        provider = provider,
        accountLabel = accountLabel?.takeIf { it.isNotBlank() }
            ?: previous?.accountLabel?.takeIf { it.isNotBlank() }
            ?: claims?.email ?: "",
        accessToken = access,
        refreshToken = obj.stringOrNull("refresh_token")?.takeIf { it.isNotBlank() }
            ?: previous?.refreshToken,
        expiresAtMillis = expiresAt,
        scopes = obj.stringOrNull("scope")?.takeIf { it.isNotBlank() }
            ?: previous?.scopes ?: "",
        accountId = claims?.chatgptAccountId?.takeIf { it.isNotBlank() }
            ?: previous?.accountId ?: "",
    )
}

/** id_token 中与订阅请求相关的声明（只读解析，不验签：令牌经 TLS 直达令牌端点）。 */
internal data class IdTokenClaims(
    val chatgptAccountId: String? = null,
    val email: String? = null,
)

/** 解析 JWT 载荷；形态不对返回 null，不抛错（账号标识缺失由取用层显式处理）。 */
internal fun parseIdTokenClaims(idToken: String): IdTokenClaims? {
    val parts = idToken.split('.')
    if (parts.size != 3) return null
    val payload = runCatching {
        java.util.Base64.getUrlDecoder().decode(parts[1]).decodeToString()
    }.getOrNull() ?: return null
    val claims = runCatching { tokenJson.parseToJsonElement(payload) as? JsonObject }
        .getOrNull() ?: return null
    val auth = claims["https://api.openai.com/auth"] as? JsonObject
    return IdTokenClaims(
        chatgptAccountId = auth?.stringOrNull("chatgpt_account_id"),
        email = claims.stringOrNull("email")?.takeIf { it.isNotBlank() },
    )
}

internal fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

/** 数值字段容错：接受 JSON 数字与数字字符串两种形态。 */
internal fun JsonObject.longOrNullCompat(key: String): Long? {
    val prim = this[key] as? JsonPrimitive ?: return null
    return prim.longOrNull ?: prim.contentOrNull?.trim()?.toLongOrNull()
}
