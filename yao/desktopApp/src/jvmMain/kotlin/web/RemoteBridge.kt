package web

/** 待审批项的远程展示形状：入参已遮罩，只给摘要。 */
data class PendingApprovalInfo(
    val id: String,
    val toolName: String,
    val inputSummary: String,
    /** SESSION=会话级可本会话允许；SINGLE=特殊单次，每次单独确认。 */
    val tier: String,
)

enum class RemoteSendResult { ACCEPTED, BUSY, NO_SESSION, UNAVAILABLE }

/**
 * 桌面 UI 注册的远程控制回调。Web 写接口只经此桥触达聊天状态，
 * 不直接改会话文件；生成、审批、停止都走与本地 UI 相同的路径。
 */
interface RemoteHandlers {
    fun busy(): Boolean
    fun send(sessionId: String, text: String): RemoteSendResult
    fun stop(): Boolean
    fun pendingApproval(): PendingApprovalInfo?
    /** id 与当前待审批项不匹配返回 false（防过期决定误落到新请求上）。 */
    fun resolveApproval(id: String, allowed: Boolean, allowSession: Boolean): Boolean
    /** 切到目标会话（调试接口最小写动作）；不存在或生成中返回 false。 */
    fun switchSession(sessionId: String): Boolean = false
    /** 新建会话并返回 id；生成中或界面未就绪返回 null（远程新建用）。 */
    fun createSession(): String? = null
    /** 目标会话生成中的流式文本快照（SSE live 事件）；无则 null。 */
    fun liveText(sessionId: String): String? = null
}

object RemoteBridge {
    @Volatile
    var handlers: RemoteHandlers? = null
}
