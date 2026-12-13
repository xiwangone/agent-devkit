package ui

import ChatSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart

/**
 * 界面状态纯逻辑：徽标映射、会话搜索/置顶排序、草稿与最近模型、
 * 模型能力徽标、审批参数可读化、会话导出。全部纯函数可单测，
 * 组合层只负责渲染与事件接线。
 */

// ---- 工具卡状态徽标 ----

enum class ToolBadgeStatus(val label: String) {
    RUNNING("运行中"),
    SUCCESS("成功"),
    FAILED("失败"),
    PENDING_APPROVAL("待审批"),
    DENIED("已拒绝"),
    INTERRUPTED("已中断"),
}

/** 工具输出是否为错误信封（error 字段非空的 JSON 对象）或显式错误文本。 */
fun toolOutputIsError(outputText: String): Boolean {
    val trimmed = outputText.trim()
    if (trimmed.isEmpty()) return false
    val parsed = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()
    if (parsed is JsonObject) {
        val error = (parsed["error"] as? JsonPrimitive)?.content
        if (!error.isNullOrBlank()) return true
    }
    return false
}

/**
 * 工具徽标映射，口径对齐移动端：已拒绝红、已中断/已打断橙（颜色见
 * [yaoStatusColors] 与组合层）。优先级：拒绝/中断终态 > 待审批 >
 * 已执行按输出判成功/失败 > 运行中。live 表示流式进行中。
 */
fun toolBadgeStatus(
    approvalState: ToolApprovalState,
    executed: Boolean,
    outputText: String,
    live: Boolean,
    executionStartedAt: Long? = null,
): ToolBadgeStatus = when {
    approvalState is ToolApprovalState.Denied -> ToolBadgeStatus.DENIED
    approvalState is ToolApprovalState.Interrupted -> ToolBadgeStatus.INTERRUPTED
    approvalState is ToolApprovalState.Pending && !executed ->
        ToolBadgeStatus.PENDING_APPROVAL
    executed && toolOutputIsError(outputText) -> ToolBadgeStatus.FAILED
    executed -> ToolBadgeStatus.SUCCESS
    // 已批准/自动且已开始执行但尚无输出：运行中；未开始且非流式也按运行中展示等待态
    live || executionStartedAt != null -> ToolBadgeStatus.RUNNING
    else -> ToolBadgeStatus.RUNNING
}

/** 已中断徽标文案：执行中被打断显示「已打断」，从未开始显示「已中断」。 */
fun interruptedLabel(executionStartedAt: Long?): String =
    if (executionStartedAt != null) "已打断" else "已中断"

/** 耗时文案：<1s 显示毫秒，<60s 显示秒（一位小数），其余分秒。 */
fun formatDurationMs(durationMs: Long?): String? {
    if (durationMs == null || durationMs < 0) return null
    return when {
        durationMs < 1_000 -> "${durationMs}ms"
        durationMs < 60_000 ->
            String.format(java.util.Locale.ROOT, "%.1fs", durationMs / 1000.0)
        else -> "${durationMs / 60_000}m${(durationMs % 60_000) / 1000}s"
    }
}

// ---- 思考卡 ----

/** 推理字数统计（按字符计，空白不计）。 */
fun reasoningCharCount(text: String): Int = text.count { !it.isWhitespace() }

// ---- 会话列表：搜索 / 置顶 / 未读 ----

/**
 * 会话过滤与排序：置顶在前（组内按更新时间倒序），其余按更新时间倒序；
 * 搜索匹配标题与消息正文，忽略大小写，空白查询返回全部。
 */
fun filterAndSortSessions(
    sessions: List<ChatSession>,
    query: String,
): List<ChatSession> {
    val q = query.trim()
    val filtered = if (q.isBlank()) {
        sessions
    } else {
        sessions.filter { session ->
            session.title.contains(q, ignoreCase = true) ||
                session.messages.any { msg ->
                    msg.parts.filterIsInstance<UIMessagePart.Text>()
                        .any { it.text.contains(q, ignoreCase = true) }
                }
        }
    }
    return filtered.sortedWith(
        compareByDescending<ChatSession> { it.pinned }
            .thenByDescending { it.updatedAt },
    )
}

/** 置顶切换：返回新列表（目标翻转 pinned，其余不变），不改原列表。 */
fun toggleSessionPinned(sessions: List<ChatSession>, id: String): List<ChatSession> =
    sessions.map { if (it.id == id) it.copy(pinned = !it.pinned) else it }

