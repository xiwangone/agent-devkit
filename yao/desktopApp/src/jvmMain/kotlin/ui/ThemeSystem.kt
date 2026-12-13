package ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import yao.CorruptFileBackup
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 主题系统：预设主题（深浅各几套）+ 自定义强调色 + 导入导出 JSON。
 * 预设只覆盖强调/背景/表面层级色，正文色沿用基础深浅配色并经
 * 对比度校验（正文对背景不低于 4.5:1，不合格的导入主题显式拒绝）。
 * 自定义主题存 `.yao/themes.json`，损坏备份+提示回退空清单。
 */

@Serializable
data class YaoTheme(
    val id: String,
    val name: String,
    val dark: Boolean,
    /** 强调色 #RRGGBB。 */
    val accent: String,
    /** 背景色 #RRGGBB，空沿用基础配色。 */
    val background: String = "",
    /** 表面色 #RRGGBB，空沿用基础配色。 */
    val surface: String = "",
) {
    fun validated(): YaoTheme {
        require(id.matches(Regex("[a-z0-9][a-z0-9-]{0,47}"))) {
            "主题 id 只能含小写字母/数字/连字符: $id"
        }
        require(name.isNotBlank() && name.length <= 40) { "主题名称不能为空且不超过 40 字" }
        parseHexColor(accent) ?: throw IllegalArgumentException("强调色格式不正确（#RRGGBB）: $accent")
        if (background.isNotBlank()) {
            parseHexColor(background)
                ?: throw IllegalArgumentException("背景色格式不正确（#RRGGBB）: $background")
        }
        if (surface.isNotBlank()) {
            parseHexColor(surface)
                ?: throw IllegalArgumentException("表面色格式不正确（#RRGGBB）: $surface")
        }
        // 对比度守卫：正文色对主题背景须可读，导入低对比主题直接拒绝并说明
        val scheme = themeColorScheme(this, accentOverride = "")
        val ratio = contrastRatio(scheme.onBackground, scheme.background)
        require(ratio >= 4.5) {
            "主题「$name」正文对比度 ${"%.2f".format(ratio)}:1 低于 4.5:1，拒绝导入（换背景色）"
        }
        return copy(
            name = name.trim(),
            accent = normalizeHex(accent),
            background = if (background.isBlank()) "" else normalizeHex(background),
            surface = if (surface.isBlank()) "" else normalizeHex(surface),
        )
    }
}

/** 内置预设：深浅各 4 套（含默认蓝）。 */
val THEME_PRESETS: List<YaoTheme> = listOf(
    YaoTheme("default-light", "默认浅色", dark = false, accent = "#1D4E9E"),
    YaoTheme("paper-light", "纸面", dark = false, accent = "#8A5A2B", background = "#FAF6EF", surface = "#FFFDF8"),
    YaoTheme("mint-light", "薄荷", dark = false, accent = "#0E7A5F", background = "#F2FAF6", surface = "#FFFFFF"),
    YaoTheme("rose-light", "蔷薇", dark = false, accent = "#B03A5B", background = "#FDF4F6", surface = "#FFFFFF"),
    YaoTheme("default-dark", "默认深色", dark = true, accent = "#A8C8FF"),
    YaoTheme("midnight-dark", "午夜", dark = true, accent = "#8AB4FF", background = "#0D1220", surface = "#141B2E"),
    YaoTheme("forest-dark", "森夜", dark = true, accent = "#7FD8A8", background = "#0F1712", surface = "#16211A"),
    YaoTheme("plum-dark", "梅夜", dark = true, accent = "#E0A8FF", background = "#180F20", surface = "#22162E"),
)

/** 常用强调色色板（自定义强调色快捷选择，也可手填 #RRGGBB）。 */
val ACCENT_SWATCHES: List<String> = listOf(
    "#1D4E9E", "#0E7A5F", "#B03A5B", "#8A5A2B", "#6B3A8A",
    "#C2410C", "#0F766E", "#334155", "#A8C8FF", "#7FD8A8",
)

fun parseHexColor(raw: String): Color? {
    val value = raw.trim().removePrefix("#")
    if (!value.matches(Regex("[0-9A-Fa-f]{6}"))) return null
    val rgb = value.toLong(16)
    return Color(
        red = ((rgb shr 16) and 0xFF).toInt() / 255f,
        green = ((rgb shr 8) and 0xFF).toInt() / 255f,
        blue = (rgb and 0xFF).toInt() / 255f,
    )
}

fun normalizeHex(raw: String): String =
    "#" + raw.trim().removePrefix("#").uppercase()

/** 颜色转 #RRGGBB（导出与色板展示用）。 */
fun colorToHex(color: Color): String {
    fun channel(v: Float): Int = (v.coerceIn(0f, 1f) * 255f).toInt()
    return "#%02X%02X%02X".format(channel(color.red), channel(color.green), channel(color.blue))
}

