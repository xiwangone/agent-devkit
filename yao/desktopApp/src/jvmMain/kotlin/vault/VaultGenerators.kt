package vault

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.io.ByteArrayInputStream

/**
 * 凭证生成器：SSH 密钥对、自签证书、CSR、本地小 CA 签发、随机密码/API key。
 *
 * 取舍（零新增第三方依赖）：
 * - JDK 公开 API 能生成密钥对、签名、解析证书，但没有公开 API 生成
 *   X.509 证书 / CSR / CA 签发；`sun.security.x509` 是内部 API，
 *   jlink 裁剪与模块封装下不可靠，故不用。
 * - BouncyCastle 是 MIT 许可证、本可引入，但为这一处功能引入整包
 *   加密库不划算；这里手写最小 ASN.1/DER 编码（只覆盖本文件用到的
 *   结构），签名与解析仍走 JDK 公开 API，生成物由 JDK CertificateFactory
 *   与外部工具（openssl）可验。
 * - 生成的私钥只进凭证库密文，调用方只拿指纹/公钥/证书/CSR 等公开材料。
 */

private val secureRandom = SecureRandom()

// ---------------------------------------------------------------- SSH 密钥对

data class GeneratedSshKey(
    /** OpenSSH 私钥 PEM（只进凭证库，不回显）。 */
    val privateKeyPem: String,
    /** authorized_keys 一行。 */
    val publicKeyLine: String,
    val fingerprint: String,
    val algorithm: String,
    val bits: Int,
)

private fun sshString(bytes: ByteArray): ByteArray =
    byteArrayOf(
        (bytes.size ushr 24).toByte(), (bytes.size ushr 16).toByte(),
        (bytes.size ushr 8).toByte(), bytes.size.toByte(),
    ) + bytes

private fun sshString(text: String): ByteArray = sshString(text.toByteArray(Charsets.UTF_8))

private fun sshMpint(value: BigInteger): ByteArray = sshString(value.toByteArray())

private fun sshUint32(value: Long): ByteArray = byteArrayOf(
    (value ushr 24).toByte(), (value ushr 16).toByte(),
    (value ushr 8).toByte(), value.toByte(),
)

/**
 * 生成 SSH 密钥对（OpenSSH 私钥格式，JSch 可直接加载）。
 * [algorithm] 为 ed25519（默认）或 rsa（[rsaBits] 2048/3072/4096）。
 */
fun generateSshKey(
    algorithm: String = "ed25519",
    rsaBits: Int = 2048,
    comment: String = "",
): GeneratedSshKey {
    val (keyType, publicBlob, privateSection, bits) = when (algorithm.lowercase()) {
        "ed25519" -> {
            val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            // SPKI / PKCS#8 末尾 32 字节即原始公钥 / 私钥种子。
            val rawPublic = pair.public.encoded.takeLast(32).toByteArray()
            val rawPrivate = pair.private.encoded.takeLast(32).toByteArray()
            require(rawPublic.size == 32 && rawPrivate.size == 32) { "ed25519 密钥材料异常" }
            val blob = sshString("ssh-ed25519") + sshString(rawPublic)
            val section = sshString("ssh-ed25519") + sshString(rawPublic) +
                sshString(rawPrivate + rawPublic) + sshString(comment)
            listOf<Any>("ssh-ed25519", blob, section, 256)
        }
        "rsa" -> {
            require(rsaBits in setOf(2048, 3072, 4096)) { "rsaBits 须为 2048/3072/4096" }
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(rsaBits, secureRandom)
            val pair = generator.generateKeyPair()
            val pub = pair.public as RSAPublicKey
            val priv = pair.private as RSAPrivateCrtKey
            val blob = sshString("ssh-rsa") + sshMpint(pub.publicExponent) + sshMpint(pub.modulus)
            val section = sshString("ssh-rsa") + sshMpint(priv.modulus) +
                sshMpint(pub.publicExponent) + sshMpint(priv.privateExponent) +
                sshMpint(priv.crtCoefficient) + sshMpint(priv.primeP) + sshMpint(priv.primeQ) +
                sshString(comment)
            listOf<Any>("ssh-rsa", blob, section, rsaBits)
        }
        else -> throw IllegalArgumentException("algorithm 须为 ed25519 或 rsa，收到：$algorithm")
    }
    val check = secureRandom.nextInt().toLong() and 0xffffffffL
    var section = sshUint32(check) + sshUint32(check) + (privateSection as ByteArray)
    var pad = 1
    while (section.size % 8 != 0) {
        section += pad.toByte()
        pad++
    }
    val body = "openssh-key-v1\u0000".toByteArray(Charsets.UTF_8) +
        sshString("none") + sshString("none") + sshString(ByteArray(0)) +
        sshUint32(1) + sshString(publicBlob as ByteArray) + sshString(section)
    val publicLine = "$keyType ${Base64.getEncoder().encodeToString(publicBlob as ByteArray)}" +
        if (comment.isNotBlank()) " $comment" else ""
    return GeneratedSshKey(
        privateKeyPem = pemEncode("OPENSSH PRIVATE KEY", body),
        publicKeyLine = publicLine,
        fingerprint = sshFingerprint(publicBlob as ByteArray),
        algorithm = keyType as String,
        bits = bits as Int,
    )
}