// ---- 草稿（按会话持久化） ----

const val MAX_DRAFT_CHARS = 20_000
const val MAX_DRAFT_SESSIONS = 100

/**
 * 草稿写入：空草稿删除该会话条目；单条封顶 [MAX_DRAFT_CHARS]；
 * 条目数封顶时保留最近写入的（新条目优先，旧条目按插入序淘汰）。
 */
fun putDraft(
    drafts: Map<String, String>,
    sessionId: String,
    text: String,
): Map<String, String> {
    if (sessionId.isBlank()) return drafts
    val next = LinkedHashMap(drafts)
    next.remove(sessionId)
    if (text.isNotBlank()) {
        next[sessionId] = text.take(MAX_DRAFT_CHARS)
    }
    while (next.size > MAX_DRAFT_SESSIONS) {
        next.remove(next.keys.first())
    }
    return next
}

fun draftFor(drafts: Map<String, String>, sessionId: String): String =
    drafts[sessionId].orEmpty()

// ---- 模型选择：能力徽标 / 搜索 / 最近使用 ----

enum class ModelCapabilityBadge(val label: String) { TOOL("工具"), VISION("视觉"), REASONING("推理") }

/**
 * 模型能力徽标判定：工具/推理看 abilities，视觉看输入模态含 IMAGE。
 * abilities 为空的文本模型按运行时补齐口径（工具+推理）展示，
 * 与 providers.withFilledAbilities 一致，避免徽标与实际发送不一致。
 */
fun modelCapabilityBadges(model: Model): List<ModelCapabilityBadge> {
    val abilities = model.abilities.ifEmpty {
        listOf(ModelAbility.TOOL, ModelAbility.REASONING)
    }
    val badges = mutableListOf<ModelCapabilityBadge>()
    if (ModelAbility.TOOL in abilities) badges += ModelCapabilityBadge.TOOL
    if (Modality.IMAGE in model.inputModalities) badges += ModelCapabilityBadge.VISION
    if (ModelAbility.REASONING in abilities) badges += ModelCapabilityBadge.REASONING
    return badges
}

/** 模型搜索：空白返回全部；否则按空格分词，每词都要命中 id 或显示名。 */
fun modelMatchesQuery(model: Model, query: String): Boolean {
    val keywords = query.split(Regex("\\s+")).filter { it.isNotBlank() }
    if (keywords.isEmpty()) return true
    return keywords.all { keyword ->
        model.modelId.contains(keyword, ignoreCase = true) ||
            model.displayName.contains(keyword, ignoreCase = true)
    }
}

const val MAX_RECENT_MODELS = 8

/** 最近使用键：提供商 id 与模型 id 以 | 连接（模型 id 本身可含 / 与 :）。 */
fun recentModelKey(providerId: String, modelId: String): String = "$providerId|$modelId"

fun parseRecentModelKey(key: String): Pair<String, String>? {
    val idx = key.indexOf('|')
    if (idx <= 0 || idx == key.lastIndex) return null
    return key.substring(0, idx) to key.substring(idx + 1)
}

/** 最近使用更新：新选择置顶去重，封顶 [MAX_RECENT_MODELS]。 */
fun pushRecentModel(recent: List<String>, providerId: String, modelId: String): List<String> {
    if (providerId.isBlank() || modelId.isBlank()) return recent
    val key = recentModelKey(providerId, modelId)
    return (listOf(key) + recent.filterNot { it == key }).take(MAX_RECENT_MODELS)
}

// ---- 审批弹窗：参数可读化 / 风险分级 ----

enum class ApprovalRisk(val label: String) {
    HIGH("高风险 · 每次单独确认"),
    NORMAL("常规 · 可本会话允许"),
}

fun approvalRisk(specialSingle: Boolean): ApprovalRisk =
    if (specialSingle) ApprovalRisk.HIGH else ApprovalRisk.NORMAL

private fun readableValue(element: JsonElement, depth: Int): String = when (element) {
    is JsonNull -> "（空）"
    is JsonPrimitive -> element.content
    is JsonArray -> {
        if (element.isEmpty()) "[]"
        else element.joinToString(", ", "[", "]") {
            if (depth >= 2) "…" else readableValue(it, depth + 1)
        }
    }
    is JsonObject -> {
        if (element.isEmpty()) "{}"
        else element.entries.joinToString(", ", "{", "}") { (k, v) ->
            "$k=${if (depth >= 2) "…" else readableValue(v, depth + 1)}"
        }
    }
}

