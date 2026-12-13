import me.rerere.ai.provider.ProviderSetting
import providers.ProviderBook
import web.buildMaskedConfig
import web.maskDebugLines
import web.maskDebugText
import web.maskUrlForDebug
import web.parseBearerToken
import web.presentedDebugToken
import web.presentedWebToken
import web.sanitizeWebDebugSettings
import web.validateWebBind
import web.WebServerConfig
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatMediaMaskTokenDesktopTest {

    @Test
    fun maskJsonQuotedAndMultiWordValues() {
        // JSON：键名后引号 + 引号值到闭合，多词值不漏后半截。
        val json = maskDebugText(
            """{"password":"correct horse battery","user":"bob","api_key":"key with spaces"}""",
        )
        assertFalse(json.contains("correct"), json)
        assertFalse(json.contains("horse"), json)
        assertFalse(json.contains("battery"), json)
        assertFalse(json.contains("key with spaces"), json)
        assertTrue(json.contains("\"user\":\"bob\""), json)
        assertTrue(json.contains("\"password\":\"***\""), json)

        // 单引号与键值间空格。
        val single = maskDebugText("'password' : 'my secret phrase' next=ok")
        assertFalse(single.contains("my secret"), single)
        assertFalse(single.contains("phrase"), single)
        assertTrue(single.contains("next=ok"), single)

        // 裸多词值：整段遮到下一个赋值前，后续字段保留。
        val bare = maskDebugText("password: correct horse battery user=bob")
        assertFalse(bare.contains("correct"), bare)
        assertFalse(bare.contains("battery"), bare)
        assertTrue(bare.contains("user=bob"), bare)

        // name/value 对：敏感性在 name 的值里。
        val pair = maskDebugText("""{"name":"x-api-key","value":"pair-secret-value"}""")
        assertFalse(pair.contains("pair-secret-value"), pair)

        // $$引用名保留，普通字段不误伤。
        val ref = maskDebugText("""{"api_key":"${'$'}${'$'}MY_KEY","model":"demo"}""")
        assertTrue(ref.contains("${'$'}${'$'}MY_KEY"), ref)
        assertTrue(ref.contains("demo"), ref)
    }

    @Test
    fun maskAuthorizationBasicDigestAndCookieWholeSegment() {
        val basic = maskDebugText("Authorization: Basic dXNlcjpwYXNzd29yZA==")
        assertFalse(basic.contains("dXNlcjpwYXNzd29yZA"), basic)
        assertTrue(basic.contains("***"), basic)

        val digest = maskDebugText(
            "Authorization: Digest username=\"alice\", realm=\"demo\", " +
                "nonce=\"nonce-value\", response=\"response-value\"",
        )
        assertFalse(digest.contains("alice"), digest)
        assertFalse(digest.contains("nonce-value"), digest)
        assertFalse(digest.contains("response-value"), digest)

        val digestJson = maskDebugText(
            """{"Authorization":"Digest username=\"alice\", response=\"response-value\""}""",
        )
        assertFalse(digestJson.contains("alice"), digestJson)
        assertFalse(digestJson.contains("response-value"), digestJson)

        val cookie = maskDebugText("Cookie: session=session-value; theme=dark")
        assertFalse(cookie.contains("session-value"), cookie)
        assertFalse(cookie.contains("theme=dark"), cookie)

        val bearer = maskDebugText("authorization: bearer bearer-token-value")
        assertFalse(bearer.contains("bearer-token-value"), bearer)
    }

    @Test
    fun maskLogTailPrivateKeyAcrossLines() {
        val lines = listOf(
            "start",
            "-----BEGIN PRIVATE KEY-----",
            "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVphYmNkZWZnaGlqa2xtbm9wcQ==",
            "-----END PRIVATE KEY-----",
            "end token=tail-secret-value",
        )
        val masked = maskDebugLines(lines).joinToString("\n")
        assertFalse(masked.contains("QUJDREVGR0hJSktM"), masked)
        assertFalse(masked.contains("tail-secret-value"), masked)
        assertTrue(masked.contains("start"), masked)
        assertTrue(masked.contains("end"), masked)

        // 尾巴从私钥块中间截起（只有 END）与未写完（只有 BEGIN）都遮。
        val orphan = maskDebugLines(
            listOf(
                "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVphYmNkZWZnaGlqa2xtbm9wcQ==",
                "-----END PRIVATE KEY-----",
                "after",
            ),
        ).joinToString("\n")
        assertFalse(orphan.contains("QUJDREVGR0hJSktM"), orphan)
        assertTrue(orphan.contains("after"), orphan)

        val unterminated = maskDebugText(
            "before\n-----BEGIN PRIVATE KEY-----\nQUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVphYmNkZWZnaGlqa2xtbm9wcQ==",
        )
        assertFalse(unterminated.contains("QUJDREVGR0hJSktM"), unterminated)
        assertTrue(unterminated.contains("before"), unterminated)

        // readLogTail 整段遮罩：文件里跨行的私钥块不漏中间行。
        val dir = Files.createTempDirectory("yao-mask-tail")
        val file = dir.resolve("app.log")
        Files.write(file, lines)
        val tail = web.readLogTail(file, 10).joinToString("\n")
        assertFalse(tail.contains("QUJDREVGR0hJSktM"), tail)
    }

    @Test
    fun maskedConfigBaseUrlStripsQueryAndUserInfo() {
        val settings = YaoSettings(
            baseUrl = "https://user:pass-value@example.com:8443/v1?api_key=query-value#frag",
        )
        val book = ProviderBook(
            providers = listOf(
                ProviderSetting.OpenAI(
                    name = "A",
                    apiKey = "${'$'}${'$'}MY_KEY",
                    baseUrl = "https://token-value@api.example.com/v1?key=query-value",
                ),
            ),
        )
        val config = buildMaskedConfig(settings, book).toString()
        assertFalse(config.contains("pass-value"), config)
        assertFalse(config.contains("query-value"), config)
        assertFalse(config.contains("token-value@"), config)
        assertTrue(config.contains("example.com:8443/v1"), config)
        assertTrue(config.contains("api.example.com/v1"), config)
        assertTrue(config.contains("?***"), config)

        assertEquals(
            "https://example.com/v1",
            maskUrlForDebug("https://example.com/v1"),
        )
        assertEquals("", maskUrlForDebug("  "))
    }

    @Test
    fun dataImageClassificationAndLabel() {
        val payload = Base64.getEncoder().encodeToString(ByteArray(3 * 1024) { 1 })
        val dataUrl = "data:image/png;base64,$payload"
        assertTrue(isDataImageUrl(dataUrl))
        assertTrue(isDataImageUrl(" DATA:IMAGE/WEBP;base64,$payload"))
        assertFalse(isDataImageUrl("data:text/plain;base64,$payload"))
        assertFalse(isDataImageUrl("file:///tmp/a.png"))
        assertEquals(3L * 1024, dataImageApproxBytes(dataUrl))

        val info = classifyChatMedia(dataUrl)
        assertEquals(ChatMediaKind.DATA_IMAGE, info.kind)
        assertTrue(info.label.contains("图片 3 KB"), info.label)
        assertTrue(info.label.contains("png"), info.label)
        assertFalse(info.label.contains(payload.take(24)), info.label)

        // 只收 file: 本地路径：裸路径/远程地址不算本地文件，标签不带原文。
        assertEquals(
            ChatMediaKind.LOCAL_FILE,
            classifyChatMedia("file:///tmp/pic.png").kind,
        )
        assertTrue(localMediaFile("file:///tmp/pic.png") != null)
        assertNull(localMediaFile("/tmp/pic.png"))
        assertNull(localMediaFile("https://example.com/pic.png?sig=secret-value"))
        assertNull(localMediaFile(dataUrl))
        val remote = classifyChatMedia("https://example.com/pic.png?sig=secret-value")
        assertEquals(ChatMediaKind.OTHER, remote.kind)
        assertFalse(remote.label.contains("secret-value"), remote.label)
        assertFalse(remote.label.contains("example.com"), remote.label)
    }

    @Test
    fun tokenParsingLowercaseBearerAndEmptyHeaderFallback() {
        assertEquals("abc", parseBearerToken("Bearer abc"))
        assertEquals("abc", parseBearerToken("bearer abc"))
        assertEquals("abc", parseBearerToken("BEARER   abc  "))
        assertNull(parseBearerToken("bearer   "))
        assertNull(parseBearerToken("   "))
        assertNull(parseBearerToken(null))

        // 空 X-Yao-Debug-Token + 正确 Bearer 不应被空头挡住。
        assertEquals("debug-value", presentedDebugToken("", "bearer debug-value"))
        assertEquals("debug-value", presentedDebugToken("  ", "Bearer debug-value"))
        assertEquals("debug-value", presentedDebugToken(null, "bearer debug-value"))
        // 专用头非空时优先。
        assertEquals("header-value", presentedDebugToken(" header-value ", "bearer other"))
        assertNull(presentedDebugToken("", null))

        assertEquals("web-value", presentedWebToken("bearer web-value", "query-value"))
        assertEquals("query-value", presentedWebToken("", " query-value "))
        assertNull(presentedWebToken(null, " "))
    }

    @Test
    fun tokenTrimAndDebugConfigSanitize() {
        val validated = validateWebBind(
            WebServerConfig(
                token = "  web-token-value  ",
                debugEnabled = true,
                debugToken = "  debug-token-value-123456  ",
            ),
        )
        assertEquals("web-token-value", validated.token)
        assertEquals("debug-token-value-123456", validated.debugToken)

        // 调试配置不合法只关 debugEnabled，其余设置保留、token trim。
        val sanitized = sanitizeWebDebugSettings(
            YaoSettings(
                modelId = "keep-model",
                webToken = "  same-token-value-123456  ",
                debugEnabled = true,
                debugToken = "same-token-value-123456",
            ),
        )
        assertFalse(sanitized.debugEnabled)
        assertEquals("keep-model", sanitized.modelId)
        assertEquals("same-token-value-123456", sanitized.webToken)

        val short = sanitizeWebDebugSettings(
            YaoSettings(debugEnabled = true, debugToken = " short "),
        )
        assertFalse(short.debugEnabled)
        assertEquals("short", short.debugToken)

        val valid = sanitizeWebDebugSettings(
            YaoSettings(
                webToken = "web-token-value",
                debugEnabled = true,
                debugToken = " debug-token-value-123456 ",
            ),
        )
        assertTrue(valid.debugEnabled)
        assertEquals("debug-token-value-123456", valid.debugToken)
    }
}
