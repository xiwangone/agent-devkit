package platform

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.win32.StdCallLibrary

/**
 * 全局热键：唤起主窗口与快速提问小窗。
 *
 * 配置口径：`ctrl+alt+y` 形态，修饰键至少一个（ctrl/alt/shift/meta，
 * cmd/command/win 归一为 meta），主键为单字母/数字或功能键名。
 * 注册实现：Windows 经 JNA 调 user32 RegisterHotKey + 消息循环线程；
 * macOS/Linux 暂无零依赖可靠通道，探测即显式提示不支持并给出
 * 替代办法（托盘菜单/窗口内快捷键），绝不静默失效假装已注册。
 * 零新增依赖（JNA 已在包内）。
 */

/** 解析后的热键：修饰键集合（ctrl/alt/shift/meta）+ 主键名（小写）。 */
data class HotkeySpec(val modifiers: Set<String>, val key: String) {
    /** 规范化文本，如 ctrl+alt+y。 */
    fun normalized(): String =
        listOf("ctrl", "alt", "meta", "shift").filter { it in modifiers }
            .plus(key).joinToString("+")
}

private val MODIFIER_ALIASES = mapOf(
    "ctrl" to "ctrl", "control" to "ctrl",
    "alt" to "alt", "option" to "alt",
    "shift" to "shift",
    "meta" to "meta", "cmd" to "meta", "command" to "meta",
    "win" to "meta", "super" to "meta",
)

private val NAMED_KEYS = setOf(
    "space", "enter", "tab", "escape", "esc", "backquote", "minus", "equal",
    "comma", "period", "slash", "backslash", "semicolon", "quote",
    "bracketleft", "bracketright",
) + (1..12).map { "f$it" }

/**
 * 解析热键文本；不合法抛 [IllegalArgumentException]（消息可直接展示）。
 * 规则：至少一个修饰键、恰好一个主键、不得重复、不得与系统保留
 * 组合冲突（ctrl+alt+delete 等）。
 */
fun parseHotkey(text: String): HotkeySpec {
    val parts = text.trim().lowercase().split("+").map { it.trim() }
        .filter { it.isNotEmpty() }
    require(parts.size >= 2) { "热键须含修饰键与主键，如 ctrl+alt+y: $text" }
    val modifiers = mutableSetOf<String>()
    var key: String? = null
    for (part in parts) {
        val modifier = MODIFIER_ALIASES[part]
        if (modifier != null) {
            require(modifiers.add(modifier)) { "热键修饰键重复: $text" }
        } else {
            require(key == null) { "热键只能有一个主键: $text" }
            key = part
        }
    }
    require(modifiers.isNotEmpty()) { "热键至少需要一个修饰键（ctrl/alt/shift/meta）: $text" }
    val mainKey = key ?: throw IllegalArgumentException("热键缺少主键: $text")
    require(
        mainKey.length == 1 && (mainKey[0].isLetterOrDigit()) || mainKey in NAMED_KEYS,
    ) { "热键主键不合法（单字母/数字或功能键名）: $text" }
    require(!(modifiers == setOf("ctrl", "alt") && mainKey in setOf("delete", "esc", "escape"))) {
        "热键与系统保留组合冲突: $text"
    }
    return HotkeySpec(modifiers, mainKey)
}

/** 校验并规范化热键文本（设置保存用）；空文本表示未配置，返回空串。 */
fun normalizeHotkey(text: String): String =
    if (text.isBlank()) "" else parseHotkey(text).normalized()

/** Windows 虚拟键码映射（纯函数可单测）；未知主键返回 null。 */
fun windowsVirtualKey(key: String): Int? = when {
    key.length == 1 && key[0].isLetter() -> key.uppercase()[0].code
    key.length == 1 && key[0].isDigit() -> key[0].code
    key.startsWith("f") && key.drop(1).toIntOrNull() in 1..12 ->
        0x70 + (key.drop(1).toInt() - 1)
    else -> mapOf(
        "space" to 0x20, "enter" to 0x0D, "tab" to 0x09,
        "escape" to 0x1B, "esc" to 0x1B, "backquote" to 0xC0,
        "minus" to 0xBD, "equal" to 0xBB, "comma" to 0xBC,
        "period" to 0xBE, "slash" to 0xBF, "backslash" to 0xDC,
        "semicolon" to 0xBA, "quote" to 0xDE,
        "bracketleft" to 0xDB, "bracketright" to 0xDD,
    )[key]
}

/** Windows RegisterHotKey 修饰键位（MOD_ALT/CONTROL/SHIFT/WIN + NOREPEAT）。 */
fun windowsModifierFlags(modifiers: Set<String>): Int {
    var flags = 0x4000 // MOD_NOREPEAT
    if ("alt" in modifiers) flags = flags or 0x0001
    if ("ctrl" in modifiers) flags = flags or 0x0002
    if ("shift" in modifiers) flags = flags or 0x0004
    if ("meta" in modifiers) flags = flags or 0x0008
    return flags
}

