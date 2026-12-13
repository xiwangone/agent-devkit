package ssh

import yao.CorruptFileBackup

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64

/** 主机密钥核对结果。 */
enum class HostKeyCheck {
    /** 与已记录的密钥一致。 */
    MATCH,

    /** 该 host:port 从未记录过（首次连接）。 */
    NEW,

    /** 已有记录但密钥（或类型）不同。 */
    CHANGED,

    /**
     * known_hosts 损坏或不可读，无法确认该 host:port 是否曾被信任。
     * 调用方可以继续连接，但必须显式警告用户，不能按首次信任静默放行。
     */
    UNAVAILABLE,
}

/** 一条已信任的主机密钥记录。 */
data class HostKeyEntry(
    val host: String,
    val port: Int,
    val type: String,
    /** 密钥 blob 的 Base64（与 known_hosts 第二段同形态）。 */
    val keyBase64: String,
    /** SHA256 指纹，格式 "SHA256:<base64 无填充>"。 */
    val fingerprint: String,
)

/**
 * TOFU（首次信任）主机密钥存储，known_hosts 风格文本文件，每行一条：
 * `[host]:port <type> <base64-key> <fingerprint>`。host 统一加方括号，
 * IPv6 地址里的冒号不会与端口分隔符混淆。
 *
 * 语义：首次见到（[HostKeyCheck.NEW]）由调用方决定是否 [record] 信任；
 * 密钥变化（[HostKeyCheck.CHANGED]）默认应拒绝连接，仅当主机开启
 * allowHostKeyRotation 时才 [record] 更新记录。文件损坏或不可读时原件
 * 备份为 `.corrupt-<时间戳>` 并显式提示；能解析的记录仍可核对，
 * 未命中的 host:port 返回 [HostKeyCheck.UNAVAILABLE] 而不是 NEW，
 * 避免把读不到记录误报成首次信任。线程安全，写入原子替换。
 */
class HostKeyStore(private val file: File) {

    private val lock = Any()

    /**
     * 最近一次读取发现 known_hosts 损坏/不可读时的警告文本；文件正常
     * 或不存在时为 null。连接层据此把警告带进连接结果。
     */
    @Volatile
    var unavailableReason: String? = null
        private set

    /** 核对一把密钥，不写文件。 */
    fun check(host: String, port: Int, type: String, keyBytes: ByteArray): HostKeyCheck =
        synchronized(lock) {
            val entry = loadLocked().firstOrNull { it.host == host && it.port == port }
                ?: return if (unavailableReason != null) {
                    HostKeyCheck.UNAVAILABLE
                } else {
                    HostKeyCheck.NEW
                }
            val same = entry.type == type &&
                entry.keyBase64 == Base64.getEncoder().encodeToString(keyBytes)
            if (same) HostKeyCheck.MATCH else HostKeyCheck.CHANGED
        }

    /** 取已有记录（无则 null）。 */
    fun lookup(host: String, port: Int): HostKeyEntry? = synchronized(lock) {
        loadLocked().firstOrNull { it.host == host && it.port == port }
    }

    /**
     * 记录（首次信任）或更新（密钥轮换）一条记录，返回落盘后的条目。
     * 同 host:port 的旧记录被替换，不留多行。
     */
    fun record(host: String, port: Int, type: String, keyBytes: ByteArray): HostKeyEntry =
        synchronized(lock) {
            val entry = HostKeyEntry(
                host = host,
                port = port,
                type = type,
                keyBase64 = Base64.getEncoder().encodeToString(keyBytes),
                fingerprint = fingerprint(keyBytes),
            )
            val entries = loadLocked()
                .filterNot { it.host == host && it.port == port }
                .toMutableList()
            entries.add(entry)
            if (!CorruptFileBackup.tryGuardOverwrite(file.toPath(), LABEL)) {
                // 损坏原件还没备份成功：不覆盖原件、不阻断连接，
                // 本次信任不落盘，警告已由备份机制投递。
                unavailableReason = (unavailableReason ?: "") +
                    " 本次主机密钥未能写入 known_hosts（损坏原件未备份成功），下次连接仍会警告。"
                return entry
            }
            writeLocked(entries.sortedWith(compareBy({ it.host }, { it.port })))
            entry
        }

