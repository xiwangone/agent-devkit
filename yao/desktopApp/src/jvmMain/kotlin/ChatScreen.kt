import ui.uiTextFormat
import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.ui.draganddrop.dragData
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import providers.selected
import providers.selectedModel
import providers.subscriptionProvider
import providers.withSelection
import providers.baseUrlOrEmpty
import ui.BadgeTone
import ui.AccentColorSwatch
import ui.EmptyState
import ui.ErrorBanner
import ui.LoadingState
import ui.MarkdownText
import ui.ProviderIcon
import ui.ReasoningCard
import ui.StatusBadge
import ui.StatusLabel
import ui.ToastItem
import ui.ToastKind
import ui.ToastStack
import ui.ToolBadgeStatus
import ui.ToolCard
import ui.ToolIcon
import ui.YaoLayout
import ui.YaoShapes
import ui.YaoSpacing
import ui.YaoTypography
import ui.uiText
import ui.approvalRisk
import ui.draftFor
import ui.LEFT_RAIL_GROUPS
import ui.filterAndSortSessions
import ui.filterSettingsGroups
import ui.settingsGroupVisible
import ui.interruptedLabel
import ui.modelCapabilityBadges
import ui.modelMatchesQuery
import ui.parseRecentModelKey
import ui.pushRecentModel
import ui.pushToast
import ui.putDraft
import ui.readableApprovalParams
import ui.MESSAGE_WINDOW_SIZE
import ui.SESSION_PAGE_SIZE
import ui.TopBarLayout
import ui.messageWindowStart
import ui.pageWindow
import ui.sessionExportFileName
import ui.topBarLayout
import ui.sessionExportMarkdown
import ui.toggleSessionPinned
import ui.toolBadgeStatus
import ui.toolCardSummary
import ui.yaoColorScheme
import yao.UserWarnings
import java.awt.Desktop
import java.io.File
import java.io.InputStream
import java.net.URI
import java.util.Base64
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 聊天界面的一行；isLive 表示是正在流式更新的助手占位，可被下一次事件替换。 */
private data class ChatLine(
    val role: String,
    val text: String,
    val isTool: Boolean = false,
    val isLive: Boolean = false,
    /** 本地媒体预览：图片内嵌显示，视频显示封面占位 + 外部播放按钮。 */
    val mediaPath: String? = null,
    val mediaIsVideo: Boolean = false,
    /** 工具卡片专用渲染字段（isTool 时有效）。 */
    val toolName: String = "",
    val toolSummary: String = "",
    val toolExecuted: Boolean = false,
    val toolStatus: ToolBadgeStatus = ToolBadgeStatus.RUNNING,
    val toolStatusLabel: String = "",
    val toolDurationMs: Long? = null,
    /** 思考卡（isReasoning 时 text 为推理正文）。 */
    val isReasoning: Boolean = false,
    /** 所属消息在会话历史中的序号（-1 为本地提示行），消息操作按此定位。 */
    val messageIndex: Int = -1,
)

/** 待确认的工具调用：UI 弹窗展示，用户点允许/拒绝后唤醒 agent 循环。 */
private class ApprovalRequest(
    val tool: UIMessagePart.Tool,
    val decision: CompletableDeferred<Boolean>,
)

/**
 * 把内核审批决策点接到 UI。分级见 approval.ApprovalPolicy：
 * 会话级工具点「本会话允许」后不再弹（YOLO 直接放行），
 * 特殊单次工具（键鼠/删除类）每次单独确认，不受会话允许与 YOLO 影响。
 */
private class ApprovalGate {
    var pending by mutableStateOf<ApprovalRequest?>(null)
        private set

    /** 「本会话允许」只绑当前会话 id，切换/新建会话即失效（内存态）。 */
    private val approvalScope = approval.SessionApprovalScope()

    val sessionAllowed: Boolean get() = approvalScope.isAllowed()

    fun bindSession(sessionId: String) = approvalScope.bind(sessionId)

    // 多子代理并发审批串行弹窗：同一时刻只挂一个待确认，其余排队，
    // 避免后到请求覆盖先到的 pending 导致先到者永远等不到决定。
    private val promptMutex = Mutex()

    suspend fun decide(tool: UIMessagePart.Tool, declaredApproval: Boolean): ToolApprovalState {
        YaoConfig.ensureLoaded()
        val decision = approval.decideApproval(
            toolName = tool.toolName,
            declaredApproval = declaredApproval,
            sessionAllowed = sessionAllowed,
            yoloMode = YaoConfig.settings.yoloMode,
        )
        if (decision == approval.ApprovalDecision.AUTO_ALLOW) return tool.approvalState
        return promptMutex.withLock {
            // 排队期间会话允许可能已被前一个弹窗打开，重新判定一次
            val recheck = approval.decideApproval(
                toolName = tool.toolName,
                declaredApproval = declaredApproval,
                sessionAllowed = sessionAllowed,
                yoloMode = YaoConfig.settings.yoloMode,
            )
            if (recheck == approval.ApprovalDecision.AUTO_ALLOW) {
                return@withLock tool.approvalState
            }
            val request = ApprovalRequest(tool, CompletableDeferred())
            pending = request
            try {
                val allowed = request.decision.await()
                if (allowed) ToolApprovalState.Approved()
                else ToolApprovalState.Denied("用户在桌面端拒绝了本次工具调用")
            } finally {
                if (pending === request) pending = null
            }
        }
    }

    fun resolve(allowed: Boolean, allowSession: Boolean = false) {
        if (allowed && allowSession) approvalScope.allowCurrent()
        pending?.decision?.complete(allowed)
    }
}

private class ChatHooks(
    private val gate: ApprovalGate,
    private val model: () -> Model,
    private val assistantOf: () -> assistant.AssistantProfile?,
) : AgentHooks {
    override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
        // 系统提示按当前助手现组：助手提示词 + 技能/记忆 + 历史系统消息，
        // 不落会话历史；切换助手下一轮即按新助手注入，历史不丢。
        val profile = assistantOf()
        val historySystem = messages.filter { it.role == MessageRole.SYSTEM }
            .map { msg ->
                msg.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n") { it.text }
            }
        // 知识库自动注入：以最近一条用户消息为检索词，片段带引用标注、封顶。
        val lastUserText = messages.lastOrNull { it.role == MessageRole.USER }
            ?.parts?.filterIsInstance<UIMessagePart.Text>()
            ?.joinToString("\n") { it.text }.orEmpty()
        val prompt = assistant.composeSystemPrompt(
            profile, YaoServices.skillMemoryPrompt(), historySystem,
            kbPrompt = YaoServices.kbPrompt(profile, lastUserText),
        )
        val rest = messages.filterNot { it.role == MessageRole.SYSTEM }
        val withSystem = if (prompt.isBlank()) {
            rest
        } else {
            listOf(
                UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text(prompt))),
            ) + rest
        }
        return StepRequest(
            withSystem,
            TextGenerationParams(
                model = model(),
                temperature = profile?.temperature,
                topP = profile?.topP,
                maxTokens = profile?.maxTokens,
            ),
        )
    }

    override suspend fun decideApproval(
        tool: UIMessagePart.Tool,
        declaredApproval: Boolean,
    ): ToolApprovalState = gate.decide(tool, declaredApproval)
}

/** 会话媒体预览的来源分类：只认 file: 本地路径与 data:image 内嵌图片。 */
enum class ChatMediaKind { LOCAL_FILE, DATA_IMAGE, OTHER }

data class ChatMediaInfo(
    val kind: ChatMediaKind,
    /** 可直接渲染/复制的短标签，永不包含 data: 原文或远程地址。 */
    val label: String,
    val mimeType: String? = null,
    val approxBytes: Long? = null,
)

/** data:image 内嵌预览的解码上限；超过只显示大小，不解码。 */
const val MAX_DATA_IMAGE_PREVIEW_BYTES: Long = 2L * 1024 * 1024

/** file: 本地图片预览的解码上限；超过只显示文件名，可打开原图。 */
const val MAX_LOCAL_IMAGE_PREVIEW_BYTES: Long = 20L * 1024 * 1024

fun isDataImageUrl(url: String): Boolean =
    url.trim().startsWith("data:image/", ignoreCase = true)

/** data:image 的近似字节数（base64 按 3/4 折算）；非 data:image 返回 null。 */
fun dataImageApproxBytes(url: String): Long? {
    if (!isDataImageUrl(url)) return null
    val trimmed = url.trim()
    val comma = trimmed.indexOf(',')
    if (comma < 0) return 0L
    val header = trimmed.substring(0, comma)
    val payload = trimmed.substring(comma + 1)
    if (!header.contains(";base64", ignoreCase = true)) {
        return payload.length.toLong()
    }
    val compact = payload.filterNot { it.isWhitespace() }
    if (compact.isEmpty()) return 0L
    val padding = compact.takeLastWhile { it == '=' }.length.coerceAtMost(2)
    return (compact.length.toLong() * 3 / 4 - padding).coerceAtLeast(0L)
}

private fun formatMediaBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024L * 1024 -> "${(bytes + 1023) / 1024} KB"
    else -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0)
}

/** 只接受 file: 本地路径（本机 host）；裸路径/远程/data: 一律返回 null。 */
fun localMediaFile(url: String): File? {
    val trimmed = url.trim()
    if (!trimmed.startsWith("file:", ignoreCase = true)) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val host = uri.host
    if (!host.isNullOrEmpty() && !host.equals("localhost", ignoreCase = true)) return null
    return runCatching { File(uri) }.getOrNull()
}

fun classifyChatMedia(url: String, isVideo: Boolean = false): ChatMediaInfo {
    val trimmed = url.trim()
    localMediaFile(trimmed)?.let { file ->
        return ChatMediaInfo(
            kind = ChatMediaKind.LOCAL_FILE,
            label = if (isVideo) "🎬 ${file.name}" else "🖼 ${file.name}",
        )
    }
    if (!isVideo && isDataImageUrl(trimmed)) {
        val bytes = dataImageApproxBytes(trimmed) ?: 0L
        val mime = trimmed.substringAfter(':').substringBefore(';')
            .substringBefore(',').lowercase().ifBlank { null }
        val subtype = mime?.substringAfter('/', "")?.ifBlank { null }
        return ChatMediaInfo(
            kind = ChatMediaKind.DATA_IMAGE,
            label = "🖼 图片 ${formatMediaBytes(bytes)}" +
                (subtype?.let { "（$it）" } ?: ""),
            mimeType = mime,
            approxBytes = bytes,
        )
    }
    return ChatMediaInfo(
        kind = ChatMediaKind.OTHER,
        label = if (isVideo) {
            "🎬 视频（仅支持 file: 本地路径打开）"
        } else {
            "🖼 图片（仅支持 file: 本地路径与内嵌图片预览）"
        },
    )
}

/** 媒体行的短标签（复制按钮也用它，避免把数 MB 的 data: 原文进剪贴板）。 */
fun chatMediaLabel(url: String, isVideo: Boolean = false): String =
    classifyChatMedia(url, isVideo).label

/** 把一条内核消息渲染成界面行；live=true 表示流式占位，可被后续事件替换。 */
private fun linesOf(
    message: UIMessage,
    live: Boolean,
    messageIndex: Int = -1,
    toolDurations: Map<String, Long> = emptyMap(),
): List<ChatLine> {
    val roleLabel = when (message.role) {
        MessageRole.USER -> "你"
        MessageRole.ASSISTANT -> "Yao"
        else -> message.role.name
    }
    return message.parts.flatMap { part ->
        when (part) {
            is UIMessagePart.Text ->
                if (part.text.isBlank()) emptyList()
                else listOf(
                    ChatLine(roleLabel, part.text, isLive = live, messageIndex = messageIndex),
                )
            is UIMessagePart.Reasoning ->
                if (part.reasoning.isBlank() && !live) emptyList()
                else listOf(
                    ChatLine(
                        "思考", part.reasoning, isLive = live,
                        isReasoning = true, messageIndex = messageIndex,
                    ),
                )
            is UIMessagePart.Tool -> {
                val result = part.output.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n") { it.text }.take(4000)
                val mediaLines = part.output.mapNotNull { out ->
                    when (out) {
                        is UIMessagePart.Image -> ChatLine(
                            "媒体", chatMediaLabel(out.url), isLive = live,
                            mediaPath = out.url, mediaIsVideo = false, messageIndex = messageIndex,
                        )
                        is UIMessagePart.Video -> ChatLine(
                            "媒体", chatMediaLabel(out.url, isVideo = true), isLive = live,
                            mediaPath = out.url, mediaIsVideo = true, messageIndex = messageIndex,
                        )
                        else -> null
                    }
                }
                val status = toolBadgeStatus(
                    approvalState = part.approvalState,
                    executed = part.isExecuted,
                    outputText = result,
                    live = live,
                    executionStartedAt = part.executionStartedAt,
                )
                listOf(
                    ChatLine(
                        "工具 ${part.toolName}",
                        "输入 ${redactToolInput(part.toolName, part.input)}\n" + if (part.isExecuted) "结果 $result" else "(等待执行)",
                        isTool = true,
                        isLive = live,
                        toolName = part.toolName,
                        toolSummary = toolCardSummary(part.toolName, part.input),
                        toolExecuted = part.isExecuted,
                        toolStatus = status,
                        toolStatusLabel = if (status == ToolBadgeStatus.INTERRUPTED) {
                            interruptedLabel(part.executionStartedAt)
                        } else {
                            status.label
                        },
                        toolDurationMs = toolDurations[part.toolCallId],
                        messageIndex = messageIndex,
                    ),
                ) + mediaLines
            }
            is UIMessagePart.Image -> listOf(
                ChatLine(
                    roleLabel, chatMediaLabel(part.url),
                    isLive = live, mediaPath = part.url, messageIndex = messageIndex,
                ),
            )
            is UIMessagePart.Video -> listOf(
                ChatLine(
                    roleLabel, chatMediaLabel(part.url, isVideo = true),
                    isLive = live, mediaPath = part.url, mediaIsVideo = true,
                    messageIndex = messageIndex,
                ),
            )
            else -> emptyList()
        }
    }
}

/** 终端面板历史：从会话消息里抽 terminal_exec 的入参与输出（已遮罩展示）。 */
private fun terminalHistory(session: ChatSession): List<String> =
    session.messages.flatMap { it.parts }
        .filterIsInstance<UIMessagePart.Tool>()
        .filter { it.toolName == "terminal_exec" }
        .map { part ->
            val out = part.output.filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
            "$ ${redactToolInput(part.toolName, part.input)}\n$out"
        }

private const val MAX_ATTACHMENT_BYTES = 50L * 1024 * 1024

/** 拖拽附件落工作区 attachments/<会话>/，同名加后缀；返回相对路径，失败抛错由 UI 显式展示。 */
fun copyAttachment(source: File, workspaceRoot: java.nio.file.Path, sessionId: String): String {
    require(source.isFile) { "不是文件: ${source.name}" }
    require(source.length() <= MAX_ATTACHMENT_BYTES) { "附件超过 50MB: ${source.name}" }
    val dir = workspaceRoot.resolve("attachments").resolve(sessionId)
    Files.createDirectories(dir)
    var target = dir.resolve(source.name)
    var n = 1
    while (Files.exists(target)) {
        val base = source.nameWithoutExtension
        val ext = source.extension.let { if (it.isEmpty()) "" else ".$it" }
        target = dir.resolve("$base-$n$ext"); n++
    }
    Files.copy(source.toPath(), target, StandardCopyOption.COPY_ATTRIBUTES)
    return workspaceRoot.relativize(target).joinToString("/")
}

/**
 * 剪贴板图片落盘为附件：含图片数据时写 PNG 到 attachments/<会话>/，
 * 返回工作区相对路径；无图片返回 null（调用方走默认文本粘贴）。
 */
