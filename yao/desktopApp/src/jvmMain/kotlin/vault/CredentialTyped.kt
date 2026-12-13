package vault

import yao.UserWarnings
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.RSAPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.util.Base64

/**
 * 类型化凭证的存入解析与校验。
 *
 * 口径：显式声明或推断出的结构化类型（证书 / 私钥 / kubeconfig /
 * 云凭证）必须能解析，解析失败抛 [IllegalArgumentException] 显式报错，
 * 绝不静默降级成 generic/custom-fields 存进去。解析出的非敏感元信息
 * （有效期、域名、颁发者、算法位数、指纹等）进明文 meta 供列表展示，
 * 值本身仍只以密文落盘。过期证书允许存入（便于查看），但显式提醒。
 */
data class ParsedCredential(
    val type: String,
    /** 非敏感元信息（键须在 CredentialMeta 白名单内）。 */
    val meta: Map<String, String> = emptyMap(),
    /** 解析出的公开材料（SSH 公钥行）；无则空串。 */
    val publicKey: String = "",
    /** 存入时要显式提示用户的问题（如证书已过期）。 */
    val warnings: List<String> = emptyList(),
)

/** 证书过期提醒窗口（天）。 */
const val CERT_EXPIRY_WARN_DAYS = 30L

private val PEM_BLOCK = Regex(
    "-----BEGIN ([A-Z0-9 ]+)-----([A-Za-z0-9+/=\\s\\r\\n]+?)-----END \\1-----",
)

internal data class PemBlock(val label: String, val der: ByteArray)

internal fun pemBlocks(value: String): List<PemBlock> =
    PEM_BLOCK.findAll(value).mapNotNull { match ->
        val der = runCatching {
            Base64.getMimeDecoder().decode(match.groupValues[2].replace(Regex("\\s"), ""))
        }.getOrNull() ?: return@mapNotNull null
        PemBlock(match.groupValues[1].trim(), der)
    }.toList()

internal fun pemEncode(label: String, der: ByteArray): String {
    val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
    return "-----BEGIN $label-----\n$body\n-----END $label-----\n"
}

/** SHA-256 指纹：证书用小写 hex，SSH 公钥用 OpenSSH 风格 `SHA256:<base64 无填充>`。 */
fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

fun sshFingerprint(publicKeyBlob: ByteArray): String =
    "SHA256:" + Base64.getEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(publicKeyBlob))

/**
 * 按 [type] 解析校验 [value]。type 须已解析（显式或推断），
 * 未知类型直接报错。返回元信息与公开材料；失败抛异常且不落库。
 */
fun parseTypedCredential(
    type: String,
    name: String,
    value: String,
    publicKey: String = "",
): ParsedCredential = when (type) {
    CredentialType.CERTIFICATE -> parseCertificates(name, value, expectChain = false)
    CredentialType.CERT_CHAIN -> parseCertificates(name, value, expectChain = true)
    CredentialType.SSH_KEY -> parseSshKey(name, value, publicKey)
    CredentialType.KUBECONFIG -> parseKubeconfig(name, value)
    CredentialType.CLOUD_CREDENTIALS -> parseCloudCredentials(name, value)
    CredentialType.API_KEY -> {
        rejectStructuredMismatch(name, type, value)
        require(value.isNotBlank()) { "凭证 $name 的值不能为空" }
        ParsedCredential(type, meta = mapOf("value_length" to value.trim().length.toString()))
    }
    CredentialType.BASIC_AUTH, CredentialType.CLOUD_AK, CredentialType.GENERIC,
    CredentialType.CUSTOM, CredentialType.UNCLASSIFIED -> {
        require(value.isNotBlank()) { "凭证 $name 的值不能为空" }
        ParsedCredential(type)
    }
    CredentialType.TOTP -> {
        val compact = value.replace(Regex("[\\s-]"), "").uppercase()
        require(compact.matches(Regex("[A-Z2-7]+={0,6}")) && compact.length >= 8) {
            "凭证 $name 声明为 totp，但值不是有效的 Base32 密钥"
        }
        ParsedCredential(type)
    }
    else -> throw IllegalArgumentException("unknown credential type: $type")
}

