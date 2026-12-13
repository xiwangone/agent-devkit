package vault

import yao.UserWarnings

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 凭证库条目（落盘形态）。
 *
 * 明文值只以 [valueEncrypted] 密文形式存在；[metaJson] 是白名单过滤后的
 * 非敏感元数据（见 [CredentialMeta]）；[valueLength] 供脱敏展示。
 */
@Serializable
data class VaultCredential(
    val id: Long = 0,
    /** 变量名，如 DEEPSEEK_API_KEY（唯一）。 */
    val name: String,
    val description: String = "",
    /** SSH 公钥（明文，本身公开；非密钥类条目留空）。 */
    val publicKey: String = "",
    /** 分组：Git / AI / ECS / MCP / Notification / Other。 */
    val grp: String = "Other",
    /** 凭据类型，取值见 [CredentialType]；空 = 未分类。 */
    val type: String = "",
    /** 非敏感元数据 JSON（白名单键），空串 = 无元数据。 */
    val metaJson: String = "",
    /** 密文，格式由 VaultCipher 决定（AES-GCM 为 Base64(IV + ciphertext)）。 */
    val valueEncrypted: String,
    /** 明文长度（脱敏展示用）。 */
    val valueLength: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

/** 脱敏视图：不含密文，供列表与工具输出。 */
@Serializable
data class VaultCredentialInfo(
    val id: Long,
    val name: String,
    val description: String,
    val publicKey: String,
    val grp: String,
    val type: String,
    /** 白名单元数据（已解码）。 */
    val meta: Map<String, String>,
    val valueLength: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

fun VaultCredential.toInfo(): VaultCredentialInfo = VaultCredentialInfo(
    id = id,
    name = name,
    description = description,
    publicKey = publicKey,
    grp = grp,
    type = type,
    meta = CredentialMeta.decode(metaJson),
    valueLength = valueLength,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

/**
 * 审计记录：只记凭证名、调用方、动作与时间，绝不记值。
 * 拒绝类动作以 `<action>_denied` / `_missing` / `_undecryptable` 区分。
 */
@Serializable
data class VaultAuditEntry(
    val id: Long = 0,
    val credentialName: String,
    /** 调用方标识：ai-tool / app / manual 等。 */
    val caller: String,
    /** 动作：[CredentialPurpose.action] 或 save_create / save_delete 等。 */
    val action: String,
    val conversationId: String? = null,
    val modelId: String? = null,
    val assistantId: String? = null,
    val source: String? = null,
    /** 首次发生时间（毫秒）。 */
    val tsMs: Long = System.currentTimeMillis(),
    /** 聚合计数（单次行为为 1）。 */
    val count: Int = 1,
    /** 末次发生时间（聚合行更新；单次行为 null）。 */
    val lastTsMs: Long? = null,
)

/**
 * 凭证使用目的。决定该场景是否需要会话授权门，并决定审计 action 名。
 * 分档依据是"值会被怎么用"：注入子进程环境、代发请求、SSH 执行、
 * 部署公钥、导出、本地签名都需授权；进程内桥接与本地 MCP 鉴权不设门。
 */
enum class CredentialPurpose(val action: String, val requiresAuthorization: Boolean) {
    /** 注入子进程环境变量。 */
    ENV_INJECT("env_inject", requiresAuthorization = true),

    /** 注入临时文件（私钥/证书/kubeconfig 等文件形态，进程结束即删）。 */
    FILE_INJECT("file_inject", requiresAuthorization = true),

    /** 注入 HTTP 请求头（值不出进程，但可代用户发请求）。 */
    HTTP_HEADER("http_exec", requiresAuthorization = true),

    /** SSH 认证握手。 */
    SSH_AUTH("ssh_exec", requiresAuthorization = true),

    /** 部署 SSH 公钥到远端（授权变更）。 */
    SSH_DEPLOY_KEY("deploy_key", requiresAuthorization = true),

    /** 本地 MCP 服务鉴权令牌。 */
    MCP_AUTH("mcp_auth", requiresAuthorization = false),

    /** 导出凭证包。 */
    EXPORT("export_env", requiresAuthorization = true),

    /** 后端通道桥接取用（SSH 隧道等）。 */
    WEB_BRIDGE("web_bridge", requiresAuthorization = false),

    /** 本地签名 / 加解密取用。 */
    LOCAL_USE("local_use", requiresAuthorization = true),
    ;

    companion object {
        /** 按枚举名或 action 名解析（大小写不敏感），解析不到返回 null。 */
        fun parse(text: String): CredentialPurpose? {
            val t = text.trim()
            return entries.firstOrNull { it.name.equals(t, ignoreCase = true) || it.action.equals(t, ignoreCase = true) }
        }
    }
}

/**
 * 凭证类型标识与自动推断。取值与通用凭据交换格式的类型名对齐
 * （`ssh-key` / `api-key` / `basic-auth` / `totp` / `custom-fields`），
 * 空串表示未分类，写入时由 [infer] 尽量补全。
 */
object CredentialType {
    const val UNCLASSIFIED = ""
    const val SSH_KEY = "ssh-key"
    const val API_KEY = "api-key"
    const val BASIC_AUTH = "basic-auth"
    const val TOTP = "totp"
    const val CUSTOM = "custom-fields"

    /** 云访问密钥（AK/SK）：access_key_id 在明文元数据，密文为 secret key。 */
    const val CLOUD_AK = "cloud-ak"

    /** 单张 X.509 证书（可附带私钥 PEM 拼接成 bundle）。 */
    const val CERTIFICATE = "certificate"

    /** 证书链（叶子 + 中间/根，可附带私钥）。 */
    const val CERT_CHAIN = "cert-chain"

    /** kubeconfig 文件内容（YAML 或 JSON 形态）。 */
    const val KUBECONFIG = "kubeconfig"

    /** 云凭证成对字段（JSON 或 INI 形态，access key id 进元数据）。 */
    const val CLOUD_CREDENTIALS = "cloud-credentials"

    /** 通用不透明值（显式声明，不做结构校验）。 */
    const val GENERIC = "generic"

    val KNOWN: Set<String> = setOf(
        SSH_KEY, API_KEY, BASIC_AUTH, TOTP, CUSTOM, CLOUD_AK,
        CERTIFICATE, CERT_CHAIN, KUBECONFIG, CLOUD_CREDENTIALS, GENERIC,
    )

    /**
     * 推断类型：只看名称与值的结构性特征。顺序有意为之——
     * 先判结构化文档（JSON / 证书 / kubeconfig / 云凭证），再判
     * 真能解析的私钥/公钥结构，最后看名称后缀。
     *
     * JSON 文档（`{` 开头）绝不按子串归 ssh-key：服务账号 JSON 里
     * `private_key` 字段内嵌转义过的 PEM 文本，整份文档是云凭证
     * 文档而非 SSH 私钥；能认出成对 AK/SK 字段的归
     * [CLOUD_CREDENTIALS]，其余 JSON（含服务账号文档，现有
     * cloud-credentials 解析只认成对 AK/SK 字段）归 [CUSTOM]
     * 原样存入，不因内嵌 PEM 子串被 ssh-key 解析拒绝。
     *
     * ssh-key 只认真解析：PEM 私钥块须能解码且算法结构可解析
     * （含加密私钥块），或值/公钥字段是可解析的 authorized_keys
     * 公钥行；仅含 `PRIVATE KEY-----` 子串的文本不算。
     */
    fun infer(name: String, value: String, publicKey: String = ""): String {
        val n = name.uppercase()
        val text = value.trim()
        if (text.startsWith("{")) {
            if (looksLikeKubeconfig(value)) return KUBECONFIG
            if (looksLikeCloudCredentials(value)) return CLOUD_CREDENTIALS
            return CUSTOM
        }
        val certCount = Regex("-----BEGIN CERTIFICATE-----").findAll(value).count()
        if (certCount > 1) return CERT_CHAIN
        if (certCount == 1) return CERTIFICATE
        if (looksLikeKubeconfig(value)) return KUBECONFIG
        if (looksLikeCloudCredentials(value)) return CLOUD_CREDENTIALS
        if (hasParseablePrivateKeyBlock(name, value)) return SSH_KEY
        if (isParseablePublicKeyLine(name, text) ||
            (publicKey.isNotBlank() && isParseablePublicKeyLine(name, publicKey.trim()))
        ) {
            return SSH_KEY
        }
        if (n.endsWith("_TOTP") || n.endsWith("_OTP") || n.contains("_2FA")) return TOTP
        if (n.endsWith("_PWD") || n.endsWith("_PASS") || n.contains("PASSWORD")) return BASIC_AUTH
        if (n.endsWith("_AK") || n.endsWith("_ACCESS_KEY_ID") || n.contains("ACCESS_KEY")) return CLOUD_AK
        if (n.endsWith("_TOKEN") || n.endsWith("_API_KEY") || n.endsWith("_KEY") ||
            n.contains("APIKEY") || n.contains("SECRET")
        ) {
            return API_KEY
        }
        return CUSTOM
    }

    /** 值里是否存在真能解析的 PEM 私钥块（解码 + 算法结构校验）。 */
    private fun hasParseablePrivateKeyBlock(name: String, value: String): Boolean =
        pemBlocks(value)
            .filter { it.label.contains("PRIVATE KEY") }
            .any { block -> runCatching { parsePrivateKeyBlock(name, block) }.isSuccess }

    /** 文本是否为可解析的 authorized_keys 公钥行（单行，类型与内容一致）。 */
    private fun isParseablePublicKeyLine(name: String, line: String): Boolean =
        line.isNotBlank() && line.none { it == '\n' || it == '\r' } &&
            runCatching { parseAuthorizedKeysLine(name, line) }.isSuccess

    /** 是否是可以落库的类型值（空串表示未分类，允许）。 */
    fun isValid(type: String): Boolean = type.isEmpty() || type in KNOWN
}

/**
 * 凭证的非敏感元数据（明文存储，落 [VaultCredential.metaJson]）。
 *
 * 白名单是"秘密绝不进明文列"的强制点：只有 [ALLOWED_KEYS] 与
 * `custom.<标签>` 前缀的键允许落明文，其余在 [encode] 时丢弃，
 * 不靠调用方自觉。解析容错：空串、非法 JSON、非字符串值一律忽略。
 */
object CredentialMeta {

    val ALLOWED_KEYS: Set<String> = setOf(
        "endpoint", // 接口基址 / SSH 目标（目的地绑定）
        "path", // 接口路径
        "header", // 注入用的请求头名
        "prefix", // 值前缀（如 "Bearer "）
        "username", // 账号名（口令仍走密文）
        "algorithm", // TOTP 算法
        "digits", // TOTP 位数
        "period", // TOTP 周期（秒）
        "account", // 账号 / 登录名 / 邮箱
        "access_key_id", // 云访问密钥 ID；配套 secret 仍走密文
        "user_id",
        "domain_id",
        "project_id",
        "region",
        "value_fp", // 值指纹（不见值比对用）
        // 类型化凭证解析出的非敏感元信息（证书/私钥/kubeconfig/云凭证）
        "subject", "issuer", "san", "not_before", "not_after", "serial",
        "signature_algorithm", "fingerprint_sha256", "is_ca", "chain_length",
        "chain_subjects", "has_private_key", "key_algorithm", "key_bits",
        "encrypted", "value_length", "clusters", "contexts", "current_context",
        "server", "namespace", "provider", "kind", "ca_name", "generated",
    )

    /** 自定义字段键前缀：`custom.<标签>`，值是明文备注，禁止放密钥/口令。 */
    const val CUSTOM_PREFIX = "custom."

    private fun isAllowedKey(key: String): Boolean = key in ALLOWED_KEYS || key.startsWith(CUSTOM_PREFIX)

    private val jsonCodec = Json { prettyPrint = false }

    /** 白名单过滤后序列化；全部为空返回空串（不写 "{}"）。 */
    fun encode(meta: Map<String, String>): String {
        val kept = meta.filter { (k, v) -> isAllowedKey(k) && v.isNotBlank() }
        if (kept.isEmpty()) return ""
        return jsonCodec.encodeToString(
            JsonObject.serializer(),
            JsonObject(kept.mapValues { JsonPrimitive(it.value) }),
        )
    }

    /** 容错解析：空串 / 非法 JSON / 非字符串值 / 非白名单键一律忽略。 */
    fun decode(metaJson: String): Map<String, String> {
        if (metaJson.isBlank()) return emptyMap()
        val obj = runCatching { jsonCodec.parseToJsonElement(metaJson) as? JsonObject }.getOrNull()
            ?: return emptyMap()
        return obj.mapNotNull { (k, v) ->
            val s = (v as? JsonPrimitive)?.contentOrNull
            if (isAllowedKey(k) && !s.isNullOrBlank()) k to s else null
        }.toMap()
    }

    /**
     * metaJson 非空但元数据不可读：不是合法 JSON 对象，或
     * `endpoint` 键存在却不是字符串（目的地绑定不可读——
     * [decode] 对对象/数组/null 直接丢弃、数字/布尔当字符串读，
     * 绑定语义都不可信；若按未绑定处理等于静默解除绑定）。
     * endpoint 为空字符串按未绑定，不算损坏。
     */
    fun isCorrupt(metaJson: String): Boolean {
        if (metaJson.isBlank()) return false
        val obj = runCatching { jsonCodec.parseToJsonElement(metaJson) as? JsonObject }
            .getOrNull() ?: return true
        val endpoint = obj["endpoint"] ?: return false
        return (endpoint as? JsonPrimitive)?.isString != true
    }

    /** 非白名单键（供写入侧提示；不阻断，只是不落明文）。 */
    fun rejectedKeys(meta: Map<String, String>): Set<String> = meta.keys.filterNot { isAllowedKey(it) }.toSet()
}

/** 凭证本次要去的目的地（目的地绑定只认这两种形状）。 */
sealed interface CredentialDestination {

    /** SSH 目标：host / port / user（逻辑目的地）。 */
    data class Ssh(val host: String, val port: Int = 22, val user: String = "") : CredentialDestination

    /** HTTP 目标：完整 URL。 */
    data class Http(val url: String) : CredentialDestination
}

/**
 * 目的地绑定判定：凭证 `meta.endpoint` 为空 = 未绑定，不限制；
 * 绑定后本次请求必须命中，否则返回拒绝原因（null = 通过）。
 *
 * - SSH 的 endpoint 写 `host` / `host:port` / `user@host` / `user@host:port`
 *   （可带 `ssh://` 前缀，多个用逗号分隔，任一命中即通过）；
 *   没写的维度（端口/用户）不限制；host 不区分大小写，user 区分。
 * - HTTP 的 endpoint 写接口基址 URL，请求须同 scheme、同 host、同有效端口，
 *   且路径在基址路径之下（按路径段边界匹配，`/v1` 不命中 `/v10`）；
 *   endpoint 不带 scheme 时按 `https://` 补全。
 */
fun checkEndpoint(entry: VaultCredential, destination: CredentialDestination): String? {
    if (CredentialMeta.isCorrupt(entry.metaJson)) {
        // 元数据损坏时绑定信息不可读：拒绝本次取用并显式提示，
        // 不按未绑定静默放行。
        UserWarnings.postOnce(
            "vault-meta-corrupt-${entry.name}",
            "⚠️ 凭证 ${entry.name} 的元数据损坏，目的地绑定不可读，本次取用已拒绝；请删除后重新创建该凭证。",
        )
        return "Credential ${entry.name} metadata is corrupt; endpoint binding unreadable"
    }
    val endpoint = CredentialMeta.decode(entry.metaJson)["endpoint"]?.trim().orEmpty()
    if (endpoint.isEmpty()) return null
    val matched = when (destination) {
        is CredentialDestination.Ssh -> endpoint.split(',').any {
            sshEndpointMatches(it.trim(), destination.host, destination.port, destination.user)
        }
        is CredentialDestination.Http -> httpEndpointMatches(endpoint, destination.url)
    }
    if (matched) return null
    val request = when (destination) {
        is CredentialDestination.Ssh -> "${destination.host}:${destination.port}"
        is CredentialDestination.Http -> destination.url.take(200)
    }
    return "Credential is not authorized for this destination (bound endpoint $endpoint, request $request)"
}

internal fun sshEndpointMatches(endpoint: String, host: String, port: Int, user: String): Boolean {
    var e = endpoint.trim()
    if (e.isEmpty()) return false
    if (e.startsWith("ssh://", ignoreCase = true)) e = e.substring(6)
    val atIdx = e.lastIndexOf('@')
    val expectedUser = if (atIdx >= 0) e.substring(0, atIdx) else null
    val rest = if (atIdx >= 0) e.substring(atIdx + 1) else e
    if (expectedUser != null && expectedUser != user) return false
    val (expectedHost, expectedPort) = parseSshHostPort(rest) ?: return false
    if (!expectedHost.equals(host, ignoreCase = true)) return false
    if (expectedPort != null && expectedPort != port) return false
    return true
}

/**
 * 拆 `host[:port]`。`[v6]:port` 括号形态与无括号 IPv6（整体当 host、无端口）
 * 都处理；冒号后非数字则整串当 host。
 */
private fun parseSshHostPort(rest: String): Pair<String, Int?>? {
    if (rest.isEmpty()) return null
    if (rest.startsWith("[")) {
        val close = rest.indexOf(']')
        if (close < 0) return null
        val host = rest.substring(1, close)
        if (host.isEmpty()) return null
        val tail = rest.substring(close + 1)
        if (tail.isEmpty()) return host to null
        if (!tail.startsWith(":")) return null
        val port = tail.substring(1).toIntOrNull() ?: return null
        return host to port
    }
    val colonCount = rest.count { it == ':' }
    if (colonCount == 0) return rest to null
    if (colonCount > 1) return rest to null
    val (host, portText) = rest.split(":")
    if (host.isEmpty()) return null
    val port = portText.toIntOrNull() ?: return rest to null
    return host to port
}

internal fun httpEndpointMatches(endpoint: String, url: String): Boolean {
    val base = parseEndpointUrl(endpoint) ?: return false
    val req = runCatching { java.net.URI(url) }.getOrNull() ?: return false
    if (base.host.isNullOrBlank() || req.host.isNullOrBlank()) return false
    if (!base.scheme.equals(req.scheme, ignoreCase = true)) return false
    if (!base.host.equals(req.host, ignoreCase = true)) return false
    if (effectivePort(base) != effectivePort(req)) return false
    val basePath = base.path.trimEnd('/')
    if (basePath.isEmpty()) return true
    val reqPath = req.path
    return reqPath == basePath || reqPath.startsWith("$basePath/")
}

private fun parseEndpointUrl(endpoint: String): java.net.URI? {
    val trimmed = endpoint.trim()
    if (trimmed.isEmpty()) return null
    val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
    return runCatching { java.net.URI(withScheme) }.getOrNull()
}

private fun effectivePort(uri: java.net.URI): Int =
    if (uri.port != -1) uri.port
    else if (uri.scheme.equals("https", ignoreCase = true)) 443
    else 80