/**
 * 审批参数可读化：JSON 对象逐字段「键：值」一行，长值截断并标注字数；
 * 非 JSON / 非对象回退原文截断。入参须先经遮罩再传入。
 */
fun readableApprovalParams(redactedInputJson: String, maxValueChars: Int = 200): String {
    val trimmed = redactedInputJson.trim()
    if (trimmed.isEmpty() || trimmed == "{}") return "（无参数）"
    val parsed = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()
    if (parsed !is JsonObject) return trimmed.take(500)
    if (parsed.isEmpty()) return "（无参数）"
    return parsed.entries.joinToString("\n") { (key, value) ->
        val rendered = readableValue(value, 0)
        val shown = if (rendered.length > maxValueChars) {
            rendered.take(maxValueChars) + "…（共 ${rendered.length} 字）"
        } else {
            rendered
        }
        "$key：$shown"
    }
}

// ---- 会话导出 ----

/** 会话导出 Markdown：标题、角色分节、工具调用摘要；推理不导出正文只记字数。 */
fun sessionExportMarkdown(session: ChatSession): String {
    val builder = StringBuilder()
    builder.appendLine("# ${session.title}")
    builder.appendLine()
    builder.appendLine("- 会话 id：${session.id}")
    builder.appendLine("- 更新时间：${java.time.Instant.ofEpochMilli(session.updatedAt)}")
    builder.appendLine("- 消息数：${session.messages.size}")
    for (message in session.messages) {
        val role = when (message.role) {
            MessageRole.USER -> "你"
            MessageRole.ASSISTANT -> "Yao"
            MessageRole.SYSTEM -> "系统"
            else -> message.role.name
        }
        builder.appendLine()
        builder.appendLine("## $role")
        for (part in message.parts) {
            when (part) {
                is UIMessagePart.Text -> if (part.text.isNotBlank()) {
                    builder.appendLine()
                    builder.appendLine(part.text)
                }
                is UIMessagePart.Reasoning -> {
                    builder.appendLine()
                    builder.appendLine("（思考 ${reasoningCharCount(part.reasoning)} 字，未导出正文）")
                }
                is UIMessagePart.Tool -> {
                    builder.appendLine()
                    builder.appendLine("- 工具 `${part.toolName}`：${toolCardSummary(part.toolName, part.input)}")
                }
                is UIMessagePart.Image -> {
                    builder.appendLine()
                    builder.appendLine("- 图片附件")
                }
                is UIMessagePart.Video -> {
                    builder.appendLine()
                    builder.appendLine("- 视频附件")
                }
                else -> Unit
            }
        }
    }
    return builder.toString()
}

/** 导出文件名：标题清洗非法字符并截断，空标题回退 session。 */
fun sessionExportFileName(session: ChatSession, timestampMs: Long): String {
    val cleaned = session.title.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "-")
        .trim('-').take(40).ifBlank { "session" }
    return "$cleaned-$timestampMs.md"
}

// ---- Toast / 错误横幅 ----

enum class ToastKind { INFO, SUCCESS, WARNING, ERROR }

data class ToastItem(val id: Long, val text: String, val kind: ToastKind = ToastKind.INFO)

/** Toast 队列上限：超出丢弃最旧，避免提示堆积遮挡界面。 */
const val MAX_TOASTS = 4

fun pushToast(toasts: List<ToastItem>, item: ToastItem): List<ToastItem> =
    (toasts + item).takeLast(MAX_TOASTS)

// ---- 顶栏防挤压 / 列表分页 / 长会话窗口 ----

/** 顶栏布局档位：窄窗依次收起标题与工具计数，助手/模型选择器保底可点。 */
enum class TopBarLayout { FULL, COMPACT, MINIMAL }

fun topBarLayout(widthDp: Int): TopBarLayout = when {
    widthDp >= 980 -> TopBarLayout.FULL
    widthDp >= 720 -> TopBarLayout.COMPACT
    else -> TopBarLayout.MINIMAL
}

/** 会话列表分页窗口：首屏条数与每次加载更多条数。 */
const val SESSION_PAGE_SIZE = 50