/** 显式声明为简单类型却塞了结构化材料时报错，避免类型与内容对不上。 */
private fun rejectStructuredMismatch(name: String, type: String, value: String) {
    val blocks = pemBlocks(value)
    require(blocks.none { it.label.contains("CERTIFICATE") || it.label.contains("PRIVATE KEY") }) {
        "凭证 $name 声明为 $type，但值包含 PEM 证书/私钥块；请改用 certificate / cert-chain / ssh-key 类型"
    }
    require(!looksLikeKubeconfig(value)) {
        "凭证 $name 声明为 $type，但值是 kubeconfig 结构；请改用 kubeconfig 类型"
    }
}

internal fun looksLikeKubeconfig(value: String): Boolean {
    val text = value.trim()
    if (text.startsWith("{")) {
        return text.contains("\"kind\"") && text.contains("Config") && text.contains("\"clusters\"")
    }
    return Regex("(?m)^kind:\\s*Config\\s*$").containsMatchIn(text) &&
        Regex("(?m)^clusters:\\s*$").containsMatchIn(text)
}

internal fun looksLikeCloudCredentials(value: String): Boolean {
    val text = value.trim()
    if (text.startsWith("{")) {
        return listOf("access_key_id", "accessKeyId", "aws_access_key_id", "secret_access_key")
            .any { text.contains("\"$it\"") }
    }
    return Regex("(?im)^\\s*(aws_)?access_key_id\\s*=").containsMatchIn(text) &&
        Regex("(?im)^\\s*(aws_)?secret(_access)?_key\\s*=").containsMatchIn(text)
}

// ---------------------------------------------------------------- 证书

private fun parseCertificates(name: String, value: String, expectChain: Boolean): ParsedCredential {
    val certBlocks = pemBlocks(value).filter { it.label == "CERTIFICATE" }
    require(certBlocks.isNotEmpty()) {
        "凭证 $name 声明为 ${if (expectChain) "cert-chain" else "certificate"}，" +
            "但值里没有可解析的 PEM 证书块（-----BEGIN CERTIFICATE-----）"
    }
    if (expectChain) {
        require(certBlocks.size >= 2) {
            "凭证 $name 声明为 cert-chain，但只有 ${certBlocks.size} 张证书；单张请用 certificate 类型"
        }
    } else {
        require(certBlocks.size == 1) {
            "凭证 $name 声明为 certificate，但有 ${certBlocks.size} 张证书；多张请用 cert-chain 类型"
        }
    }
    val factory = CertificateFactory.getInstance("X.509")
    val certs = certBlocks.map { block ->
        runCatching {
            factory.generateCertificate(ByteArrayInputStream(block.der)) as X509Certificate
        }.getOrElse {
            throw IllegalArgumentException("凭证 $name 的证书解析失败：${it.message}")
        }
    }
    val leaf = certs.first()
    val san = runCatching { leaf.subjectAlternativeNames }.getOrNull()
        ?.mapNotNull { entry ->
            val kind = entry.getOrNull(0) as? Int
            val data = entry.getOrNull(1) as? String
            when (kind) {
                2 -> data
                7 -> data?.let { "IP:$it" }
                else -> null
            }
        }
        .orEmpty()
    val keyBlocks = pemBlocks(value).filter { it.label.contains("PRIVATE KEY") }
    val keyMeta = if (keyBlocks.isEmpty()) {
        mapOf("has_private_key" to "false")
    } else {
        // 附带私钥时一并校验，坏私钥不静默存入。
        val parsedKey = parsePrivateKeyBlock(name, keyBlocks.first())
        mapOf(
            "has_private_key" to "true",
            "key_algorithm" to parsedKey.first,
            "key_bits" to parsedKey.second.toString(),
        )
    }
    val now = System.currentTimeMillis()
    val warnings = mutableListOf<String>()
    if (leaf.notAfter.time < now) {
        warnings += "凭证 $name 的证书已于 ${Instant.ofEpochMilli(leaf.notAfter.time)} 过期"
    } else if (leaf.notBefore.time > now) {
        warnings += "凭证 $name 的证书尚未生效（生效时间 ${Instant.ofEpochMilli(leaf.notBefore.time)}）"
    }
    val meta = mutableMapOf(
        "subject" to leaf.subjectX500Principal.name,
        "issuer" to leaf.issuerX500Principal.name,
        "not_before" to leaf.notBefore.time.toString(),
        "not_after" to leaf.notAfter.time.toString(),
        "serial" to leaf.serialNumber.toString(16),
        "signature_algorithm" to leaf.sigAlgName,
        "fingerprint_sha256" to sha256Hex(leaf.encoded),
        "is_ca" to (leaf.basicConstraints >= 0).toString(),
        "chain_length" to certs.size.toString(),
    )
    if (san.isNotEmpty()) meta["san"] = san.joinToString(",")
    if (certs.size > 1) {
        meta["chain_subjects"] = certs.joinToString(" > ") { it.subjectX500Principal.name }
    }
    meta.putAll(keyMeta)
    return ParsedCredential(
        type = if (expectChain) CredentialType.CERT_CHAIN else CredentialType.CERTIFICATE,
        meta = meta,
        warnings = warnings,
    )
}

