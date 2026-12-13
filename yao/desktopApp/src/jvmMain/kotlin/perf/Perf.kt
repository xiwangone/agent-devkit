package perf

/**
 * 性能自检口径：启动耗时（进程入口到自检/首帧）与空闲内存
 * （JVM 已用堆）统一在此取值，SelfTest 与界面共用同一口径。
 * 只报实测值，不做达标承诺；阈值仅用于自检显式告警。
 */
object Perf {
    /** 进程入口时间戳（Main 首行触碰本对象时记录）。 */
    val processStartedAt: Long = System.currentTimeMillis()

    fun startupElapsedMs(now: Long = System.currentTimeMillis()): Long =
        (now - processStartedAt).coerceAtLeast(0)

    /** JVM 已用堆（MB）：total - free，不含堆外与原生内存。 */
    fun usedHeapMb(): Long {
        val runtime = Runtime.getRuntime()
        return (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
    }

    fun maxHeapMb(): Long = Runtime.getRuntime().maxMemory() / (1024 * 1024)

    /** 自检明细行：启动耗时 + 已用/上限堆。 */
    fun report(now: Long = System.currentTimeMillis()): String =
        "startup=${startupElapsedMs(now)}ms heapUsed=${usedHeapMb()}MB heapMax=${maxHeapMb()}MB"

    /** 空闲内存告警线（MB）：自检超过只显式标注，不判失败掩盖真实占用。 */
    const val IDLE_HEAP_WARN_MB = 1024L
}
