package computer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Toolkit
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/**
 * Windows 电脑控制三层（默认关，设置里显式开启）：
 * 1. UIA 结构化层：经 PowerShell 桥调用系统自带 UIAutomationClient
 *    （.NET Framework 程序集，无第三方依赖），读控件树、Invoke/填值
 *    后台操作不抢焦点。选 PowerShell 桥而非 JNA 直调 COM：
 *    COM vtable 手工映射脆弱且难测，桥脚本可纯文本生成与单测，
 *    代价是每次调用起一个 powershell 进程（百毫秒级，可接受）。
 * 2. 视觉兜底层：AWT Robot 截图（图片回给模型）+ 坐标点击/键鼠模拟，
 *    抢桌面，归特殊单次审批。
 * 3. 终端 CLI 桥：不内置第三方二进制，模型可经 terminal_exec 调
 *    PowerShell UIAutomation / AutoHotkey / nircmd（姿势见交付说明）。
 * 审批：UIA 与截图走会话级，computer_input 特殊单次（见 approval 包）。
 */

const val COMPUTER_DISABLED_MESSAGE =
    "电脑控制未开启：请在设置中显式开启「电脑控制」后再试（默认关，开启即允许助手操作本机桌面）"

const val MAX_UIA_NODES = 500
const val MAX_UIA_DEPTH = 12

/** UIA 控件节点（桥脚本 JSON 的解析结果）。 */
data class UiaNode(
    val name: String,
    val controlType: String,
    val automationId: String,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val enabled: Boolean,
    val patterns: List<String>,
    val children: List<UiaNode> = emptyList(),
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("controlType", controlType)
        if (automationId.isNotEmpty()) put("automationId", automationId)
        put("rect", buildJsonObject {
            put("x", x); put("y", y); put("width", width); put("height", height)
        })
        put("enabled", enabled)
        if (patterns.isNotEmpty()) {
            put("patterns", buildJsonArray { patterns.forEach { add(JsonPrimitive(it)) } })
        }
        if (children.isNotEmpty()) {
            put("children", buildJsonArray { children.forEach { add(it.toJson()) } })
        }
    }

    fun count(): Int = 1 + children.sumOf { it.count() }
}

/** 解析桥脚本输出的控件树 JSON；字段缺失给默认值，节点数超上限截断并标记。 */
fun parseUiaTree(jsonText: String): Pair<UiaNode, Boolean> {
    val root = Json.parseToJsonElement(jsonText.trim()).jsonObject
    var remaining = MAX_UIA_NODES
    var truncated = false
    fun parse(obj: JsonObject): UiaNode {
        remaining--
        val rect = (obj["rect"] as? JsonObject) ?: JsonObject(emptyMap())
        val kids = mutableListOf<UiaNode>()
        ((obj["children"] as? JsonArray) ?: JsonArray(emptyList())).forEach { child ->
            if (remaining <= 0) {
                truncated = true
                return@forEach
            }
            (child as? JsonObject)?.let { kids += parse(it) }
        }
        return UiaNode(
            name = obj.str("name").orEmpty(),
            controlType = obj.str("controlType").orEmpty(),
            automationId = obj.str("automationId").orEmpty(),
            x = rect.int("x") ?: 0,
            y = rect.int("y") ?: 0,
            width = rect.int("width") ?: 0,
            height = rect.int("height") ?: 0,
            enabled = (obj["enabled"] as? JsonPrimitive)?.contentOrNull == "true",
            patterns = ((obj["patterns"] as? JsonArray) ?: JsonArray(emptyList()))
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            children = kids,
        )
    }
    return parse(root) to truncated
}

/** PowerShell 单引号字符串转义。 */
fun psQuote(value: String): String = "'" + value.replace("'", "''") + "'"