// ---------------------------------------------------------------- SSH 私钥

/** 私钥块解析结果：算法名 to 位数。解析不了抛异常（加密私钥单独放行并标注）。 */
internal fun parsePrivateKeyBlock(name: String, block: PemBlock): Pair<String, Int> {
    return when {
        block.label == "OPENSSH PRIVATE KEY" -> parseOpenSshPrivate(name, block.der).let {
            it.algorithm to it.bits
        }
        block.label == "ENCRYPTED PRIVATE KEY" -> "encrypted" to 0
        block.label == "PRIVATE KEY" -> parsePkcs8Private(name, block.der)
        block.label == "RSA PRIVATE KEY" -> {
            val ints = derSequenceIntegers(block.der)
            require(ints.size >= 2) { "凭证 $name 的 RSA 私钥解析失败" }
            "RSA" to ints[1].bitLength()
        }
        block.label == "EC PRIVATE KEY" -> {
            val seq = derRead(block.der, 0)
            require(seq.tag == 0x30) { "凭证 $name 的 EC 私钥解析失败" }
            val children = derChildren(seq)
            val octet = children.getOrNull(1)
            require(octet != null && octet.tag == 0x04) { "凭证 $name 的 EC 私钥解析失败" }
            "EC" to octet.content.size * 8
        }
        else -> throw IllegalArgumentException(
            "凭证 $name 的私钥块类型不受支持：${block.label}",
        )
    }
}

private fun parsePkcs8Private(name: String, der: ByteArray): Pair<String, Int> {
    for (algorithm in listOf("Ed25519", "RSA", "EC")) {
        val key = runCatching {
            KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(der))
        }.getOrNull() ?: continue
        val bits = when (key) {
            is RSAPrivateKey -> key.modulus.bitLength()
            is ECPrivateKey -> key.params?.curve?.field?.fieldSize ?: 0
            else -> 256 // Ed25519
        }
        return (if (algorithm == "Ed25519") "ed25519" else algorithm) to bits
    }
    throw IllegalArgumentException(
        "凭证 $name 的 PKCS#8 私钥解析失败（支持 Ed25519 / RSA / EC，未加密）",
    )
}

internal data class OpenSshPrivateInfo(
    val algorithm: String,
    val bits: Int,
    val encrypted: Boolean,
    /** authorized_keys 形态的公钥 blob（加密时仍可取）。 */
    val publicBlob: ByteArray?,
    val keyType: String,
    /** 私钥段里的注释（加密时取不到，为空）。 */
    val comment: String = "",
)

