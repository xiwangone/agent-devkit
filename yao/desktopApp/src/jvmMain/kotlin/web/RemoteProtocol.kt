package web

/**
 * 安卓远程对接协议（在既有写接口基础上补齐）：
 * - 会话列表 GET /api/sessions、详情 GET /api/sessions/{id}、
 *   新建 POST /api/sessions、发消息 POST /api/sessions/{id}/messages。
 * - 消息流式 GET /api/sessions/{id}/events（SSE）：snapshot 全量消息、
 *   live 生成中文本、message 消息更新、heartbeat 保活、done 本轮结束；
 *   客户端断开或时长上限到达后重连即可（?durationMs= 上限 120 秒，
 *   ?once=1 只发 snapshot 后结束，便于轮询兜底与自检）。
 * - 审批推送 GET /api/approvals/events（SSE，选 SSE 而非长轮询：
 *   与消息流同一通道形态、EventSource 原生重连、服务端无挂起请求池）：
 *   approval 事件带当前待审批项或 null，变化时推送。
 * - 配对 POST /api/pair {code,label} 换绑定 token（见 Pairing.kt）。
 * 鉴权沿用 token 口径（Authorization: Bearer 或 ?token=，EventSource
 * 无法设头时用查询参数）；主 token 与已配对 token 均可，限速审计不变。
 */
const val REMOTE_PROTOCOL_VERSION = 2

val REMOTE_CAPABILITIES: List<String> = listOf(
    "sessions", "session-create", "send", "stop",
    "approvals", "approval-events-sse", "message-events-sse", "pairing",
)

/**
 * SSE 事件帧格式化：event/id/data 行 + 空行结尾；data 多行时逐行
 * 前缀 data:，保证 JSON 含换行也不破坏帧边界。
 */
fun formatSseEvent(event: String, data: String, id: String? = null): String {
    val builder = StringBuilder()
    if (!id.isNullOrBlank()) builder.append("id: ").append(id).append('\n')
    builder.append("event: ").append(event).append('\n')
    data.split('\n').forEach { line ->
        builder.append("data: ").append(line).append('\n')
    }
    builder.append('\n')
    return builder.toString()
}

/** SSE 保活注释帧。 */
fun formatSseHeartbeat(): String = ": heartbeat\n\n"

/** SSE 连接时长参数规整：默认 60 秒，钳制 1..120 秒。 */
fun sseDurationMillis(raw: String?): Long =
    (raw?.toLongOrNull() ?: 60_000L).coerceIn(1_000L, 120_000L)
