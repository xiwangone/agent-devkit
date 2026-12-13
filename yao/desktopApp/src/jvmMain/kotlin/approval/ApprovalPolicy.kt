package approval

/**
 * 工具审批分级（与移动端同一口径）：
 * - [SESSION] 会话级：用户点「本会话允许」后本会话内不再弹，YOLO 模式直接放行；
 * - [SPECIAL_SINGLE] 特殊单次：低频高风险动作，每次单独确认，
 *   会话允许与 YOLO 都不覆盖。
 * 单次确认只留给低频动作，日常高频操作走会话级，避免点烦了开全局放行。
 */
enum class ApprovalTier { SESSION, SPECIAL_SINGLE }

/** 特殊单次工具：抢桌面键鼠、删除类、凭证导出类。新增此类工具必须登记到这里。 */
val SPECIAL_SINGLE_TOOLS: Set<String> = setOf(
    "computer_input",
    "connector_delete",
    "vault_delete",
    "vault_export_file",
)

fun approvalTier(toolName: String): ApprovalTier =
    if (toolName in SPECIAL_SINGLE_TOOLS) ApprovalTier.SPECIAL_SINGLE else ApprovalTier.SESSION

enum class ApprovalDecision { AUTO_ALLOW, PROMPT }

/**
 * 审批判定（纯函数）：工具未声明需审批 → 放行；特殊单次 → 永远弹；
 * 会话已允许或 YOLO 开启 → 放行；其余弹确认。
 */
/**
 * 「本会话允许」的作用域：只绑一个会话 id。切换/新建到别的会话即失效，
 * 切回原会话也不恢复（须重新确认），不跨会话泄漏。
 */
class SessionApprovalScope {
    private var currentSessionId: String = ""
    private var allowedSessionId: String? = null

    /** 当前会话是否已点过「本会话允许」。 */
    fun isAllowed(): Boolean =
        currentSessionId.isNotBlank() && allowedSessionId == currentSessionId

    /** 绑定当前会话；与已允许会话不同则清掉允许状态。 */
    fun bind(sessionId: String) {
        if (sessionId != allowedSessionId) allowedSessionId = null
        currentSessionId = sessionId
    }

    /** 记录当前会话的「本会话允许」（无当前会话时不记录）。 */
    fun allowCurrent() {
        if (currentSessionId.isNotBlank()) allowedSessionId = currentSessionId
    }

    fun reset() {
        allowedSessionId = null
    }
}

fun decideApproval(
    toolName: String,
    declaredApproval: Boolean,
    sessionAllowed: Boolean,
    yoloMode: Boolean,
): ApprovalDecision {
    if (!declaredApproval) return ApprovalDecision.AUTO_ALLOW
    if (approvalTier(toolName) == ApprovalTier.SPECIAL_SINGLE) return ApprovalDecision.PROMPT
    if (sessionAllowed || yoloMode) return ApprovalDecision.AUTO_ALLOW
    return ApprovalDecision.PROMPT
}
