package ssh

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * 外部凭证解析回调：按引用名取凭证值（私钥文本或环境注入值）。
 * 返回 null 表示取不到，调用方必须报错，不静默降级。
 */
fun interface CredentialResolver {
    fun resolve(ref: String, host: SshHost): String?
}

/** SSH 层统一异常；消息里不带任何密钥材料。 */
open class SshException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/** 主机密钥已变化且该主机未开启轮换，连接被拒绝。 */
class HostKeyChangedException(host: String, port: Int, fingerprint: String) :
    SshException(
        "Host key for $host:$port has changed (now $fingerprint); " +
            "connection refused. Enable allowHostKeyRotation on this host " +
            "only if the change is expected."
    )

/** 命令执行超时。 */
class SshTimeoutException(message: String) : SshException(message)

/** 一次连接的结果标注：新信任 / 轮换 / 证书跳过都显式带回，不静默。 */
data class SshConnectInfo(
    val connectedHost: String,
    val connectedPort: Int,
    /** 实际连上的已保存主机名（走了备用主机时与请求名不同）。 */
    val connectedViaName: String,
    val hostKeyFingerprint: String?,
    /** 本次连接首次信任了该主机密钥。 */
    val newlyTrustedHostKey: Boolean = false,
    /** 本次连接因开启轮换而更新了已记录的主机密钥。 */
    val rotatedHostKey: Boolean = false,
    /** 主机配了证书但本次未使用证书认证（仅私钥/密码）。 */
    val certificateSkipped: Boolean = false,
    /** 证书引用解析不到（证书本就跳过使用，仅标注）。 */
    val certificateRefUnresolved: Boolean = false,
    /** 会话来自缓存复用。 */
    val fromCache: Boolean = false,
    /** known_hosts 损坏/不可读，本次未能核对已记录的主机密钥。 */
    val hostKeyStoreUnavailable: Boolean = false,
    /** 本次连接的可见警告（如 known_hosts 不可用）；为空表示无警告。 */
    val warnings: List<String> = emptyList(),
)

data class SshExecResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val stdoutTotalBytes: Long,
    val stderrTotalBytes: Long,
    val stdoutTruncated: Boolean,
    val stderrTruncated: Boolean,
    val connectInfo: SshConnectInfo,
    /** stdout 读取中断/未完成的原因；非空表示输出可能不完整，不是正常 EOF。 */
    val stdoutReadError: String? = null,
)

/**
 * JSch 连接层：密码 / 私钥（可带 passphrase）认证、单层跳板、
 * TOFU 主机密钥核对、sshOptions 透传、备用地址与备用主机按序尝试、
 * 按主机 id 的会话缓存（失效重连，Mutex 保护）。
 *
 * 主机密钥口径：首次见到记录并放行，结果标注 newlyTrustedHostKey；
 * 密钥变化且未开启 allowHostKeyRotation 时拒绝连接；开启时更新记录
 * 并标注 rotatedHostKey。证书认证暂不启用，配了证书时结果标注
 * certificateSkipped，不假装用了。
 */
