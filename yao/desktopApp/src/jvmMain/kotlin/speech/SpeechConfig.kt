package speech

import FileSystemWorkspaceIO
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import yao.CorruptFileBackup
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 语音（TTS / ASR）桌面配置，存工作区 `.yao/speech.json`。
 *
 * 密钥字段只存凭证库引用（`$$凭证名`），运行时由调用方经凭证授权门解析后
 * 把明文传给 [TtsClient] / [AsrClient]；明文不落盘、不进日志与错误消息。
 * provider 名单与移动端语音模块对齐，全部已接通（见
 * [SUPPORTED_TTS_PROVIDERS] / [SUPPORTED_ASR_PROVIDERS]）；格式或大小不合
 * 某家要求时在调用时显式报错，不静默降级。
 */

/** 配置层可填写的全部 TTS provider 名。 */
val TTS_PROVIDERS: List<String> = listOf(
    "openai", "groq", "xai", "gemini", "minimax", "elevenlabs",
    "fish", "step", "qwen", "deepseek", "mimo", "volcengine", "system", "custom",
)

/**
 * 已接通的 TTS provider（全部 13 家）：openai 兼容形态覆盖 openai / groq / xai，
 * fish / step / deepseek 为 HTTP 原始音频，qwen / mimo / volcengine 为 HTTP SSE，
 * system 为桌面系统合成（Windows SAPI / Linux espeak / macOS say，不走网络）。
 */
val SUPPORTED_TTS_PROVIDERS: Set<String> = setOf(
    "openai", "groq", "xai", "gemini", "minimax", "elevenlabs",
    "fish", "step", "qwen", "deepseek", "mimo", "volcengine", "system", "custom",
)

/** 配置层可填写的全部 ASR provider 名。 */
val ASR_PROVIDERS: List<String> = listOf(
    "openai", "groq", "openai_realtime", "dashscope", "volcengine",
    "mimo", "step", "deepseek", "custom",
)

/**
 * 已接通的 ASR provider（全部 8 家）：openai / groq / deepseek 为 multipart 文件转写，
 * mimo / step 为 HTTP JSON 文件转写（step 响应为 SSE），
 * openai_realtime / dashscope / volcengine 为 WebSocket 实时协议的文件转写
 * （WAV PCM 分片推送，见 AsrClient）。
 */
val SUPPORTED_ASR_PROVIDERS: Set<String> = setOf(
    "openai", "groq", "openai_realtime", "dashscope", "volcengine",
    "mimo", "step", "deepseek", "custom",
)

@Serializable
data class TtsConfig(
    val provider: String = "openai",
    val baseUrl: String = "https://api.openai.com/v1",
    val model: String = "gpt-4o-mini-tts",
    val voice: String = "alloy",
    /** 凭证库引用，形如 `\$\$OPENAI_API_KEY`；留空表示未配置，禁止填明文密钥。 */
    val credentialRef: String = "\$\$OPENAI_API_KEY",
) {
    /** 保存 / 调用前校验；不合法抛 IllegalArgumentException，消息可直接展示。 */
    fun validated(): TtsConfig {
        val p = provider.trim().lowercase()
        require(p in TTS_PROVIDERS) {
            "未知 TTS provider: $provider（可选: ${TTS_PROVIDERS.joinToString()}）"
        }
        // 各家必填字段不同：xai / deepseek 无模型参数，fish 的音色（reference_id）
        // 可留空用默认音色，system 的模型 / 音色 / 地址均可留空（音色留空用系统默认），
        // volcengine 的 model 填资源 ID、voice 填 speaker，两者必填。
        if (p !in setOf("xai", "deepseek", "system")) {
            require(model.isNotBlank()) {
                if (p == "volcengine") "TTS 资源 ID（model 字段）不能为空，如 seed-tts-2.0"
                else "TTS 模型名不能为空"
            }
        }
        if (p !in setOf("fish", "system")) {
            require(voice.isNotBlank()) {
                if (p == "volcengine") "TTS speaker（voice 字段）不能为空"
                else "TTS 音色不能为空"
            }
        }
        return copy(
            provider = p,
            baseUrl = if (p == "system" && baseUrl.isBlank()) ""
            else validateSpeechBaseUrl(baseUrl, "TTS"),
            model = model.trim(),
            voice = voice.trim(),
            credentialRef = validateCredentialRef(credentialRef, "TTS"),
        )
    }
}