internal class SshWireReader(private val bytes: ByteArray) {
    private var pos = 0
    fun remaining(): Int = bytes.size - pos
    fun readBytes(count: Int): ByteArray {
        require(count >= 0 && pos + count <= bytes.size) { "truncated" }
        val out = bytes.copyOfRange(pos, pos + count)
        pos += count
        return out
    }
    fun readUint32(): Long {
        val b = readBytes(4)
        return ((b[0].toLong() and 0xff) shl 24) or ((b[1].toLong() and 0xff) shl 16) or
            ((b[2].toLong() and 0xff) shl 8) or (b[3].toLong() and 0xff)
    }
    fun readString(): ByteArray = readBytes(readUint32().toInt())
    fun readStringText(): String = String(readString(), Charsets.UTF_8)
}

internal fun parseOpenSshPrivate(name: String, der: ByteArray): OpenSshPrivateInfo {
    try {
        val magic = "openssh-key-v1\u0000".toByteArray(Charsets.UTF_8)
        require(der.size > magic.size && der.copyOf(magic.size).contentEquals(magic)) {
            "bad magic"
        }
        val reader = SshWireReader(der.copyOfRange(magic.size, der.size))
        val cipher = reader.readStringText()
        reader.readStringText() // kdfname
        reader.readString() // kdfoptions
        val keyCount = reader.readUint32()
        require(keyCount == 1L) { "expected exactly one key, got $keyCount" }
        val publicBlob = reader.readString()
        val (keyType, bits) = parseSshPublicBlob(publicBlob)
        if (cipher != "none") {
            return OpenSshPrivateInfo(keyType, bits, encrypted = true, publicBlob, keyType)
        }
        val section = SshWireReader(reader.readString())
        val check1 = section.readUint32()
        val check2 = section.readUint32()
        require(check1 == check2) { "checkints differ" }
        val sectionType = section.readStringText()
        require(sectionType == keyType) { "key type mismatch" }
        // 跳过各算法的私钥字段，取注释：ed25519 为 pub+priv，RSA 为 6 个 mpint。
        val comment = runCatching {
            when (keyType) {
                "ssh-ed25519" -> { section.readString(); section.readString() }
                "ssh-rsa" -> repeat(6) { section.readString() }
                else -> return@runCatching ""
            }
            section.readStringText()
        }.getOrDefault("")
        return OpenSshPrivateInfo(keyType, bits, encrypted = false, publicBlob, keyType, comment)
    } catch (e: Exception) {
        throw IllegalArgumentException("凭证 $name 的 OpenSSH 私钥解析失败：${e.message}")
    }
}

/** 公钥 blob（authorized_keys 第二段解码后）→ 密钥类型 to 位数。 */
internal fun parseSshPublicBlob(blob: ByteArray): Pair<String, Int> {
    val reader = SshWireReader(blob)
    val type = reader.readStringText()
    val bits = when (type) {
        "ssh-ed25519" -> {
            require(reader.readString().size == 32) { "ed25519 public key must be 32 bytes" }
            256
        }
        "ssh-rsa" -> {
            reader.readString() // e
            val modulus = reader.readString()
            java.math.BigInteger(1, modulus).bitLength()
        }
        "ecdsa-sha2-nistp256" -> 256
        "ecdsa-sha2-nistp384" -> 384
        "ecdsa-sha2-nistp521" -> 521
        else -> throw IllegalArgumentException("unsupported SSH key type: $type")
    }
    return type to bits
}

