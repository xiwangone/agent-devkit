package me.rerere.common.android

import me.rerere.common.log.AppLogger

/**
 * 桌面版日志门面：保持与 Android 版相同的 `Logging.log(tag, msg)` 调用签名，
 * 使 ai 模块源码无需修改即可复用。实际输出转交 [AppLogger]（可注入 sink）。
 */
object Logging {
    /** 调试日志开关：桌面默认关，YAO_DEBUG_LOG=1 打开（请求体日志仍经脱敏）。 */
    @Volatile
    var debugLogging: Boolean = System.getenv("YAO_DEBUG_LOG") == "1"

    fun isDebugLoggingEnabled(): Boolean = debugLogging

    fun log(tag: String, message: String) = AppLogger.i(tag, message)
}
