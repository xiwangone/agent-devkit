import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import llama.LLAMA_PROVIDER_NAME
import llama.LlamaChatMessage
import llama.LlamaClient
import llama.LlamaConfig
import llama.LlamaConfigStore
import llama.LlamaProcessHandle
import llama.LlamaServerManager
import llama.LlamaServerState
import llama.buildLlamaChatRequest
import llama.buildLlamaServerCommand
import llama.createLlamaTools
import llama.ensureLlamaProvider
import llama.isLlamaStreamDone
import llama.parseLlamaStreamDelta
import llama.resolveServerBinary
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import providers.ProviderBook
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LlamaDesktopTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun tempDir(): Path = Files.createTempDirectory("yao-llama-test")

    @Test
    fun serverCommandConstruction() {
        val config = LlamaConfig(
            serverBinaryPath = "/opt/llama/llama-server",
            modelPath = "/models/qwen3-4b-q4_k_m.gguf",
            port = 18081,
            contextSize = 8192,
            gpuLayers = 35,
            threads = 8,
            parallel = 2,
            extraArgs = listOf("--flash-attn"),
        )
        val command = buildLlamaServerCommand(config, Path.of("/opt/llama/llama-server"))
        assertEquals(
            listOf(
                Path.of("/opt/llama/llama-server").toString(),
                "-m", "/models/qwen3-4b-q4_k_m.gguf",
                "--alias", "qwen3-4b-q4_k_m",
                "--host", "127.0.0.1",
                "--port", "18081",
                "-c", "8192",
                "-ngl", "35",
                "--parallel", "2",
                "-t", "8",
                "--jinja",
                "--cors-origins", "localhost", "--no-cors-credentials",
                "--flash-attn",
            ),
            command,
        )

        // 默认值：自动线程不下发 -t，别名优先于文件名。
        val defaults = buildLlamaServerCommand(
            LlamaConfig(modelPath = "/m/a.gguf", modelAlias = "my-model"),
            Path.of("llama-server"),
        )
        assertFalse(defaults.contains("-t"))
        assertEquals("my-model", defaults[defaults.indexOf("--alias") + 1])
        assertEquals("http://127.0.0.1:18080/v1", LlamaConfig().baseUrl)
        assertEquals("http://127.0.0.1:18080/health", LlamaConfig().healthUrl)
    }

    @Test
    fun configValidationRejectsUnsafeValues() {
        assertFailsWith<IllegalArgumentException> {
            LlamaConfig(host = "0.0.0.0").validated()
        }
        assertFailsWith<IllegalArgumentException> {
            LlamaConfig(host = "192.168.1.10").validated()
        }
        assertEquals("127.0.0.1", LlamaConfig(host = "localhost").validated().host)
        assertFailsWith<IllegalArgumentException> { LlamaConfig(port = 80).validated() }
        assertFailsWith<IllegalArgumentException> { LlamaConfig(contextSize = 128).validated() }
        assertFailsWith<IllegalArgumentException> {
            LlamaConfig(extraArgs = listOf("--host", "0.0.0.0")).validated()
        }
        assertFailsWith<IllegalArgumentException> {
            LlamaConfig(extraArgs = listOf("--api-key=secret")).validated()
        }
    }

    @Test
    fun configRoundTripAndCorruptFallback() {
        val dir = tempDir()
        val file = dir.resolve("llama.json")
        val store = LlamaConfigStore(file)
        assertEquals(LlamaConfig(), store.load())

        val config = LlamaConfig(
            serverBinaryPath = "/opt/llama-server",
            modelPath = "/models/a.gguf",
            modelAlias = "a-model",
            port = 19090,
            gpuLayers = 20,
            extraArgs = listOf("--flash-attn"),
        )
        store.save(config)
        assertEquals(config, store.load())

        Files.writeString(file, "{not json")
        assertEquals(LlamaConfig(), store.load())
        val backups = Files.list(dir).use { stream ->
            stream.filter { it.fileName.toString().contains(".corrupt-") }.count()
        }
        assertTrue(backups >= 1, "损坏配置应备份原件")
    }

    @Test
    fun missingPathsFailExplicitly() {
        val dir = tempDir()
        // 未配置模型路径。
        val noModel = assertFailsWith<IllegalStateException> {
            LlamaConfig().validatedForStart(pathEnv = dir.toString(), isWindows = false)
        }
        assertTrue(noModel.message!!.contains("尚未配置 GGUF 模型路径"))

        // 模型路径不存在。
        val missingModel = assertFailsWith<IllegalStateException> {
            LlamaConfig(modelPath = dir.resolve("nope.gguf").toString())
                .validatedForStart(pathEnv = dir.toString(), isWindows = false)
        }
        assertTrue(missingModel.message!!.contains("GGUF 模型文件不存在"))

        // 非 gguf 后缀。
        val txt = dir.resolve("model.txt")
        Files.writeString(txt, "x")
        val wrongSuffix = assertFailsWith<IllegalStateException> {
            LlamaConfig(modelPath = txt.toString())
                .validatedForStart(pathEnv = dir.toString(), isWindows = false)
        }
        assertTrue(wrongSuffix.message!!.contains(".gguf"))

        // 模型在、二进制不在：报错带官方下载提示。
        val gguf = dir.resolve("a.gguf")
        Files.write(gguf, byteArrayOf(1, 2, 3))
        val missingBinary = assertFailsWith<IllegalStateException> {
            LlamaConfig(modelPath = gguf.toString())
                .validatedForStart(pathEnv = dir.toString(), isWindows = false)
        }
        assertTrue(missingBinary.message!!.contains("找不到 llama-server"))
        assertTrue(missingBinary.message!!.contains("github.com/ggml-org/llama.cpp/releases"))

        // PATH 里有可执行文件时解析成功。
        val binary = dir.resolve("llama-server")
        Files.writeString(binary, "#!/bin/sh\n")
        binary.toFile().setExecutable(true)
        assertEquals(
            binary.toAbsolutePath(),
            resolveServerBinary("llama-server", pathEnv = dir.toString(), isWindows = false),
        )
        assertNull(resolveServerBinary("llama-server", pathEnv = "", isWindows = false))
        val resolved = LlamaConfig(modelPath = gguf.toString())
            .validatedForStart(pathEnv = dir.toString(), isWindows = false)
        assertEquals(binary.toAbsolutePath(), resolved)
    }

    @Test
    fun providerRegistrationIsIdempotent() {
        val config = LlamaConfig(modelPath = "/models/qwen.gguf", port = 18080)
        val other = ProviderSetting.OpenAI(
            name = "默认网关",
            baseUrl = "https://example.com/v1",
            apiKey = "\$\$YAO_API_KEY",
            models = listOf(Model(modelId = "m1")),
        )
        val book = ProviderBook(
            providers = listOf(other),
            selectedProviderId = other.id.toString(),
            selectedModelId = "m1",
        )
        val once = ensureLlamaProvider(book, config)
        assertEquals(2, once.providers.size)
        // 不自动切换选中项。
        assertEquals(other.id.toString(), once.selectedProviderId)
        val llama = once.providers.first { it.name == LLAMA_PROVIDER_NAME }
        assertTrue(llama is ProviderSetting.OpenAI)
        assertEquals("http://127.0.0.1:18080/v1", llama.baseUrl)
        assertEquals("", llama.apiKey)
        assertEquals("qwen", llama.models.single().modelId)

        // 改端口后再次注册：原地更新、保留 id、不新增条目。
        val twice = ensureLlamaProvider(once, config.copy(port = 18082))
        assertEquals(2, twice.providers.size)
        val updated = twice.providers.first { it.name == LLAMA_PROVIDER_NAME }
        assertEquals(llama.id, updated.id)
        assertEquals(
            "http://127.0.0.1:18082/v1",
            (updated as ProviderSetting.OpenAI).baseUrl,
        )
    }

    @Test
    fun chatRequestAndStreamParsing() {
        val body = buildLlamaChatRequest(
            LlamaConfig(modelPath = "/m/qwen.gguf"),
            listOf(
                LlamaChatMessage("system", "你是助手"),
                LlamaChatMessage("user", "你好"),
            ),
            stream = true,
            temperature = 0.7,
            maxTokens = 128,
        )
        val parsed = json.parseToJsonElement(body).jsonObject
        assertEquals("qwen", parsed["model"]?.jsonPrimitive?.content)
        assertEquals("true", parsed["stream"]?.jsonPrimitive?.content)
        assertEquals(2, parsed["messages"]?.jsonArray?.size)
        assertEquals("128", parsed["max_tokens"]?.jsonPrimitive?.content)

        assertFailsWith<IllegalArgumentException> {
            buildLlamaChatRequest(
                LlamaConfig(),
                listOf(LlamaChatMessage("tool", "x")),
            )
        }

        assertEquals(
            "你",
            parseLlamaStreamDelta(
                """data: {"choices":[{"delta":{"content":"你"}}]}"""
            ),
        )
        assertNull(parseLlamaStreamDelta("""data: {"choices":[{"delta":{"role":"assistant"}}]}"""))
        assertNull(parseLlamaStreamDelta(""))
        assertNull(parseLlamaStreamDelta(": comment"))
        assertTrue(isLlamaStreamDone("data: [DONE]"))
        assertFalse(isLlamaStreamDone("""data: {"choices":[]}"""))
        assertFailsWith<IllegalStateException> {
            parseLlamaStreamDelta("""data: {"error":{"message":"out of memory"}}""")
        }
    }

    private class FakeHandle(
        var alive: Boolean = true,
        var exitCode: Int? = null,
    ) : LlamaProcessHandle {
        override val pid: Long = 4242
        var destroyed = false
        var forciblyDestroyed = false
        override fun isAlive(): Boolean = alive
        override fun exitCodeOrNull(): Int? = if (alive) null else exitCode
        override fun destroy() {
            destroyed = true
            alive = false
            exitCode = 0
        }
        override fun destroyForcibly() {
            forciblyDestroyed = true
            alive = false
            exitCode = 137
        }
        override fun waitFor(timeoutMs: Long): Boolean = !alive
    }

    @Test
    fun managerLifecycleWithFakeProcess() {
        val dir = tempDir()
        val gguf = dir.resolve("a.gguf")
        Files.write(gguf, byteArrayOf(1))
        val binary = dir.resolve("llama-server")
        Files.writeString(binary, "#!/bin/sh\n")
        binary.toFile().setExecutable(true)
        val config = LlamaConfig(
            serverBinaryPath = binary.toString(),
            modelPath = gguf.toString(),
            startupTimeoutSec = 5,
        )
        var healthy = false
        var handle = FakeHandle()
        val manager = LlamaServerManager(
            configProvider = { config },
            logFile = dir.resolve("llama-server.log"),
            processStarter = { _, _ -> handle },
            healthProbe = { healthy },
            sleeper = { healthy = true },
        )
        val started = manager.start()
        assertEquals(LlamaServerState.RUNNING, started.state)
        assertEquals(4242L, started.pid)

        // 已运行且健康：幂等，不重复拉进程。
        assertEquals(LlamaServerState.RUNNING, manager.start().state)

        val stopped = manager.stop()
        assertEquals(LlamaServerState.STOPPED, stopped.state)
        assertTrue(handle.destroyed)
        // 未运行时 stop 幂等。
        assertEquals(LlamaServerState.STOPPED, manager.stop().state)

        // 进程启动后立刻退出：显式失败。
        healthy = false
        handle = FakeHandle(alive = false, exitCode = 1)
        val failed = assertFailsWith<IllegalStateException> { manager.start() }
        assertTrue(failed.message!!.contains("启动后退出"))
        assertEquals(LlamaServerState.FAILED, manager.status().state)
    }

    @Test
    fun managerHealthTimeoutTerminatesProcess() {
        val dir = tempDir()
        val gguf = dir.resolve("a.gguf")
        Files.write(gguf, byteArrayOf(1))
        val binary = dir.resolve("llama-server")
        Files.writeString(binary, "#!/bin/sh\n")
        binary.toFile().setExecutable(true)
        val config = LlamaConfig(
            serverBinaryPath = binary.toString(),
            modelPath = gguf.toString(),
            startupTimeoutSec = 5,
        )
        val handle = FakeHandle()
        var now = 0L
        val manager = LlamaServerManager(
            configProvider = { config },
            logFile = dir.resolve("llama-server.log"),
            processStarter = { _, _ -> handle },
            healthProbe = { false },
            sleeper = { now += 10_000 },
            clockMs = { now },
        )
        val error = assertFailsWith<IllegalStateException> { manager.start() }
        assertTrue(error.message!!.contains("未通过健康检查"))
        assertTrue(handle.destroyed, "超时应终止子进程，不留僵尸")
        assertEquals(LlamaServerState.FAILED, manager.status().state)
    }

    @Test
    fun toolsStatusConfigureAndMissingModel() = runBlocking {
        val dir = tempDir()
        val store = LlamaConfigStore(dir.resolve("llama.json"))
        val manager = LlamaServerManager(
            configProvider = { store.load() },
            logFile = dir.resolve("llama-server.log"),
            healthProbe = { false },
        )
        var book = ProviderBook()
        val tools = createLlamaTools(
            store = store,
            manager = manager,
            client = LlamaClient(configProvider = { store.load() }),
            loadProviderBook = { book },
            saveProviderBook = { book = it },
        )
        assertEquals(
            listOf("llama_status", "llama_configure", "llama_start", "llama_stop", "llama_chat"),
            tools.map { it.name },
        )
        assertFalse(tools[0].needsApproval(json.parseToJsonElement("{}")))
        assertTrue(tools[1].needsApproval(json.parseToJsonElement("{}")))

        val statusText = (tools[0].execute(json.parseToJsonElement("{}"))
            .single() as UIMessagePart.Text).text
        val status = json.parseToJsonElement(statusText).jsonObject
        assertEquals("STOPPED", status["state"]?.jsonPrimitive?.content)
        assertTrue(status.containsKey("modelHint"))

        // 配置不存在的模型路径：显式报错且不落盘。
        val missingPath = dir.resolve("nope.gguf").toString().replace("\\", "\\\\")
        val badText = (tools[1].execute(
            json.parseToJsonElement("""{"modelPath":"$missingPath"}""")
        ).single() as UIMessagePart.Text).text
        assertTrue(badText.contains("不存在"))
        assertEquals("", store.load().modelPath)

        // start 在模型未配置时显式报错，不假装启动。
        val startText = (tools[2].execute(json.parseToJsonElement("{}"))
            .single() as UIMessagePart.Text).text
        assertTrue(startText.contains("尚未配置 GGUF 模型路径"))
        assertEquals(0, book.providers.size)
    }
}
