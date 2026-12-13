package vault

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import javax.net.ssl.SSLException

/**
 * 凭证类型化配套工具：元信息查询、验活、审计尾巴、生成器。
 *
 * 审批口径（与 ApprovalPolicy 一致）：vault_meta / vault_audit_tail
 * 只读脱敏免审批；vault_verify 拿凭证调目标、vault_generate 生成
 * 私钥/CA/密码进库，都是会话级审批（SESSION 档，不在特殊单次
 * 名单内；已开本会话允许/YOLO 时按会话级口径放行，与
 * vault_create 同档）；导出、删除仍走特殊单次。
 *
 * vault_generate 带 deployHost 时，本次调用的会话级审批同时视为
 * deploy_key 授权：deployHost 就在审批参数里，用户批准的正是
 * 「生成并部署到该主机」这一整件事。不能再要求事先
 * vault_authorize 授予 deploy_key——凭证在生成前不存在、授权
 * 无从授予，生成后再重试又会撞同名已存在，部署永远做不了。
 * 该授权只覆盖本次部署：部署前临时授予、部署后立即撤销，
 * 不留 30 分钟授权窗口（已有授权则保留不动）。
 *
 * 所有输出不含凭证值：生成物只报指纹/公钥/证书/CSR。
 */

/** vault_verify 的 HTTP 探针结果：只含类别与状态码，不含响应体。 */
data class VerifyProbeResult(val category: String, val statusCode: Int? = null)

/** 探针签名（可注入供单测）：url / method / header 名 / header 值（含前缀）。 */
typealias VerifyProbe = (String, String, String, String) -> VerifyProbeResult

/**
 * JDK HttpClient 的受限请求头（小写名）：由客户端按目标自动生成，
 * 手工设置会抛 IllegalArgumentException。vault_verify 收到这类
 * 头名是参数错误，必须在取用凭证前显式报 invalid_header，
 * 不能让探针把它吞成 network_error 误导排查方向。
 */
internal val VERIFY_RESTRICTED_HEADERS: Set<String> = setOf(
    "connection", "content-length", "expect", "host", "upgrade",
)

/** 验活头名的参数问题说明；合法返回 null。说明只含头名，不含值。 */
internal fun verifyHeaderProblem(header: String): String? = when {
    !header.matches(Regex("[A-Za-z0-9-]+")) ->
        "header name '$header' is invalid: use letters, digits and '-' only"
    header.lowercase() in VERIFY_RESTRICTED_HEADERS ->
        "header '$header' is a restricted HTTP header set automatically by the " +
            "HTTP client and cannot be supplied manually; use Authorization or " +
            "another credential header instead"
    else -> null
}

/** 头值前缀的参数问题（换行/控制字符会让 HTTP 客户端拒绝整头）；合法返回 null。 */
internal fun verifyPrefixProblem(prefix: String): String? =
    if (prefix.any { it == '\r' || it == '\n' || (it.code < 0x20 && it != '\t') }) {
        "prefix must not contain line breaks or control characters"
    } else {
        null
    }

/** 默认探针：不跟随重定向（防凭证头被带到另一主机），10 秒超时，丢弃响应体。 */
fun defaultVerifyProbe(): VerifyProbe = { url, method, headerName, headerValue ->
    runDefaultVerifyProbe(url, method, headerName, headerValue)
}

