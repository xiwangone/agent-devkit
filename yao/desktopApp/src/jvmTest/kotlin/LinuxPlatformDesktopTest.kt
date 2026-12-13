import computer.linuxActionScript
import computer.linuxInput
import computer.linuxScreenshot
import computer.linuxTreeScript
import computer.linuxWindowsScript
import computer.pyQuote
import computer.ydotoolKeySpec
import localtools.detectShell
import localtools.detectShellWithEnv
import platform.DisplaySession
import platform.HostOs
import platform.displaySession
import platform.hostOs
import vault.LocalKeyCipher
import vault.SecretServiceCipher
import vault.SecretToolRunner
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LinuxPlatformDesktopTest {

    @Test
    fun osAndSessionDetection() {
        assertEquals(HostOs.LINUX, hostOs("Linux"))
        assertEquals(HostOs.WINDOWS, hostOs("Windows 11"))
        assertEquals(
            DisplaySession.WAYLAND,
            displaySession(HostOs.LINUX) { if (it == "WAYLAND_DISPLAY") "wayland-1" else "/tmp/.X11" },
        )
        assertEquals(
            DisplaySession.X11,
            displaySession(HostOs.LINUX) { if (it == "DISPLAY") ":0" else null },
        )
        assertEquals(DisplaySession.HEADLESS, displaySession(HostOs.LINUX) { null })
    }

    @Test
    fun linuxShellDetection() {
        val all = { _: String -> true }
        assertEquals(listOf("zsh", "-lc"), detectShellWithEnv("Linux", "/usr/bin/zsh", all))
        assertEquals(listOf("fish", "-c"), detectShellWithEnv("Linux", "/usr/bin/fish", all))
        assertEquals(listOf("bash", "-lc"), detectShellWithEnv("Linux", "/bin/dash", all))
        assertEquals(
            listOf("sh", "-c"),
            detectShellWithEnv("Linux", "/usr/bin/zsh") { it == "sh" },
        )
        // Windows 口径不回归
        assertEquals(
            listOf("pwsh", "-NoProfile", "-NonInteractive", "-Command"),
            detectShellWithEnv("Windows 11", null, all),
        )
    }

    @Test
    fun secretServiceRoundTripAndLegacyDecrypt() {
        val dir = Files.createTempDirectory("yao-ss-test")
        var stored: String? = null
        val runner = SecretToolRunner { args, stdin ->
            when (args.first()) {
                "lookup" -> platform.CommandResult(
                    if (stored == null) 1 else 0, stored ?: "", "",
                )
                "store" -> {
                    stored = stdin
                    platform.CommandResult(0, "", "")
                }
                else -> platform.CommandResult(2, "", "unknown")
            }
        }
        val warnings = mutableListOf<String>()
        val cipher = SecretServiceCipher.createOrFallback(dir, runner) { warnings += it }
        assertTrue(cipher is SecretServiceCipher)
        assertTrue(warnings.isEmpty())
        val encrypted = cipher.encrypt("s3cret-value")
        assertTrue(encrypted.startsWith("ss:"))
        assertEquals("s3cret-value", cipher.decrypt(encrypted))
        // 旧本地密钥密文双读
        val legacy = LocalKeyCipher(dir)
        assertEquals("old", cipher.decrypt(legacy.encrypt("old")))
        // 主密钥已存入（Base64 32 字节），且不等于明文
        assertEquals(32, Base64.getDecoder().decode(stored).size)
    }

    @Test
    fun secretServiceFallbackWarnsExplicitly() {
        val dir = Files.createTempDirectory("yao-ss-fallback")
        val runner = SecretToolRunner { _, _ ->
            throw IllegalStateException("secret-tool not found")
        }
        val warnings = mutableListOf<String>()
        val cipher = SecretServiceCipher.createOrFallback(dir, runner) { warnings += it }
        assertTrue(cipher is LocalKeyCipher)
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("回退本地密钥文件"))
        assertEquals("v", cipher.decrypt(cipher.encrypt("v")))
        // ss: 密文在本地实现下显式报错，不静默乱解
        assertFailsWith<IllegalArgumentException> { cipher.decrypt("ss:AAAA") }
    }

    @Test
    fun atspiScriptsAndQuoting() {
        assertTrue(linuxWindowsScript().contains("Atspi"))
        assertTrue(linuxTreeScript("a'b", "app", 6).contains("a\\'b"))
        assertTrue(linuxActionScript("t", "p", "OK", "push button", "invoke", "").contains("do_action"))
        assertEquals("'a\\'b'", pyQuote("a'b"))
        assertEquals("KEY_LEFTCTRL+KEY_C", ydotoolKeySpec("ctrl+c"))
        assertEquals("KEY_ENTER", ydotoolKeySpec("enter"))
    }

    @Test
    fun waylandMissingToolsExplicitErrors() {
        val dir = Files.createTempDirectory("yao-shot")
        val noTools: (String) -> String? = { null }
        val shotError = assertFailsWith<IllegalStateException> {
            linuxScreenshot(DisplaySession.WAYLAND, dir, null, null, null, null, noTools)
        }
        assertTrue(shotError.message!!.contains("grim"))
        val inputError = assertFailsWith<IllegalStateException> {
            linuxInput(DisplaySession.WAYLAND, "click", 1, 2, null, null, null, noTools)
        }
        assertTrue(inputError.message!!.contains("ydotool"))
        assertFailsWith<IllegalStateException> {
            linuxScreenshot(DisplaySession.HEADLESS, dir, null, null, null, null, noTools)
        }
        // X11 走 Robot 路径（返回 null/false 表示上层处理）
        assertEquals(null, linuxScreenshot(DisplaySession.X11, dir, null, null, null, null, noTools))
        assertEquals(
            false,
            linuxInput(DisplaySession.X11, "click", 1, 2, null, null, null, noTools),
        )
    }
}
