import computer.appleScriptQuote
import computer.isAccessibilityPermissionError
import computer.macActionScript
import computer.macScreenshot
import computer.macTreeScript
import computer.macWindowsScript
import computer.runOsascriptBridge
import localtools.detectShellWithEnv
import platform.CommandResult
import platform.HostOs
import platform.applyLaunchAtStartup
import platform.globalHotkeySupportText
import platform.hostOs
import platform.macLaunchAgentFile
import platform.macLaunchAgentPlist
import platform.normalizeHotkey
import platform.parseHotkey
import platform.registerGlobalHotkeys
import platform.windowsModifierFlags
import platform.windowsVirtualKey
import ui.PROVIDER_BRANDS
import ui.resolveProviderIcon
import vault.KeychainCipher
import vault.LocalKeyCipher
import vault.SecurityRunner
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MacIconsHotkeyDesktopTest {

    @Test
    fun macPlatformAndShell() {
        assertEquals(HostOs.MACOS, hostOs("Mac OS X"))
        assertEquals(HostOs.MACOS, hostOs("Darwin"))
        // macOS 默认 zsh 优先于 bash；$SHELL 仍最高
        assertEquals(
            listOf("zsh", "-lc"),
            detectShellWithEnv("Mac OS X", null) { true },
        )
        assertEquals(
            listOf("fish", "-c"),
            detectShellWithEnv("Mac OS X", "/opt/homebrew/bin/fish") { true },
        )
        assertEquals(
            listOf("bash", "-lc"),
            detectShellWithEnv("Mac OS X", null) { it == "bash" || it == "sh" },
        )
        // Linux 口径不变
        assertEquals(
            listOf("bash", "-lc"),
            detectShellWithEnv("Linux", null) { true },
        )
    }

    @Test
    fun keychainMasterKeyRoundTripAndFallback() {
        val dir = Files.createTempDirectory("yao-kc")
        var stored: String? = null
        val runner = SecurityRunner { script ->
            when {
                script.startsWith("find-generic-password") ->
                    if (stored == null) {
                        CommandResult(44, "", "could not be found")
                    } else {
                        CommandResult(0, stored + "\n", "")
                    }
                script.startsWith("add-generic-password") -> {
                    stored = script.substringAfter(" -w ").trim()
                    CommandResult(0, "", "")
                }
                else -> CommandResult(1, "", "unknown")
            }
        }
        val cipher = KeychainCipher.createOrFallback(dir, runner) { }
        val encrypted = cipher.encrypt("s3cret-value")
        assertTrue(encrypted.startsWith("kc:"))
        assertFalse(encrypted.contains("s3cret"))
        assertEquals("s3cret-value", cipher.decrypt(encrypted))
        // 主密钥只走 stdin 脚本，不进 argv 口径由命令构造保证
        assertTrue(KeychainCipher.findCommand().contains("find-generic-password"))
        assertTrue(
            KeychainCipher.storeCommand("QUJD")
                .contains("add-generic-password -a yao -s vault-master -U -w QUJD"),
        )
        // 旧本地密文双读
        val legacy = LocalKeyCipher(dir)
        assertEquals("old", cipher.decrypt(legacy.encrypt("old")))
        // kc: 密文在本地实现下显式拒绝
        assertFailsWith<IllegalArgumentException> { legacy.decrypt(encrypted) }

        // 钥匙串不可用（锁定等）显式提示并回退本地
        val dir2 = Files.createTempDirectory("yao-kc2")
        var warned = ""
        val fallback = KeychainCipher.createOrFallback(
            dir2,
            SecurityRunner { CommandResult(36, "", "User interaction is not allowed") },
        ) { warned = it }
        assertTrue(warned.contains("Keychain 不可用"))
        assertEquals("x", fallback.decrypt(fallback.encrypt("x")))

        // 损坏主密钥不覆盖
        val dir3 = Files.createTempDirectory("yao-kc3")
        val corrupt = SecurityRunner {
            CommandResult(0, Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)), "")
        }
        var warned3 = ""
        KeychainCipher.createOrFallback(dir3, corrupt) { warned3 = it }
        assertTrue(warned3.contains("损坏"))
    }

    @Test
    fun macComputerScriptsAndPermissionHint() {
        assertTrue(macWindowsScript().contains("System Events"))
        assertTrue(macTreeScript("标题\"x", "Safari", 99).contains("nodeJson"))
        assertTrue(macTreeScript("t", "p", 99).contains("< 12"))
        val action = macActionScript("t", "p", "确定", "AXButton", "invoke", "")
        assertTrue(action.contains("AXPress"))
        assertEquals("\"a\\\"b\\\\c\"", appleScriptQuote("a\"b\\c"))
        assertTrue(isAccessibilityPermissionError("osascript is not allowed assistive access"))
        assertTrue(isAccessibilityPermissionError("error -1743"))
        assertFalse(isAccessibilityPermissionError("window not found"))

        // osascript 缺失显式报错
        assertFailsWith<IllegalStateException> {
            runOsascriptBridge("return 1", lookup = { null })
        }
        // 权限缺失带指引
        val error = assertFailsWith<IllegalStateException> {
            runOsascriptBridge(
                "x",
                lookup = { "/usr/bin/osascript" },
                runner = { _, _ ->
                    CommandResult(1, "", "not allowed assistive access")
                },
            )
        }
        assertTrue(error.message!!.contains("辅助功能"))

        // screencapture 区域参数与失败指引
        val dir = Files.createTempDirectory("yao-shot")
        var argvSeen: List<String> = emptyList()
        val file = macScreenshot(
            dir, 10, 20, 300, 200,
            lookup = { "/usr/sbin/screencapture" },
            runner = { argv ->
                argvSeen = argv
                Files.write(Path.of(argv.last()), byteArrayOf(1))
                CommandResult(0, "", "")
            },
        )
        assertTrue(Files.isRegularFile(file))
        assertTrue(argvSeen.containsAll(listOf("-x", "-R", "10,20,300,200")))
        assertFailsWith<IllegalStateException> {
            macScreenshot(dir, null, null, null, null, lookup = { null })
        }
    }

    @Test
    fun launchAgentPlistAndApply() {
        val plist = macLaunchAgentPlist(listOf("/Applications/Yao.app/Contents/MacOS/Yao", "a&b"))
        assertTrue(plist.contains("<string>com.yao.desktop</string>"))
        assertTrue(plist.contains("a&amp;b"))
        assertTrue(plist.contains("<key>RunAtLoad</key>"))

        val home = Files.createTempDirectory("yao-home")
        val commands = mutableListOf<List<String>>()
        val note = applyLaunchAtStartup(
            enabled = true,
            os = HostOs.MACOS,
            launchCommand = listOf("/Applications/Yao.app/Contents/MacOS/Yao"),
            home = home,
            runner = { argv -> commands.add(argv); CommandResult(0, "", "") },
        )
        assertTrue(note.contains("LaunchAgent"))
        assertTrue(Files.isRegularFile(macLaunchAgentFile(home)))
        assertEquals("launchctl", commands.first().first())

        applyLaunchAtStartup(
            enabled = false,
            os = HostOs.MACOS,
            home = home,
            runner = { CommandResult(0, "", "") },
        )
        assertFalse(Files.exists(macLaunchAgentFile(home)))
    }

    @Test
    fun providerIconsExpanded() {
        assertTrue(PROVIDER_BRANDS.size >= 40)
        assertEquals(PROVIDER_BRANDS.size, PROVIDER_BRANDS.map { it.key }.distinct().size)
        // 名称匹配扩集
        assertEquals("mistral", resolveProviderIcon("Mistral Large").brand?.key)
        assertEquals("groq", resolveProviderIcon("Groq").brand?.key)
        assertEquals("stepfun", resolveProviderIcon("阶跃星辰").brand?.key)
        assertEquals("spark", resolveProviderIcon("讯飞星火").brand?.key)
        // Azure OpenAI 优先于 OpenAI、Bedrock 优先于 Claude
        assertEquals("azure", resolveProviderIcon("Azure OpenAI").brand?.key)
        assertEquals("bedrock", resolveProviderIcon("Bedrock Claude").brand?.key)
        // 端点兜底扩集
        assertEquals(
            "perplexity",
            resolveProviderIcon("自定义", "https://api.perplexity.ai").brand?.key,
        )
        assertEquals(
            "cerebras",
            resolveProviderIcon("自定义", "https://api.cerebras.ai/v1").brand?.key,
        )
        // 覆盖表仍最高
        assertEquals(
            "override",
            resolveProviderIcon("Mistral", overrides = mapOf("Mistral" to "groq")).source,
        )
        assertEquals(
            "groq",
            resolveProviderIcon("Mistral", overrides = mapOf("Mistral" to "groq")).brand?.key,
        )
    }

    @Test
    fun hotkeyParseValidateAndSupport() {
        assertEquals("ctrl+alt+y", parseHotkey("Alt+Ctrl+Y").normalized())
        assertEquals("meta+shift+space", parseHotkey("cmd+shift+space").normalized())
        assertEquals("ctrl+alt+space", normalizeHotkey(" ctrl + alt + space "))
        assertEquals("", normalizeHotkey("  "))
        assertFailsWith<IllegalArgumentException> { parseHotkey("y") }
        assertFailsWith<IllegalArgumentException> { parseHotkey("ctrl+alt") }
        assertFailsWith<IllegalArgumentException> { parseHotkey("ctrl+ctrl+y") }
        assertFailsWith<IllegalArgumentException> { parseHotkey("ctrl+y+z") }
        assertFailsWith<IllegalArgumentException> { parseHotkey("ctrl+alt+delete") }
        assertFailsWith<IllegalArgumentException> { parseHotkey("ctrl+banana") }

        assertEquals(0x59, windowsVirtualKey("y"))
        assertEquals(0x20, windowsVirtualKey("space"))
        assertEquals(0x70, windowsVirtualKey("f1"))
        assertEquals(null, windowsVirtualKey("banana"))
        val flags = windowsModifierFlags(setOf("ctrl", "alt"))
        assertTrue(flags and 0x0002 != 0 && flags and 0x0001 != 0 && flags and 0x4000 != 0)

        // 非 Windows 注册显式报错不静默
        val error = assertFailsWith<IllegalStateException> {
            registerGlobalHotkeys(mapOf("ctrl+alt+y" to {}), os = HostOs.MACOS)
        }
        assertTrue(error.message!!.contains("不支持"))
        assertTrue(globalHotkeySupportText(HostOs.LINUX).contains("不会生效"))
        // 相同热键拒绝
        assertFailsWith<IllegalArgumentException> {
            registerGlobalHotkeys(
                mapOf("ctrl+alt+y" to {}, "alt+ctrl+y" to {}),
                os = HostOs.WINDOWS,
            )
        }

        // 设置校验：规范化 + 相同热键拒绝
        val settings = YaoSettings(
            globalHotkeyEnabled = true,
            wakeHotkey = "Alt+Ctrl+Y",
            quickAskHotkey = "ctrl+alt+space",
        ).validated()
        assertEquals("ctrl+alt+y", settings.wakeHotkey)
        assertFailsWith<IllegalArgumentException> {
            YaoSettings(
                globalHotkeyEnabled = true,
                wakeHotkey = "ctrl+alt+y",
                quickAskHotkey = "alt+ctrl+y",
            ).validated()
        }
        assertFailsWith<IllegalArgumentException> {
            YaoSettings(wakeHotkey = "banana").validated()
        }
    }
}
