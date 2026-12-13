package mcp

import yao.CorruptFileBackup

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import vault.CredentialDestination
import vault.CredentialPurpose
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * MCP 服务器配置（桌面端）：条目落 `.yao/mcp.json`，原子写。
 *
 * 密钥口径与提供商配置一致：env / headers 的值只允许凭证库引用
 * （`$$凭证名`，可带 `Bearer ` 一类非密钥前缀）或普通非密钥值；
 * 疑似明文密钥（键名像密钥、或值命中已知密钥形态）在保存前拒绝，
 * 不落盘、不回显。真值只在连接时经凭证库授权门解析进内存：
 * env 走 ENV_INJECT 用途，headers 走 HTTP_HEADER 用途并带目标 URL
 * 做目的地绑定。
 */

/** 传输类型：本地进程 stdio、HTTP SSE、Streamable HTTP。 */
@Serializable
enum class McpTransport {
    @SerialName("stdio")
    STDIO,

    @SerialName("http-sse")
    HTTP_SSE,

    @SerialName("streamable-http")
    STREAMABLE_HTTP,
}

/**
 * 单个 MCP 服务器条目。两种传输的字段互斥：stdio 用
 * command/args/env/cwd，HTTP 类用 url/headers，混填在校验时拒绝，
 * 避免改了传输却留着另一套字段静默生效。
 */
@Serializable
data class McpServerConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val transport: McpTransport = McpTransport.STDIO,
    val enabled: Boolean = true,
    /** stdio：可执行命令（不经 shell，按 argv 直接启动）。 */
    val command: String = "",
    val args: List<String> = emptyList(),
    /** stdio：环境变量，值只允许 `$$凭证名` 引用或普通非密钥值。 */
    val env: Map<String, String> = emptyMap(),
    /** stdio：工作目录，空 = 工作区根；相对路径按工作区根解析。 */
    val cwd: String = "",
    /** HTTP 类：服务器地址，https（本地 localhost 可 http）。 */
    val url: String = "",
    /** HTTP 类：请求头，值只允许 `$$凭证名` 引用（可带前缀）或普通非密钥值。 */
    val headers: Map<String, String> = emptyMap(),
    /** 单次工具调用超时秒数。 */
    val timeoutSeconds: Int = 120,
) {
    val isStdio: Boolean get() = transport == McpTransport.STDIO
}

/** 配置落盘形态：服务器列表。 */
@Serializable
data class McpBook(
    val servers: List<McpServerConfig> = emptyList(),
)

/** 凭证解析回调：返回真值，未授权/不存在/绑定拒绝返回 null（调用方报错，不静默降级）。 */
typealias McpCredentialResolver = (
    name: String,
    purpose: CredentialPurpose,
    destination: CredentialDestination?,
) -> String?

private val SERVER_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_-]*")
private val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
private val HEADER_NAME = Regex("[!#\$%&'*+\\-.^_`|~0-9A-Za-z]+")
private val CREDENTIAL_REF = Regex("\\\$\\\$([A-Za-z][A-Za-z0-9_]*)")

/** 键名像密钥：这类键的值必须走凭证库引用。 */
private val SECRET_KEY_HINT = Regex(
    "(?i)(api[_-]?key|access[_-]?key|secret|token|password|passwd|credential|private[_-]?key|authorization|auth)",
)

/** 值本身像密钥的已知形态（命中且不含凭证引用即拒绝落盘）。 */
private val SECRET_VALUE_PATTERNS = listOf(
    Regex("sk-[A-Za-z0-9_-]{16,}"),
    Regex("gh[pousr]_[A-Za-z0-9]{20,}"),
    Regex("github_pat_[A-Za-z0-9_]{20,}"),
    Regex("xox[baprs]-[A-Za-z0-9-]{10,}"),
    Regex("AKIA[0-9A-Z]{16}"),
    Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
    Regex("eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{5,}"),
    Regex("(?i)Bearer\\s+(?!\\\$\\\$)[A-Za-z0-9._~+/=-]{16,}"),
)

/** 取出值里全部凭证引用名（`\$$NAME`）。 */
fun credentialRefsIn(value: String): List<String> =
    CREDENTIAL_REF.findAll(value).map { it.groupValues[1] }.toList()

/**
 * 判断一个 env/header 值是否可落盘：含凭证引用时，引用之外的部分
 * 不得再命中密钥形态；无引用时，键名像密钥或值命中密钥形态都拒绝。
 * 返回拒绝原因，null = 可落盘。
 */