@Serializable
data class AsrConfig(
    val provider: String = "openai",
    val baseUrl: String = "https://api.openai.com/v1",
    val model: String = "whisper-1",
    /** 识别语言代码（如 zh / en）；留空由服务端自动判断。 */
    val language: String = "",
    /** 凭证库引用，形如 `\$\$OPENAI_API_KEY`；留空表示未配置，禁止填明文密钥。 */
    val credentialRef: String = "\$\$OPENAI_API_KEY",
) {
    /** 保存 / 调用前校验；不合法抛 IllegalArgumentException，消息可直接展示。 */
    fun validated(): AsrConfig {
        val p = provider.trim().lowercase()
        require(p in ASR_PROVIDERS) {
            "未知 ASR provider: $provider（可选: ${ASR_PROVIDERS.joinToString()}）"
        }
        // deepseek 无模型参数；volcengine 的 model 填资源 ID。其余家模型必填。
        if (p != "deepseek") {
            require(model.isNotBlank()) {
                if (p == "volcengine") "ASR 资源 ID（model 字段）不能为空，如 volc.seedasr.sauc.duration"
                else "ASR 模型名不能为空"
            }
        }
        return copy(
            provider = p,
            baseUrl = validateSpeechBaseUrl(baseUrl, "ASR"),
            model = model.trim(),
            language = language.trim(),
            credentialRef = validateCredentialRef(credentialRef, "ASR"),
        )
    }
}

@Serializable
data class SpeechSettings(
    val tts: TtsConfig = TtsConfig(),
    val asr: AsrConfig = AsrConfig(),
    /** 回复完成后自动朗读。默认关。 */
    val autoReadAloud: Boolean = false,
) {
    fun validated(): SpeechSettings = copy(tts = tts.validated(), asr = asr.validated())
}

/** 各 provider 的默认地址 / 模型 / 音色，供设置界面切换 provider 时预填。 */
fun defaultTtsConfig(provider: String): TtsConfig = when (provider.trim().lowercase()) {
    "openai" -> TtsConfig()
    "groq" -> TtsConfig(
        provider = "groq", baseUrl = "https://api.groq.com/openai/v1",
        model = "canopylabs/orpheus-v1-english", voice = "austin",
        credentialRef = "\$\$GROQ_API_KEY",
    )
    "xai" -> TtsConfig(
        provider = "xai", baseUrl = "https://api.x.ai/v1",
        model = "", voice = "eve", credentialRef = "\$\$XAI_API_KEY",
    )
    "gemini" -> TtsConfig(
        provider = "gemini",
        baseUrl = "https://generativelanguage.googleapis.com/v1beta",
        model = "gemini-2.5-flash-preview-tts", voice = "Kore",
        credentialRef = "\$\$GEMINI_API_KEY",
    )
    "minimax" -> TtsConfig(
        provider = "minimax", baseUrl = "https://api.minimaxi.com/v1",
        model = "speech-2.8-hd", voice = "female-shaonv",
        credentialRef = "\$\$MINIMAX_API_KEY",
    )
    "elevenlabs" -> TtsConfig(
        provider = "elevenlabs", baseUrl = "https://api.elevenlabs.io",
        model = "eleven_multilingual_v2", voice = "JBFqnCBsd6RMkjVDRZzb",
        credentialRef = "\$\$ELEVENLABS_API_KEY",
    )
    "fish" -> TtsConfig(
        provider = "fish", baseUrl = "https://api.fish.audio",
        model = "s2.1-pro", voice = "", credentialRef = "\$\$FISH_API_KEY",
    )
    "step" -> TtsConfig(
        provider = "step", baseUrl = "https://api.stepfun.com",
        model = "step-tts-mini", voice = "elegantgentle-female",
        credentialRef = "\$\$STEP_API_KEY",
    )
    "qwen" -> TtsConfig(
        provider = "qwen",
        baseUrl = "https://dashscope.aliyuncs.com/api/v1",
        model = "qwen-audio-3.0-tts-flash", voice = "longanhuan_v3.6",
        credentialRef = "\$\$DASHSCOPE_API_KEY",
    )
    "deepseek" -> TtsConfig(
        provider = "deepseek", baseUrl = "https://api.deepseek.com",
        model = "", voice = "stella", credentialRef = "\$\$DEEPSEEK_API_KEY",
    )
    "mimo" -> TtsConfig(
        provider = "mimo", baseUrl = "https://api.xiaomimimo.com/v1",
        model = "mimo-v2.5-tts", voice = "mimo_default",
        credentialRef = "\$\$MIMO_API_KEY",
    )
    "volcengine" -> TtsConfig(
        // model 字段存资源 ID（X-Api-Resource-Id），voice 字段存 speaker。
        provider = "volcengine", baseUrl = "https://openspeech.bytedance.com",
        model = "seed-tts-2.0", voice = "zh_female_vv_uranus_bigtts",
        credentialRef = "\$\$VOLCENGINE_API_KEY",
    )
    "system" -> TtsConfig(
        provider = "system", baseUrl = "", model = "", voice = "",
        credentialRef = "",
    )
    // 自定义：OpenAI 兼容模板，用户填地址 + 凭证引用 + 模型名 + 音色
    "custom" -> TtsConfig(
        provider = "custom", baseUrl = "https://api.example.com/v1",
        model = "custom-tts", voice = "alloy", credentialRef = "\$\$CUSTOM_TTS_API_KEY",
    )
    else -> throw IllegalArgumentException(
        "未知 TTS provider: $provider（可选: ${TTS_PROVIDERS.joinToString()}）"
    )
}

