package oauth

/**
 * 订阅请求前的令牌取用：读加密存储 → 过期自动刷新 → 补齐账号标识。
 *
 * 口径（防静默）：
 * - 未登录、会话授权失效、刷新失败一律显式抛 [OAuthException] 并说明
 *   下一步（登录 / 重新授权 / 重新登录），绝不静默回退到 API key，
 *   也不沿用已过期令牌发请求。
 * - 刷新成功后写回加密存储；写回失败显式抛错（下次请求会重复刷新，
 *   不能假装已保存）。
 * - Codex 缺 chatgpt_account_id（旧版本登录未保存）时强制刷新一次
 *   尝试从新 id_token 取得，仍缺则显式要求重新登录。
 * - Gemini 缺项目标识时走项目发现并写回，失败显式抛错。
 *
 * 全部为阻塞调用（网络刷新/发现），调用方放 IO 线程。
 * [refresher] / [geminiProjectDiscoverer] 可注入供单测，默认走 [OAuthFlow]。
 */
class OAuthTokenProvider(
    private val store: OAuthStore,
    private val flow: OAuthFlow = OAuthFlow(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val refresher: (OAuthAccount) -> OAuthAccount = flow::refresh,
    private val geminiProjectDiscoverer: (String) -> String = flow::discoverGeminiProject,
) {
    private val lock = Any()

    /** 是否已存有该订阅账号（不解密，供界面登录状态展示）。 */
    fun isLoggedIn(provider: OAuthProvider): Boolean = store.exists(provider)

    /** 脱敏状态（不含令牌）；未登录返回 null。 */
    fun status(provider: OAuthProvider): OAuthAccountInfo? =
        store.list().firstOrNull { it.provider == provider }

    /**
     * 取得可直接发订阅请求的账号（令牌未过期、账号标识齐全）。
     * 任一步失败抛 [OAuthException]，不返回半成品、不回退 API key。
     */
    fun acquire(provider: OAuthProvider): OAuthAccount = synchronized(lock) {
        var account = loadOrThrow(provider)
        if (needsRefresh(account, nowMillis())) {
            account = refreshOrThrow(account, reason = "令牌已过期或临近过期")
        }
        account = ensureAccountId(account)
        account
    }

    private fun loadOrThrow(provider: OAuthProvider): OAuthAccount {
        val account = try {
            store.load(provider)
        } catch (error: OAuthException) {
            // 账号在库里但取不出：多为重启后会话授权失效或凭证库锁定。
            throw OAuthException(
                "${displayName(provider)} 订阅已登录但令牌取用失败：${error.message}。" +
                    "请在「OAuth 登录」里点「重新授权」（凭证库锁定时先解锁）；" +
                    "不会改用 API key 发送本次请求",
                cause = error,
            )
        }
        return account ?: throw OAuthException(
            "尚未登录 ${displayName(provider)} 订阅，请先在「OAuth 登录」完成登录；" +
                "不会改用 API key 发送本次请求",
        )
    }

    private fun refreshOrThrow(account: OAuthAccount, reason: String): OAuthAccount {
        val refreshed = try {
            refresher(account)
        } catch (error: Exception) {
            throw OAuthException(
                "${displayName(account.provider)} 订阅令牌刷新失败（$reason）：${error.message}。" +
                    "请在「OAuth 登录」重新登录；不会改用 API key，也不会沿用过期令牌",
                errorCode = (error as? OAuthException)?.errorCode,
                cause = error,
            )
        }
        persist(refreshed)
        return refreshed
    }

    private fun ensureAccountId(account: OAuthAccount): OAuthAccount {
        if (account.accountId.isNotBlank()) return account
        return when (account.provider) {
            OAuthProvider.GROK -> account
            OAuthProvider.CODEX -> {
                // 旧存档没有账号标识：刷新响应带 id_token 时可补齐。
                val refreshed = refreshOrThrow(account, reason = "缺少账号标识")
                if (refreshed.accountId.isBlank()) {
                    throw OAuthException(
                        "Codex 订阅缺少账号标识（chatgpt_account_id），刷新后仍未取得；" +
                            "请在「OAuth 登录」退出后重新登录",
                    )
                }
                refreshed
            }
            OAuthProvider.GEMINI -> {
                val projectId = try {
                    geminiProjectDiscoverer(account.accessToken)
                } catch (error: Exception) {
                    throw OAuthException(
                        "Gemini 订阅项目标识发现失败：${error.message}。" +
                            "请确认账号可用后重试，或重新登录",
                        cause = error,
                    )
                }
                if (projectId.isBlank()) {
                    throw OAuthException(
                        "Gemini 订阅项目标识发现返回为空；请重新登录后重试",
                    )
                }
                account.copy(accountId = projectId).also(::persist)
            }
        }
    }

    private fun persist(account: OAuthAccount) {
        try {
            store.save(account)
            // save 为删后重建；授权按条目名记在内存中本可延续，
            // 这里再授予一次，保证刷新后本次会话内后续取用不被拦。
            store.grantSession(account.provider)
        } catch (error: Exception) {
            throw OAuthException(
                "${displayName(account.provider)} 订阅令牌已刷新但保存失败：${error.message}。" +
                    "本次请求中止，避免下次重复刷新或用到不一致的令牌",
                cause = error,
            )
        }
    }

    companion object {
        fun displayName(provider: OAuthProvider): String = when (provider) {
            OAuthProvider.CODEX -> "Codex"
            OAuthProvider.GEMINI -> "Gemini"
            OAuthProvider.GROK -> "Grok"
        }
    }
}
