package vault

import yao.CorruptFileBackup

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 凭证值加解密。密文是自包含字符串，落 [VaultCredential.valueEncrypted]；
 * 明文只在内存中短暂存在，不落盘、不进日志。
 */
interface VaultCipher {
    fun encrypt(plain: String): String
    fun decrypt(cipher: String): String
}

internal fun isWindows(): Boolean =
    System.getProperty("os.name")?.contains("windows", ignoreCase = true) == true

internal fun isLinux(): Boolean =
    System.getProperty("os.name")?.contains("linux", ignoreCase = true) == true

internal fun isMacos(): Boolean {
    val os = System.getProperty("os.name")?.lowercase().orEmpty()
    return os.contains("mac") || os.contains("darwin")
}

/**
 * 按平台选默认实现：Windows 用 DPAPI（绑当前用户账号）；Linux 优先
 * Secret Service（gnome-keyring/kwallet，经 secret-tool）保管主密钥，
 * macOS 优先 Keychain（经 security 命令行）保管主密钥；探测不到
 * 显式提示并回退本地密钥文件 + AES-GCM（不静默降级）；
 * 其余平台本地密钥文件。
 */
fun defaultCipher(dir: Path): VaultCipher = when {
    isWindows() -> DpapiCipher()
    isLinux() -> SecretServiceCipher.createOrFallback(dir)
    isMacos() -> KeychainCipher.createOrFallback(dir)
    else -> LocalKeyCipher(dir)
}

/** secret-tool 调用抽象，便于单测注入假实现。stdin 不进日志/异常。 */
fun interface SecretToolRunner {
    fun run(args: List<String>, stdin: String?): platform.CommandResult
}

internal val systemSecretTool: SecretToolRunner = SecretToolRunner { args, stdin ->
    val exe = platform.findOnPath("secret-tool")
        ?: throw IllegalStateException("secret-tool not found")
    platform.runCommand(listOf(exe) + args, stdin = stdin, timeoutSeconds = 8)
}

/**
 * Linux Secret Service 实现：256 位主密钥存入桌面密钥环
 * （application=yao, service=vault-master），凭证值 AES-GCM 加密，
 * 密文带 `ss:` 前缀。旧本地密钥文件密文（无前缀）仍可解（迁移期
 * 双读），新写入一律走密钥环主密钥。
 *
 * 探测口径：secret-tool 存在且 lookup 不报服务错误（无条目 exit 1
 * 且 stderr 无 D-Bus/服务不可用字样视为可用）；store 失败即回退。
 */
class SecretServiceCipher internal constructor(
    private val dir: Path,
    private val masterKey: ByteArray,
    private val legacy: () -> LocalKeyCipher,
) : VaultCipher {
    override fun encrypt(plain: String): String = PREFIX + aesGcmEncrypt(masterKey, plain)

    override fun decrypt(cipher: String): String = when {
        cipher.startsWith(PREFIX) -> aesGcmDecrypt(masterKey, cipher.removePrefix(PREFIX))
        cipher.startsWith(DpapiCipher.PREFIX) ->
            throw IllegalStateException("DPAPI 密文在 Linux 上无法解密（凭证来自 Windows）")
        cipher.startsWith(KeychainCipher.PREFIX) ->
            throw IllegalStateException("Keychain 密文在 Linux 上无法解密（凭证来自 macOS）")
        else -> legacy().decrypt(cipher)
    }

    companion object {
        const val PREFIX = "ss:"
        private val ATTRS = listOf("application", "yao", "service", "vault-master")

        /**
         * 尝试启用 Secret Service；不可用时显式提示并回退本地密钥文件。
         * [runner]/[warn] 可注入供单测。
         */
        fun createOrFallback(
            dir: Path,
            runner: SecretToolRunner = systemSecretTool,
            warn: (String) -> Unit = { msg ->
                yao.UserWarnings.postOnce("secret-service-fallback", msg)
            },
        ): VaultCipher {
            val key = runCatching { loadOrCreateMasterKey(runner) }
            if (key.isFailure) {
                warn(
                    "⚠️ Linux Secret Service（gnome-keyring/kwallet）不可用" +
                        "（${key.exceptionOrNull()?.message}），凭证库回退本地密钥文件 + AES-GCM；" +
                        "安装 libsecret-tools 并确保桌面密钥环解锁后重启可启用系统级保管",
                )
                return LocalKeyCipher(dir)
            }
            return SecretServiceCipher(dir, key.getOrThrow()) { LocalKeyCipher(dir) }
        }

        internal fun loadOrCreateMasterKey(runner: SecretToolRunner): ByteArray {
            val lookup = runner.run(listOf("lookup") + ATTRS, null)
            val existing = lookup.stdout.trim()
            if (lookup.exitCode == 0 && existing.isNotEmpty()) {
                val decoded = runCatching { Base64.getDecoder().decode(existing) }.getOrNull()
                if (decoded != null && decoded.size == 32) return decoded
                throw IllegalStateException("密钥环中的 Yao 主密钥损坏（长度不符），未覆盖")
            }
            if (lookup.exitCode != 0 && isServiceError(lookup.stderr)) {
                throw IllegalStateException("Secret Service 服务不可用: ${lookup.stderr.trim().take(160)}")
            }
            // 无条目：生成并存入；store 失败视为不可用（回退路径处理）
            val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val store = runner.run(
                listOf("store", "--label=Yao vault master key") + ATTRS,
                Base64.getEncoder().encodeToString(fresh),
            )
            check(store.exitCode == 0) {
                "secret-tool store 失败（exit ${store.exitCode}）: ${store.stderr.trim().take(160)}"
            }
            return fresh
        }

        private fun isServiceError(stderr: String): Boolean {
            val s = stderr.lowercase()
            return listOf("dbus", "d-bus", "no such", "not provided", "could not connect", "serviceunknown")
                .any { s.contains(it) }
        }
    }
}