/** 各 provider 的默认地址 / 模型，供设置界面切换 provider 时预填。 */
fun defaultAsrConfig(provider: String): AsrConfig = when (provider.trim().lowercase()) {
    "openai" -> AsrConfig()
    "groq" -> AsrConfig(
        provider = "groq", baseUrl = "https://api.groq.com/openai/v1",
        model = "whisper-large-v3-turbo", credentialRef = "\$\$GROQ_API_KEY",
    )
    "openai_realtime" -> AsrConfig(
        provider = "openai_realtime", baseUrl = "https://api.openai.com/v1",
        model = "gpt-4o-transcribe",
    )
    "dashscope" -> AsrConfig(
        provider = "dashscope", baseUrl = "https://dashscope.aliyuncs.com",
        model = "qwen3-asr-flash-realtime", credentialRef = "\$\$DASHSCOPE_API_KEY",
    )
    "volcengine" -> AsrConfig(
        provider = "volcengine", baseUrl = "https://openspeech.bytedance.com",
        model = "volc.seedasr.sauc.duration",
        credentialRef = "\$\$VOLCENGINE_API_KEY",
    )
    "mimo" -> AsrConfig(
        provider = "mimo", baseUrl = "https://api.xiaomimimo.com/v1",
        model = "mimo-v2.5-asr", credentialRef = "\$\$MIMO_API_KEY",
    )
    "step" -> AsrConfig(
        provider = "step", baseUrl = "https://api.stepfun.com",
        model = "stepaudio-2.5-asr", credentialRef = "\$\$STEP_API_KEY",
    )
    "deepseek" -> AsrConfig(
        provider = "deepseek", baseUrl = "https://api.deepseek.com",
        model = "", credentialRef = "\$\$DEEPSEEK_API_KEY",
    )
    // 自定义：OpenAI 兼容模板（multipart 文件转写），用户填地址 + 凭证引用 + 模型名
    "custom" -> AsrConfig(
        provider = "custom", baseUrl = "https://api.example.com/v1",
        model = "custom-asr", credentialRef = "\$\$CUSTOM_ASR_API_KEY",
    )
    else -> throw IllegalArgumentException(
        "未知 ASR provider: $provider（可选: ${ASR_PROVIDERS.joinToString()}）"
    )
}

private val credentialRefPattern = Regex("""\$\$[A-Za-z0-9_.\-]+""")

/**
 * 凭证引用校验：留空表示未配置；非空必须是 `$$凭证名` 形式，
 * 其余一律按明文密钥拒绝，避免密钥落盘到 speech.json。
 */
internal fun validateCredentialRef(ref: String, label: String): String {
    val trimmed = ref.trim()
    if (trimmed.isEmpty()) return ""
    require(credentialRefPattern.matches(trimmed)) {
        "$label 密钥只能填凭证库引用（\$\$凭证名），禁止填明文密钥"
    }
    return trimmed
}

/** 地址校验：https 必需，本地 localhost / 回环可用 http；返回去掉尾斜杠的地址。 */
internal fun validateSpeechBaseUrl(baseUrl: String, label: String): String {
    val url = baseUrl.trim().trimEnd('/')
    require(url.isNotBlank()) { "$label API 地址不能为空" }
    val uri = runCatching { URI(url) }.getOrNull()
        ?: throw IllegalArgumentException("$label API 地址格式不正确: $baseUrl")
    val host = uri.host?.lowercase()
        ?: throw IllegalArgumentException("$label API 地址缺少主机名: $baseUrl")
    require(uri.userInfo == null) { "$label API 地址不得内嵌账号密码: $baseUrl" }
    val isLocal = host == "localhost" || host == "127.0.0.1" || host == "::1"
    require(uri.scheme == "https" || (uri.scheme == "http" && isLocal)) {
        "$label API 地址必须使用 https（本地 localhost 可用 http），避免密钥明文出网: $baseUrl"
    }
    return url
}

/** 语音配置读写：工作区根下 .yao/speech.json，原子替换写入。 */
class SpeechConfigStore(private val file: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    /** 文件不存在返回默认配置；损坏或含明文密钥时备份原件并显式提示，再回退默认。 */
    @Synchronized
    fun load(): SpeechSettings {
        if (!Files.exists(file)) return SpeechSettings()
        return runCatching {
            json.decodeFromString<SpeechSettings>(Files.readString(file)).validated()
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, LABEL, cause = error)
            SpeechSettings()
        }
    }

    @Synchronized
    fun save(settings: SpeechSettings) {
        val valid = settings.validated()
        load()
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".speech.json.tmp")
        Files.writeString(tmp, json.encodeToString(SpeechSettings.serializer(), valid))
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val LABEL = "语音配置"

        fun default(): SpeechConfigStore =
            SpeechConfigStore(FileSystemWorkspaceIO.defaultRoot().resolve(".yao/speech.json"))
    }
}