private val UIA_PREAMBLE = """
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
${'$'}root = [System.Windows.Automation.AutomationElement]::RootElement
function Find-Window([string]${'$'}title, [string]${'$'}process) {
  ${'$'}cond = New-Object System.Windows.Automation.PropertyCondition(
    [System.Windows.Automation.AutomationElement]::ControlTypeProperty,
    [System.Windows.Automation.ControlType]::Window)
  ${'$'}wins = ${'$'}root.FindAll([System.Windows.Automation.TreeScope]::Children, ${'$'}cond)
  foreach (${'$'}w in ${'$'}wins) {
    if (${'$'}title -and ${'$'}w.Current.Name -notlike "*${'$'}title*") { continue }
    if (${'$'}process) {
      ${'$'}p = Get-Process -Id ${'$'}w.Current.ProcessId -ErrorAction SilentlyContinue
      if (-not ${'$'}p -or ${'$'}p.ProcessName -notlike "*${'$'}process*") { continue }
    }
    return ${'$'}w
  }
  return ${'$'}null
}
""".trimIndent()

/** 窗口枚举脚本：输出 JSON 数组（标题/进程/矩形）。 */
fun windowsScript(): String = UIA_PREAMBLE + "\n" + """
${'$'}cond = New-Object System.Windows.Automation.PropertyCondition(
  [System.Windows.Automation.AutomationElement]::ControlTypeProperty,
  [System.Windows.Automation.ControlType]::Window)
${'$'}wins = ${'$'}root.FindAll([System.Windows.Automation.TreeScope]::Children, ${'$'}cond)
${'$'}out = @()
foreach (${'$'}w in ${'$'}wins) {
  ${'$'}p = Get-Process -Id ${'$'}w.Current.ProcessId -ErrorAction SilentlyContinue
  ${'$'}r = ${'$'}w.Current.BoundingRectangle
  ${'$'}out += [ordered]@{
    title = ${'$'}w.Current.Name
    process = if (${'$'}p) { ${'$'}p.ProcessName } else { '' }
    pid = ${'$'}w.Current.ProcessId
    rect = [ordered]@{ x = [int]${'$'}r.X; y = [int]${'$'}r.Y; width = [int]${'$'}r.Width; height = [int]${'$'}r.Height }
  }
}
ConvertTo-Json -InputObject @(${'$'}out) -Depth 4 -Compress
""".trimIndent()

/** 控件树脚本：按标题/进程找窗口，递归输出控件树 JSON（深度与节点数封顶）。 */
fun uiaTreeScript(title: String, process: String, maxDepth: Int): String {
    val depth = maxDepth.coerceIn(1, MAX_UIA_DEPTH)
    return UIA_PREAMBLE + "\n" + """
${'$'}win = Find-Window ${psQuote(title)} ${psQuote(process)}
if (-not ${'$'}win) { Write-Error 'window not found'; exit 3 }
${'$'}script:count = 0
function Node-Json(${'$'}el, [int]${'$'}depth) {
  ${'$'}script:count++
  ${'$'}r = ${'$'}el.Current.BoundingRectangle
  ${'$'}pats = @()
  foreach (${'$'}pair in @(
    @('Invoke', [System.Windows.Automation.InvokePattern]::Pattern),
    @('Value', [System.Windows.Automation.ValuePattern]::Pattern),
    @('Toggle', [System.Windows.Automation.TogglePattern]::Pattern),
    @('SelectionItem', [System.Windows.Automation.SelectionItemPattern]::Pattern),
    @('ExpandCollapse', [System.Windows.Automation.ExpandCollapsePattern]::Pattern))) {
    ${'$'}obj = ${'$'}null
    if (${'$'}el.TryGetCurrentPattern(${'$'}pair[1], [ref]${'$'}obj)) { ${'$'}pats += ${'$'}pair[0] }
  }
  ${'$'}node = [ordered]@{
    name = ${'$'}el.Current.Name
    controlType = ${'$'}el.Current.ControlType.ProgrammaticName -replace '^ControlType\.', ''
    automationId = ${'$'}el.Current.AutomationId
    rect = [ordered]@{ x = [int]${'$'}r.X; y = [int]${'$'}r.Y; width = [int]${'$'}r.Width; height = [int]${'$'}r.Height }
    enabled = [bool]${'$'}el.Current.IsEnabled
    patterns = @(${'$'}pats)
    children = @()
  }
  if (${'$'}depth -lt $depth -and ${'$'}script:count -lt $MAX_UIA_NODES) {
    ${'$'}kids = ${'$'}el.FindAll([System.Windows.Automation.TreeScope]::Children,
      [System.Windows.Automation.Condition]::TrueCondition)
    foreach (${'$'}k in ${'$'}kids) {
      if (${'$'}script:count -ge $MAX_UIA_NODES) { break }
      ${'$'}node.children += Node-Json ${'$'}k (${'$'}depth + 1)
    }
  }
  return ${'$'}node
}
ConvertTo-Json -InputObject (Node-Json ${'$'}win 0) -Depth 32 -Compress
""".trimIndent()
}