class SshConnector(
    private val hostKeyStore: HostKeyStore,
    private val credentialResolver: CredentialResolver? = null,
    /** 按名查已保存主机（跳板与备用主机用）；查不到返回 null。 */
    private val hostLookup: (String) -> SshHost? = { null },
    private val connectTimeoutMs: Int = 15_000,
) {
    private class CachedSession(
        val session: Session,
        val jumpSession: Session?,
        val forwardedPort: Int,
        val configKey: String,
        val info: SshConnectInfo,
    )

    private val mutex = Mutex()
    private val cache = mutableMapOf<String, CachedSession>()

    fun resolveCredential(ref: String, host: SshHost): String? =
        credentialResolver?.resolve(ref, host)

    val hasCredentialResolver: Boolean get() = credentialResolver != null

    /** 连接（或复用缓存会话），返回会话与本次连接标注。 */
    suspend fun connect(host: SshHost): Pair<Session, SshConnectInfo> =
        withContext(Dispatchers.IO) {
            mutex.withLock { connectLocked(host, depth = 0) }
        }

    /** 断开并清掉某台主机的缓存会话（主机被删除/改配置后调用）。 */
    suspend fun invalidate(hostId: String) {
        mutex.withLock {
            cache.remove(hostId)?.let { disconnectCached(it) }
        }
    }

    suspend fun closeAll() {
        mutex.withLock {
            cache.values.forEach { disconnectCached(it) }
            cache.clear()
        }
    }

    private fun disconnectCached(cached: CachedSession) {
        // 清理类降级：断开失败不影响后续重连，不提示（连接失败另行报错）。
        runCatching { cached.session.disconnect() }
        if (cached.forwardedPort > 0) {
            runCatching { cached.jumpSession?.delPortForwardingL(cached.forwardedPort) }
        }
    }

    /** 调用方须已持有 mutex；跳板递归走这里，避免重复加锁死锁。 */
    private fun connectLocked(host: SshHost, depth: Int): Pair<Session, SshConnectInfo> {
        val configKey = configKey(host)
        cache[host.id]?.let { cached ->
            if (cached.configKey == configKey && cached.session.isConnected) {
                return cached.session to cached.info.copy(
                    newlyTrustedHostKey = false,
                    rotatedHostKey = false,
                    fromCache = true,
                )
            }
            disconnectCached(cached)
            cache.remove(host.id)
        }

        if (!host.proxyCommand.isNullOrBlank()) {
            throw SshException(
                "Host '${host.name}' sets proxyCommand, which is not supported " +
                    "by this connector yet; refusing to connect without it."
            )
        }

        val credentials = resolveCredentials(host)

        var lastError: Exception? = null
        for ((dialHost, dialPort) in host.dialTargets()) {
            try {
                val cached = connectOnce(host, dialHost, dialPort, credentials, depth)
                cache[host.id] = cached
                return cached.session to cached.info
            } catch (e: HostKeyChangedException) {
                throw e // 密钥变化是安全事件，不换地址重试
            } catch (e: Exception) {
                lastError = e
            }
        }

        // 主机全部拨号地址失败后，按序尝试备用已保存主机（只跟一层，防环）。
        if (depth == 0) {
            for (fallbackName in host.fallbackHostNames()) {
                if (fallbackName == host.name) continue
                val fallback = hostLookup(fallbackName) ?: continue
                try {
                    val (session, info) = connectLocked(fallback, depth + 1)
                    val viaInfo = info.copy(connectedViaName = fallback.name)
                    cache[host.id] = CachedSession(
                        session = session,
                        jumpSession = null,
                        forwardedPort = 0,
                        configKey = configKey,
                        info = viaInfo,
                    )
                    return session to viaInfo
                } catch (e: HostKeyChangedException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                }
            }
        }

        throw SshException(
            "Failed to connect to '${host.name}' (${host.host}:${host.port}): " +
                (lastError?.message ?: "unknown error"),
            lastError,
        )
    }

    private class Credentials(
        val password: String?,
        val privateKey: String?,
        val passphrase: String?,
        val certificateSkipped: Boolean,
        val certificateRefUnresolved: Boolean,
    )

    private fun resolveCredentials(host: SshHost): Credentials {
        val privateKey = when {
            !host.vaultCredentialRef.isNullOrBlank() -> {
                val ref = host.vaultCredentialRef
                credentialResolver?.resolve(ref, host)
                    ?: throw SshException(
                        "Credential '$ref' for host '${host.name}' could not be resolved; " +
                            "not connecting without it."
                    )
            }
            else -> host.privateKey?.takeIf { it.isNotBlank() }
        }
        val certificateRef = host.vaultCertificateRef?.takeIf { it.isNotBlank() }
        val certificatePresent = certificateRef != null || !host.certificate.isNullOrBlank()
        val certificateRefUnresolved = certificateRef != null &&
            credentialResolver?.resolve(certificateRef, host) == null
        if (privateKey == null && host.password.isNullOrEmpty()) {
            throw SshException(
                "Host '${host.name}' has no password, private key, or credential reference."
            )
        }
        return Credentials(
            password = host.password?.takeIf { it.isNotEmpty() },
            privateKey = privateKey,
            passphrase = host.passphrase?.takeIf { it.isNotEmpty() },
            certificateSkipped = certificatePresent,
            certificateRefUnresolved = certificateRefUnresolved,
        )
    }

    private fun connectOnce(
        host: SshHost,
        dialHost: String,
        dialPort: Int,
        credentials: Credentials,
        depth: Int,
    ): CachedSession {
        val options = parseSshOptions(host.sshOptions)
        val timeoutMs = options["ConnectTimeout"]?.toIntOrNull()
            ?.let { it * 1000 }?.takeIf { it > 0 } ?: connectTimeoutMs

        var jumpSession: Session? = null
        var forwardedPort = 0
        var jumpWarnings: List<String> = emptyList()
        var jumpHostKeyStoreUnavailable = false
        var sessionHost = dialHost
        var sessionPort = dialPort
        val jumpName = host.jumpHost?.takeIf { it.isNotBlank() }
        if (jumpName != null) {
            val jump = hostLookup(jumpName)
                ?: throw SshException("Jump host '$jumpName' for '${host.name}' is not saved.")
            if (!jump.jumpHost.isNullOrBlank()) {
                throw SshException(
                    "Jump host '$jumpName' itself uses a jump host; only one jump level is supported."
                )
            }
            val (connectedJump, jumpInfo) = connectLocked(jump, depth + 1)
            jumpWarnings = jumpInfo.warnings
            jumpHostKeyStoreUnavailable = jumpInfo.hostKeyStoreUnavailable
            jumpSession = connectedJump
            forwardedPort = connectedJump.setPortForwardingL(0, dialHost, dialPort)
            sessionHost = "127.0.0.1"
            sessionPort = forwardedPort
        }

        val jsch = JSch()
        // 主机密钥身份按真实目标记，不按跳板转发后的 127.0.0.1 记。
        val repository = TofuHostKeyRepository(
            store = hostKeyStore,
            expectedHost = dialHost,
            expectedPort = dialPort,
            allowRotation = host.allowHostKeyRotation,
        )
        jsch.setHostKeyRepository(repository)

        if (credentials.privateKey != null) {
            jsch.addIdentity(
                "yao-${host.id}",
                credentials.privateKey.toByteArray(Charsets.UTF_8),
                null,
                credentials.passphrase?.toByteArray(Charsets.UTF_8),
            )
        }

        val session = jsch.getSession(host.user, sessionHost, sessionPort)
        if (credentials.password != null) session.setPassword(credentials.password)
        session.userInfo = PasswordUserInfo(credentials.password, credentials.passphrase)
        session.setConfig(
            "PreferredAuthentications",
            when {
                credentials.privateKey != null && credentials.password != null ->
                    "publickey,password,keyboard-interactive"
                credentials.privateKey != null -> "publickey"
                else -> "password,keyboard-interactive"
            },
        )
        session.setConfig("ServerAliveInterval", "30")
        for ((key, value) in options) {
            if (key.equals("ConnectTimeout", ignoreCase = true)) continue
            runCatching { session.setConfig(key, value) }
                .onFailure { error ->
                    yao.UserWarnings.postOnce(
                        "ssh-option-$key",
                        "⚠️ SSH 选项 $key 设置失败已忽略: ${error.message}",
                    )
                }
        }
        // 主机密钥核对不允许被 sshOptions 关掉。
        session.setConfig("StrictHostKeyChecking", "yes")

        try {
            session.connect(timeoutMs)
        } catch (e: Exception) {
            runCatching { session.disconnect() }
            if (forwardedPort > 0) {
                runCatching { jumpSession?.delPortForwardingL(forwardedPort) }
            }
            if (repository.changedRejected) {
                throw HostKeyChangedException(
                    dialHost, dialPort,
                    repository.seenFingerprint ?: "unknown",
                )
            }
            throw SshException(
                "Connect to $dialHost:$dialPort failed: ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }

        val info = SshConnectInfo(
            connectedHost = dialHost,
            connectedPort = dialPort,
            connectedViaName = host.name,
            hostKeyFingerprint = repository.seenFingerprint,
            newlyTrustedHostKey = repository.newlyTrusted,
            rotatedHostKey = repository.rotated,
            certificateSkipped = credentials.certificateSkipped,
            certificateRefUnresolved = credentials.certificateRefUnresolved,
            hostKeyStoreUnavailable =
                repository.hostKeyStoreUnavailable || jumpHostKeyStoreUnavailable,
            warnings = jumpWarnings + repository.warnings,
        )
        return CachedSession(session, jumpSession, forwardedPort, configKey(host), info)
    }

    /**
     * 在目标主机执行一条命令。stdout/stderr 各自最多保留 [maxBytesPerStream]
     * 字节（超出部分继续排空但不保留，避免远端写阻塞），总字节数与截断标记
     * 一并返回。超时抛 [SshTimeoutException] 并断开通道。
     */
    suspend fun exec(
        host: SshHost,
        command: String,
        timeoutSeconds: Int = 60,
        maxBytesPerStream: Int = 64 * 1024,
    ): SshExecResult {
        require(timeoutSeconds > 0) { "timeoutSeconds must be positive" }
        val (session, info) = connect(host)
        return withContext(Dispatchers.IO) {
            val channel = session.openChannel("exec") as ChannelExec
            try {
                channel.setCommand(command)
                channel.setInputStream(null)
                val stderr = CappedOutputStream(maxBytesPerStream)
                channel.setErrStream(stderr)
                val stdoutStream = channel.inputStream
                // 读流是阻塞 IO，用独立作用域：超时断开通道后不被结构化并发
                // 拖住等阻塞读返回。
                val reader = CoroutineScope(Dispatchers.IO).async {
                    readCapped(stdoutStream, maxBytesPerStream)
                }
                channel.connect(connectTimeoutMs)
                val deadline = System.currentTimeMillis() + timeoutSeconds * 1000L
                while (!channel.isClosed) {
                    if (System.currentTimeMillis() > deadline) {
                        runCatching { channel.disconnect() }
                        reader.cancel()
                        throw SshTimeoutException(
                            "Command on '${host.name}' timed out after ${timeoutSeconds}s."
                        )
                    }
                    delay(50)
                }
                val stdout = withTimeoutOrNull(5_000) { reader.await() }
                    ?: CappedBytes(
                        ByteArray(0), 0,
                        readError = "stdout 读取在通道关闭后 5 秒内未完成，" +
                            "已读部分未能取回，输出不完整",
                    )
                SshExecResult(
                    stdout = String(stdout.bytes, Charsets.UTF_8),
                    stderr = String(stderr.bytes(), Charsets.UTF_8),
                    exitCode = channel.exitStatus,
                    stdoutTotalBytes = stdout.totalBytes,
                    stderrTotalBytes = stderr.totalBytes,
                    stdoutTruncated = stdout.totalBytes > stdout.bytes.size ||
                        stdout.readError != null,
                    stderrTruncated = stderr.totalBytes > stderr.bytes().size,
                    connectInfo = info,
                    stdoutReadError = stdout.readError,
                )
            } finally {
                runCatching { channel.disconnect() }
            }
        }
    }

    /** 打开 SFTP 通道执行 [block]，用完即关通道（会话保持缓存）。 */
    suspend fun <T> withSftp(host: SshHost, block: (ChannelSftp, SshConnectInfo) -> T): T {
        val (session, info) = connect(host)
        return withContext(Dispatchers.IO) {
            val channel = session.openChannel("sftp") as ChannelSftp
            try {
                channel.connect(connectTimeoutMs)
                block(channel, info)
            } finally {
                runCatching { channel.disconnect() }
            }
        }
    }

    /** 缓存有效性键：非密钥字段原文 + 密钥字段摘要，配置变了自动重连。 */
    private fun configKey(host: SshHost): String {
        val material = listOf(
            host.host, host.port.toString(), host.user,
            host.vaultCredentialRef.orEmpty(), host.jumpHost.orEmpty(),
            host.sshOptions.orEmpty(), host.allowHostKeyRotation.toString(),
            host.fallbackAddressesJson.orEmpty(), host.fallbackHostsJson.orEmpty(),
            sha256Hex(host.password.orEmpty()),
            sha256Hex(host.privateKey.orEmpty()),
            sha256Hex(host.passphrase.orEmpty()),
        ).joinToString("|")
        return sha256Hex(material)
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** [readCapped] 的结果；[readError] 非空表示读取中断而非正常 EOF。 */
    class CappedBytes(
        val bytes: ByteArray,
        val totalBytes: Long,
        val readError: String? = null,
    )

    /** 只保留前 cap 字节、计数全部字节的输出流（stderr 用）。 */
    private class CappedOutputStream(private val cap: Int) : OutputStream() {
        private val kept = ByteArrayOutputStream()
        var totalBytes: Long = 0
            private set

        @Synchronized
        override fun write(b: Int) {
            totalBytes++
            if (kept.size() < cap) kept.write(b)
        }

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            totalBytes += len
            val room = cap - kept.size()
            if (room > 0) kept.write(b, off, minOf(room, len))
        }

        @Synchronized
        fun bytes(): ByteArray = kept.toByteArray()
    }

    /** 密码 / keyboard-interactive 应答；主机密钥确认不走这里（仓库层已判定）。 */
    private class PasswordUserInfo(
        private val password: String?,
        private val passphrase: String?,
    ) : UserInfo, UIKeyboardInteractive {
        override fun getPassphrase(): String? = passphrase
        override fun getPassword(): String? = password
        override fun promptPassword(message: String?): Boolean = password != null
        override fun promptPassphrase(message: String?): Boolean = passphrase != null
        override fun promptYesNo(message: String?): Boolean = false
        override fun showMessage(message: String?) = Unit
        override fun promptKeyboardInteractive(
            destination: String?,
            name: String?,
            instruction: String?,
            prompt: Array<String>?,
            echo: BooleanArray?,
        ): Array<String>? {
            if (password == null) return null
            val count = prompt?.size ?: return null
            return Array(count) { password }
        }
    }

    /**
     * TOFU 仓库：核对结果直接决定放行与否。NEW 记录后放行；
     * CHANGED 未开启轮换时返回 CHANGED 拒绝，开启时更新记录放行。
     * 身份按构造时给定的真实目标 host:port 记，忽略 JSch 传入的
     * 转发后地址。
     */
    private class TofuHostKeyRepository(
        private val store: HostKeyStore,
        private val expectedHost: String,
        private val expectedPort: Int,
        private val allowRotation: Boolean,
    ) : HostKeyRepository {
        var newlyTrusted: Boolean = false
            private set
        var rotated: Boolean = false
            private set
        var changedRejected: Boolean = false
            private set
        var seenFingerprint: String? = null
            private set
        var hostKeyStoreUnavailable: Boolean = false
            private set
        val warnings: MutableList<String> = mutableListOf()

        override fun check(host: String?, key: ByteArray?): Int {
            if (key == null) return HostKeyRepository.CHANGED
            val type = parseKeyType(key) ?: "unknown"
            seenFingerprint = HostKeyStore.fingerprint(key)
            val result = when (store.check(expectedHost, expectedPort, type, key)) {
                HostKeyCheck.MATCH -> HostKeyRepository.OK
                HostKeyCheck.NEW -> {
                    store.record(expectedHost, expectedPort, type, key)
                    newlyTrusted = true
                    HostKeyRepository.OK
                }
                HostKeyCheck.UNAVAILABLE -> {
                    // 记录不可读：继续连接，但明确警告且不冒充首次信任。
                    hostKeyStoreUnavailable = true
                    warnings += "⚠️ known_hosts 不可用，无法核对 $expectedHost:$expectedPort " +
                        "是否曾被信任；本次按未核对放行（不是首次信任）。" +
                        (store.unavailableReason?.let { " $it" } ?: "")
                    store.record(expectedHost, expectedPort, type, key)
                    HostKeyRepository.OK
                }
                HostKeyCheck.CHANGED -> {
                    if (allowRotation) {
                        store.record(expectedHost, expectedPort, type, key)
                        rotated = true
                        HostKeyRepository.OK
                    } else {
                        changedRejected = true
                        HostKeyRepository.CHANGED
                    }
                }
            }
            // 部分记录损坏但本次命中可解析记录时，同样把警告带回。
            if (!hostKeyStoreUnavailable && store.unavailableReason != null) {
                hostKeyStoreUnavailable = true
                warnings += "⚠️ known_hosts 存在损坏记录，本次主机密钥已按可解析记录核对。" +
                    " ${store.unavailableReason}"
            }
            return result
        }

        override fun add(hostkey: HostKey?, ui: UserInfo?) {
            if (hostkey == null) return
            val keyBytes = runCatching {
                Base64.getDecoder().decode(hostkey.key)
            }.getOrNull() ?: run {
                yao.UserWarnings.postOnce(
                    "ssh-hostkey-record-$expectedHost-$expectedPort",
                    "⚠️ 主机密钥记录失败（密钥解码异常），下次连接将重新确认指纹。",
                )
                return
            }
            store.record(expectedHost, expectedPort, hostkey.type, keyBytes)
        }

        override fun remove(host: String?, type: String?) {
            store.remove(expectedHost, expectedPort)
        }

        override fun remove(host: String?, type: String?, key: ByteArray?) {
            store.remove(expectedHost, expectedPort)
        }

        override fun getHostKey(): Array<HostKey> =
            store.list().mapNotNull { entry ->
                runCatching {
                    HostKey(
                        "[${entry.host}]:${entry.port}",
                        hostKeyTypeCode(entry.type),
                        Base64.getDecoder().decode(entry.keyBase64),
                    )
                }.onFailure { error ->
                    yao.UserWarnings.postOnce(
                        "ssh-known-hosts-entry-${entry.host}-${entry.port}",
                        "⚠️ known_hosts 记录 ${entry.host}:${entry.port} 不可用已跳过: ${error.message}",
                    )
                }.getOrNull()
            }.toTypedArray()

        override fun getHostKey(host: String?, type: String?): Array<HostKey> =
            getHostKey().filter {
                it.host == "[$expectedHost]:$expectedPort" &&
                    (type == null || it.type == type)
            }.toTypedArray()

        override fun getKnownHostsRepositoryID(): String = "yao-tofu"

        /** JSch HostKey 构造器要类型码；未知类型给 GUESS，让 JSch 从 blob 推断。 */
        private fun hostKeyTypeCode(type: String): Int = when (type) {
            "ssh-rsa" -> HostKey.SSHRSA
            "ssh-dss" -> HostKey.SSHDSS
            "ecdsa-sha2-nistp256" -> HostKey.ECDSA256
            "ecdsa-sha2-nistp384" -> HostKey.ECDSA384
            "ecdsa-sha2-nistp521" -> HostKey.ECDSA521
            "ssh-ed25519" -> HostKey.ED25519
            "ssh-ed448" -> HostKey.ED448
            else -> HostKey.GUESS
        }

        /** 密钥 blob 首段是类型字符串（4 字节大端长度 + ASCII）。 */
        private fun parseKeyType(key: ByteArray): String? {
            if (key.size < 4) return null
            val length = ((key[0].toInt() and 0xFF) shl 24) or
                ((key[1].toInt() and 0xFF) shl 16) or
                ((key[2].toInt() and 0xFF) shl 8) or
                (key[3].toInt() and 0xFF)
            if (length <= 0 || length > 64 || key.size < 4 + length) return null
            return String(key, 4, length, Charsets.US_ASCII)
        }
    }

    companion object {
        /**
         * 读流至 EOF，最多保留 [cap] 字节（超出继续排空计数）。
         * 读取抛错时保留已读部分并在 [CappedBytes.readError] 标注中断
         * 原因，不把异常当正常 EOF 静默截断。
         */
        fun readCapped(stream: InputStream, cap: Int): CappedBytes {
            val kept = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0L
            var readError: String? = null
            while (true) {
                val read = try {
                    stream.read(buffer)
                } catch (e: Exception) {
                    readError = "stdout 读取中断（${e.javaClass.simpleName}: " +
                        "${e.message?.take(160)}），已保留 $total 字节，输出可能不完整"
                    break
                }
                if (read < 0) break
                total += read
                val room = cap - kept.size()
                if (room > 0) kept.write(buffer, 0, minOf(room, read))
            }
            return CappedBytes(kept.toByteArray(), total, readError)
        }

        /**
         * 解析 sshOptions 文本：每行「键 值」或「键=值」，空行与 # 注释跳过，
         * 后出现的同名键覆盖先出现的。纯函数，可单测。
         */
        fun parseSshOptions(text: String?): Map<String, String> {
            if (text.isNullOrBlank()) return emptyMap()
            val result = linkedMapOf<String, String>()
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val eq = line.indexOf('=')
                val space = line.indexOfFirst { it.isWhitespace() }
                val splitAt = when {
                    eq > 0 && (space < 0 || eq < space) -> eq
                    space > 0 -> space
                    else -> continue
                }
                val key = line.substring(0, splitAt).trim()
                val value = line.substring(splitAt + 1).trim()
                if (key.isNotEmpty() && value.isNotEmpty()) result[key] = value
            }
            return result
        }
    }
}