fun secretValueViolation(key: String, value: String): String? {
    val refs = credentialRefsIn(value)
    val remainder = CREDENTIAL_REF.replace(value, "")
    if (SECRET_VALUE_PATTERNS.any { it.containsMatchIn(remainder) }) {
        return "$key 的值疑似明文密钥，拒绝落盘；请改填凭证库引用 \$\$凭证名"
    }
    if (refs.isEmpty() && SECRET_KEY_HINT.containsMatchIn(key) && value.isNotBlank()) {
        return "$key 看起来是密钥字段，值只能填凭证库引用 \$\$凭证名，明文不落盘"
    }
    // 引用之外的残余若仍是长串无空格文本，多半是把真值拼在引用旁边，一并拒绝。
    if (refs.isNotEmpty() && remainder.trim().length >= 32 && remainder.none { it.isWhitespace() }) {
        return "$key 的值在凭证引用之外还有长串文本，疑似明文密钥，拒绝落盘"
    }
    return null
}

/** args 里疑似明文密钥的检查：`--api-key=真值` 与裸密钥形态都拒绝，引用放行。 */
fun secretArgViolation(args: List<String>): String? {
    for (arg in args) {
        val eq = arg.indexOf('=')
        if (eq > 0) {
            val flag = arg.substring(0, eq).trimStart('-')
            val value = arg.substring(eq + 1)
            secretValueViolation(flag, value)?.let { return "启动参数 $it" }
        } else if (credentialRefsIn(arg).isEmpty() &&
            SECRET_VALUE_PATTERNS.any { it.containsMatchIn(arg) }
        ) {
            return "启动参数疑似明文密钥，拒绝落盘；请改走 env 凭证库引用"
        }
    }
    return null
}

/** 保存前校验单个条目；不合法抛 [IllegalArgumentException]，原因可直接展示。 */
fun McpServerConfig.validated(): McpServerConfig {
    val trimmedName = name.trim()
    require(trimmedName.isNotEmpty()) { "MCP 服务器名称不能为空" }
    require(SERVER_NAME.matches(trimmedName)) {
        "MCP 服务器名称只能用字母、数字、下划线、连字符（且以字母或数字开头）: $trimmedName"
    }
    require(timeoutSeconds in 1..600) { "超时秒数须在 1..600 之间: $timeoutSeconds" }
    when (transport) {
        McpTransport.STDIO -> {
            require(command.isNotBlank()) { "stdio 服务器 $trimmedName 必须填写启动命令" }
            require(url.isBlank() && headers.isEmpty()) {
                "stdio 服务器 $trimmedName 不能同时填写 URL / 请求头（传输字段混填）"
            }
            require(credentialRefsIn(command).isEmpty()) {
                "启动命令里不能放凭证引用，密钥请走 env 注入"
            }
            secretArgViolation(args)?.let { throw IllegalArgumentException(it) }
            env.forEach { (key, value) ->
                require(ENV_NAME.matches(key)) { "环境变量名不合法: $key" }
                secretValueViolation(key, value)?.let { throw IllegalArgumentException(it) }
            }
        }
        McpTransport.HTTP_SSE, McpTransport.STREAMABLE_HTTP -> {
            require(command.isBlank() && args.isEmpty() && env.isEmpty() && cwd.isBlank()) {
                "HTTP 服务器 $trimmedName 不能同时填写启动命令 / 参数 / env（传输字段混填）"
            }
            val trimmedUrl = url.trim()
            require(trimmedUrl.isNotBlank()) { "HTTP 服务器 $trimmedName 必须填写 URL" }
            val uri = runCatching { URI(trimmedUrl) }.getOrNull()
                ?: throw IllegalArgumentException("MCP 服务器 URL 格式不正确: $trimmedUrl")
            val host = uri.host?.lowercase()
                ?: throw IllegalArgumentException("MCP 服务器 URL 缺少主机名: $trimmedUrl")
            val isLocal = host == "localhost" || host == "127.0.0.1" || host == "::1"
            require(uri.scheme == "https" || (uri.scheme == "http" && isLocal)) {
                "MCP 服务器 URL 必须使用 https（本地 localhost 可用 http）: $trimmedUrl"
            }
            require(uri.userInfo.isNullOrBlank()) {
                "MCP 服务器 URL 里不能内嵌账号口令，鉴权请走请求头凭证库引用"
            }
            headers.forEach { (key, value) ->
                require(HEADER_NAME.matches(key)) { "请求头名不合法: $key" }
                secretValueViolation(key, value)?.let { throw IllegalArgumentException(it) }
            }
        }
    }
    return copy(name = trimmedName, url = url.trim(), command = command.trim())
}

/** 保存前校验整表：逐条校验 + 名称唯一（工具名按服务器名拼，重名会撞）。 */
fun McpBook.validated(): McpBook {
    val servers = servers.map { it.validated() }
    val duplicated = servers.groupBy { it.name.lowercase() }.entries
        .firstOrNull { it.value.size > 1 }?.value?.first()?.name
    require(duplicated == null) { "MCP 服务器名称重复: $duplicated" }
    return copy(servers = servers)
}

