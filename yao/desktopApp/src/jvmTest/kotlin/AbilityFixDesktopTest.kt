import kotlinx.coroutines.runBlocking
import localtools.isExecutableOrAlias
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import providers.ProviderBook
import providers.ProviderStore
import providers.defaultChatModel
import providers.networkRetryInterceptor
import providers.providerHttpClient
import providers.selectedModel
import providers.withFilledAbilities
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AbilityFixDesktopTest {

    @Test
    fun emptyAbilitiesAreFilledAtRuntime() {
        val unknown = Model(modelId = "some-unknown-text-model").withFilledAbilities()
        assertTrue(ModelAbility.TOOL in unknown.abilities)
        assertTrue(ModelAbility.REASONING in unknown.abilities)
        // 已有能力不覆盖
        val preset = Model(modelId = "x", abilities = listOf(ModelAbility.TOOL))
        assertEquals(listOf(ModelAbility.TOOL), preset.withFilledAbilities().abilities)
        // 种子/默认模型带工具能力
        assertTrue(ModelAbility.TOOL in defaultChatModel("m").abilities)
    }

    @Test
    fun providerStoreLoadFillsAbilitiesWithoutRewritingFile() {
        val dir = Files.createTempDirectory("yao-ability")
        val file = dir.resolve("providers.json")
        val store = ProviderStore(file)
        val setting = ProviderSetting.OpenAI(
            name = "gw",
            baseUrl = "https://example.com/v1",
            apiKey = "\$\$KEY",
            models = listOf(Model(modelId = "unknown-model-xyz", displayName = "unknown-model-xyz")),
        )
        store.save(ProviderBook(listOf(setting), setting.id.toString(), "unknown-model-xyz"))
        val onDiskBefore = Files.readString(file)
        val book = store.load { ProviderBook() }
        val model = book.selectedModel(book.providers.first())
        assertTrue(model != null && ModelAbility.TOOL in model.abilities)
        // 运行时补齐不静默改文件
        assertEquals(onDiskBefore, Files.readString(file))
    }

    @Test
    fun chatCompletionRequestBodyContainsTools() = runBlocking {
        var capturedBody = ""
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val buffer = Buffer()
                chain.request().body?.writeTo(buffer)
                capturedBody = buffer.readUtf8()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(400)
                    .message("bad")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val provider = OpenAIProvider(client)
        val setting = ProviderSetting.OpenAI(
            name = "gw",
            baseUrl = "https://example.com/v1",
            apiKey = "test-key",
        )
        val tool = Tool(
            name = "config_set",
            description = "set config",
            execute = { listOf(UIMessagePart.Text("ok")) },
        )
        runCatching {
            provider.generateText(
                setting,
                listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi")))),
                TextGenerationParams(
                    model = Model(modelId = "unknown-model-xyz").withFilledAbilities(),
                    tools = listOf(tool),
                ),
            )
        }
        assertTrue(capturedBody.contains("\"tools\""), "请求体应含 tools 字段: $capturedBody")
        assertTrue(capturedBody.contains("config_set"))
        Unit
    }

    @Test
    fun providerClientForcesHttp1AndCallTimeout() {
        val client = providerHttpClient()
        assertEquals(listOf(Protocol.HTTP_1_1), client.protocols)
        assertEquals(180_000, client.callTimeoutMillis)
    }

    @Test
    fun networkRetryRetriesTwiceThenSucceeds() {
        val attempts = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor(networkRetryInterceptor())
            .addInterceptor { chain ->
                if (attempts.incrementAndGet() < 3) throw IOException("boom")
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val response = client.newCall(
            Request.Builder().url("https://example.com/").build(),
        ).execute()
        assertEquals(200, response.code)
        assertEquals(3, attempts.get())
        response.close()
    }

    @Test
    fun pwshWindowsAppsAliasCountsAsExecutable() {
        val dir = Files.createTempDirectory("yao-alias")
        val aliasDir = dir.resolve("WindowsApps").toFile().apply { mkdirs() }
        val alias = File(aliasDir, "pwsh.exe").apply { createNewFile() }
        alias.setExecutable(false)
        assertTrue(isExecutableOrAlias(alias, "pwsh"))
        // 非 pwsh 的 0 字节文件不认
        val other = File(aliasDir, "foo.exe").apply { createNewFile() }
        other.setExecutable(false)
        assertEquals(other.canExecute(), isExecutableOrAlias(other, "foo"))
    }
}
