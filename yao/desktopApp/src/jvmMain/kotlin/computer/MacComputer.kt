package computer

import platform.findOnPath
import platform.runCommand
import java.nio.file.Files
import java.nio.file.Path

/**
 * macOS 电脑控制：辅助功能（Accessibility）经 AppleScript +
 * System Events 读控件树与后台动作（系统组件，零新增依赖）；
 * 截图走 screencapture；键鼠走 AWT Robot（粘贴已按 Cmd 口径）。
 * 权限缺失（未在「系统设置 → 隐私与安全性 → 辅助功能」授权）
 * 显式报错并给指引，不静默无操作。审批分级与 Windows/Linux 一致。
 * 输出 JSON 形状与 UIA/AT-SPI 桥一致。
 */

private val APPLESCRIPT_PREAMBLE = """
on jsonEscape(s)
    set s to s as text
    set out to ""
    repeat with ch in characters of s
        set c to ch as text
        if c is "\"" then
            set out to out & "\\\""
        else if c is "\\" then
            set out to out & "\\\\"
        else if c is return or c is linefeed then
            set out to out & "\\n"
        else if c is tab then
            set out to out & "\\t"
        else
            set out to out & c
        end if
    end repeat
    return out
end jsonEscape

on jsonStr(s)
    return "\"" & my jsonEscape(s) & "\""
end jsonStr

on rectJson(el)
    try
        set p to position of el
        set sz to size of el
        return "{\"x\":" & (item 1 of p) & ",\"y\":" & (item 2 of p) & ",\"width\":" & (item 1 of sz) & ",\"height\":" & (item 2 of sz) & "}"
    on error
        return "{\"x\":0,\"y\":0,\"width\":0,\"height\":0}"
    end try
end rectJson

on findWindow(titlePart, processPart)
    tell application "System Events"
        repeat with proc in (every process whose background only is false)
            set procName to name of proc
            if processPart is not "" and procName does not contain processPart then
                -- 跳过不匹配进程
            else
                repeat with w in windows of proc
                    set winName to ""
                    try
                        set winName to name of w
                    end try
                    if titlePart is "" or winName contains titlePart then
                        return {proc, w}
                    end if
                end repeat
            end if
        end repeat
    end tell
    return {missing value, missing value}
end findWindow
""".trimIndent()

/** AppleScript 字符串字面量转义。 */
fun appleScriptQuote(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "") + "\""

/** 窗口枚举脚本（System Events）：输出 JSON 数组，与其他桥同形状。 */
fun macWindowsScript(): String = APPLESCRIPT_PREAMBLE + "\n" + """
set out to "["
set firstItem to true
tell application "System Events"
    repeat with proc in (every process whose background only is false)
        repeat with w in windows of proc
            set winName to ""
            try
                set winName to name of w
            end try
            if not firstItem then set out to out & ","
            set firstItem to false
            set out to out & "{\"title\":" & my jsonStr(winName) & ",\"process\":" & my jsonStr(name of proc) & ",\"pid\":" & (unix id of proc) & ",\"rect\":" & my rectJson(w) & "}"
        end repeat
    end repeat
end tell
return out & "]"
""".trimIndent()

/** 控件树脚本（辅助功能）：深度/节点封顶，JSON 形状与 UIA 桥一致。 */
fun macTreeScript(title: String, process: String, maxDepth: Int): String {
    val depth = maxDepth.coerceIn(1, MAX_UIA_DEPTH)
    return APPLESCRIPT_PREAMBLE + "\n" + """
global nodeCount
set nodeCount to 0

on nodeJson(el, depthNow)
    global nodeCount
    set nodeCount to nodeCount + 1
    set elName to ""
    set elRole to ""
    set elEnabled to true
    try
        set elName to name of el
    end try
    try
        set elRole to role of el
    end try
    try
        set elEnabled to enabled of el
    end try
    set patterns to "[]"
    if elRole is "AXButton" or elRole is "AXMenuItem" or elRole is "AXCheckBox" then
        set patterns to "[\"Invoke\"]"
    else if elRole is "AXTextField" or elRole is "AXTextArea" then
        set patterns to "[\"Value\"]"
    end if
    set kids to ""
    if depthNow < $depth and nodeCount < $MAX_UIA_NODES then
        set firstKid to true
        try
            repeat with kid in UI elements of el
                if nodeCount >= $MAX_UIA_NODES then exit repeat
                if not firstKid then set kids to kids & ","
                set firstKid to false
                set kids to kids & my nodeJson(kid, depthNow + 1)
            end repeat
        end try
    end if
    return "{\"name\":" & my jsonStr(elName) & ",\"controlType\":" & my jsonStr(elRole) & ",\"automationId\":\"\",\"rect\":" & my rectJson(el) & ",\"enabled\":" & elEnabled & ",\"patterns\":" & patterns & ",\"children\":[" & kids & "]}"
end nodeJson

set found to my findWindow(${appleScriptQuote(title)}, ${appleScriptQuote(process)})
set win to item 2 of found
if win is missing value then error "window not found" number 3
return my nodeJson(win, 0)
""".trimIndent()
}

