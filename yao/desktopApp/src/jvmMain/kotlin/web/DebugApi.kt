package web

import ChatSession
import FileSystemWorkspaceIO
import SessionStore
import YaoConfig
import YaoServices
import YaoSettings
import approval.approvalTier
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import applog.LogRedactor
import loadAgentTools
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.isSecretKey
import providers.ProviderBook
import providers.apiKeyRef
import providers.baseUrlOrEmpty
import redactToolInput
import vault.CredentialPurpose
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant

/**
 * 外部 AI 调试接口的数据面（端点与鉴权在 YaoWebServer）。
 *
 * 口径：默认关、独立 token、只认回环来源；只读为主，写动作最小集。
 * 所有出参先遮罩：密钥只显示凭证库引用名（$$名称），token 只显示
 * 是否已设置，消息与日志文本过 [maskDebugText]。
 */

const val DEBUG_TOKEN_HEADER = "X-Yao-Debug-Token"
const val DEBUG_MIN_TOKEN_LENGTH = 16
const val DEBUG_LOG_TAIL_CAP = 500
const val DEBUG_EXPORT_CHAR_CAP = 200_000

/** 来源地址是否为回环（127.0.0.0/8、::1、localhost）。尾网转发落到回环时为真。 */
fun isLoopbackAddress(address: String?): Boolean {
    val host = address?.trim()?.removeSurrounding("[", "]")?.substringBefore('%')
        ?.lowercase() ?: return false
    if (host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1") return true
    val octets = host.split(".")
    return octets.size == 4 && octets[0] == "127" &&
        octets.all { it.toIntOrNull() in 0..255 }
}

// ---- 统一文本遮罩 ----
// 历史上有两套自由文本遮罩：本文件的调试出参遮罩与 applog.LogRedactor
// （日志入缓冲/落盘）。LogRedactor 在范围外文件，这里把两套合并为一个
// 入口：先跑本文件更严的规则（JSON 引号值、Basic/Digest 整段、多词值、
// 私钥跨行块、URL userinfo），再过 LogRedactor 兜底（URL 查询参数与
// 内核 isSecretKey 口径）。后续新调用方统一用 maskSensitiveText /
// maskDebugText，不要再新增第三套正则。

private val PRIVATE_KEY_BLOCK = Regex(
    """-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----""",
)

// 日志尾巴可能从私钥块中间截起：END 前的连续 base64 行一并遮掉。
private val PRIVATE_KEY_ORPHAN_END = Regex(
    """(?m)(?:^[A-Za-z0-9+/=]{16,}[ \t]*\r?\n)+-----END [A-Z ]*PRIVATE KEY-----""",
)

// BEGIN 后没有 END（尾巴截断/未写完）：从 BEGIN 遮到文本末尾。
private val PRIVATE_KEY_UNTERMINATED = Regex(
    """-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*$""",
)

// Authorization: Basic/Digest 整段遮：Digest 参数是逗号分隔的多字段，
// 只遮第一个词会漏掉 response 等后续字段。引号值档遮到未转义闭合
// 引号（转义引号是值内字符）；裸值档把参数里的引号串一并遮到行尾。
private val AUTHORIZATION_QUOTED_SEGMENT = Regex(
    """(?i)(authorization["']?\s*[:=]\s*["'])(?:basic|digest)\b(?:\\.|[^\n\r"'}])*""",
)
private val AUTHORIZATION_BARE_SEGMENT = Regex(
    """(?i)(authorization["']?\s*[:=]\s*)(?![\"'])(?:basic|digest)\b""" +
        """(?:\\.|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|[^\n\r}])*""",
)

private val COOKIE_QUOTED_SEGMENT = Regex(
    """(?i)((?:set-)?cookie["']?\s*[:=]\s*["'])(?:\\.|[^\n\r"'}])*""",
)
private val COOKIE_BARE_SEGMENT = Regex(
    """(?i)((?:set-)?cookie["']?\s*[:=]\s*)(?![\"'])""" +
        """(?:\\.|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|[^\n\r}])*""",
)

// {"name":"password","value":"…"} 形态：敏感性在 name 的值里，不在键名里。
private val NAME_VALUE_PAIR = Regex(
    """(?i)(["'](?:name|first|key)["']\s*[:=]\s*["'][^"'\n]*(?:password|passwd|passphrase|secret|token|api[_-]?key|authorization|cookie|credential)[^"'\n]*["']\s*,\s*["'](?:value|second)["']\s*[:=]\s*)"(?:\\.|[^"\\\n])*" """.trim(),
)

// 键值对（引号值）：键名后允许可选引号（JSON 的 "password":"…"），
// 引号值遮到闭合引号为止，多词值/含空格值不漏后半截。
private val QUOTED_KEY_VALUE = Regex(
    """(?i)(["']?)([A-Za-z][A-Za-z0-9_\-. ]{0,40}?)\1(\s*[:=]\s*)("(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*')""",
)

// 键值对（裸值）：多词值（口令短语）整段遮，直到下一个 key=/key:
// 赋值或 , ; } ] 分隔为止，避免把后续字段一并吞掉。
private val UNQUOTED_KEY_VALUE = Regex(
    """(?i)(["']?)([A-Za-z][A-Za-z0-9_\-. ]{0,40}?)\1(\s*[:=]\s*)""" +
        """([^\s,;}\]"']+(?:[ \t]+(?![A-Za-z][A-Za-z0-9_\-.]*[ \t]*[:=])[^\s,;}\]"']+)*)""",
)

private val MASK_SHAPES: List<Pair<Regex, String>> = listOf(
    Regex("""(?i)\b(bearer\s+)[A-Za-z0-9._~+/=-]+""") to "$1***",
    Regex("""(?i)\b(basic\s+)[A-Za-z0-9+/=_-]{8,}""") to "$1***",
    // URL userinfo：scheme://user:pass@host 只留 ***@
    Regex("""(?i)(\b[a-z][a-z0-9+.\-]*://)[^/@\s"']+@""") to "$1***@",
    Regex("""\bsk-[A-Za-z0-9_\-]{8,}""") to "***",
    Regex("""\bgh[pousr]_[A-Za-z0-9]{8,}""") to "***",
    Regex("""\bAKIA[A-Z0-9]{12,}""") to "***",
)

private fun isMaskedKey(key: String): Boolean {
    val normalized = key.lowercase().filter { it.isLetterOrDigit() }
    return normalized == "cookie" || normalized == "setcookie" || isSecretKey(key)
}

/**
 * 统一自由文本遮罩入口（调试出参、日志尾巴、会话导出共用）。
 * 密钥形状与敏感键值对一律替换，$$引用名保留（只是名称）。
 * 多行文本（日志尾巴拼成的整段）可直接传入：私钥块跨行遮罩。
 */
fun maskSensitiveText(text: String): String {
    var out = PRIVATE_KEY_BLOCK.replace(text, "***")
    out = PRIVATE_KEY_ORPHAN_END.replace(out, "***")
    out = PRIVATE_KEY_UNTERMINATED.replace(out, "***")
    out = AUTHORIZATION_QUOTED_SEGMENT.replace(out, "$1***")
    out = AUTHORIZATION_BARE_SEGMENT.replace(out, "$1***")
    out = COOKIE_QUOTED_SEGMENT.replace(out, "$1***")
    out = COOKIE_BARE_SEGMENT.replace(out, "$1***")
    out = NAME_VALUE_PAIR.replace(out, "$1\"***\"")
    out = QUOTED_KEY_VALUE.replace(out) { match ->
        val key = match.groupValues[2].trim()
        val quoted = match.groupValues[4]
        val inner = quoted.drop(1).dropLast(1)
        if (!isMaskedKey(key) || inner.startsWith("$$") || inner == "***") {
            match.value
        } else {
            val quote = match.groupValues[1]
            val valueQuote = quoted.first()
            "$quote$key$quote${match.groupValues[3]}$valueQuote***$valueQuote"
        }
    }
    out = UNQUOTED_KEY_VALUE.replace(out) { match ->
        val key = match.groupValues[2].trim()
        val value = match.groupValues[4]
        val firstToken = value.substringBefore(' ').substringBefore('\t')
        if (!isMaskedKey(key) || firstToken.startsWith("$$") || firstToken == "***") {
            match.value
        } else {
            val quote = match.groupValues[1]
            "$quote$key$quote${match.groupValues[3]}***"
        }
    }
    out = MASK_SHAPES.fold(out) { acc, (pattern, replacement) ->
        pattern.replace(acc, replacement)
    }
    // 第二套遮罩兜底：URL 查询参数等 LogRedactor 已覆盖的形态。
    return LogRedactor.redact(out)
}

/** 调试出参文本遮罩（统一入口的别名，保留既有调用点）。 */
fun maskDebugText(text: String): String = maskSensitiveText(text)

/** 多行日志遮罩：先拼整段再遮，私钥块跨行不漏；行数可因此减少。 */
fun maskDebugLines(lines: List<String>): List<String> =
    if (lines.isEmpty()) emptyList()
    else maskSensitiveText(lines.joinToString("\n")).split("\n")

/**
 * 配置里的 URL 展示遮罩：去掉 userinfo 与查询串/片段（只留 *** 标记
 * 表示原本存在），保留 scheme/host/port/path 便于核对端点。
 */
fun maskUrlForDebug(url: String): String {
    val trimmed = url.trim()
    if (trimmed.isBlank()) return ""
    val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
    if (uri?.scheme != null && uri.host != null) {
        val host = if (uri.host.contains(':')) "[${uri.host}]" else uri.host
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val userInfo = if (uri.rawUserInfo.isNullOrEmpty()) "" else "***@"
        val query = if (uri.rawQuery.isNullOrEmpty()) "" else "?***"
        val path = uri.rawPath.orEmpty()
        return maskSensitiveText("${uri.scheme}://$userInfo$host$port$path$query")
    }
    // 解析不出 host 时手工剥查询/片段/userinfo，再过统一遮罩。
    val noQuery = trimmed.substringBefore('?').substringBefore('#')
    val schemeEnd = noQuery.indexOf("://")
    val stripped = if (schemeEnd >= 0) {
        val rest = noQuery.substring(schemeEnd + 3)
        val at = rest.lastIndexOf('@')
        val slash = rest.indexOf('/')
        if (at >= 0 && (slash < 0 || at < slash)) {
            noQuery.substring(0, schemeEnd + 3) + "***@" + rest.substring(at + 1)
        } else {
            noQuery
        }
    } else {
        noQuery
    }
    val hadQuery = trimmed.contains('?')
    return maskSensitiveText(stripped) + if (hadQuery) "?***" else ""
}

/** 密钥引用展示：$$名称原样，其余非空值一律遮掉，空串保持空。 */
fun maskSecretRef(value: String): String = when {
    value.isBlank() -> ""
    value.trim().startsWith("$$") -> value.trim()
    else -> "***"
}

data class DebugToolInfo(
    val name: String,
    /** SESSION / SPECIAL_SINGLE（approval 分级）。 */
    val approvalTier: String,
    /**
     * 空入参下工具是否声明需审批；null 表示判定依赖入参且空入参探针
     * 无法判定。条件型工具（如按 action 分流）实际以每次入参为准。
     */
    val needsApprovalOnEmptyInput: Boolean?,
)

data class DebugVaultMeta(
    val name: String,
    val type: String,
    val group: String,
    val description: String,
    val createdAt: Long,
    val updatedAt: Long,
    /** 当前已授权用途及过期时间（毫秒）；未授权用途不出现。 */
    val authorizedPurposes: Map<String, Long>,
    /** 类型化解析元信息（证书有效期/域名/颁发者、密钥算法位数、指纹等，不含值）。 */
    val meta: Map<String, String> = emptyMap(),
    /** SSH 公钥行（公开材料）；非密钥类为空。 */
    val publicKey: String = "",
    /** 证书临期/过期提醒；无则 null。 */
    val expiryWarning: String? = null,
)

data class DebugSelfTestCheck(val name: String, val pass: Boolean, val detail: String = "")

/** 调试端点的数据来源；默认实现读真实服务，单测注入假数据。 */
interface DebugDataProvider {
    fun tools(): List<DebugToolInfo>
    fun providerCount(): Int
    fun tailnetState(): Pair<String, List<String>>
    /** 遮罩版配置（密钥只留引用名，token 只留是否已设置）。 */
    fun maskedConfig(): JsonObject
    fun vaultMeta(): List<DebugVaultMeta>
    /** 应用日志尾巴（已遮罩），每项为 文件名 to 行列表。 */
    fun logTail(tail: Int): List<Pair<String, List<String>>>
    fun selfTest(): List<DebugSelfTestCheck>
}

/** 默认审计落点：工作区 .yao/debug-audit.log，只记来源/动作/结果，按设置大小轮转。 */
fun defaultDebugAuditSink(): (String) -> Unit {
    YaoConfig.ensureLoaded()
    val settings = YaoConfig.settings
    return RotatingAuditSink(
        file = FileSystemWorkspaceIO.defaultRoot().resolve(".yao/debug-audit.log"),
        maxBytes = settings.auditLogMaxKb.toLong() * 1024,
        keep = settings.auditLogKeep,
        label = "调试",
    )
}

fun debugAuditLine(remote: String, action: String, result: String): String =
    "${Instant.now()} ip=$remote action=debug:$action result=$result"

/**
 * 遮罩版配置（纯函数，可单测）：设置非敏感项 + 提供商清单；
 * apiKey 只显示 $$引用名，web/debug token 只显示是否已设置，
 * 密钥文件只显示文件名，代理密码只显示引用名。
 */
fun buildMaskedConfig(settings: YaoSettings, book: ProviderBook): JsonObject =
    buildJsonObject {
        put("settings", buildJsonObject {
            put("baseUrl", maskUrlForDebug(settings.baseUrl))
            put("modelId", settings.modelId)
            put(
                "keyFile",
                if (settings.keyFilePath.isBlank()) "" else
                    Path.of(settings.keyFilePath).fileName?.toString() ?: "***",
            )
            put("useWireStream", settings.useWireStream)
            put("restrictedMode", settings.restrictedMode)
            put("computerControlEnabled", settings.computerControlEnabled)
            put("yoloMode", settings.yoloMode)
            put("disabledSkills", JsonArray(settings.disabledSkills.map { JsonPrimitive(it) }))
            put("webPort", settings.webPort)
            put("webLan", settings.webLan)
            put("webTokenSet", settings.webToken.isNotBlank())
            put("debugEnabled", settings.debugEnabled)
            put("debugTokenSet", settings.debugToken.isNotBlank())
            put("themeMode", settings.themeMode)
            put("tailnetHostname", settings.tailnetHostname)
            put("tailnetControlUrl", maskUrlForDebug(settings.tailnetControlUrl))
            put("tailnetAuthKeyRef", maskSecretRef(settings.tailnetAuthKeyRef))
            put("globalProxy", buildJsonObject {
                val proxy = settings.globalProxy
                put("mode", proxy.mode)
                put("host", proxy.host)
                put("port", proxy.port)
                put("username", proxy.username)
                put("passwordRef", maskSecretRef(proxy.passwordRef))
            })
        })
        put("providers", buildJsonArray {
            book.providers.forEach { provider ->
                add(buildJsonObject {
                    put("id", provider.id.toString())
                    put("name", provider.name)
                    put("providerKey", provider.providerKey)
                    put("enabled", provider.enabled)
                    put("baseUrl", maskUrlForDebug(provider.baseUrlOrEmpty()))
                    put("apiKeyRef", maskSecretRef(provider.apiKeyRef()))
                    put("modelCount", provider.models.size)
                    put(
                        "customHeaderNames",
                        JsonArray(provider.customHeaders.map { JsonPrimitive(it.name) }),
                    )
                })
            }
        })
        put("selectedProviderId", book.selectedProviderId)
        put("selectedModelId", book.selectedModelId)
    }

/** 日志文件尾巴：读最后 [tail] 行并遮罩；文件不存在返回空列表。 */
fun readLogTail(file: Path, tail: Int): List<String> {
    if (!Files.isRegularFile(file)) return emptyList()
    val lines = runCatching { Files.readAllLines(file) }.getOrElse { return emptyList() }
    // 整段遮罩再拆行：私钥块跨行时逐行遮会漏掉中间的 base64 行。
    return maskDebugLines(lines.takeLast(tail.coerceIn(0, DEBUG_LOG_TAIL_CAP)))
}

/** 会话导出形状：消息文本 + 工具名/遮罩入参，总长封顶并标 truncated。 */
fun exportSessionJson(session: ChatSessionExportSource): JsonObject {
    var budget = DEBUG_EXPORT_CHAR_CAP
    var truncated = false
    fun take(text: String): String {
        val masked = maskDebugText(text)
        if (masked.length <= budget) {
            budget -= masked.length
            return masked
        }
        truncated = true
        val cut = masked.take(budget.coerceAtLeast(0))
        budget = 0
        return cut
    }
    val messages = buildJsonArray {
        session.messages.forEach { message ->
            add(buildJsonObject {
                put("role", message.role)
                put("text", take(message.text))
                if (message.tools.isNotEmpty()) {
                    put("tools", buildJsonArray {
                        message.tools.forEach { (name, input) ->
                            add(buildJsonObject {
                                put("name", name)
                                put("input", take(redactToolInput(name, input)))
                            })
                        }
                    })
                }
            })
        }
    }
    return buildJsonObject {
        put("id", session.id)
        put("title", maskDebugText(session.title))
        put("updatedAt", session.updatedAt)
        put("messageCount", session.messages.size)
        put("truncated", truncated)
        put("messages", messages)
    }
}

data class ChatSessionExportSource(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val messages: List<ExportMessage>,
) {
    data class ExportMessage(
        val role: String,
        val text: String,
        val tools: List<Pair<String, String>> = emptyList(),
    )
}

/** 真实数据实现：只读现有存储与注册表，不解密任何凭证值。 */
class DefaultDebugDataProvider(
    private val sessionStore: SessionStore,
) : DebugDataProvider {

    override fun tools(): List<DebugToolInfo> = loadAgentTools()
        .sortedBy { it.name }
        .map { tool ->
            DebugToolInfo(
                name = tool.name,
                approvalTier = approvalTier(tool.name).name,
                needsApprovalOnEmptyInput = runCatching {
                    tool.needsApproval(JsonObject(emptyMap()))
                }.getOrNull(),
            )
        }

    override fun providerCount(): Int = YaoServices.providerBook().providers.size

    override fun tailnetState(): Pair<String, List<String>> {
        val status = YaoServices.tailnetBridge.status
        return status.state.name to status.ips
    }

    override fun maskedConfig(): JsonObject {
        YaoConfig.ensureLoaded()
        return buildMaskedConfig(YaoConfig.settings, YaoServices.providerBook())
    }

    override fun vaultMeta(): List<DebugVaultMeta> =
        YaoServices.vaultStore.list().map { info ->
            val authorized = CredentialPurpose.entries
                .filter { it.requiresAuthorization }
                .mapNotNull { purpose ->
                    YaoServices.vaultLock.grantExpiry(purpose, info.name)
                        ?.let { purpose.action to it }
                }
                .toMap()
            DebugVaultMeta(
                name = info.name,
                type = info.type,
                group = info.grp,
                description = maskDebugText(info.description),
                createdAt = info.createdAt,
                updatedAt = info.updatedAt,
                authorizedPurposes = authorized,
                meta = info.meta,
                publicKey = info.publicKey,
                expiryWarning = vault.certExpiryWarning(info),
            )
        }

    override fun logTail(tail: Int): List<Pair<String, List<String>>> {
        val yaoDir = FileSystemWorkspaceIO.defaultRoot().resolve(".yao")
        // 应用无集中日志文件：审计与本地模型服务日志即现有落盘日志。
        return listOf("web-audit.log", "debug-audit.log", "llama-server.log")
            .map { name -> name to readLogTail(yaoDir.resolve(name), tail) }
    }

    /**
     * 轻量进程内自检：只读核对存储与注册表，不跑会退出进程的
     * 内核自检（runSelfTest 写专用目录且失败 exitProcess，不适合 HTTP 触发）。
     */
    override fun selfTest(): List<DebugSelfTestCheck> {
        fun check(name: String, block: () -> String): DebugSelfTestCheck =
            runCatching { DebugSelfTestCheck(name, true, maskDebugText(block())) }
                .getOrElse {
                    DebugSelfTestCheck(
                        name, false,
                        maskDebugText("${it::class.simpleName}: ${it.message}"),
                    )
                }
        return listOf(
            check("settings-valid") {
                YaoConfig.ensureLoaded()
                YaoConfig.settings.validated()
                "ok"
            },
            check("sessions-readable") { "count=${sessionStore.load().size}" },
            check("tools-registered") {
                val tools = tools()
                require(tools.isNotEmpty()) { "no tools registered" }
                val duplicates = tools.groupBy { it.name }.filterValues { it.size > 1 }.keys
                require(duplicates.isEmpty()) { "duplicate tool names: $duplicates" }
                "count=${tools.size}"
            },
            check("providers-readable") { "count=${providerCount()}" },
            check("vault-meta-readable") { "count=${vaultMeta().size}" },
            check("workspace-root") {
                val root = FileSystemWorkspaceIO.defaultRoot()
                require(Files.isDirectory(root)) { "workspace root missing" }
                "ok"
            },
        )
    }
}

/** 会话 → 导出源：文本 part 拼接，工具 part 只留名称与入参（导出时遮罩）。 */
fun ChatSession.toExportSource(): ChatSessionExportSource = ChatSessionExportSource(
    id = id,
    title = title,
    updatedAt = updatedAt,
    messages = messages.map { message ->
        ChatSessionExportSource.ExportMessage(
            role = message.role.name.lowercase(),
            text = message.parts.filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text },
            tools = message.parts.filterIsInstance<UIMessagePart.Tool>()
                .map { it.toolName to it.input },
        )
    },
)