/** security 命令行调用抽象，便于单测注入假实现。stdin 不进日志/异常。 */
fun interface SecurityRunner {
    fun run(stdinScript: String): platform.CommandResult
}

internal val systemSecurity: SecurityRunner = SecurityRunner { script ->
    val exe = platform.findOnPath("security")
        ?: throw IllegalStateException("security not found")
    // -i 交互模式从 stdin 读命令，主密钥不进 argv（ps 不可见）。
    platform.runCommand(listOf(exe, "-i"), stdin = script, timeoutSeconds = 8)
}

/**
 * macOS Keychain 实现：256 位主密钥存入登录钥匙串
 * （account=yao, service=vault-master），凭证值 AES-GCM 加密，
 * 密文带 `kc:` 前缀。旧本地密钥文件密文（无前缀）仍可解（迁移期
 * 双读），新写入一律走钥匙串主密钥。
 *
 * 经 `security -i` 交互模式调用，主密钥只走 stdin 不进进程参数。
 * 探测口径：find-generic-password 成功且值合法即用；条目不存在
 * （exit 44）生成并存入；其他失败视为不可用并回退。
 */
class KeychainCipher internal constructor(
    private val dir: Path,
    private val masterKey: ByteArray,
    private val legacy: () -> LocalKeyCipher,
) : VaultCipher {
    override fun encrypt(plain: String): String = PREFIX + aesGcmEncrypt(masterKey, plain)

    override fun decrypt(cipher: String): String = when {
        cipher.startsWith(PREFIX) -> aesGcmDecrypt(masterKey, cipher.removePrefix(PREFIX))
        cipher.startsWith(DpapiCipher.PREFIX) ->
            throw IllegalStateException("DPAPI 密文在 macOS 上无法解密（凭证来自 Windows）")
        cipher.startsWith(SecretServiceCipher.PREFIX) ->
            throw IllegalStateException("Secret Service 密文在 macOS 上无法解密（凭证来自 Linux）")
        else -> legacy().decrypt(cipher)
    }

    companion object {
        const val PREFIX = "kc:"
        const val ACCOUNT = "yao"
        const val SERVICE = "vault-master"

        /** 读取主密钥的 security 交互命令（纯函数可单测）。 */
        fun findCommand(): String =
            "find-generic-password -a $ACCOUNT -s $SERVICE -w\n"

        /** 存入主密钥的 security 交互命令（-U 更新已有条目）。 */
        fun storeCommand(masterKeyBase64: String): String =
            "add-generic-password -a $ACCOUNT -s $SERVICE -U -w $masterKeyBase64\n"

        /**
         * 尝试启用 Keychain；不可用时显式提示并回退本地密钥文件。
         * [runner]/[warn] 可注入供单测。
         */
        fun createOrFallback(
            dir: Path,
            runner: SecurityRunner = systemSecurity,
            warn: (String) -> Unit = { msg ->
                yao.UserWarnings.postOnce("keychain-fallback", msg)
            },
        ): VaultCipher {
            val key = runCatching { loadOrCreateMasterKey(runner) }
            if (key.isFailure) {
                warn(
                    "⚠️ macOS Keychain 不可用" +
                        "（${key.exceptionOrNull()?.message}），凭证库回退本地密钥文件 + AES-GCM；" +
                        "确保登录钥匙串解锁后重启可启用系统级保管",
                )
                return LocalKeyCipher(dir)
            }
            return KeychainCipher(dir, key.getOrThrow()) { LocalKeyCipher(dir) }
        }

        internal fun loadOrCreateMasterKey(runner: SecurityRunner): ByteArray {
            val find = runner.run(findCommand())
            val existing = find.stdout.trim()
            if (find.exitCode == 0 && existing.isNotEmpty()) {
                val decoded = runCatching { Base64.getDecoder().decode(existing) }.getOrNull()
                if (decoded != null && decoded.size == 32) return decoded
                throw IllegalStateException("钥匙串中的 Yao 主密钥损坏（长度不符），未覆盖")
            }
            // exit 44 = 条目不存在；其余非零视为钥匙串不可用（锁定/无权限等）
            if (find.exitCode != 0 && find.exitCode != 44) {
                throw IllegalStateException(
                    "Keychain 读取失败（exit ${find.exitCode}）: ${find.stderr.trim().take(160)}",
                )
            }
            val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val store = runner.run(
                storeCommand(Base64.getEncoder().encodeToString(fresh)),
            )
            check(store.exitCode == 0) {
                "Keychain 存入主密钥失败（exit ${store.exitCode}）: ${store.stderr.trim().take(160)}"
            }
            // 回读核对：存入后读不回同一把钥匙则视为不可用，避免新密文解不开
            val verify = runner.run(findCommand())
            check(verify.exitCode == 0 &&
                verify.stdout.trim() == Base64.getEncoder().encodeToString(fresh)) {
                "Keychain 主密钥回读不一致，未启用"
            }
            return fresh
        }
    }
}