/** authorized_keys 一行 → (类型, blob)。解析失败抛异常。 */
internal fun parseAuthorizedKeysLine(name: String, line: String): Pair<String, ByteArray> {
    val parts = line.trim().split(Regex("\\s+"))
    require(parts.size >= 2) { "凭证 $name 的公钥不是 authorized_keys 形态（类型 + Base64）" }
    val blob = runCatching { Base64.getDecoder().decode(parts[1]) }.getOrElse {
        throw IllegalArgumentException("凭证 $name 的公钥 Base64 解析失败")
    }
    val (type, _) = runCatching { parseSshPublicBlob(blob) }.getOrElse {
        throw IllegalArgumentException("凭证 $name 的公钥解析失败：${it.message}")
    }
    require(type == parts[0]) {
        "凭证 $name 的公钥类型与内容不一致（声明 ${parts[0]}，实际 $type）"
    }
    return type to blob
}

private fun parseSshKey(name: String, value: String, publicKey: String): ParsedCredential {
    val blocks = pemBlocks(value)
    val keyBlock = blocks.firstOrNull { it.label.contains("PRIVATE KEY") }
    if (keyBlock == null) {
        // 只有公钥（publicKey 字段或值本身是 authorized_keys 行）也算 ssh-key，
        // 但两者都没有就显式报错，不当 generic 存。
        val line = publicKey.ifBlank { value.trim() }
        val (type, blob) = parseAuthorizedKeysLine(name, line)
        return ParsedCredential(
            type = CredentialType.SSH_KEY,
            meta = mapOf(
                "key_algorithm" to type,
                "key_bits" to parseSshPublicBlob(blob).second.toString(),
                "fingerprint_sha256" to sshFingerprint(blob),
                "has_private_key" to "false",
            ),
            publicKey = line.trim(),
        )
    }
    val meta = mutableMapOf("has_private_key" to "true")
    var derivedPublic = ""
    if (keyBlock.label == "OPENSSH PRIVATE KEY") {
        val info = parseOpenSshPrivate(name, keyBlock.der)
        meta["key_algorithm"] = info.keyType
        meta["key_bits"] = info.bits.toString()
        if (info.encrypted) meta["encrypted"] = "true"
        info.publicBlob?.let { blob ->
            meta["fingerprint_sha256"] = sshFingerprint(blob)
            derivedPublic = "${info.keyType} ${Base64.getEncoder().encodeToString(blob)}" +
                if (info.comment.isNotBlank()) " ${info.comment}" else ""
        }
    } else {
        val (algorithm, bits) = parsePrivateKeyBlock(name, keyBlock)
        meta["key_algorithm"] = algorithm
        meta["key_bits"] = bits.toString()
        if (algorithm == "encrypted") meta["encrypted"] = "true"
    }
    val effectivePublic = publicKey.ifBlank { derivedPublic }
    if (effectivePublic.isNotBlank()) {
        val (_, blob) = parseAuthorizedKeysLine(name, effectivePublic)
        val fingerprint = sshFingerprint(blob)
        val existing = meta["fingerprint_sha256"]
        require(existing == null || existing == fingerprint) {
            "凭证 $name 的公钥与私钥不匹配（指纹不一致）"
        }
        meta["fingerprint_sha256"] = fingerprint
    }
    return ParsedCredential(CredentialType.SSH_KEY, meta, publicKey = effectivePublic)
}

// ---------------------------------------------------------------- kubeconfig

