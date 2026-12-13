package ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 设计令牌集中定义：间距、圆角、字号层级、颜色层级只在此处取值，
 * 界面代码引用令牌而非散写字面量，深浅主题共用同一套层级语义。
 * 状态色口径与移动端对齐：已拒绝红、已中断/已打断橙。
 */
object YaoSpacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
}

object YaoRadius {
    val sm = 6.dp
    val md = 10.dp
    val lg = 14.dp
    val pill = 999.dp
}

/** 桌面布局几何：侧栏保留既有内容宽度，外扩用于表面内边距与边框。 */
object YaoLayout {
    val leftRailWidth = 236.dp
    val detailsPanelWidth = 256.dp
    val panelInset = 8.dp
    val interactionTarget = 40.dp
}

val YaoShapes = Shapes(
    extraSmall = RoundedCornerShape(YaoRadius.sm),
    small = RoundedCornerShape(YaoRadius.sm),
    medium = RoundedCornerShape(YaoRadius.md),
    large = RoundedCornerShape(YaoRadius.lg),
    extraLarge = RoundedCornerShape(YaoRadius.lg),
)

/** 字号层级：标题/正文/说明/标签四档，正文不小于 13sp 保证桌面可读性。 */
val YaoTypography = Typography(
    headlineSmall = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
    labelLarge = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium),
)

/** 状态色层级（深浅主题各一份，前景/容器成对出现，保证徽标文字对比度）。 */
data class YaoStatusColors(
    val success: Color,
    val successContainer: Color,
    val failure: Color,
    val failureContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val info: Color,
    val infoContainer: Color,
    val neutral: Color,
    val neutralContainer: Color,
)

fun yaoStatusColors(dark: Boolean): YaoStatusColors = if (dark) {
    YaoStatusColors(
        success = Color(0xFF9BD8A8), successContainer = Color(0xFF1E3A26),
        failure = Color(0xFFFFB4A8), failureContainer = Color(0xFF4A201B),
        warning = Color(0xFFFFC98A), warningContainer = Color(0xFF453012),
        info = Color(0xFFA8C8FF), infoContainer = Color(0xFF22354F),
        neutral = Color(0xFFC9C9CF), neutralContainer = Color(0xFF333338),
    )
} else {
    YaoStatusColors(
        success = Color(0xFF176B2C), successContainer = Color(0xFFD9F0DE),
        failure = Color(0xFFB3261E), failureContainer = Color(0xFFF9DEDC),
        warning = Color(0xFF8A4B00), warningContainer = Color(0xFFFBE3C2),
        info = Color(0xFF1D4E9E), infoContainer = Color(0xFFDCE9FB),
        neutral = Color(0xFF44454A), neutralContainer = Color(0xFFE6E6EA),
    )
}

/**
 * 深浅配色：正文/次级文字对背景的对比度按 WCAG 相对亮度校准，
 * 正文与次级文字均不低于 4.5:1（单测以 [contrastRatio] 断言）。
 */
fun yaoColorScheme(dark: Boolean): ColorScheme = if (dark) {
    darkColorScheme(
        primary = Color(0xFFA8C8FF),
        onPrimary = Color(0xFF0B2A52),
        primaryContainer = Color(0xFF2A4470),
        onPrimaryContainer = Color(0xFFDCE9FB),
        secondary = Color(0xFFC2C6D6),
        onSecondary = Color(0xFF2B2F3D),
        tertiary = Color(0xFFD8B4E8),
        onTertiary = Color(0xFF3D1E52),
        background = Color(0xFF141518),
        onBackground = Color(0xFFE8E8EC),
        surface = Color(0xFF1B1C20),
        onSurface = Color(0xFFE8E8EC),
        surfaceVariant = Color(0xFF2A2B31),
        onSurfaceVariant = Color(0xFFC9C9CF),
        // 容器层级必须显式给深色值：未设时 M3 默认浅紫，弹窗在深色下发白
        surfaceDim = Color(0xFF141518),
        surfaceBright = Color(0xFF2E2F36),
        surfaceContainerLowest = Color(0xFF0F1013),
        surfaceContainerLow = Color(0xFF1B1C20),
        surfaceContainer = Color(0xFF202128),
        surfaceContainerHigh = Color(0xFF26272E),
        surfaceContainerHighest = Color(0xFF2E2F36),
        inverseSurface = Color(0xFFE8E8EC),
        inverseOnSurface = Color(0xFF1B1C20),
        inversePrimary = Color(0xFF1D4E9E),
        scrim = Color(0xFF000000),
        error = Color(0xFFFFB4A8),
        onError = Color(0xFF4A201B),
        errorContainer = Color(0xFF5A2A24),
        onErrorContainer = Color(0xFFF9DEDC),
        outline = Color(0xFF8A8B93),
        outlineVariant = Color(0xFF44454A),
    )
} else {
    lightColorScheme(
        primary = Color(0xFF1D4E9E),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFDCE9FB),
        onPrimaryContainer = Color(0xFF0B2A52),
        secondary = Color(0xFF444E66),
        onSecondary = Color(0xFFFFFFFF),
        tertiary = Color(0xFF6B3A8A),
        onTertiary = Color(0xFFFFFFFF),
        background = Color(0xFFFAFAFC),
        onBackground = Color(0xFF1B1C20),
        surface = Color(0xFFFFFFFF),
        onSurface = Color(0xFF1B1C20),
        surfaceVariant = Color(0xFFE6E6EA),
        onSurfaceVariant = Color(0xFF44454A),
        surfaceDim = Color(0xFFDEDEE3),
        surfaceBright = Color(0xFFFFFFFF),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF4F4F8),
        surfaceContainer = Color(0xFFEEEFF3),
        surfaceContainerHigh = Color(0xFFE8E9EE),
        surfaceContainerHighest = Color(0xFFE2E3E9),
        inverseSurface = Color(0xFF2B2C31),
        inverseOnSurface = Color(0xFFF2F2F5),
        inversePrimary = Color(0xFFA8C8FF),
        scrim = Color(0xFF000000),
        error = Color(0xFFB3261E),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFF9DEDC),
        onErrorContainer = Color(0xFF5A1410),
        outline = Color(0xFF6E6F76),
        outlineVariant = Color(0xFFC6C7CC),
    )
}

/** WCAG 相对亮度对比度（1..21），供令牌校准与单测断言。 */
fun contrastRatio(foreground: Color, background: Color): Double {
    fun luminance(color: Color): Double {
        fun channel(value: Float): Double {
            val v = value.toDouble()
            return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(color.red) +
            0.7152 * channel(color.green) +
            0.0722 * channel(color.blue)
    }
    val a = luminance(foreground)
    val b = luminance(background)
    return (max(a, b) + 0.05) / (min(a, b) + 0.05)
}
