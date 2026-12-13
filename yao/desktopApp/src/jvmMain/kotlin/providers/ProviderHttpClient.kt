package providers

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 提供商请求整轮超时：挂死变显式超时，不无限等待。 */
const val PROVIDER_CALL_TIMEOUT_SECONDS = 180L

/** 网络类错误有限重试次数（不含首次）。 */
const val PROVIDER_MAX_RETRIES = 2

/**
 * 提供商 HTTP 客户端：强制 HTTP/1.1（部分网关 HTTP/2 流式不推数据会挂死），
 * 整轮 callTimeout 上限，网络类错误有限重试并显式打日志。
 * 重试只发生在拿到响应之前；流式响应开始后不重放，避免重复生成。
 */
fun providerHttpClient(
    proxy: ProxyConfig? = null,
    proxyPassword: String? = null,
): OkHttpClient = OkHttpClient.Builder()
    .apply { if (proxy != null) applyProxy(proxy.validated(), proxyPassword) }
    .protocols(listOf(Protocol.HTTP_1_1))
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(300, TimeUnit.SECONDS)
    .writeTimeout(60, TimeUnit.SECONDS)
    .callTimeout(PROVIDER_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .addInterceptor(networkRetryInterceptor())
    .build()

fun networkRetryInterceptor(maxRetries: Int = PROVIDER_MAX_RETRIES): Interceptor =
    Interceptor { chain ->
        var lastError: IOException? = null
        repeat(maxRetries + 1) { attempt ->
            try {
                return@Interceptor chain.proceed(chain.request())
            } catch (e: IOException) {
                lastError = e
                if (attempt < maxRetries) {
                    applog.AppLog.w("提供商请求") {
                        "网络错误（第 ${attempt + 1} 次）: ${e.message}，重试中"
                    }
                }
            }
        }
        throw lastError ?: IOException("提供商请求失败")
    }