private fun mix(a: Color, b: Color, fraction: Float): Color = Color(
    red = a.red + (b.red - a.red) * fraction,
    green = a.green + (b.green - a.green) * fraction,
    blue = a.blue + (b.blue - a.blue) * fraction,
)

/**
 * 由主题生成配色：基础深浅配色打底，强调色派生 primary 层级
 * （容器为强调色向背景混色，前景按对比度在黑白间选），
 * 背景/表面按主题覆盖并同步容器层级。
 */
fun themeColorScheme(theme: YaoTheme, accentOverride: String = ""): ColorScheme {
    val base = yaoColorScheme(theme.dark)
    val accent = parseHexColor(accentOverride) ?: parseHexColor(theme.accent) ?: base.primary
    val background = parseHexColor(theme.background) ?: base.background
    val surface = parseHexColor(theme.surface) ?: base.surface
    val onAccent = if (contrastRatio(Color.White, accent) >= contrastRatio(Color.Black, accent)) {
        Color.White
    } else {
        Color.Black
    }
    val primaryContainer = mix(accent, background, if (theme.dark) 0.72f else 0.86f)
    val onPrimaryContainer = if (
        contrastRatio(base.onBackground, primaryContainer) >= 4.5
    ) {
        base.onBackground
    } else if (theme.dark) {
        Color.White
    } else {
        Color.Black
    }
    return base.copy(
        primary = accent,
        onPrimary = onAccent,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        inversePrimary = accent,
        background = background,
        surface = surface,
        surfaceContainerLowest = mix(surface, background, 0.5f),
        surfaceContainerLow = surface,
        surfaceContainer = mix(surface, base.onBackground, if (theme.dark) 0.04f else 0.03f),
        surfaceContainerHigh = mix(surface, base.onBackground, if (theme.dark) 0.08f else 0.06f),
        surfaceContainerHighest = mix(surface, base.onBackground, if (theme.dark) 0.12f else 0.09f),
    )
}

/** 按 id 查主题：预设优先，其次自定义清单；查不到返回 null 由调用方回退并提示。 */
fun resolveTheme(id: String, custom: List<YaoTheme>): YaoTheme? =
    THEME_PRESETS.firstOrNull { it.id == id } ?: custom.firstOrNull { it.id == id }

@Serializable
data class ThemeBook(
    val customThemes: List<YaoTheme> = emptyList(),
) {
    fun validated(): ThemeBook {
        val seen = mutableSetOf<String>()
        val themes = customThemes.map { it.validated() }.filter { theme ->
            // 与预设同 id 的自定义主题拒绝，避免遮蔽内置预设
            require(theme.id !in THEME_PRESETS.map { it.id }.toSet()) {
                "自定义主题 id 与内置预设冲突: ${theme.id}"
            }
            seen.add(theme.id)
        }
        require(themes.size <= 50) { "自定义主题最多 50 套" }
        return copy(customThemes = themes)
    }
}

/** 自定义主题存储：`.yao/themes.json`，损坏备份+提示回退空清单。 */
class ThemeStore(private val file: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    @Synchronized
    fun load(): ThemeBook {
        if (!Files.exists(file)) return ThemeBook()
        return runCatching {
            json.decodeFromString<ThemeBook>(Files.readString(file)).validated()
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, LABEL, cause = error)
            ThemeBook()
        }
    }

    @Synchronized
    fun save(book: ThemeBook) {
        val valid = book.validated()
        load()
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".themes.json.tmp")
        Files.writeString(tmp, json.encodeToString(ThemeBook.serializer(), valid))
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** 导入单套主题 JSON 并合并（同 id 覆盖），返回导入后的主题。 */
    @Synchronized
    fun importTheme(jsonText: String): YaoTheme {
        val theme = parseThemeImport(jsonText)
        val book = load()
        save(book.copy(customThemes = book.customThemes.filter { it.id != theme.id } + theme))
        return theme
    }

    companion object {
        private const val LABEL = "自定义主题"
    }
}

/** 导出单套主题 JSON（可分享/备份，导入端同格式）。 */
fun exportThemeJson(theme: YaoTheme): String =
    Json { prettyPrint = true; encodeDefaults = true }
        .encodeToString(YaoTheme.serializer(), theme.validated())

/** 解析导入主题 JSON：格式/字段/对比度任一不合格显式报错。 */
fun parseThemeImport(jsonText: String): YaoTheme {
    val text = jsonText.trim()
    require(text.isNotEmpty()) { "导入内容为空，请粘贴主题 JSON" }
    require(text.length <= 20_000) { "导入内容过长（上限 20000 字）" }
    val theme = runCatching {
        Json { ignoreUnknownKeys = true }.decodeFromString<YaoTheme>(text)
    }.getOrElse { error ->
        throw IllegalArgumentException("主题 JSON 解析失败: ${error.message?.take(200)}")
    }
    return theme.validated()
}