fun pasteClipboardImageAsAttachment(sessionId: String): String? {
    val clipboard = java.awt.Toolkit.getDefaultToolkit().systemClipboard
    val hasImage = runCatching {
        clipboard.isDataFlavorAvailable(java.awt.datatransfer.DataFlavor.imageFlavor)
    }.getOrDefault(false)
    val hasText = runCatching {
        clipboard.isDataFlavorAvailable(java.awt.datatransfer.DataFlavor.stringFlavor)
    }.getOrDefault(false)
    if (!ui.shouldAttachPastedImage(hasImage, hasText)) return null
    val image = clipboard.getData(java.awt.datatransfer.DataFlavor.imageFlavor)
        as? java.awt.Image ?: return null
    val width = image.getWidth(null)
    val height = image.getHeight(null)
    require(width > 0 && height > 0) { "剪贴板图片尺寸不可用" }
    val buffered = java.awt.image.BufferedImage(
        width, height, java.awt.image.BufferedImage.TYPE_INT_ARGB,
    )
    val graphics = buffered.createGraphics()
    try {
        graphics.drawImage(image, 0, 0, null)
    } finally {
        graphics.dispose()
    }
    val root = FileSystemWorkspaceIO.defaultRoot()
    val dir = root.resolve("attachments").resolve(sessionId)
    Files.createDirectories(dir)
    var sequence = 0
    var target = dir.resolve(ui.pastedImageFileName(System.currentTimeMillis(), sequence))
    while (Files.exists(target)) {
        sequence += 1
        target = dir.resolve(ui.pastedImageFileName(System.currentTimeMillis(), sequence))
    }
    check(javax.imageio.ImageIO.write(buffered, "png", target.toFile())) {
        "PNG 编码失败"
    }
    require(Files.size(target) <= MAX_ATTACHMENT_BYTES) {
        Files.deleteIfExists(target)
        "粘贴图片超过 50MB"
    }
    return root.relativize(target).joinToString("/")
}

