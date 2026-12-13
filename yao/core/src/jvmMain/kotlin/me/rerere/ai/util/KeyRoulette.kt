package me.rerere.ai.util

import me.rerere.common.log.AppLogger

private const val TAG = "KeyRoulette"

/**
 * 桌面版裁剪：保留纯 Kotlin 的密钥轮询逻辑与引用解析钩子，
 * 去掉 AndroidKeyStore 的 LRU 持久化（桌面无 AndroidKeyStore，
 * 密钥串通常来自环境变量/本地配置，随机选择即可）。
 */
interface KeyRoulette {
    fun next(keys: String, providerId: String = ""): String

    companion object {
        fun default(): KeyRoulette = DefaultKeyRoulette()
    }
}

private val SPLIT_KEY_REGEX = "[\\s,]+".toRegex()

/** provider 密钥「引用解析」钩子：`$$凭证名` → 真实值。未注入时原样返回。 */
object ProviderKeyRefs {
    const val PREFIX = "$$"

    @Volatile
    var resolve: ((String) -> String?)? = null

    @Volatile
    var onExpanded: ((String) -> Unit)? = null

    fun expand(token: String): String {
        if (!token.startsWith(PREFIX)) return token
        val fn = resolve ?: return token
        val name = token.removePrefix(PREFIX)
        val value = fn(name) ?: return token
        onExpanded?.invoke(name)
        return value
    }
}

private fun splitKey(key: String): List<String> {
    var skippedDegraded = false
    val tokens = key
        .split(SPLIT_KEY_REGEX)
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .filter { token ->
            if (token.startsWith("enc:v1:")) {
                skippedDegraded = true
                AppLogger.w(TAG, "splitKey: skipping degraded API key (ciphertext could not be decrypted).")
                false
            } else true
        }
        .map { ProviderKeyRefs.expand(it) }
        .distinct()
    if (tokens.isEmpty() && skippedDegraded) {
        throw IllegalStateException("Provider API key is in degraded state; please re-enter it in Settings.")
    }
    return tokens
}

private class DefaultKeyRoulette : KeyRoulette {
    override fun next(keys: String, providerId: String): String {
        val keyList = splitKey(keys)
        if (keyList.isEmpty()) throw IllegalStateException("Please fill in the API Key first")
        return keyList.random()
    }
}