/** 分页切片：shown 条封顶到总数，负数按一页处理。 */
fun <T> pageWindow(items: List<T>, shown: Int): List<T> =
    items.take(shown.coerceAtLeast(SESSION_PAGE_SIZE).coerceAtMost(items.size))

/** 长会话消息窗口：默认只渲染最近条数，向上展开逐批放宽。 */
const val MESSAGE_WINDOW_SIZE = 200

/**
 * 消息窗口起始下标：total 条、窗口 window 条时从 max(0,total-window) 起渲染；
 * window<=0 按默认窗口。返回下标供 LazyColumn 切片且 key 保持原序号。
 */
fun messageWindowStart(total: Int, window: Int): Int {
    val effective = if (window <= 0) MESSAGE_WINDOW_SIZE else window
    return (total - effective).coerceAtLeast(0)
}

// ---- 左栏入口分组 ----

/** 左栏入口：key 与组合层 onOpen 分发一致，label 为按钮文案。 */
data class LeftRailEntry(val key: String, val label: String)

data class LeftRailGroup(val title: String, val entries: List<LeftRailEntry>)

/**
 * 左栏入口分组（对话/工作区/服务与设置）：沿用既有全部入口不丢功能，
 * MCP 入口是独立按钮组件，由组合层挂在「工作区与连接」组末尾，
 * 不在此清单内（守卫单测核对 key 全集与分组不重复）。
 */
val LEFT_RAIL_GROUPS: List<LeftRailGroup> = listOf(
    LeftRailGroup(
        "对话与助手",
        listOf(
            LeftRailEntry("assistants", "助手"),
            LeftRailEntry("knowledge", "知识库"),
            LeftRailEntry("workflow", "定时工作流"),
            LeftRailEntry("smalltools", "翻译/OCR"),
            LeftRailEntry("speech", "语音"),
        ),
    ),
    LeftRailGroup(
        "工作区与连接",
        listOf(
            LeftRailEntry("ssh", "SSH 主机"),
            LeftRailEntry("vault", "凭证库"),
            LeftRailEntry("browser", "浏览器"),
            LeftRailEntry("web", "Web 服务"),
        ),
    ),
    LeftRailGroup(
        "服务与设置",
        listOf(
            LeftRailEntry("providers", "提供商"),
            LeftRailEntry("search", "搜索"),
            LeftRailEntry("media", "媒体"),
            LeftRailEntry("oauth", "OAuth 登录"),
            LeftRailEntry("backup", "备份"),
            LeftRailEntry("usage", "用量统计"),
            LeftRailEntry("logs", "日志"),
            LeftRailEntry("release", "版本与更新"),
            LeftRailEntry("settings", "设置 (Ctrl+,)"),
        ),
    ),
)

// ---- 设置页搜索 ----

/** 设置条目目录：label 与界面文案一致，keywords 为别名/英文词。 */
data class SettingsEntry(val label: String, val keywords: String = "")

data class SettingsGroup(
    val title: String,
    val hint: String,
    val entries: List<SettingsEntry>,
)

