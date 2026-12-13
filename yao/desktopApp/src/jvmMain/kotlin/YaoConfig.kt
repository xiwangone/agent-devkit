import java.nio.file.Files
import java.nio.file.Paths

/**
 * Yao 桌面版运行配置。
 *
 * 取值优先级：环境变量 > 设置文件（.yao/settings.json，UI 可改）> 内置默认。
 * 凭证约定：源码/日志/产物/设置文件里**不出现任何密钥明文**，只存密钥文件路径。
 * - `YAO_API_KEY` 直接注入（CI / 临时验证用）。
 * - `YAO_API_KEY_FILE` 或设置里的 keyFilePath 指向受控密钥文件。
 */
object YaoConfig {
    const val VERSION = "0.30.0"
    const val DEFAULT_BASE_URL = "https://gateway.apimoor.com/v1"
    const val DEFAULT_MODEL = "gpt-6.1-terra"

    private val store: YaoSettingsStore by lazy { YaoSettingsStore.default() }

    /** 当前设置（启动时从文件加载，UI 保存后同步更新）。 */
    @Volatile
    var settings: YaoSettings = YaoSettings()
        private set

    private var loaded = false

    @Synchronized
    fun ensureLoaded() {
        if (!loaded) {
            settings = store.load()
            ui.UiLocalization.setPreference(settings.uiLanguage)
            loaded = true
            installLogging()
        }
    }

    /** 统一日志入口安装 + 开关应用（D 级/请求日志默认关，设置持久化）。 */
    private fun installLogging() {
        applog.AppLog.install(
            FileSystemWorkspaceIO.defaultRoot().resolve(".yao/logs/app.log"),
        )
        applog.AppLog.applySettings(settings.debugLogEnabled, settings.requestLogEnabled)
    }

    /** UI 保存设置：先落盘校验，再更新内存态。 */
    @Synchronized
    fun updateSettings(newSettings: YaoSettings) {
        store.save(newSettings)
        settings = newSettings.validated()
        ui.UiLocalization.setPreference(settings.uiLanguage)
        loaded = true
        installLogging()
    }

    val baseUrl: String
        get() {
            ensureLoaded()
            return System.getenv("YAO_API_BASE_URL")?.trim()?.trimEnd('/')?.ifBlank { null }
                ?: settings.baseUrl
        }

    val modelId: String
        get() {
            ensureLoaded()
            return System.getenv("YAO_MODEL")?.trim()?.ifBlank { null } ?: settings.modelId
        }

    /**
     * 默认走「非流式请求 → 内核 StreamChunk 流」，非流式在工具结果回灌时更稳；
     * 设置里打开或 YAO_STREAM_MODE=1 可切回真实 SSE 流式。
     */
    val useWireStream: Boolean
        get() {
            ensureLoaded()
            return System.getenv("YAO_STREAM_MODE") == "1" || settings.useWireStream
        }

    /** 读凭证。调用方不要把返回值打进日志。 */
    fun apiKey(): String {
        ensureLoaded()
        val direct = System.getenv("YAO_API_KEY")?.trim()
        if (!direct.isNullOrBlank()) return direct
        val path = System.getenv("YAO_API_KEY_FILE")?.trim()?.ifBlank { null }
            ?: settings.keyFilePath.ifBlank { null }
            ?: error(
                "缺少凭证配置：请在设置里填写密钥文件路径，或设置 YAO_API_KEY_FILE。" +
                    "密钥不得写入源码与设置文件。"
            )
        val file = Paths.get(path)
        if (!Files.exists(file)) error("密钥文件不存在: $path")
        return Files.readString(file).trim().also {
            require(it.isNotBlank()) { "密钥文件为空: $path" }
        }
    }
}