// ---------------------------------------------------------------- 随机密码 / API key

/**
 * 随机密码：[length] 8..256，[charset] 为 alnum / symbols / hex / base64url。
 * alnum 与 symbols 保证至少含一个小写、一个大写、一个数字（symbols 再加一个符号）。
 */
fun generatePassword(length: Int = 24, charset: String = "symbols"): String {
    require(length in 8..256) { "length 须在 8..256" }
    val lower = "abcdefghjkmnpqrstuvwxyz"
    val upper = "ABCDEFGHJKMNPQRSTUVWXYZ"
    val digits = "23456789"
    val symbols = "!@#$%^&*()-_=+[]{}"
    val classes = when (charset.lowercase()) {
        "alnum" -> listOf(lower, upper, digits)
        "symbols" -> listOf(lower, upper, digits, symbols)
        "hex" -> listOf("0123456789abcdef")
        "base64url" -> listOf(
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_",
        )
        else -> throw IllegalArgumentException(
            "charset 须为 alnum/symbols/hex/base64url，收到：$charset",
        )
    }
    val all = classes.joinToString("")
    val chars = CharArray(length)
    classes.forEachIndexed { index, cls ->
        if (index < length) chars[index] = cls[secureRandom.nextInt(cls.length)]
    }
    for (i in classes.size until length) {
        chars[i] = all[secureRandom.nextInt(all.length)]
    }
    // Fisher-Yates 打乱，保证类别字符位置不固定。
    for (i in chars.indices.reversed()) {
        val j = secureRandom.nextInt(i + 1)
        val tmp = chars[i]; chars[i] = chars[j]; chars[j] = tmp
    }
    return String(chars)
}

/** 随机 API key：可选前缀 + base64url 随机串（总长约 [length]，不含前缀）。 */
fun generateApiKey(length: Int = 40, prefix: String = ""): String {
    require(length in 16..256) { "length 须在 16..256" }
    require(prefix.matches(Regex("[A-Za-z0-9_-]*"))) { "prefix 只允许字母数字与 -_" }
    val bytes = ByteArray((length * 3 + 3) / 4).also { secureRandom.nextBytes(it) }
    val body = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).take(length)
    return prefix + body
}

// ---------------------------------------------------------------- DER 编码

private fun derLength(length: Int): ByteArray = when {
    length < 0x80 -> byteArrayOf(length.toByte())
    length < 0x100 -> byteArrayOf(0x81.toByte(), length.toByte())
    length < 0x10000 -> byteArrayOf(0x82.toByte(), (length ushr 8).toByte(), length.toByte())
    else -> byteArrayOf(
        0x83.toByte(), (length ushr 16).toByte(),
        (length ushr 8).toByte(), length.toByte(),
    )
}

private fun derTlv(tag: Int, content: ByteArray): ByteArray =
    byteArrayOf(tag.toByte()) + derLength(content.size) + content

private fun derSequence(vararg parts: ByteArray): ByteArray =
    derTlv(0x30, parts.fold(ByteArray(0)) { acc, part -> acc + part })

private fun derSet(vararg parts: ByteArray): ByteArray =
    derTlv(0x31, parts.fold(ByteArray(0)) { acc, part -> acc + part })

private fun derInteger(value: BigInteger): ByteArray = derTlv(0x02, value.toByteArray())

private fun derOid(oid: String): ByteArray {
    val arcs = oid.split(".").map { it.toLong() }
    val out = ByteArrayOutputStream()
    out.write((arcs[0] * 40 + arcs[1]).toInt())
    for (arc in arcs.drop(2)) {
        val stack = mutableListOf<Int>()
        var value = arc
        stack += (value and 0x7f).toInt()
        value = value ushr 7
        while (value > 0) {
            stack += ((value and 0x7f) or 0x80).toInt()
            value = value ushr 7
        }
        stack.reversed().forEach { out.write(it) }
    }
    return derTlv(0x06, out.toByteArray())
}