private const val GCM_IV_BYTES = 12
private const val GCM_TAG_BITS = 128

/** AES-GCM 加密，输出 Base64(IV(12B) + ciphertext+tag)。 */
internal fun aesGcmEncrypt(key: ByteArray, plain: String): String {
    val iv = ByteArray(GCM_IV_BYTES).also { SecureRandom().nextBytes(it) }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
    val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
    return Base64.getEncoder().encodeToString(iv + body)
}

internal fun aesGcmDecrypt(key: ByteArray, encoded: String): String {
    val raw = Base64.getDecoder().decode(encoded)
    require(raw.size > GCM_IV_BYTES) { "ciphertext too short" }
    val iv = raw.copyOfRange(0, GCM_IV_BYTES)
    val body = raw.copyOfRange(GCM_IV_BYTES, raw.size)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
    return String(cipher.doFinal(body), Charsets.UTF_8)
}

/**
 * 本地密钥文件实现（Linux / 兜底）：256 位随机密钥存 [dir]/vault.key
 * （Base64，权限尽量收紧到 600），值用 AES-GCM 加密。
 *
 * 安全边界：密钥与密文同目录，防的是"只拿到凭证表文件"的情形；
 * 同用户进程可读密钥文件，这一点弱于系统级密钥保管（DPAPI / Keychain）。
 */
class LocalKeyCipher(dir: Path) : VaultCipher {

    private val key: ByteArray = loadOrCreateKey(dir.resolve(KEY_FILE))

    override fun encrypt(plain: String): String = aesGcmEncrypt(key, plain)