private fun parseKubeconfig(name: String, value: String): ParsedCredential {
    require(looksLikeKubeconfig(value)) {
        "凭证 $name 声明为 kubeconfig，但缺少 kind: Config / clusters 结构"
    }
    val text = value.trim()
    val meta = mutableMapOf<String, String>()
    if (text.startsWith("{")) {
        val obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(text)
                as? kotlinx.serialization.json.JsonObject
        }.getOrNull() ?: throw IllegalArgumentException("凭证 $name 的 kubeconfig JSON 解析失败")
        fun names(key: String): List<String> =
            (obj[key] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { item ->
                ((item as? kotlinx.serialization.json.JsonObject)
                    ?.get("name") as? kotlinx.serialization.json.JsonPrimitive)?.content
            }
        val clusters = names("clusters")
        val contexts = names("contexts")
        require(clusters.isNotEmpty() && contexts.isNotEmpty()) {
            "凭证 $name 的 kubeconfig 缺少 clusters/contexts 条目"
        }
        meta["clusters"] = clusters.joinToString(",")
        meta["contexts"] = contexts.joinToString(",")
        (obj["current-context"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            ?.let { meta["current_context"] = it }
        return ParsedCredential(CredentialType.KUBECONFIG, meta)
    }
    // YAML 形态做结构校验与非敏感字段抽取（不引 YAML 库）：
    // 必须有 apiVersion/kind/clusters/contexts/users 四段且 clusters/contexts 有条目。
    for (section in listOf("apiVersion", "kind", "clusters", "contexts", "users")) {
        require(Regex("(?m)^$section:").containsMatchIn(text)) {
            "凭证 $name 的 kubeconfig 缺少 $section 段"
        }
    }
    require(!text.contains('\t')) { "凭证 $name 的 kubeconfig 含制表符，YAML 不接受" }
    fun sectionNames(section: String): List<String> {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("$section:") }
        if (start < 0) return emptyList()
        val names = mutableListOf<String>()
        for (line in lines.drop(start + 1)) {
            if (line.isNotEmpty() && !line[0].isWhitespace() && !line.startsWith("-")) break
            Regex("^\\s*-?\\s*name:\\s*(\\S+)").find(line)?.let { names += it.groupValues[1] }
        }
        return names
    }
    val clusters = sectionNames("clusters")
    val contexts = sectionNames("contexts")
    require(clusters.isNotEmpty()) { "凭证 $name 的 kubeconfig clusters 段没有条目" }
    require(contexts.isNotEmpty()) { "凭证 $name 的 kubeconfig contexts 段没有条目" }
    meta["clusters"] = clusters.joinToString(",")
    meta["contexts"] = contexts.joinToString(",")
    Regex("(?m)^current-context:\\s*(\\S+)").find(text)?.let {
        meta["current_context"] = it.groupValues[1]
    }
    Regex("(?m)^\\s*server:\\s*(\\S+)").find(text)?.let { meta["server"] = it.groupValues[1] }
    Regex("(?m)^\\s*namespace:\\s*(\\S+)").find(text)?.let { meta["namespace"] = it.groupValues[1] }
    return ParsedCredential(CredentialType.KUBECONFIG, meta)
}

// ---------------------------------------------------------------- 云凭证

private fun parseCloudCredentials(name: String, value: String): ParsedCredential {
    val text = value.trim()
    val fields = mutableMapOf<String, String>()
    if (text.startsWith("{")) {
        val obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(text)
                as? kotlinx.serialization.json.JsonObject
        }.getOrNull() ?: throw IllegalArgumentException("凭证 $name 的云凭证 JSON 解析失败")
        obj.forEach { (key, element) ->
            (element as? kotlinx.serialization.json.JsonPrimitive)?.content
                ?.let { fields[key.lowercase()] = it }
        }
    } else {
        text.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("[") || trimmed.startsWith("#")) {
                return@forEach
            }
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                fields[trimmed.substring(0, eq).trim().lowercase()] =
                    trimmed.substring(eq + 1).trim()
            }
        }
    }
    val accessKeyId = listOf("access_key_id", "accesskeyid", "aws_access_key_id", "ak")
        .firstNotNullOfOrNull { fields[it]?.takeIf { v -> v.isNotBlank() } }
    val secret = listOf(
        "secret_access_key", "aws_secret_access_key", "secretaccesskey", "access_key_secret", "secret_key", "sk",
    ).firstNotNullOfOrNull { fields[it]?.takeIf { v -> v.isNotBlank() } }
    require(accessKeyId != null && secret != null) {
        "凭证 $name 声明为 cloud-credentials，但缺少 access key id / secret 成对字段" +
            "（支持 JSON 或 INI 形态）"
    }
    val provider = fields["provider"] ?: when {
        fields.keys.any { it.startsWith("aws_") } -> "aws"
        accessKeyId.startsWith("LTAI") -> "aliyun"
        accessKeyId.startsWith("AKID") -> "tencent"
        else -> "generic"
    }
    val meta = mutableMapOf(
        "provider" to provider,
        "access_key_id" to accessKeyId,
    )
    (fields["region"] ?: fields["region_id"])?.takeIf { it.isNotBlank() }
        ?.let { meta["region"] = it }
    return ParsedCredential(CredentialType.CLOUD_CREDENTIALS, meta)
}