private fun derUtf8(text: String): ByteArray = derTlv(0x0c, text.toByteArray(Charsets.UTF_8))

private fun derPrintable(text: String): ByteArray =
    derTlv(0x13, text.toByteArray(Charsets.US_ASCII))

private fun derIa5(text: String): ByteArray = derTlv(0x16, text.toByteArray(Charsets.US_ASCII))

private fun derBoolean(value: Boolean): ByteArray =
    derTlv(0x01, byteArrayOf(if (value) 0xff.toByte() else 0))

private fun derBitString(bytes: ByteArray): ByteArray =
    derTlv(0x03, byteArrayOf(0) + bytes)

private fun derOctetString(bytes: ByteArray): ByteArray = derTlv(0x04, bytes)

private fun derExplicit(tagNumber: Int, content: ByteArray): ByteArray =
    derTlv(0xa0 + tagNumber, content)

private fun derTime(instant: Instant): ByteArray {
    val zoned = instant.atZone(ZoneOffset.UTC)
    return if (zoned.year in 1950..2049) {
        val text = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").format(zoned)
        derTlv(0x17, text.toByteArray(Charsets.US_ASCII))
    } else {
        val text = DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'").format(zoned)
        derTlv(0x18, text.toByteArray(Charsets.US_ASCII))
    }
}

/** sha256WithRSAEncryption 算法标识。 */
private fun derSha256WithRsa(): ByteArray =
    derSequence(derOid("1.2.840.113549.1.1.11"), derTlv(0x05, ByteArray(0)))

private val DN_OIDS = mapOf(
    "CN" to "2.5.4.3", "O" to "2.5.4.10", "OU" to "2.5.4.11",
    "C" to "2.5.4.6", "ST" to "2.5.4.8", "L" to "2.5.4.7",
    "EMAILADDRESS" to "1.2.840.113549.1.9.1",
)

/**
 * DN 编码：接受 `CN=example.com,O=Acme,C=CN` 形态；无 `=` 时整串当 CN。
 * C 用 PrintableString 且须为两位国家码，其余 UTF8String。
 */
internal fun derName(dn: String): ByteArray {
    val trimmed = dn.trim()
    require(trimmed.isNotEmpty()) { "subject 不能为空" }
    val pairs = if ("=" in trimmed) {
        trimmed.split(",").map { part ->
            val eq = part.indexOf('=')
            require(eq > 0) { "subject 段不合法：$part（应为 KEY=value）" }
            part.substring(0, eq).trim().uppercase() to part.substring(eq + 1).trim()
        }
    } else {
        listOf("CN" to trimmed)
    }
    val rdns = pairs.map { (key, value) ->
        val oid = DN_OIDS[key]
            ?: throw IllegalArgumentException("subject 不支持的字段：$key（支持 ${DN_OIDS.keys}）")
        require(value.isNotEmpty()) { "subject 字段 $key 的值不能为空" }
        val encodedValue = if (key == "C") {
            require(value.matches(Regex("[A-Za-z]{2}"))) { "C 须为两位国家码" }
            derPrintable(value.uppercase())
        } else {
            derUtf8(value)
        }
        derSet(derSequence(derOid(oid), encodedValue))
    }
    return derSequence(*rdns.toTypedArray())
}

private fun derSanExtension(sans: List<String>): ByteArray {
    val names = sans.map { san ->
        val value = san.trim()
        require(value.isNotEmpty()) { "SAN 不能为空" }
        val ip = parseIpLiteral(value.removePrefix("IP:"))
        if (value.startsWith("IP:") || ip != null) {
            require(ip != null) { "SAN IP 不合法：$san" }
            derTlv(0x87, ip)
        } else {
            require(value.matches(Regex("[A-Za-z0-9.*-]+"))) { "SAN 域名不合法：$san" }
            derTlv(0x82, value.toByteArray(Charsets.US_ASCII))
        }
    }
    return derSequence(
        derOid("2.5.29.17"),
        derOctetString(derSequence(*names.toTypedArray())),
    )
}

private fun parseIpLiteral(text: String): ByteArray? {
    val v4 = text.split(".")
    if (v4.size == 4 && v4.all { it.toIntOrNull() in 0..255 }) {
        return ByteArray(4) { v4[it].toInt().toByte() }
    }
    if (":" in text) {
        return runCatching {
            java.net.InetAddress.getByName(text).address.takeIf { it.size == 16 }
        }.getOrNull()
    }
    return null
}

