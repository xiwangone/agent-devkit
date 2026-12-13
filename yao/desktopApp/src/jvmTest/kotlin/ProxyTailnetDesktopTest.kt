import providers.ProxyConfig
import providers.ProxyMode
import providers.effectiveProxy
import providers.providerHttpClient
import providers.resolveProxyPassword
import tailnet.TailnetCommand
import tailnet.TailnetEvent
import tailnet.TailnetState
import tailnet.TailnetStatus
import tailnet.applyTailnetEvent
import tailnet.decodeTailnetEvent
import tailnet.encodeTailnetCommand
import tailnet.resolveTailnetBinary
import java.net.Proxy
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProxyTailnetDesktopTest {

    @Test
    fun proxyValidationAndEffective() {
        // 明文密码拒绝、缺主机/端口拒绝、带协议主机拒绝
        assertFailsWith<IllegalArgumentException> {
            ProxyConfig(mode = "http", host = "127.0.0.1", port = 7890, passwordRef = "plain").validated()
        }
        assertFailsWith<IllegalArgumentException> {
            ProxyConfig(mode = "http", host = "", port = 7890).validated()
        }
        assertFailsWith<IllegalArgumentException> {
            ProxyConfig(mode = "socks5", host = "http://127.0.0.1", port = 1080).validated()
        }
        assertFailsWith<IllegalArgumentException> {
            ProxyConfig(mode = "clash").validated()
        }
        val global = ProxyConfig(mode = ProxyMode.HTTP, host = "127.0.0.1", port = 7890)
        // 提供商 inherit 跟随全局；提供商直连覆盖全局；都未设直连
        assertEquals(global, effectiveProxy(ProxyConfig(), global))
        assertEquals(
            ProxyMode.DIRECT,
            effectiveProxy(ProxyConfig(mode = ProxyMode.DIRECT), global).mode,
        )
        assertEquals(ProxyMode.DIRECT, effectiveProxy(null, null).mode)
        assertEquals(ProxyMode.DIRECT, effectiveProxy(null, ProxyConfig()).mode)
        val socks = ProxyConfig(mode = ProxyMode.SOCKS5, host = "127.0.0.1", port = 1080)
        assertEquals(socks, effectiveProxy(socks, global))
    }

    @Test
    fun proxyPasswordRefAndClientConstruction() {
        val cfg = ProxyConfig(
            mode = ProxyMode.HTTP, host = "127.0.0.1", port = 7890,
            username = "u", passwordRef = "\$\$PROXY_PW",
        )
        assertEquals("secret", resolveProxyPassword(cfg) { name ->
            assertEquals("PROXY_PW", name); "secret"
        })
        assertFailsWith<IllegalStateException> {
            resolveProxyPassword(cfg) { null }
        }
        assertNull(resolveProxyPassword(ProxyConfig(mode = ProxyMode.DIRECT)) { "x" })

        val proxied = providerHttpClient(cfg, "secret")
        assertEquals(Proxy.Type.HTTP, proxied.proxy?.type())
        val direct = providerHttpClient(ProxyConfig(mode = ProxyMode.DIRECT), null)
        assertEquals(Proxy.NO_PROXY, direct.proxy)
        val socksClient = providerHttpClient(
            ProxyConfig(mode = ProxyMode.SOCKS5, host = "127.0.0.1", port = 1080), null,
        )
        assertEquals(Proxy.Type.SOCKS, socksClient.proxy?.type())
    }

    @Test
    fun settingsProxyAndTailnetValidation() {
        // 明文 auth key / 代理密码不落盘
        assertFailsWith<IllegalArgumentException> {
            YaoSettings(tailnetAuthKeyRef = "tskey-plain").validated()
        }
        assertFailsWith<IllegalArgumentException> {
            YaoSettings(
                globalProxy = ProxyConfig(mode = "http", host = "h", port = 1, passwordRef = "x"),
            ).validated()
        }
        assertFailsWith<IllegalArgumentException> {
            YaoSettings(tailnetHostname = "bad name!").validated()
        }
        val ok = YaoSettings(
            tailnetAuthKeyRef = "\$\$TS_AUTH",
            tailnetControlUrl = "https://headscale.example.com/",
        ).validated()
        assertEquals("https://headscale.example.com", ok.tailnetControlUrl)
    }

    @Test
    fun tailnetProtocolAndStateMachine() {
        val line = encodeTailnetCommand(
            TailnetCommand(
                cmd = "start", hostname = "yao-desktop", listenPort = 8765,
                forwardTo = "127.0.0.1:8765",
            ),
        )
        assertTrue(line.contains("\"cmd\":\"start\""))
        assertTrue(line.contains("\"listenPort\":8765"))

        var status = TailnetStatus()
        status = applyTailnetEvent(status, TailnetEvent(event = "starting"))
        assertEquals(TailnetState.STARTING, status.state)
        status = applyTailnetEvent(
            status,
            TailnetEvent(event = "needs_login", loginUrl = "https://login.example/abc"),
        )
        assertEquals(TailnetState.NEEDS_LOGIN, status.state)
        assertEquals("https://login.example/abc", status.loginUrl)
        status = applyTailnetEvent(
            status,
            TailnetEvent(event = "ready", ips = listOf("100.64.0.5", "fd7a::1")),
        )
        assertEquals(TailnetState.RUNNING, status.state)
        assertEquals(
            listOf("http://100.64.0.5:8765/", "http://[fd7a::1]:8765/"),
            status.accessAddresses(8765),
        )
        status = applyTailnetEvent(status, TailnetEvent(event = "error", message = "boom"))
        assertEquals(TailnetState.FAILED, status.state)
        assertEquals("boom", status.message)

        val decoded = decodeTailnetEvent("""{"event":"ready","ips":["100.64.0.5"]}""")
        assertEquals(listOf("100.64.0.5"), decoded?.ips)
        assertNull(decodeTailnetEvent("not json"))
        assertNull(decodeTailnetEvent("""{"ips":[]}"""))
    }

    @Test
    fun tailnetBinaryResolution() {
        val dir = Files.createTempDirectory("yao-tailnet-test")
        try {
            assertNull(resolveTailnetBinary("", dir))
            val binDir = dir.resolve("bin").also { Files.createDirectories(it) }
            val exeName = if (System.getProperty("os.name").lowercase().contains("win")) {
                "yao-tailnet.exe"
            } else {
                "yao-tailnet"
            }
            val bin = binDir.resolve(exeName).also { Files.writeString(it, "fake") }
            assertEquals(bin, resolveTailnetBinary("", dir))
            assertEquals(bin, resolveTailnetBinary(bin.toString(), dir))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