/**
 * UIA 动作脚本：在窗口内按 automationId（优先）或 name+controlType 定位控件，
 * 执行 invoke / setValue / toggle / select / expand / collapse，后台操作不抢焦点。
 */
fun uiaActionScript(
    title: String,
    process: String,
    automationId: String,
    name: String,
    controlType: String,
    action: String,
    value: String,
): String = UIA_PREAMBLE + "\n" + """
${'$'}win = Find-Window ${psQuote(title)} ${psQuote(process)}
if (-not ${'$'}win) { Write-Error 'window not found'; exit 3 }
${'$'}target = ${'$'}null
if (${psQuote(automationId)}) {
  ${'$'}cond = New-Object System.Windows.Automation.PropertyCondition(
    [System.Windows.Automation.AutomationElement]::AutomationIdProperty, ${psQuote(automationId)})
  ${'$'}target = ${'$'}win.FindFirst([System.Windows.Automation.TreeScope]::Descendants, ${'$'}cond)
}
if (-not ${'$'}target -and ${psQuote(name)}) {
  ${'$'}all = ${'$'}win.FindAll([System.Windows.Automation.TreeScope]::Descendants,
    [System.Windows.Automation.Condition]::TrueCondition)
  foreach (${'$'}el in ${'$'}all) {
    if (${'$'}el.Current.Name -ne ${psQuote(name)}) { continue }
    if (${psQuote(controlType)} -and
        (${'$'}el.Current.ControlType.ProgrammaticName -replace '^ControlType\.', '') -ne ${psQuote(controlType)}) { continue }
    ${'$'}target = ${'$'}el; break
  }
}
if (-not ${'$'}target) { Write-Error 'control not found'; exit 4 }
${'$'}obj = ${'$'}null
switch (${psQuote(action)}) {
  'invoke' {
    if (-not ${'$'}target.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]${'$'}obj)) {
      Write-Error 'Invoke pattern not supported'; exit 5 }
    ${'$'}obj.Invoke()
  }
  'setValue' {
    if (-not ${'$'}target.TryGetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern, [ref]${'$'}obj)) {
      Write-Error 'Value pattern not supported'; exit 5 }
    if (${'$'}obj.Current.IsReadOnly) { Write-Error 'value is read-only'; exit 5 }
    ${'$'}obj.SetValue(${psQuote(value)})
  }
  'toggle' {
    if (-not ${'$'}target.TryGetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern, [ref]${'$'}obj)) {
      Write-Error 'Toggle pattern not supported'; exit 5 }
    ${'$'}obj.Toggle()
  }
  'select' {
    if (-not ${'$'}target.TryGetCurrentPattern([System.Windows.Automation.SelectionItemPattern]::Pattern, [ref]${'$'}obj)) {
      Write-Error 'SelectionItem pattern not supported'; exit 5 }
    ${'$'}obj.Select()
  }
  'expand' {
    if (-not ${'$'}target.TryGetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern, [ref]${'$'}obj)) {
      Write-Error 'ExpandCollapse pattern not supported'; exit 5 }
    ${'$'}obj.Expand()
  }
  'collapse' {
    if (-not ${'$'}target.TryGetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern, [ref]${'$'}obj)) {
      Write-Error 'ExpandCollapse pattern not supported'; exit 5 }
    ${'$'}obj.Collapse()
  }
  default { Write-Error 'unknown action'; exit 6 }
}
ConvertTo-Json -InputObject ([ordered]@{
  ok = ${'$'}true; action = ${psQuote(action)}
  name = ${'$'}target.Current.Name
  controlType = ${'$'}target.Current.ControlType.ProgrammaticName -replace '^ControlType\.', ''
}) -Compress
""".trimIndent()

