package web

import ChatSession
import FileSystemWorkspaceIO
import SessionStore
import YaoConfig
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.delay
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.lang.management.ManagementFactory
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * 内嵌 Web 服务：默认关、手动开启，默认只绑 127.0.0.1；
 * 局域网绑定（0.0.0.0）须在设置里显式选择并确认警告。
 * 全部接口要 token 鉴权（Authorization: Bearer 或 ?token=），
 * 按来源 IP 限速：读 120/分钟，写 30/分钟（单独计数、更严）。
 * 写操作（发消息/审批决定/停止生成）经 RemoteBridge 走本地 UI
 * 相同路径，并写审计日志（来源 IP + 动作，不记 token 与密钥）。
 */
data class WebServerConfig(
    val port: Int = 8765,
    val lan: Boolean = false,
    val token: String,
    /** 外部 AI 调试接口（/debug/…）：默认关，开启须独立 token 且只认回环来源。 */
    val debugEnabled: Boolean = false,
    val debugToken: String = "",
)

/**
 * 绑定选项校验；不合法抛 IllegalArgumentException，消息可直接展示。
 * 返回 token 已 trim 的配置，启动与鉴权都用返回值，避免粘贴带空白的
 * token 存进设置后与请求头里的干净值对不上。
 */
fun validateWebBind(config: WebServerConfig): WebServerConfig {
    val trimmed = config.copy(
        token = config.token.trim(),
        debugToken = config.debugToken.trim(),
    )
    require(trimmed.token.isNotBlank()) { "Web 服务 token 不能为空" }
    require(trimmed.port in 1..65535) { "端口不合法: ${trimmed.port}" }
    if (trimmed.debugEnabled) {
        require(trimmed.debugToken.length >= DEBUG_MIN_TOKEN_LENGTH) {
            "开启调试接口须先设置至少 $DEBUG_MIN_TOKEN_LENGTH 字符的独立 debug token"
        }
        require(trimmed.debugToken != trimmed.token) {
            "debug token 必须与 Web token 不同"
        }
    }
    return trimmed
}

/**
 * 解析 Authorization 头里的 Bearer token：scheme 大小写不敏感
 * （bearer/Bearer/BEARER 都认），scheme 与 token 间任意空白。
 * 无 scheme 的裸值按旧行为原样返回（与期望值比对时自然不匹配
 * Basic 等其他 scheme 的整段值）；空白返回 null。
 */
fun parseBearerToken(authorization: String?): String? {
    val value = authorization?.trim().orEmpty()
    if (value.isEmpty()) return null
    val separator = value.indexOfFirst { it.isWhitespace() }
    if (separator > 0 && value.substring(0, separator).equals("bearer", ignoreCase = true)) {
        return value.substring(separator).trim().takeIf { it.isNotEmpty() }
    }
    if (value.equals("bearer", ignoreCase = true)) return null
    return value
}

/**
 * 调试接口出示的 token：专用头非空优先；专用头为空/空白时回退到
 * Authorization Bearer，不因空头挡住正确的 Bearer。
 */
fun presentedDebugToken(debugHeader: String?, authorization: String?): String? =
    debugHeader?.trim()?.takeIf { it.isNotEmpty() } ?: parseBearerToken(authorization)

/** Web 接口出示的 token：Authorization 非空优先，空白时回退 ?token=。 */
fun presentedWebToken(authorization: String?, queryToken: String?): String? =
    parseBearerToken(authorization) ?: queryToken?.trim()?.takeIf { it.isNotEmpty() }

fun webBindHost(lan: Boolean): String = if (lan) "0.0.0.0" else "127.0.0.1"

/**
 * 启动后可访问地址清单：仅本机时只给 127.0.0.1；局域网时附各网卡
 * IPv4 地址，尾网段（100.64.0.0/10）标注为尾网地址。
 */
fun accessibleAddresses(
    config: WebServerConfig,
    interfaces: () -> List<NetworkInterface> = {
        NetworkInterface.getNetworkInterfaces().toList()
    },
): List<String> {
    val urls = mutableListOf("http://127.0.0.1:${config.port}/")
    if (!config.lan) return urls
    val seen = mutableSetOf<String>()
    runCatching {
        interfaces()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .forEach { addr ->
                val ip = addr.hostAddress
                if (!seen.add(ip)) return@forEach
                val octets = ip.split(".").mapNotNull { it.toIntOrNull() }
                val tailnet = octets.size == 4 && octets[0] == 100 && octets[1] in 64..127
                urls += "http://$ip:${config.port}/" + if (tailnet) "（尾网）" else "（局域网）"
            }
    }.onFailure { error ->
        // 枚举网卡失败显式提示：只剩本机地址不等于局域网不可达。
        yao.UserWarnings.postOnce(
            "accessible-addresses-failed",
            "⚠️ 网卡地址枚举失败，可访问地址只列本机 127.0.0.1" +
                "（局域网/尾网地址未列出）: ${error.message}",
        )
    }
    return urls
}

class RateLimiter(
    private val maxPerWindow: Int = 120,
    private val windowMillis: Long = 60_000,
) {
    private val hits = ConcurrentHashMap<String, ArrayDeque<Long>>()

    /** 窗口内未超限返回 true 并记一次；超限返回 false。 */
    fun allow(key: String, now: Long = System.currentTimeMillis()): Boolean {
        val deque = hits.computeIfAbsent(key) { ArrayDeque() }
        synchronized(deque) {
            while (deque.isNotEmpty() && now - deque.first() >= windowMillis) {
                deque.removeFirst()
            }
            if (deque.size >= maxPerWindow) return false
            deque.addLast(now)
            return true
        }
    }
}

