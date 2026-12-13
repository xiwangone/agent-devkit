package usage

import ui.uiText
import ui.uiTextFormat

import ChatSession
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import ui.sessionExportMarkdown
import web.maskSensitiveText
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * 用量与分享：会话 token/费用/上下文占比、按日与按模型汇总、
 * Markdown/纯文本/图片导出（导出前统一遮罩密钥）。
 */

data class UsageTotals(
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
    val totalTokens: Long = 0,
    /** 提供商上报费用合计（USD）；无上报时为 null。 */
    val reportedCostUsd: Double? = null,
    /** 按模型单价估算费用（USD）；无单价信息时为 null。 */
    val estimatedCostUsd: Double? = null,
    val messageCount: Int = 0,
) {
    val costUsd: Double? get() = reportedCostUsd ?: estimatedCostUsd
    val costIsEstimate: Boolean get() = reportedCostUsd == null && estimatedCostUsd != null
}

private fun TokenUsage.total(): Long =
    (totalTokens.takeIf { it > 0 } ?: (promptTokens + completionTokens)).toLong()

/** 单条用量费用：优先提供商上报，其次模型单价估算，都没有返回 null。 */
fun usageCostUsd(usage: TokenUsage, model: Model?): Pair<Double?, Boolean> {
    usage.cost?.let { return it to false }
    val priceIn = model?.pricePromptPerToken
    val priceOut = model?.priceCompletionPerToken
    if (priceIn == null && priceOut == null) return null to true
    val cost = usage.promptTokens * (priceIn ?: 0.0) +
        usage.completionTokens * (priceOut ?: 0.0)
    return cost to true
}

fun sessionUsage(session: ChatSession, model: Model? = null): UsageTotals {
    var prompt = 0L
    var completion = 0L
    var cached = 0L
    var total = 0L
    var reported: Double? = null
    var estimated: Double? = null
    var count = 0
    session.messages.forEach { message ->
        val usage = message.usage ?: return@forEach
        count++
        prompt += usage.promptTokens
        completion += usage.completionTokens
        cached += usage.cachedTokens
        total += usage.total()
        val (cost, isEstimate) = usageCostUsd(usage, model)
        if (cost != null) {
            if (isEstimate) estimated = (estimated ?: 0.0) + cost
            else reported = (reported ?: 0.0) + cost
        }
    }
    return UsageTotals(prompt, completion, cached, total, reported, estimated, count)
}

data class UsageBucket(val key: String, val totals: UsageTotals)

/** 按日汇总（消息 createdAt 日期）；无用量消息不计。 */
fun usageByDay(sessions: List<ChatSession>): List<UsageBucket> {
    val byDay = sortedMapOf<String, MutableList<TokenUsage>>()
    sessions.forEach { session ->
        session.messages.forEach { message ->
            val usage = message.usage ?: return@forEach
            val day = message.createdAt.date.toString()
            byDay.getOrPut(day) { mutableListOf() } += usage
        }
    }
    return byDay.map { (day, usages) -> UsageBucket(day, sumUsages(usages)) }
        .sortedByDescending { it.key }
}

/** 按模型汇总（modelSnapshot 显示名/id，未知归「未知模型」）。 */
fun usageByModel(sessions: List<ChatSession>): List<UsageBucket> {
    val byModel = mutableMapOf<String, MutableList<TokenUsage>>()
    sessions.forEach { session ->
        session.messages.forEach { message ->
            val usage = message.usage ?: return@forEach
            val key = message.modelSnapshot?.displayName?.takeIf { it.isNotBlank() }
                ?: message.modelSnapshot?.modelId?.takeIf { it.isNotBlank() }
                ?: "未知模型"
            byModel.getOrPut(key) { mutableListOf() } += usage
        }
    }
    return byModel.map { (model, usages) -> UsageBucket(model, sumUsages(usages)) }
        .sortedByDescending { it.totals.totalTokens }
}

private fun sumUsages(usages: List<TokenUsage>): UsageTotals {
    var reported: Double? = null
    usages.forEach { usage ->
        usage.cost?.let { reported = (reported ?: 0.0) + it }
    }
    return UsageTotals(
        promptTokens = usages.sumOf { it.promptTokens.toLong() },
        completionTokens = usages.sumOf { it.completionTokens.toLong() },
        cachedTokens = usages.sumOf { it.cachedTokens.toLong() },
        totalTokens = usages.sumOf { it.total() },
        reportedCostUsd = reported,
        messageCount = usages.size,
    )
}

/** 上下文占比：最近一次请求的 promptTokens / 模型上下文长度；未知返回 null。 */
fun contextRatio(session: ChatSession, model: Model?): Float? {
    val contextLength = model?.contextLength?.takeIf { it > 0 } ?: return null
    val lastPrompt = session.messages.asReversed()
        .firstNotNullOfOrNull { it.lastUsage ?: it.usage }
        ?.promptTokens?.takeIf { it > 0 } ?: return null
    return (lastPrompt.toFloat() / contextLength).coerceIn(0f, 1f)
}