    override fun decrypt(cipher: String): String {
        require(!cipher.startsWith(SecretServiceCipher.PREFIX)) {
            "Secret Service 密文需在启用密钥环的 Linux 桌面解密"
        }
        require(!cipher.startsWith(DpapiCipher.PREFIX)) {
            "DPAPI 密文只能在原 Windows 用户下解密"
        }
        require(!cipher.startsWith(KeychainCipher.PREFIX)) {
            "Keychain 密文需在启用钥匙串的 macOS 上解密"
        }
        return aesGcmDecrypt(key, cipher)
    }

    private fun loadOrCreateKey(file: Path): ByteArray {
        if (Files.isRegularFile(file)) {
            val decoded = runCatching {
                Base64.getDecoder().decode(Files.readString(file).trim())
            }.getOrNull()
            if (decoded == null || decoded.size != KEY_BYTES) {
                // 密钥文件损坏时不生成新密钥顶替（旧密文将全部解不开）：
                // 备份原件并显式提示后抛错，等用户修复或确认重建。
                CorruptFileBackup.backupAndWarn(
                    file, "凭证库密钥文件",
                    detail = "内容不是有效的 $KEY_BYTES 字节密钥",
                    fallback = "凭证库未启动，未生成新密钥",
                )
                throw IllegalStateException(
                    "vault key file is corrupt: $file（原件已备份，未生成新密钥顶替）"
                )
            }
            return decoded
        }
        Files.createDirectories(file.parent)
        val fresh = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
        // 先建空文件收紧权限再写内容，避免密钥短暂以默认权限落盘。
        Files.createFile(file)
        restrictPermissions(file)
        Files.writeString(file, Base64.getEncoder().encodeToString(fresh))
        return fresh
    }

    private fun restrictPermissions(file: Path) {
        // 非 POSIX 文件系统（如 Windows）走 ACL 口径，不在此收紧；
        // POSIX 文件系统上收紧失败必须显式提示，密钥文件权限不静默放宽。
        val posixSupported = runCatching {
            file.fileSystem.supportedFileAttributeViews().contains("posix")
        }.getOrDefault(false)
        if (!posixSupported) return
        runCatching {
            Files.setPosixFilePermissions(
                file,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }.onFailure { error ->
            yao.UserWarnings.postOnce(
                "vault-key-permissions",
                "⚠️ 凭证主密钥文件权限收紧失败（${error.message}），请手动把 $file 设为仅本人可读写。",
            )
        }
    }

    companion object {
        const val KEY_FILE = "vault.key"
        private const val KEY_BYTES = 32
    }
}

/**
 * Windows DPAPI 实现：经 JNA 调 crypt32 的 CryptProtectData /
 * CryptUnprotectData，密文绑定当前 Windows 用户账号（同机其他用户
 * 与离线拷走的文件都解不开）。密文带 `dpapi:` 前缀与 AES-GCM 形态区分。
 *
 * 非 Windows 平台构造即抛 [IllegalStateException]，不静默降级。
 */
class DpapiCipher : VaultCipher {

    init {
        check(isWindows()) { "DpapiCipher requires Windows (DPAPI); use LocalKeyCipher on this platform" }
    }

    private val crypt32: Crypt32 = Native.load("crypt32", Crypt32::class.java)
    private val kernel32: Kernel32 = Native.load("kernel32", Kernel32::class.java)

    override fun encrypt(plain: String): String {
        val input = plain.toByteArray(Charsets.UTF_8)
        val blob = protect(input)
        return PREFIX + Base64.getEncoder().encodeToString(blob)
    }

    override fun decrypt(cipher: String): String {
        require(cipher.startsWith(PREFIX)) { "not a DPAPI ciphertext" }
        val blob = Base64.getDecoder().decode(cipher.removePrefix(PREFIX))
        return String(unprotect(blob), Charsets.UTF_8)
    }

    private fun protect(input: ByteArray): ByteArray {
        val inBlob = DataBlob.ByReference()
        val inMem = Memory(input.size.coerceAtLeast(1).toLong())
        if (input.isNotEmpty()) inMem.write(0, input, 0, input.size)
        inBlob.cbData = input.size
        inBlob.pbData = inMem
        val outBlob = DataBlob.ByReference()
        val ok = crypt32.CryptProtectData(
            inBlob, WString(DESCRIPTION), null, null, null,
            CRYPTPROTECT_UI_FORBIDDEN, outBlob,
        )
        check(ok != 0) { "CryptProtectData failed (error ${Native.getLastError()})" }
        return readAndFree(outBlob)
    }