private fun derExtension(oid: String, critical: Boolean, valueDer: ByteArray): ByteArray =
    if (critical) {
        derSequence(derOid(oid), derBoolean(true), derOctetString(valueDer))
    } else {
        derSequence(derOid(oid), derOctetString(valueDer))
    }

private fun keyIdentifier(publicKey: PublicKey): ByteArray =
    MessageDigest.getInstance("SHA-1").digest(publicKey.encoded)

// ---------------------------------------------------------------- 证书 / CSR

data class GeneratedCertificate(
    /** 证书 PEM（公开材料，可回显）。 */
    val certificatePem: String,
    /** 私钥 PKCS#8 PEM（只进凭证库，不回显）。 */
    val privateKeyPem: String,
    val fingerprintSha256: String,
    val subject: String,
    val issuer: String,
    val notAfterMs: Long,
    val isCa: Boolean,
)

private fun rsaKeyPair(bits: Int): KeyPair {
    require(bits in setOf(2048, 3072, 4096)) { "rsaBits 须为 2048/3072/4096" }
    val generator = KeyPairGenerator.getInstance("RSA")
    generator.initialize(bits, secureRandom)
    return generator.generateKeyPair()
}

private fun signSha256Rsa(data: ByteArray, privateKey: PrivateKey): ByteArray {
    val signer = Signature.getInstance("SHA256withRSA")
    signer.initSign(privateKey)
    signer.update(data)
    return signer.sign()
}

private fun buildCertificate(
    subjectDn: String,
    subjectPublic: PublicKey,
    issuerDnDer: ByteArray,
    issuerNameForDisplay: String,
    issuerPrivate: PrivateKey,
    issuerPublic: PublicKey,
    sans: List<String>,
    days: Int,
    isCa: Boolean,
): GeneratedCertificate {
    require(days in 1..3650) { "days 须在 1..3650" }
    val now = Instant.now().minusSeconds(3600) // 回拨一小时容忍时钟偏差
    val notAfter = now.plusSeconds(days * 24L * 3600)
    val serialBytes = ByteArray(16).also { secureRandom.nextBytes(it) }
    serialBytes[0] = (serialBytes[0].toInt() and 0x7f).toByte()
    val serial = BigInteger(1, serialBytes).max(BigInteger.ONE)

    val extensions = mutableListOf<ByteArray>()
    // basicConstraints
    extensions += derExtension(
        "2.5.29.19", critical = true,
        if (isCa) derSequence(derBoolean(true)) else derSequence(),
    )
    // keyUsage：CA = keyCertSign+cRLSign；叶子 = digitalSignature+keyEncipherment
    val usageBits = if (isCa) {
        byteArrayOf(0x06) // 位 5,6
    } else {
        byteArrayOf(0xa0.toByte()) // 位 0,2
    }
    val usageUnused = if (isCa) 1 else 5
    extensions += derExtension(
        "2.5.29.15", critical = true,
        derTlv(0x03, byteArrayOf(usageUnused.toByte()) + usageBits),
    )
    if (!isCa) {
        // extKeyUsage: serverAuth + clientAuth
        extensions += derExtension(
            "2.5.29.37", critical = false,
            derSequence(derOid("1.3.6.1.5.5.7.3.1"), derOid("1.3.6.1.5.5.7.3.2")),
        )
    }
    if (sans.isNotEmpty()) extensions += derSanExtension(sans)
    extensions += derExtension(
        "2.5.29.14", critical = false,
        derOctetString(keyIdentifier(subjectPublic)),
    )
    extensions += derExtension(
        "2.5.29.35", critical = false,
        derSequence(derTlv(0x80, keyIdentifier(issuerPublic))),
    )

    val tbs = derSequence(
        derExplicit(0, derInteger(BigInteger.valueOf(2))),
        derInteger(serial),
        derSha256WithRsa(),
        issuerDnDer,
        derSequence(derTime(now), derTime(notAfter)),
        derName(subjectDn),
        subjectPublic.encoded, // SubjectPublicKeyInfo 本身就是 DER
        derExplicit(3, derSequence(*extensions.toTypedArray())),
    )
    val signature = signSha256Rsa(tbs, issuerPrivate)
    val certDer = derSequence(tbs, derSha256WithRsa(), derBitString(signature))
    // 生成后立即用 JDK 解析自检，坏证书不交付。
    val parsed = CertificateFactory.getInstance("X.509")
        .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    return GeneratedCertificate(
        certificatePem = pemEncode("CERTIFICATE", certDer),
        privateKeyPem = "", // 由调用方填入对应私钥
        fingerprintSha256 = sha256Hex(certDer),
        subject = parsed.subjectX500Principal.name,
        issuer = issuerNameForDisplay,
        notAfterMs = parsed.notAfter.time,
        isCa = isCa,
    )
}