private fun runDefaultVerifyProbe(
    url: String,
    method: String,
    headerName: String,
    headerValue: String,
): VerifyProbeResult {
    // 参数问题先于网络动作判定，类别与工具层一致，不报 network_error。
    if (verifyHeaderProblem(headerName) != null) return VerifyProbeResult("invalid_header")
    if (!method.matches(Regex("[A-Za-z]+"))) return VerifyProbeResult("invalid_method")
    val uri = runCatching { URI.create(url) }.getOrNull()
        ?: return VerifyProbeResult("invalid_url")
    return try {
        val client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
        val request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(10))
            .header(headerName, headerValue)
            .method(method, HttpRequest.BodyPublishers.noBody())
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.discarding())
        val code = response.statusCode()
        VerifyProbeResult(
            category = when {
                code in 200..299 -> "ok"
                code == 401 || code == 403 -> "auth_rejected"
                code in 300..399 -> "redirect_not_followed"
                else -> "http_error"
            },
            statusCode = code,
        )
    } catch (e: HttpTimeoutException) {
        VerifyProbeResult("timeout")
    } catch (e: SSLException) {
        VerifyProbeResult("tls_error")
    } catch (e: IllegalArgumentException) {
        // 头值含换行等非法字符（凭证本身是多行文本等）：参数/形态
        // 问题，不是网络问题。异常消息可能回显头值，绝不外带。
        VerifyProbeResult("invalid_header")
    } catch (e: Exception) {
        VerifyProbeResult("network_error")
    }
}

/** 公钥部署回调：把公钥行部署到已保存 SSH 主机，返回结果说明。 */
typealias PublicKeyDeployer = suspend (
    hostName: String,
    credentialName: String,
    publicKeyLine: String,
) -> String

private fun textPart(text: String): List<UIMessagePart> = listOf(UIMessagePart.Text(text))

private fun JsonObject.str(key: String): String? =
    this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.intOrNull(key: String): Int? =
    this[key]?.jsonPrimitive?.longOrNull?.toInt()
        ?: this[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull()

private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun intProp(description: String): JsonObject = buildJsonObject {
    put("type", "integer")
    put("description", description)
}

/** 条目元信息 JSON（不含值/密文）：类型、解析 meta、公钥、授权、过期提醒。 */
internal fun vaultMetaJson(info: VaultCredentialInfo, lock: VaultLock): JsonObject =
    buildJsonObject {
        put("name", info.name)
        put("type", info.type)
        put("description", info.description)
        put("group", info.grp)
        if (info.publicKey.isNotBlank()) put("publicKey", info.publicKey)
        put("meta", buildJsonObject { info.meta.forEach { (k, v) -> put(k, v) } })
        put(
            "injectionModes",
            JsonArray(injectionModes(info.type).map { JsonPrimitive(it) }),
        )
        put("valueLength", info.valueLength)
        put("createdAt", info.createdAt)
        put("updatedAt", info.updatedAt)
        val authorized = CredentialPurpose.entries
            .filter { it.requiresAuthorization }
            .mapNotNull { purpose ->
                lock.grantExpiry(purpose, info.name)?.let { purpose.action to it }
            }
        if (authorized.isNotEmpty()) {
            put("authorizedPurposes", buildJsonObject {
                authorized.forEach { (action, expiry) -> put(action, expiry) }
            })
        }
        certExpiryWarning(info)?.let { put("expiryWarning", it) }
    }

internal fun vaultMetaTool(store: VaultStore, lock: VaultLock) = Tool(
    name = "vault_meta",
    description = "Query credential metadata without values: type, parsed meta (certificate " +
        "subject/issuer/SAN/expiry, key algorithm/bits/fingerprint, kubeconfig clusters/contexts, " +
        "cloud provider/access key id), public key, current authorizations, expiry warning. " +
        "Omit name for all entries. No approval needed.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", stringProp("Credential name (optional; omit for all)"))
            },
            required = listOf(),
        )
    },
    needsApproval = { false },
    execute = { input: JsonElement ->
        val name = (input as? JsonObject)?.str("name")
        val infos = store.list().filter { name == null || it.name == name }
        if (name != null && infos.isEmpty()) {
            textPart(buildJsonObject {
                put("found", false)
                put("name", name)
            }.toString())
        } else {
            textPart(buildJsonObject {
                put("count", infos.size)
                put("credentials", buildJsonArray {
                    infos.forEach { add(vaultMetaJson(it, lock)) }
                })
            }.toString())
        }
    },
)