    private fun unprotect(blob: ByteArray): ByteArray {
        val inBlob = DataBlob.ByReference()
        val inMem = Memory(blob.size.coerceAtLeast(1).toLong())
        if (blob.isNotEmpty()) inMem.write(0, blob, 0, blob.size)
        inBlob.cbData = blob.size
        inBlob.pbData = inMem
        val outBlob = DataBlob.ByReference()
        val ok = crypt32.CryptUnprotectData(
            inBlob, null, null, null, null,
            CRYPTPROTECT_UI_FORBIDDEN, outBlob,
        )
        check(ok != 0) { "CryptUnprotectData failed (error ${Native.getLastError()})" }
        return readAndFree(outBlob)
    }

    /** 读出 DPAPI 分配的输出缓冲并 LocalFree，避免泄漏。 */
    private fun readAndFree(outBlob: DataBlob.ByReference): ByteArray {
        val ptr = outBlob.pbData ?: return ByteArray(0)
        try {
            return if (outBlob.cbData > 0) ptr.getByteArray(0, outBlob.cbData) else ByteArray(0)
        } finally {
            kernel32.LocalFree(ptr)
        }
    }

    /** DATA_BLOB { DWORD cbData; BYTE* pbData; } */
    open class DataBlob : Structure() {
        @JvmField
        var cbData: Int = 0

        @JvmField
        var pbData: Pointer? = null

        override fun getFieldOrder(): List<String> = listOf("cbData", "pbData")

        class ByReference : DataBlob(), Structure.ByReference
    }

    interface Crypt32 : Library {
        fun CryptProtectData(
            pDataIn: DataBlob.ByReference,
            szDataDescr: WString?,
            pOptionalEntropy: DataBlob.ByReference?,
            pvReserved: Pointer?,
            pPromptStruct: Pointer?,
            dwFlags: Int,
            pDataOut: DataBlob.ByReference,
        ): Int

        fun CryptUnprotectData(
            pDataIn: DataBlob.ByReference,
            ppszDataDescr: Pointer?,
            pOptionalEntropy: DataBlob.ByReference?,
            pvReserved: Pointer?,
            pPromptStruct: Pointer?,
            dwFlags: Int,
            pDataOut: DataBlob.ByReference,
        ): Int
    }

    interface Kernel32 : Library {
        fun LocalFree(hMem: Pointer): Pointer?
    }

    companion object {
        const val PREFIX = "dpapi:"
        private const val DESCRIPTION = "Yao vault credential"
        private const val CRYPTPROTECT_UI_FORBIDDEN = 0x1
    }
}

/**
 * PIN 解锁 + 会话授权表。
 *
 * - PIN 本身不落盘：PBKDF2-HMAC-SHA256 派生的校验值（盐 + 迭代次数）
 *   存 [dir]/vault-pin.json，校验用常数时间比较。
 * - 未设 PIN 时视为已解锁，但会话授权门照常生效（授权与解锁是两道门）。
 * - 设了 PIN 时进程启动为锁定态，[unlock] 成功才放行；[lock] 同时
 *   清除全部会话授权。
 * - 会话授权按 (purpose, credentialName) 记过期时间，默认 30 分钟。
 *
 * 未做：Windows Hello / 生物识别解锁（接口预留，见 [unlockWithPlatformBiometric]）。
 */
class VaultLock(private val dir: Path) {

    @Serializable
    private data class PinRecord(val salt: String, val hash: String, val iterations: Int)

    private val pinFile: Path get() = dir.resolve(PIN_FILE)
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var unlocked: Boolean = !hasPin()

    /** (purpose, credentialName) -> 过期时间（毫秒）。 */
    private val grants = ConcurrentHashMap<Pair<CredentialPurpose, String>, Long>()

    fun hasPin(): Boolean = Files.isRegularFile(pinFile)

    fun isUnlocked(): Boolean = unlocked

