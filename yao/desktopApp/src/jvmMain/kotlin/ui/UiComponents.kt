package ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 界面通用组件：状态徽标、状态点、思考卡、Toast、错误横幅、
 * 空状态与加载态。颜色全部走设计令牌（[yaoStatusColors]）。
 */

enum class BadgeTone { SUCCESS, FAILURE, WARNING, INFO, NEUTRAL }

@Composable
fun badgeColors(tone: BadgeTone): Pair<Color, Color> {
    val dark = MaterialTheme.colorScheme.background.luminanceIsDark()
    val colors = yaoStatusColors(dark)
    return when (tone) {
        BadgeTone.SUCCESS -> colors.success to colors.successContainer
        BadgeTone.FAILURE -> colors.failure to colors.failureContainer
        BadgeTone.WARNING -> colors.warning to colors.warningContainer
        BadgeTone.INFO -> colors.info to colors.infoContainer
        BadgeTone.NEUTRAL -> colors.neutral to colors.neutralContainer
    }
}

/** 背景亮度粗判深浅主题，避免组件再传 dark 参数。 */
fun Color.luminanceIsDark(): Boolean =
    (0.2126 * red + 0.7152 * green + 0.0722 * blue) < 0.5

fun toolBadgeTone(status: ToolBadgeStatus): BadgeTone = when (status) {
    ToolBadgeStatus.SUCCESS -> BadgeTone.SUCCESS
    // 已拒绝红、失败红；已中断橙、待审批橙
    ToolBadgeStatus.FAILED, ToolBadgeStatus.DENIED -> BadgeTone.FAILURE
    ToolBadgeStatus.INTERRUPTED, ToolBadgeStatus.PENDING_APPROVAL -> BadgeTone.WARNING
    ToolBadgeStatus.RUNNING -> BadgeTone.INFO
}

/** 状态徽标：圆角小标签，文字与容器色成对（对比度见令牌校准）。 */
@Composable
fun StatusBadge(text: String, tone: BadgeTone, modifier: Modifier = Modifier) {
    val (foreground, container) = badgeColors(tone)
    Text(
        uiText(text),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = foreground,
        modifier = modifier
            .background(container, RoundedCornerShape(YaoRadius.pill))
            .padding(horizontal = YaoSpacing.sm, vertical = 2.dp),
    )
}

/** 开关/连接状态点：开=绿、关=灰、异常=红、进行中=蓝。 */
@Composable
fun StatusDot(active: Boolean, tone: BadgeTone? = null) {
    val resolved = tone ?: if (active) BadgeTone.SUCCESS else BadgeTone.NEUTRAL
    val (foreground, _) = badgeColors(resolved)
    Box(
        Modifier.size(8.dp).background(foreground, CircleShape),
    )
}

/** 主题色选择器：40dp 命中区、明显选中环，并向辅助技术暴露单选状态。 */
@Composable
fun AccentColorSwatch(colorHex: String, selected: Boolean, onSelect: () -> Unit) {
    val color = parseHexColor(colorHex) ?: return
    val ringColor = if (selected) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    Box(
        modifier = Modifier
            .size(YaoLayout.interactionTarget)
            .semantics(mergeDescendants = true) { contentDescription = colorHex }
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(4.dp)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = ringColor,
                shape = CircleShape,
            )
            .padding(4.dp)
            .background(color, CircleShape),
    )
}

/** 带状态点的标签（会话/提供商/尾网/Web/调试开关状态行用）。 */
@Composable
fun StatusLabel(text: String, active: Boolean, tone: BadgeTone? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        StatusDot(active, tone)
        Spacer(Modifier.width(YaoSpacing.xs))
        Text(
            uiText(text),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * 思考卡：默认折叠，展开看推理正文；流式中显示指示与实时字数，
 * 完成后显示总字数。推理正文只展示不参与复制按钮的正文复制。
 */
@Composable
fun ReasoningCard(text: String, streaming: Boolean) {
    var expanded by remember { mutableStateOf(streaming) }
    val chars = reasoningCharCount(text)
    Column(
        modifier = Modifier.fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                RoundedCornerShape(YaoRadius.md),
            )
            .padding(horizontal = YaoSpacing.md, vertical = YaoSpacing.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (streaming) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(YaoSpacing.sm))
            }
            Text(
                if (streaming) uiText("思考中…") else uiText("思考过程"),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            StatusBadge(uiTextFormat("{0} 字", chars), BadgeTone.NEUTRAL)
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) uiText("收起") else uiText("展开"))
            }
        }
        if (expanded && text.isNotBlank()) {
            SelectionContainer {
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Toast 叠层：右下角纵向堆叠，自动消失由调用方计时移除。 */
@Composable
fun ToastStack(toasts: List<ToastItem>, onDismiss: (Long) -> Unit) {
    Column(
        verticalArrangement = Arrangement.spacedBy(YaoSpacing.sm),
        modifier = Modifier.widthIn(max = 420.dp).padding(YaoSpacing.lg),
    ) {
        toasts.forEach { toast ->
            val tone = when (toast.kind) {
                ToastKind.SUCCESS -> BadgeTone.SUCCESS
                ToastKind.WARNING -> BadgeTone.WARNING
                ToastKind.ERROR -> BadgeTone.FAILURE
                ToastKind.INFO -> BadgeTone.INFO
            }
            val (foreground, container) = badgeColors(tone)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
                    .background(container, RoundedCornerShape(YaoRadius.md))
                    .padding(horizontal = YaoSpacing.md, vertical = YaoSpacing.sm),
            ) {
                Text(
                    toast.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = foreground,
                    modifier = Modifier.weight(1f).widthIn(max = 320.dp),
                )
                TextButton(onClick = { onDismiss(toast.id) }) { Text(uiText("关闭")) }
            }
        }
    }
}

/** 错误横幅：可关闭、可重试（无重试动作时只给关闭，不假装可重试）。 */
@Composable
fun ErrorBanner(message: String, onDismiss: () -> Unit, onRetry: (() -> Unit)? = null) {
    val (foreground, container) = badgeColors(BadgeTone.FAILURE)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .background(container, RoundedCornerShape(YaoRadius.md))
            .padding(horizontal = YaoSpacing.md, vertical = YaoSpacing.sm),
    ) {
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = foreground,
            modifier = Modifier.weight(1f),
        )
        if (onRetry != null) {
            TextButton(onClick = onRetry) { Text(uiText("重试")) }
        }
        TextButton(onClick = onDismiss) { Text(uiText("关闭")) }
    }
}

/** 空状态：标题 + 说明 + 可选动作，列表/聊天区无内容时统一展示。 */
@Composable
fun EmptyState(title: String, hint: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(YaoSpacing.sm),
        modifier = Modifier.fillMaxWidth().padding(YaoSpacing.xl),
    ) {
        Text(uiText(title), style = MaterialTheme.typography.titleSmall)
        Text(
            uiText(hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) { Text(uiText(actionLabel)) }
        }
    }
}

/** 加载态：转圈 + 说明文案，异步加载统一展示，不留空白。 */
@Composable
fun LoadingState(text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(YaoSpacing.sm),
        modifier = Modifier.padding(YaoSpacing.md),
    ) {
        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
        Text(
            uiText(text),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 当前是否深色（跟随主题设置时由调用方传入，此处仅系统判定兜底）。 */
@Composable
fun systemDark(): Boolean = isSystemInDarkTheme()