/**
 * 桌面聊天界面：左会话栏 + 中聊天区 + 右详情栏（三栏可折叠），
 * 底部终端面板（terminal_exec 历史），Markdown 渲染，拖拽附件，
 * 键盘快捷键（Ctrl+N 新建 / Ctrl+K 搜索 / Ctrl+Tab 切换 / Ctrl+, 设置 /
 * Ctrl+` 终端 / Ctrl+B 左栏 / Ctrl+Shift+B 右栏）。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ChatScreen(newSessionSignal: Int = 0, quickAskSignal: Int = 0, quickAskText: String = "") {
    YaoConfig.ensureLoaded()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val sessionStore = remember { SessionStore.default() }
    val sessions = remember {
        mutableStateListOf<ChatSession>().apply {
            addAll(sessionStore.load().sortedByDescending { it.updatedAt })
            if (isEmpty()) add(ChatSession())
        }
    }
    var currentId by remember { mutableStateOf(sessions.first().id) }
    val lines = remember { mutableStateListOf<ChatLine>() }
    val attachments = remember { mutableStateListOf<String>() }
    var input by remember {
        mutableStateOf(draftFor(YaoConfig.settings.drafts, sessions.first().id))
    }
    val toasts = remember { mutableStateListOf<ToastItem>() }
    var toastSeq by remember { mutableStateOf(0L) }
    var errorBanner by remember { mutableStateOf<String?>(null) }
    var lastFailedText by remember { mutableStateOf<String?>(null) }
    /** 编辑重发：非空表示发送时截断到该消息序号之前（原消息及其后内容被替换）。 */
    var editFromIndex by remember { mutableStateOf<Int?>(null) }
    var modelSearch by remember { mutableStateOf("") }
    var webRunning by remember { mutableStateOf(false) }
    var tailnetState by remember { mutableStateOf("STOPPED") }
    /** 工具耗时计时（本轮流式内实测；历史消息无计时不展示）。 */
    val toolStartedAt = remember { mutableMapOf<String, Long>() }
    val toolDurations = remember { mutableMapOf<String, Long>() }
    var busy by remember { mutableStateOf(false) }
    var sendJob by remember { mutableStateOf<Job?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<ChatSession?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var showSshHosts by remember { mutableStateOf(false) }
    var showVault by remember { mutableStateOf(false) }
    var showProviders by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var showMedia by remember { mutableStateOf(false) }
    var showBackup by remember { mutableStateOf(false) }
    var showWeb by remember { mutableStateOf(false) }
    var showSpeech by remember { mutableStateOf(false) }
    var showOAuth by remember { mutableStateOf(false) }
    var showWorkflow by remember { mutableStateOf(false) }
    var showModelMenu by remember { mutableStateOf(false) }
    var showAssistants by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }
    var showKnowledge by remember { mutableStateOf(false) }
    var showBrowser by remember { mutableStateOf(false) }
    var browserUrl by remember { mutableStateOf("about:blank") }
    var showUsage by remember { mutableStateOf(false) }
    var showSmallTools by remember { mutableStateOf(false) }
    var showRelease by remember { mutableStateOf(false) }
    // 首次启动向导：无配置且未完成/跳过时强制弹，跳过后不再弹（设置可重开）。
    var showOnboarding by remember {
        mutableStateOf(
            release.shouldShowOnboarding(
                YaoConfig.settings.onboardingDone,
                release.hasExistingConfig(),
            ),
        )
    }
    var sidebarTab by remember {
        mutableStateOf(workspace.SidebarTab.fromKey(YaoConfig.settings.workspaceSidebarTab))
    }
    var showAssistantMenu by remember { mutableStateOf(false) }
    var assistantVersion by remember { mutableStateOf(0) }
    var providerVersion by remember { mutableStateOf(0) }
    var settingsVersion by remember { mutableStateOf(0) }
    var leftVisible by remember { mutableStateOf(YaoConfig.settings.leftPanelVisible) }
    var rightVisible by remember { mutableStateOf(YaoConfig.settings.rightPanelVisible) }
    var terminalVisible by remember { mutableStateOf(YaoConfig.settings.terminalPanelVisible) }
    var dragOver by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    /** 长会话消息窗口：默认渲染最近 MESSAGE_WINDOW_SIZE 行，向上展开放宽。 */
    var messageWindow by remember { mutableStateOf(MESSAGE_WINDOW_SIZE) }
    val searchFocus = remember { FocusRequester() }
    val inputFocus = remember { FocusRequester() }

    /** Toast 统一入口：信息/成功/警告/错误同走右下角叠层，3.5 秒自动消失。 */
    fun showToast(text: String, kind: ToastKind = ToastKind.INFO) {
        toastSeq += 1
        val item = ToastItem(toastSeq, text, kind)
        val next = pushToast(toasts.toList(), item)
        toasts.clear(); toasts.addAll(next)
        scope.launch {
            delay(3_500)
            toasts.removeAll { it.id == item.id }
        }
    }

    fun saveUiPrefs() {
        runCatching {
            YaoConfig.updateSettings(
                YaoConfig.settings.copy(
                    leftPanelVisible = leftVisible,
                    rightPanelVisible = rightVisible,
                    terminalPanelVisible = terminalVisible,
                    workspaceSidebarTab = sidebarTab.key,
                ),
            )
        }.onFailure { showToast("界面偏好保存失败: ${it.message}", ToastKind.WARNING) }
    }

    /** 草稿按会话持久化（防抖在组合层调用处）；保存失败显式提示不静默。 */
    fun persistDraft(sessionId: String, text: String) {
        runCatching {
            YaoConfig.updateSettings(
                YaoConfig.settings.copy(
                    drafts = putDraft(YaoConfig.settings.drafts, sessionId, text),
                ),
            )
        }.onFailure { showToast("草稿保存失败: ${it.message}", ToastKind.WARNING) }
    }

    fun loadDraft(sessionId: String) {
        input = draftFor(YaoConfig.settings.drafts, sessionId)
        editFromIndex = null
    }

    fun currentSetting(): ProviderSetting? {
        providerVersion // 依赖：提供商变更后重读
        return YaoServices.providerBook().selected()
    }

    fun currentAssistant(): assistant.AssistantProfile? {
        assistantVersion // 依赖：助手变更后重读
        val boundId = sessions.firstOrNull { it.id == currentId }?.assistantId ?: ""
        return YaoServices.assistantStore.load().resolve(boundId)
    }

    /** 有效提供商：助手指定了默认提供商且存在时用它，否则当前选中。 */
    fun effectiveSetting(): ProviderSetting? {
        val book = YaoServices.providerBook()
        val profile = currentAssistant()
        val byAssistant = profile?.defaultProviderId?.takeIf { it.isNotBlank() }
            ?.let { pid -> book.providers.firstOrNull { it.id.toString() == pid && it.enabled } }
        return byAssistant ?: book.selected()
    }

    fun currentModel(): Model {
        val book = YaoServices.providerBook()
        val setting = effectiveSetting()
        val profile = currentAssistant()
        // 助手默认模型在有效提供商里找得到才用，找不到回退选中模型并保留可见性
        val byAssistant = profile?.defaultModelId?.takeIf { it.isNotBlank() }
            ?.let { mid -> setting?.models?.firstOrNull { it.modelId == mid } }
        return byAssistant
            ?: setting?.let { book.selectedModel(it) }
            ?: providers.defaultChatModel(YaoConfig.modelId)
    }

    val gate = remember { ApprovalGate().apply { bindSession(sessions.first().id) } }
    val hooks = remember {
        ChatHooks(gate, model = { currentModel() }, assistantOf = { currentAssistant() })
    }
    // 工具清单懒加载：装配全部工具（含 MCP/媒体等重模块）放 IO 线程，
    // 首帧不阻塞；加载完成前右栏显示空清单，发送时现装配不受影响。
    var toolNames by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        toolNames = withContext(Dispatchers.IO) {
            runCatching { loadAgentTools().map { it.name } }
                .getOrElse { error ->
                    showToast("工具清单加载失败: ${error.message}", ToastKind.ERROR)
                    emptyList()
                }
        }
    }

    // 子代理接线：审批走同一审批门（分级一致），工具子集受助手停用清单约束
    val subagentTasks by YaoServices.subagentManager.tasks.collectAsState()
    DisposableEffect(gate) {
        YaoServices.subagentManager.approvalDecider = { tool, declared ->
            gate.decide(tool, declared)
        }
        YaoServices.subagentManager.toolEnabled = { name ->
            currentAssistant()?.toolEnabled(name) ?: true
        }
        onDispose {
            YaoServices.subagentManager.approvalDecider = null
        }
    }

    fun current(): ChatSession = sessions.first { it.id == currentId }

    /** 切当前会话的唯一入口：同步重置「本会话允许」作用域，不跨会话泄漏。 */
    fun setCurrent(id: String) {
        currentId = id
        gate.bindSession(id)
    }

    fun rebuildLines() {
        messageWindow = MESSAGE_WINDOW_SIZE
        lines.clear()
        current().messages.forEachIndexed { index, message ->
            lines.addAll(linesOf(message, live = false, messageIndex = index, toolDurations = toolDurations))
        }
    }

    fun persist() = sessionStore.save(sessions.toList())

    fun switchTo(id: String) {
        if (busy || id == currentId) return
        persistDraft(currentId, input)
        setCurrent(id)
        attachments.clear()
        val idx = sessions.indexOfFirst { it.id == id }
        if (idx >= 0 && sessions[idx].unread) {
            sessions[idx] = sessions[idx].copy(unread = false)
            persist()
        }
        loadDraft(id)
        rebuildLines()
    }

    fun togglePin(id: String) {
        val next = toggleSessionPinned(sessions.toList(), id)
        sessions.clear(); sessions.addAll(next)
        persist()
        val pinned = next.firstOrNull { it.id == id }?.pinned == true
        showToast(if (pinned) "已置顶会话" else "已取消置顶", ToastKind.SUCCESS)
    }

    /** 会话导出 Markdown 到工作区 exports/，结果以 Toast 明示路径。 */
    fun exportSession(session: ChatSession) {
        runCatching {
            val dir = FileSystemWorkspaceIO.defaultRoot().resolve("exports")
            Files.createDirectories(dir)
            val file = dir.resolve(
                sessionExportFileName(session, System.currentTimeMillis()),
            )
            Files.writeString(file, sessionExportMarkdown(session))
            file
        }.onSuccess { showToast("已导出到 $it", ToastKind.SUCCESS) }
            .onFailure { showToast("导出失败: ${it.message}", ToastKind.ERROR) }
    }

    /** 分享导出：Markdown/纯文本/图片，统一遮罩后落 exports/。 */
    fun shareSession(session: ChatSession, format: String) {
        runCatching {
            val dir = FileSystemWorkspaceIO.defaultRoot().resolve("exports")
            Files.createDirectories(dir)
            val stamp = System.currentTimeMillis()
            val base = sessionExportFileName(session, stamp).removeSuffix(".md")
            when (format) {
                "text" -> dir.resolve("$base.txt").also {
                    Files.writeString(it, usage.sharePlainText(session))
                }
                "image" -> usage.shareImagePng(session, dir.resolve("$base.png").toFile()).toPath()
                else -> dir.resolve("$base.md").also {
                    Files.writeString(it, usage.shareMarkdown(session))
                }
            }
        }.onSuccess { showToast("已导出到 $it", ToastKind.SUCCESS) }
            .onFailure { showToast("导出失败: ${it.message}", ToastKind.ERROR) }
    }

    /** 单会话导出 JSON（遮罩版）到工作区 exports/。 */
    fun exportSessionJson(session: ChatSession) {
        runCatching {
            val dir = FileSystemWorkspaceIO.defaultRoot().resolve("exports")
            Files.createDirectories(dir)
            val file = dir.resolve(
                sessionJsonExportFileName(session, System.currentTimeMillis()),
            )
            Files.writeString(file, exportSessionJsonText(session))
            file
        }.onSuccess { showToast("已导出会话 JSON（遮罩版）到 $it", ToastKind.SUCCESS) }
            .onFailure { showToast("导出失败: ${it.message}", ToastKind.ERROR) }
    }

    /** 批量导出（全部/选中）一个 JSON 包（遮罩版）到 exports/。 */
    fun exportSessionsJson(selected: List<ChatSession>) {
        if (selected.isEmpty()) {
            showToast("没有选中的会话，未导出", ToastKind.WARNING)
            return
        }
        runCatching {
            val dir = FileSystemWorkspaceIO.defaultRoot().resolve("exports")
            Files.createDirectories(dir)
            val file = dir.resolve(
                sessionsExportFileName(selected.size, System.currentTimeMillis()),
            )
            Files.writeString(file, exportSessionsJsonText(selected))
            file
        }.onSuccess {
            showToast("已批量导出 ${selected.size} 个会话（遮罩版）到 $it", ToastKind.SUCCESS)
        }.onFailure { showToast("批量导出失败: ${it.message}", ToastKind.ERROR) }
    }

    /** 导入会话 JSON：系统文件选择 → 全量校验 → 合并落盘；损坏显式报错不留半成品。 */
    fun importSessionsJson() {
        if (busy) return
        val dialog = java.awt.FileDialog(
            null as java.awt.Frame?, "导入会话 JSON", java.awt.FileDialog.LOAD,
        )
        dialog.isVisible = true
        val dir = dialog.directory ?: return
        val name = dialog.file ?: return
        val source = java.io.File(dir, name).toPath()
        runCatching {
            val text = Files.readString(source)
            val result = importSessionsJsonText(text, sessions.map { it.id }.toSet())
            // 校验全过才动现有清单；落盘失败回滚内存清单。
            val before = sessions.toList()
            try {
                sessions.addAll(0, result.sessions)
                persist()
            } catch (error: Exception) {
                sessions.clear(); sessions.addAll(before)
                throw error
            }
            result
        }.onSuccess { result ->
            val noteText = if (result.notes.isEmpty()) "" else "；" + result.notes.joinToString("；")
            showToast("已导入 ${result.sessions.size} 个会话$noteText", ToastKind.SUCCESS)
        }.onFailure { error ->
            showToast("导入失败，未添加任何会话: ${error.message}", ToastKind.ERROR)
        }
    }

    fun cycleSession(delta: Int) {
        if (busy || sessions.size < 2) return
        val idx = sessions.indexOfFirst { it.id == currentId }
        val next = sessions[(idx + delta).mod(sessions.size)]
        switchTo(next.id)
    }

    fun newSession() {
        if (busy) return
        persistDraft(currentId, input)
        // 新会话继承当前会话的助手绑定（无则默认助手）
        val session = ChatSession(
            assistantId = currentAssistant()?.id ?: "",
        )
        sessions.add(0, session)
        setCurrent(session.id)
        attachments.clear()
        loadDraft(session.id)
        rebuildLines()
        persist()
    }

    // 托盘「新会话」信号：主窗口隐藏时也能新建并切过去。
    LaunchedEffect(newSessionSignal) {
        if (newSessionSignal > 0) newSession()
    }


    fun deleteSession(id: String) {
        if (busy) return
        sessions.removeAll { it.id == id }
        persistDraft(id, "")
        if (sessions.isEmpty()) sessions.add(ChatSession())
        if (currentId == id) {
            setCurrent(sessions.first().id)
            attachments.clear()
            loadDraft(currentId)
            rebuildLines()
        }
        persist()
        showToast("已删除会话", ToastKind.SUCCESS)
    }

    fun openLink(url: String) {
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null || uri.scheme !in setOf("http", "https")) {
            showToast("链接已拦截（只打开 http/https）: $url", ToastKind.WARNING)
            return
        }
        if (YaoConfig.settings.browserOpenMode == "embedded") {
            browserUrl = url
            showBrowser = true
        } else {
            runCatching { Desktop.getDesktop().browse(uri) }
                .onFailure { showToast("打开链接失败: ${it.message}", ToastKind.ERROR) }
        }
    }

    fun attachFiles(files: List<File>) {
        val root = FileSystemWorkspaceIO.defaultRoot()
        files.forEach { file ->
            runCatching { copyAttachment(file, root, currentId) }
                .onSuccess { attachments += it }
                .onFailure { showToast("附件添加失败: ${it.message}", ToastKind.ERROR) }
        }
    }

    remember { rebuildLines(); true }

    LaunchedEffect(Unit) {
        while (true) {
            UserWarnings.drain().forEach { warning ->
                showToast(warning, ToastKind.WARNING)
            }
            webRunning = runCatching { web.WebServiceHolder.server.isRunning }
                .onFailure { error ->
                    UserWarnings.postOnce(
                        "web-status-probe",
                        "⚠️ Web 服务状态读取失败，界面状态可能不准: ${error.message}",
                    )
                }.getOrDefault(false)
            tailnetState = runCatching { YaoServices.tailnetBridge.status.state.name }
                .onFailure { error ->
                    UserWarnings.postOnce(
                        "tailnet-status-probe",
                        "⚠️ 尾网状态读取失败，界面状态可能不准: ${error.message}",
                    )
                }.getOrDefault("UNKNOWN")
            delay(1_000)
        }
    }

    // 草稿防抖落盘：输入停顿 600ms 后按当前会话持久化。
    LaunchedEffect(input, currentId) {
        delay(600)
        if (!busy) persistDraft(currentId, input)
    }

    fun renderLive(message: UIMessage) {
        // 工具耗时实测：首次见到未执行工具记起点，见到输出记耗时。
        val now = System.currentTimeMillis()
        message.parts.filterIsInstance<UIMessagePart.Tool>().forEach { tool ->
            if (!tool.isExecuted) {
                toolStartedAt.putIfAbsent(tool.toolCallId, tool.executionStartedAt ?: now)
            } else if (tool.toolCallId !in toolDurations) {
                val started = toolStartedAt[tool.toolCallId] ?: tool.executionStartedAt
                if (started != null) {
                    toolDurations[tool.toolCallId] = (now - started).coerceAtLeast(0)
                }
            }
        }
        while (lines.lastOrNull()?.isLive == true) lines.removeAt(lines.lastIndex)
        val liveIndex = current().messages.size + 1
        lines.addAll(
            linesOf(message, live = true, messageIndex = liveIndex, toolDurations = toolDurations),
        )
    }

    fun freezeLines() {
        val frozen = lines.map { if (it.isLive) it.copy(isLive = false) else it }
        lines.clear(); lines.addAll(frozen)
    }

    fun stopGeneration() {
        gate.resolve(false)
        sendJob?.cancel()
    }

    /**
     * 发送一轮。historyOverride 非空时以它为历史（重新生成/编辑重发
     * 截断后的历史），完成时会话消息整体替换为 historyOverride+本轮；
     * 普通发送以当前会话消息为历史。失败进错误横幅可重试（保留原文）。
     */
    fun send(
        textOverride: String? = null,
        historyOverride: List<UIMessage>? = null,
    ) {
        val text = (textOverride ?: input).trim()
        if ((text.isBlank() && attachments.isEmpty()) || busy) return
        // 订阅未登录/未拉模型：显式拦截并保留输入，不发请求、不回退 API key。
        effectiveSetting()?.let { setting ->
            val oauthProvider = setting.subscriptionProvider() ?: return@let
            if (!YaoServices.oauthTokenProvider.isLoggedIn(oauthProvider)) {
                errorBanner = "尚未登录 ${setting.name}，请先完成 OAuth 登录；本次请求未发送"
                showOAuth = true
                return
            }
            if (setting.models.isEmpty()) {
                errorBanner = "${setting.name} 尚未拉取订阅模型清单，请在模型菜单或「OAuth 登录」里拉取"
                return
            }
        }
        val attachNote = if (attachments.isEmpty() || textOverride != null) "" else
            "\n\n[附件已落工作区，可用 file_read 读取]\n" +
                attachments.joinToString("\n") { "- $it" }
        // @文件引用：存在的工作区相对路径附引用说明，不存在的明示不假装已引用
        val atRefs = if (textOverride != null) emptyList() else ui.extractAtReferences(text)
        val atNote = if (atRefs.isEmpty()) "" else {
            val root = FileSystemWorkspaceIO.defaultRoot()
            val existing = atRefs.filter { Files.isRegularFile(root.resolve(it)) }
            val missing = atRefs - existing.toSet()
            buildString {
                if (existing.isNotEmpty()) {
                    append("\n\n[@引用的工作区文件，可用 file_read 读取]\n")
                    append(existing.joinToString("\n") { "- $it" })
                }
                if (missing.isNotEmpty()) {
                    append("\n\n[@引用未找到文件: ${missing.joinToString()}]")
                }
            }
        }
        val fullText = text + attachNote + atNote
        val history = historyOverride ?: current().messages
        if (historyOverride != null) {
            // 截断先落会话并重建界面行，避免旧回复与新一轮并存误读。
            val idx = sessions.indexOfFirst { it.id == currentId }
            if (idx >= 0) {
                sessions[idx] = sessions[idx].copy(messages = history)
                persist()
            }
            rebuildLines()
        }
        if (textOverride == null) {
            input = ""
            persistDraft(currentId, "")
            editFromIndex = null
        }
        attachments.clear()
        errorBanner = null
        lines += ChatLine("你", fullText, messageIndex = history.size)
        busy = true
        val sessionId = currentId
        sendJob = scope.launch {
            try {
                val userMessage = UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text(fullText)),
                )
                val setting = effectiveSetting()
                    ?: error("尚未配置提供商，请先在「提供商」里新增")
                val request = AgentRequest(
                    provider = YaoServices.providerManagerFor(setting).getProviderByType(setting),
                    providerSetting = setting,
                    messages = history + userMessage,
                    tools = loadAgentTools().filter { tool ->
                        currentAssistant()?.toolEnabled(tool.name) ?: true
                    },
                    stream = true,
                    maxSteps = 8,
                )
                var finalMessage: UIMessage? = null
                runAgent(request, hooks).collect { event ->
                    when (event) {
                        is AgentEvent.MessageUpdated -> renderLive(event.message)
                        is AgentEvent.Finished -> finalMessage = event.message
                        is AgentEvent.Retrying -> Unit
                    }
                }
                freezeLines()
                val updatedMessages = (history + userMessage +
                    listOfNotNull(finalMessage)).map(::redactMessageSecrets)
                val idx = sessions.indexOfFirst { it.id == sessionId }
                if (idx >= 0) {
                    val title = if (history.isEmpty()) text.take(24).ifBlank { "附件对话" }
                    else sessions[idx].title
                    sessions[idx] = sessions[idx].copy(
                        title = title,
                        updatedAt = System.currentTimeMillis(),
                        messages = updatedMessages,
                        unread = sessionId != currentId,
                    )
                    persist()
                    rebuildLines()
                }
                if (YaoServices.speechStore.load().autoReadAloud) {
                    finalMessage?.parts?.filterIsInstance<UIMessagePart.Text>()
                        ?.joinToString("\n") { it.text }?.takeIf { it.isNotBlank() }
                        ?.let { replyText ->
                            runCatching { readAloud(replyText) }
                                .onFailure {
                                    showToast("自动朗读失败: ${it.message}", ToastKind.ERROR)
                                }
                        }
                }
            } catch (e: CancellationException) {
                freezeLines()
                lines += ChatLine("系统", "已停止生成")
                showToast("已停止生成", ToastKind.WARNING)
            } catch (e: Exception) {
                freezeLines()
                lastFailedText = fullText
                errorBanner = "生成失败：${e::class.simpleName}: ${e.message?.take(300)}"
            } finally {
                busy = false
                sendJob = null
                if (lines.isNotEmpty()) scope.launch { listState.animateScrollToItem(lines.lastIndex) }
            }
        }
    }

    /** 重新生成：找到该助手消息之前最近的用户消息，截断后重发。 */
    fun regenerateFrom(messageIndex: Int) {
        if (busy || messageIndex < 0) return
        val messages = current().messages
        val userIndex = (minOf(messageIndex, messages.lastIndex) downTo 0)
            .firstOrNull { messages[it].role == MessageRole.USER } ?: run {
            showToast("找不到可重新生成的用户消息", ToastKind.WARNING)
            return
        }
        val userText = messages[userIndex].parts
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
        if (userText.isBlank()) {
            showToast("用户消息为空，无法重新生成", ToastKind.WARNING)
            return
        }
        send(textOverride = userText, historyOverride = messages.take(userIndex))
    }

    /** 编辑重发：原文载入输入框，发送时截断到该消息之前。 */
    fun editResend(messageIndex: Int) {
        if (busy || messageIndex < 0) return
        val message = current().messages.getOrNull(messageIndex) ?: return
        val text = message.parts.filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
        if (text.isBlank()) return
        input = text
        editFromIndex = messageIndex
        showToast("已载入输入框，发送后将替换该消息及其后内容", ToastKind.INFO)
        scope.launch { inputFocus.requestFocus() }
    }

    /** 模型选择落盘 + 最近使用更新；未登录订阅不选中假装可用。 */
    fun chooseModel(provider: ProviderSetting, model: Model) {
        val oauthProvider = provider.subscriptionProvider()
        val loggedIn = oauthProvider?.let {
            YaoServices.oauthTokenProvider.isLoggedIn(it)
        }
        if (oauthProvider != null && loggedIn != true) {
            errorBanner = "尚未登录 ${provider.name}，请先完成 OAuth 登录"
            showOAuth = true
            return
        }
        runCatching {
            val book = YaoServices.providerBook()
            YaoServices.providerStore.save(
                book.withSelection(provider.id, model.modelId),
            )
            YaoConfig.updateSettings(
                YaoConfig.settings.copy(
                    recentModels = pushRecentModel(
                        YaoConfig.settings.recentModels,
                        provider.id.toString(), model.modelId,
                    ),
                ),
            )
            providerVersion++
            showToast("已切换到 ${provider.name} / ${model.modelId}", ToastKind.SUCCESS)
        }.onFailure { showToast("切换模型失败: ${it.message}", ToastKind.ERROR) }
    }

    /**
     * 斜杠命令执行：返回 true 表示已处理（不发给模型）。
     * 未知命令在解析层已放行按普通消息发送，这里只处理清单内命令。
     */
    fun runSlashCommand(command: ui.SlashCommand): Boolean {
        when (command.name) {
            "new" -> newSession()
            "clear" -> {
                if (busy) {
                    showToast("生成中不能清空，先停止生成", ToastKind.WARNING)
                    return true
                }
                val idx = sessions.indexOfFirst { it.id == currentId }
                if (idx >= 0) {
                    sessions[idx] = sessions[idx].copy(
                        messages = emptyList(),
                        updatedAt = System.currentTimeMillis(),
                    )
                    persist()
                    rebuildLines()
                }
                showToast("已清空当前会话消息", ToastKind.SUCCESS)
            }
            "model" -> {
                if (command.args.isBlank()) {
                    showModelMenu = true
                } else {
                    val book = YaoServices.providerBook()
                    val match = book.providers.filter { it.enabled }
                        .firstNotNullOfOrNull { provider ->
                            provider.models.firstOrNull { model ->
                                model.modelId.contains(command.args, ignoreCase = true) ||
                                    model.displayName.contains(command.args, ignoreCase = true)
                            }?.let { provider to it }
                        }
                    if (match == null) {
                        showToast("未找到匹配模型: ${command.args}", ToastKind.WARNING)
                    } else {
                        chooseModel(match.first, match.second)
                    }
                }
            }
            "settings" -> showSettings = true
            "browser" -> {
                if (command.args.isNotBlank()) browserUrl = command.args
                showBrowser = true
            }
            "theme" -> {
                val customResult = runCatching { YaoServices.themeStore.load().customThemes }
                customResult.exceptionOrNull()?.let { error ->
                    showToast("自定义主题读取失败: ${error.message}", ToastKind.WARNING)
                }
                val custom = customResult.getOrDefault(emptyList())
                if (command.args.isBlank()) {
                    val names = (ui.THEME_PRESETS + custom)
                        .joinToString("、") { "${it.id}(${it.name})" }
                    lines += ChatLine("系统", "可用主题: $names\n用法: /theme 主题id")
                } else {
                    val theme = ui.resolveTheme(command.args.trim().lowercase(), custom)
                    if (theme == null) {
                        showToast("主题不存在: ${command.args}", ToastKind.WARNING)
                    } else {
                        runCatching {
                            YaoConfig.updateSettings(
                                YaoConfig.settings.copy(
                                    themePreset = theme.id,
                                    themeMode = if (theme.dark) "dark" else "light",
                                ),
                            )
                            settingsVersion++
                        }.onSuccess {
                            showToast("已切换主题: ${theme.name}", ToastKind.SUCCESS)
                        }.onFailure {
                            showToast("主题切换失败: ${it.message}", ToastKind.ERROR)
                        }
                    }
                }
            }
            "translate" -> {
                val defaultTarget = runCatching {
                    YaoServices.smallToolsStore.load().translate.targetLanguage
                }.onFailure { error ->
                    showToast(
                        "小工具配置读取失败，目标语言已回退中文: ${error.message}",
                        ToastKind.WARNING,
                    )
                }.getOrDefault("zh")
                val (target, text) = ui.parseTranslateArgs(command.args, defaultTarget)
                if (text.isBlank()) {
                    showToast("用法: /translate [目标语言] 文本", ToastKind.WARNING)
                    return true
                }
                lines += ChatLine("你", "/translate $target $text")
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            YaoServices.translateText(text, target, "")
                        }
                    }.onSuccess { result ->
                        lines += ChatLine(
                            "系统",
                            "译文（${smalltools.languageLabel(target)}）:\n$result",
                        )
                    }.onFailure { error ->
                        lines += ChatLine("系统", "翻译失败: ${error.message}")
                        showToast("翻译失败: ${error.message}", ToastKind.ERROR)
                    }
                }
            }
            "stop" -> stopGeneration()
            "help" -> lines += ChatLine(
                "系统",
                "斜杠命令:\n" + ui.SLASH_COMMANDS.joinToString("\n") { "/${it.first} ${it.second}" } +
                    "\n输入 @ 可补全工作区文件引用，粘贴图片自动成附件。",
            )
            else -> return false
        }
        return true
    }

    /** 输入框发送入口：斜杠命令优先，编辑重发态走截断历史，否则普通发送。 */
    fun sendFromInput() {
        val slash = ui.parseSlashCommand(input)
        if (slash != null && editFromIndex == null) {
            input = ""
            persistDraft(currentId, "")
            runSlashCommand(slash)
            return
        }
        val editIndex = editFromIndex
        if (editIndex != null) {
            val history = current().messages.take(editIndex)
            val text = input
            input = ""
            persistDraft(currentId, "")
            editFromIndex = null
            send(textOverride = text, historyOverride = history)
        } else {
            send()
        }
    }