fun formatCostUsd(cost: Double?, isEstimate: Boolean): String = when {
    cost == null -> "费用未知（提供商未上报且无模型单价）"
    isEstimate -> "估算费用 $%.4f".format(cost)
    else -> "费用 $%.4f".format(cost)
}

/** 分享导出 Markdown（遮罩密钥）。 */
fun shareMarkdown(session: ChatSession): String =
    maskSensitiveText(sessionExportMarkdown(session))

/** 分享导出纯文本（遮罩密钥，工具只记名称）。 */
fun sharePlainText(session: ChatSession): String {
    val builder = StringBuilder()
    builder.appendLine(session.title)
    builder.appendLine()
    session.messages.forEach { message ->
        val role = when (message.role) {
            MessageRole.USER -> "你"
            MessageRole.ASSISTANT -> "Yao"
            MessageRole.SYSTEM -> "系统"
            else -> message.role.name
        }
        val texts = message.parts.mapNotNull { part ->
            when (part) {
                is UIMessagePart.Text -> part.text.takeIf { it.isNotBlank() }
                is UIMessagePart.Tool -> "[工具 ${part.toolName}]"
                is UIMessagePart.Image -> "[图片]"
                is UIMessagePart.Video -> "[视频]"
                else -> null
            }
        }
        if (texts.isNotEmpty()) {
            builder.appendLine("$role：")
            texts.forEach { builder.appendLine(it) }
            builder.appendLine()
        }
    }
    return maskSensitiveText(builder.toString())
}

/** 分享导出图片：把纯文本渲染成 PNG（行数封顶，超长截断标注）。 */
fun shareImagePng(session: ChatSession, outFile: File, maxLines: Int = 220): File {
    val text = sharePlainText(session)
    val rawLines = text.lines().flatMap { line ->
        if (line.length <= 72) listOf(line) else line.chunked(72)
    }
    val truncated = rawLines.size > maxLines
    val lines = rawLines.take(maxLines) +
        if (truncated) listOf("…（内容过长，图片导出已截断）") else emptyList()
    val width = 960
    val lineHeight = 26
    val padding = 36
    val height = padding * 2 + lines.size * lineHeight
    val image = BufferedImage(width, height.coerceAtLeast(160), BufferedImage.TYPE_INT_RGB)
    val graphics = image.createGraphics()
    try {
        graphics.color = Color(0xFF, 0xFF, 0xFF)
        graphics.fillRect(0, 0, width, image.height)
        graphics.color = Color(0x1A, 0x1A, 0x1A)
        graphics.font = Font(Font.SANS_SERIF, Font.PLAIN, 17)
        lines.forEachIndexed { index, line ->
            graphics.drawString(line, padding, padding + (index + 1) * lineHeight - 7)
        }
    } finally {
        graphics.dispose()
    }
    outFile.parentFile?.mkdirs()
    check(ImageIO.write(image, "png", outFile)) { "PNG 写入失败：$outFile" }
    return outFile
}

@Composable
fun UsageDialog(
    sessions: List<ChatSession>,
    current: ChatSession,
    model: Model?,
    onDismiss: () -> Unit,
) {
    val totals = remember(current.id, current.messages.size) { sessionUsage(current, model) }
    val ratio = remember(current.id, current.messages.size, model?.modelId) {
        contextRatio(current, model)
    }
    val byDay = remember(sessions.size) { usageByDay(sessions) }
    val byModel = remember(sessions.size) { usageByModel(sessions) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("用量统计")) },
        text = {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(uiText("当前会话"), style = MaterialTheme.typography.titleSmall)
                        Text(
                            uiTextFormat("输入 {0} · 输出 {1}", totals.promptTokens, totals.completionTokens) +
                                uiTextFormat(" · 缓存 {0} · 合计 {1} tokens", totals.cachedTokens, totals.totalTokens),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            formatCostUsd(totals.costUsd, totals.costIsEstimate),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (ratio != null) {
                            Text(
                                uiTextFormat("上下文占比 {0}%", (ratio * 100).toInt()),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            LinearProgressIndicator(
                                progress = { ratio },
                                modifier = Modifier.fillMaxWidth().height(8.dp),
                            )
                        } else {
                            Text(
                                uiText("上下文占比未知（模型未提供上下文长度或尚无用量）"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                item { Text(uiText("按模型"), style = MaterialTheme.typography.titleSmall) }
                if (byModel.isEmpty()) {
                    item { Text(uiText("暂无用量记录"), style = MaterialTheme.typography.bodySmall) }
                }
                items(byModel, key = { it.key }) { bucket ->
                    UsageRow(bucket)
                }
                item { Text(uiText("按日"), style = MaterialTheme.typography.titleSmall) }
                items(byDay, key = { it.key }) { bucket ->
                    UsageRow(bucket)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(uiText("关闭")) }
        },
    )
}

@Composable
private fun UsageRow(bucket: UsageBucket) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(bucket.key, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Text(
            uiTextFormat("{0} tokens", bucket.totals.totalTokens) +
                (bucket.totals.reportedCostUsd?.let { " · $%.4f".format(it) } ?: ""),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
