package oauth

import kotlinx.serialization.json.Json
import vault.CredentialPurpose
import vault.CredentialType
import vault.VaultResolution
import vault.VaultStore
import vault.failureMessage

/**
 * OAuth 账号的加密存储：账号 JSON 作为凭证库条目值存入 [VaultStore]
 * （条目名 `OAUTH_<PROVIDER>`，如 OAUTH_CODEX），不另建加密文件。
 *
 * 选凭证库而非独立密文文件的理由：复用同一套加密（Windows DPAPI /
 * 本地密钥 AES-GCM）、PIN 锁定门与审计，不产生第二套密钥管理；
 * 令牌明文不落盘，列表走脱敏视图不回显令牌。
 *
 * 取用门：[load] 经凭证库 resolve，锁定或未授予会话授权时显式抛
 * [OAuthException]，不静默返回空。登录成功后界面层应调用
 * [grantSession] 授予会话授权（可给长时长，如 7 天），
 * 否则后续刷新取用会被授权门拦下并明确报错。
 *
 * 更新方式：凭证库无原地更新接口，[save] 对已有条目先删后建；
 * 两步之间进程崩溃会丢该账号（需重新登录），失败时异常显式上抛。
 */
class OAuthStore(private val vault: VaultStore) {

    private val json = Json { ignoreUnknownKeys = true }

    /** 保存（覆盖同服务商已有账号）。 */
    fun save(account: OAuthAccount) {
        val name = entryName(account.provider)
        if (vault.exists(name)) {
            check(vault.delete(name, caller = CALLER)) {
                "删除旧 OAuth 条目失败：$name"
            }
        }
        vault.create(
            name = name,
            value = json.encodeToString(OAuthAccount.serializer(), account),
            description = "OAuth 登录账号（${account.provider}）",
            type = CredentialType.CUSTOM,
            grp = "AI",
            meta = mapOf(
                "account" to account.accountLabel,
                "custom.provider" to account.provider.name,
                "custom.expiresAtMillis" to account.expiresAtMillis.toString(),
                "custom.scopes" to account.scopes,
            ),
            caller = CALLER,
        )
    }

    /**
     * 读取账号；不存在返回 null。
     * 锁定、未授权、密文损坏时抛 [OAuthException] 并说明原因，
     * 与「不存在」明确区分。
     */
    fun load(provider: OAuthProvider): OAuthAccount? {
        val name = entryName(provider)
        // 授权门在存在性之前：不存在的账号直接返回 null，不要求先授权。
        if (!vault.exists(name)) return null
        return when (val result = vault.resolve(name, CredentialPurpose.LOCAL_USE, caller = CALLER)) {
            is VaultResolution.Granted -> runCatching {
                json.decodeFromString(OAuthAccount.serializer(), result.value)
            }.getOrElse { error ->
                throw OAuthException(
                    "OAuth 账号数据损坏，无法解析（$provider）；请删除后重新登录",
                    cause = error,
                )
            }
            is VaultResolution.Missing -> null
            else -> throw OAuthException(result.failureMessage() ?: "OAuth 账号取用失败（$provider）")
        }
    }

    /** 删除账号；返回是否确有条目被删。 */
    fun delete(provider: OAuthProvider): Boolean =
        vault.delete(entryName(provider), caller = CALLER)

    /** 是否已存有该服务商账号（不解密）。 */
    fun exists(provider: OAuthProvider): Boolean = vault.exists(entryName(provider))

    /**
     * 脱敏列表：只读条目元数据，不解密、不回显令牌。
     * 元数据缺失的字段以空值呈现，账号本体仍以 [load] 为准。
     */
    fun list(): List<OAuthAccountInfo> =
        vault.list()
            .filter { it.name.startsWith(ENTRY_PREFIX) }
            .mapNotNull { info ->
                val provider = OAuthProvider.entries
                    .firstOrNull { entryName(it) == info.name } ?: return@mapNotNull null
                OAuthAccountInfo(
                    provider = provider,
                    accountLabel = info.meta["account"] ?: "",
                    expiresAtMillis = info.meta["custom.expiresAtMillis"]?.toLongOrNull() ?: 0L,
                    scopes = info.meta["custom.scopes"] ?: "",
                    // 元数据不记录 refresh token 是否存在；以 load 结果为准，
                    // 列表层保守呈现为未知（false 不代表没有）。
                    hasRefreshToken = false,
                )
            }
            .sortedBy { it.provider.name }

    /** 授予会话授权（分钟），供登录后或用户确认后调用。 */
    fun grantSession(provider: OAuthProvider, minutes: Long = DEFAULT_GRANT_MINUTES) {
        vault.lock.grant(CredentialPurpose.LOCAL_USE, entryName(provider), minutes)
    }

    /** 撤销会话授权。 */
    fun revokeSession(provider: OAuthProvider) {
        vault.lock.revoke(CredentialPurpose.LOCAL_USE, entryName(provider))
    }

    companion object {
        const val ENTRY_PREFIX = "OAUTH_"
        const val DEFAULT_GRANT_MINUTES = 7 * 24 * 60L
        private const val CALLER = "oauth"

        fun entryName(provider: OAuthProvider): String = ENTRY_PREFIX + provider.name
    }
}