internal fun vaultVerifyTool(store: VaultStore, probe: VerifyProbe) = Tool(
    name = "vault_verify",
    description = "Verify a credential against a target HTTP endpoint: resolves it through the " +
        "http_exec authorization gate and endpoint binding, sends one request with the credential " +
        "in a header, and reports only success/failure category and status code. The value and " +
        "response body are never shown. Restricted headers the HTTP client sets itself " +
        "(Host, Connection, Content-Length, Expect, Upgrade) are rejected as an invalid_header " +
        "parameter error before the credential is resolved. Requires session approval and a " +
        "prior vault_authorize http_exec grant for the credential.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", stringProp("Credential name"))
                put("url", stringProp("Target URL, e.g. https://api.example.com/v1/models"))
                put("method", stringProp("HTTP method: GET (default) / HEAD / POST"))
                put(
                    "header",
                    stringProp(
                        "Header name (default Authorization; restricted headers Host / " +
                            "Connection / Content-Length / Expect / Upgrade are not allowed)",
                    ),
                )
                put("prefix", stringProp("Value prefix (default 'Bearer ' for Authorization, else empty)"))
            },
            required = listOf("name", "url"),
        )
    },
    needsApproval = { true },
    execute = { input: JsonElement ->
        val params = input.jsonObject
        val name = params.str("name") ?: error("name is required")
        val url = params.str("url") ?: error("url is required")
        val method = (params.str("method") ?: "GET").uppercase()
        val header = params.str("header") ?: "Authorization"
        val prefix = params.str("prefix")
            ?: if (header.equals("Authorization", ignoreCase = true)) "Bearer " else ""
        // 头名/前缀参数校验在取用凭证之前：参数错误不解密、不调探针。
        val headerProblem = verifyHeaderProblem(header) ?: verifyPrefixProblem(prefix)
        val target = runCatching { URI.create(url) }.getOrNull()
        when {
            target == null || target.scheme !in listOf("http", "https") || target.host == null ->
                textPart(verifyJson(name, false, "invalid_url", null, url))
            method !in listOf("GET", "HEAD", "POST") ->
                textPart(verifyJson(name, false, "invalid_method", null, url))
            headerProblem != null ->
                textPart(verifyJson(name, false, "invalid_header", null, url, headerProblem))
            else -> {
                val resolution = store.resolve(
                    name, CredentialPurpose.HTTP_HEADER,
                    CredentialDestination.Http(url), caller = "ai-tool-verify",
                )
                val granted = resolution as? VaultResolution.Granted
                if (granted == null) {
                    val category = when (resolution) {
                        is VaultResolution.Missing -> "missing"
                        is VaultResolution.NotAuthorized -> "not_authorized"
                        is VaultResolution.Locked -> "locked"
                        is VaultResolution.Rejected -> "endpoint_rejected"
                        is VaultResolution.Undecryptable -> "undecryptable"
                        is VaultResolution.Granted -> "ok"
                    }
                    store.recordAudit(name, "ai-tool-verify", "verify_denied")
                    textPart(verifyJson(name, false, category, null, url))
                } else {
                    val result = probe(url, method, header, prefix + granted.value)
                    val ok = result.category == "ok"
                    store.recordAudit(
                        name, "ai-tool-verify",
                        if (ok) "verify_ok" else "verify_failed",
                    )
                    val detail = if (result.category == "invalid_header") {
                        "credential value cannot be sent in an HTTP header " +
                            "(line breaks or control characters in the value?)"
                    } else {
                        null
                    }
                    textPart(verifyJson(name, ok, result.category, result.statusCode, url, detail))
                }
            }
        }
    },
)

private fun verifyJson(
    name: String,
    ok: Boolean,
    category: String,
    statusCode: Int?,
    url: String,
    detail: String? = null,
): String = buildJsonObject {
    put("name", name)
    put("ok", ok)
    put("category", category)
    detail?.let { put("detail", it) }
    statusCode?.let { put("statusCode", it) }
    // 只回 scheme://host[:port]/path，查询串可能带令牌不回显。
    val target = runCatching { URI.create(url) }.getOrNull()
    if (target?.host != null) {
        val port = if (target.port > 0) ":${target.port}" else ""
        put("target", "${target.scheme}://${target.host}$port${target.path ?: ""}")
    }
}.toString()