/** 跑 PowerShell 桥脚本（Windows）；非 Windows 显式报错不静默。 */
fun runPowerShellBridge(script: String, timeoutSeconds: Int = 30): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    require(os.contains("windows")) { "UIA 结构化层仅 Windows 可用（当前系统: ${System.getProperty("os.name")}）" }
    val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
    val process = ProcessBuilder(
        "powershell", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded,
    ).redirectErrorStream(false).start()
    val stdout = StringBuilder()
    val stderr = StringBuilder()
    val tOut = Thread { process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { stdout.append(it) } }
        .apply { isDaemon = true; start() }
    val tErr = Thread { process.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { stderr.append(it).append('\n') } }
        .apply { isDaemon = true; start() }
    val finished = process.waitFor(timeoutSeconds.toLong(), TimeUnit.SECONDS)
    if (!finished) {
        process.destroyForcibly()
        throw IllegalStateException("UIA 桥超时（${timeoutSeconds}s）")
    }
    tOut.join(2_000); tErr.join(2_000)
    if (process.exitValue() != 0) {
        throw IllegalStateException(
            "UIA 桥失败（exit ${process.exitValue()}）: ${stderr.toString().trim().take(500)}",
        )
    }
    return stdout.toString()
}

/** 键名 → KeyEvent 码（常用键）；未知返回 null。 */
fun keyCodeOf(name: String): Int? = when (name.trim().lowercase()) {
    "enter", "return" -> KeyEvent.VK_ENTER
    "tab" -> KeyEvent.VK_TAB
    "esc", "escape" -> KeyEvent.VK_ESCAPE
    "space" -> KeyEvent.VK_SPACE
    "backspace" -> KeyEvent.VK_BACK_SPACE
    "delete", "del" -> KeyEvent.VK_DELETE
    "up" -> KeyEvent.VK_UP
    "down" -> KeyEvent.VK_DOWN
    "left" -> KeyEvent.VK_LEFT
    "right" -> KeyEvent.VK_RIGHT
    "home" -> KeyEvent.VK_HOME
    "end" -> KeyEvent.VK_END
    "pageup" -> KeyEvent.VK_PAGE_UP
    "pagedown" -> KeyEvent.VK_PAGE_DOWN
    "ctrl", "control" -> KeyEvent.VK_CONTROL
    "alt" -> KeyEvent.VK_ALT
    "shift" -> KeyEvent.VK_SHIFT
    "win", "meta", "cmd" -> KeyEvent.VK_WINDOWS
    else -> {
        val n = name.trim().uppercase()
        when {
            n.length == 1 && n[0] in 'A'..'Z' -> KeyEvent.VK_A + (n[0] - 'A')
            n.length == 1 && n[0] in '0'..'9' -> KeyEvent.VK_0 + (n[0] - '0')
            n.matches(Regex("F([1-9]|1[0-2])")) -> KeyEvent.VK_F1 + (n.drop(1).toInt() - 1)
            else -> null
        }
    }
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull
private fun JsonElement.obj(): JsonObject = (this as? JsonObject) ?: JsonObject(emptyMap())

private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string"); put("description", description)
}
private fun intProp(description: String): JsonObject = buildJsonObject {
    put("type", "integer"); put("description", description)
}
private fun schema(props: Map<String, JsonObject>, required: List<String>): InputSchema.Obj =
    InputSchema.Obj(properties = JsonObject(props), required = required)

private fun textResult(payload: JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(payload.toString()))
private fun errorResult(message: String): List<UIMessagePart> =
    textResult(buildJsonObject { put("error", message) })

private suspend fun guarded(block: suspend () -> List<UIMessagePart>): List<UIMessagePart> =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        errorResult(e.message ?: e.javaClass.simpleName)
    }

