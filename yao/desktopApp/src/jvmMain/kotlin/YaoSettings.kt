import kotlinx.serialization.Serializable
import providers.ProxyConfig
import yao.CorruptFileBackup
import kotlinx.serialization.json.Json
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 桌面端可持久化设置。只存非敏感项：API 地址、模型名、密钥文件路径、流式开关。
 * 密钥本身永不写入此文件，仍走密钥文件或环境变量。
 */
@Serializable
data class YaoSettings(
    val baseUrl: String = YaoConfig.DEFAULT_BASE_URL,
    val modelId: String = YaoConfig.DEFAULT_MODEL,
    val keyFilePath: String = "",
    val useWireStream: Boolean = false,
    /** 受限模式：拦截终端网络命令与工作区外路径引用。默认关。 */
    val restrictedMode: Boolean = false,
    /** 电脑控制（UIA/截图/键鼠）：默认关，设置里显式开启后工具才可用。 */
    val computerControlEnabled: Boolean = false,
    /** YOLO：会话级审批工具直接放行；特殊单次工具仍每次确认。默认关。 */
    val yoloMode: Boolean = false,
    /** 已停用的技能名（.yao/skills 下目录名）；停用后不进系统提示清单、不可读。 */
    val disabledSkills: List<String> = emptyList(),
    /** Web 服务端口（默认关、手动开启，见 web 包）。 */
    val webPort: Int = 8765,
    /** Web 服务是否绑定局域网（默认只绑 127.0.0.1）。 */
    val webLan: Boolean = false,
    /** Web 服务访问 token（本机生成保存，非外部密钥）。 */
    val webToken: String = "",
    /** 外部 AI 调试接口：默认关，显式开启后 /debug/… 才可用（只认回环来源）。 */
    val debugEnabled: Boolean = false,
    /** 调试接口独立 token（与 Web token 分开，开启时必填且不得与 Web token 相同）。 */
    val debugToken: String = "",
    /** 主题：system 跟随系统 / light / dark。 */
    val themeMode: String = "system",
    /** 主题预设 id（内置预设或自定义主题，空为按 themeMode 用默认预设）。 */
    val themePreset: String = "",
    /** 自定义强调色 #RRGGBB，空沿用主题强调色。 */
    val themeAccent: String = "",
    /** 发送快捷键：enter 回车发送 / ctrlEnter Ctrl+回车发送（Shift+回车始终换行）。 */
    val sendShortcut: String = "enter",
    /** 窗口尺寸记忆（dp）。 */
    val windowWidth: Int = 1280,
    val windowHeight: Int = 820,
    /** 全局代理：提供商未单独设置时跟随它；inherit/未设视为直连。 */
    val globalProxy: ProxyConfig = ProxyConfig(),
    /** 尾网节点名（tsnet 内嵌节点入网后的主机名）。 */
    val tailnetHostname: String = "yao-desktop",
    /** 尾网控制面地址：空为官方，填自建 Headscale 地址则走自建。 */
    val tailnetControlUrl: String = "",
    /** 尾网 auth key 凭证引用（$$凭证名）；留空走登录链接流程。 */
    val tailnetAuthKeyRef: String = "",
    /** 尾网桥二进制路径：空则按 YAO_TAILNET_BIN 环境变量与 .yao/bin 默认位置查找。 */
    val tailnetBinaryPath: String = "",
    /** 三栏与终端面板显隐记忆。 */
    val leftPanelVisible: Boolean = true,
    val rightPanelVisible: Boolean = true,
    val terminalPanelVisible: Boolean = false,
    /** 审计日志单文件上限（KB，web/debug 文件日志轮转用；0 表示不轮转）。 */
    val auditLogMaxKb: Int = 1024,
    /** 审计日志轮转保留份数（.1/.2/…，0 表示不保留历史）。 */
    val auditLogKeep: Int = 3,
    /** D 级诊断日志开关（默认关；I/W/E 恒开）。 */
    val debugLogEnabled: Boolean = false,
    /** 请求日志开关（默认关；打开后请求体经脱敏进日志）。 */
    val requestLogEnabled: Boolean = false,
    /** 定时自动备份周期：off/daily/weekly。 */
    val autoBackupMode: String = "off",
    /** 自动备份保留份数（轮转删除更旧的自动备份）。 */
    val autoBackupKeep: Int = 7,
    /** 自动备份目录：空为工作区 .yao-backups/auto，相对路径按工作区根解析。 */
    val autoBackupDir: String = "",
    /** 自动备份是否包含工作区文件（默认只备 .yao 配置与会话）。 */
    val autoBackupIncludeWorkspace: Boolean = false,
    /** 上次自动备份成功时间（epoch 毫秒，0 表示从未）。 */
    val lastAutoBackupAt: Long = 0,
    /** 输入草稿：会话 id -> 草稿文本，按会话持久化，发送后清除该会话条目。 */
    val drafts: Map<String, String> = emptyMap(),
    /** 最近使用的模型：提供商 id|模型 id 列表，新选择置顶。 */
    val recentModels: List<String> = emptyList(),
    /** 工作区侧边栏页签：files/diff/ops/detail。 */
    val workspaceSidebarTab: String = "files",
    /** 链接打开方式：embedded 内嵌浏览器 / external 系统浏览器。 */
    val browserOpenMode: String = "embedded",
    /** CDP 桥：默认关，显式开启后 browser_cdp 工具才可用。 */
    val cdpEnabled: Boolean = false,
    /** 外部 Chrome 调试端口（--remote-debugging-port）。 */
    val cdpPort: Int = 9222,
    /** 默认终端 shell：auto/pwsh/powershell/cmd/gitbash/wsl/bash/zsh/fish/sh 或自定义路径。 */
    val terminalShell: String = "auto",
    /** WSL 发行版名（terminalShell=wsl 时用，空为默认发行版）。 */
    val terminalWslDistro: String = "",
    /** 终端启动参数（空格分隔，追加在 shell 固定参数之后、命令之前）。 */
    val terminalArgs: String = "",
    /** 终端工作目录：空为工作区根，相对路径按工作区根解析。 */
    val terminalCwd: String = "",
    /** 终端环境变量：每行 KEY=VALUE；值可填 $$凭证名 引用，明文不建议。 */
    val terminalEnv: String = "",
    /** 子代理并发上限（同时运行的子任务数，超出的排队）。 */
    val subagentMaxConcurrent: Int = 3,
    /** 更新清单 JSON 地址：空表示不检查更新（版本页明示），绝不静默下载。 */
    val updateManifestUrl: String = "",
    /** 首次启动向导已完成或已跳过；跳过后不再强制弹出，设置里可重开。 */
    val onboardingDone: Boolean = false,
    /** 关闭窗口时最小化到系统托盘（平台不支持时显式提示并按退出处理）。 */
    val minimizeToTray: Boolean = false,
    /** 开机自启（Windows 注册表 Run 键 / Linux autostart .desktop / macOS LaunchAgent）。 */
    val launchAtStartup: Boolean = false,
    /** 全局热键总开关（默认关；Windows 注册，macOS/Linux 显式提示不支持）。 */
    val globalHotkeyEnabled: Boolean = false,
    /** 唤起主窗口热键，如 ctrl+alt+y。 */
    val wakeHotkey: String = "ctrl+alt+y",
    /** 快速提问小窗热键，如 ctrl+alt+space。 */
    val quickAskHotkey: String = "ctrl+alt+space",
    /** 已配对设备 token（只存哈希，原文只在配对成功时返回一次；可逐个撤销）。 */
    val webPairedDevices: List<web.PairedDevice> = emptyList(),
    /** 桌面 UI 语言偏好：system/en/zh-CN/zh-TW/ja/ko/ru/ar。 */
    val uiLanguage: String = "system",
) {
    /** 保存前校验；不合法抛 IllegalArgumentException，消息可直接展示给用户。 */
    fun validated(): YaoSettings {
        val url = baseUrl.trim().trimEnd('/')
        require(url.isNotBlank()) { "API 地址不能为空" }
        val uri = runCatching { URI(url) }.getOrNull()
            ?: throw IllegalArgumentException("API 地址格式不正确: $baseUrl")
        val host = uri.host?.lowercase()
            ?: throw IllegalArgumentException("API 地址缺少主机名: $baseUrl")
        val isLocal = host == "localhost" || host == "127.0.0.1" || host == "::1"
        require(uri.scheme == "https" || (uri.scheme == "http" && isLocal)) {
            "API 地址必须使用 https（本地 localhost 可用 http），避免密钥明文出网: $baseUrl"
        }
        require(modelId.isNotBlank()) { "模型名不能为空" }
        require(webPort in 1..65535) { "Web 端口不合法: $webPort" }
        // 调试配置不合法只关调试接口，不让整份设置校验失败被重置
        val debugOk = !debugEnabled || (debugToken.trim().length >= 16 &&
            (webToken.isBlank() || debugToken.trim() != webToken.trim()))
        globalProxy.validated()
        require(tailnetAuthKeyRef.isBlank() || tailnetAuthKeyRef.trim().startsWith("$$")) {
            "尾网 auth key 只能填凭证库引用（\$\$凭证名），明文不落盘"
        }
        if (tailnetControlUrl.isNotBlank()) {
            val cu = runCatching { URI(tailnetControlUrl.trim()) }.getOrNull()
            require(cu != null && (cu.scheme == "https" || cu.scheme == "http") && cu.host != null) {
                "尾网控制面地址格式不正确: $tailnetControlUrl"
            }
        }
        require(tailnetHostname.isBlank() || tailnetHostname.matches(Regex("[A-Za-z0-9][A-Za-z0-9-]*"))) {
            "尾网节点名只能含字母/数字/连字符: $tailnetHostname"
        }
        return copy(
            baseUrl = url, modelId = modelId.trim(), keyFilePath = keyFilePath.trim(),
            themeMode = themeMode.lowercase().takeIf { it in setOf("system", "light", "dark") } ?: "system",
            themePreset = themePreset.trim().lowercase()
                .takeIf { it.matches(Regex("[a-z0-9][a-z0-9-]{0,47}")) } ?: "",
            themeAccent = themeAccent.trim().let { accent ->
                if (accent.isEmpty()) ""
                else {
                    require(accent.matches(Regex("#?[0-9A-Fa-f]{6}"))) {
                        "强调色格式不正确（#RRGGBB）: $themeAccent"
                    }
                    "#" + accent.removePrefix("#").uppercase()
                }
            },
            sendShortcut = sendShortcut.takeIf { it in setOf("enter", "ctrlEnter") } ?: "enter",
            globalProxy = globalProxy.validated(),
            tailnetHostname = tailnetHostname.trim().ifBlank { "yao-desktop" },
            tailnetControlUrl = tailnetControlUrl.trim().trimEnd('/'),
            tailnetAuthKeyRef = tailnetAuthKeyRef.trim(),
            debugEnabled = debugEnabled && debugOk,
            webToken = webToken.trim(), debugToken = debugToken.trim(),
            tailnetBinaryPath = tailnetBinaryPath.trim(),
            auditLogMaxKb = auditLogMaxKb.coerceIn(0, 102400),
            auditLogKeep = auditLogKeep.coerceIn(0, 20),
            autoBackupMode = autoBackupMode.lowercase()
                .takeIf { it in setOf("off", "daily", "weekly") } ?: "off",
            autoBackupKeep = autoBackupKeep.coerceIn(1, 50),
            autoBackupDir = autoBackupDir.trim(),
            lastAutoBackupAt = lastAutoBackupAt.coerceAtLeast(0),
            drafts = drafts.filterKeys { it.isNotBlank() }
                .filterValues { it.isNotBlank() }
                .mapValues { it.value.take(20_000) }
                .entries.toList().takeLast(100).associate { it.key to it.value },
            recentModels = recentModels.filter { it.contains('|') }
                .distinct().take(8),
            workspaceSidebarTab = workspaceSidebarTab.lowercase()
                .takeIf { it in setOf("files", "diff", "ops", "detail") } ?: "files",
            browserOpenMode = browserOpenMode.lowercase()
                .takeIf { it in setOf("embedded", "external") } ?: "embedded",
            cdpPort = cdpPort.coerceIn(1, 65535),
            terminalShell = terminalShell.trim().ifBlank { "auto" },
            terminalWslDistro = terminalWslDistro.trim(),
            terminalArgs = terminalArgs.trim(),
            terminalCwd = terminalCwd.trim(),
            terminalEnv = terminalEnv.trim(),
            subagentMaxConcurrent = subagentMaxConcurrent.coerceIn(1, 8),
            updateManifestUrl = updateManifestUrl.trim().also { url ->
                if (url.isNotEmpty()) {
                    val parsed = runCatching { URI(url) }.getOrNull()
                    val hostName = parsed?.host?.lowercase()
                    val local = hostName == "localhost" || hostName == "127.0.0.1" ||
                        hostName == "::1"
                    require(
                        parsed != null && hostName != null &&
                            (parsed.scheme == "https" ||
                                (parsed.scheme == "http" && local)),
                    ) { "更新清单地址必须使用 https（本地 localhost 可用 http）: $url" }
                }
            },
            webPairedDevices = webPairedDevices
                .filter { it.id.isNotBlank() && it.tokenHash.isNotBlank() }
                .distinctBy { it.id }
                .take(32),
            wakeHotkey = platform.normalizeHotkey(wakeHotkey)
                .ifBlank { "ctrl+alt+y" },
            quickAskHotkey = platform.normalizeHotkey(quickAskHotkey)
                .ifBlank { "ctrl+alt+space" }
                .also { quick ->
                    require(!globalHotkeyEnabled ||
                        quick != platform.normalizeHotkey(wakeHotkey)
                            .ifBlank { "ctrl+alt+y" }) {
                        "唤起与快速提问热键不能相同"
                    }
                },
            uiLanguage = uiLanguage.takeIf { ui.UiLocalization.isSupportedPreference(it) } ?: "system",
            windowWidth = windowWidth.coerceIn(720, 5120),
            windowHeight = windowHeight.coerceIn(480, 3200),
        )
    }
}

/** 设置文件读写：工作区根下 .yao/settings.json，原子替换写入。 */
class YaoSettingsStore(private val file: Path) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    fun load(): YaoSettings {
        if (!Files.exists(file)) return YaoSettings()
        return runCatching {
            json.decodeFromString<YaoSettings>(Files.readString(file)).validated()
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, LABEL, cause = error)
            YaoSettings()
        }
    }

    fun save(settings: YaoSettings) {
        val valid = settings.validated()
        load()
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".settings.json.tmp")
        Files.writeString(tmp, json.encodeToString(YaoSettings.serializer(), valid))
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val LABEL = "设置文件"

        fun default(): YaoSettingsStore =
            YaoSettingsStore(FileSystemWorkspaceIO.defaultRoot().resolve(".yao/settings.json"))
    }
}
