package web

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/**
 * 安卓远程对接配对：桌面生成一次性配对码（短时有效、限次尝试），
 * 手机输入后换取绑定 token；token 原文只返回一次，桌面只存哈希，
 * 旧 token 可在设置里逐个撤销，撤销后立即失效。
 */
@Serializable
data class PairedDevice(
    val id: String,
    val label: String,
    val createdAt: Long,
    /** token 的 SHA-256 十六进制哈希；原文永不落盘。 */
    val tokenHash: String,
)

fun hashPairedToken(rawToken: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(rawToken.trim().encodeToByteArray())
        .joinToString("") { "%02x".format(it) }

/** 出示 token 是否命中任一已配对设备（按哈希比对）。 */
fun pairedTokenMatches(devices: List<PairedDevice>, presented: String?): Boolean {
    val value = presented?.trim().orEmpty()
    if (value.isEmpty() || devices.isEmpty()) return false
    val presentedHash = hashPairedToken(value)
    return devices.any { device ->
        MessageDigest.isEqual(
            device.tokenHash.encodeToByteArray(),
            presentedHash.encodeToByteArray(),
        )
    }
}

/** 撤销一台已配对设备；id 不存在返回原表（调用方据大小变化判断）。 */
fun revokePairedDevice(devices: List<PairedDevice>, id: String): List<PairedDevice> =
    devices.filterNot { it.id == id }

sealed interface PairingResult {
    data class Success(val device: PairedDevice, val rawToken: String) : PairingResult
    /** 无进行中的配对（未生成或已被撤销/用完）。 */
    data object NoActiveCode : PairingResult
    data object Expired : PairingResult
    data class WrongCode(val attemptsRemaining: Int) : PairingResult
    /** 尝试次数耗尽，配对码已作废，须桌面重新生成。 */
    data object Exhausted : PairingResult
}

/**
 * 配对码管理器（内存态）：6 位数字码，默认 5 分钟有效、最多错 5 次，
 * 成功即作废（一次性）。生成新码会使旧码立即失效。
 */
class PairingManager(
    private val ttlMillis: Long = 5 * 60_000L,
    private val maxAttempts: Int = 5,
    private val random: SecureRandom = SecureRandom(),
) {
    private data class ActiveCode(
        val code: String,
        val expiresAt: Long,
        var attemptsLeft: Int,
    )

    @Volatile
    private var active: ActiveCode? = null

    /** 生成新配对码并返回（码, 过期时刻 epoch 毫秒）。 */
    @Synchronized
    fun generate(now: Long = System.currentTimeMillis()): Pair<String, Long> {
        val code = "%06d".format(random.nextInt(1_000_000))
        val expiresAt = now + ttlMillis
        active = ActiveCode(code, expiresAt, maxAttempts)
        return code to expiresAt
    }

    /** 撤销进行中的配对码（桌面取消配对）。 */
    @Synchronized
    fun cancel() {
        active = null
    }

    /** 当前是否有未过期配对码（不泄露码本身）。 */
    @Synchronized
    fun hasActiveCode(now: Long = System.currentTimeMillis()): Boolean =
        active?.let { now < it.expiresAt && it.attemptsLeft > 0 } ?: false

    /**
     * 校验手机提交的配对码。成功生成绑定 token 并作废配对码；
     * 失败按过期/错码/次数耗尽分别返回，界面与接口都显式反馈。
     */
    @Synchronized
    fun verify(
        presentedCode: String,
        label: String,
        now: Long = System.currentTimeMillis(),
    ): PairingResult {
        val current = active ?: return PairingResult.NoActiveCode
        if (now >= current.expiresAt) {
            active = null
            return PairingResult.Expired
        }
        val matches = MessageDigest.isEqual(
            current.code.encodeToByteArray(),
            presentedCode.trim().encodeToByteArray(),
        )
        if (!matches) {
            current.attemptsLeft -= 1
            return if (current.attemptsLeft <= 0) {
                active = null
                PairingResult.Exhausted
            } else {
                PairingResult.WrongCode(current.attemptsLeft)
            }
        }
        active = null
        val rawBytes = ByteArray(24).also { random.nextBytes(it) }
        val rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(rawBytes)
        val device = PairedDevice(
            id = UUID.randomUUID().toString(),
            label = label.trim().ifBlank { "未命名设备" }.take(64),
            createdAt = now,
            tokenHash = hashPairedToken(rawToken),
        )
        return PairingResult.Success(device, rawToken)
    }
}
