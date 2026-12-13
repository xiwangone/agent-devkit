import browser.BrowserHistory
import browser.normalizeBrowserUrl
import browser.parseCdpTabs
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import localtools.TerminalConfig
import localtools.parseTerminalEnv
import localtools.resolveTerminal
import localtools.splitTerminalArgs
import localtools.validateTerminalConfig
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import usage.contextRatio
import usage.sessionUsage
import usage.shareImagePng
import usage.shareMarkdown
import usage.sharePlainText
import usage.usageByDay
import usage.usageByModel
import workspace.SidebarTab
import workspace.diffStats
import workspace.listWorkspaceFiles
import workspace.loadGitDiff
import workspace.parseGitStatus
import workspace.sessionOperations
import workspace.sidebarShouldAutoCollapse
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceBrowserUsageDesktopTest {

    private fun message(
        role: MessageRole,
        text: String,
        usage: TokenUsage? = null,
        day: Int = 14,
        model: String = "gpt-test",
    ) = UIMessage(
        role = role,
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = LocalDateTime(2026, 12, day, 10, 0),
        usage = usage,
        lastUsage = usage,
        modelSnapshot = ModelSnapshot(model, model),
    )

    @Test
    fun gitStatusAndDiffParse() {
        val changes = parseGitStatus(
            " M src/A.kt\n?? new.txt\nR  old.kt -> src/New.kt\nA  \"spaced name.txt\"\n",
        )
        assertEquals(4, changes.size)
        assertEquals("M", changes[0].status)
        assertEquals("src/New.kt", changes[2].path)
        assertEquals("spaced name.txt", changes[3].path)
        val stats = diffStats(
            "diff --git a/A.kt b/A.kt\n--- a/A.kt\n+++ b/A.kt\n-old\n+new\n+more\n",
        )
        assertEquals(1, stats.files)
        assertEquals(2, stats.added)
        assertEquals(1, stats.removed)
    }

    @Test
    fun workspaceFilesAndNonRepoDiff() {
        val root = Files.createTempDirectory("yao-ws")
        Files.createDirectories(root.resolve("src"))
        Files.writeString(root.resolve("src/A.kt"), "fun a() {}")
        Files.writeString(root.resolve("README.md"), "hi")
        Files.createDirectories(root.resolve(".git"))
        Files.writeString(root.resolve(".git/config"), "x")
        val entries = listWorkspaceFiles(root)
        assertTrue(entries.any { it.relativePath == "src/A.kt" })
        assertTrue(entries.none { it.relativePath.startsWith(".git") })
        val diff = loadGitDiff(root)
        assertFalse(diff.isRepo)
        assertTrue(diff.message.contains("不是 git 仓库"))
    }

    @Test
    fun sidebarStateAndOperations() {
        assertEquals(SidebarTab.DIFF, SidebarTab.fromKey("diff"))
        assertEquals(SidebarTab.FILES, SidebarTab.fromKey("bogus"))
        assertTrue(sidebarShouldAutoCollapse(900))
        assertFalse(sidebarShouldAutoCollapse(1280))
        assertFalse(sidebarShouldAutoCollapse(0))
        val session = ChatSession(
            messages = listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(
                            toolCallId = "1",
                            toolName = "terminal_exec",
                            input = """{"command":"ls"}""",
                            output = listOf(UIMessagePart.Text("ok")),
                        ),
                    ),
                ),
            ),
        )
        val ops = sessionOperations(session)
        assertEquals(1, ops.size)
        assertEquals("terminal_exec", ops[0].toolName)
        assertTrue(ops[0].executed)
    }

    @Test
    fun usageTotalsByDayAndModel() {
        val model = Model(
            modelId = "gpt-test",
            contextLength = 100_000,
            pricePromptPerToken = 0.000001,
            priceCompletionPerToken = 0.000002,
        )
        val session = ChatSession(
            messages = listOf(
                message(
                    MessageRole.ASSISTANT, "a",
                    TokenUsage(promptTokens = 1000, completionTokens = 500, cachedTokens = 100),
                    day = 13,
                ),
                message(
                    MessageRole.ASSISTANT, "b",
                    TokenUsage(promptTokens = 2000, completionTokens = 1000, cost = 0.01),
                    day = 14,
                ),
            ),
        )
        val totals = sessionUsage(session, model)
        assertEquals(3000, totals.promptTokens)
        assertEquals(1500, totals.completionTokens)
        assertEquals(4500, totals.totalTokens)
        assertEquals(0.01, totals.reportedCostUsd)
        assertTrue(totals.estimatedCostUsd != null && totals.estimatedCostUsd!! > 0)
        assertEquals(2, usageByDay(listOf(session)).size)
        assertEquals("gpt-test", usageByModel(listOf(session)).first().key)
        val ratio = contextRatio(session, model)
        assertTrue(ratio != null && ratio > 0f && ratio < 0.1f)
        assertNull(contextRatio(session, Model(modelId = "x")))
    }

    @Test
    fun shareExportsMaskSecrets() {
        val secret = "sk-" + "a".repeat(32)
        val session = ChatSession(
            title = "分享测试",
            messages = listOf(
                message(MessageRole.USER, "key is $secret and {\"password\":\"hunter2secret\"}"),
                message(MessageRole.ASSISTANT, "好的"),
            ),
        )
        val markdown = shareMarkdown(session)
        val plain = sharePlainText(session)
        assertFalse(markdown.contains(secret))
        assertFalse(markdown.contains("hunter2secret"))
        assertFalse(plain.contains(secret))
        assertFalse(plain.contains("hunter2secret"))
        val out = Files.createTempDirectory("yao-share").resolve("share.png").toFile()
        shareImagePng(session, out)
        assertTrue(out.isFile && out.length() > 0)
        val header = out.readBytes().take(4)
        assertEquals(listOf(0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte()), header)
    }

    @Test
    fun terminalConfigValidationAndFallback() {
        assertEquals(mapOf("A" to "1", "B" to "x y"), parseTerminalEnv("A=1\n# c\nB=x y"))
        assertFailsWith<IllegalArgumentException> { parseTerminalEnv("NOEQUALS") }
        assertEquals(listOf("-NoLogo", "-Command", "a b"), splitTerminalArgs("-NoLogo -Command \"a b\""))
        assertFailsWith<IllegalArgumentException> { splitTerminalArgs("\"open") }
        validateTerminalConfig(TerminalConfig(shell = "wsl", wslDistro = "Ubuntu-24.04"))
        assertFailsWith<IllegalArgumentException> {
            validateTerminalConfig(TerminalConfig(envText = "BAD LINE"))
        }
        val root = Files.createTempDirectory("yao-term")
        // 所选 shell 探测不到：回退自动探测并带提示
        val fallback = resolveTerminal(
            TerminalConfig(shell = "pwsh", cwd = "no-such-dir"),
            root, "Windows 11", pathLookup = { it == "powershell" },
        )
        assertEquals("powershell", fallback.argv.first())
        assertTrue(fallback.warning!!.contains("回退"))
        assertEquals(root, fallback.cwd)
        // 选中且探测到：参数插入命令开关之前，env 凭证引用解析
        val resolved = resolveTerminal(
            TerminalConfig(
                shell = "bash", args = "--noprofile",
                envText = "TOKEN=\$\$MY_KEY\nPLAIN=1",
            ),
            root, "Linux", pathLookup = { true },
            envResolver = { name -> if (name == "MY_KEY") "resolved" else null },
        )
        assertEquals(listOf("bash", "--noprofile", "-lc"), resolved.argv)
        assertEquals("resolved", resolved.env["TOKEN"])
        assertNull(resolved.warning)
        // 凭证解析不到显式报错
        assertFailsWith<IllegalArgumentException> {
            resolveTerminal(
                TerminalConfig(shell = "bash", envText = "TOKEN=\$\$MISSING"),
                root, "Linux", pathLookup = { true }, envResolver = { null },
            )
        }
    }

    @Test
    fun browserUrlHistoryAndCdpParse() {
        assertEquals("https://example.com", normalizeBrowserUrl("example.com"))
        assertEquals("http://localhost:8080/x", normalizeBrowserUrl("localhost:8080/x"))
        assertNull(normalizeBrowserUrl("file:///etc/passwd"))
        assertNull(normalizeBrowserUrl("  "))
        val history = BrowserHistory("https://a.example")
        history.navigate("https://b.example")
        history.navigate("https://c.example")
        assertEquals("https://b.example", history.back())
        assertTrue(history.canForward)
        history.navigate("https://d.example")
        assertFalse(history.canForward)
        assertEquals("https://d.example", history.current)
        val tabs = parseCdpTabs(
            """[
              {"id":"1","type":"page","title":"T","url":"https://x","webSocketDebuggerUrl":"ws://127.0.0.1:9222/devtools/page/1"},
              {"id":"2","type":"worker","title":"W","url":"","webSocketDebuggerUrl":"ws://x"}
            ]""",
        )
        assertEquals(1, tabs.size)
        assertEquals("T", tabs[0].title)
        assertTrue(parseCdpTabs("not json").isEmpty())
    }

    @Test
    fun cdpToolsDisabledByDefault() = runBlocking {
        val tools = browser.createBrowserTools(enabled = { false }, port = { 9222 })
        // CDP 三工具 + 内嵌浏览器三工具（browser_open/text/tabs）。
        assertEquals(6, tools.size)
        val out = tools.first().execute(
            kotlinx.serialization.json.JsonObject(emptyMap()),
        )
        val text = (out.first() as UIMessagePart.Text).text
        assertTrue(text.contains("CDP 桥未开启"))
    }

    @Test
    fun settingsRoundTripNewFields() {
        val settings = YaoSettings(
            workspaceSidebarTab = "diff",
            browserOpenMode = "external",
            cdpEnabled = true,
            cdpPort = 9333,
            terminalShell = "wsl",
            terminalWslDistro = "Ubuntu",
        ).validated()
        assertEquals("diff", settings.workspaceSidebarTab)
        assertEquals("external", settings.browserOpenMode)
        assertEquals(9333, settings.cdpPort)
        val bogus = YaoSettings(workspaceSidebarTab = "nope", browserOpenMode = "nope").validated()
        assertEquals("files", bogus.workspaceSidebarTab)
        assertEquals("embedded", bogus.browserOpenMode)
    }
}