private val AUDIT_MASK_PATTERNS = listOf(
    Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+") to "$1***",
    Regex("\\bsk-[A-Za-z0-9_-]{8,}") to "***",
    Regex("\\bgh[pousr]_[A-Za-z0-9]{8,}") to "***",
    Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----") to "***",
)

/** 审计字段遮罩（审计本身不记值，这里再兜一层密钥形状）。 */
internal fun maskAuditField(text: String): String =
    AUDIT_MASK_PATTERNS.fold(text) { acc, (pattern, replacement) ->
        pattern.replace(acc, replacement)
    }

internal fun vaultAuditTailTool(store: VaultStore) = Tool(
    name = "vault_audit_tail",
    description = "Show the tail of the vault audit log (credential name, caller, action, time; " +
        "values are never recorded and secret-shaped text is masked). Optional name filter and " +
        "limit (default 20, max 100). No approval needed.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", stringProp("Only entries for this credential (optional)"))
                put("limit", intProp("Max entries (default 20, max 100)"))
            },
            required = listOf(),
        )
    },
    needsApproval = { false },
    execute = { input: JsonElement ->
        val params = input as? JsonObject
        val name = params?.str("name")
        val limit = (params?.intOrNull("limit") ?: 20).coerceIn(1, 100)
        val entries = store.auditLog()
            .filter { name == null || it.credentialName == name }
            .takeLast(limit)
        textPart(buildJsonObject {
            put("count", entries.size)
            put("entries", buildJsonArray {
                entries.forEach { entry ->
                    add(buildJsonObject {
                        put("credentialName", maskAuditField(entry.credentialName))
                        put("caller", maskAuditField(entry.caller))
                        put("action", maskAuditField(entry.action))
                        put("tsMs", entry.tsMs)
                        entry.lastTsMs?.let { put("lastTsMs", it) }
                        put("count", entry.count)
                    })
                }
            })
        }.toString())
    },
)

internal fun vaultGenerateTool(
    store: VaultStore,
    lock: VaultLock,
    deployer: PublicKeyDeployer?,
) = Tool(
    name = "vault_generate",
    description = "Generate a credential directly into the vault. action=ssh_key (ed25519 default, " +
        "or rsa; optional deployHost deploys the public key to a saved SSH host — approving this " +
        "call also authorizes that one deployment, no separate deploy_key grant is needed or " +
        "left behind), self_signed_cert, csr, ca_create (local CA), ca_issue (issue leaf from " +
        "caName; needs local_use grant on the CA), password, api_key. Private keys and generated " +
        "secrets are never shown; only fingerprint/public key/certificate/CSR are returned. " +
        "Requires session approval (session tier, not per-use special confirmation).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        listOf(
                            "ssh_key", "self_signed_cert", "csr", "ca_create",
                            "ca_issue", "password", "api_key",
                        ).forEach { add(JsonPrimitive(it)) }
                    })
                    put("description", "What to generate")
                })
                put("name", stringProp("New credential name (unique)"))
                put("description", stringProp("Short human description (optional)"))
                put("group", stringProp("Group (optional)"))
                put("algorithm", stringProp("ssh_key: ed25519 (default) or rsa"))
                put("rsaBits", intProp("RSA bits: 2048 (default) / 3072 / 4096"))
                put("comment", stringProp("ssh_key public key comment (optional)"))
                put(
                    "deployHost",
                    stringProp(
                        "ssh_key: saved SSH host name to deploy public key to (optional; " +
                            "approving this call authorizes that deployment)",
                    ),
                )
                put("subject", stringProp("cert/csr/ca: DN like CN=example.com,O=Acme,C=CN, or a plain common name"))
                put("san", stringProp("cert/csr/ca: comma-separated SAN domains/IPs (optional)"))
                put("days", intProp("cert/ca: validity days (default 397, CA default 1825)"))
                put("caName", stringProp("ca_issue: CA credential name in the vault"))
                put("length", intProp("password/api_key: length (password default 24, api_key default 40)"))
                put("charset", stringProp("password: alnum / symbols (default) / hex / base64url"))
                put("prefix", stringProp("api_key: prefix like sk- (optional)"))
            },
            required = listOf("action", "name"),
        )
    },
    needsApproval = { true },
    execute = { input: JsonElement ->
        val params = input.jsonObject
        val action = params.str("action") ?: error("action is required")
        val name = params.str("name") ?: error("name is required")
        val description = params.str("description") ?: ""
        val group = params.str("group") ?: "Other"
        val result = runCatching {
            generateIntoVault(store, lock, deployer, action, name, description, group, params)
        }
        result.fold(
            onSuccess = { textPart(it) },
            onFailure = { e -> textPart("vault_generate failed: ${e.message}") },
        )
    },
)

