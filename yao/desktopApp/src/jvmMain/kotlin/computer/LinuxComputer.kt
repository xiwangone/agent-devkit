package computer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.DisplaySession
import platform.displaySession
import platform.findOnPath
import platform.runCommand
import java.nio.file.Files
import java.nio.file.Path

/**
 * Linux 电脑控制：AT-SPI 无障碍树（经 python3 + gi.repository.Atspi
 * 桥脚本，系统组件无第三方依赖）读控件与后台动作；截图 X11 走
 * AWT Robot、Wayland 走 grim（受合成器限制，缺失显式提示）；
 * 键鼠 X11 走 Robot、Wayland 走 ydotool（需 ydotoold，缺失显式报错）。
 * 探测不到一律显式报错，不静默无操作。审批分级与 Windows 一致。
 */

private val ATSPI_PREAMBLE = """
import json, sys
try:
    import gi
    gi.require_version('Atspi', '2.0')
    from gi.repository import Atspi
except Exception as e:
    print('AT-SPI unavailable: %s' % e, file=sys.stderr); sys.exit(7)
Atspi.init()
def apps():
    desktop = Atspi.get_desktop(0)
    out = []
    for i in range(desktop.get_child_count()):
        app = desktop.get_child_at_index(i)
        if app is not None:
            out.append(app)
    return out
def windows():
    out = []
    for app in apps():
        for i in range(app.get_child_count()):
            w = app.get_child_at_index(i)
            if w is None:
                continue
            try:
                role = w.get_role_name()
            except Exception:
                role = ''
            if role in ('frame', 'window', 'dialog', 'alert'):
                out.append((app, w))
    return out
def find_window(title, process):
    for app, w in windows():
        name = w.get_name() or ''
        appname = app.get_name() or ''
        if title and title.lower() not in name.lower():
            continue
        if process and process.lower() not in appname.lower():
            continue
        return app, w
    return None, None
def rect_of(el):
    try:
        r = el.get_extents(Atspi.CoordType.SCREEN)
        return {'x': r.x, 'y': r.y, 'width': r.width, 'height': r.height}
    except Exception:
        return {'x': 0, 'y': 0, 'width': 0, 'height': 0}
def patterns_of(el):
    pats = []
    try:
        if el.get_action_iface() is not None:
            pats.append('Invoke')
    except Exception:
        pass
    try:
        if el.get_editable_text_iface() is not None:
            pats.append('Value')
    except Exception:
        pass
    try:
        states = el.get_state_set()
        if states.contains(Atspi.StateType.CHECKABLE):
            pats.append('Toggle')
        if states.contains(Atspi.StateType.SELECTABLE):
            pats.append('SelectionItem')
        if states.contains(Atspi.StateType.EXPANDABLE):
            pats.append('ExpandCollapse')
    except Exception:
        pass
    return pats
""".trimIndent()

/** 窗口枚举脚本（AT-SPI）：输出 JSON 数组，与 Windows 桥同形状。 */
fun linuxWindowsScript(): String = ATSPI_PREAMBLE + "\n" + """
out = []
for app, w in windows():
    out.append({'title': w.get_name() or '', 'process': app.get_name() or '',
                'pid': app.get_process_id(), 'rect': rect_of(w)})
print(json.dumps(out))
""".trimIndent()

/** 控件树脚本（AT-SPI）：深度/节点封顶，JSON 形状与 UIA 桥一致。 */
fun linuxTreeScript(title: String, process: String, maxDepth: Int): String {
    val depth = maxDepth.coerceIn(1, MAX_UIA_DEPTH)
    return ATSPI_PREAMBLE + "\n" + """
app, win = find_window(${pyQuote(title)}, ${pyQuote(process)})
if win is None:
    print('window not found', file=sys.stderr); sys.exit(3)
count = [0]
def node(el, d):
    count[0] += 1
    item = {'name': el.get_name() or '', 'controlType': el.get_role_name() or '',
            'automationId': '', 'rect': rect_of(el),
            'enabled': el.get_state_set().contains(Atspi.StateType.ENABLED),
            'patterns': patterns_of(el), 'children': []}
    if d < $depth and count[0] < $MAX_UIA_NODES:
        for i in range(el.get_child_count()):
            if count[0] >= $MAX_UIA_NODES:
                break
            child = el.get_child_at_index(i)
            if child is not None:
                item['children'].append(node(child, d + 1))
    return item
print(json.dumps(node(win, 0)))
""".trimIndent()
}