// ---------------------------------------------------------------- 过期提醒

/**
 * 证书类条目的过期提醒文本（纯函数，[nowMs] 可注入供单测）：
 * 已过期或 [CERT_EXPIRY_WARN_DAYS] 天内过期返回提醒，否则 null。
 */
fun certExpiryWarning(info: VaultCredentialInfo, nowMs: Long = System.currentTimeMillis()): String? {
    if (info.type != CredentialType.CERTIFICATE && info.type != CredentialType.CERT_CHAIN) {
        return null
    }
    val notAfter = info.meta["not_after"]?.toLongOrNull() ?: return null
    val remainingMs = notAfter - nowMs
    val subject = info.meta["subject"]?.let { "（$it）" } ?: ""
    return when {
        remainingMs < 0 ->
            "⚠️ 凭证 ${info.name} 的证书$subject 已于 ${Instant.ofEpochMilli(notAfter)} 过期，请尽快更换。"
        remainingMs <= CERT_EXPIRY_WARN_DAYS * 24 * 3600 * 1000 ->
            "⚠️ 凭证 ${info.name} 的证书$subject 将于 ${Instant.ofEpochMilli(notAfter)} 过期" +
                "（剩 ${remainingMs / (24 * 3600 * 1000)} 天），请提前更换。"
        else -> null
    }
}

/** 对一批条目发过期提醒（同条目同到期时间只提醒一次）。 */
fun warnCertExpiry(infos: List<VaultCredentialInfo>, nowMs: Long = System.currentTimeMillis()) {
    infos.forEach { info ->
        certExpiryWarning(info, nowMs)?.let { warning ->
            UserWarnings.postOnce(
                "vault-cert-expiry-${info.name}-${info.meta["not_after"]}",
                warning,
            )
        }
    }
}

// ---------------------------------------------------------------- 最小 DER 读取

internal class DerNode(val tag: Int, val content: ByteArray, val encoded: ByteArray)

internal fun derRead(bytes: ByteArray, offset: Int): DerNode {
    require(offset + 2 <= bytes.size) { "truncated DER" }
    val tag = bytes[offset].toInt() and 0xff
    var pos = offset + 1
    val firstLength = bytes[pos].toInt() and 0xff
    pos++
    val length = if (firstLength < 0x80) {
        firstLength
    } else {
        val count = firstLength and 0x7f
        require(count in 1..4 && pos + count <= bytes.size) { "bad DER length" }
        var value = 0
        repeat(count) { value = (value shl 8) or (bytes[pos++].toInt() and 0xff) }
        value
    }
    require(pos + length <= bytes.size) { "truncated DER content" }
    return DerNode(tag, bytes.copyOfRange(pos, pos + length), bytes.copyOfRange(offset, pos + length))
}

internal fun derChildren(node: DerNode): List<DerNode> {
    val children = mutableListOf<DerNode>()
    var pos = 0
    while (pos < node.content.size) {
        val child = derRead(node.content, pos)
        children += child
        pos += child.encoded.size
    }
    return children
}

private fun derSequenceIntegers(der: ByteArray): List<java.math.BigInteger> {
    val seq = derRead(der, 0)
    require(seq.tag == 0x30) { "not a DER sequence" }
    return derChildren(seq).filter { it.tag == 0x02 }
        .map { java.math.BigInteger(it.content) }
}
