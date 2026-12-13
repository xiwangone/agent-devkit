package ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.URI

/**
 * 图标体系：自有绘制（色块 + 字形），不引入外部图标资源，无许可证问题。
 * 彩色只走 tint：底色为分组色低透明度，字形为分组色。
 * 工具图标 8 组配色；删除/停用/结束类一律危险红（覆盖所属组）。
 */
enum class ToolIconGroup(val label: String, val tint: Color, val glyph: String) {
    COMMS("通讯", Color(0xFF2F6FED), "✉"),
    FILE("文件", Color(0xFF2E9E5B), "▤"),
    TERMINAL("终端", Color(0xFF7C4DFF), "›_"),
    ACTION("动作", Color(0xFFF08A1D), "▶"),
    TIME("时间", Color(0xFF0FA3B1), "◷"),
    MEDIA("媒体", Color(0xFFE55A9B), "♪"),
    SYSTEM("系统", Color(0xFF7A7F87), "⚙"),
    DANGER("危险", Color(0xFFD93A3A), "✕"),
}

private val DANGER_TOOLS = setOf(
    "vault_delete", "connector_delete", "workflow_delete",
    "llama_stop", "computer_input",
)

private val GROUP_BY_PREFIX: List<Pair<String, ToolIconGroup>> = listOf(
    "ssh_" to ToolIconGroup.COMMS,
    "web_" to ToolIconGroup.COMMS,
    "browser_" to ToolIconGroup.COMMS,
    "connector_" to ToolIconGroup.COMMS,
    "mcp_" to ToolIconGroup.COMMS,
    "file_" to ToolIconGroup.FILE,
    "workspace_" to ToolIconGroup.FILE,
    "kb_search" to ToolIconGroup.TIME,
    "kb_" to ToolIconGroup.FILE,
    "skill_" to ToolIconGroup.FILE,
    "memory_" to ToolIconGroup.FILE,
    "terminal_" to ToolIconGroup.TERMINAL,
    "computer_" to ToolIconGroup.ACTION,
    "workflow_" to ToolIconGroup.TIME,
    "image_" to ToolIconGroup.MEDIA,
    "video_" to ToolIconGroup.MEDIA,
    "media_" to ToolIconGroup.MEDIA,
    "tts_" to ToolIconGroup.MEDIA,
    "asr_" to ToolIconGroup.MEDIA,
    "vault_" to ToolIconGroup.SYSTEM,
    "llama_" to ToolIconGroup.SYSTEM,
    "config_" to ToolIconGroup.SYSTEM,
    "update_provider_icon" to ToolIconGroup.SYSTEM,
    "subagent_" to ToolIconGroup.ACTION,
    "translate" to ToolIconGroup.COMMS,
    "ocr" to ToolIconGroup.MEDIA,
)

/** 工具图标分组：危险类覆盖优先，其余按前缀，未知归系统灰。 */
fun toolIconGroup(toolName: String): ToolIconGroup {
    if (toolName in DANGER_TOOLS ||
        toolName.endsWith("_delete") || toolName.endsWith("_stop") ||
        toolName.endsWith("_remove")
    ) return ToolIconGroup.DANGER
    return GROUP_BY_PREFIX.firstOrNull { toolName.startsWith(it.first) }?.second
        ?: ToolIconGroup.SYSTEM
}