/**
 * 把值里的 `$$凭证名` 逐个经授权门解析为真值。任一引用未授权 /
 * 不存在即抛错（只报凭证名，不报值），不把引用原文发出去。
 */
fun resolveCredentialRefs(
    value: String,
    purpose: CredentialPurpose,
    destination: CredentialDestination?,
    resolver: McpCredentialResolver,
): String = CREDENTIAL_REF.replace(value) { match ->
    val refName = match.groupValues[1]
    resolver(refName, purpose, destination)
        ?: throw IllegalStateException("凭证未授权或不存在: $refName（用途 ${purpose.action}）")
}

/** 解析 env 真值表（ENV_INJECT 授权门）；普通非密钥值原样通过。 */
fun McpServerConfig.resolveEnv(resolver: McpCredentialResolver): Map<String, String> =
    env.mapValues { (_, value) ->
        resolveCredentialRefs(value, CredentialPurpose.ENV_INJECT, null, resolver)
    }

/** 解析请求头真值表（HTTP_HEADER 授权门，带目标 URL 做目的地绑定）。 */
fun McpServerConfig.resolveHeaders(resolver: McpCredentialResolver): Map<String, String> {
    val destination = CredentialDestination.Http(url)
    return headers.mapValues { (_, value) ->
        resolveCredentialRefs(value, CredentialPurpose.HTTP_HEADER, destination, resolver)
    }
}

/** 解析启动参数里的凭证引用（ENV_INJECT 授权门，与 env 同口径）。 */
fun McpServerConfig.resolveArgs(resolver: McpCredentialResolver): List<String> =
    args.map { resolveCredentialRefs(it, CredentialPurpose.ENV_INJECT, null, resolver) }

/** UI 表单解析：每行一个启动参数，空行丢弃。 */
fun parseArgsLines(text: String): List<String> =
    text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

/**
 * UI 表单解析：每行 `KEY=value`（env）或 `Name: value`（请求头，
 * 分隔符由 [separator] 指定）。格式不对的行抛错并指出行内容的前缀，
 * 不静默丢弃。
 */
fun parseKeyValueLines(text: String, separator: Char): Map<String, String> {
    val result = linkedMapOf<String, String>()
    text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
        val idx = line.indexOf(separator)
        require(idx > 0) { "格式不对（应为 键${separator}值）: ${line.take(40)}" }
        val key = line.substring(0, idx).trim()
        val value = line.substring(idx + 1).trim()
        require(key.isNotEmpty()) { "键不能为空: ${line.take(40)}" }
        result[key] = value
    }
    return result
}

/** env 表单回填文本。 */
fun Map<String, String>.toKeyValueLines(separator: Char): String =
    entries.joinToString("\n") { (key, value) -> "$key$separator$value" }

/**
 * MCP 配置存储：`.yao/mcp.json`，临时文件 + 原子移动整表替换。
 * 文件不存在返回空表；文件损坏时备份原件并显式提示，再回退空表
 * 继续运行，备份未成功前保存拒绝覆盖损坏原件。
 */
class McpStore(private val file: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private companion object {
        const val LABEL = "MCP 配置"
    }

    @Synchronized
    fun load(): McpBook {
        if (!Files.exists(file)) return McpBook()
        return runCatching {
            val text = Files.readString(file)
            if (text.isBlank()) McpBook()
            else json.decodeFromString<McpBook>(text).validated()
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, LABEL, cause = error)
            McpBook()
        }
    }

    @Synchronized
    fun save(book: McpBook): McpBook {
        val valid = book.validated()
        load()
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".mcp.json.tmp")
        Files.writeString(tmp, json.encodeToString(McpBook.serializer(), valid))
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
        return valid
    }

    /** 新增或按 id 更新一条，返回保存后的整表。 */
    @Synchronized
    fun upsert(server: McpServerConfig): McpBook {
        val current = load()
        val next = if (current.servers.any { it.id == server.id }) {
            current.servers.map { if (it.id == server.id) server else it }
        } else {
            current.servers + server
        }
        return save(McpBook(next))
    }

    /** 按 id 删除一条，返回保存后的整表。 */
    @Synchronized
    fun delete(id: String): McpBook =
        save(McpBook(load().servers.filter { it.id != id }))

    /** 按 id 启停一条，返回保存后的整表。 */
    @Synchronized
    fun setEnabled(id: String, enabled: Boolean): McpBook =
        save(McpBook(load().servers.map { if (it.id == id) it.copy(enabled = enabled) else it }))
}