/**
 * 自签证书（[isCa]=true 时为本地小 CA 根证书）。
 * 证书 RSA 密钥，[sans] 为域名/IP 列表，[days] 有效期天数。
 */
fun generateSelfSignedCertificate(
    subjectDn: String,
    sans: List<String> = emptyList(),
    days: Int = 397,
    isCa: Boolean = false,
    rsaBits: Int = 2048,
): GeneratedCertificate {
    val pair = rsaKeyPair(rsaBits)
    val cert = buildCertificate(
        subjectDn = subjectDn,
        subjectPublic = pair.public,
        issuerDnDer = derName(subjectDn),
        issuerNameForDisplay = subjectDn,
        issuerPrivate = pair.private,
        issuerPublic = pair.public,
        sans = sans,
        days = days,
        isCa = isCa,
    )
    return cert.copy(privateKeyPem = pemEncode("PRIVATE KEY", pair.private.encoded))
}

data class GeneratedCsr(
    /** CSR PEM（公开材料，可回显给签发方）。 */
    val csrPem: String,
    /** 私钥 PKCS#8 PEM（只进凭证库，不回显）。 */
    val privateKeyPem: String,
    val subject: String,
)

/** 生成 CSR（PKCS#10，含 SAN 扩展请求）与配套私钥。 */
fun generateCsr(
    subjectDn: String,
    sans: List<String> = emptyList(),
    rsaBits: Int = 2048,
): GeneratedCsr {
    val pair = rsaKeyPair(rsaBits)
    val attributes = if (sans.isEmpty()) {
        derTlv(0xa0, ByteArray(0))
    } else {
        derTlv(
            0xa0,
            derSequence(
                derOid("1.2.840.113549.1.9.14"),
                derSet(derSequence(derSanExtension(sans))),
            ),
        )
    }
    val info = derSequence(
        derInteger(BigInteger.ZERO),
        derName(subjectDn),
        pair.public.encoded,
        attributes,
    )
    val signature = signSha256Rsa(info, pair.private)
    val csrDer = derSequence(info, derSha256WithRsa(), derBitString(signature))
    return GeneratedCsr(
        csrPem = pemEncode("CERTIFICATE REQUEST", csrDer),
        privateKeyPem = pemEncode("PRIVATE KEY", pair.private.encoded),
        subject = subjectDn,
    )
}

/**
 * 本地小 CA 签发叶子证书。[caBundle] 为凭证库里 CA 条目的值
 * （证书 PEM + 私钥 PEM 拼接）；CA 须为 CA 证书且未过期，否则显式报错。
 */
fun issueCertificateFromCa(
    caBundle: String,
    subjectDn: String,
    sans: List<String> = emptyList(),
    days: Int = 397,
    rsaBits: Int = 2048,
): GeneratedCertificate {
    val blocks = pemBlocks(caBundle)
    val certBlock = blocks.firstOrNull { it.label == "CERTIFICATE" }
        ?: throw IllegalArgumentException("CA 条目里没有证书，无法签发")
    val keyBlock = blocks.firstOrNull { it.label == "PRIVATE KEY" }
        ?: throw IllegalArgumentException("CA 条目里没有私钥（PKCS#8），无法签发")
    val caCert = runCatching {
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certBlock.der)) as X509Certificate
    }.getOrElse { throw IllegalArgumentException("CA 证书解析失败：${it.message}") }
    require(caCert.basicConstraints >= 0) {
        "该条目的证书不是 CA 证书（basicConstraints CA:FALSE），不能签发"
    }
    require(caCert.notAfter.time > System.currentTimeMillis()) {
        "CA 证书已过期（${Instant.ofEpochMilli(caCert.notAfter.time)}），不能签发"
    }
    val caPrivate = runCatching {
        java.security.KeyFactory.getInstance("RSA")
            .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(keyBlock.der))
    }.getOrElse { throw IllegalArgumentException("CA 私钥解析失败：${it.message}") }

    val pair = rsaKeyPair(rsaBits)
    val cert = buildCertificate(
        subjectDn = subjectDn,
        subjectPublic = pair.public,
        issuerDnDer = caCert.subjectX500Principal.encoded,
        issuerNameForDisplay = caCert.subjectX500Principal.name,
        issuerPrivate = caPrivate,
        issuerPublic = caCert.publicKey,
        sans = sans,
        days = days,
        isCa = false,
    )
    return cert.copy(privateKeyPem = pemEncode("PRIVATE KEY", pair.private.encoded))
}