// 快速提问小窗信号：新建会话并把问题填入发送（忙碌时只填入不打断）。
    LaunchedEffect(quickAskSignal) {
        if (quickAskSignal > 0 && quickAskText.isNotBlank()) {
            if (!busy) newSession()
            input = quickAskText
            if (!busy) sendFromInput()
        }
    }

    // Web 远程控制桥：写接口经此走本地 UI 相同路径（发消息/停止/审批）。
    DisposableEffect(Unit) {
        val handlers = object : web.RemoteHandlers {
            override fun busy(): Boolean = busy

            override fun send(sessionId: String, text: String): web.RemoteSendResult {
                if (busy) return web.RemoteSendResult.BUSY
                if (sessions.none { it.id == sessionId }) {
                    return web.RemoteSendResult.NO_SESSION
                }
                scope.launch {
                    if (busy) return@launch
                    if (currentId != sessionId) {
                        setCurrent(sessionId)
                        attachments.clear()
                        rebuildLines()
                    }
                    input = text
                    send()
                }
                return web.RemoteSendResult.ACCEPTED
            }

            override fun stop(): Boolean {
                val wasBusy = busy
                if (wasBusy) scope.launch { stopGeneration() }
                return wasBusy
            }

            override fun switchSession(sessionId: String): Boolean {
                if (busy) return false
                if (sessions.none { it.id == sessionId }) return false
                scope.launch {
                    if (busy) return@launch
                    if (currentId != sessionId) {
                        setCurrent(sessionId)
                        attachments.clear()
                        rebuildLines()
                    }
                }
                return true
            }

            override fun createSession(): String? {
                if (busy) return null
                // 与本地新建同一路径；id 先生成回给远程端，界面随后切换。
                val session = ChatSession(
                    assistantId = currentAssistant()?.id ?: "",
                )
                scope.launch {
                    if (busy) return@launch
                    persistDraft(currentId, input)
                    sessions.add(0, session)
                    setCurrent(session.id)
                    attachments.clear()
                    loadDraft(session.id)
                    rebuildLines()
                    persist()
                }
                return session.id
            }

            override fun liveText(sessionId: String): String? {
                if (sessionId != currentId) return null
                return lines.lastOrNull { it.isLive }?.text
            }

            override fun pendingApproval(): web.PendingApprovalInfo? =
                gate.pending?.let { request ->
                    web.PendingApprovalInfo(
                        id = request.tool.toolCallId,
                        toolName = request.tool.toolName,
                        inputSummary = redactToolInput(
                            request.tool.toolName, request.tool.input,
                        ).take(500),
                        tier = approval.approvalTier(request.tool.toolName).name,
                    )
                }

            override fun resolveApproval(
                id: String,
                allowed: Boolean,
                allowSession: Boolean,
            ): Boolean {
                val request = gate.pending ?: return false
                if (request.tool.toolCallId != id) return false
                // 特殊单次工具远程也不给会话允许，与本地弹窗口径一致。
                val session = allowSession &&
                    approval.approvalTier(request.tool.toolName) ==
                    approval.ApprovalTier.SESSION
                scope.launch { gate.resolve(allowed, allowSession = session) }
                return true
            }
        }
        web.RemoteBridge.handlers = handlers
        onDispose {
            if (web.RemoteBridge.handlers === handlers) web.RemoteBridge.handlers = null
        }
    }

    val dark = when (key(settingsVersion) { YaoConfig.settings.themeMode }) {
        "dark" -> true
        "light" -> false
        else -> isSystemInDarkTheme()
    }
    // 主题预设：设置里选了预设/自定义主题则按其深浅与强调色生成配色，
    // 查不到（自定义主题被删）显式回退默认预设并提示一次，不静默。
    val colorScheme = key(settingsVersion, dark) {
        val settings = YaoConfig.settings
        val custom = runCatching { YaoServices.themeStore.load().customThemes }
            .onFailure { error ->
                UserWarnings.postOnce(
                    "theme-load-failed",
                    "⚠️ 自定义主题读取失败，已回退预设主题: ${error.message}",
                )
            }.getOrDefault(emptyList())
        val theme = if (settings.themePreset.isBlank()) {
            ui.THEME_PRESETS.first { it.dark == dark }
        } else {
            ui.resolveTheme(settings.themePreset, custom) ?: run {
                UserWarnings.postOnce(
                    "theme-missing-${settings.themePreset}",
                    "⚠️ 主题 ${settings.themePreset} 不存在，已回退默认主题（在设置里重选）",
                )
                ui.THEME_PRESETS.first { it.dark == dark }
            }
        }
        ui.themeColorScheme(theme, settings.themeAccent)
    }

    MaterialTheme(colorScheme = colorScheme, typography = YaoTypography, shapes = YaoShapes) {
      // 深色下未显式设色的 Text 默认取 LocalContentColor（缺省黑），
      // 统一绑 onSurface，左栏/分组标题/空状态不再黑字。
      CompositionLocalProvider(LocalContentColor provides colorScheme.onSurface) {
        Box(
            Modifier.fillMaxSize()
                .background(
                    if (dragOver) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.background,
                )
                .dragAndDropTarget(
                    shouldStartDragAndDrop = { true },
                    target = remember {
                        object : DragAndDropTarget {
                            override fun onStarted(event: DragAndDropEvent) { dragOver = true }
                            override fun onEnded(event: DragAndDropEvent) { dragOver = false }
                            override fun onDrop(event: DragAndDropEvent): Boolean {
                                dragOver = false
                                val files = runCatching {
                                    (event.dragData() as? DragData.FilesList)
                                        ?.readFiles()?.map { File(it) }
                                        ?: error("拖拽内容不是文件列表")
                                }.getOrElse {
                                    showToast("拖拽内容无法识别为文件: ${it.message}", ToastKind.ERROR)
                                    return false
                                }
                                attachFiles(files)
                                return true
                            }
                        }
                    },
                )
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || !event.isCtrlPressed) {
                        return@onPreviewKeyEvent false
                    }
                    when (event.key) {
                        Key.N -> { newSession(); true }
                        Key.K -> { leftVisible = true; searchFocus.requestFocus(); true }
                        Key.Comma -> { showSettings = true; true }
                        Key.Grave -> { terminalVisible = !terminalVisible; saveUiPrefs(); true }
                        Key.Tab -> { cycleSession(if (event.isShiftPressed) -1 else 1); true }
                        Key.B -> {
                            if (event.isShiftPressed) rightVisible = !rightVisible
                            else leftVisible = !leftVisible
                            saveUiPrefs(); true
                        }
                        else -> false
                    }
                },
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.weight(1f).fillMaxWidth().padding(YaoSpacing.md)) {
                    if (leftVisible) {
                        LeftPanel(
                            sessions = sessions,
                            currentId = currentId,
                            busy = busy,
                            searchQuery = searchQuery,
                            onSearchChange = { searchQuery = it },
                            searchFocus = searchFocus,
                            onNew = ::newSession,
                            onSwitch = ::switchTo,
                            onDelete = ::deleteSession,
                            onRename = { renameTarget = it },
                            onTogglePin = ::togglePin,
                            onExport = ::exportSession,
                            onExportJson = ::exportSessionJson,
                            onExportSelected = ::exportSessionsJson,
                            onExportAll = { exportSessionsJson(sessions.toList()) },
                            onImportJson = ::importSessionsJson,
                            onShare = ::shareSession,
                            onCopyTitle = {
                                clipboard.setText(AnnotatedString(it))
                                showToast("已复制标题", ToastKind.SUCCESS)
                            },
                            onOpen = { panel ->
                                when (panel) {
                                    "ssh" -> showSshHosts = true
                                    "vault" -> showVault = true
                                    "providers" -> showProviders = true
                                    "search" -> showSearch = true
                                    "media" -> showMedia = true
                                    "backup" -> showBackup = true
                                    "web" -> showWeb = true
                                    "speech" -> showSpeech = true
                                    "oauth" -> showOAuth = true
                                    "workflow" -> showWorkflow = true
                                    "assistants" -> showAssistants = true
                                    "knowledge" -> showKnowledge = true
                                    "logs" -> showLogs = true
                                    "browser" -> showBrowser = true
                                    "usage" -> showUsage = true
                                    "smalltools" -> showSmallTools = true
                                    "settings" -> showSettings = true
                                    "release" -> showRelease = true
                                }
                            },
                        )
                        VerticalDivider(Modifier.fillMaxHeight().padding(horizontal = 8.dp))
                    }

                    // 中栏：聊天区
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        // 顶栏防挤压：按中栏宽度分档，窄窗收标题与工具计数，
                        // 助手/模型选择器限宽单行省略，终端/详情按钮保底可点。
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            val layout = topBarLayout(maxWidth.value.toInt())
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(YaoSpacing.xs),
                            ) {
                                TextButton(onClick = { leftVisible = !leftVisible; saveUiPrefs() }) {
                                    Text(if (leftVisible) uiText("◀") else uiText("▶"))
                                }
                                if (layout == TopBarLayout.FULL) {
                                    Text(
                                        uiText("Yao · 桌面版"),
                                        style = MaterialTheme.typography.headlineSmall,
                                        maxLines = 1,
                                    )
                                }
                                Box {
                                    key(assistantVersion, currentId) {
                                        OutlinedButton(
                                            onClick = { showAssistantMenu = true },
                                            modifier = Modifier.widthIn(
                                                max = if (layout == TopBarLayout.MINIMAL) 140.dp else 220.dp,
                                            ),
                                        ) {
                                            val profile = currentAssistant()
                                            Text(
                                                uiTextFormat("[{0}] ", profile?.avatarText() ?: "助") +
                                                    uiTextFormat("{0} ▾", profile?.name ?: "通用助手"),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    DropdownMenu(
                                        expanded = showAssistantMenu,
                                        onDismissRequest = { showAssistantMenu = false },
                                    ) {
                                        YaoServices.assistantStore.load().assistants
                                            .forEach { profile ->
                                                DropdownMenuItem(
                                                    text = {
                                                        Text(
                                                            uiTextFormat("[{0}] {1}", profile.avatarText(), profile.name),
                                                        )
                                                    },
                                                    onClick = {
                                                        showAssistantMenu = false
                                                        if (!busy) {
                                                            val idx = sessions.indexOfFirst {
                                                                it.id == currentId
                                                            }
                                                            if (idx >= 0) {
                                                                sessions[idx] =
                                                                    assistant.switchSessionAssistant(
                                                                        sessions[idx], profile.id,
                                                                    )
                                                                persist()
                                                                assistantVersion++
                                                            }
                                                        }
                                                    },
                                                )
                                            }
                                        DropdownMenuItem(
                                            text = { Text(uiText("管理助手…")) },
                                            onClick = {
                                                showAssistantMenu = false
                                                showAssistants = true
                                            },
                                        )
                                    }
                                }
                                Box {
                                    key(settingsVersion, providerVersion) {
                                        OutlinedButton(
                                            onClick = { showModelMenu = true },
                                            modifier = Modifier.widthIn(
                                                max = if (layout == TopBarLayout.MINIMAL) 180.dp else 320.dp,
                                            ),
                                        ) {
                                            currentSetting()?.let { setting ->
                                                ProviderIcon(
                                                    setting.name,
                                                    setting.baseUrlOrEmpty(),
                                                    YaoServices.providerIconStore.load(),
                                                    sizeDp = 20,
                                                )
                                                Spacer(Modifier.width(6.dp))
                                            }
                                            Text(
                                                uiTextFormat("{0} / ", currentSetting()?.name ?: "未配置") +
                                                    uiTextFormat("{0} ▾", currentModel().modelId),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                                if (layout == TopBarLayout.FULL) {
                                    Text(
                                        uiTextFormat(" {0} 个工具", toolNames.size),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        modifier = Modifier.weight(1f),
                                    )
                                } else {
                                    Spacer(Modifier.weight(1f))
                                }
                                TextButton(onClick = {
                                    terminalVisible = !terminalVisible; saveUiPrefs()
                                }) {
                                    Text(
                                        if (terminalVisible) uiText("终端 ▾") else uiText("终端 ▸"),
                                        maxLines = 1, softWrap = false,
                                    )
                                }
                                TextButton(onClick = { rightVisible = !rightVisible; saveUiPrefs() }) {
                                    Text(
                                        if (rightVisible) uiText("详情 ▶") else uiText("◀ 详情"),
                                        maxLines = 1, softWrap = false,
                                    )
                                }
                            }
                        }
                        Text(
                            uiTextFormat("工作区 {0} · 文件可拖进窗口添加附件", FileSystemWorkspaceIO.defaultRoot()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        // 状态徽标行：会话 / 提供商连接 / 尾网 / Web / 调试开关状态点
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(YaoSpacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(top = YaoSpacing.xs)
                                .horizontalScroll(rememberScrollState()),
                        ) {
                            StatusLabel(
                                when {
                                    gate.pending != null -> "会话：待审批"
                                    busy -> "会话：生成中"
                                    else -> "会话：空闲"
                                },
                                active = busy || gate.pending != null,
                                tone = when {
                                    gate.pending != null -> BadgeTone.WARNING
                                    busy -> BadgeTone.INFO
                                    else -> BadgeTone.NEUTRAL
                                },
                            )
                            val setting = key(providerVersion) { effectiveSetting() }
                            val oauthP = setting?.subscriptionProvider()
                            val loggedIn = oauthP?.let {
                                YaoServices.oauthTokenProvider.isLoggedIn(it)
                            }
                            StatusLabel(
                                when {
                                    setting == null -> uiText("提供商：未配置")
                                    oauthP != null && loggedIn != true ->
                                        uiTextFormat("提供商：{0} 未登录", setting.name)
                                    else -> uiTextFormat("提供商：{0} 已就绪", setting.name)
                                },
                                active = setting != null && loggedIn != false,
                                tone = when {
                                    setting == null -> BadgeTone.FAILURE
                                    oauthP != null && loggedIn != true -> BadgeTone.WARNING
                                    else -> BadgeTone.SUCCESS
                                },
                            )
                            StatusLabel(
                                "尾网：" + when (tailnetState) {
                                    "RUNNING" -> "已入网"
                                    "STARTING" -> "启动中"
                                    "NEEDS_LOGIN" -> "待登录"
                                    "FAILED" -> "异常"
                                    else -> "未启动"
                                },
                                active = tailnetState == "RUNNING",
                                tone = when (tailnetState) {
                                    "RUNNING" -> BadgeTone.SUCCESS
                                    "FAILED" -> BadgeTone.FAILURE
                                    "STARTING", "NEEDS_LOGIN" -> BadgeTone.WARNING
                                    else -> BadgeTone.NEUTRAL
                                },
                            )
                            StatusLabel(
                                if (webRunning) "Web：运行中" else "Web：未启动",
                                active = webRunning,
                            )
                            StatusLabel(
                                if (YaoConfig.settings.debugEnabled) {
                                    "调试：已开启"
                                } else {
                                    "调试：未开启"
                                },
                                active = YaoConfig.settings.debugEnabled,
                                tone = if (YaoConfig.settings.debugEnabled) {
                                    BadgeTone.WARNING
                                } else {
                                    BadgeTone.NEUTRAL
                                },
                            )
                        }
                        errorBanner?.let { message ->
                            ErrorBanner(
                                message = message,
                                onDismiss = { errorBanner = null },
                                onRetry = lastFailedText?.let { failed ->
                                    {
                                        errorBanner = null
                                        lastFailedText = null
                                        send(textOverride = failed)
                                    }
                                },
                            )
                        }
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.weight(1f).padding(vertical = YaoSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(YaoSpacing.md),
                        ) {
                            val windowStart = messageWindowStart(lines.size, messageWindow)
                            if (windowStart > 0) {
                                item(key = "load-earlier") {
                                    TextButton(onClick = {
                                        messageWindow += MESSAGE_WINDOW_SIZE
                                    }) {
                                        Text(uiTextFormat("显示更早消息（还有 {0} 行未渲染）", windowStart))
                                    }
                                }
                            }
                            itemsIndexed(
                                lines.drop(windowStart),
                                key = { index, _ -> windowStart + index },
                            ) { _, line ->
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            line.role,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (line.isTool) MaterialTheme.colorScheme.tertiary
                                            else MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (!line.isTool && !line.isReasoning && line.role == "Yao") {
                                            TextButton(onClick = {
                                                scope.launch {
                                                    runCatching { readAloud(line.text) }
                                                        .onFailure {
                                                            showToast(
                                                                "朗读失败: ${it.message}",
                                                                ToastKind.ERROR,
                                                            )
                                                        }
                                                }
                                            }) { Text(uiText("朗读")) }
                                        }
                                        if (!line.isReasoning) {
                                            TextButton(onClick = {
                                                clipboard.setText(AnnotatedString(line.text))
                                                showToast("已复制", ToastKind.SUCCESS)
                                            }) { Text(uiText("复制")) }
                                        }
                                        // 消息操作：助手消息可重新生成，用户消息可编辑重发
                                        if (!busy && !line.isLive && line.messageIndex >= 0 &&
                                            !line.isTool && !line.isReasoning
                                        ) {
                                            if (line.role == "Yao") {
                                                TextButton(onClick = {
                                                    regenerateFrom(line.messageIndex)
                                                }) { Text(uiText("重新生成")) }
                                            }
                                            if (line.role == "你") {
                                                TextButton(onClick = {
                                                    editResend(line.messageIndex)
                                                }) { Text(uiText("编辑重发")) }
                                            }
                                        }
                                    }
                                    if (line.mediaPath != null) {
                                        MediaPreviewLine(line)
                                    } else if (line.isReasoning) {
                                        ReasoningCard(
                                            text = line.text,
                                            streaming = line.isLive && busy,
                                        )
                                    } else if (line.isTool) {
                                        ToolCard(
                                            toolName = line.toolName.ifBlank {
                                                line.role.removePrefix("工具 ")
                                            },
                                            summary = line.toolSummary,
                                            body = line.text,
                                            executed = line.toolExecuted,
                                            status = line.toolStatus,
                                            statusLabel = line.toolStatusLabel
                                                .ifBlank { line.toolStatus.label },
                                            durationMs = line.toolDurationMs,
                                        )
                                    } else {
                                        MarkdownText(line.text, onOpenLink = ::openLink)
                                    }
                                }
                            }
                            if (lines.isEmpty()) {
                                item {
                                    EmptyState(
                                        title = "开始新对话",
                                        hint = "输入一句话开始对话。写操作执行前会弹确认；" +
                                            "文件拖进窗口即成附件。",
                                        actionLabel = "聚焦输入框",
                                        onAction = { inputFocus.requestFocus() },
                                    )
                                }
                            }
                            if (busy && lines.none { it.isLive }) {
                                item { LoadingState("Yao 正在思考…") }
                            }
                        }
                        if (subagentTasks.isNotEmpty()) {
                            // 子代理进度卡片：状态徽标/耗时/进度/摘要，终态可清除
                            var nowTick by remember { mutableStateOf(System.currentTimeMillis()) }
                            LaunchedEffect(
                                subagentTasks.any {
                                    it.status == subagent.SubagentStatus.RUNNING ||
                                        it.status == subagent.SubagentStatus.QUEUED
                                },
                            ) {
                                while (subagentTasks.any {
                                    it.status == subagent.SubagentStatus.RUNNING ||
                                        it.status == subagent.SubagentStatus.QUEUED
                                }) {
                                    delay(500)
                                    nowTick = System.currentTimeMillis()
                                }
                            }
                            Column(
                                verticalArrangement = Arrangement.spacedBy(YaoSpacing.xs),
                                modifier = Modifier.fillMaxWidth()
                                    .heightIn(max = 180.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(bottom = YaoSpacing.sm),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        uiTextFormat("子代理（{0}）", subagentTasks.size),
                                        style = MaterialTheme.typography.labelLarge,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = {
                                        YaoServices.subagentManager.clearFinished()
                                    }) { Text(uiText("清除已结束")) }
                                }
                                subagentTasks.forEach { task ->
                                    val tone = when (task.status) {
                                        subagent.SubagentStatus.SUCCEEDED -> BadgeTone.SUCCESS
                                        subagent.SubagentStatus.FAILED -> BadgeTone.FAILURE
                                        subagent.SubagentStatus.CANCELLED -> BadgeTone.WARNING
                                        subagent.SubagentStatus.RUNNING -> BadgeTone.INFO
                                        subagent.SubagentStatus.QUEUED -> BadgeTone.NEUTRAL
                                    }
                                    Column(
                                        modifier = Modifier.fillMaxWidth()
                                            .background(
                                                MaterialTheme.colorScheme.surfaceVariant
                                                    .copy(alpha = 0.45f),
                                                MaterialTheme.shapes.small,
                                            )
                                            .padding(YaoSpacing.sm),
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            StatusBadge(task.status.label, tone)
                                            Spacer(Modifier.width(YaoSpacing.sm))
                                            Text(
                                                task.title,
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Text(
                                                ui.formatDurationMs(task.elapsedMs(nowTick))
                                                    ?: uiText(""),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme
                                                    .onSurfaceVariant,
                                            )
                                        }
                                        val detail = when (task.status) {
                                            subagent.SubagentStatus.SUCCEEDED -> task.summary
                                            subagent.SubagentStatus.FAILED,
                                            subagent.SubagentStatus.CANCELLED -> task.error
                                            else -> task.progress
                                        }
                                        if (detail.isNotBlank()) {
                                            Text(
                                                detail.take(300),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme
                                                    .onSurfaceVariant,
                                                maxLines = 3,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (editFromIndex != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                StatusBadge("编辑重发", BadgeTone.WARNING)
                                Spacer(Modifier.width(YaoSpacing.sm))
                                Text(
                                    uiText("发送后将替换原消息及其后内容"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = {
                                    editFromIndex = null
                                    loadDraft(currentId)
                                }) { Text(uiText("取消编辑")) }
                            }
                        }
                        if (attachments.isNotEmpty()) {
                            // 附件预览条：文件名 + 类型徽标，点击移除
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(YaoSpacing.sm),
                                modifier = Modifier.padding(bottom = YaoSpacing.sm),
                            ) {
                                attachments.forEach { path ->
                                    val name = path.substringAfterLast('/')
                                    val ext = name.substringAfterLast('.', "")
                                        .uppercase().ifBlank { "文件" }
                                    OutlinedButton(onClick = { attachments.remove(path) }) {
                                        StatusBadge(ext.take(8), BadgeTone.INFO)
                                        Spacer(Modifier.width(YaoSpacing.sm))
                                        Text(uiTextFormat("📎 {0} ✕", name))
                                    }
                                }
                            }
                        }
                        // @文件引用补全：末尾 @片段时展示工作区文件候选，点击插入
                        val atQuery = ui.trailingAtQuery(input)
                        if (atQuery != null && !busy) {
                            val candidates = remember(atQuery) {
                                // 补全候选是探测性读取：失败只收起候选行，
                                // 不打断输入（正式发送时附件校验另行报错）。
                                runCatching {
                                    ui.fileCompletionCandidates(
                                        FileSystemWorkspaceIO.defaultRoot().toFile(),
                                        atQuery,
                                    )
                                }.getOrDefault(emptyList())
                            }
                            if (candidates.isNotEmpty()) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(YaoSpacing.sm),
                                    modifier = Modifier.padding(bottom = YaoSpacing.sm),
                                ) {
                                    Text(
                                        uiText("@文件"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    candidates.forEach { path ->
                                        OutlinedButton(onClick = {
                                            input = ui.applyAtCompletion(input, path)
                                        }) {
                                            Text(path, maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            val sendOnEnter = key(settingsVersion) {
                                YaoConfig.settings.sendShortcut == "enter"
                            }
                            OutlinedTextField(
                                value = input,
                                onValueChange = { input = it },
                                modifier = Modifier.weight(1f).focusRequester(inputFocus)
                                    .onPreviewKeyEvent { event ->
                                        // 粘贴图片自动附件：剪贴板含图片时落盘成附件，
                                        // 纯文本粘贴走默认行为不拦截
                                        if (event.type == KeyEventType.KeyDown &&
                                            event.isCtrlPressed && event.key == Key.V &&
                                            !busy
                                        ) {
                                            val attached = runCatching {
                                                pasteClipboardImageAsAttachment(currentId)
                                            }.onFailure { error ->
                                                showToast(
                                                    "粘贴图片失败: ${error.message}",
                                                    ToastKind.ERROR,
                                                )
                                            }.getOrNull()
                                            if (attached != null) {
                                                attachments += attached
                                                showToast(
                                                    "已添加粘贴图片附件: ${attached.substringAfterLast('/')}",
                                                    ToastKind.SUCCESS,
                                                )
                                                return@onPreviewKeyEvent true
                                            }
                                        }
                                        if (event.type != KeyEventType.KeyDown ||
                                            event.key != Key.Enter
                                        ) return@onPreviewKeyEvent false
                                        val shouldSend = if (sendOnEnter) {
                                            !event.isShiftPressed && !event.isCtrlPressed
                                        } else {
                                            event.isCtrlPressed
                                        }
                                        if (shouldSend) { sendFromInput(); true } else false
                                    },
                                minLines = 2,
                                maxLines = 8,
                                enabled = !busy,
                                placeholder = {
                                    Text(
                                        if (busy) uiText("Yao 正在工作…")
                                        else if (sendOnEnter) {
                                            "说点什么（Enter 发送，/命令，@引用文件，粘贴图片成附件）"
                                        } else {
                                            "说点什么（Ctrl+Enter 发送，/命令，@引用文件）"
                                        },
                                    )
                                },
                            )
                            Column(horizontalAlignment = Alignment.End) {
                                if (input.isNotEmpty()) {
                                    Text(
                                        uiTextFormat("{0} 字", input.length) +
                                            if (editFromIndex != null) uiText(" · 编辑重发") else uiText(" · 草稿已保存"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (busy) {
                                    Button(onClick = ::stopGeneration) { Text(uiText("停止生成")) }
                                } else {
                                    Button(
                                        onClick = ::sendFromInput,
                                        enabled = input.isNotBlank() ||
                                            attachments.isNotEmpty(),
                                    ) {
                                        Text(if (editFromIndex != null) uiText("重发") else uiText("发送"))
                                    }
                                }
                            }
                        }
                    }

                    if (rightVisible &&
                        !workspace.sidebarShouldAutoCollapse(YaoConfig.settings.windowWidth)
                    ) {
                        VerticalDivider(Modifier.fillMaxHeight().padding(horizontal = 8.dp))
                        workspace.WorkspaceSidebar(
                            root = FileSystemWorkspaceIO.defaultRoot(),
                            session = current(),
                            tab = sidebarTab,
                            onTabChange = { sidebarTab = it; saveUiPrefs() },
                            detailContent = {
                                RightPanel(
                                    session = current(),
                                    toolNames = toolNames,
                                    attachments = attachments.toList(),
                                )
                            },
                        )
                    }
                }

                if (terminalVisible) {
                    HorizontalDivider()
                    TerminalPanel(history = terminalHistory(current()))
                }
            }
        }

        gate.pending?.let { request ->
            val specialSingle = approval.approvalTier(request.tool.toolName) ==
                approval.ApprovalTier.SPECIAL_SINGLE
            val risk = approvalRisk(specialSingle)
            val approvalFocus = remember(request.tool.toolCallId) { FocusRequester() }
            LaunchedEffect(request.tool.toolCallId) {
                runCatching { approvalFocus.requestFocus() }
            }
            AlertDialog(
                onDismissRequest = { gate.resolve(false) },
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(uiText("允许执行工具？"), modifier = Modifier.weight(1f))
                        StatusBadge(
                            risk.label,
                            if (specialSingle) BadgeTone.FAILURE else BadgeTone.WARNING,
                        )
                    }
                },
                text = {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(YaoSpacing.sm),
                        modifier = Modifier.focusRequester(approvalFocus)
                            .onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown) {
                                    return@onPreviewKeyEvent false
                                }
                                when (event.key) {
                                    Key.Enter, Key.Y -> { gate.resolve(true); true }
                                    Key.Escape, Key.N -> { gate.resolve(false); true }
                                    Key.A -> {
                                        if (!specialSingle) {
                                            gate.resolve(true, allowSession = true)
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                    else -> false
                                }
                            },
                    ) {
                        Text(
                            request.tool.toolName,
                            style = MaterialTheme.typography.titleSmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        SelectionContainer {
                            Text(
                                readableApprovalParams(
                                    redactToolInput(
                                        request.tool.toolName, request.tool.input,
                                    ),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Text(
                            if (specialSingle) {
                                "快捷键：Enter/Y 允许一次 · Esc/N 拒绝（特殊单次不提供会话允许）"
                            } else {
                                "快捷键：Enter/Y 允许一次 · A 本会话允许 · Esc/N 拒绝"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(onClick = { gate.resolve(true) }) { Text(uiText("允许一次 (Y)")) }
                        // 特殊单次工具不提供会话允许，每次单独确认
                        if (!specialSingle) {
                            OutlinedButton(
                                onClick = { gate.resolve(true, allowSession = true) },
                            ) {
                                Text(uiText("本会话允许 (A)"))
                            }
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { gate.resolve(false) }) { Text(uiText("拒绝 (N)")) }
                },
            )
        }

        if (showModelMenu) {
            val book = YaoServices.providerBook()
            AlertDialog(
                onDismissRequest = { showModelMenu = false },
                title = { Text(uiText("选择模型")) },
                text = {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(YaoSpacing.sm),
                        modifier = Modifier.heightIn(max = 520.dp),
                    ) {
                        OutlinedTextField(
                            value = modelSearch,
                            onValueChange = { modelSearch = it },
                            singleLine = true,
                            placeholder = { Text(uiText("搜索模型（名称或 id）")) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        // 最近使用（仍存在于提供商清单的才展示）
                        val recent = YaoConfig.settings.recentModels
                            .mapNotNull { parseRecentModelKey(it) }
                            .mapNotNull { (providerId, modelId) ->
                                val provider = book.providers
                                    .firstOrNull { it.id.toString() == providerId }
                                    ?: return@mapNotNull null
                                val model = provider.models
                                    .firstOrNull { it.modelId == modelId }
                                    ?: return@mapNotNull null
                                provider to model
                            }
                            .filter { (_, model) -> modelMatchesQuery(model, modelSearch) }
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(YaoSpacing.xs),
                            modifier = Modifier.weight(1f, fill = false),
                        ) {
                            if (recent.isNotEmpty() && modelSearch.isBlank()) {
                                item {
                                    Text(
                                        uiText("最近使用"),
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                }
                                items(recent, key = { (provider, model) ->
                                    "recent-${provider.id}-${model.modelId}"
                                }) { (provider, model) ->
                                    ModelRow(
                                        providerName = provider.name,
                                        model = model,
                                        selected = provider.id.toString() ==
                                            book.selectedProviderId &&
                                            model.modelId == book.selectedModelId,
                                        onClick = {
                                            showModelMenu = false
                                            chooseModel(provider, model)
                                        },
                                    )
                                }
                            }
                            var anyVisible = false
                            book.providers.forEach { provider ->
                                val oauthProvider = provider.subscriptionProvider()
                                val loggedIn = oauthProvider?.let {
                                    YaoServices.oauthTokenProvider.isLoggedIn(it)
                                }
                                val visibleModels = provider.models
                                    .filter { modelMatchesQuery(it, modelSearch) }
                                if (provider.models.isEmpty()) {
                                    anyVisible = true
                                    item(key = "empty-${provider.id}") {
                                        // 订阅项始终出现：未登录显式提示先登录，
                                        // 已登录未拉模型时点击拉取，不假装可用。
                                        TextButton(onClick = {
                                            showModelMenu = false
                                            when {
                                                oauthProvider == null ->
                                                    showProviders = true
                                                loggedIn != true -> showOAuth = true
                                                else -> scope.launch {
                                                    runCatching {
                                                        val models =
                                                            withContext(Dispatchers.IO) {
                                                                YaoServices
                                                                    .providerManagerFor(provider)
                                                                    .getProviderByType(provider)
                                                                    .listModels(provider)
                                                            }
                                                        check(models.isNotEmpty()) {
                                                            "服务端未返回可用模型"
                                                        }
                                                        val updated = provider
                                                            .copyProvider(models = models)
                                                        YaoServices.providerStore.save(
                                                            book.copy(
                                                                providers = book.providers
                                                                    .map {
                                                                        if (it.id == provider.id) {
                                                                            updated
                                                                        } else {
                                                                            it
                                                                        }
                                                                    },
                                                            ).withSelection(
                                                                provider.id,
                                                                models.first().modelId,
                                                            ),
                                                        )
                                                        providerVersion++
                                                        showToast(
                                                            "${provider.name} 已拉取 " +
                                                                "${models.size} 个订阅模型",
                                                            ToastKind.SUCCESS,
                                                        )
                                                    }.onFailure {
                                                        showToast(
                                                            "拉取 ${provider.name} 模型失败: " +
                                                                "${it.message}",
                                                            ToastKind.ERROR,
                                                        )
                                                    }
                                                }
                                            }
                                        }) {
                                            Text(
                                                when {
                                                    oauthProvider == null ->
                                                        "${provider.name} / 无模型（去「提供商」拉取）"
                                                    loggedIn == true ->
                                                        "${provider.name} / 已登录，点击拉取订阅模型"
                                                    else ->
                                                        "${provider.name} / 未登录，点击先登录"
                                                },
                                            )
                                        }
                                    }
                                }
                                if (visibleModels.isNotEmpty()) {
                                    anyVisible = true
                                    item(key = "head-${provider.id}") {
                                        Text(
                                            provider.name +
                                                if (oauthProvider != null &&
                                                    loggedIn != true
                                                ) {
                                                    "（未登录）"
                                                } else {
                                                    ""
                                                },
                                            style = MaterialTheme.typography.labelLarge,
                                        )
                                    }
                                    items(
                                        visibleModels,
                                        key = { model -> "${provider.id}-${model.modelId}" },
                                    ) { model ->
                                        ModelRow(
                                            providerName = provider.name,
                                            model = model,
                                            selected = provider.id.toString() ==
                                                book.selectedProviderId &&
                                                model.modelId == book.selectedModelId,
                                            onClick = {
                                                showModelMenu = false
                                                chooseModel(provider, model)
                                            },
                                        )
                                    }
                                }
                            }
                            if (!anyVisible) {
                                item {
                                    EmptyState(
                                        title = "无匹配模型",
                                        hint = "换个关键词，或去「提供商」拉取模型清单。",
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        showModelMenu = false
                        showProviders = true
                    }) { Text(uiText("管理提供商…")) }
                },
                dismissButton = {
                    TextButton(onClick = { showModelMenu = false }) { Text(uiText("关闭")) }
                },
            )
        }

        renameTarget?.let { target ->
            var title by remember(target.id) { mutableStateOf(target.title) }
            AlertDialog(
                onDismissRequest = { renameTarget = null },
                title = { Text(uiText("重命名会话")) },
                text = {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                confirmButton = {
                    Button(onClick = {
                        val idx = sessions.indexOfFirst { it.id == target.id }
                        if (idx >= 0 && title.isNotBlank()) {
                            sessions[idx] = sessions[idx].copy(title = title.trim())
                            persist()
                        }
                        renameTarget = null
                    }) { Text(uiText("保存")) }
                },
                dismissButton = {
                    TextButton(onClick = { renameTarget = null }) { Text(uiText("取消")) }
                },
            )
        }

        if (showSshHosts) SshHostsDialog(onDismiss = { showSshHosts = false })
        if (showVault) VaultDialog(onDismiss = { showVault = false })
        if (showProviders) {
            ProvidersDialog(onDismiss = { showProviders = false; providerVersion++ })
        }
        if (showSearch) search.SearchDialog(YaoServices.searchStore) { showSearch = false }
        if (showMedia) {
            media.MediaDialog(YaoServices.mediaConfigStore, workspaceIO().rootPath) {
                showMedia = false
            }
        }
        if (showBackup) {
            backup.BackupDialog(
                onDismiss = { showBackup = false },
                onImported = {
                    val loaded = sessionStore.load().sortedByDescending { it.updatedAt }
                    sessions.clear()
                    sessions.addAll(loaded.ifEmpty { listOf(ChatSession()) })
                    setCurrent(sessions.first().id)
                    rebuildLines()
                    providerVersion++
                },
            )
        }
        if (showWeb) web.WebDialog(onDismiss = { showWeb = false })
        if (showSpeech) {
            SpeechDialog(
                onDismiss = { showSpeech = false },
                onTranscribed = { input = if (input.isBlank()) it else "$input $it" },
            )
        }
        if (showOAuth) OAuthDialog(onDismiss = { showOAuth = false; providerVersion++ })
        if (showWorkflow) WorkflowDialog(onDismiss = { showWorkflow = false })
        if (showAssistants) {
            assistant.AssistantDialog(
                store = YaoServices.assistantStore,
                toolNames = toolNames,
                knowledgeBases = runCatching {
                    YaoServices.kbStore.list().map { it.id to it.name }
                }.onFailure { error ->
                    UserWarnings.postOnce(
                        "assistant-kb-list",
                        "⚠️ 知识库清单读取失败（助手绑定清单为空）: ${error.message}",
                    )
                }.getOrDefault(emptyList()),
                onDismiss = { showAssistants = false },
                onChanged = { assistantVersion++ },
            )
        }
        if (showKnowledge) {
            kb.KnowledgeBaseDialog(
                store = YaoServices.kbStore,
                onDismiss = { showKnowledge = false },
            )
        }
        if (showLogs) {
            applog.LogDialog(
                debugLogEnabled = YaoConfig.settings.debugLogEnabled,
                requestLogEnabled = YaoConfig.settings.requestLogEnabled,
                onSaveSwitches = { debug, request ->
                    runCatching {
                        YaoConfig.updateSettings(
                            YaoConfig.settings.copy(
                                debugLogEnabled = debug,
                                requestLogEnabled = request,
                            ),
                        )
                        settingsVersion++
                    }.onFailure {
                        showToast("日志开关保存失败: ${it.message}", ToastKind.ERROR)
                    }
                },
                onDismiss = { showLogs = false },
            )
        }
        if (showBrowser) {
            browser.BrowserDialog(
                initialUrl = browserUrl,
                onDismiss = { showBrowser = false },
                controller = YaoServices.browserController,
            )
        }
        if (showUsage) {
            usage.UsageDialog(
                sessions = sessions.toList(),
                current = current(),
                model = currentModel(),
                onDismiss = { showUsage = false },
            )
        }
        if (showSmallTools) {
            smalltools.SmallToolsDialog(
                store = YaoServices.smallToolsStore,
                translate = { text, target, source ->
                    YaoServices.translateText(text, target, source)
                },
                ocr = { path, language -> YaoServices.ocrImage(path, language) },
                onDismiss = { showSmallTools = false },
            )
        }
        if (showRelease) {
            release.ReleaseDialog(onDismiss = { showRelease = false })
        }
        if (showOnboarding) {
            release.OnboardingDialog(
                onDismiss = { showOnboarding = false; providerVersion++ },
            )
        }
        if (showSettings) {
            SettingsDialog(
                onDismiss = { showSettings = false },
                onSaved = { showSettings = false; settingsVersion++ },
                onOpenRelease = { showSettings = false; showRelease = true },
                onOpenOnboarding = { showSettings = false; showOnboarding = true },
            )
        }
        // Toast 叠层最后组合并走 Popup，层级在弹窗之上，警告不被遮住。
        if (toasts.isNotEmpty()) {
            Popup(
                alignment = Alignment.BottomEnd,
                properties = PopupProperties(focusable = false),
            ) {
                ToastStack(
                    toasts = toasts.toList(),
                    onDismiss = { id -> toasts.removeAll { it.id == id } },
                )
            }
        }
      }
    }
}

/** 模型选择行：名称 + id + 能力徽标（工具/视觉/推理）+ 选中标记。 */
@Composable
private fun ModelRow(
    providerName: String,
    model: Model,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(YaoSpacing.sm),
        modifier = Modifier.fillMaxWidth()
            .background(
                if (selected) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                },
                MaterialTheme.shapes.small,
            )
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                shape = MaterialTheme.shapes.small,
            )
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = YaoSpacing.sm, vertical = YaoSpacing.sm),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                model.displayName.ifBlank { model.modelId },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
            )
            Text(
                uiTextFormat("{0} · {1}", providerName, model.modelId),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        modelCapabilityBadges(model).forEach { badge ->
            StatusBadge(badge.label, BadgeTone.INFO)
        }
        if (selected) StatusBadge("当前", BadgeTone.SUCCESS)
    }
}

/**
 * 左栏入口按钮统一样式：同高、同圆角、同描边与字号，
 * 入口增删只改清单不改样式，避免圆角/描边混用。
 */
@Composable
private fun LeftRailButton(label: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(40.dp),
        shape = MaterialTheme.shapes.small,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
    }
}

@Composable
private fun LeftPanel(
    sessions: List<ChatSession>,
    currentId: String,
    busy: Boolean,
    searchQuery: String,
    onSearchChange: (String) -> Unit,
    searchFocus: FocusRequester,
    onNew: () -> Unit,
    onSwitch: (String) -> Unit,
    onDelete: (String) -> Unit,
    onRename: (ChatSession) -> Unit,
    onTogglePin: (String) -> Unit,
    onExport: (ChatSession) -> Unit,
    onExportJson: (ChatSession) -> Unit = {},
    onExportSelected: (List<ChatSession>) -> Unit = {},
    onExportAll: () -> Unit = {},
    onImportJson: () -> Unit = {},
    onShare: (ChatSession, String) -> Unit = { _, _ -> },
    onCopyTitle: (String) -> Unit,
    onOpen: (String) -> Unit,
) {
    // 搜索 + 置顶排序（纯逻辑见 ui.filterAndSortSessions）
    val filtered = filterAndSortSessions(sessions, searchQuery)
    // 会话列表分页：LazyColumn 虚拟化 + 首屏分页，条数多时不一次组合全部
    var shownSessions by remember(searchQuery) { mutableStateOf(SESSION_PAGE_SIZE) }
    // 多选导出：勾选会话后批量导出一个 JSON 包；退出多选清空勾选。
    var selecting by remember { mutableStateOf(false) }
    val selectedIds = remember { mutableStateListOf<String>() }
    val visibleSessions = pageWindow(filtered, shownSessions)
    Column(
        modifier = Modifier.width(YaoLayout.leftRailWidth).fillMaxHeight()
            .background(MaterialTheme.colorScheme.surfaceContainerLow, MaterialTheme.shapes.large)
            .border(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                MaterialTheme.shapes.large,
            )
            .padding(YaoLayout.panelInset),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Button(onClick = onNew, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(uiText("新建会话 (Ctrl+N)"))
        }
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchChange,
            modifier = Modifier.fillMaxWidth().focusRequester(searchFocus),
            singleLine = true,
            placeholder = { Text(uiText("搜索会话 (Ctrl+K)")) },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(
                onClick = {
                    selecting = !selecting
                    if (!selecting) selectedIds.clear()
                },
                modifier = Modifier.weight(1f),
            ) { Text(if (selecting) uiText("退出多选") else uiText("多选导出")) }
            TextButton(onClick = onImportJson, modifier = Modifier.weight(1f)) {
                Text(uiText("导入 JSON"))
            }
        }
        if (selecting) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(
                    onClick = {
                        onExportSelected(sessions.filter { it.id in selectedIds })
                    },
                    enabled = selectedIds.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) { Text(uiTextFormat("导出选中 ({0})", selectedIds.size)) }
                OutlinedButton(onClick = onExportAll, modifier = Modifier.weight(1f)) {
                    Text(uiText("导出全部"))
                }
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(visibleSessions, key = { it.id }) { session ->
                ContextMenuArea(
                    items = {
                        listOf(
                            ContextMenuItem(
                                uiText(if (session.pinned) "取消置顶" else "置顶"),
                            ) { onTogglePin(session.id) },
                            ContextMenuItem(uiText("重命名")) { onRename(session) },
                            ContextMenuItem(uiText("导出 Markdown")) { onExport(session) },
                            ContextMenuItem(uiText("导出 JSON（遮罩）")) { onExportJson(session) },
                            ContextMenuItem(uiText("分享纯文本")) { onShare(session, "text") },
                            ContextMenuItem(uiText("分享图片")) { onShare(session, "image") },
                            ContextMenuItem(uiText("复制标题")) { onCopyTitle(session.title) },
                            ContextMenuItem(uiText("删除会话")) { onDelete(session.id) },
                        )
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .background(
                                if (session.id == currentId) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surface
                                },
                                MaterialTheme.shapes.small,
                            )
                            .border(
                                width = if (session.id == currentId) 1.5.dp else 1.dp,
                                color = if (session.id == currentId) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                                },
                                shape = MaterialTheme.shapes.small,
                            )
                            .selectable(
                                selected = session.id == currentId,
                                role = Role.Tab,
                                onClick = { onSwitch(session.id) },
                            )
                            .padding(vertical = 6.dp, horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (selecting) {
                            Checkbox(
                                checked = session.id in selectedIds,
                                onCheckedChange = { checked ->
                                    if (checked) {
                                        if (session.id !in selectedIds) selectedIds += session.id
                                    } else {
                                        selectedIds.remove(session.id)
                                    }
                                },
                            )
                        }
                        if (session.pinned) {
                            StatusBadge("置顶", BadgeTone.INFO)
                            Spacer(Modifier.width(YaoSpacing.xs))
                        }
                        if (session.unread && session.id != currentId) {
                            ui.StatusDot(active = true, tone = BadgeTone.WARNING)
                            Spacer(Modifier.width(YaoSpacing.xs))
                        }
                        Text(
                            session.title,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (session.unread) {
                                androidx.compose.ui.text.font.FontWeight.Bold
                            } else {
                                null
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TextButton(onClick = { onDelete(session.id) }, enabled = !busy) {
                            Text(uiText("删"))
                        }
                    }
                }
            }
            if (visibleSessions.size < filtered.size) {
                item(key = "load-more-sessions") {
                    TextButton(
                        onClick = { shownSessions += SESSION_PAGE_SIZE },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            uiTextFormat("加载更多会话（已显示 {0}/{1}）", visibleSessions.size, filtered.size),
                        )
                    }
                }
            }
            if (filtered.isEmpty()) {
                item {
                    EmptyState(
                        title = "无匹配会话",
                        hint = "换个关键词，或新建会话开始对话。",
                        actionLabel = "新建会话",
                        onAction = onNew,
                    )
                }
            }
        }
        // 入口分组（对话/工作区/服务与设置）：入口区独立滚动，
        // 会话列表不被入口挤没；MCP 独立按钮挂工作区组末尾。
        Column(
            // 多选导出时入口区让高，会话列表不被压没。
            modifier = Modifier.heightIn(max = if (selecting) 150.dp else 340.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LEFT_RAIL_GROUPS.forEach { group ->
                Text(
                    uiText(group.title),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                group.entries.forEach { entry ->
                    LeftRailButton(uiText(entry.label)) { onOpen(entry.key) }
                }
                if (group.title == "工作区与连接") {
                    mcp.McpServersButton(YaoServices.mcpStore, YaoServices.mcpManager)
                }
            }
        }
    }
}

@Composable
private fun RightPanel(session: ChatSession, toolNames: List<String>, attachments: List<String>) {
    Column(
        modifier = Modifier.width(YaoLayout.detailsPanelWidth).fillMaxHeight()
            .background(MaterialTheme.colorScheme.surfaceContainerLow, MaterialTheme.shapes.large)
            .border(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                MaterialTheme.shapes.large,
            )
            .padding(YaoLayout.panelInset)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(YaoSpacing.sm),
    ) {
        Text(uiText("详情"), style = MaterialTheme.typography.titleMedium)
        Text(uiTextFormat("会话：{0}", session.title), style = MaterialTheme.typography.bodySmall)
        Text(uiTextFormat("消息数：{0}", session.messages.size), style = MaterialTheme.typography.bodySmall)
        Text(
            uiTextFormat("更新时间：{0}", java.time.Instant.ofEpochMilli(session.updatedAt)),
            style = MaterialTheme.typography.bodySmall,
        )
        HorizontalDivider()
        Text(uiText("待发送附件"), style = MaterialTheme.typography.titleSmall)
        if (attachments.isEmpty()) {
            Text(uiText("无（拖文件进窗口添加）"), style = MaterialTheme.typography.bodySmall)
        } else {
            attachments.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        HorizontalDivider()
        Text(uiTextFormat("工具（{0}）", toolNames.size), style = MaterialTheme.typography.titleSmall)
        toolNames.forEach { toolName ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                ToolIcon(toolName, sizeDp = 18)
                Spacer(Modifier.width(6.dp))
                Text(toolName, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
            }
        }
        HorizontalDivider()
        Text(uiText("快捷键"), style = MaterialTheme.typography.titleSmall)
        Text(
            uiText("Ctrl+N 新建 · Ctrl+K 搜索 · Ctrl+Tab 切换会话\n") +
                uiText("Ctrl+, 设置 · Ctrl+` 终端面板\n") +
                uiText("Ctrl+B 左栏 · Ctrl+Shift+B 右栏"),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** 底部终端面板：只展示 terminal_exec 历史输出；PTY 交互终端留后续（JediTerm 评估，LGPL 链接方式待确认）。 */
@Composable
private fun TerminalPanel(history: List<String>) {
    Column(
        Modifier.fillMaxWidth().height(180.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(10.dp),
    ) {
        Text(
            uiText("终端（terminal_exec 历史；交互式 PTY 未做）"),
            style = MaterialTheme.typography.labelMedium,
        )
        val scroll = rememberScrollState()
        LaunchedEffect(history.size) { scroll.animateScrollTo(scroll.maxValue) }
        SelectionContainer {
            Text(
                if (history.isEmpty()) uiText("尚无终端命令记录。让 Yao 执行 terminal_exec 后在此查看输出。")
                else history.joinToString("\n\n"),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll),
            )
        }
    }
}

/** 设置分组标题：连接 / 权限与审批 / 技能 / 外观与输入 / 日志 / 备份。 */
@Composable
private fun SettingsSection(title: String, hint: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        HorizontalDivider()
        Text(uiText(title), style = MaterialTheme.typography.titleSmall)
        Text(
            uiText(hint),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 设置：按连接/权限/技能/外观/日志/备份分组，保存时保留其余字段不覆盖。 */
@Composable
private fun SettingsDialog(
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
    onOpenRelease: () -> Unit = {},
    onOpenOnboarding: () -> Unit = {},
) {
    YaoConfig.ensureLoaded()
    val existing = YaoConfig.settings
    var baseUrl by remember { mutableStateOf(existing.baseUrl) }
    var modelId by remember { mutableStateOf(existing.modelId) }
    var keyFilePath by remember { mutableStateOf(existing.keyFilePath) }
    var useWireStream by remember { mutableStateOf(existing.useWireStream) }
    var restrictedMode by remember { mutableStateOf(existing.restrictedMode) }
    var computerControl by remember { mutableStateOf(existing.computerControlEnabled) }
    var yoloMode by remember { mutableStateOf(existing.yoloMode) }
    var disabledSkills by remember { mutableStateOf(existing.disabledSkills.toSet()) }
    val skillResult = remember { runCatching { YaoServices.skillStore.list() } }
    val skillEntries = skillResult.getOrDefault(emptyList())
    if (skillResult.isFailure) {
        UserWarnings.postOnce(
            "settings-skill-list",
            "⚠️ 技能清单读取失败（设置里为空清单）: " +
                "${skillResult.exceptionOrNull()?.message}",
        )
    }
    var themeMode by remember { mutableStateOf(existing.themeMode) }
    var themePreset by remember { mutableStateOf(existing.themePreset) }
    var themeAccent by remember { mutableStateOf(existing.themeAccent) }
    var uiLanguage by remember { mutableStateOf(existing.uiLanguage) }
    var languageMenuExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(uiLanguage) { ui.UiLocalization.setPreference(uiLanguage) }
    val customThemesResult = remember {
        runCatching { YaoServices.themeStore.load().customThemes }
    }
    var customThemes by remember {
        mutableStateOf(customThemesResult.getOrDefault(emptyList()))
    }
    var themeImportText by remember { mutableStateOf("") }
    var themeMessage by remember {
        mutableStateOf(
            customThemesResult.exceptionOrNull()?.let {
                "自定义主题读取失败（清单可能不完整）: ${it.message}"
            } ?: "",
        )
    }
    val settingsClipboard = LocalClipboardManager.current
    var debugLog by remember { mutableStateOf(existing.debugLogEnabled) }
    var requestLog by remember { mutableStateOf(existing.requestLogEnabled) }
    var autoBackupMode by remember { mutableStateOf(existing.autoBackupMode) }
    var autoBackupKeep by remember { mutableStateOf(existing.autoBackupKeep.toString()) }
    var autoBackupDir by remember { mutableStateOf(existing.autoBackupDir) }
    var autoBackupIncludeWs by remember {
        mutableStateOf(existing.autoBackupIncludeWorkspace)
    }
    var sendShortcut by remember { mutableStateOf(existing.sendShortcut) }
    var browserOpenMode by remember { mutableStateOf(existing.browserOpenMode) }
    var cdpEnabled by remember { mutableStateOf(existing.cdpEnabled) }
    var cdpPort by remember { mutableStateOf(existing.cdpPort.toString()) }
    var terminalShell by remember { mutableStateOf(existing.terminalShell) }
    var terminalWslDistro by remember { mutableStateOf(existing.terminalWslDistro) }
    var terminalArgs by remember { mutableStateOf(existing.terminalArgs) }
    var terminalCwd by remember { mutableStateOf(existing.terminalCwd) }
    var terminalEnv by remember { mutableStateOf(existing.terminalEnv) }
    var subagentConcurrent by remember {
        mutableStateOf(existing.subagentMaxConcurrent.toString())
    }
    var minimizeToTray by remember { mutableStateOf(existing.minimizeToTray) }
    var launchAtStartup by remember { mutableStateOf(existing.launchAtStartup) }
    var globalHotkeyEnabled by remember { mutableStateOf(existing.globalHotkeyEnabled) }
    var wakeHotkey by remember { mutableStateOf(existing.wakeHotkey) }
    var quickAskHotkey by remember { mutableStateOf(existing.quickAskHotkey) }
    var systemMessage by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var settingsQuery by remember { mutableStateOf("") }
    val settingsMatches = filterSettingsGroups(settingsQuery)

    AlertDialog(
        onDismissRequest = {
            ui.UiLocalization.setPreference(YaoConfig.settings.uiLanguage)
            onDismiss()
        },
        title = { Text(uiText("设置")) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(YaoSpacing.md),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = settingsQuery,
                    onValueChange = { settingsQuery = it },
                    label = { Text(uiText("搜索设置项（标题/关键词）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (settingsQuery.isNotBlank()) {
                    if (settingsMatches.isEmpty()) {
                        Text(
                            uiText("无匹配设置项：换个关键词，或清空搜索查看全部。"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else {
                        Text(
                            uiText("命中：") + settingsMatches.joinToString("；") { group ->
                                group.title + "（" +
                                    group.entries.joinToString("、") { it.label } + "）"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (settingsGroupVisible(settingsQuery, "连接")) {
                SettingsSection("连接", "默认 API 地址、模型与密钥文件路径（不存密钥本身）")
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text(uiText("API 地址（https）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = modelId,
                    onValueChange = { modelId = it },
                    label = { Text(uiText("模型")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = keyFilePath,
                    onValueChange = { keyFilePath = it },
                    label = { Text(uiText("密钥文件路径（不存密钥本身）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("真实 SSE 流式"), modifier = Modifier.weight(1f))
                    Switch(checked = useWireStream, onCheckedChange = { useWireStream = it })
                }
                }
                if (settingsGroupVisible(settingsQuery, "权限与审批")) {
                SettingsSection("权限与审批", "受限模式、电脑控制与会话级免确认，默认关")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("终端受限模式（拦网络命令/根外路径）"), modifier = Modifier.weight(1f))
                    Switch(checked = restrictedMode, onCheckedChange = { restrictedMode = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("电脑控制（UIA/截图/键鼠）"), modifier = Modifier.weight(1f))
                    Switch(checked = computerControl, onCheckedChange = { computerControl = it })
                }
                if (computerControl) {
                    Text(
                        uiText("⚠️ 开启后助手可读取窗口控件、截图，并经单次确认后点击/打字操作本机桌面。") +
                            uiText("只在你盯着屏幕时开启，用完关掉。"),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("YOLO（会话级工具免确认）"), modifier = Modifier.weight(1f))
                    Switch(checked = yoloMode, onCheckedChange = { yoloMode = it })
                }
                if (yoloMode) {
                    Text(
                        uiText("⚠️ YOLO 开启后会话级工具不再弹确认；键鼠、删除类特殊工具仍每次单独确认。"),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OutlinedTextField(
                    value = subagentConcurrent,
                    onValueChange = { subagentConcurrent = it },
                    label = { Text(uiText("子代理并发上限（1-8，超出排队）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                }
                if (settingsGroupVisible(settingsQuery, "技能")) {
                SettingsSection("技能", ".yao/skills 下的技能开关")
                if (skillEntries.isEmpty()) {
                    Text(
                        uiText("暂无技能（把技能放进工作区 .yao/skills 后在此开关）"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (skillEntries.isNotEmpty()) {
                    skillEntries.forEach { entry ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (entry.error != null) uiTextFormat("{0}（损坏：{1}）", entry.name, entry.error)
                                else uiTextFormat("{0}：{1}", entry.name, entry.description),
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Switch(
                                checked = entry.name !in disabledSkills && entry.error == null,
                                enabled = entry.error == null,
                                onCheckedChange = { on ->
                                    disabledSkills =
                                        if (on) disabledSkills - entry.name
                                        else disabledSkills + entry.name
                                },
                            )
                        }
                    }
                }
                }
                if (settingsGroupVisible(settingsQuery, "外观与输入")) {
                SettingsSection("外观与输入", "主题预设、强调色、导入导出与发送快捷键")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("界面语言"), modifier = Modifier.weight(1f))
                    Box {
                        val selectedLanguage = ui.UiLocalization.languageOptions
                            .firstOrNull { it.preference == uiLanguage }?.labelKey ?: "跟随系统"
                        OutlinedButton(onClick = { languageMenuExpanded = true }) {
                            Text(uiText(selectedLanguage))
                        }
                        DropdownMenu(
                            expanded = languageMenuExpanded,
                            onDismissRequest = { languageMenuExpanded = false },
                        ) {
                            ui.UiLocalization.languageOptions.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(uiText(option.labelKey)) },
                                    onClick = {
                                        uiLanguage = option.preference
                                        languageMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(uiText("主题"), modifier = Modifier.weight(1f))
                    listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色")
                        .forEach { (value, label) ->
                            if (themeMode == value && themePreset.isBlank()) {
                                Button(onClick = { themeMode = value; themePreset = "" }) {
                                    Text(label)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { themeMode = value; themePreset = "" },
                                ) { Text(label) }
                            }
                        }
                }
                // 主题预设（深浅各几套）+ 自定义主题，点击实时预览、保存生效
                val allThemes = ui.THEME_PRESETS + customThemes
                allThemes.chunked(4).forEach { rowThemes ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        rowThemes.forEach { theme ->
                            val label = theme.name + if (theme.dark) "·深" else "·浅"
                            if (themePreset == theme.id) {
                                Button(onClick = {
                                    themePreset = theme.id
                                    themeMode = if (theme.dark) "dark" else "light"
                                }) { Text(label) }
                            } else {
                                OutlinedButton(onClick = {
                                    themePreset = theme.id
                                    themeMode = if (theme.dark) "dark" else "light"
                                }) { Text(label) }
                            }
                        }
                    }
                }
                val previewTheme = ui.resolveTheme(themePreset, customThemes)
                    ?: ui.THEME_PRESETS.first { it.dark == (themeMode == "dark") }
                val selectedAccent = themeAccent.ifBlank { previewTheme.accent }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(uiText("强调色"), modifier = Modifier.weight(1f))
                    ui.ACCENT_SWATCHES.forEach { hex ->
                        AccentColorSwatch(
                            colorHex = hex,
                            selected = selectedAccent.equals(hex, ignoreCase = true),
                            onSelect = { themeAccent = hex },
                        )
                    }
                }
                OutlinedTextField(
                    value = themeAccent,
                    onValueChange = { themeAccent = it },
                    label = { Text(uiText("自定义强调色 #RRGGBB（空沿用主题）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                // 实时预览：按当前选择生成配色样张（背景/表面/强调/正文）
                val previewScheme = runCatching {
                    ui.themeColorScheme(previewTheme, themeAccent)
                }.getOrNull()
                if (previewScheme != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                            .background(previewScheme.background, YaoShapes.medium)
                            .padding(10.dp),
                    ) {
                        Box(
                            Modifier.width(28.dp).height(28.dp)
                                .background(previewScheme.primary, YaoShapes.small),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                uiTextFormat("预览 {0}", previewTheme.name),
                                color = previewScheme.onBackground,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                uiText("正文与次级文字对比度已校验"),
                                color = previewScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Box(
                            Modifier.background(
                                previewScheme.primaryContainer, YaoShapes.small,
                            ).padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                uiText("徽标"),
                                color = previewScheme.onPrimaryContainer,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = {
                        runCatching {
                            settingsClipboard.setText(
                                AnnotatedString(ui.exportThemeJson(previewTheme)),
                            )
                        }.onSuccess { themeMessage = "主题 JSON 已复制到剪贴板" }
                            .onFailure { themeMessage = "导出失败: ${it.message}" }
                    }) { Text(uiText("导出当前主题 JSON")) }
                    if (customThemes.any { it.id == themePreset }) {
                        OutlinedButton(onClick = {
                            runCatching {
                                YaoServices.themeStore.save(
                                    ui.ThemeBook(
                                        customThemes.filter { it.id != themePreset },
                                    ),
                                )
                                customThemes = customThemes.filter { it.id != themePreset }
                                themePreset = ""
                            }.onSuccess { themeMessage = "已删除自定义主题" }
                                .onFailure { themeMessage = "删除失败: ${it.message}" }
                        }) { Text(uiText("删除该自定义主题")) }
                    }
                }
                OutlinedTextField(
                    value = themeImportText,
                    onValueChange = { themeImportText = it },
                    label = { Text(uiText("导入主题 JSON（粘贴后点导入）")) },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    enabled = themeImportText.isNotBlank(),
                    onClick = {
                        runCatching { YaoServices.themeStore.importTheme(themeImportText) }
                            .onSuccess { theme ->
                                val reloaded = runCatching {
                                    YaoServices.themeStore.load().customThemes
                                }
                                reloaded.exceptionOrNull()?.let { error ->
                                    themeMessage =
                                        "主题已导入但清单刷新失败: ${error.message}"
                                }
                                customThemes = reloaded.getOrDefault(customThemes)
                                themePreset = theme.id
                                themeMode = if (theme.dark) "dark" else "light"
                                themeImportText = ""
                                themeMessage = "已导入主题: ${theme.name}（保存后生效）"
                            }
                            .onFailure { themeMessage = "导入失败: ${it.message}" }
                    },
                ) { Text(uiText("导入主题")) }
                if (themeMessage.isNotEmpty()) {
                    Text(
                        themeMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(uiText("发送快捷键"), modifier = Modifier.weight(1f))
                    listOf("enter" to "Enter", "ctrlEnter" to "Ctrl+Enter")
                        .forEach { (value, label) ->
                            if (sendShortcut == value) {
                                Button(onClick = { sendShortcut = value }) { Text(label) }
                            } else {
                                OutlinedButton(onClick = { sendShortcut = value }) { Text(label) }
                            }
                        }
                }
                }
                if (settingsGroupVisible(settingsQuery, "浏览器")) {
                SettingsSection("浏览器", "链接打开方式与 CDP 桥（默认关）")
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(uiText("链接打开"), modifier = Modifier.weight(1f))
                    listOf("embedded" to "内嵌", "external" to "外部浏览器")
                        .forEach { (value, label) ->
                            if (browserOpenMode == value) {
                                Button(onClick = { browserOpenMode = value }) { Text(label) }
                            } else {
                                OutlinedButton(onClick = { browserOpenMode = value }) {
                                    Text(label)
                                }
                            }
                        }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("CDP 桥（控制外部 Chrome，默认关）"), modifier = Modifier.weight(1f))
                    Switch(checked = cdpEnabled, onCheckedChange = { cdpEnabled = it })
                }
                if (cdpEnabled) {
                    Text(
                        uiText("⚠️ 开启后助手可列页签、导航并读取外部 Chrome 页面文本（导航/取文本需审批）。") +
                            uiText("Chrome 须以 --remote-debugging-port 启动。"),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OutlinedTextField(
                    value = cdpPort,
                    onValueChange = { cdpPort = it },
                    label = { Text(uiText("CDP 调试端口")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                }
                if (settingsGroupVisible(settingsQuery, "默认终端")) {
                SettingsSection(
                    "默认终端",
                    "shell 选择（auto/pwsh/powershell/cmd/gitbash/wsl/bash/zsh/fish 或自定义路径）、" +
                        "启动参数、工作目录与环境变量（每行 KEY=VALUE，值可填 \$\$凭证名）",
                )
                OutlinedTextField(
                    value = terminalShell,
                    onValueChange = { terminalShell = it },
                    label = { Text(uiText("默认 shell")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = terminalWslDistro,
                        onValueChange = { terminalWslDistro = it },
                        label = { Text(uiText("WSL 发行版（可选）")) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = terminalArgs,
                        onValueChange = { terminalArgs = it },
                        label = { Text(uiText("启动参数")) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = terminalCwd,
                    onValueChange = { terminalCwd = it },
                    label = { Text(uiText("工作目录（空=工作区根）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = terminalEnv,
                    onValueChange = { terminalEnv = it },
                    label = { Text(uiText("环境变量（每行 KEY=VALUE）")) },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
                }
                if (settingsGroupVisible(settingsQuery, "发版与系统")) {
                SettingsSection(
                    "发版与系统",
                    "版本/更新/崩溃日志、首次向导、托盘与开机自启",
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = onOpenRelease) { Text(uiText("版本与更新")) }
                    OutlinedButton(onClick = onOpenOnboarding) { Text(uiText("重开首次向导")) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("关闭窗口最小化到托盘（重启生效）"), modifier = Modifier.weight(1f))
                    Switch(
                        checked = minimizeToTray,
                        onCheckedChange = { minimizeToTray = it },
                    )
                }
                Text(
                    platform.trayStatusText(minimizeToTray),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (minimizeToTray && !platform.traySupported()) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("开机自启"), modifier = Modifier.weight(1f))
                    Switch(
                        checked = launchAtStartup,
                        onCheckedChange = { enabled ->
                            // 立即登记/移除，失败显式报错并回退开关，不假装已开启。
                            runCatching { platform.applyLaunchAtStartup(enabled) }
                                .onSuccess { note ->
                                    launchAtStartup = enabled
                                    systemMessage = note + "（点保存后写入设置）"
                                }
                                .onFailure { error ->
                                    systemMessage = "开机自启设置失败: ${error.message}"
                                }
                        },
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("全局热键（重启生效）"), modifier = Modifier.weight(1f))
                    Switch(
                        checked = globalHotkeyEnabled,
                        onCheckedChange = { globalHotkeyEnabled = it },
                    )
                }
                Text(
                    platform.globalHotkeySupportText(platform.hostOs()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = wakeHotkey,
                    onValueChange = { wakeHotkey = it },
                    label = { Text(uiText("唤起窗口热键（如 ctrl+alt+y）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = quickAskHotkey,
                    onValueChange = { quickAskHotkey = it },
                    label = { Text(uiText("快速提问热键（如 ctrl+alt+space）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (systemMessage.isNotEmpty()) {
                    Text(
                        systemMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                }
                if (settingsGroupVisible(settingsQuery, "日志")) {
                SettingsSection("日志", "诊断与请求日志，默认关")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("D 级诊断日志（默认关）"), modifier = Modifier.weight(1f))
                    Switch(checked = debugLog, onCheckedChange = { debugLog = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("请求日志（默认关，脱敏后记录）"), modifier = Modifier.weight(1f))
                    Switch(checked = requestLog, onCheckedChange = { requestLog = it })
                }
                }
                if (settingsGroupVisible(settingsQuery, "备份")) {
                SettingsSection("备份", "定时自动备份周期与保留份数")
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(uiText("周期"), modifier = Modifier.weight(1f))
                    listOf("off" to "关", "daily" to "每日", "weekly" to "每周")
                        .forEach { (value, label) ->
                            if (autoBackupMode == value) {
                                Button(onClick = { autoBackupMode = value }) { Text(label) }
                            } else {
                                OutlinedButton(onClick = { autoBackupMode = value }) {
                                    Text(label)
                                }
                            }
                        }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = autoBackupKeep,
                        onValueChange = { autoBackupKeep = it },
                        label = { Text(uiText("保留份数")) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = autoBackupDir,
                        onValueChange = { autoBackupDir = it },
                        label = { Text(uiText("目录（空=.yao-backups/auto）")) },
                        singleLine = true,
                        modifier = Modifier.weight(2f),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("包含工作区文件"), modifier = Modifier.weight(1f))
                    Switch(
                        checked = autoBackupIncludeWs,
                        onCheckedChange = { autoBackupIncludeWs = it },
                    )
                }
                Text(
                    uiText("上次自动备份：") + if (existing.lastAutoBackupAt > 0) {
                        java.time.Instant.ofEpochMilli(existing.lastAutoBackupAt).toString()
                    } else {
                        "从未"
                    } + uiText("；失败会在聊天区显式提示并下轮重试。"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                try {
                    YaoConfig.updateSettings(
                        YaoConfig.settings.copy(
                            baseUrl = baseUrl,
                            modelId = modelId,
                            keyFilePath = keyFilePath,
                            useWireStream = useWireStream,
                            restrictedMode = restrictedMode,
                            computerControlEnabled = computerControl,
                            yoloMode = yoloMode,
                            disabledSkills = disabledSkills.sorted(),
                            themeMode = themeMode,
                            themePreset = themePreset,
                            themeAccent = themeAccent,
                            uiLanguage = uiLanguage,
                            sendShortcut = sendShortcut,
                            debugLogEnabled = debugLog,
                            requestLogEnabled = requestLog,
                            autoBackupMode = autoBackupMode,
                            autoBackupKeep = autoBackupKeep.trim().toIntOrNull()
                                ?: existing.autoBackupKeep,
                            autoBackupDir = autoBackupDir,
                            autoBackupIncludeWorkspace = autoBackupIncludeWs,
                            browserOpenMode = browserOpenMode,
                            cdpEnabled = cdpEnabled,
                            cdpPort = cdpPort.trim().toIntOrNull() ?: existing.cdpPort,
                            terminalShell = terminalShell,
                            terminalWslDistro = terminalWslDistro,
                            terminalArgs = terminalArgs,
                            terminalCwd = terminalCwd,
                            terminalEnv = terminalEnv,
                            subagentMaxConcurrent = subagentConcurrent.trim()
                                .toIntOrNull() ?: existing.subagentMaxConcurrent,
                            minimizeToTray = minimizeToTray,
                            launchAtStartup = launchAtStartup,
                            globalHotkeyEnabled = globalHotkeyEnabled,
                            wakeHotkey = wakeHotkey,
                            quickAskHotkey = quickAskHotkey,
                        ).also {
                            localtools.validateTerminalConfig(
                                localtools.TerminalConfig(
                                    shell = it.terminalShell,
                                    wslDistro = it.terminalWslDistro,
                                    args = it.terminalArgs,
                                    cwd = it.terminalCwd,
                                    envText = it.terminalEnv,
                                ),
                            )
                        },
                    )
                    onSaved()
                } catch (e: Exception) {
                    error = e.message
                }
            }) { Text(uiText("保存")) }
        },
        dismissButton = {
            TextButton(onClick = {
                ui.UiLocalization.setPreference(YaoConfig.settings.uiLanguage)
                onDismiss()
            }) { Text(uiText("取消")) }
        },
    )
}


/** 图片预览解码：按尺寸抽样到长边约 2048 内；格式不受支持（如 WebP 无解码器）返回 null。 */
private fun decodePreviewBitmap(openStream: () -> InputStream?): ImageBitmap? {
    val stream = openStream() ?: return null
    return stream.use { input ->
        val imageInput = javax.imageio.ImageIO.createImageInputStream(input)
            ?: return@use null
        imageInput.use { iis ->
            val readers = javax.imageio.ImageIO.getImageReaders(iis)
            if (!readers.hasNext()) return@use null
            val reader = readers.next()
            try {
                reader.input = iis
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width <= 0 || height <= 0) return@use null
                val param = reader.defaultReadParam
                val subsample = (maxOf(width, height) / 2048).coerceAtLeast(1)
                if (subsample > 1) {
                    param.setSourceSubsampling(subsample, subsample, 0, 0)
                }
                reader.read(0, param)?.toComposeImageBitmap()
            } finally {
                reader.dispose()
            }
        }
    }
}

private sealed interface ImagePreviewState {
    data object Loading : ImagePreviewState
    data class Ready(val bitmap: ImageBitmap) : ImagePreviewState
    data object Failed : ImagePreviewState
}

/** 异步图片预览：解码在 IO 线程，组合线程只显示加载/失败占位，不卡界面。 */
@Composable
private fun AsyncImagePreview(
    cacheKey: String,
    contentDescription: String,
    failureText: String,
    decode: () -> ImageBitmap?,
) {
    val state by produceState<ImagePreviewState>(ImagePreviewState.Loading, cacheKey) {
        value = try {
            val bitmap = withContext(Dispatchers.IO) { decode() }
            if (bitmap != null) ImagePreviewState.Ready(bitmap)
            else ImagePreviewState.Failed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ImagePreviewState.Failed
        }
    }
    when (val current = state) {
        ImagePreviewState.Loading -> Text(uiText("图片预览加载中…"))
        is ImagePreviewState.Ready -> androidx.compose.foundation.Image(
            bitmap = current.bitmap,
            contentDescription = contentDescription,
            modifier = Modifier.heightIn(max = 320.dp),
        )
        ImagePreviewState.Failed -> Text(failureText)
    }
}

/**
 * 媒体预览行：file: 本地图片异步内嵌显示；data:image 限大小解码显示、
 * 超限只写大小，原文永不渲染；其余地址只写短标签。视频显示占位与
 * 外部播放按钮（内嵌播放未做）。打开原图只认 file: 本地路径，
 * data: 与其他地址给显式提示。
 */
@Composable
private fun MediaPreviewLine(line: ChatLine) {
    val path = line.mediaPath ?: return
    val info = remember(path, line.mediaIsVideo) {
        classifyChatMedia(path, line.mediaIsVideo)
    }
    val file = remember(path) { localMediaFile(path) }
    var hint by remember(path) { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when {
            line.mediaIsVideo -> Text(info.label)
            info.kind == ChatMediaKind.LOCAL_FILE && file != null && file.isFile -> {
                if (file.length() > MAX_LOCAL_IMAGE_PREVIEW_BYTES) {
                    Text(uiTextFormat("{0}（超过 20 MB，仅显示文件名，可打开原图）", info.label))
                } else {
                    AsyncImagePreview(
                        cacheKey = "${file.absolutePath}:${file.lastModified()}:${file.length()}",
                        contentDescription = file.name,
                        failureText = "图片预览失败或格式不受支持（如 WebP）：${file.name}，可打开原图",
                    ) {
                        decodePreviewBitmap { file.inputStream() }
                    }
                }
            }
            info.kind == ChatMediaKind.DATA_IMAGE -> {
                val bytes = info.approxBytes ?: 0L
                if (bytes in 1..MAX_DATA_IMAGE_PREVIEW_BYTES) {
                    AsyncImagePreview(
                        // cacheKey 只用大小与 mime，不把整段 base64 当键反复比对。
                        cacheKey = "data:${info.mimeType}:$bytes:${path.length}:${path.hashCode()}",
                        contentDescription = info.label,
                        failureText = "${info.label}（格式不受支持，如 WebP，未能内嵌预览）",
                    ) {
                        val trimmed = path.trim()
                        val comma = trimmed.indexOf(',')
                        val header = if (comma >= 0) trimmed.substring(0, comma) else ""
                        if (comma < 0 || !header.contains(";base64", ignoreCase = true)) {
                            null
                        } else {
                            val decoded = Base64.getMimeDecoder()
                                .decode(trimmed.substring(comma + 1))
                            if (decoded.size > MAX_DATA_IMAGE_PREVIEW_BYTES) null
                            else decodePreviewBitmap { decoded.inputStream() }
                        }
                    }
                } else {
                    Text(
                        info.label + if (bytes > MAX_DATA_IMAGE_PREVIEW_BYTES) {
                            "（超过 2 MB，仅显示大小）"
                        } else {
                            "（内嵌数据为空）"
                        },
                    )
                }
            }
            else -> Text(info.label)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(onClick = {
                hint = when {
                    info.kind == ChatMediaKind.DATA_IMAGE ->
                        "内嵌图片（data:）没有本地文件，无法用外部程序打开原图；" +
                            "上方为限大小的内嵌预览。"
                    file != null && file.isFile -> runCatching {
                        Desktop.getDesktop().open(file)
                        ""
                    }.getOrElse { "打开失败：${it.message}" }
                    info.kind == ChatMediaKind.LOCAL_FILE ->
                        "本地文件不存在或不可读，未打开。"
                    else -> "仅支持打开 file: 本地路径，当前地址未打开。"
                }
            }) { Text(if (line.mediaIsVideo) uiText("外部播放") else uiText("打开原图")) }
            Text(
                file?.absolutePath ?: info.label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (hint.isNotEmpty()) {
            Text(
                hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