    /**
     * 设置或修改 PIN。已有 PIN 且处于锁定态时拒绝（先解锁再改），
     * 避免锁定状态下被直接换 PIN 绕过。
     */
    fun setPin(pin: String) {
        require(pin.length >= MIN_PIN_LENGTH) { "PIN must be at least $MIN_PIN_LENGTH characters" }
        check(!hasPin() || unlocked) { "vault is locked; unlock before changing the PIN" }
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val record = PinRecord(
            salt = Base64.getEncoder().encodeToString(salt),
            hash = Base64.getEncoder().encodeToString(derive(pin, salt, ITERATIONS)),
            iterations = ITERATIONS,
        )
        Files.createDirectories(dir)
        Files.writeString(pinFile, json.encodeToString(PinRecord.serializer(), record))
        unlocked = true
    }

    /** 校验 PIN 并置解锁态；未设 PIN 时恒为 true。 */
    fun unlock(pin: String): Boolean {
        if (!hasPin()) {
            unlocked = true
            return true
        }
        val record = runCatching {
            json.decodeFromString(PinRecord.serializer(), Files.readString(pinFile))
        }.getOrElse { error ->
            // PIN 记录损坏与 PIN 输错明确区分：备份+提示，保持锁定，不绕过。
            CorruptFileBackup.backupAndWarn(
                pinFile, "凭证库 PIN 记录", cause = error,
                fallback = "凭证库保持锁定，未绕过 PIN",
            )
            return false
        }
        val salt = runCatching { Base64.getDecoder().decode(record.salt) }.getOrNull()
        val expected = runCatching { Base64.getDecoder().decode(record.hash) }.getOrNull()
        if (salt == null || expected == null) {
            CorruptFileBackup.backupAndWarn(
                pinFile, "凭证库 PIN 记录",
                detail = "salt/hash 不是有效 Base64",
                fallback = "凭证库保持锁定，未绕过 PIN",
            )
            return false
        }
        val actual = derive(pin, salt, record.iterations)
        val ok = MessageDigest.isEqual(expected, actual)
        if (ok) unlocked = true
        return ok
    }

    /** 锁定并清除全部会话授权。未设 PIN 时锁定无实际门禁效果（下次取用仍视为解锁）。 */
    fun lock() {
        grants.clear()
        unlocked = !hasPin()
    }

    /**
     * Windows Hello 解锁入口（未做）：后续经 WinRT UserConsentVerifier
     * 校验后置解锁态。当前恒返回 false，调用方应回退到 PIN。
     */
    fun unlockWithPlatformBiometric(): Boolean = false

    /** 授予会话授权，[minutes] 分钟后过期（默认 30）。 */
    fun grant(purpose: CredentialPurpose, credentialName: String, minutes: Long = DEFAULT_GRANT_MINUTES) {
        require(minutes > 0) { "minutes must be positive" }
        grants[purpose to credentialName.trim()] = System.currentTimeMillis() + minutes * 60_000
    }

    fun revoke(purpose: CredentialPurpose, credentialName: String) {
        grants.remove(purpose to credentialName.trim())
    }

    fun revokeAll() {
        grants.clear()
    }

    /**
     * 该用途对该凭证当前是否已授权。不需要授权的用途恒为 true；
     * 需要授权的查会话表，过期条目顺手清除。
     */
    fun isAuthorized(purpose: CredentialPurpose, credentialName: String): Boolean {
        if (!purpose.requiresAuthorization) return true
        val key = purpose to credentialName.trim()
        val expiry = grants[key] ?: return false
        if (System.currentTimeMillis() >= expiry) {
            grants.remove(key, expiry)
            return false
        }
        return true
    }

    /** 当前会话授权过期时间（毫秒）；未授权/已过期返回 null。只读，不解密。 */
    fun grantExpiry(purpose: CredentialPurpose, credentialName: String): Long? {
        if (!purpose.requiresAuthorization) return null
        val key = purpose to credentialName.trim()
        val expiry = grants[key] ?: return null
        if (System.currentTimeMillis() >= expiry) {
            grants.remove(key, expiry)
            return null
        }
        return expiry
    }

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, HASH_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    companion object {
        const val PIN_FILE = "vault-pin.json"
        const val DEFAULT_GRANT_MINUTES = 30L
        private const val MIN_PIN_LENGTH = 4
        private const val SALT_BYTES = 16
        private const val ITERATIONS = 120_000
        private const val HASH_BITS = 256
    }
}
