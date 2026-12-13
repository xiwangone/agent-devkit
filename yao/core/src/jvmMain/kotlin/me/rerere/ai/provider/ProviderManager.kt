package me.rerere.ai.provider

import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.deepseek.DeepSeekProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import okhttp3.OkHttpClient

/**
 * Provider 管理器（桌面版）：注册四协议实现（OpenAI 兼容含 Responses、
 * Anthropic、Gemini、DeepSeek）。端内模型与自定义后端不在桌面注册表内；
 * 订阅类登录（OAuth）后续以 loopback 回调方式接入。
 */
class ProviderManager(
    client: OkHttpClient,
) {
    private val providers = mutableMapOf<String, Provider<*>>()

    init {
        val openAIProvider = OpenAIProvider(client)
        registerProvider("openai", openAIProvider)
        registerProvider("google", GoogleProvider(client))
        registerProvider("claude", ClaudeProvider(client))
        // DeepSeek uses the OpenAI wire format; the adapter only translates settings.
        registerProvider("deepseek", DeepSeekProvider(openAIProvider))
    }

    fun registerProvider(name: String, provider: Provider<*>) {
        providers[name] = provider
    }

    fun getProvider(name: String): Provider<*> {
        return providers[name] ?: throw IllegalArgumentException("Provider not found: $name")
    }

    fun <T : ProviderSetting> getProviderByType(setting: T): Provider<T> {
        @Suppress("UNCHECKED_CAST")
        return getProvider(setting.providerKey) as Provider<T>
    }
}