private suspend fun generateIntoVault(
    store: VaultStore,
    lock: VaultLock,
    deployer: PublicKeyDeployer?,
    action: String,
    name: String,
    description: String,
    group: String,
    params: JsonObject,
): String {
    fun subject(): String = params.str("subject")
        ?: throw IllegalArgumentException("subject is required for action=$action")
    fun sans(): List<String> = params.str("san")
        ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
    val rsaBits = params.intOrNull("rsaBits") ?: 2048

    return when (action) {
        "ssh_key" -> {
            val generated = generateSshKey(
                algorithm = params.str("algorithm") ?: "ed25519",
                rsaBits = rsaBits,
                comment = params.str("comment") ?: "",
            )
            val info = store.create(
                name = name,
                value = generated.privateKeyPem,
                description = description,
                type = CredentialType.SSH_KEY,
                grp = group,
                publicKey = generated.publicKeyLine,
                meta = mapOf("generated" to "ssh_key"),
                caller = "ai-tool-generate",
            )
            val deployHost = params.str("deployHost")
            var deployResult: String? = null
            if (deployHost != null) {
                deployResult = if (deployer == null) {
                    "deployment unavailable in this context; public key returned for manual install"
                } else {
                    // 本次 vault_generate 会话级审批即 deploy_key 授权
                    // （deployHost 在审批参数内，见文件头口径）：临时
                    // 授予供部署链路查授权，部署后立即撤销，不留
                    // 授权窗口；部署前已有授权则保留不动。
                    val hadPriorGrant = lock.isAuthorized(
                        CredentialPurpose.SSH_DEPLOY_KEY, name,
                    )
                    if (!hadPriorGrant) {
                        lock.grant(CredentialPurpose.SSH_DEPLOY_KEY, name)
                    }
                    try {
                        runCatching {
                            deployer(deployHost, name, generated.publicKeyLine)
                        }.getOrElse { "deployment failed: ${it.message}" }
                    } finally {
                        if (!hadPriorGrant) {
                            lock.revoke(CredentialPurpose.SSH_DEPLOY_KEY, name)
                        }
                    }
                }
            }
            buildJsonObject {
                put("created", info.name)
                put("type", info.type)
                put("algorithm", generated.algorithm)
                put("bits", generated.bits)
                put("fingerprint", generated.fingerprint)
                put("publicKey", generated.publicKeyLine)
                deployResult?.let { put("deploy", it) }
            }.toString()
        }
        "self_signed_cert", "ca_create" -> {
            val isCa = action == "ca_create"
            val cert = generateSelfSignedCertificate(
                subjectDn = subject(),
                sans = sans(),
                days = params.intOrNull("days") ?: if (isCa) 1825 else 397,
                isCa = isCa,
                rsaBits = rsaBits,
            )
            val info = store.create(
                name = name,
                value = cert.certificatePem + cert.privateKeyPem,
                description = description,
                type = CredentialType.CERTIFICATE,
                grp = group,
                meta = mapOf("generated" to action),
                caller = "ai-tool-generate",
            )
            buildJsonObject {
                put("created", info.name)
                put("type", info.type)
                put("isCa", isCa)
                put("subject", cert.subject)
                put("fingerprintSha256", cert.fingerprintSha256)
                put("notAfterMs", cert.notAfterMs)
                put("certificatePem", cert.certificatePem)
            }.toString()
        }
        "csr" -> {
            val csr = generateCsr(subject(), sans(), rsaBits)
            val info = store.create(
                name = name,
                value = csr.csrPem + csr.privateKeyPem,
                description = description,
                type = CredentialType.GENERIC,
                grp = group,
                meta = mapOf(
                    "generated" to "csr",
                    "kind" to "csr",
                    "subject" to csr.subject,
                ) + if (sans().isEmpty()) {
                    emptyMap()
                } else {
                    mapOf("san" to sans().joinToString(","))
                },
                caller = "ai-tool-generate",
            )
            buildJsonObject {
                put("created", info.name)
                put("type", info.type)
                put("subject", csr.subject)
                put("csrPem", csr.csrPem)
            }.toString()
        }
        "ca_issue" -> {
            val caName = params.str("caName")
                ?: throw IllegalArgumentException("caName is required for action=ca_issue")
            val resolution = store.resolve(
                caName, CredentialPurpose.LOCAL_USE, caller = "ai-tool-generate",
            )
            val granted = resolution as? VaultResolution.Granted
                ?: throw IllegalArgumentException(
                    "CA credential $caName unavailable: ${resolution.failureMessage()}；" +
                        "请先 vault_authorize 授予 local_use",
                )
            val leaf = issueCertificateFromCa(
                caBundle = granted.value,
                subjectDn = subject(),
                sans = sans(),
                days = params.intOrNull("days") ?: 397,
                rsaBits = rsaBits,
            )
            // 叶子 + CA 证书 + 叶子私钥成链存入，TLS 场景可直接文件注入。
            val caCertPem = pemBlocks(granted.value)
                .first { it.label == "CERTIFICATE" }
                .let { pemEncode("CERTIFICATE", it.der) }
            val info = store.create(
                name = name,
                value = leaf.certificatePem + caCertPem + leaf.privateKeyPem,
                description = description,
                type = CredentialType.CERT_CHAIN,
                grp = group,
                meta = mapOf("generated" to "ca_issue", "ca_name" to caName),
                caller = "ai-tool-generate",
            )
            buildJsonObject {
                put("created", info.name)
                put("type", info.type)
                put("subject", leaf.subject)
                put("issuer", leaf.issuer)
                put("fingerprintSha256", leaf.fingerprintSha256)
                put("notAfterMs", leaf.notAfterMs)
                put("certificatePem", leaf.certificatePem)
            }.toString()
        }
        "password" -> {
            val password = generatePassword(
                length = params.intOrNull("length") ?: 24,
                charset = params.str("charset") ?: "symbols",
            )
            val info = store.create(
                name = name,
                value = password,
                description = description,
                type = CredentialType.BASIC_AUTH,
                grp = group,
                meta = mapOf("generated" to "password"),
                caller = "ai-tool-generate",
            )
            buildJsonObject {
                put("created", info.name)
                put("type", info.type)
                put("length", password.length)
                put("note", "value stored in vault only; use vault_export_file to retrieve it")
            }.toString()
        }
        "api_key" -> {
            val apiKey = generateApiKey(
                length = params.intOrNull("length") ?: 40,
                prefix = params.str("prefix") ?: "",
            )
            val info = store.create(
                name = name,
                value = apiKey,
                description = description,
                type = CredentialType.API_KEY,
                grp = group,
                meta = mapOf("generated" to "api_key"),
                caller = "ai-tool-generate",
            )
            buildJsonObject {
                put("created", info.name)
                put("type", info.type)
                put("length", apiKey.length)
                put("note", "value stored in vault only; use vault_export_file to retrieve it")
            }.toString()
        }
        else -> throw IllegalArgumentException("unknown action: $action")
    }
}
