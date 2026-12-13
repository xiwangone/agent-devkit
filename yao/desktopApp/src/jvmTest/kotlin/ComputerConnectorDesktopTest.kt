import approval.ApprovalDecision
import approval.ApprovalTier
import approval.approvalTier
import approval.decideApproval
import computer.COMPUTER_DISABLED_MESSAGE
import computer.createComputerTools
import computer.keyCodeOf
import computer.parseUiaTree
import computer.psQuote
import computer.uiaActionScript
import computer.uiaTreeScript
import connector.ConnectorDescriptor
import connector.ConnectorEndpoint
import connector.ConnectorStore
import connector.buildConnectorRequest
import connector.createConnectorTools
import connector.redactCredentialEcho
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import java.awt.event.KeyEvent
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ComputerConnectorDesktopTest {

    // ---- UIA 树解析 ----

    @Test
    fun parseUiaTreeNested() {
        val json = """
            {"name":"记事本","controlType":"Window","automationId":"",
             "rect":{"x":0,"y":0,"width":800,"height":600},"enabled":true,"patterns":[],
             "children":[
               {"name":"保存","controlType":"Button","automationId":"saveBtn",
                "rect":{"x":10,"y":20,"width":80,"height":30},"enabled":true,
                "patterns":["Invoke"],"children":[]},
               {"name":"","controlType":"Edit","automationId":"editor",
                "rect":{"x":0,"y":50,"width":800,"height":550},"enabled":false,
                "patterns":["Value"]}
             ]}
        """.trimIndent()
        val (tree, truncated) = parseUiaTree(json)
        assertFalse(truncated)
        assertEquals("记事本", tree.name)
        assertEquals(3, tree.count())
        assertEquals("saveBtn", tree.children[0].automationId)
        assertEquals(listOf("Invoke"), tree.children[0].patterns)
        assertFalse(tree.children[1].enabled)
        // 序列化回 JSON 带 rect/patterns
        val out = tree.toJson().toString()
        assertTrue(out.contains("\"automationId\":\"saveBtn\""))
    }

    @Test
    fun parseUiaTreeMissingFieldsDefault() {
        val (tree, _) = parseUiaTree("""{"name":"x"}""")
        assertEquals("", tree.controlType)
        assertEquals(0, tree.width)
        assertFalse(tree.enabled)
        assertTrue(tree.children.isEmpty())
    }

    // ---- PowerShell 桥脚本 ----

    @Test
    fun psQuoteEscapesSingleQuotes() {
        assertEquals("'a''b'", psQuote("a'b"))
        assertEquals("''", psQuote(""))
    }

    @Test
    fun uiaScriptsCarryEscapedParamsAndCaps() {
        val tree = uiaTreeScript("O'Brien", "notepad", maxDepth = 99)
        assertTrue(tree.contains("'O''Brien'"))
        assertTrue(tree.contains("UIAutomationClient"))
        // 深度封顶到 MAX_UIA_DEPTH
        assertTrue(tree.contains("-lt 12"))
        val action = uiaActionScript("", "notepad", "saveBtn", "", "", "invoke", "")
        assertTrue(action.contains("'saveBtn'"))
        assertTrue(action.contains("InvokePattern"))
        val setValue = uiaActionScript("", "", "", "名称", "Edit", "setValue", "a'b")
        assertTrue(setValue.contains("SetValue('a''b')"))
    }

    @Test
    fun keyCodes() {
        assertEquals(KeyEvent.VK_ENTER, keyCodeOf("enter"))
        assertEquals(KeyEvent.VK_C, keyCodeOf("c"))
        assertEquals(KeyEvent.VK_F5, keyCodeOf("F5"))
        assertEquals(KeyEvent.VK_CONTROL, keyCodeOf("ctrl"))
        assertEquals(null, keyCodeOf("bogus-key"))
    }

    // ---- 电脑控制开关门 ----

    @Test
    fun computerToolsRefuseWhenDisabled() = runBlocking {
        val dir = Files.createTempDirectory("yao-computer-test")
        val tools = createComputerTools(enabled = { false }, screenshotDir = dir)
            .associateBy { it.name }
        assertEquals(
            setOf(
                "computer_windows", "computer_uia_tree", "computer_uia_action",
                "computer_screenshot", "computer_input",
            ),
            tools.keys,
        )
        tools.values.forEach { tool ->
            assertTrue(tool.needsApproval(buildJsonObject {}), "${tool.name} 应声明审批")
            val out = tool.execute(buildJsonObject { put("action", "click") })
            val text = (out.single() as UIMessagePart.Text).text
            assertTrue(text.contains(COMPUTER_DISABLED_MESSAGE.take(10)), text)
        }
    }

    // ---- 审批分级 ----

    @Test
    fun approvalTiers() {
        assertEquals(ApprovalTier.SPECIAL_SINGLE, approvalTier("computer_input"))
        assertEquals(ApprovalTier.SPECIAL_SINGLE, approvalTier("connector_delete"))
        assertEquals(ApprovalTier.SPECIAL_SINGLE, approvalTier("vault_delete"))
        assertEquals(ApprovalTier.SESSION, approvalTier("computer_uia_action"))
        assertEquals(ApprovalTier.SESSION, approvalTier("connector_call"))
        assertEquals(ApprovalTier.SESSION, approvalTier("terminal_exec"))
    }

    @Test
    fun approvalDecisions() {
        // 未声明审批直接放行
        assertEquals(
            ApprovalDecision.AUTO_ALLOW,
            decideApproval("connector_list", declaredApproval = false, sessionAllowed = false, yoloMode = false),
        )
        // 会话级：没允许就弹，会话允许/YOLO 放行
        assertEquals(
            ApprovalDecision.PROMPT,
            decideApproval("computer_uia_action", true, sessionAllowed = false, yoloMode = false),
        )
        assertEquals(
            ApprovalDecision.AUTO_ALLOW,
            decideApproval("computer_uia_action", true, sessionAllowed = true, yoloMode = false),
        )
        assertEquals(
            ApprovalDecision.AUTO_ALLOW,
            decideApproval("computer_uia_action", true, sessionAllowed = false, yoloMode = true),
        )
        // 特殊单次：会话允许与 YOLO 都不覆盖
        assertEquals(
            ApprovalDecision.PROMPT,
            decideApproval("computer_input", true, sessionAllowed = true, yoloMode = true),
        )
        assertEquals(
            ApprovalDecision.PROMPT,
            decideApproval("connector_delete", true, sessionAllowed = true, yoloMode = true),
        )
    }

    // ---- 自定义连接器 ----

    private fun sampleDescriptor() = ConnectorDescriptor(
        name = "demo-api",
        baseUrl = "https://api.example.com/v1/",
        authType = "bearer",
        credentialRef = "\$\$DEMO_KEY",
        description = "示例",
        endpoints = listOf(
            ConnectorEndpoint("getUser", "get", "/users/{id}", "查用户"),
            ConnectorEndpoint("createUser", "POST", "/users", "建用户"),
        ),
    )

    @Test
    fun connectorDescriptorValidation() {
        val valid = sampleDescriptor().validated()
        assertEquals("https://api.example.com/v1", valid.baseUrl)
        assertEquals("GET", valid.endpoints[0].method)
        // 明文密钥引用拒绝
        assertFailsWith<IllegalArgumentException> {
            sampleDescriptor().copy(credentialRef = "sk-plaintext").validated()
        }
        // http 非本地拒绝
        assertFailsWith<IllegalArgumentException> {
            sampleDescriptor().copy(baseUrl = "http://api.example.com").validated()
        }
        // 本地 http 放行
        sampleDescriptor().copy(baseUrl = "http://localhost:8080").validated()
        // 坏名字拒绝
        assertFailsWith<IllegalArgumentException> {
            sampleDescriptor().copy(name = "Bad Name").validated()
        }
    }

    @Test
    fun connectorStoreRoundTripNoPlaintext() {
        val dir = Files.createTempDirectory("yao-connector-test")
        val file = dir.resolve("connectors.json")
        val store = ConnectorStore(file)
        store.upsert(sampleDescriptor())
        val loaded = store.get("demo-api")
        assertEquals("https://api.example.com/v1", loaded?.baseUrl)
        val onDisk = Files.readString(file)
        assertTrue(onDisk.contains("\$\$DEMO_KEY"))
        assertFalse(onDisk.contains("Bearer"))
        assertTrue(store.delete("demo-api"))
        assertFalse(store.delete("demo-api"))
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun buildConnectorRequestBearerAndPathParams() {
        val descriptor = sampleDescriptor().validated()
        val built = buildConnectorRequest(
            descriptor = descriptor,
            endpoint = descriptor.endpoints[0],
            pathParams = mapOf("id" to "a/b c"),
            query = mapOf("verbose" to "true"),
            credentialValue = "secret-value",
        )
        assertEquals("GET", built.method)
        assertEquals(
            "https://api.example.com/v1/users/a%2Fb%20c?verbose=true",
            built.url,
        )
        assertEquals("Bearer secret-value", built.headers["Authorization"])
        // 缺路径参数显式报错
        assertFailsWith<IllegalArgumentException> {
            buildConnectorRequest(descriptor, descriptor.endpoints[0], credentialValue = "x")
        }
        // 缺凭证显式报错
        assertFailsWith<IllegalArgumentException> {
            buildConnectorRequest(
                descriptor, descriptor.endpoints[0],
                pathParams = mapOf("id" to "1"), credentialValue = null,
            )
        }
    }

    @Test
    fun buildConnectorRequestHeaderAndQueryAuth() {
        val headerDesc = sampleDescriptor().copy(
            authType = "header", authName = "X-Api-Key",
        ).validated()
        val builtHeader = buildConnectorRequest(
            headerDesc, headerDesc.endpoints[1],
            body = """{"name":"n"}""", credentialValue = "k1",
        )
        assertEquals("k1", builtHeader.headers["X-Api-Key"])
        assertEquals("""{"name":"n"}""", builtHeader.body)

        val queryDesc = sampleDescriptor().copy(
            authType = "query", authName = "api_key",
        ).validated()
        val builtQuery = buildConnectorRequest(
            queryDesc, queryDesc.endpoints[0],
            pathParams = mapOf("id" to "7"), credentialValue = "k2",
        )
        assertTrue(builtQuery.url.endsWith("/users/7?api_key=k2"))
        assertTrue(builtQuery.headers.isEmpty())

        val noneDesc = sampleDescriptor().copy(
            authType = "none", credentialRef = "",
        ).validated()
        val builtNone = buildConnectorRequest(
            noneDesc, noneDesc.endpoints[0], pathParams = mapOf("id" to "7"),
        )
        assertTrue(builtNone.headers.isEmpty())
    }

    @Test
    fun redactCredentialEchoMasksValue() {
        assertEquals("token=*** ok", redactCredentialEcho("token=abc123 ok", "abc123"))
        assertEquals("plain", redactCredentialEcho("plain", null))
        assertEquals("plain", redactCredentialEcho("plain", ""))
    }

    @Test
    fun connectorToolsRejectPlaintextAndList() = runBlocking {
        val dir = Files.createTempDirectory("yao-connector-tools")
        val store = ConnectorStore(dir.resolve("connectors.json"))
        val tools = createConnectorTools(store) { _, _ -> null }.associateBy { it.name }
        assertEquals(
            setOf("connector_list", "connector_create", "connector_delete", "connector_call"),
            tools.keys,
        )
        assertFalse(tools.getValue("connector_list").needsApproval(buildJsonObject {}))
        assertTrue(tools.getValue("connector_create").needsApproval(buildJsonObject {}))
        assertTrue(tools.getValue("connector_delete").needsApproval(buildJsonObject {}))
        assertTrue(tools.getValue("connector_call").needsApproval(buildJsonObject {}))

        // 明文 apiKey 字段拒绝且不落盘
        val rejected = tools.getValue("connector_create").execute(buildJsonObject {
            put("name", "demo-api")
            put("baseUrl", "https://api.example.com")
            put("apiKey", "sk-plaintext")
        })
        val rejectedText = (rejected.single() as UIMessagePart.Text).text
        assertTrue(rejectedText.contains("不接受明文密钥"), rejectedText)
        assertTrue(store.load().isEmpty())

        // 正常创建（只存引用）后可列出
        val created = tools.getValue("connector_create").execute(buildJsonObject {
            put("name", "demo-api")
            put("baseUrl", "https://api.example.com/v1")
            put("credentialRef", "\$\$DEMO_KEY")
        })
        val createdText = (created.single() as UIMessagePart.Text).text
        assertTrue(createdText.contains("demo-api"), createdText)
        val listed = tools.getValue("connector_list").execute(buildJsonObject {})
        val listedText = (listed.single() as UIMessagePart.Text).text
        assertTrue(listedText.contains("\$\$DEMO_KEY"), listedText)
        assertFalse(listedText.contains("sk-"))
    }
}