@Composable
fun ToolIcon(toolName: String, sizeDp: Int = 22) {
    val group = toolIconGroup(toolName)
    Box(
        modifier = Modifier.size(sizeDp.dp)
            .background(group.tint.copy(alpha = 0.16f), RoundedCornerShape(6.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(group.glyph, color = group.tint, fontSize = (sizeDp * 0.52f).sp, fontWeight = FontWeight.Bold)
    }
}

/** 提供商品牌条目：key 为覆盖表可填值，initials 为自有绘制字形（非品牌 Logo）。 */
data class ProviderBrand(val key: String, val initials: String, val tint: Color)

val PROVIDER_BRANDS: List<ProviderBrand> = listOf(
    ProviderBrand("openai", "OA", Color(0xFF10A37F)),
    ProviderBrand("claude", "Cl", Color(0xFFD97757)),
    ProviderBrand("gemini", "Ge", Color(0xFF4285F4)),
    ProviderBrand("deepseek", "DS", Color(0xFF4D6BFE)),
    ProviderBrand("qwen", "Qw", Color(0xFF6C3CE9)),
    ProviderBrand("zhipu", "ZP", Color(0xFF3859FF)),
    ProviderBrand("moonshot", "Km", Color(0xFF111111)),
    ProviderBrand("siliconflow", "SF", Color(0xFF7C3AED)),
    ProviderBrand("openrouter", "OR", Color(0xFF6467F2)),
    ProviderBrand("grok", "Gr", Color(0xFF000000)),
    ProviderBrand("minimax", "MM", Color(0xFFE60023)),
    ProviderBrand("ollama", "Ol", Color(0xFF444444)),
    ProviderBrand("llama", "Ll", Color(0xFF8B5E34)),
    ProviderBrand("volcengine", "火", Color(0xFFFF6A00)),
    ProviderBrand("baidu", "文", Color(0xFF2932E1)),
    ProviderBrand("tencent", "腾", Color(0xFF0052D9)),
    ProviderBrand("mistral", "Mi", Color(0xFFFF7000)),
    ProviderBrand("cohere", "Co", Color(0xFF39594D)),
    ProviderBrand("perplexity", "Px", Color(0xFF20808D)),
    ProviderBrand("groq", "Gq", Color(0xFFF55036)),
    ProviderBrand("cerebras", "Cb", Color(0xFFF15A29)),
    ProviderBrand("together", "Tg", Color(0xFF0F6FFF)),
    ProviderBrand("fireworks", "Fw", Color(0xFF6722D6)),
    ProviderBrand("deepinfra", "Di", Color(0xFF5B4BDB)),
    ProviderBrand("novita", "Nv", Color(0xFF00B4A2)),
    ProviderBrand("sambanova", "Sn", Color(0xFFE31837)),
    ProviderBrand("nvidia", "NV", Color(0xFF76B900)),
    ProviderBrand("azure", "Az", Color(0xFF0078D4)),
    ProviderBrand("bedrock", "Bd", Color(0xFFFF9900)),
    ProviderBrand("meta", "Me", Color(0xFF0082FB)),
    ProviderBrand("stepfun", "阶", Color(0xFF0057FF)),
    ProviderBrand("baichuan", "百", Color(0xFFFF6A3D)),
    ProviderBrand("yi", "零", Color(0xFF003425)),
    ProviderBrand("spark", "讯", Color(0xFF1B6EF3)),
    ProviderBrand("internlm", "书", Color(0xFF2F54EB)),
    ProviderBrand("huggingface", "Hf", Color(0xFFFFD21E)),
    ProviderBrand("replicate", "Rp", Color(0xFF111111)),
    ProviderBrand("xai", "xA", Color(0xFF111111)),
    ProviderBrand("vertex", "Vx", Color(0xFF4285F4)),
    ProviderBrand("cloudflare", "Cf", Color(0xFFF48120)),
    ProviderBrand("lmstudio", "Lm", Color(0xFF6D28D9)),
    ProviderBrand("vllm", "vL", Color(0xFF0E7490)),
)

private val NAME_PATTERNS: List<Pair<Regex, String>> = listOf(
    Regex("azure", RegexOption.IGNORE_CASE) to "azure",
    Regex("bedrock", RegexOption.IGNORE_CASE) to "bedrock",
    Regex("vertex", RegexOption.IGNORE_CASE) to "vertex",
    Regex("openai|chatgpt|gpt", RegexOption.IGNORE_CASE) to "openai",
    Regex("claude|anthropic", RegexOption.IGNORE_CASE) to "claude",
    Regex("gemini|google|vertex", RegexOption.IGNORE_CASE) to "gemini",
    Regex("deepseek", RegexOption.IGNORE_CASE) to "deepseek",
    Regex("qwen|aliyun|bailian|百炼|通义", RegexOption.IGNORE_CASE) to "qwen",
    Regex("zhipu|glm|智谱", RegexOption.IGNORE_CASE) to "zhipu",
    Regex("moonshot|kimi", RegexOption.IGNORE_CASE) to "moonshot",
    Regex("siliconflow|硅基", RegexOption.IGNORE_CASE) to "siliconflow",
    Regex("openrouter", RegexOption.IGNORE_CASE) to "openrouter",
    Regex("grok|xai", RegexOption.IGNORE_CASE) to "grok",
    Regex("minimax", RegexOption.IGNORE_CASE) to "minimax",
    Regex("ollama", RegexOption.IGNORE_CASE) to "ollama",
    Regex("llama|local|本地", RegexOption.IGNORE_CASE) to "llama",
    Regex("volc|ark|火山|豆包", RegexOption.IGNORE_CASE) to "volcengine",
    Regex("baidu|ernie|文心", RegexOption.IGNORE_CASE) to "baidu",
    Regex("tencent|hunyuan|混元", RegexOption.IGNORE_CASE) to "tencent",
    Regex("mistral|codestral|mixtral", RegexOption.IGNORE_CASE) to "mistral",
    Regex("cohere|command-r", RegexOption.IGNORE_CASE) to "cohere",
    Regex("perplexity|sonar", RegexOption.IGNORE_CASE) to "perplexity",
    Regex("groq", RegexOption.IGNORE_CASE) to "groq",
    Regex("cerebras", RegexOption.IGNORE_CASE) to "cerebras",
    Regex("together", RegexOption.IGNORE_CASE) to "together",
    Regex("fireworks", RegexOption.IGNORE_CASE) to "fireworks",
    Regex("deepinfra", RegexOption.IGNORE_CASE) to "deepinfra",
    Regex("novita", RegexOption.IGNORE_CASE) to "novita",
    Regex("sambanova", RegexOption.IGNORE_CASE) to "sambanova",
    Regex("nvidia|nim", RegexOption.IGNORE_CASE) to "nvidia",
    Regex("meta|llama-api", RegexOption.IGNORE_CASE) to "meta",
    Regex("stepfun|阶跃", RegexOption.IGNORE_CASE) to "stepfun",
    Regex("baichuan|百川", RegexOption.IGNORE_CASE) to "baichuan",
    Regex("01-ai|零一|\\byi\\b", RegexOption.IGNORE_CASE) to "yi",
    Regex("spark|讯飞|星火", RegexOption.IGNORE_CASE) to "spark",
    Regex("internlm|书生", RegexOption.IGNORE_CASE) to "internlm",
    Regex("hugging|\\bhf\\b", RegexOption.IGNORE_CASE) to "huggingface",
    Regex("replicate", RegexOption.IGNORE_CASE) to "replicate",
    Regex("cloudflare|workers-ai", RegexOption.IGNORE_CASE) to "cloudflare",
    Regex("lmstudio|lm-studio", RegexOption.IGNORE_CASE) to "lmstudio",
    Regex("vllm", RegexOption.IGNORE_CASE) to "vllm",
)

private val DOMAIN_TO_BRAND: List<Pair<String, String>> = listOf(
    "openai.com" to "openai",
    "anthropic.com" to "claude",
    "googleapis.com" to "gemini",
    "deepseek.com" to "deepseek",
    "dashscope" to "qwen",
    "bigmodel.cn" to "zhipu",
    "moonshot" to "moonshot",
    "siliconflow" to "siliconflow",
    "openrouter.ai" to "openrouter",
    "x.ai" to "grok",
    "minimax" to "minimax",
    "volces.com" to "volcengine",
    "baidubce.com" to "baidu",
    "tencentcloudapi.com" to "tencent",
    "mistral.ai" to "mistral",
    "cohere" to "cohere",
    "perplexity.ai" to "perplexity",
    "groq.com" to "groq",
    "cerebras.ai" to "cerebras",
    "together" to "together",
    "fireworks.ai" to "fireworks",
    "deepinfra.com" to "deepinfra",
    "novita.ai" to "novita",
    "sambanova" to "sambanova",
    "nvidia.com" to "nvidia",
    "azure.com" to "azure",
    "amazonaws.com" to "bedrock",
    "stepfun.com" to "stepfun",
    "baichuan-ai.com" to "baichuan",
    "lingyiwanwu.com" to "yi",
    "xf-yun.com" to "spark",
    "huggingface.co" to "huggingface",
    "replicate.com" to "replicate",
    "cloudflare.com" to "cloudflare",
)

data class ProviderIconSpec(
    val brand: ProviderBrand?,
    val initials: String,
    val tint: Color,
    /** override / name / endpoint / initial */
    val source: String,
)

private fun brandByKey(key: String): ProviderBrand? =
    PROVIDER_BRANDS.firstOrNull { it.key.equals(key.trim(), ignoreCase = true) }

/**
 * 提供商图标解析，优先级：覆盖表 > 名称品牌匹配 > 端点域名兜底 > 首字母。
 * overrides 键为提供商名（不区分大小写），值为品牌 key 或自定义 1-2 字字形。
 */
fun resolveProviderIcon(
    name: String,
    baseUrl: String = "",
    overrides: Map<String, String> = emptyMap(),
): ProviderIconSpec {
    val override = overrides.entries
        .firstOrNull { it.key.equals(name.trim(), ignoreCase = true) }?.value?.trim()
    if (!override.isNullOrEmpty()) {
        brandByKey(override)?.let {
            return ProviderIconSpec(it, it.initials, it.tint, "override")
        }
        return ProviderIconSpec(null, override.take(2), Color(0xFF5B6B7A), "override")
    }
    NAME_PATTERNS.firstOrNull { it.first.containsMatchIn(name) }?.let { (_, key) ->
        brandByKey(key)?.let { return ProviderIconSpec(it, it.initials, it.tint, "name") }
    }
    val host = runCatching { URI(baseUrl.trim()).host?.lowercase() }.getOrNull().orEmpty()
    if (host.isNotEmpty()) {
        DOMAIN_TO_BRAND.firstOrNull { host.contains(it.first) }?.let { (_, key) ->
            brandByKey(key)?.let { return ProviderIconSpec(it, it.initials, it.tint, "endpoint") }
        }
    }
    val initial = name.trim().firstOrNull()?.uppercase() ?: "?"
    return ProviderIconSpec(null, initial, Color(0xFF5B6B7A), "initial")
}

@Composable
fun ProviderIcon(name: String, baseUrl: String = "", overrides: Map<String, String> = emptyMap(), sizeDp: Int = 24) {
    val spec = resolveProviderIcon(name, baseUrl, overrides)
    Box(
        modifier = Modifier.size(sizeDp.dp)
            .background(spec.tint.copy(alpha = 0.16f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(spec.initials, color = spec.tint, fontSize = (sizeDp * 0.42f).sp, fontWeight = FontWeight.Bold)
    }
}
