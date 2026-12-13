package ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 工具调用卡片专用渲染：按类别抽摘要行（文件路径/终端命令/搜索词等），
 * 其余走通用渲染。分类与摘要为纯函数可单测；注册表须覆盖全部工具，
 * 未注册工具回退通用类别（守卫单测断言注册完整性）。
 */
enum class ToolRenderCategory(val label: String) {
    FILE("文件"),
    TERMINAL("终端"),
    SEARCH("搜索"),
    MEDIA("媒体"),
    APPROVAL("审批"),
    NETWORK("网络"),
    VAULT("凭证"),
    SYSTEM("系统"),
    GENERIC("工具"),
}

private val CATEGORY_BY_PREFIX: List<Pair<String, ToolRenderCategory>> = listOf(
    "file_" to ToolRenderCategory.FILE,
    "workspace_" to ToolRenderCategory.FILE,
    "kb_search" to ToolRenderCategory.SEARCH,
    "kb_" to ToolRenderCategory.FILE,
    "skill_" to ToolRenderCategory.FILE,
    "memory_" to ToolRenderCategory.FILE,
    "terminal_" to ToolRenderCategory.TERMINAL,
    "ssh_" to ToolRenderCategory.TERMINAL,
    "web_search" to ToolRenderCategory.SEARCH,
    "web_fetch" to ToolRenderCategory.SEARCH,
    "image_" to ToolRenderCategory.MEDIA,
    "video_" to ToolRenderCategory.MEDIA,
    "media_" to ToolRenderCategory.MEDIA,
    "tts_" to ToolRenderCategory.MEDIA,
    "asr_" to ToolRenderCategory.MEDIA,
    "vault_authorize" to ToolRenderCategory.APPROVAL,
    "connector_" to ToolRenderCategory.NETWORK,
    "browser_" to ToolRenderCategory.NETWORK,
    "mcp_" to ToolRenderCategory.NETWORK,
    "vault_" to ToolRenderCategory.VAULT,
    "computer_" to ToolRenderCategory.SYSTEM,
    "workflow_" to ToolRenderCategory.SYSTEM,
    "llama_" to ToolRenderCategory.SYSTEM,
    "config_" to ToolRenderCategory.SYSTEM,
    "update_provider_icon" to ToolRenderCategory.SYSTEM,
    "subagent_" to ToolRenderCategory.SYSTEM,
    "translate" to ToolRenderCategory.SEARCH,
    "ocr" to ToolRenderCategory.MEDIA,
)

fun toolRenderCategory(toolName: String): ToolRenderCategory =
    CATEGORY_BY_PREFIX.firstOrNull { toolName.startsWith(it.first) }?.second
        ?: ToolRenderCategory.GENERIC

private fun JsonObject?.str(vararg keys: String): String {
    if (this == null) return ""
    for (key in keys) {
        val value = (this[key] as? JsonPrimitive)?.contentOrNull
        if (!value.isNullOrBlank()) return value
    }
    return ""
}

/** 卡片摘要行：按类别取最有信息量的入参字段，取不到回退工具名。 */
fun toolCardSummary(toolName: String, input: JsonElement?): String {
    val obj = input as? JsonObject
    val summary = when (toolRenderCategory(toolName)) {
        ToolRenderCategory.FILE -> obj.str("path", "name", "file", "query")
        ToolRenderCategory.TERMINAL -> obj.str("command", "cmd", "host", "name")
        ToolRenderCategory.SEARCH -> obj.str("query", "url", "keyword", "text")
        ToolRenderCategory.MEDIA -> obj.str("prompt", "taskId", "text", "path")
        ToolRenderCategory.APPROVAL -> obj.str("credentialName", "name", "purpose")
        ToolRenderCategory.NETWORK -> obj.str("name", "url", "endpoint", "server")
        ToolRenderCategory.VAULT -> obj.str("credentialName", "name", "type")
        ToolRenderCategory.SYSTEM -> obj.str("title", "prompt", "name", "action")
        ToolRenderCategory.GENERIC -> ""
    }
    return summary.replace("\n", " ").take(120)
}

const val TOOL_CARD_FOLD_CHARS = 800
const val TOOL_CARD_FOLD_LINES = 12

fun toolCardNeedsFold(body: String): Boolean =
    body.length > TOOL_CARD_FOLD_CHARS || body.count { it == '\n' } >= TOOL_CARD_FOLD_LINES

fun foldedToolBody(body: String): String {
    val byLines = body.lines().take(TOOL_CARD_FOLD_LINES).joinToString("\n")
    return if (byLines.length > TOOL_CARD_FOLD_CHARS) byLines.take(TOOL_CARD_FOLD_CHARS) else byLines
}

/**
 * 工具卡片：图标（8 组 tint）+ 工具名 + 类别 + 状态徽标 + 耗时 +
 * 参数摘要，正文等宽字体，长结果默认折叠可展开。body 已由调用方遮罩。
 * status 口径见 [toolBadgeStatus]（已拒绝红、已中断橙）；
 * durationMs 未知（历史消息无计时）时不展示，不编造耗时。
 */
@Composable
fun ToolCard(
    toolName: String,
    summary: String,
    body: String,
    executed: Boolean,
    status: ToolBadgeStatus = if (executed) ToolBadgeStatus.SUCCESS else ToolBadgeStatus.RUNNING,
    statusLabel: String = status.label,
    durationMs: Long? = null,
) {
    val category = toolRenderCategory(toolName)
    var expanded by remember(toolName, body) { mutableStateOf(false) }
    val needsFold = toolCardNeedsFold(body)
    Column(
        modifier = Modifier.fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                RoundedCornerShape(YaoRadius.md),
            )
            .padding(horizontal = YaoSpacing.md, vertical = YaoSpacing.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ToolIcon(toolName)
            Spacer(Modifier.width(YaoSpacing.sm))
            Text(toolName, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(6.dp))
            Text(
                category.label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(YaoSpacing.sm))
            StatusBadge(statusLabel, toolBadgeTone(status))
            formatDurationMs(durationMs)?.let { duration ->
                Spacer(Modifier.width(YaoSpacing.sm))
                Text(
                    duration,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (status == ToolBadgeStatus.RUNNING) {
                Spacer(Modifier.width(YaoSpacing.sm))
                androidx.compose.material3.CircularProgressIndicator(
                    modifier = Modifier.width(14.dp),
                    strokeWidth = 2.dp,
                )
            }
        }
        if (summary.isNotBlank()) {
            Text(
                uiTextFormat("参数：{0}", summary),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        SelectionContainer {
            Text(
                if (needsFold && !expanded) foldedToolBody(body) + uiText("\n…") else body,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        if (needsFold) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) uiText("收起") else uiTextFormat("展开全部（{0} 字）", body.length))
            }
        }
    }
}

/** 入参为 JSON 字符串形态时的重载（UIMessagePart.Tool.input）；解析失败回退空摘要。 */
fun toolCardSummary(toolName: String, inputJson: String): String {
    val parsed = runCatching {
        kotlinx.serialization.json.Json.parseToJsonElement(inputJson)
    }.getOrNull()
    return toolCardSummary(toolName, parsed)
}
