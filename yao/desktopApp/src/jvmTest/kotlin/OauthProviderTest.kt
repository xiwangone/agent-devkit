import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import oauth.OAuthAccount
import oauth.OAuthException
import oauth.OAuthProvider
import oauth.OAuthStore
import oauth.OAuthTokenProvider
import oauth.needsRefresh
import oauth.parseTokenResponse
import providers.ProviderBook
import providers.ProviderStore
import providers.adjustGeminiRequestBody
import providers.parseCodexModels
import providers.parseGeminiModels
import providers.parseGrokModels
import providers.redactedHeadersForLog
import providers.subscriptionHeaders
import providers.subscriptionParams
import providers.syntheticResponsesSetting
import providers.validatedForDesktop
import providers.withSubscriptionProviders
import vault.LocalKeyCipher
import vault.VaultLock
import vault.VaultStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OauthProviderTest {

    private val now = 1_000_000_000L

    private fun newStore(dir: Path): OAuthStore =
        OAuthStore(VaultStore(dir, LocalKeyCipher(dir), VaultLock(dir)))

    private fun savedStore(account: OAuthAccount): OAuthStore {
        val store = newStore(Files.createTempDirectory("yao-oauth-provider-test"))
        store.save(account)
        store.grantSession(account.provider)
        return store
    }

    // ------------------------------------------------ 刷新判定与取用

    @Test
    fun acquireRefreshesOnlyWhenExpiredOrNearExpiry() {
        val fresh = OAuthAccount(
            provider = OAuthProvider.GROK,
            accessToken = "access-fresh",
            refreshToken = "refresh-demo",
            expiresAtMillis = now + 3_600_000,
        )
        var refreshCalls = 0
        val tokens = OAuthTokenProvider(
            store = savedStore(fresh),
            nowMillis = { now },
            refresher = { refreshCalls++; it.copy(accessToken = "access-refreshed") },
        )
        // 未进入提前刷新窗口：不刷新，原样返回。
        assertFalse(needsRefresh(fresh, now))
        assertEquals("access-fresh", tokens.acquire(OAuthProvider.GROK).accessToken)
        assertEquals(0, refreshCalls)

        // 进入 5 分钟提前窗口（含边界）与已过期：刷新并写回存储。
        val nearExpiry = fresh.copy(expiresAtMillis = now + 5 * 60 * 1000)
        assertTrue(needsRefresh(nearExpiry, now))
        val store = savedStore(nearExpiry)
        val expiringTokens = OAuthTokenProvider(
            store = store,
            nowMillis = { now },
            refresher = {
                refreshCalls++
                it.copy(accessToken = "access-refreshed", expiresAtMillis = now + 3_600_000)
            },
        )
        assertEquals("access-refreshed", expiringTokens.acquire(OAuthProvider.GROK).accessToken)
        assertEquals(1, refreshCalls)
        assertEquals("access-refreshed", store.load(OAuthProvider.GROK)?.accessToken)
    }

    @Test
    fun acquireRefreshFailureIsExplicitAndNeverFallsBack() {
        val expired = OAuthAccount(
            provider = OAuthProvider.CODEX,
            accessToken = "access-expired-must-not-be-used",
            refreshToken = "refresh-demo",
            expiresAtMillis = now - 1,
            accountId = "acct-demo",
        )
        val store = savedStore(expired)
        val tokens = OAuthTokenProvider(
            store = store,
            nowMillis = { now },
            refresher = { throw OAuthException("令牌请求失败：HTTP 400（invalid_grant）", "invalid_grant") },
        )
        val error = assertFailsWith<OAuthException> { tokens.acquire(OAuthProvider.CODEX) }
        assertEquals("invalid_grant", error.errorCode)
        assertTrue(error.message!!.contains("刷新失败"))
        assertTrue(error.message!!.contains("不会改用 API key"))
        assertFalse(error.message!!.contains("access-expired-must-not-be-used"))
        // 存储里仍是旧账号：没有被任何回退值覆盖。
        assertEquals(expired, store.load(OAuthProvider.CODEX))
    }

    @Test
    fun acquireWithoutLoginFailsExplicitly() {
        val tokens = OAuthTokenProvider(
            store = newStore(Files.createTempDirectory("yao-oauth-provider-test")),
            nowMillis = { now },
            refresher = { error("未登录不应走到刷新") },
        )
        val error = assertFailsWith<OAuthException> { tokens.acquire(OAuthProvider.GEMINI) }
        assertTrue(error.message!!.contains("尚未登录"))
        assertTrue(error.message!!.contains("不会改用 API key"))
        assertFalse(tokens.isLoggedIn(OAuthProvider.GEMINI))
    }

    @Test
    fun acquireWithoutSessionGrantPointsToReauthorize() {
        val store = newStore(Files.createTempDirectory("yao-oauth-provider-test"))
        store.save(
            OAuthAccount(
                provider = OAuthProvider.GROK,
                accessToken = "access-demo",
                expiresAtMillis = now + 3_600_000,
            ),
        )
        // 已登录但未授予会话授权（模拟重启后）：显式指向重新授权，不静默失败。
        val tokens = OAuthTokenProvider(store = store, nowMillis = { now })
        val error = assertFailsWith<OAuthException> { tokens.acquire(OAuthProvider.GROK) }
        assertTrue(error.message!!.contains("重新授权"))
        assertTrue(tokens.isLoggedIn(OAuthProvider.GROK))
    }

    // ------------------------------------------------ 账号标识补齐

    @Test
    fun codexMissingAccountIdForcesRefreshThenFailsExplicitly() {
        val legacy = OAuthAccount(
            provider = OAuthProvider.CODEX,
            accessToken = "access-legacy",
            refreshToken = "refresh-demo",
            expiresAtMillis = now + 3_600_000,
        )
        // 刷新带回账号标识：补齐后可用并写回。
        val store = savedStore(legacy)
        val tokens = OAuthTokenProvider(
            store = store,
            nowMillis = { now },
            refresher = { it.copy(accessToken = "access-new", accountId = "acct-from-refresh") },
        )
        assertEquals("acct-from-refresh", tokens.acquire(OAuthProvider.CODEX).accountId)
        assertEquals("acct-from-refresh", store.load(OAuthProvider.CODEX)?.accountId)

        // 刷新仍无账号标识：显式要求重新登录，不拿空标识发请求。
        val stuck = OAuthTokenProvider(
            store = savedStore(legacy),
            nowMillis = { now },
            refresher = { it.copy(accessToken = "access-new") },
        )
        val error = assertFailsWith<OAuthException> { stuck.acquire(OAuthProvider.CODEX) }
        assertTrue(error.message!!.contains("重新登录"))
    }

    @Test
    fun geminiMissingProjectDiscoversAndPersists() {
        val account = OAuthAccount(
            provider = OAuthProvider.GEMINI,
            accessToken = "access-gemini",
            refreshToken = "refresh-demo",
            expiresAtMillis = now + 3_600_000,
        )
        val store = savedStore(account)
        var discoveredWith: String? = null
        val tokens = OAuthTokenProvider(
            store = store,
            nowMillis = { now },
            refresher = { error("未过期不应刷新") },
            geminiProjectDiscoverer = { token ->
                discoveredWith = token
                "project-demo"
            },
        )
        assertEquals("project-demo", tokens.acquire(OAuthProvider.GEMINI).accountId)
        assertEquals("access-gemini", discoveredWith)
        assertEquals("project-demo", store.load(OAuthProvider.GEMINI)?.accountId)

        // 发现失败显式报错，不回退。
        val failing = OAuthTokenProvider(
            store = savedStore(account),
            nowMillis = { now },
            geminiProjectDiscoverer = { throw OAuthException("loadCodeAssist 失败：HTTP 403") },
        )
        val error = assertFailsWith<OAuthException> { failing.acquire(OAuthProvider.GEMINI) }
        assertTrue(error.message!!.contains("项目标识发现失败"))
    }

    // ------------------------------------------------ id_token 解析

    @Test
    fun parseTokenResponseExtractsCodexAccountIdAndEmail() {
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"email":"demo@example.com","https://api.openai.com/auth":{"chatgpt_account_id":"acct-123"}}"""
                .toByteArray(Charsets.UTF_8),
        )
        val account = parseTokenResponse(
            json = """{"access_token":"a1","refresh_token":"r1","expires_in":3600,"id_token":"h.$payload.s"}""",
            provider = OAuthProvider.CODEX,
            nowMillis = now,
        )
        assertEquals("acct-123", account.accountId)
        assertEquals("demo@example.com", account.accountLabel)

        // 刷新响应不带 id_token 时保留旧账号标识。
        val refreshed = parseTokenResponse(
            json = """{"access_token":"a2","expires_in":3600}""",
            provider = OAuthProvider.CODEX,
            nowMillis = now,
            previous = account,
        )
        assertEquals("acct-123", refreshed.accountId)
        assertEquals("demo@example.com", refreshed.accountLabel)
    }

    // ------------------------------------------------ 请求头与日志脱敏

    @Test
    fun subscriptionHeadersShapeAndRedactedLogForm() {
        val secret = "access-token-must-not-appear-in-log"
        val codex = OAuthAccount(
            provider = OAuthProvider.CODEX,
            accessToken = secret,
            accountId = "acct-demo",
        )
        val headers = subscriptionHeaders(codex, stream = true)
        val byName = headers.associate { it.name to it.value }
        assertEquals("Bearer $secret", byName["Authorization"])
        assertEquals("acct-demo", byName["ChatGPT-Account-Id"])
        assertEquals("responses=experimental", byName["OpenAI-Beta"])
        assertEquals("codex_cli_rs", byName["originator"])
        assertTrue(byName["User-Agent"]!!.startsWith("codex_cli_rs/"))
        assertEquals("text/event-stream", byName["Accept"])

        // 日志形态与账号默认字符串都不含令牌明文。
        val logForm = redactedHeadersForLog(headers)
        assertFalse(logForm.contains(secret))
        assertTrue(logForm.contains("Authorization: Bearer <redacted>"))
        assertFalse(codex.toString().contains(secret))

        val grokHeaders = subscriptionHeaders(
            OAuthAccount(provider = OAuthProvider.GROK, accessToken = secret),
        ).associate { it.name to it.value }
        assertEquals("Bearer $secret", grokHeaders["Authorization"])
        assertEquals("grok-cli", grokHeaders["User-Agent"])
        assertFalse(redactedHeadersForLog(subscriptionHeaders(codex)).contains(secret))

        val geminiHeaders = subscriptionHeaders(
            OAuthAccount(provider = OAuthProvider.GEMINI, accessToken = secret, accountId = "p"),
        ).associate { it.name to it.value }
        assertEquals("Bearer $secret", geminiHeaders["Authorization"])
        assertTrue(geminiHeaders["User-Agent"]!!.startsWith("antigravity/hub/"))
    }

    @Test
    fun syntheticSettingCarriesTokenInMemoryOnly() {
        val secret = "access-token-must-not-persist"
        val setting = ProviderSetting.Codex(name = "Codex 订阅", enabled = true)
        val synthetic = syntheticResponsesSetting(
            setting,
            OAuthAccount(
                provider = OAuthProvider.CODEX,
                accessToken = secret,
                accountId = "acct-demo",
            ),
        )
        assertEquals("https://chatgpt.com/backend-api/codex", synthetic.baseUrl)
        assertTrue(synthetic.useResponseApi)
        // 合成设置若误走落盘校验，必须被明文密钥规则拦下。
        assertFailsWith<IllegalArgumentException> { synthetic.validatedForDesktop() }

        // 订阅设置本身落盘不含令牌且校验通过。
        assertEquals(setting, setting.validatedForDesktop())
        val bookJson = Json.encodeToString(
            ProviderBook.serializer(),
            ProviderBook(providers = listOf(setting)),
        )
        assertFalse(bookJson.contains(secret))
    }

    @Test
    fun subscriptionParamsAddHeadersAndReasoningWithoutDuplicateAuth() {
        val params = TextGenerationParams(
            model = Model(
                modelId = "demo-model",
                abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
            ),
            reasoningLevel = ReasoningLevel.HIGH,
        )
        val account = OAuthAccount(
            provider = OAuthProvider.CODEX,
            accessToken = "access-demo",
            accountId = "acct-demo",
        )
        val adjusted = subscriptionParams(params, account, stream = true)
        assertTrue(adjusted.customHeaders.none { it.name == "Authorization" })
        assertTrue(adjusted.customHeaders.any { it.name == "ChatGPT-Account-Id" })
        val reasoning = adjusted.customBody.first { it.key == "reasoning" }.value as JsonObject
        assertEquals("high", (reasoning["effort"] as JsonPrimitive).content)
        assertEquals("auto", (reasoning["summary"] as JsonPrimitive).content)
    }

    // ------------------------------------------------ 模型清单解析

    @Test
    fun parseSubscriptionModelLists() {
        val codex = parseCodexModels(
            """{"models":[
                {"slug":"gpt-demo","display_name":"GPT Demo","visibility":"list",
                 "input_modalities":["text","image"],"supported_reasoning_levels":[{"effort":"low"}]},
                {"slug":"internal-demo","visibility":"hide"},
                {"display_name":"no slug","visibility":"list"}
            ]}""",
        )
        assertEquals(listOf("gpt-demo"), codex.map { it.modelId })
        assertEquals("GPT Demo", codex[0].displayName)
        assertTrue(ModelAbility.REASONING in codex[0].abilities)
        assertTrue(ModelAbility.TOOL in codex[0].abilities)

        val grok = parseGrokModels(
            """{"data":[{"id":"grok-demo"},{"id":"grok-imagine-image"},{"id":"grok-imagine-video"}]}""",
        )
        assertEquals(3, grok.size)
        assertEquals(ModelType.CHAT, grok[0].type)
        assertEquals(ModelType.IMAGE, grok[1].type)
        assertEquals(ModelType.VIDEO, grok[2].type)

        val gemini = parseGeminiModels(
            """{"models":{
                "gemini-demo":{"displayName":"Gemini Demo","supportsImages":true,"supportsThinking":true},
                "internal-demo":{"isInternal":true},
                "gemini-3.1-pro-high":{"displayName":"Denied"}
            }}""",
        )
        assertEquals(listOf("gemini-demo"), gemini.map { it.modelId })
        assertTrue(ModelAbility.REASONING in gemini[0].abilities)

        assertFailsWith<IllegalStateException> { parseCodexModels("not json") }
        assertTrue(parseGeminiModels("""{}""").isEmpty())
    }

    // ------------------------------------------------ 提供商列表合并

    @Test
    fun subscriptionProvidersMergeIntoBookAndPersist() {
        val dir = Files.createTempDirectory("yao-oauth-provider-test")
        val store = ProviderStore(dir.resolve("providers.json"))
        val seeded = ProviderBook(
            providers = listOf(
                ProviderSetting.OpenAI(
                    name = "默认网关",
                    baseUrl = "https://example.com/v1",
                    apiKey = "\$\$YAO_API_KEY",
                    models = listOf(Model(modelId = "demo")),
                ),
            ),
        )
        val merged = seeded.withSubscriptionProviders()
        assertEquals(
            listOf("openai", "codex", "gemini_oauth", "grok"),
            merged.providers.map { it.providerKey },
        )
        // 幂等：重复合并不重复添加，已有条目（含模型）原样保留。
        val withModels = merged.copy(
            providers = merged.providers.map {
                if (it is ProviderSetting.Codex) {
                    it.copy(models = listOf(Model(modelId = "gpt-demo")))
                } else {
                    it
                }
            },
        )
        val again = withModels.withSubscriptionProviders()
        assertEquals(4, again.providers.size)
        assertEquals(
            listOf("gpt-demo"),
            again.providers.first { it.providerKey == "codex" }.models.map { it.modelId },
        )

        // 订阅条目可落盘并读回（无令牌字段），选中订阅模型可持久化。
        val codex = again.providers.first { it.providerKey == "codex" }
        store.save(
            again.copy(
                selectedProviderId = codex.id.toString(),
                selectedModelId = "gpt-demo",
            ),
        )
        val loaded = store.load { ProviderBook() }
        assertEquals(
            listOf("openai", "codex", "gemini_oauth", "grok"),
            loaded.providers.map { it.providerKey },
        )
        assertEquals(codex.id.toString(), loaded.selectedProviderId)
        assertFalse(Files.readString(dir.resolve("providers.json")).contains("access"))
    }

    // ------------------------------------------------ Gemini 请求体修正

    @Test
    fun adjustGeminiRequestBodyRules() {
        fun body(budget: Int, maxTokens: Int?) = buildJsonObject {
            put("generationConfig", buildJsonObject {
                put("thinkingConfig", buildJsonObject { put("thinkingBudget", budget) })
                if (maxTokens != null) put("maxOutputTokens", maxTokens)
            })
        }
        fun configOf(json: JsonObject) = json["generationConfig"] as JsonObject
        fun budgetOf(json: JsonObject) =
            ((configOf(json)["thinkingConfig"] as JsonObject)["thinkingBudget"] as JsonPrimitive)
                .content.toInt()

        // 低预算抬到 1024，maxOutputTokens 同步留余量。
        val raised = adjustGeminiRequestBody("gemini-demo", body(256, null))
        assertEquals(1024, budgetOf(raised))
        assertEquals(
            1024 + 8192,
            (configOf(raised)["maxOutputTokens"] as JsonPrimitive).content.toInt(),
        )

        // 已足够时不改。
        val ok = adjustGeminiRequestBody("gemini-demo", body(4096, 16384))
        assertEquals(4096, budgetOf(ok))
        assertEquals(
            16384,
            (configOf(ok)["maxOutputTokens"] as JsonPrimitive).content.toInt(),
        )

        // GPT-OSS 整段去掉 thinkingConfig。
        val gptOss = adjustGeminiRequestBody("gpt-oss-demo", body(4096, 16384))
        assertFalse("thinkingConfig" in configOf(gptOss))
    }
}