/**
 * 电脑控制工具集。[enabled] 为设置开关（默认关）；[screenshotDir] 存截图 PNG。
 * 全部工具先查开关，关着显式报错，不静默无操作。
 */
fun createComputerTools(enabled: () -> Boolean, screenshotDir: Path): List<Tool> = listOf(
    Tool(
        name = "computer_windows",
        description = "列出本机顶层窗口（标题/进程/矩形）。电脑控制开启后可用，会话级审批。",
        parameters = { schema(emptyMap(), emptyList()) },
        needsApproval = { true },
        execute = { _ ->
            guarded {
                if (!enabled()) return@guarded errorResult(COMPUTER_DISABLED_MESSAGE)
                val out = withContext(Dispatchers.IO) {
                    when (platform.hostOs()) {
                        platform.HostOs.LINUX -> runAtspiBridge(linuxWindowsScript())
                        platform.HostOs.MACOS -> runOsascriptBridge(macWindowsScript())
                        else ->
                        runPowerShellBridge(windowsScript())
                    }
                }
                val windows = Json.parseToJsonElement(out.trim().ifBlank { "[]" })
                textResult(buildJsonObject { put("windows", windows) })
            }
        },
    ),
    Tool(
        name = "computer_uia_tree",
        description = "读指定窗口的 UIA 控件树（控件名/类型/automationId/矩形/可用模式），" +
            "后台读取不抢焦点。按窗口标题子串或进程名定位。",
        parameters = {
            schema(
                mapOf(
                    "title" to stringProp("窗口标题子串（与 process 至少填一个）"),
                    "process" to stringProp("进程名子串，如 notepad"),
                    "maxDepth" to intProp("树深度上限，默认 6，最大 $MAX_UIA_DEPTH"),
                ),
                emptyList(),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                if (!enabled()) return@guarded errorResult(COMPUTER_DISABLED_MESSAGE)
                val obj = input.obj()
                val title = obj.str("title").orEmpty()
                val process = obj.str("process").orEmpty()
                if (title.isBlank() && process.isBlank()) {
                    return@guarded errorResult("title 与 process 至少填一个")
                }
                val depth = obj.int("maxDepth") ?: 6
                val out = withContext(Dispatchers.IO) {
                    when (platform.hostOs()) {
                        platform.HostOs.LINUX ->
                            runAtspiBridge(linuxTreeScript(title, process, depth))
                        platform.HostOs.MACOS ->
                            runOsascriptBridge(macTreeScript(title, process, depth))
                        else ->
                        runPowerShellBridge(uiaTreeScript(title, process, depth))
                    }
                }
                val (tree, truncated) = parseUiaTree(out)
                textResult(buildJsonObject {
                    put("tree", tree.toJson())
                    put("nodeCount", tree.count())
                    if (truncated) put("truncated", true)
                })
            }
        },
    ),
    Tool(
        name = "computer_uia_action",
        description = "对窗口内控件做 UIA 后台操作（invoke/setValue/toggle/select/expand/collapse），" +
            "不抢焦点。按 automationId 优先定位，否则 name+controlType。",
        parameters = {
            schema(
                mapOf(
                    "title" to stringProp("窗口标题子串"),
                    "process" to stringProp("进程名子串"),
                    "automationId" to stringProp("控件 automationId（优先）"),
                    "name" to stringProp("控件名（无 automationId 时用）"),
                    "controlType" to stringProp("控件类型，如 Button/Edit（可选）"),
                    "action" to stringProp("invoke/setValue/toggle/select/expand/collapse"),
                    "value" to stringProp("setValue 时要填的值"),
                ),
                listOf("action"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                if (!enabled()) return@guarded errorResult(COMPUTER_DISABLED_MESSAGE)
                val obj = input.obj()
                val action = obj.str("action").orEmpty()
                if (action !in setOf("invoke", "setValue", "toggle", "select", "expand", "collapse")) {
                    return@guarded errorResult("action 不合法: $action")
                }
                if (obj.str("automationId").isNullOrBlank() && obj.str("name").isNullOrBlank()) {
                    return@guarded errorResult("automationId 与 name 至少填一个")
                }
                val out = withContext(Dispatchers.IO) {
                    if (platform.hostOs() == platform.HostOs.MACOS) {
                        if (obj.str("name").isNullOrBlank()) {
                            error("macOS 辅助功能定位需要 name（automationId 为 Windows 口径）")
                        }
                        runOsascriptBridge(
                            macActionScript(
                                title = obj.str("title").orEmpty(),
                                process = obj.str("process").orEmpty(),
                                name = obj.str("name").orEmpty(),
                                controlType = obj.str("controlType").orEmpty(),
                                action = action,
                                value = obj.str("value").orEmpty(),
                            ),
                        )
                    } else if (platform.hostOs() == platform.HostOs.LINUX) {
                        if (obj.str("name").isNullOrBlank()) {
                            error("Linux AT-SPI 定位需要 name（automationId 为 Windows 口径）")
                        }
                        runAtspiBridge(
                            linuxActionScript(
                                title = obj.str("title").orEmpty(),
                                process = obj.str("process").orEmpty(),
                                name = obj.str("name").orEmpty(),
                                controlType = obj.str("controlType").orEmpty(),
                                action = action,
                                value = obj.str("value").orEmpty(),
                            ),
                        )
                    } else {
                        runPowerShellBridge(
                            uiaActionScript(
                                title = obj.str("title").orEmpty(),
                                process = obj.str("process").orEmpty(),
                                automationId = obj.str("automationId").orEmpty(),
                                name = obj.str("name").orEmpty(),
                                controlType = obj.str("controlType").orEmpty(),
                                action = action,
                                value = obj.str("value").orEmpty(),
                            ),
                        )
                    }
                }
                textResult(Json.parseToJsonElement(out.trim()).jsonObject)
            }
        },
    ),
    Tool(
        name = "computer_screenshot",
        description = "截取全屏或指定矩形区域，图片回给模型并落盘。视觉兜底层，会话级审批。",
        parameters = {
            schema(
                mapOf(
                    "x" to intProp("区域左上角 x（不填 = 全屏）"),
                    "y" to intProp("区域左上角 y"),
                    "width" to intProp("区域宽"),
                    "height" to intProp("区域高"),
                ),
                emptyList(),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                if (!enabled()) return@guarded errorResult(COMPUTER_DISABLED_MESSAGE)
                val obj = input.obj()
                val shot = withContext(Dispatchers.IO) {
                    if (platform.hostOs() == platform.HostOs.MACOS) {
                        val file = macScreenshot(
                            screenshotDir,
                            obj.int("x"), obj.int("y"), obj.int("width"), obj.int("height"),
                        )
                        val bytes = Files.readAllBytes(file)
                        val img = ImageIO.read(file.toFile())
                        return@withContext Triple(
                            file.toString(),
                            (img?.width ?: 0) to (img?.height ?: 0),
                            bytes,
                        )
                    }
                    if (platform.hostOs() == platform.HostOs.LINUX) {
                        val file = linuxScreenshot(
                            currentDisplaySession(), screenshotDir,
                            obj.int("x"), obj.int("y"), obj.int("width"), obj.int("height"),
                        )
                        if (file != null) {
                            val bytes = Files.readAllBytes(file)
                            val img = ImageIO.read(file.toFile())
                            return@withContext Triple(
                                file.toString(),
                                (img?.width ?: 0) to (img?.height ?: 0),
                                bytes,
                            )
                        }
                    }
                    val robot = Robot()
                    val screen = Toolkit.getDefaultToolkit().screenSize
                    val rect = if (obj.int("width") != null && obj.int("height") != null) {
                        Rectangle(
                            (obj.int("x") ?: 0).coerceIn(0, screen.width - 1),
                            (obj.int("y") ?: 0).coerceIn(0, screen.height - 1),
                            obj.int("width")!!.coerceIn(1, screen.width),
                            obj.int("height")!!.coerceIn(1, screen.height),
                        )
                    } else {
                        Rectangle(screen)
                    }
                    val image = robot.createScreenCapture(rect)
                    Files.createDirectories(screenshotDir)
                    val file = screenshotDir.resolve(
                        "shot-${System.currentTimeMillis()}.png",
                    )
                    ImageIO.write(image, "png", file.toFile())
                    val bytes = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }
                        .toByteArray()
                    Triple(file.toString(), image.width to image.height, bytes)
                }
                val (path, size, bytes) = shot
                listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("path", path)
                            put("width", size.first)
                            put("height", size.second)
                        }.toString(),
                    ),
                    UIMessagePart.Image(
                        "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes),
                    ),
                )
            }
        },
    ),
    Tool(
        name = "computer_input",
        description = "坐标点击/移动/滚轮/打字/按键（抢桌面）。特殊单次审批，每次单独确认。" +
            "action: click/doubleClick/rightClick/move/scroll/type/key（key 支持 ctrl+c 组合）。",
        parameters = {
            schema(
                mapOf(
                    "action" to stringProp("click/doubleClick/rightClick/move/scroll/type/key"),
                    "x" to intProp("目标 x 坐标"),
                    "y" to intProp("目标 y 坐标"),
                    "text" to stringProp("type 时要输入的文本"),
                    "key" to stringProp("key 时的按键或组合，如 enter、ctrl+c、alt+tab"),
                    "scrollAmount" to intProp("scroll 时的格数，正下负上，默认 3"),
                ),
                listOf("action"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                if (!enabled()) return@guarded errorResult(COMPUTER_DISABLED_MESSAGE)
                val obj = input.obj()
                val action = obj.str("action").orEmpty()
                withContext(Dispatchers.IO) {
                    if (platform.hostOs() == platform.HostOs.LINUX &&
                        linuxInput(
                            currentDisplaySession(), action,
                            obj.int("x"), obj.int("y"),
                            obj.str("text"), obj.str("key"), obj.int("scrollAmount"),
                        )
                    ) {
                        return@withContext
                    }
                    val robot = Robot().apply { autoDelay = 30 }
                    val x = obj.int("x"); val y = obj.int("y")
                    fun moveToTarget() {
                        if (x != null && y != null) robot.mouseMove(x, y)
                    }
                    fun click(button: Int) {
                        moveToTarget()
                        robot.mousePress(button); robot.mouseRelease(button)
                    }
                    when (action) {
                        "move" -> {
                            if (x == null || y == null) error("move 需要 x/y")
                            robot.mouseMove(x, y)
                        }
                        "click" -> click(InputEvent.BUTTON1_DOWN_MASK)
                        "doubleClick" -> {
                            click(InputEvent.BUTTON1_DOWN_MASK)
                            click(InputEvent.BUTTON1_DOWN_MASK)
                        }
                        "rightClick" -> click(InputEvent.BUTTON3_DOWN_MASK)
                        "scroll" -> {
                            moveToTarget()
                            robot.mouseWheel(obj.int("scrollAmount") ?: 3)
                        }
                        "type" -> {
                            val text = obj.str("text") ?: error("type 需要 text")
                            // 经剪贴板粘贴，中文与符号不依赖键盘布局
                            val clipboard = Toolkit.getDefaultToolkit().systemClipboard
                            clipboard.setContents(
                                java.awt.datatransfer.StringSelection(text), null,
                            )
                            val paste = if (System.getProperty("os.name").orEmpty()
                                    .lowercase().contains("mac")
                            ) KeyEvent.VK_META else KeyEvent.VK_CONTROL
                            robot.keyPress(paste); robot.keyPress(KeyEvent.VK_V)
                            robot.keyRelease(KeyEvent.VK_V); robot.keyRelease(paste)
                        }
                        "key" -> {
                            val spec = obj.str("key")?.takeIf { it.isNotBlank() }
                                ?: error("key 需要 key")
                            val codes = spec.split("+").map { part ->
                                keyCodeOf(part) ?: error("未知按键: $part")
                            }
                            codes.forEach { robot.keyPress(it) }
                            codes.asReversed().forEach { robot.keyRelease(it) }
                        }
                        else -> error("action 不合法: $action")
                    }
                }
                textResult(buildJsonObject { put("ok", true); put("action", action) })
            }
        },
    ),
)