    /** 删除一条记录；返回是否真的删掉。 */
    fun remove(host: String, port: Int): Boolean = synchronized(lock) {
        val entries = loadLocked()
        val kept = entries.filterNot { it.host == host && it.port == port }
        if (kept.size == entries.size) return false
        if (!CorruptFileBackup.tryGuardOverwrite(file.toPath(), LABEL)) return false
        writeLocked(kept)
        true
    }

    fun list(): List<HostKeyEntry> = synchronized(lock) { loadLocked() }

    private fun loadLocked(): List<HostKeyEntry> {
        if (!file.exists()) {
            unavailableReason = null
            return emptyList()
        }
        if (!file.isFile) {
            unavailableReason = CorruptFileBackup.backupAndWarn(
                file, LABEL,
                detail = "路径存在但不是普通文件",
                fallback = "本次连接无法核对已记录的主机密钥",
            ).message
            return emptyList()
        }
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrElse { error ->
            unavailableReason = CorruptFileBackup.backupAndWarn(
                file, LABEL, cause = error,
                fallback = "本次连接无法核对已记录的主机密钥",
            ).message
            return emptyList()
        }
        val entries = mutableListOf<HostKeyEntry>()
        var corruptLines = 0
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val entry = parseLine(line)
            if (entry == null) corruptLines++ else entries.add(entry)
        }
        unavailableReason = if (corruptLines > 0) {
            CorruptFileBackup.backupAndWarn(
                file, LABEL,
                detail = "$corruptLines 行无法解析",
                fallback = "可解析的记录仍可核对，未命中的主机将按记录不可用警告",
            ).message
        } else {
            null
        }
        return entries
    }

    private fun parseLine(line: String): HostKeyEntry? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return null
        val parts = trimmed.split(Regex("\\s+"))
        if (parts.size < 3) return null
        val (host, port) = parseHostPort(parts[0]) ?: return null
        val type = parts[1]
        val keyBase64 = parts[2]
        // 类型与密钥形态校验：任意文本行不能被误认成一条信任记录。
        if (!KEY_TYPE_PATTERN.matches(type)) return null
        val keyBytes = runCatching { Base64.getDecoder().decode(keyBase64) }
            .getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        // 指纹列缺失时按 key 现算，兼容手工写的三列行；给了就必须是 SHA256 形态。
        val fingerprintColumn = parts.getOrNull(3)
        if (fingerprintColumn != null && !fingerprintColumn.startsWith("SHA256:")) return null
        val fingerprint = fingerprintColumn ?: fingerprint(keyBytes)
        return HostKeyEntry(host, port, type, keyBase64, fingerprint)
    }

    /** 解析 "[host]:port" 或 "host:port"；无端口时按 22。 */
    private fun parseHostPort(token: String): Pair<String, Int>? {
        if (token.startsWith("[")) {
            val close = token.indexOf(']')
            if (close <= 1) return null
            val host = token.substring(1, close)
            val rest = token.substring(close + 1)
            val port = if (rest.isEmpty()) 22
            else rest.removePrefix(":").toIntOrNull() ?: return null
            return host to port
        }
        val colon = token.lastIndexOf(':')
        if (colon <= 0) return token to 22
        val port = token.substring(colon + 1).toIntOrNull() ?: return token to 22
        return token.substring(0, colon) to port
    }

    private fun writeLocked(entries: List<HostKeyEntry>) {
        val parent = file.absoluteFile.parentFile
        if (parent != null) Files.createDirectories(parent.toPath())
        val tmp = File(parent, ".${file.name}.tmp")
        val text = entries.joinToString("\n") { entry ->
            "[${entry.host}]:${entry.port} ${entry.type} ${entry.keyBase64} ${entry.fingerprint}"
        }
        tmp.writeText(if (text.isEmpty()) "" else text + "\n", Charsets.UTF_8)
        try {
            Files.move(
                tmp.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val LABEL = "known_hosts 主机密钥记录"

        // SSH 主机密钥类型形态（ssh-/ecdsa-/sk-/rsa-sha2- 前缀，含证书变体）。
        private val KEY_TYPE_PATTERN =
            Regex("^(ssh|ecdsa|sk)-[A-Za-z0-9@._-]+$|^rsa-sha2-(256|512)$")

        /**
         * OpenSSH 风格 SHA256 指纹："SHA256:" + Base64(SHA-256(keyBytes)) 去尾部填充。
         * 纯函数，可单测。
         */
        fun fingerprint(keyBytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(keyBytes)
            return "SHA256:" + Base64.getEncoder().encodeToString(digest).trimEnd('=')
        }
    }
}
