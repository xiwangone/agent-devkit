import browser.BrowserController
import browser.BrowserStore
import browser.NativeBrowserHost
import browser.NativeEngine
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserLinuxHostContractDesktopTest {
    @Test
    fun openingFailsWhenWebKitHostExitsBeforeReady() {
        if (!isLinux()) return
        val dir = Files.createTempDirectory("yao-fake-webkit-no-ready")
        val python = executable(dir.resolve("fake-python"), """
            #!/bin/sh
            sleep 0.15
            exit 7
        """.trimIndent())
        val host = NativeBrowserHost(
            NativeEngine.WebKitGtk(python.toString()),
            dir.resolve("host"),
        )
        try {
            val result = host.open("https://example.test")
            assertTrue(result.isFailure, "宿主未发 ready 且已退出时，打开不能报告成功")
            assertFalse(host.isRunning)
        } finally {
            host.close()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun activatingTabShowsOnlyItsWebKitHostWindow() {
        if (!isLinux()) return
        val dir = Files.createTempDirectory("yao-fake-webkit-tabs")
        val python = executable(dir.resolve("fake-python"), """
            #!/bin/sh
            host_dir=$(dirname "${'$'}1")
            state="${'$'}host_dir/window-${'$'}${'$'}.state"
            printf visible > "${'$'}state"
            printf '{"event":"ready"}\n'
            while IFS= read -r line; do
              case "${'$'}line" in
                *'"action":"hide"'*) printf hidden > "${'$'}state" ;;
                *'"action":"show"'*) printf visible > "${'$'}state" ;;
                *'"action":"close"'*) rm -f "${'$'}state"; exit 0 ;;
              esac
            done
            rm -f "${'$'}state"
        """.trimIndent())
        val hostDir = dir.resolve("host")
        val controller = BrowserController(
            store = BrowserStore(dir.resolve("browser.json").toFile()),
            workDir = hostDir,
            downloadDir = dir.resolve("downloads"),
            engineProvider = { NativeEngine.WebKitGtk(python.toString()) },
        )
        try {
            assertTrue(controller.open("https://first.example").isSuccess)
            assertTrue(controller.open("https://second.example", newTab = true).isSuccess)
            waitUntil(3_000) { stateFiles(hostDir).size == 2 }
            assertTrue(controller.activateTab(0).isSuccess)
            Thread.sleep(100)
            val states = stateFiles(hostDir).map { Files.readString(it) }
            assertEquals(1, states.count { it == "visible" }, "切换后应只显示当前页签宿主窗口")
        } finally {
            controller.closeTab(0)
            controller.closeTab(0)
            dir.toFile().deleteRecursively()
        }
    }

    private fun isLinux(): Boolean = System.getProperty("os.name").lowercase().contains("linux")

    private fun executable(path: Path, body: String): Path {
        Files.writeString(path, body + "\n")
        check(path.toFile().setExecutable(true)) { "无法创建本地合成宿主可执行文件" }
        return path
    }

    private fun stateFiles(dir: Path): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { files ->
            files.filter { it.fileName.toString().startsWith("window-") }.toList()
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(condition(), "等待合成 WebKit 宿主状态超时")
    }
}
