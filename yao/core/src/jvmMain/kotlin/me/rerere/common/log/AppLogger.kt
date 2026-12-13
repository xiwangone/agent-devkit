package me.rerere.common.log

/**
 * 跨模块日志桥 —— 桌面版实现。
 *
 * 分级口径：I/W/E 默认开；D 为高频诊断，默认关，由设置开关打开
 * （[debugEnabled]）。级别过滤放在最前面：字符串版在入口直接丢弃，
 * 懒求值版（`d(tag) { ... }`）在过滤掉时连消息拼接/格式化都不做，
 * 热路径调用点应优先用懒求值版。
 *
 * 未注入 sink 时 fallback 到 stdout/stderr；桌面端启动时注入统一入口
 * （缓冲 + 异步落盘 + 脱敏，见桌面 applog 包）。
 */
object AppLogger {
    interface Sink {
        fun d(tag: String, message: String)
        fun i(tag: String, message: String)
        fun w(tag: String, message: String)
        fun w(tag: String, message: String, tr: Throwable?)
        fun e(tag: String, message: String)
        fun e(tag: String, message: String, tr: Throwable?)
    }

    @Volatile
    private var sink: Sink? = null

    /** D 级诊断开关：默认关，设置里打开后 D 级才进 sink。 */
    @Volatile
    var debugEnabled: Boolean = false

    fun install(s: Sink) { sink = s }

    /** 级别是否放行：D 看开关，I/W/E 恒开。过滤判断不触碰消息内容。 */
    fun isEnabled(level: Char): Boolean = level != 'D' || debugEnabled

    fun d(tag: String, message: String) {
        if (!debugEnabled) return
        sink?.d(tag, message) ?: println("[D/$tag] $message")
    }

    fun i(tag: String, message: String) =
        (sink?.i(tag, message) ?: println("[I/$tag] $message"))

    fun w(tag: String, message: String) =
        (sink?.w(tag, message) ?: println("[W/$tag] $message"))

    fun w(tag: String, message: String, tr: Throwable?) =
        (sink?.w(tag, message, tr) ?: println("[W/$tag] $message ${tr?.stackTraceToString().orEmpty()}"))

    fun e(tag: String, message: String) =
        (sink?.e(tag, message) ?: System.err.println("[E/$tag] $message"))

    fun e(tag: String, message: String, tr: Throwable?) =
        (sink?.e(tag, message, tr) ?: System.err.println("[E/$tag] $message ${tr?.stackTraceToString().orEmpty()}"))

    /** 懒求值版：级别被过滤时不执行 [message]，零拼接/格式化开销。 */
    inline fun d(tag: String, message: () -> String) {
        if (isEnabled('D')) d(tag, message())
    }

    inline fun i(tag: String, message: () -> String) {
        if (isEnabled('I')) i(tag, message())
    }

    inline fun w(tag: String, message: () -> String) {
        if (isEnabled('W')) w(tag, message())
    }

    inline fun e(tag: String, message: () -> String) {
        if (isEnabled('E')) e(tag, message())
    }
}