/** 控件动作脚本（AT-SPI）：按 name+role 定位，invoke/setValue/toggle/select/expand/collapse。 */
fun linuxActionScript(
    title: String,
    process: String,
    name: String,
    controlType: String,
    action: String,
    value: String,
): String = ATSPI_PREAMBLE + "\n" + """
app, win = find_window(${pyQuote(title)}, ${pyQuote(process)})
if win is None:
    print('window not found', file=sys.stderr); sys.exit(3)
target = [None]
def walk(el):
    if target[0] is not None:
        return
    if (el.get_name() or '') == ${pyQuote(name)} and (
            not ${pyQuote(controlType)} or (el.get_role_name() or '') == ${pyQuote(controlType)}):
        target[0] = el
        return
    for i in range(el.get_child_count()):
        child = el.get_child_at_index(i)
        if child is not None:
            walk(child)
walk(win)
el = target[0]
if el is None:
    print('control not found', file=sys.stderr); sys.exit(4)
action_name = ${pyQuote(action)}
if action_name == 'setValue':
    iface = el.get_editable_text_iface()
    if iface is None:
        print('Value pattern not supported', file=sys.stderr); sys.exit(5)
    if not iface.set_text_contents(${pyQuote(value)}):
        print('setValue failed', file=sys.stderr); sys.exit(5)
else:
    iface = el.get_action_iface()
    if iface is None:
        print('Action interface not supported', file=sys.stderr); sys.exit(5)
    wanted = {'invoke': ('click', 'press', 'activate'),
              'toggle': ('click', 'press', 'toggle'),
              'select': ('click', 'press', 'select'),
              'expand': ('expand', 'click'),
              'collapse': ('collapse', 'click')}[action_name]
    done = False
    for i in range(iface.get_n_actions()):
        if iface.get_action_name(i).lower() in wanted:
            done = iface.do_action(i)
            break
    if not done and iface.get_n_actions() > 0 and action_name in ('invoke', 'toggle', 'select'):
        done = iface.do_action(0)
    if not done:
        print('action not supported: ' + action_name, file=sys.stderr); sys.exit(5)
print(json.dumps({'ok': True, 'action': action_name, 'name': el.get_name() or '',
                  'controlType': el.get_role_name() or ''}))
""".trimIndent()

/** Python 单引号字符串转义。 */
fun pyQuote(value: String): String =
    "'" + value.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n") + "'"

/** 跑 AT-SPI 桥；python3/Atspi 缺失显式报错并给安装指引。 */
fun runAtspiBridge(script: String, timeoutSeconds: Long = 30): String {
    val python = findOnPath("python3")
        ?: throw IllegalStateException("AT-SPI 桥需要 python3（未在 PATH 找到）")
    val result = runCommand(listOf(python, "-"), stdin = script, timeoutSeconds = timeoutSeconds)
    if (result.exitCode != 0) {
        val hint = if (result.exitCode == 7) {
            "；请安装 python3-gi 与 at-spi2-core 并确保无障碍总线运行"
        } else ""
        throw IllegalStateException(
            "AT-SPI 桥失败（exit ${result.exitCode}）: ${result.stderr.trim().take(400)}$hint",
        )
    }
    return result.stdout
}

/**
 * Linux 截图：Wayland 用 grim（区域 -g），缺失显式提示合成器限制；
 * X11 返回 null 表示走 AWT Robot；headless 显式报错。
 * 返回落盘文件路径。
 */
fun linuxScreenshot(
    session: DisplaySession,
    dir: Path,
    x: Int?, y: Int?, width: Int?, height: Int?,
    lookup: (String) -> String? = ::findOnPath,
): Path? {
    return when (session) {
        DisplaySession.WAYLAND -> {
            val grim = lookup("grim") ?: throw IllegalStateException(
                "Wayland 截图需要 grim（或经 xdg-desktop-portal 授权）；" +
                    "当前未找到 grim，合成器限制下无法静默截图",
            )
            Files.createDirectories(dir)
            val file = dir.resolve("shot-${System.currentTimeMillis()}.png")
            val argv = mutableListOf(grim)
            if (width != null && height != null) {
                argv += listOf("-g", "${x ?: 0},${y ?: 0} ${width}x$height")
            }
            argv += file.toString()
            val result = runCommand(argv, timeoutSeconds = 15)
            check(result.exitCode == 0 && Files.isRegularFile(file)) {
                "grim 截图失败（exit ${result.exitCode}）: ${result.stderr.trim().take(300)}"
            }
            file
        }
        DisplaySession.X11 -> null
        DisplaySession.HEADLESS -> throw IllegalStateException(
            "无显示会话（DISPLAY/WAYLAND_DISPLAY 均未设置），无法截图",
        )
        else -> null
    }
}