/** 控件动作脚本（辅助功能）：按 name+role 定位，invoke/setValue/toggle/select/expand/collapse。 */
fun macActionScript(
    title: String,
    process: String,
    name: String,
    controlType: String,
    action: String,
    value: String,
): String = APPLESCRIPT_PREAMBLE + "\n" + """
global targetEl
set targetEl to missing value

on walk(el)
    global targetEl
    if targetEl is not missing value then return
    set elName to ""
    set elRole to ""
    try
        set elName to name of el
    end try
    try
        set elRole to role of el
    end try
    if elName is ${appleScriptQuote(name)} and (${appleScriptQuote(controlType)} is "" or elRole is ${appleScriptQuote(controlType)}) then
        set targetEl to el
        return
    end if
    try
        repeat with kid in UI elements of el
            my walk(kid)
            if targetEl is not missing value then return
        end repeat
    end try
end walk

set found to my findWindow(${appleScriptQuote(title)}, ${appleScriptQuote(process)})
set win to item 2 of found
if win is missing value then error "window not found" number 3
my walk(win)
if targetEl is missing value then error "control not found" number 4
set actionName to ${appleScriptQuote(action)}
tell application "System Events"
    if actionName is "setValue" then
        set value of targetEl to ${appleScriptQuote(value)}
    else if actionName is "expand" then
        perform action "AXShowMenu" of targetEl
    else
        -- invoke/toggle/select/collapse 统一走 AXPress（勾选/选择类控件的默认动作）
        perform action "AXPress" of targetEl
    end if
end tell
return "{\"ok\":true,\"action\":" & my jsonStr(actionName) & ",\"name\":" & my jsonStr(${appleScriptQuote(name)}) & ",\"controlType\":" & my jsonStr(${appleScriptQuote(controlType)}) & "}"
""".trimIndent()

/** 辅助功能权限缺失的错误识别（osascript stderr 特征，纯函数可单测）。 */
fun isAccessibilityPermissionError(stderr: String): Boolean {
    val s = stderr.lowercase()
    return listOf(
        "not allowed assistive access", "assistive access",
        "not authorized", "-1743", "-25211", "accessibility",
    ).any { s.contains(it) }
}

const val MAC_ACCESSIBILITY_HINT: String =
    "macOS 辅助功能权限缺失：请在「系统设置 → 隐私与安全性 → 辅助功能」" +
        "中允许 Yao（或运行它的终端），授权后重试；截图另需「屏幕录制」权限。"

/** 跑 AppleScript 桥；osascript 缺失/权限缺失显式报错并给指引。 */
fun runOsascriptBridge(
    script: String,
    timeoutSeconds: Long = 30,
    lookup: (String) -> String? = ::findOnPath,
    runner: (List<String>, String?) -> platform.CommandResult = { argv, stdin ->
        runCommand(argv, stdin = stdin, timeoutSeconds = timeoutSeconds)
    },
): String {
    val osascript = lookup("osascript")
        ?: throw IllegalStateException("macOS 电脑控制需要 osascript（未在 PATH 找到，非 macOS 环境？）")
    val result = runner(listOf(osascript, "-"), script)
    if (result.exitCode != 0) {
        val hint = if (isAccessibilityPermissionError(result.stderr)) {
            "；$MAC_ACCESSIBILITY_HINT"
        } else ""
        throw IllegalStateException(
            "AppleScript 桥失败（exit ${result.exitCode}）: " +
                "${result.stderr.trim().take(400)}$hint",
        )
    }
    return result.stdout
}

/**
 * macOS 截图：screencapture -x（静音），区域 -R x,y,w,h。
 * 缺失或失败（多为屏幕录制权限）显式报错。返回落盘文件。
 */
fun macScreenshot(
    dir: Path,
    x: Int?, y: Int?, width: Int?, height: Int?,
    lookup: (String) -> String? = ::findOnPath,
    runner: (List<String>) -> platform.CommandResult = { argv ->
        runCommand(argv, timeoutSeconds = 15)
    },
): Path {
    val exe = lookup("screencapture")
        ?: throw IllegalStateException("macOS 截图需要 screencapture（未在 PATH 找到，非 macOS 环境？）")
    Files.createDirectories(dir)
    val file = dir.resolve("shot-${System.currentTimeMillis()}.png")
    val argv = mutableListOf(exe, "-x")
    if (width != null && height != null) {
        argv += listOf("-R", "${x ?: 0},${y ?: 0},$width,$height")
    }
    argv += file.toString()
    val result = runner(argv)
    check(result.exitCode == 0 && Files.isRegularFile(file)) {
        "screencapture 截图失败（exit ${result.exitCode}）: " +
            "${result.stderr.trim().take(300)}；$MAC_ACCESSIBILITY_HINT"
    }
    return file
}