fun generateWebToken(): String {
    val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

internal fun tokenMatches(expected: String, presented: String?): Boolean {
    val expectedTrimmed = expected.trim()
    val presentedTrimmed = presented?.trim().orEmpty()
    if (expectedTrimmed.isEmpty() || presentedTrimmed.isEmpty()) return false
    return MessageDigest.isEqual(
        expectedTrimmed.encodeToByteArray(),
        presentedTrimmed.encodeToByteArray(),
    )
}

/** 默认审计落点：工作区 .yao/web-audit.log，按设置大小轮转，失败显式提示不阻断请求。 */
fun defaultWebAuditSink(): (String) -> Unit {
    YaoConfig.ensureLoaded()
    val settings = YaoConfig.settings
    return RotatingAuditSink(
        file = FileSystemWorkspaceIO.defaultRoot().resolve(".yao/web-audit.log"),
        maxBytes = settings.auditLogMaxKb.toLong() * 1024,
        keep = settings.auditLogKeep,
        label = "Web",
    )
}

@Serializable
private data class SessionSummary(val id: String, val title: String, val updatedAt: Long, val messageCount: Int)

@Serializable
private data class SessionDetail(val id: String, val title: String, val messages: List<MessageText>)

@Serializable
private data class MessageText(val role: String, val text: String)

@Serializable
private data class PendingApprovalDto(
    val id: String,
    val toolName: String,
    val inputSummary: String,
    val tier: String,
)

class YaoWebServer(
    private val sessionStore: SessionStore,
    private val rateLimiter: RateLimiter = RateLimiter(),
    private val writeRateLimiter: RateLimiter = RateLimiter(maxPerWindow = 30),
    private val handlersProvider: () -> RemoteHandlers? = { RemoteBridge.handlers },
    private val auditSink: (String) -> Unit = defaultWebAuditSink(),
    private val debugRateLimiter: RateLimiter = RateLimiter(maxPerWindow = 60),
    private val debugWriteRateLimiter: RateLimiter = RateLimiter(maxPerWindow = 10),
    private val debugProvider: DebugDataProvider? = null,
    private val debugAuditSink: (String) -> Unit = defaultDebugAuditSink(),
    /** 来源地址变换（默认原样）；单测用它模拟非回环来源。 */
    private val remoteAddressProvider: (String) -> String = { it },
    /** 配对码管理器（桌面生成、手机提交校验，见 Pairing.kt）。 */
    val pairingManager: PairingManager = PairingManager(),
    /** 已配对设备清单提供者（鉴权时读，撤销后立即失效）。 */
    private val pairedDevicesProvider: () -> List<PairedDevice> = { emptyList() },
    /** 配对成功回调（落盘绑定 token 哈希）；失败抛错时接口显式报错。 */
    private val onPaired: (PairedDevice) -> Unit = {},
    private val pairingRateLimiter: RateLimiter = RateLimiter(maxPerWindow = 10),
) {
    private val debugData: DebugDataProvider by lazy {
        debugProvider ?: DefaultDebugDataProvider(sessionStore)
    }
    @Volatile
    private var startedAtMillis: Long = 0
    private var server: EmbeddedServer<*, *>? = null
    @Volatile
    var runningConfig: WebServerConfig? = null
        private set

    val isRunning: Boolean get() = server != null

    fun start(config: WebServerConfig) {
        check(server == null) { "Web 服务已在运行" }
        // 用校验后 trim 过的配置启动，runningConfig 与鉴权口径一致。
        val config = validateWebBind(config)
        val host = webBindHost(config.lan)
        val json = Json { encodeDefaults = true }
        server = embeddedServer(CIO, port = config.port, host = host) {
            routing {
                get("/") {
                    if (!guard(call, config)) return@get
                    call.respondText(statusPage(), ContentType.Text.Html)
                }
                get("/api/status") {
                    if (!guard(call, config)) return@get
                    val busy = handlersProvider()?.busy() ?: false
                    val capabilities = REMOTE_CAPABILITIES
                        .joinToString(",") { "\"$it\"" }
                    call.respondText(
                        """{"ok":true,"service":"yao-desktop","version":"${YaoConfig.VERSION}",""" +
                            """"protocol":$REMOTE_PROTOCOL_VERSION,"capabilities":[$capabilities],""" +
                            """"busy":$busy}""",
                        ContentType.Application.Json,
                    )
                }
                get("/api/sessions") {
                    if (!guard(call, config)) return@get
                    val summaries = sessionStore.load()
                        .sortedByDescending { it.updatedAt }
                        .map { SessionSummary(it.id, it.title, it.updatedAt, it.messages.size) }
                    call.respondText(
                        json.encodeToString(
                            kotlinx.serialization.builtins.ListSerializer(SessionSummary.serializer()),
                            summaries,
                        ),
                        ContentType.Application.Json,
                    )
                }
                get("/api/sessions/{id}") {
                    if (!guard(call, config)) return@get
                    val id = call.parameters["id"]
                    val session = sessionStore.load().firstOrNull { it.id == id }
                    if (session == null) {
                        call.respondText(
                            """{"error":"session not found"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.NotFound,
                        )
                        return@get
                    }
                    call.respondText(
                        json.encodeToString(SessionDetail.serializer(), session.toDetail()),
                        ContentType.Application.Json,
                    )
                }
                get("/api/approvals/pending") {
                    if (!guard(call, config)) return@get
                    val pending = handlersProvider()?.pendingApproval()
                    val body = if (pending == null) {
                        """{"pending":null}"""
                    } else {
                        val dto = PendingApprovalDto(
                            pending.id, pending.toolName, pending.inputSummary, pending.tier,
                        )
                        """{"pending":${json.encodeToString(PendingApprovalDto.serializer(), dto)}}"""
                    }
                    call.respondText(body, ContentType.Application.Json)
                }
                post("/api/sessions/{id}/messages") {
                    if (!guard(call, config, write = true)) return@post
                    val id = call.parameters["id"].orEmpty()
                    val text = parseJsonBody(call)?.get("text")
                        ?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    when {
                        text.isEmpty() || text.length > MAX_MESSAGE_CHARS -> {
                            audit(call, "send", "rejected:invalid-text session=$id")
                            call.respondText(
                                """{"error":"text required, max $MAX_MESSAGE_CHARS chars"}""",
                                ContentType.Application.Json, HttpStatusCode.BadRequest,
                            )
                        }
                        else -> {
                            val handlers = handlersProvider()
                            if (handlers == null) {
                                audit(call, "send", "rejected:unavailable session=$id")
                                call.respondText(
                                    """{"error":"remote control unavailable"}""",
                                    ContentType.Application.Json, HttpStatusCode.ServiceUnavailable,
                                )
                                return@post
                            }
                            when (handlers.send(id, text)) {
                                RemoteSendResult.ACCEPTED -> {
                                    audit(call, "send", "accepted session=$id chars=${text.length}")
                                    call.respondText(
                                        """{"ok":true,"sessionId":"$id"}""",
                                        ContentType.Application.Json, HttpStatusCode.Accepted,
                                    )
                                }
                                RemoteSendResult.BUSY -> {
                                    audit(call, "send", "rejected:busy session=$id")
                                    call.respondText(
                                        """{"error":"busy"}""",
                                        ContentType.Application.Json, HttpStatusCode.Conflict,
                                    )
                                }
                                RemoteSendResult.NO_SESSION -> {
                                    audit(call, "send", "rejected:no-session session=$id")
                                    call.respondText(
                                        """{"error":"session not found"}""",
                                        ContentType.Application.Json, HttpStatusCode.NotFound,
                                    )
                                }
                                RemoteSendResult.UNAVAILABLE -> {
                                    audit(call, "send", "rejected:unavailable session=$id")
                                    call.respondText(
                                        """{"error":"remote control unavailable"}""",
                                        ContentType.Application.Json, HttpStatusCode.ServiceUnavailable,
                                    )
                                }
                            }
                        }
                    }
                }
                post("/api/approvals/{id}/decision") {
                    if (!guard(call, config, write = true)) return@post
                    val id = call.parameters["id"].orEmpty()
                    val body = parseJsonBody(call)
                    val allowed = body?.get("allowed")?.jsonPrimitive?.booleanOrNull
                    val allowSession = body?.get("allowSession")
                        ?.jsonPrimitive?.booleanOrNull ?: false
                    if (allowed == null) {
                        audit(call, "approval", "rejected:invalid-body id=$id")
                        call.respondText(
                            """{"error":"allowed (boolean) required"}""",
                            ContentType.Application.Json, HttpStatusCode.BadRequest,
                        )
                        return@post
                    }
                    val handlers = handlersProvider()
                    if (handlers == null) {
                        audit(call, "approval", "rejected:unavailable id=$id")
                        call.respondText(
                            """{"error":"remote control unavailable"}""",
                            ContentType.Application.Json, HttpStatusCode.ServiceUnavailable,
                        )
                        return@post
                    }
                    val resolved = handlers.resolveApproval(id, allowed, allowSession)
                    audit(
                        call, "approval",
                        "id=$id allowed=$allowed allowSession=$allowSession resolved=$resolved",
                    )
                    if (resolved) {
                        call.respondText("""{"ok":true}""", ContentType.Application.Json)
                    } else {
                        call.respondText(
                            """{"error":"no matching pending approval"}""",
                            ContentType.Application.Json, HttpStatusCode.NotFound,
                        )
                    }
                }
                post("/api/stop") {
                    if (!guard(call, config, write = true)) return@post
                    val handlers = handlersProvider()
                    if (handlers == null) {
                        audit(call, "stop", "rejected:unavailable")
                        call.respondText(
                            """{"error":"remote control unavailable"}""",
                            ContentType.Application.Json, HttpStatusCode.ServiceUnavailable,
                        )
                        return@post
                    }
                    val stopped = handlers.stop()
                    audit(call, "stop", "stopped=$stopped")
                    call.respondText(
                        """{"ok":true,"stopped":$stopped}""",
                        ContentType.Application.Json,
                    )
                }
                post("/api/sessions") {
                    if (!guard(call, config, write = true)) return@post
                    val handlers = handlersProvider()
                    val newId = handlers?.createSession()
                    if (newId == null) {
                        audit(call, "create-session", "rejected:unavailable-or-busy")
                        call.respondText(
                            """{"error":"remote control unavailable or busy"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.ServiceUnavailable,
                        )
                        return@post
                    }
                    audit(call, "create-session", "accepted session=$newId")
                    call.respondText(
                        """{"ok":true,"sessionId":"$newId"}""",
                        ContentType.Application.Json, HttpStatusCode.Created,
                    )
                }
                post("/api/pair") {
                    // 配对端点本身无 token（配对码即凭据）：单独限速 + 审计，
                    // 审计只记结果不记配对码与 token。
                    val remote = call.request.local.remoteAddress
                    if (!pairingRateLimiter.allow(remote)) {
                        auditLine(remote, "pair", "rejected:rate-limited")
                        call.respondText(
                            """{"error":"rate limited"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.TooManyRequests,
                        )
                        return@post
                    }
                    val body = parseJsonBody(call)
                    val code = body?.get("code")?.jsonPrimitive?.contentOrNull.orEmpty()
                    val label = body?.get("label")?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (code.isBlank()) {
                        auditLine(remote, "pair", "rejected:invalid-body")
                        call.respondText(
                            """{"error":"code required"}""",
                            ContentType.Application.Json, HttpStatusCode.BadRequest,
                        )
                        return@post
                    }
                    when (val result = pairingManager.verify(code, label)) {
                        is PairingResult.Success -> {
                            val saved = runCatching { onPaired(result.device) }
                            if (saved.isFailure) {
                                auditLine(remote, "pair", "rejected:save-failed")
                                call.respondText(
                                    """{"error":"pairing save failed, retry from desktop"}""",
                                    ContentType.Application.Json,
                                    HttpStatusCode.InternalServerError,
                                )
                                return@post
                            }
                            auditLine(
                                remote, "pair",
                                "accepted device=${result.device.id} label=${result.device.label}",
                            )
                            respondJson(call, buildJsonObject {
                                put("ok", true)
                                put("deviceId", result.device.id)
                                put("label", result.device.label)
                                put("token", result.rawToken)
                            }, HttpStatusCode.Created)
                        }
                        PairingResult.NoActiveCode -> {
                            auditLine(remote, "pair", "rejected:no-active-code")
                            call.respondText(
                                """{"error":"no active pairing code; generate one on desktop first"}""",
                                ContentType.Application.Json, HttpStatusCode.Forbidden,
                            )
                        }
                        PairingResult.Expired -> {
                            auditLine(remote, "pair", "rejected:expired")
                            call.respondText(
                                """{"error":"pairing code expired; generate a new one on desktop"}""",
                                ContentType.Application.Json, HttpStatusCode.Gone,
                            )
                        }
                        is PairingResult.WrongCode -> {
                            auditLine(remote, "pair", "rejected:wrong-code")
                            respondJson(call, buildJsonObject {
                                put("error", "wrong pairing code")
                                put("attemptsRemaining", result.attemptsRemaining)
                            }, HttpStatusCode.Unauthorized)
                        }
                        PairingResult.Exhausted -> {
                            auditLine(remote, "pair", "rejected:exhausted")
                            call.respondText(
                                """{"error":"too many attempts; pairing code invalidated"}""",
                                ContentType.Application.Json,
                                HttpStatusCode.TooManyRequests,
                            )
                        }
                    }
                }
                get("/api/sessions/{id}/events") {
                    if (!guard(call, config)) return@get
                    val id = call.parameters["id"].orEmpty()
                    if (sessionStore.load().none { it.id == id }) {
                        call.respondText(
                            """{"error":"session not found"}""",
                            ContentType.Application.Json, HttpStatusCode.NotFound,
                        )
                        return@get
                    }
                    val once = call.request.queryParameters["once"] == "1"
                    val duration = sseDurationMillis(
                        call.request.queryParameters["durationMs"],
                    )
                    call.response.header("Cache-Control", "no-cache")
                    call.response.header("X-Accel-Buffering", "no")
                    call.respondTextWriter(ContentType.Text.EventStream) {
                        val deadline = System.currentTimeMillis() + duration
                        var lastSnapshot = ""
                        var lastLive: String? = null
                        var lastBeat = System.currentTimeMillis()
                        var sequence = 0L
                        while (true) {
                            val session = sessionStore.load()
                                .firstOrNull { it.id == id }
                            if (session == null) {
                                write(formatSseEvent(
                                    "error", """{"error":"session not found"}""",
                                    (++sequence).toString(),
                                ))
                                break
                            }
                            val snapshot = json.encodeToString(
                                SessionDetail.serializer(), session.toDetail(),
                            )
                            if (snapshot != lastSnapshot) {
                                val eventName =
                                    if (lastSnapshot.isEmpty()) "snapshot" else "message"
                                write(formatSseEvent(
                                    eventName, snapshot, (++sequence).toString(),
                                ))
                                lastSnapshot = snapshot
                            }
                            val live = handlersProvider()?.liveText(id)
                            if (live != lastLive) {
                                write(formatSseEvent(
                                    "live",
                                    buildJsonObject {
                                        put("sessionId", id)
                                        if (live == null) put("text", JsonNull)
                                        else put("text", live)
                                    }.toString(),
                                    (++sequence).toString(),
                                ))
                                lastLive = live
                            }
                            flush()
                            if (once) break
                            val now = System.currentTimeMillis()
                            if (now >= deadline) break
                            if (now - lastBeat >= 15_000) {
                                write(formatSseHeartbeat())
                                flush()
                                lastBeat = now
                            }
                            delay(300)
                        }
                        write(formatSseEvent("done", """{"ok":true}"""))
                        flush()
                    }
                }
                get("/api/approvals/events") {
                    if (!guard(call, config)) return@get
                    val once = call.request.queryParameters["once"] == "1"
                    val duration = sseDurationMillis(
                        call.request.queryParameters["durationMs"],
                    )
                    call.response.header("Cache-Control", "no-cache")
                    call.response.header("X-Accel-Buffering", "no")
                    call.respondTextWriter(ContentType.Text.EventStream) {
                        val deadline = System.currentTimeMillis() + duration
                        var lastBody: String? = null
                        var lastBeat = System.currentTimeMillis()
                        var sequence = 0L
                        while (true) {
                            val pending = handlersProvider()?.pendingApproval()
                            val body = if (pending == null) {
                                """{"pending":null}"""
                            } else {
                                val dto = PendingApprovalDto(
                                    pending.id, pending.toolName,
                                    pending.inputSummary, pending.tier,
                                )
                                """{"pending":${json.encodeToString(
                                    PendingApprovalDto.serializer(), dto,
                                )}}"""
                            }
                            if (body != lastBody) {
                                write(formatSseEvent(
                                    "approval", body, (++sequence).toString(),
                                ))
                                lastBody = body
                            }
                            flush()
                            if (once) break
                            val now = System.currentTimeMillis()
                            if (now >= deadline) break
                            if (now - lastBeat >= 15_000) {
                                write(formatSseHeartbeat())
                                flush()
                                lastBeat = now
                            }
                            delay(300)
                        }
                        write(formatSseEvent("done", """{"ok":true}"""))
                        flush()
                    }
                }
                // ---- 外部 AI 调试接口：默认关、独立 token、只认回环来源 ----
                get("/debug/status") {
                    if (!guardDebug(call, config, "status")) return@get
                    val toolsResult = runCatching { debugData.tools() }
                    val tools = toolsResult.getOrNull()
                    val tailnetResult = runCatching { debugData.tailnetState() }
                    val (tailnetState, tailnetIps) =
                        tailnetResult.getOrElse { "UNKNOWN" to emptyList() }
                    val providerCountResult = runCatching { debugData.providerCount() }
                    val statusErrors = listOfNotNull(
                        toolsResult.exceptionOrNull()?.let { "tools:${it.message}" },
                        tailnetResult.exceptionOrNull()?.let { "tailnet:${it.message}" },
                        providerCountResult.exceptionOrNull()?.let { "providers:${it.message}" },
                    )
                    debugAudit(
                        call, "status",
                        if (statusErrors.isEmpty()) "ok"
                        else "error:" + statusErrors.joinToString(";"),
                    )
                    respondJson(call, buildJsonObject {
                        put("ok", true)
                        put("service", "yao-desktop")
                        put("version", YaoConfig.VERSION)
                        put("uptimeMillis", ManagementFactory.getRuntimeMXBean().uptime)
                        put(
                            "serverUptimeMillis",
                            if (startedAtMillis == 0L) 0
                            else System.currentTimeMillis() - startedAtMillis,
                        )
                        put("busy", handlersProvider()?.busy() ?: false)
                        if (tools != null) put("toolCount", tools.size)
                        else put("toolCount", JsonNull)
                        put("sessionCount", sessionStore.load().size)
                        put(
                            "providerCount",
                            providerCountResult.getOrNull()
                                ?.let { JsonPrimitive(it) } ?: JsonNull,
                        )
                        if (statusErrors.isNotEmpty()) {
                            put("errors", JsonArray(statusErrors.map { JsonPrimitive(it) }))
                        }
                        put("web", buildJsonObject {
                            put("running", true)
                            put("lan", config.lan)
                            put("port", config.port)
                        })
                        put("tailnet", buildJsonObject {
                            put("state", tailnetState)
                            put("ips", JsonArray(tailnetIps.map { JsonPrimitive(it) }))
                        })
                        put("debug", buildJsonObject { put("enabled", true) })
                    })
                }
                get("/debug/tools") {
                    if (!guardDebug(call, config, "tools")) return@get
                    val tools = runCatching { debugData.tools() }.getOrElse { error ->
                        debugAudit(call, "tools", "error:${error::class.simpleName}")
                        respondJson(
                            call,
                            buildJsonObject { put("error", "tools unavailable") },
                            HttpStatusCode.InternalServerError,
                        )
                        return@get
                    }
                    debugAudit(call, "tools", "ok count=${tools.size}")
                    respondJson(call, buildJsonObject {
                        put("count", tools.size)
                        put("tools", buildJsonArray {
                            tools.forEach { tool ->
                                add(buildJsonObject {
                                    put("name", tool.name)
                                    put("approvalTier", tool.approvalTier)
                                    val declared = tool.needsApprovalOnEmptyInput
                                    if (declared != null) {
                                        put("needsApprovalOnEmptyInput", declared)
                                    } else {
                                        put(
                                            "needsApprovalOnEmptyInput",
                                            JsonNull,
                                        )
                                    }
                                })
                            }
                        })
                    })
                }
                get("/debug/sessions/{id}/export") {
                    if (!guardDebug(call, config, "session-export")) return@get
                    val id = call.parameters["id"].orEmpty()
                    val session = sessionStore.load().firstOrNull { it.id == id }
                    if (session == null) {
                        debugAudit(call, "session-export", "not-found session=$id")
                        respondJson(
                            call,
                            buildJsonObject { put("error", "session not found") },
                            HttpStatusCode.NotFound,
                        )
                        return@get
                    }
                    debugAudit(call, "session-export", "ok session=$id")
                    respondJson(call, exportSessionJson(session.toExportSource()))
                }
                get("/debug/logs") {
                    if (!guardDebug(call, config, "logs")) return@get
                    val tail = (call.request.queryParameters["tail"]?.toIntOrNull() ?: 100)
                        .coerceIn(0, DEBUG_LOG_TAIL_CAP)
                    val logsResult = runCatching { debugData.logTail(tail) }
                    val logs = logsResult.getOrElse { emptyList() }
                    debugAudit(
                        call, "logs",
                        logsResult.exceptionOrNull()?.let { "error:${it.message}" }
                            ?: "ok tail=$tail",
                    )
                    respondJson(call, buildJsonObject {
                        logsResult.exceptionOrNull()?.let {
                            put("error", "日志读取失败: ${it.message}")
                        }
                        put("tail", tail)
                        put("cap", DEBUG_LOG_TAIL_CAP)
                        put("files", buildJsonArray {
                            logs.forEach { (name, lines) ->
                                add(buildJsonObject {
                                    put("name", name)
                                    put(
                                        "lines",
                                        JsonArray(lines.map { JsonPrimitive(it) }),
                                    )
                                })
                            }
                        })
                    })
                }
                get("/debug/config") {
                    if (!guardDebug(call, config, "config")) return@get
                    val masked = runCatching { debugData.maskedConfig() }.getOrElse { error ->
                        debugAudit(call, "config", "error:${error::class.simpleName}")
                        respondJson(
                            call,
                            buildJsonObject { put("error", "config unavailable") },
                            HttpStatusCode.InternalServerError,
                        )
                        return@get
                    }
                    debugAudit(call, "config", "ok")
                    respondJson(call, masked)
                }
                get("/debug/vault/meta") {
                    if (!guardDebug(call, config, "vault-meta")) return@get
                    val meta = runCatching { debugData.vaultMeta() }.getOrElse { error ->
                        debugAudit(call, "vault-meta", "error:${error::class.simpleName}")
                        respondJson(
                            call,
                            buildJsonObject { put("error", "vault meta unavailable") },
                            HttpStatusCode.InternalServerError,
                        )
                        return@get
                    }
                    debugAudit(call, "vault-meta", "ok count=${meta.size}")
                    respondJson(call, buildJsonObject {
                        put("count", meta.size)
                        put("credentials", buildJsonArray {
                            meta.forEach { item ->
                                add(buildJsonObject {
                                    put("name", item.name)
                                    put("type", item.type)
                                    put("group", item.group)
                                    put("description", item.description)
                                    put("createdAt", item.createdAt)
                                    put("updatedAt", item.updatedAt)
                                    put("authorizedPurposes", buildJsonObject {
                                        item.authorizedPurposes.forEach { (purpose, expiry) ->
                                            put(purpose, expiry)
                                        }
                                    })
                                    put("meta", buildJsonObject {
                                        item.meta.forEach { (k, v) -> put(k, v) }
                                    })
                                    if (item.publicKey.isNotBlank()) {
                                        put("publicKey", item.publicKey)
                                    }
                                    item.expiryWarning?.let { put("expiryWarning", it) }
                                })
                            }
                        })
                    })
                }
                post("/debug/selftest") {
                    if (!guardDebug(call, config, "selftest", write = true)) return@post
                    val checks = runCatching { debugData.selfTest() }.getOrElse { error ->
                        listOf(
                            DebugSelfTestCheck(
                                "selftest", false,
                                maskDebugText("${error::class.simpleName}: ${error.message}"),
                            ),
                        )
                    }
                    val passed = checks.count { it.pass }
                    debugAudit(call, "selftest", "ok passed=$passed/${checks.size}")
                    respondJson(call, buildJsonObject {
                        put("ok", passed == checks.size)
                        put("passed", passed)
                        put("total", checks.size)
                        put("checks", buildJsonArray {
                            checks.forEach { check ->
                                add(buildJsonObject {
                                    put("name", check.name)
                                    put("pass", check.pass)
                                    put("detail", check.detail)
                                })
                            }
                        })
                    })
                }
                post("/debug/action") {
                    if (!guardDebug(call, config, "action", write = true)) return@post
                    val body = parseJsonBody(call)
                    val action = body?.get("action")?.jsonPrimitive?.contentOrNull.orEmpty()
                    val handlers = handlersProvider()
                    when (action) {
                        "stop" -> {
                            if (handlers == null) {
                                debugAudit(call, "action", "unavailable action=stop")
                                respondJson(
                                    call,
                                    buildJsonObject { put("error", "remote control unavailable") },
                                    HttpStatusCode.ServiceUnavailable,
                                )
                                return@post
                            }
                            val stopped = handlers.stop()
                            debugAudit(call, "action", "ok action=stop stopped=$stopped")
                            respondJson(call, buildJsonObject {
                                put("ok", true)
                                put("action", "stop")
                                put("stopped", stopped)
                            })
                        }
                        "switch_session" -> {
                            val sessionId = body?.get("sessionId")
                                ?.jsonPrimitive?.contentOrNull.orEmpty()
                            when {
                                sessionId.isBlank() -> {
                                    debugAudit(call, "action", "rejected:invalid action=switch_session")
                                    respondJson(
                                        call,
                                        buildJsonObject { put("error", "sessionId required") },
                                        HttpStatusCode.BadRequest,
                                    )
                                }
                                sessionStore.load().none { it.id == sessionId } -> {
                                    debugAudit(
                                        call, "action",
                                        "not-found action=switch_session session=$sessionId",
                                    )
                                    respondJson(
                                        call,
                                        buildJsonObject { put("error", "session not found") },
                                        HttpStatusCode.NotFound,
                                    )
                                }
                                handlers == null -> {
                                    debugAudit(call, "action", "unavailable action=switch_session")
                                    respondJson(
                                        call,
                                        buildJsonObject {
                                            put("error", "remote control unavailable")
                                        },
                                        HttpStatusCode.ServiceUnavailable,
                                    )
                                }
                                handlers.switchSession(sessionId) -> {
                                    debugAudit(
                                        call, "action",
                                        "ok action=switch_session session=$sessionId",
                                    )
                                    respondJson(call, buildJsonObject {
                                        put("ok", true)
                                        put("action", "switch_session")
                                        put("sessionId", sessionId)
                                    })
                                }
                                else -> {
                                    debugAudit(
                                        call, "action",
                                        "rejected:busy action=switch_session session=$sessionId",
                                    )
                                    respondJson(
                                        call,
                                        buildJsonObject { put("error", "busy") },
                                        HttpStatusCode.Conflict,
                                    )
                                }
                            }
                        }
                        else -> {
                            debugAudit(call, "action", "rejected:unknown-action")
                            respondJson(
                                call,
                                buildJsonObject {
                                    put("error", "unknown action (switch_session|stop)")
                                },
                                HttpStatusCode.BadRequest,
                            )
                        }
                    }
                }
            }
        }.start(wait = false)
        runningConfig = config
        startedAtMillis = System.currentTimeMillis()
        applog.AppLog.i("Web 服务") {
            "已启动，可访问地址：" + accessibleAddresses(config).joinToString("、")
        }
        auditLine("local", "start", "lan=${config.lan} port=${config.port}")
        if (config.debugEnabled) {
            debugAuditSink(debugAuditLine("local", "start", "enabled port=${config.port}"))
        }
    }

    fun stop() {
        server?.stop(gracePeriodMillis = 500, timeoutMillis = 2_000)
        server = null
        runningConfig = null
    }

    private fun auditLine(remote: String, action: String, detail: String) {
        // 审计只记来源与动作，永不记 token 与消息正文。
        auditSink("${Instant.now()} ip=$remote action=$action $detail")
    }

    private fun audit(
        call: io.ktor.server.application.ApplicationCall,
        action: String,
        detail: String,
    ) = auditLine(call.request.local.remoteAddress, action, detail)

    private suspend fun parseJsonBody(
        call: io.ktor.server.application.ApplicationCall,
    ): kotlinx.serialization.json.JsonObject? {
        val raw = runCatching { call.receiveText() }.getOrNull() ?: return null
        if (raw.length > MAX_BODY_CHARS) return null
        return runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
    }

    private suspend fun respondJson(
        call: io.ktor.server.application.ApplicationCall,
        body: JsonObject,
        status: HttpStatusCode = HttpStatusCode.OK,
    ) {
        call.respondText(body.toString(), ContentType.Application.Json, status)
    }

    private fun debugRemote(
        call: io.ktor.server.application.ApplicationCall,
    ): String = remoteAddressProvider(call.request.local.remoteAddress)

    /** 调试审计：只记来源/动作/结果，不记 token 与正文。 */
    private fun debugAudit(
        call: io.ktor.server.application.ApplicationCall,
        action: String,
        result: String,
    ) {
        debugAuditSink(debugAuditLine(debugRemote(call), action, result))
    }

    /**
     * 调试接口门禁：限速 → 默认关拒绝（403）→ 非回环来源拒绝（403，
     * 局域网绑定不开放调试端点，尾网转发落到回环才放行）→ 独立 token
     * 鉴权（X-Yao-Debug-Token 头或 Authorization: Bearer，Web token 不通用）。
     * 失败时已写响应并记审计，返回 false。
     */
    private suspend fun guardDebug(
        call: io.ktor.server.application.ApplicationCall,
        config: WebServerConfig,
        action: String,
        write: Boolean = false,
    ): Boolean {
        val remote = debugRemote(call)
        val limiter = if (write) debugWriteRateLimiter else debugRateLimiter
        suspend fun reject(status: HttpStatusCode, error: String, result: String): Boolean {
            debugAuditSink(debugAuditLine(remote, action, result))
            respondJson(call, buildJsonObject { put("error", error) }, status)
            return false
        }
        if (!limiter.allow(remote)) {
            return reject(
                HttpStatusCode.TooManyRequests, "rate limited", "rejected:rate-limited",
            )
        }
        if (!config.debugEnabled) {
            return reject(
                HttpStatusCode.Forbidden, "debug interface disabled", "rejected:disabled",
            )
        }
        if (!isLoopbackAddress(remote)) {
            return reject(
                HttpStatusCode.Forbidden,
                "debug interface is loopback only",
                "rejected:non-loopback",
            )
        }
        val presented = presentedDebugToken(
            call.request.headers[DEBUG_TOKEN_HEADER],
            call.request.headers[HttpHeaders.Authorization],
        )
        if (!tokenMatches(config.debugToken, presented)) {
            return reject(
                HttpStatusCode.Unauthorized, "unauthorized", "rejected:unauthorized",
            )
        }
        return true
    }

    /** 限速 + 鉴权；写接口走单独更严的限速。失败时已写响应并返回 false。 */
    private suspend fun guard(
        call: io.ktor.server.application.ApplicationCall,
        config: WebServerConfig,
        write: Boolean = false,
    ): Boolean {
        val remote = call.request.local.remoteAddress
        val limiter = if (write) writeRateLimiter else rateLimiter
        if (!limiter.allow(remote)) {
            if (write) auditLine(remote, "write", "rejected:rate-limited")
            call.respondText(
                """{"error":"rate limited"}""",
                ContentType.Application.Json,
                HttpStatusCode.TooManyRequests,
            )
            return false
        }
        val presented = presentedWebToken(
            call.request.headers[HttpHeaders.Authorization],
            call.request.queryParameters["token"],
        )
        val pairedOk = runCatching {
            pairedTokenMatches(pairedDevicesProvider(), presented)
        }.getOrDefault(false)
        if (!tokenMatches(config.token, presented) && !pairedOk) {
            if (write) auditLine(remote, "write", "rejected:unauthorized")
            call.respondText(
                """{"error":"unauthorized"}""",
                ContentType.Application.Json,
                HttpStatusCode.Unauthorized,
            )
            return false
        }
        return true
    }

    private fun ChatSession.toDetail(): SessionDetail = SessionDetail(
        id = id,
        title = title,
        messages = messages.map { message ->
            MessageText(
                role = message.role.name.lowercase(),
                text = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n") { it.text },
            )
        },
    )

    private companion object {
        const val MAX_MESSAGE_CHARS = 20_000
        const val MAX_BODY_CHARS = 65_536

        // 响应式最小状态页：会话列表/消息/发消息/待审批卡片，移动浏览器可用。
        // token 取自 URL ?token= 并存 sessionStorage，请求走 Authorization 头。
        private fun statusPage(): String {
            val sourceKeys = listOf(
                "Yao 桌面版", "Yao 桌面版远程控制", "会话", "消息", "输入消息…",
                "{0}（{1} 条）", "用户", "助手", "系统", "工具", "待审批工具：{0}",
                "审批决定已提交", "批准一次", "本会话允许", "拒绝",
                "先选会话并输入消息", "已发送，生成中…", "发送失败：{0}",
                "已停止生成", "当前没有生成在跑", "停止失败：{0}",
                "加载失败：{0}（token 是否正确）", "待审批加载失败：{0}",
                "发送", "停止生成", "刷新",
            )
            val pageCopy = sourceKeys.associateWith { ui.UiLocalization.text(it) }.toMutableMap()
            pageCopy["__locale"] = ui.UiLocalization.localeTag()
            val copyJson = JsonObject(pageCopy.mapValues { JsonPrimitive(it.value) }).toString()
            return """
                <!DOCTYPE html>
                <html lang="en" dir="ltr"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title id="pageTitle"></title>
                <style>
                body{font-family:sans-serif;margin:0;padding:12px;max-width:860px;margin-inline:auto}
                button{padding:8px 14px;border-radius:8px;border:1px solid #888;background:#f4f4f4}
                button:active{background:#ddd}
                .card{border:1px solid #ccc;border-radius:10px;padding:10px;margin:8px 0}
                .warn{border-color:#c00;background:#fff4f4}
                .msg{white-space:pre-wrap;word-break:break-word;margin:6px 0}
                .role{font-weight:bold}
                textarea{width:100%;box-sizing:border-box;min-height:64px}
                li{margin:6px 0}
                </style></head>
                <body>
                <h2 id="remoteTitle"></h2>
                <div id="pending"></div>
                <div class="card"><b id="sessionsTitle"></b><ul id="sessions"></ul></div>
                <div class="card"><b id="detailTitle"></b><div id="messages"></div>
                <textarea id="input"></textarea>
                <div style="display:flex;gap:8px;margin-top:8px">
                <button id="send"></button><button id="stop"></button>
                <button id="refresh"></button></div>
                <p id="status"></p></div>
                <script>
                const T = $copyJson;
                const qs=new URLSearchParams(location.search);
                let token=qs.get('token')||sessionStorage.getItem('yaoToken')||'';
                if(token)sessionStorage.setItem('yaoToken',token);
                let currentId=null;
                const H=()=>({'Authorization':'Bearer '+token,'Content-Type':'application/json'});
                const el=id=>document.getElementById(id);
                function tr(key,...args){
                  return String(T[key]||key).replace(/\{(\d+)}/g,(_,i)=>args[Number(i)]==null?'':String(args[Number(i)]));
                }
                function initCopy(){
                  document.documentElement.lang=T.__locale||'en';
                  document.documentElement.dir=T.__locale==='ar'?'rtl':'ltr';
                  document.title=tr('Yao 桌面版');
                  el('pageTitle').textContent=tr('Yao 桌面版');
                  el('remoteTitle').textContent=tr('Yao 桌面版远程控制');
                  el('sessionsTitle').textContent=tr('会话');
                  el('detailTitle').textContent=tr('消息');
                  el('input').placeholder=tr('输入消息…');
                  el('send').textContent=tr('发送');
                  el('stop').textContent=tr('停止生成');
                  el('refresh').textContent=tr('刷新');
                }
                initCopy();
                function say(t){el('status').textContent=t;}
                async function api(path,opt){
                  const r=await fetch(path,Object.assign({headers:H()},opt||{}));
                  if(!r.ok)throw new Error(path+' HTTP '+r.status);
                  return r.json();
                }
                async function loadSessions(){
                  const list=await api('/api/sessions');
                  const ul=el('sessions');ul.textContent='';
                  list.forEach(s=>{
                    const li=document.createElement('li');
                    const b=document.createElement('button');
                    b.textContent=tr('{0}（{1} 条）',s.title,s.messageCount);
                    b.onclick=()=>loadDetail(s.id,s.title);
                    li.appendChild(b);ul.appendChild(li);
                  });
                  if(!currentId&&list.length)loadDetail(list[0].id,list[0].title);
                }
                async function loadDetail(id,title){
                  currentId=id;el('detailTitle').textContent=title||tr('消息');
                  const d=await api('/api/sessions/'+encodeURIComponent(id));
                  const box=el('messages');box.textContent='';
                  const roles={user:'用户',assistant:'助手',system:'系统',tool:'工具'};
                  d.messages.forEach(m=>{
                    const div=document.createElement('div');div.className='msg';
                    const r=document.createElement('span');r.className='role';
                    r.textContent=tr(roles[m.role]||m.role)+': ';
                    div.appendChild(r);div.appendChild(document.createTextNode(m.text));
                    box.appendChild(div);
                  });
                }
                async function loadPending(){
                  const d=await api('/api/approvals/pending');
                  const box=el('pending');box.textContent='';
                  if(!d.pending)return;
                  const card=document.createElement('div');card.className='card warn';
                  const p=document.createElement('p');
                  p.textContent=tr('待审批工具：{0}',d.pending.toolName)+'\n'+d.pending.inputSummary;
                  p.style.whiteSpace='pre-wrap';card.appendChild(p);
                  const mk=(label,allowed,allowSession)=>{
                    const b=document.createElement('button');b.textContent=label;
                    b.onclick=async()=>{
                      await api('/api/approvals/'+encodeURIComponent(d.pending.id)+'/decision',
                        {method:'POST',body:JSON.stringify({allowed:allowed,allowSession:allowSession})});
                      say(tr('审批决定已提交'));loadPending();
                    };
                    return b;
                  };
                  card.appendChild(mk(tr('批准一次'),true,false));
                  if(d.pending.tier==='SESSION')card.appendChild(mk(tr('本会话允许'),true,true));
                  card.appendChild(mk(tr('拒绝'),false,false));
                  box.appendChild(card);
                }
                el('send').onclick=async()=>{
                  const text=el('input').value.trim();
                  if(!currentId||!text){say(tr('先选会话并输入消息'));return;}
                  try{
                    await api('/api/sessions/'+encodeURIComponent(currentId)+'/messages',
                      {method:'POST',body:JSON.stringify({text:text})});
                    el('input').value='';say(tr('已发送，生成中…'));
                    setTimeout(()=>{loadDetail(currentId);loadSessions();},3000);
                  }catch(e){say(tr('发送失败：{0}',e.message));}
                };
                el('stop').onclick=async()=>{
                  try{const d=await api('/api/stop',{method:'POST',body:'{}'});
                    say(tr(d.stopped?'已停止生成':'当前没有生成在跑'));}
                  catch(e){say(tr('停止失败：{0}',e.message));}
                };
                el('refresh').onclick=()=>{loadSessions();loadPending();
                  if(currentId)loadDetail(currentId);};
                loadSessions().catch(e=>say(tr('加载失败：{0}（token 是否正确）',e.message)));
                loadPending().catch(e=>say(tr('待审批加载失败：{0}',e.message)));
                setInterval(()=>{loadPending().catch(e=>say(tr('待审批加载失败：{0}',e.message)));},3000);
                </script>
                </body></html>
            """.trimIndent()
        }
    }
}