/**
 * Linux 键鼠：Wayland 用 ydotool（需 ydotoold 运行），缺失显式报错；
 * X11 返回 false 表示走 AWT Robot。
 */
fun linuxInput(
    session: DisplaySession,
    action: String,
    x: Int?, y: Int?,
    text: String?,
    key: String?,
    scrollAmount: Int?,
    lookup: (String) -> String? = ::findOnPath,
): Boolean {
    if (session == DisplaySession.HEADLESS) {
        throw IllegalStateException("无显示会话（DISPLAY/WAYLAND_DISPLAY 均未设置），无法键鼠模拟")
    }
    if (session != DisplaySession.WAYLAND) return false
    val ydotool = lookup("ydotool") ?: throw IllegalStateException(
        "Wayland 键鼠模拟需要 ydotool + ydotoold（未在 PATH 找到 ydotool）",
    )
    fun run(args: List<String>) {
        val result = runCommand(listOf(ydotool) + args, timeoutSeconds = 15)
        check(result.exitCode == 0) {
            "ydotool $action 失败（exit ${result.exitCode}）: ${result.stderr.trim().take(300)}" +
                "；请确认 ydotoold 正在运行"
        }
    }
    fun move() {
        if (x != null && y != null) run(listOf("mousemove", "--absolute", "-x", "$x", "-y", "$y"))
    }
    when (action) {
        "move" -> {
            if (x == null || y == null) error("move 需要 x/y")
            move()
        }
        "click" -> { move(); run(listOf("click", "0xC0")) }
        "doubleClick" -> { move(); run(listOf("click", "0xC0")); run(listOf("click", "0xC0")) }
        "rightClick" -> { move(); run(listOf("click", "0xC1")) }
        "scroll" -> {
            move()
            val amount = scrollAmount ?: 3
            // ydotool 无滚轮子命令口径统一时显式报错，不静默无操作
            throw IllegalStateException("Wayland/ydotool 滚轮不支持（amount=$amount），请用 keyboard PageDown/PageUp 代替")
        }
        "type" -> run(listOf("type", "--", text ?: error("type 需要 text")))
        "key" -> {
            val spec = key?.takeIf { it.isNotBlank() } ?: error("key 需要 key")
            run(listOf("key", ydotoolKeySpec(spec)))
        }
        else -> error("action 不合法: $action")
    }
    return true
}

/** 组合键名 → ydotool key 语法（KEY_LEFTCTRL+KEY_C 形态的简化映射）。 */
fun ydotoolKeySpec(spec: String): String = spec.split("+").joinToString("+") { part ->
    when (val p = part.trim().lowercase()) {
        "ctrl", "control" -> "KEY_LEFTCTRL"
        "alt" -> "KEY_LEFTALT"
        "shift" -> "KEY_LEFTSHIFT"
        "win", "meta", "cmd", "super" -> "KEY_LEFTMETA"
        "enter", "return" -> "KEY_ENTER"
        "esc", "escape" -> "KEY_ESC"
        "space" -> "KEY_SPACE"
        "backspace" -> "KEY_BACKSPACE"
        "delete", "del" -> "KEY_DELETE"
        "tab" -> "KEY_TAB"
        "up" -> "KEY_UP"
        "down" -> "KEY_DOWN"
        "left" -> "KEY_LEFT"
        "right" -> "KEY_RIGHT"
        "home" -> "KEY_HOME"
        "end" -> "KEY_END"
        "pageup" -> "KEY_PAGEUP"
        "pagedown" -> "KEY_PAGEDOWN"
        else -> "KEY_" + p.uppercase()
    }
}

/** 当前 Linux 会话（供工具层分流）。 */
fun currentDisplaySession(): DisplaySession = displaySession()