/** 设置分组目录：标题与设置页 SettingsSection 一一对应（守卫单测核对）。 */
val SETTINGS_GROUPS: List<SettingsGroup> = listOf(
    SettingsGroup(
        "连接", "默认 API 地址、模型与密钥文件路径（不存密钥本身）",
        listOf(
            SettingsEntry("API 地址（https）", "baseUrl 接口地址 endpoint"),
            SettingsEntry("模型", "model 默认模型"),
            SettingsEntry("密钥文件路径（不存密钥本身）", "apiKey keyFile 密钥文件"),
            SettingsEntry("真实 SSE 流式", "stream 流式输出"),
        ),
    ),
    SettingsGroup(
        "权限与审批", "受限模式、电脑控制与会话级免确认，默认关",
        listOf(
            SettingsEntry("终端受限模式（拦网络命令/根外路径）", "restricted 沙箱"),
            SettingsEntry("电脑控制（UIA/截图/键鼠）", "computer 键鼠截图"),
            SettingsEntry("YOLO（会话级工具免确认）", "yolo 免确认 审批"),
            SettingsEntry("子代理并发上限（1-8，超出排队）", "subagent 并发"),
        ),
    ),
    SettingsGroup(
        "技能", ".yao/skills 下的技能开关",
        listOf(SettingsEntry("技能开关", "skill skills 技能")),
    ),
    SettingsGroup(
        "外观与输入", "主题预设、强调色、导入导出与发送快捷键",
        listOf(
            SettingsEntry("界面语言", "language locale system en 中文 日本語 한국어 Русский العربية"),
            SettingsEntry("主题", "theme 深色浅色预设"),
            SettingsEntry("强调色", "accent 颜色"),
            SettingsEntry("自定义强调色 #RRGGBB（空沿用主题）", "accent 颜色"),
            SettingsEntry("导出当前主题 JSON", "theme 导出"),
            SettingsEntry("导入主题 JSON（粘贴后点导入）", "theme 导入"),
            SettingsEntry("发送快捷键", "enter 发送 快捷键"),
        ),
    ),
    SettingsGroup(
        "浏览器", "链接打开方式与 CDP 桥（默认关）",
        listOf(
            SettingsEntry("链接打开", "browser 内置浏览器 外部"),
            SettingsEntry("CDP 桥（控制外部 Chrome，默认关）", "cdp chrome 调试"),
            SettingsEntry("CDP 调试端口", "cdp port 端口"),
        ),
    ),
    SettingsGroup(
        "默认终端", "shell 选择、启动参数、工作目录与环境变量",
        listOf(
            SettingsEntry("默认 shell", "terminal pwsh powershell cmd bash zsh"),
            SettingsEntry("WSL 发行版（可选）", "wsl linux"),
            SettingsEntry("启动参数", "terminal args"),
            SettingsEntry("工作目录（空=工作区根）", "cwd 目录"),
            SettingsEntry("环境变量（每行 KEY=VALUE）", "env 环境变量"),
        ),
    ),
    SettingsGroup(
        "发版与系统", "版本/更新/崩溃日志、首次向导、托盘与开机自启",
        listOf(
            SettingsEntry("版本与更新", "update 更新 版本"),
            SettingsEntry("重开首次向导", "onboarding 向导"),
            SettingsEntry("关闭窗口最小化到托盘（重启生效）", "tray 托盘"),
            SettingsEntry("开机自启", "autostart 自启 登录"),
            SettingsEntry("全局热键（重启生效）", "hotkey 热键 快捷键"),
            SettingsEntry("唤起窗口热键（如 ctrl+alt+y）", "hotkey 唤起"),
            SettingsEntry("快速提问热键（如 ctrl+alt+space）", "hotkey 快速提问"),
        ),
    ),
    SettingsGroup(
        "日志", "诊断与请求日志，默认关",
        listOf(
            SettingsEntry("D 级诊断日志（默认关）", "debug log 诊断"),
            SettingsEntry("请求日志（默认关，脱敏后记录）", "request log 请求"),
        ),
    ),
    SettingsGroup(
        "备份", "定时自动备份周期与保留份数",
        listOf(
            SettingsEntry("自动备份周期", "auto backup 定时"),
            SettingsEntry("保留份数", "keep 份数"),
            SettingsEntry("目录（空=.yao-backups/auto）", "backup 目录"),
            SettingsEntry("包含工作区文件", "backup 工作区"),
        ),
    ),
)

/**
 * 设置搜索过滤：空白查询返回全部分组与条目；否则按空格分词，
 * 每词都要命中分组标题/说明或条目标签/关键词（忽略大小写）。
 * 返回的分组只带命中条目（分组标题命中时带全部条目）；
 * 无命中返回空清单，界面须显式提示无结果。
 */
fun filterSettingsGroups(query: String): List<SettingsGroup> {
    val terms = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
    if (terms.isEmpty()) return SETTINGS_GROUPS
    fun matches(text: String): Boolean =
        terms.all { term -> text.contains(term, ignoreCase = true) }
    return SETTINGS_GROUPS.mapNotNull { group ->
        val groupHit = matches("${group.title} ${group.hint}")
        val hitEntries = group.entries.filter { entry ->
            matches("${group.title} ${entry.label} ${entry.keywords}")
        }
        when {
            groupHit -> group
            hitEntries.isNotEmpty() -> group.copy(entries = hitEntries)
            else -> null
        }
    }
}

/** 某设置分组在当前搜索下是否显示（标题与目录一致才认）。 */
fun settingsGroupVisible(query: String, title: String): Boolean =
    filterSettingsGroups(query).any { it.title == title }
