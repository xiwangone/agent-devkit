package backup

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份包整包口令加密：口令经 PBKDF2 派生 AES-256 密钥，分块 AES-GCM。
 * 容器格式与安卓端备份加密一致（RHBE v2），两端互通：
 * `MAGIC "RHBE" | ver=2 | KDF_ITER(4B) | SALT(16B) | BASE_IV(12B)`，
 * 后接分块 `[PLAIN_LEN(4B) | IS_FINAL(1B) | GCM(chunk)]`，
 * 每块 IV 由 BASE_IV 与块序号异或派生，AAD 绑定版本/序号/长度/末块标记。
 * 解密兼容 v1 单流旧格式。口令不落盘。
 */
object BackupCrypto {
    private const val MAGIC = "RHBE"
    private const val VERSION: Byte = 2
    private const val LEGACY_V1: Byte = 1
    private const val PBKDF2_ITER = 200_000
    private const val MAX_KDF_ITERATIONS = 2_000_000
    private const val SALT_SIZE = 16
    private const val IV_SIZE = 12
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    private const val KEY_BITS = 256
    private const val CHUNK_SIZE = 256 * 1024
    private const val MAX_CHUNK = 16 * 1024 * 1024
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"

    fun isEncrypted(bytes: ByteArray): Boolean =
        bytes.size >= MAGIC.length &&
            String(bytes, 0, MAGIC.length, Charsets.US_ASCII) == MAGIC

    fun encrypt(plain: ByteArray, password: String): ByteArray {
        require(password.isNotEmpty()) { "备份口令不能为空" }
        val random = SecureRandom()
        val salt = ByteArray(SALT_SIZE).also { random.nextBytes(it) }
        val baseIv = ByteArray(IV_SIZE).also { random.nextBytes(it) }
        val key = deriveKey(password, salt, PBKDF2_ITER)
        val out = java.io.ByteArrayOutputStream()
        out.write(MAGIC.toByteArray(Charsets.US_ASCII))
        out.write(VERSION.toInt())
        out.write(ByteBuffer.allocate(4).putInt(PBKDF2_ITER).array())
        out.write(salt)
        out.write(baseIv)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        var offset = 0
        var chunkIndex = 0L
        while (true) {
            val plainLen = minOf(CHUNK_SIZE, plain.size - offset)
            val isFinal = offset + plainLen >= plain.size
            initChunkCipher(cipher, Cipher.ENCRYPT_MODE, key, baseIv, chunkIndex, plainLen, isFinal)
            val cipherBytes = cipher.doFinal(plain, offset, plainLen)
            out.write(ByteBuffer.allocate(4).putInt(plainLen).array())
            out.write(if (isFinal) 1 else 0)
            out.write(cipherBytes)
            offset += plainLen
            chunkIndex++
            if (isFinal) break
        }
        return out.toByteArray()
    }

    /** 口令错误或数据损坏抛 [IllegalArgumentException]，消息可直接展示。 */
    fun decrypt(bytes: ByteArray, password: String): ByteArray {
        require(password.isNotEmpty()) { "该备份已加密，请输入口令" }
        require(isEncrypted(bytes)) { "不是口令加密的备份包" }
        var pos = MAGIC.length
        fun take(n: Int): ByteArray {
            require(pos + n <= bytes.size) { "备份包损坏：包头截断" }
            return bytes.copyOfRange(pos, pos + n).also { pos += n }
        }
        val version = take(1)[0]
        require(version == VERSION || version == LEGACY_V1) {
            "不支持的备份加密版本: $version"
        }
        val iter = ByteBuffer.wrap(take(4)).int
        require(iter in 1..MAX_KDF_ITERATIONS) { "备份包损坏：KDF 迭代次数异常" }
        val salt = take(SALT_SIZE)
        val baseIv = take(IV_SIZE)
        val key = deriveKey(password, salt, iter)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        if (version == LEGACY_V1) {
            return try {
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, baseIv))
                cipher.doFinal(bytes, pos, bytes.size - pos)
            } catch (e: GeneralSecurityException) {
                throw IllegalArgumentException("解密失败：口令错误或备份已损坏", e)
            }
        }
        val out = java.io.ByteArrayOutputStream()
        var chunkIndex = 0L
        while (true) {
            require(pos + 5 <= bytes.size) { "备份包损坏：缺少末块" }
            val plainLen = ByteBuffer.wrap(take(4)).int
            require(plainLen in 0..MAX_CHUNK) { "备份包损坏：分块长度异常" }
            val isFinalByte = take(1)[0].toInt()
            require(isFinalByte == 0 || isFinalByte == 1) { "备份包损坏：分块标记异常" }
            val cipherLen = plainLen + TAG_BYTES
            require(pos + cipherLen <= bytes.size) { "备份包损坏：分块截断" }
            try {
                initChunkCipher(
                    cipher, Cipher.DECRYPT_MODE, key, baseIv,
                    chunkIndex, plainLen, isFinalByte == 1,
                )
                out.write(cipher.doFinal(bytes, pos, cipherLen))
            } catch (e: GeneralSecurityException) {
                throw IllegalArgumentException("解密失败：口令错误或备份已损坏", e)
            }
            pos += cipherLen
            chunkIndex++
            if (isFinalByte == 1) break
        }
        require(pos == bytes.size) { "备份包损坏：尾部有多余数据" }
        return out.toByteArray()
    }

    private fun initChunkCipher(
        cipher: Cipher,
        opmode: Int,
        key: SecretKey,
        baseIv: ByteArray,
        chunkIndex: Long,
        plainLen: Int,
        isFinal: Boolean,
    ) {
        val iv = baseIv.copyOf()
        for (i in 0 until 8) {
            val shift = (7 - i) * 8
            iv[IV_SIZE - 8 + i] =
                (iv[IV_SIZE - 8 + i].toInt() xor ((chunkIndex ushr shift).toInt() and 0xFF)).toByte()
        }
        val aad = ByteBuffer.allocate(14)
            .put(VERSION)
            .putLong(chunkIndex)
            .putInt(plainLen)
            .put(if (isFinal) 1.toByte() else 0.toByte())
            .array()
        cipher.init(opmode, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad)
    }

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): SecretKey {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        val factory = SecretKeyFactory.getInstance(KDF_ALGORITHM)
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }
}
