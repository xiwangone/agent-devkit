package workflow

import java.time.LocalDateTime

/**
 * 5 字段 cron 表达式：`分 时 日 月 周`。
 *
 * 每字段支持星号、星号步进、单值、区间、区间步进、单值步进与逗号列表 `a,b,c` 的任意组合。
 * 取值范围：分 0-59、时 0-23、日 1-31、月 1-12、周 0-7（0 与 7 均为周日）。
 *
 * 日与周的匹配语义与标准 cron 一致：两字段都被限制（非 `*` 开头）时
 * 任一命中即命中；只限制其一时以被限制的字段为准；都不限制时恒命中。
 *
 * 解析失败抛 [IllegalArgumentException]，消息带字段名与原始片段，不做
 * 静默修正或回退默认值。
 */
data class CronExpr(
    val minutes: Set<Int>,
    val hours: Set<Int>,
    val daysOfMonth: Set<Int>,
    val months: Set<Int>,
    /** 0=周日 … 6=周六；输入的 7 已归一为 0。 */
    val daysOfWeek: Set<Int>,
    val dayOfMonthRestricted: Boolean,
    val dayOfWeekRestricted: Boolean,
    val source: String,
) {
    /** [time] 是否命中本表达式（秒与纳秒忽略，分钟级判定）。 */
    fun matches(time: LocalDateTime): Boolean =
        time.minute in minutes &&
            time.hour in hours &&
            time.monthValue in months &&
            dayMatches(time)

    /**
     * [from] 之后（严格大于，分钟对齐）下一次命中时间。
     * 按月/日/时/分逐级跳步推进；4 年内无命中抛 [IllegalStateException]
     * （如 `0 0 31 2 *` 这类永不命中的表达式），不无限循环。
     */
    fun nextFire(from: LocalDateTime): LocalDateTime {
        var t = from.plusMinutes(1).withSecond(0).withNano(0)
        val limit = from.plusYears(4).plusDays(2)
        while (!t.isAfter(limit)) {
            t = when {
                t.monthValue !in months ->
                    t.plusMonths(1).withDayOfMonth(1).withHour(0).withMinute(0)
                !dayMatches(t) ->
                    t.plusDays(1).withHour(0).withMinute(0)
                t.hour !in hours ->
                    t.plusHours(1).withMinute(0)
                t.minute !in minutes ->
                    t.plusMinutes(1)
                else -> return t.withSecond(0).withNano(0)
            }.withSecond(0).withNano(0)
        }
        throw IllegalStateException("cron 表达式 4 年内无命中时间: $source")
    }

    private fun dayMatches(time: LocalDateTime): Boolean {
        val domMatch = time.dayOfMonth in daysOfMonth
        // DayOfWeek.value: 周一=1 … 周日=7，取模后周日=0。
        val dowMatch = (time.dayOfWeek.value % 7) in daysOfWeek
        return when {
            dayOfMonthRestricted && dayOfWeekRestricted -> domMatch || dowMatch
            dayOfMonthRestricted -> domMatch
            dayOfWeekRestricted -> dowMatch
            else -> true
        }
    }

    companion object {
        /** 解析 [source]，非法时抛带字段名的 [IllegalArgumentException]。 */
        fun parse(source: String): CronExpr {
            val fields = source.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            require(fields.size == 5) {
                "cron 表达式须为 5 个字段（分 时 日 月 周），实际 ${fields.size} 个: \"$source\""
            }
            return CronExpr(
                minutes = parseField(fields[0], "分钟", 0, 59),
                hours = parseField(fields[1], "小时", 0, 23),
                daysOfMonth = parseField(fields[2], "日", 1, 31),
                months = parseField(fields[3], "月", 1, 12),
                daysOfWeek = parseField(fields[4], "周", 0, 7).map { it % 7 }.toSet(),
                dayOfMonthRestricted = !fields[2].startsWith("*"),
                dayOfWeekRestricted = !fields[4].startsWith("*"),
                source = source.trim(),
            )
        }

        /** [source] 是否为合法 cron 表达式（不抛错版校验）。 */
        fun isValid(source: String): Boolean = runCatching { parse(source) }.isSuccess

        private fun parseField(text: String, fieldName: String, min: Int, max: Int): Set<Int> {
            fun fail(reason: String): Nothing =
                throw IllegalArgumentException("cron 字段「$fieldName」非法（\"$text\"）: $reason")

            val values = sortedSetOf<Int>()
            for (part in text.split(",")) {
                if (part.isEmpty()) fail("列表中存在空片段")
                val slash = part.split("/")
                if (slash.size > 2) fail("片段 \"$part\" 含多个 '/'")
                val base = slash[0]
                val step = if (slash.size == 2) {
                    slash[1].toIntOrNull()?.takeIf { it >= 1 }
                        ?: fail("步进须为正整数: \"${slash[1]}\"")
                } else {
                    1
                }
                val range: IntRange = when {
                    base == "*" -> min..max
                    base.contains("-") -> {
                        val bounds = base.split("-")
                        if (bounds.size != 2) fail("区间格式应为 a-b: \"$base\"")
                        val lo = bounds[0].toIntOrNull() ?: fail("区间下界不是整数: \"${bounds[0]}\"")
                        val hi = bounds[1].toIntOrNull() ?: fail("区间上界不是整数: \"${bounds[1]}\"")
                        if (lo > hi) fail("区间下界大于上界: \"$base\"")
                        lo..hi
                    }
                    else -> {
                        val single = base.toIntOrNull() ?: fail("不是整数: \"$base\"")
                        // a/n 等价 a-max/n；无步进时就是单值。
                        if (slash.size == 2) single..max else single..single
                    }
                }
                if (range.first < min || range.last > max) {
                    fail("取值超出范围 $min-$max: \"$part\"")
                }
                var v = range.first
                while (v <= range.last) {
                    values.add(v)
                    v += step
                }
            }
            if (values.isEmpty()) fail("字段为空集")
            return values
        }
    }
}

/** [CronExpr.matches] 的纯函数形式。 */
fun matches(expr: CronExpr, time: LocalDateTime): Boolean = expr.matches(time)

/** [CronExpr.nextFire] 的纯函数形式。 */
fun nextFire(expr: CronExpr, from: LocalDateTime): LocalDateTime = expr.nextFire(from)