/** 平台热键支持判定与显式说明（纯函数可单测）。 */
fun globalHotkeySupportText(os: HostOs): String = when (os) {
    HostOs.WINDOWS -> "Windows：经系统 RegisterHotKey 注册，冲突时显式报错。"
    HostOs.MACOS ->
        "⚠️ macOS 暂不支持全局热键注册（无零依赖可靠通道）：热键不会生效，" +
            "请用菜单栏托盘图标唤起，或在窗口内用快捷键；不会静默假装已注册。"
    HostOs.LINUX ->
        "⚠️ Linux 暂不支持全局热键注册（X11/Wayland 通道不一）：热键不会生效，" +
            "请用托盘图标唤起，或在窗口内用快捷键；不会静默假装已注册。"
    HostOs.OTHER -> "⚠️ 当前平台不支持全局热键注册，热键不会生效。"
}

/**
 * 热键注册句柄。[close] 注销全部热键并停消息循环。
 * 注册失败（冲突/平台不支持）抛 [IllegalStateException]，调用方显式提示。
 */
class GlobalHotkeyRegistration internal constructor(
    private val onClose: () -> Unit,
) : AutoCloseable {
    override fun close() = onClose()
}

private interface User32Hotkey : StdCallLibrary {
    fun RegisterHotKey(hWnd: Pointer?, id: Int, fsModifiers: Int, vk: Int): Boolean
    fun UnregisterHotKey(hWnd: Pointer?, id: Int): Boolean
    fun GetMessageW(msg: Msg, hWnd: Pointer?, min: Int, max: Int): Int
    fun PostThreadMessageW(threadId: Int, msg: Int, wParam: Pointer?, lParam: Pointer?): Boolean

    open class Msg : Structure() {
        @JvmField var hwnd: Pointer? = null
        @JvmField var message: Int = 0
        @JvmField var wParam: Pointer? = null
        @JvmField var lParam: Pointer? = null
        @JvmField var time: Int = 0
        @JvmField var ptX: Int = 0
        @JvmField var ptY: Int = 0
        override fun getFieldOrder(): List<String> =
            listOf("hwnd", "message", "wParam", "lParam", "time", "ptX", "ptY")
    }
}

private interface Kernel32Thread : Library {
    fun GetCurrentThreadId(): Int
}

/**
 * 注册全局热键。[bindings] 为 热键文本 -> 回调（回调在消息循环线程
 * 触发，调用方自行切 UI 线程）。任一热键注册失败即回滚已注册项并抛错。
 * 非 Windows 平台直接抛错说明不支持（见 [globalHotkeySupportText]）。
 */
fun registerGlobalHotkeys(
    bindings: Map<String, () -> Unit>,
    os: HostOs = hostOs(),
): GlobalHotkeyRegistration {
    val specs = bindings.entries.map { (text, action) -> parseHotkey(text) to action }
    require(specs.map { it.first.normalized() }.distinct().size == specs.size) {
        "唤起与快速提问热键不能相同"
    }
    if (os != HostOs.WINDOWS) {
        throw IllegalStateException(globalHotkeySupportText(os))
    }
    val user32 = Native.load("user32", User32Hotkey::class.java)
    val kernel32 = Native.load("kernel32", Kernel32Thread::class.java)
    val registered = mutableListOf<Int>()
    val threadIdRef = java.util.concurrent.atomic.AtomicInteger(0)
    val failureRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
    val ready = java.util.concurrent.CountDownLatch(1)
    val thread = Thread {
        threadIdRef.set(kernel32.GetCurrentThreadId())
        specs.forEachIndexed { index, (spec, _) ->
            val vk = windowsVirtualKey(spec.key)
            val ok = vk != null && user32.RegisterHotKey(
                null, index + 1, windowsModifierFlags(spec.modifiers), vk,
            )
            if (ok) {
                registered.add(index + 1)
            } else {
                failureRef.compareAndSet(
                    null,
                    "热键 ${spec.normalized()} 注册失败（可能已被其他程序占用）",
                )
            }
        }
        ready.countDown()
        if (failureRef.get() == null) {
            val msg = User32Hotkey.Msg()
            while (true) {
                val result = user32.GetMessageW(msg, null, 0, 0)
                if (result <= 0) break
                if (msg.message == 0x0312) { // WM_HOTKEY
                    val id = Pointer.nativeValue(msg.wParam).toInt()
                    specs.getOrNull(id - 1)?.second?.invoke()
                }
            }
        }
        registered.forEach { id -> runCatching { user32.UnregisterHotKey(null, id) } }
    }.apply { isDaemon = true; name = "yao-global-hotkey"; start() }
    ready.await(5, java.util.concurrent.TimeUnit.SECONDS)
    failureRef.get()?.let { message ->
        if (threadIdRef.get() != 0) {
            runCatching {
                user32.PostThreadMessageW(threadIdRef.get(), 0x0012, null, null)
            }
        }
        throw IllegalStateException(message)
    }
    return GlobalHotkeyRegistration {
        if (threadIdRef.get() != 0) {
            runCatching {
                user32.PostThreadMessageW(threadIdRef.get(), 0x0012, null, null)
            }
        }
    }
}
