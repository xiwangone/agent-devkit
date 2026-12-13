import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchService
import me.rerere.search.SearchServiceOptions
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import search.SearchBook
import search.SearchCredentialResolver
import search.SearchStore
import search.buildSearchOptions
import search.createSearchTools
import search.resolvedOptions
import search.searchOptionFields
import search.secretRef
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchDesktopTest {

    /** 捕获请求的假 client：拦截器直接回罐装响应，不发真实请求。 */
    private fun capturingClient(responseJson: String, captured: MutableList<Request>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                captured.add(chain.request())
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(responseJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

    private fun requestBodyText(request: Request): String {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    @Test
    fun configRoundTripKeepsReferenceAndParams() {
        val dir = Files.createTempDirectory("yao-search-test")
        val store = SearchStore(dir.resolve(".yao/search.json"))
        val book = SearchBook(
            options = SearchServiceOptions.TavilyOptions(
                apiKey = "\$\$TAVILY_API_KEY",
                depth = "basic",
                includeAnswer = false,
            ),
            resultSize = 7,
        )
        store.save(book)
        val loaded = store.load()
        assertEquals("tavily", loaded.options.typeKey)
        assertEquals("\$\$TAVILY_API_KEY", loaded.options.secretRef())
        assertEquals(7, loaded.resultSize)
        val tavily = loaded.options as SearchServiceOptions.TavilyOptions
        assertEquals("basic", tavily.depth)
        assertFalse(tavily.includeAnswer)
        // 落盘文本里只有引用，没有明文密钥形态。
        val raw = Files.readString(dir.resolve(".yao/search.json"))
        assertTrue(raw.contains("\$\$TAVILY_API_KEY"))
    }

    @Test
    fun plaintextSecretIsRejectedOnSaveAndLoad() {
        val dir = Files.createTempDirectory("yao-search-test")
        val file = dir.resolve("search.json")
        val store = SearchStore(file)
        assertFailsWith<IllegalArgumentException> {
            store.save(SearchBook(options = SearchServiceOptions.BraveOptions(apiKey = "plain-secret-value")))
        }
        assertFailsWith<IllegalArgumentException> {
            store.save(
                SearchBook(
                    options = SearchServiceOptions.SearXNGOptions(
                        url = "http://127.0.0.1:8888",
                        username = "u",
                        password = "plain-password",
                    ),
                ),
            )
        }
        // 手工写进盘的明文配置，读取时不静默使用：备份原件、显式提示、
        // 回退默认（免 key）继续运行。
        Files.writeString(
            file,
            """{"options":{"type":"brave","apiKey":"plain-secret-value"},"resultSize":10}""",
        )
        assertEquals("duckduckgo", store.load().options.typeKey)
    }

    @Test
    fun missingConfigDefaultsToKeyless() {
        val dir = Files.createTempDirectory("yao-search-test")
        val store = SearchStore(dir.resolve("search.json"))
        val book = store.load()
        assertEquals("duckduckgo", book.options.typeKey)
        assertEquals(10, book.resultSize)
    }

    @Test
    fun resolvedOptionsGoesThroughResolverWithDestination() {
        val book = SearchBook(options = SearchServiceOptions.TavilyOptions(apiKey = "\$\$TAVILY_API_KEY"))
        var seenName: String? = null
        var seenDestination: String? = null
        val resolved = book.resolvedOptions(SearchCredentialResolver { name, destination ->
            seenName = name
            seenDestination = destination
            "resolved-value"
        })
        assertEquals("TAVILY_API_KEY", seenName)
        assertEquals("https://api.tavily.com", seenDestination)
        assertEquals("resolved-value", (resolved as SearchServiceOptions.TavilyOptions).apiKey)
        // 原配置仍是引用，未被改写。
        assertEquals("\$\$TAVILY_API_KEY", book.options.secretRef())

        // 未授权（resolver 返回 null）显式报错，不发无密钥请求。
        assertFailsWith<IllegalStateException> {
            book.resolvedOptions(SearchCredentialResolver { _, _ -> null })
        }
        // 需 key 却没填引用，同样显式报错。
        assertFailsWith<IllegalArgumentException> {
            SearchBook(options = SearchServiceOptions.BraveOptions())
                .resolvedOptions(SearchCredentialResolver { _, _ -> "x" })
        }
        // 免 key 服务不碰 resolver。
        val keyless = SearchBook().resolvedOptions(SearchCredentialResolver { _, _ -> error("不应调用") })
        assertEquals("duckduckgo", keyless.typeKey)
    }

    @Test
    fun optionFieldsRoundTrip() {
        val grok = buildSearchOptions(
            typeKey = "grok",
            secretRef = "\$\$XAI_API_KEY",
            fields = mapOf(
                "model" to "grok-test",
                "customUrl" to "https://api.x.ai/v1/responses",
                "systemPrompt" to "prompt",
            ),
        ) as SearchServiceOptions.GrokOptions
        assertEquals("grok-test", grok.model)
        assertEquals("\$\$XAI_API_KEY", grok.secretRef())
        val fields = searchOptionFields(grok).associate { it.key to it.value }
        assertEquals("grok-test", fields["model"])
        assertEquals("prompt", fields["systemPrompt"])
    }

    @Test
    fun tavilyRequestConstruction() = runBlocking {
        val captured = mutableListOf<Request>()
        SearchService.init(
            capturingClient(
                """{"query":"kotlin","answer":"ans","images":[],"results":""" +
                    """[{"title":"T","url":"https://example.com","content":"C","score":0.9}]}""",
                captured,
            ),
        )
        try {
            val options = SearchServiceOptions.TavilyOptions(apiKey = "test-key", depth = "basic")
            val result = SearchService.getService(options).search(
                params = buildJsonObject { put("query", "kotlin") },
                commonOptions = SearchCommonOptions(resultSize = 5),
                serviceOptions = options,
            ).getOrThrow()
            assertEquals(1, result.items.size)
            assertEquals("T", result.items[0].title)

            val request = captured.single()
            assertEquals("POST", request.method)
            assertEquals("https://api.tavily.com/search", request.url.toString())
            assertEquals("Bearer test-key", request.header("Authorization"))
            val body = requestBodyText(request)
            assertTrue(body.contains("\"query\":\"kotlin\""), body)
            assertTrue(body.contains("\"max_results\":5"), body)
            assertTrue(body.contains("\"search_depth\":\"basic\""), body)
        } finally {
            SearchService.init(OkHttpClient())
        }
        Unit
    }

    @Test
    fun braveRequestConstruction() = runBlocking {
        val captured = mutableListOf<Request>()
        SearchService.init(
            capturingClient(
                """{"type":"search","web":{"results":""" +
                    """[{"type":"search_result","title":"T2","url":"https://example.org","description":"D"}]}}""",
                captured,
            ),
        )
        try {
            val options = SearchServiceOptions.BraveOptions(apiKey = "brave-key")
            val result = SearchService.getService(options).search(
                params = buildJsonObject { put("query", "hello world") },
                commonOptions = SearchCommonOptions(resultSize = 3),
                serviceOptions = options,
            ).getOrThrow()
            assertEquals("T2", result.items.single().title)

            val request = captured.single()
            assertEquals("GET", request.method)
            assertEquals("api.search.brave.com", request.url.host)
            assertEquals("/res/v1/web/search", request.url.encodedPath)
            assertEquals("hello world", request.url.queryParameter("q"))
            assertEquals("3", request.url.queryParameter("count"))
            assertEquals("brave-key", request.header("X-Subscription-Token"))
        } finally {
            SearchService.init(OkHttpClient())
        }
        Unit
    }

    @Test
    fun toolsAreReadOnlyAndSecretStaysOutOfOutput() = runBlocking {
        val dir = Files.createTempDirectory("yao-search-test")
        val store = SearchStore(dir.resolve("search.json"))
        store.save(SearchBook(options = SearchServiceOptions.TavilyOptions(apiKey = "\$\$TAVILY_API_KEY")))
        val captured = mutableListOf<Request>()
        SearchService.init(
            capturingClient(
                """{"query":"q","results":[{"title":"Hit","url":"https://example.com","content":"body","score":1.0}]}""",
                captured,
            ),
        )
        try {
            val tools = createSearchTools(store, SearchCredentialResolver { _, _ -> "resolved-secret" })
            assertEquals(listOf("web_search", "web_fetch"), tools.map { it.name })
            assertTrue(tools.none { it.needsApproval(buildJsonObject { }) })

            val output = tools[0].execute(buildJsonObject { put("query", "q") })
            val text = output.joinToString("") { (it as me.rerere.ai.ui.UIMessagePart.Text).text }
            assertTrue(text.contains("Hit"), text)
            assertFalse(text.contains("resolved-secret"), "密钥不得出现在工具输出里")
            assertEquals("Bearer resolved-secret", captured.single().header("Authorization"))
        } finally {
            SearchService.init(OkHttpClient())
        }
        Unit
    }
}
