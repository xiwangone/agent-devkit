import ui.uiText
import java.io.File
import ssh.CredentialResolver
import ssh.HostKeyStore
import ssh.SshConnector
import ssh.SshHostStore
import ssh.createSshTools
import vault.CredentialDestination
import vault.CredentialPurpose
import vault.VaultLock
import vault.VaultResolution
import vault.failureMessage
import yao.UserWarnings
import vault.VaultStore
import vault.createVaultTools
import vault.defaultCipher
import localtools.createFileTools
import localtools.TerminalConfig
import localtools.createTerminalTool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.ProviderKeyRefs
import okhttp3.OkHttpClient
import providers.ProviderBook
import providers.ProviderStore
import providers.selected
import providers.selectedModel
import java.util.concurrent.TimeUnit
import mcp.McpCredentialResolver
import mcp.McpManager
import mcp.McpStore
import mcp.createMcpTools
import search.SearchCredentialResolver
import search.SearchStore
import search.createSearchTools
import media.MediaConfigStore
import media.MediaTaskRegistry
import media.createMediaTools
import speech.SpeechConfigStore
import oauth.OAuthFlow
import oauth.OAuthStore
import oauth.OAuthTokenProvider
import providers.CodexSubscriptionProvider
import providers.GeminiSubscriptionProvider
import providers.GrokSubscriptionProvider
import providers.withSubscriptionProviders
import workflow.WorkflowScheduler
import workflow.WorkflowStore
import workflow.createWorkflowTools
import computer.createComputerTools
import connector.ConnectorStore
import connector.createConnectorTools
import skill.MemoryStore
import skill.SkillStore
import skill.createSkillMemoryTools
import skill.skillMemorySystemPrompt
import kb.KnowledgeBaseStore
import kb.OpenAiEmbeddingClient
import kb.createKbTools
import kb.kbInjectPrompt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * SSH 与凭证库的桌面端装配：存储都在工作区 .yao 目录下，
 * 凭证解析经授权门与 endpoint 绑定后才把值交给 SSH 层。
 */
object YaoServices {
    private val yaoDir by lazy {
        FileSystemWorkspaceIO.defaultRoot().resolve(".yao").also {
            java.nio.file.Files.createDirectories(it)
        }
    }

    /** 内嵌浏览器控制器：界面与 browser_open/browser_text 工具共用。 */
    val browserController: browser.BrowserController by lazy {
        browser.BrowserController(
            store = browser.BrowserStore(yaoDir.resolve("browser.json").toFile()),
            workDir = yaoDir.resolve("browser"),
            downloadDir = java.nio.file.Path.of(
                System.getProperty("user.home"), "Downloads", "Yao",
            ),
        )
    }

    val vaultLock: VaultLock by lazy { VaultLock(yaoDir) }
    val vaultStore: VaultStore by lazy { VaultStore(yaoDir, defaultCipher(yaoDir), vaultLock) }
    val sshHostStore: SshHostStore by lazy { SshHostStore(yaoDir.resolve("ssh-hosts.json").toFile()) }
    val hostKeyStore: HostKeyStore by lazy { HostKeyStore(yaoDir.resolve("known_hosts").toFile()) }

    /**
     * SSH 层取凭证：先按 SSH_AUTH 用途解析（私钥握手），未授权时再按
     * ENV_INJECT 用途解析（环境注入）；两种用途都带目标主机做 endpoint 绑定。
     * 取不到返回 null，调用方报错，不静默降级。
     */
    private val credentialResolver = CredentialResolver { ref, host ->
        val destination = CredentialDestination.Ssh(host.host, host.port, host.user)
        val sshAuth = vaultStore.resolve(ref, CredentialPurpose.SSH_AUTH, destination, caller = "ssh")
        if (sshAuth is VaultResolution.Granted) return@CredentialResolver sshAuth.value
        // 解密失败与不存在/未授权明确区分：直接报错，不按取不到静默处理。
        if (sshAuth is VaultResolution.Undecryptable) {
            throw IllegalStateException(sshAuth.failureMessage())
        }
        val envInject = vaultStore.resolve(ref, CredentialPurpose.ENV_INJECT, destination, caller = "ssh")
        if (envInject is VaultResolution.Undecryptable) {
            throw IllegalStateException(envInject.failureMessage())
        }
        (envInject as? VaultResolution.Granted)?.value
    }

    val sshConnector: SshConnector by lazy {
        SshConnector(
            hostKeyStore = hostKeyStore,
            credentialResolver = credentialResolver,
            hostLookup = sshHostStore::getByName,
        )
    }

    /** 提供商配置存储：.yao/providers.json，密钥只存凭证库引用。 */
    val providerStore: ProviderStore by lazy { ProviderStore(yaoDir.resolve("providers.json")) }
    val providerIconStore: providers.ProviderIconStore by lazy {
        providers.ProviderIconStore(yaoDir.resolve("provider-icons.json"))
    }

    /** 四协议 + 三家订阅提供商注册表（订阅鉴权只用 OAuth 令牌）。 */
    val providerManager: ProviderManager by lazy { buildProviderManager(null, null) }

    private fun buildProviderManager(
        proxy: providers.ProxyConfig?,
        proxyPassword: String?,
    ): ProviderManager {
        val client = providers.providerHttpClient(proxy, proxyPassword)
        return ProviderManager(client).apply {
            registerProvider("codex", CodexSubscriptionProvider(client, oauthTokenProvider))
            registerProvider("gemini_oauth", GeminiSubscriptionProvider(client, oauthTokenProvider))
            registerProvider("grok", GrokSubscriptionProvider(client, oauthTokenProvider))
        }
    }

    // 按有效代理配置缓存注册表：同代理复用连接池，改配置自动换新。
    private val providerManagersByProxy = mutableMapOf<String, ProviderManager>()

    /**
     * 按提供商有效代理取注册表：提供商级代理优先，未设跟随全局，
     * 都未设直连。代理密码经凭证库 LOCAL_USE 授权门解析，取不到显式报错。
     */
    fun providerManagerFor(setting: ProviderSetting): ProviderManager {
        YaoConfig.ensureLoaded()
        val book = providerBook()
        val effective = providers.effectiveProxy(
            book.providerProxies[setting.id.toString()],
            YaoConfig.settings.globalProxy,
        )
        if (!effective.isProxy) {
            // 直连也走缓存键，保证与全局代理切换后行为一致。
            return synchronized(providerManagersByProxy) {
                providerManagersByProxy.getOrPut("direct") { buildProviderManager(effective, null) }
            }
        }
        val password = providers.resolveProxyPassword(effective) { name ->
            val resolution = vaultStore.resolve(
                name, CredentialPurpose.LOCAL_USE, caller = "provider-proxy",
            )
            if (resolution is VaultResolution.Undecryptable) {
                throw IllegalStateException(resolution.failureMessage())
            }
            (resolution as? VaultResolution.Granted)?.value
        }
        val key = listOf(
            effective.mode, effective.host, effective.port.toString(),
            effective.username, password?.hashCode()?.toString() ?: "",
        ).joinToString("|")
        return synchronized(providerManagersByProxy) {
            providerManagersByProxy.getOrPut(key) { buildProviderManager(effective, password) }
        }
    }

    /** tsnet 内嵌尾网节点桥（子进程，默认不启动）。 */
    val tailnetBridge: tailnet.TailnetBridge by lazy {
        tailnet.TailnetBridge(yaoDir, onStatus = { status ->
            if (status.state == tailnet.TailnetState.FAILED) {
                UserWarnings.postOnce("tailnet-failed", "⚠️ ${status.message}")
            }
        })
    }

    /**
     * 启动尾网节点：auth key 经凭证库 LOCAL_USE 解析（留空走登录链接），
     * 桥二进制缺失显式报错并给出构建指引，不静默降级。
     */
    fun startTailnet(webPort: Int) {
        YaoConfig.ensureLoaded()
        val settings = YaoConfig.settings
        val binary = tailnet.resolveTailnetBinary(settings.tailnetBinaryPath, yaoDir)
            ?: error(
                "未找到尾网桥二进制 yao-tailnet：按仓库 tailnet/README.md 构建后" +
                    "放入 .yao/bin/，或在设置里填路径 / 设 YAO_TAILNET_BIN",
            )
        val authKey = if (settings.tailnetAuthKeyRef.isBlank()) {
            ""
        } else {
            providers.resolveProxyPassword(
                providers.ProxyConfig(passwordRef = settings.tailnetAuthKeyRef),
            ) { name ->
                val resolution = vaultStore.resolve(
                    name, CredentialPurpose.LOCAL_USE, caller = "tailnet",
                )
                if (resolution is VaultResolution.Undecryptable) {
                    throw IllegalStateException(resolution.failureMessage())
                }
                (resolution as? VaultResolution.Granted)?.value
            } ?: ""
        }
        tailnetBridge.start(
            binary,
            tailnet.TailnetCommand(
                cmd = "start",
                hostname = settings.tailnetHostname,
                authKey = authKey,
                controlUrl = settings.tailnetControlUrl,
                stateDir = tailnet.tailnetStateDir(yaoDir).absolutePath,
                listenPort = webPort,
                forwardTo = "127.0.0.1:$webPort",
            ),
        )
    }

    /** 代理连通性测试：密码经凭证库解析，失败抛错由 UI 显式展示。 */
    fun testProxy(config: providers.ProxyConfig): String {
        val password = providers.resolveProxyPassword(config) { name ->
            val resolution = vaultStore.resolve(
                name, CredentialPurpose.LOCAL_USE, caller = "provider-proxy-test",
            )
            if (resolution is VaultResolution.Undecryptable) {
                throw IllegalStateException(resolution.failureMessage())
            }
            (resolution as? VaultResolution.Granted)?.value
        }
        return providers.testProxyConnectivity(config, password)
    }

    // 提供商配置缓存：组合层每帧都读，文件未变（mtime 相同）直接复用，
    // 避免每帧读盘解析；保存后 mtime 变化自动失效。
    @Volatile private var cachedBook: ProviderBook? = null
    @Volatile private var cachedBookMtime: Long = -1L

    /** 提供商配置：首次运行以旧设置（网关地址/模型）种子化一个 OpenAI 兼容条目。 */
    fun providerBook(): ProviderBook {
        installKeyRefResolver()
        val bookFile = yaoDir.resolve("providers.json")
        val mtime = runCatching {
            java.nio.file.Files.getLastModifiedTime(bookFile).toMillis()
        }.getOrDefault(-1L)
        cachedBook?.let { if (mtime > 0 && mtime == cachedBookMtime) return it }
        val loaded = loadProviderBook()
        if (mtime > 0) {
            cachedBook = loaded
            cachedBookMtime = mtime
        }
        return loaded
    }

    private fun loadProviderBook(): ProviderBook {
        // 订阅项为内置项：读取时合并补齐（不写盘；用户保存选择/模型时随之落盘）。
        return providerStore.load {
            val setting = ProviderSetting.OpenAI(
                name = "默认网关",
                baseUrl = YaoConfig.baseUrl,
                apiKey = "\$\$YAO_API_KEY",
                models = listOf(providers.defaultChatModel(YaoConfig.modelId)),
            )
            ProviderBook(
                providers = listOf(setting),
                selectedProviderId = setting.id.toString(),
                selectedModelId = YaoConfig.modelId,
            )
        }.withSubscriptionProviders()
    }

    /**
     * 密钥引用解析：`$$凭证名` 经凭证库 HTTP_HEADER 用途授权门解析；
     * YAO_API_KEY 特殊名回退旧密钥文件/环境变量，兼容既有配置。
     */
    private fun installKeyRefResolver() {
        if (ProviderKeyRefs.resolve != null) return
        ProviderKeyRefs.resolve = { name ->
            val resolution = vaultStore.resolve(
                name, CredentialPurpose.HTTP_HEADER, caller = "provider",
            )
            if (resolution is VaultResolution.Undecryptable) {
                // 凭证存在但解不开时不回退旧密钥文件，显式报错区分于不存在。
                throw IllegalStateException(resolution.failureMessage())
            }
            (resolution as? VaultResolution.Granted)?.value ?: if (name == "YAO_API_KEY") {
                UserWarnings.postOnce(
                    "yao-api-key-fallback",
                    "⚠️ 凭证库中未取到 YAO_API_KEY（${resolution.failureMessage()}），" +
                        "已回退到旧密钥文件/环境变量。",
                )
                runCatching { YaoConfig.apiKey() }.getOrNull()
            } else {
                null
            }
        }
    }

    /** 终端 env 注入解析：ENV_INJECT 用途授权门；解密失败显式报错，不按不存在处理。 */
    private fun resolveEnvCredential(name: String): String? {
        val resolution = vaultStore.resolve(name, CredentialPurpose.ENV_INJECT, caller = "terminal")
        if (resolution is VaultResolution.Undecryptable) {
            throw IllegalStateException(resolution.failureMessage())
        }
        return (resolution as? VaultResolution.Granted)?.value
    }

    /** 凭证文件注入器：审计只记凭证名/动作，删除失败显式提示。 */
    private val fileInjector = vault.CredentialFileInjector(
        audit = { name, action -> vaultStore.recordAudit(name, "terminal", action) },
    )

    /** 终端文件注入解析：FILE_INJECT 用途授权门；解密失败显式报错。 */
    private fun resolveFileCredential(name: String, suffix: String): vault.InjectedCredentialFile? {
        val resolution = vaultStore.resolve(name, CredentialPurpose.FILE_INJECT, caller = "terminal")
        if (resolution is VaultResolution.Undecryptable) {
            throw IllegalStateException(resolution.failureMessage())
        }
        val granted = resolution as? VaultResolution.Granted ?: return null
        return fileInjector.inject(name, granted.value, suffix)
    }

    /** MCP 配置存储：.yao/mcp.json，密钥只存凭证库引用。 */
    val mcpStore: McpStore by lazy { McpStore(yaoDir.resolve("mcp.json")) }

    // env 走 ENV_INJECT、headers 走 HTTP_HEADER（带目标 URL 绑定）；不用 MCP_AUTH（无授权门）
    private val mcpCredentialResolver: McpCredentialResolver = { name, purpose, destination ->
        (vaultStore.resolve(name, purpose, destination, caller = "mcp")
            as? VaultResolution.Granted)?.value
    }

    val mcpManager: McpManager by lazy {
        McpManager(mcpStore, mcpCredentialResolver) { workspaceIO().rootPath }
    }

    /** 搜索配置存储：.yao/search.json，密钥只存凭证库引用。 */
    val searchStore: SearchStore by lazy { SearchStore(yaoDir.resolve("search.json")) }

    private val searchCredentialResolver = SearchCredentialResolver { name, destinationUrl ->
        (vaultStore.resolve(
            name,
            CredentialPurpose.HTTP_HEADER,
            destinationUrl?.let { CredentialDestination.Http(it) },
            caller = "search",
        ) as? VaultResolution.Granted)?.value
    }

    /** 媒体生成配置存储：.yao/media.json，密钥只存凭证库引用。 */
    val mediaConfigStore: MediaConfigStore by lazy { MediaConfigStore(yaoDir.resolve("media.json")) }

    /** 媒体任务登记：.yao/media-tasks.json，供进度查询。 */
    val mediaTaskRegistry: MediaTaskRegistry by lazy {
        MediaTaskRegistry(yaoDir.resolve("media-tasks.json"))
    }

    /** 语音配置存储：.yao/speech.json，密钥只存凭证库引用。 */
    val speechStore: SpeechConfigStore by lazy { SpeechConfigStore(yaoDir.resolve("speech.json")) }

    /** OAuth 账号存储：令牌经凭证库加密条目保存。 */
    val oauthStore: OAuthStore by lazy { OAuthStore(vaultStore) }

    /** OAuth 登录/刷新流程（阻塞调用，界面层放 IO 线程）。 */
    val oauthFlow: OAuthFlow by lazy { OAuthFlow() }

    /** 订阅令牌取用：过期自动刷新、失败显式报错、不回退 API key。 */
    val oauthTokenProvider: OAuthTokenProvider by lazy {
        OAuthTokenProvider(oauthStore, oauthFlow)
    }

    /** 语音密钥解析：HTTP_HEADER 用途授权门，解密失败显式报错。 */
    fun resolveSpeechCredential(ref: String): String {
        val name = ref.removePrefix("$$")
        val resolution = vaultStore.resolve(name, CredentialPurpose.HTTP_HEADER, caller = "speech")
        if (resolution is VaultResolution.Undecryptable) {
            throw IllegalStateException(resolution.failureMessage())
        }
        return (resolution as? VaultResolution.Granted)?.value
            ?: throw IllegalStateException("语音凭证 $name 未取到：${resolution.failureMessage()}，请在凭证库新建并授权")
    }

    /** 自定义连接器描述存储：.yao/connectors.json，密钥只存凭证库引用。 */
    val connectorStore: ConnectorStore by lazy { ConnectorStore(yaoDir.resolve("connectors.json")) }

    /** 连接器密钥解析：HTTP_HEADER 用途授权门 + 目标地址绑定，解密失败显式报错。 */
    private fun resolveConnectorCredential(name: String, destinationUrl: String): String? {
        val resolution = vaultStore.resolve(
            name,
            CredentialPurpose.HTTP_HEADER,
            CredentialDestination.Http(destinationUrl),
            caller = "connector",
        )
        if (resolution is VaultResolution.Undecryptable) {
            throw IllegalStateException(resolution.failureMessage())
        }
        return (resolution as? VaultResolution.Granted)?.value
    }

    /** 技能存储：.yao/skills/<名>/SKILL.md；启停走设置 disabledSkills。 */
    val skillStore: SkillStore by lazy {
        SkillStore(yaoDir.resolve("skills")) {
            YaoConfig.ensureLoaded()
            YaoConfig.settings.disabledSkills.toSet()
        }
    }

    /** 长期记忆：.yao/memory.md。 */
    val memoryStore: MemoryStore by lazy { MemoryStore(yaoDir.resolve("memory.md")) }

    /** 系统提示注入：技能清单（名称+描述）+ 记忆封顶摘要；为空返回空串。 */
    fun skillMemoryPrompt(): String =
        runCatching { skillMemorySystemPrompt(skillStore, memoryStore) }.getOrElse { error ->
            UserWarnings.postOnce(
                "skill-memory-prompt-${error.message.hashCode()}",
                "⚠️ 技能/记忆注入失败：${error.message}，本轮按无注入继续。",
            )
            ""
        }

    /**
     * 知识库存储：.yao/kb。嵌入客户端按配置现构造——未配置返回 null
     * （纯关键词 BM25 并明示），密钥经凭证库 HTTP_HEADER 授权门解析。
     */
    val kbStore: KnowledgeBaseStore by lazy {
        KnowledgeBaseStore(yaoDir.resolve("kb")) {
            val config = kbStoreRef.loadEmbeddingConfig()
            if (!config.configured) {
                null
            } else {
                OpenAiEmbeddingClient(config, credentialResolver = { name ->
                    val resolution = vaultStore.resolve(
                        name, CredentialPurpose.HTTP_HEADER, caller = "kb-embedding",
                    )
                    if (resolution is VaultResolution.Undecryptable) {
                        throw IllegalStateException(resolution.failureMessage())
                    }
                    (resolution as? VaultResolution.Granted)?.value
                })
            }
        }
    }

    // kbStore 构造期自引用占位：embeddingClientProvider 在调用时才读配置。
    private val kbStoreRef: KnowledgeBaseStore get() = kbStore

    /**
     * 助手绑定知识库的自动检索注入：关自动注入/未绑定/无命中返回空串；
     * 检索失败显式提示一次并按无注入继续，不静默吞。
     */
    fun kbPrompt(profile: assistant.AssistantProfile?, query: String): String {
        if (profile == null || !profile.kbAutoInject ||
            profile.knowledgeBaseIds.isEmpty()
        ) {
            return ""
        }
        return runCatching {
            kbInjectPrompt(kbStore, profile.knowledgeBaseIds, query, profile.kbInjectMaxChars)
        }.getOrElse { error ->
            UserWarnings.postOnce(
                "kb-inject-${error.message.hashCode()}",
                "⚠️ 知识库检索注入失败：${error.message}，本轮按无注入继续。",
            )
            ""
        }
    }

    /** 工作流存储与调度：.yao/workflows.json，本地调度、错过补跑策略显式。 */
    val workflowStore: WorkflowStore by lazy { WorkflowStore(yaoDir) }

    private val workflowScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * 无人值守执行：跑一轮 agent，声明需审批的工具一律拒绝并显式记录
     * （无人值守只认持久授权，桌面端尚无工具级持久授权登记，不静默放行）。
     */
    val workflowScheduler: WorkflowScheduler by lazy {
        WorkflowScheduler(workflowStore, executor = { workflow ->
            runCatching {
                val book = providerBook()
                val setting = book.selected()
                    ?: error("尚未配置提供商，工作流无法执行")
                val model = book.selectedModel(setting) ?: setting.models.firstOrNull() ?: providers.defaultChatModel(YaoConfig.modelId)
                val hooks = object : AgentHooks {
                    override suspend fun prepareStep(messages: List<UIMessage>) =
                        StepRequest(messages, TextGenerationParams(model = model))

                    override suspend fun decideApproval(
                        tool: UIMessagePart.Tool,
                        declaredApproval: Boolean,
                    ): ToolApprovalState =
                        if (declaredApproval) {
                            ToolApprovalState.Denied(
                                "无人值守执行：工具 ${tool.toolName} 需审批且无持久授权，已拒绝",
                            )
                        } else {
                            tool.approvalState
                        }
                }
                val request = AgentRequest(
                    provider = providerManagerFor(setting).getProviderByType(setting),
                    providerSetting = setting,
                    messages = listOf(
                        UIMessage(
                            role = MessageRole.USER,
                            parts = listOf(UIMessagePart.Text(workflow.prompt)),
                        ),
                    ),
                    tools = extraTools(),
                    stream = true,
                    maxSteps = 8,
                )
                val events = runAgent(request, hooks).toList()
                val final = events.filterIsInstance<AgentEvent.Finished>().lastOrNull()?.message
                final?.parts?.filterIsInstance<UIMessagePart.Text>()
                    ?.joinToString("\n") { it.text }?.take(2000)
                    ?: error("工作流执行无结果消息")
            }
        })
    }

    /** 启动工作流调度（应用启动时调用一次，重复调用无效）。 */
    fun startWorkflowScheduler() = workflowScheduler.start(workflowScope)

    /** 翻译/OCR 配置存储：.yao/small-tools.json，密钥只存凭证引用。 */
    val smallToolsStore: smalltools.SmallToolsStore by lazy {
        smalltools.SmallToolsStore(yaoDir.resolve("small-tools.json"))
    }

    /** 自定义主题存储：.yao/themes.json。 */
    val themeStore: ui.ThemeStore by lazy {
        ui.ThemeStore(yaoDir.resolve("themes.json"))
    }

    private val smallToolClient = smalltools.SmallToolClient()

    /** 小工具自定义服务密钥解析：HTTP_HEADER 授权门，解密失败显式报错。 */
    private fun resolveSmallToolCredential(ref: String): String? {
        if (ref.isBlank()) return null
        val name = ref.removePrefix("$$")
        val resolution = vaultStore.resolve(
            name, CredentialPurpose.HTTP_HEADER, caller = "small-tools",
        )
        if (resolution is VaultResolution.Undecryptable) {
            throw IllegalStateException(resolution.failureMessage())
        }
        return (resolution as? VaultResolution.Granted)?.value
            ?: throw IllegalStateException(
                "凭证 $name 未取到：${resolution.failureMessage()}，请在凭证库新建并授权",
            )
    }

    /**
     * 已配提供商的 OpenAI 兼容端点（地址/模型/密钥）：选中提供商非
     * OpenAI 形态时显式报错指引改自定义服务，不假装可用。
     */
    private fun providerChatEndpoint(modelOverride: String): Triple<String, String, String?> {
        providerBook() // 确保密钥引用解析器已安装
        val setting = providerBook().selected()
            ?: error("尚未配置提供商，请先在「提供商」里新增，或把小工具改自定义服务")
        val openAi = setting as? ProviderSetting.OpenAI
            ?: error(
                "当前提供商 ${setting.name} 不是 OpenAI 兼容形态，翻译/OCR 请在" +
                    "「翻译/OCR」里改自定义服务地址",
            )
        val model = modelOverride.ifBlank {
            providerBook().selectedModel(openAi)?.modelId
                ?: openAi.models.firstOrNull()?.modelId
                ?: YaoConfig.modelId
        }
        val baseUrl = ProviderKeyRefs.expand(openAi.baseUrl).trimEnd('/')
        val apiKey = ProviderKeyRefs.expand(openAi.apiKey)
            .takeIf { it.isNotBlank() && !it.startsWith("$$") }
        return Triple(baseUrl, model, apiKey)
    }

    /** 翻译执行：按配置走已配提供商或自定义服务。 */
    suspend fun translateText(text: String, target: String, source: String): String {
        val config = smallToolsStore.load().translate
        val targetLanguage = target.ifBlank { config.targetLanguage }
        val request = if (config.mode == "custom") {
            smalltools.buildTranslateRequest(
                config.baseUrl, config.model, text, targetLanguage, source,
            ) to resolveSmallToolCredential(config.credentialRef)
        } else {
            val (baseUrl, model, apiKey) = providerChatEndpoint(config.model)
            smalltools.buildTranslateRequest(
                baseUrl, model, text, targetLanguage, source,
            ) to apiKey
        }
        return smallToolClient.execute(request.first, request.second)
    }

    /**
     * OCR 执行：路线判定（本地 tesseract / 云端）后执行，
     * 返回文本与路线说明；本地失败不静默转云端，错误显式抛出。
     */
    suspend fun ocrImage(path: String, languageHint: String): Pair<String, String> {
        val config = smallToolsStore.load().ocr
        val file = File(path)
        require(file.isAbsolute) { "图片路径须为绝对路径: $path" }
        require(file.isFile) { "图片文件不存在: $path" }
        val mime = smalltools.ocrMimeType(file.name)
        require(mime.isNotEmpty()) {
            "不支持的图片类型: ${file.name}（可选 png/jpg/webp/gif/bmp）"
        }
        val tesseract = smalltools.probeTesseract(config.tesseractPath)
        val decision = smalltools.decideOcrRoute(config.mode, tesseract != null)
        val text = when (decision.route) {
            smalltools.OcrRoute.LOCAL -> kotlinx.coroutines.withContext(
                kotlinx.coroutines.Dispatchers.IO,
            ) {
                smalltools.runTesseract(
                    tesseract ?: error("tesseract 探测结果已失效，请重试"),
                    file,
                    config.tesseractLanguages,
                )
            }
            smalltools.OcrRoute.CLOUD -> {
                val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    file.readBytes()
                }
                val request = if (config.cloudMode == "custom") {
                    smalltools.buildOcrRequest(
                        config.baseUrl, config.model, bytes, mime, languageHint,
                    ) to resolveSmallToolCredential(config.credentialRef)
                } else {
                    val (baseUrl, model, apiKey) = providerChatEndpoint(config.model)
                    smalltools.buildOcrRequest(
                        baseUrl, model, bytes, mime, languageHint,
                    ) to apiKey
                }
                smallToolClient.execute(request.first, request.second)
            }
        }
        return text to decision.reason
    }

    /** 助手档案存储：.yao/assistants.json，无密钥字段。 */
    val assistantStore: assistant.AssistantStore by lazy {
        assistant.AssistantStore(yaoDir.resolve("assistants.json"))
    }

    private val autoBackupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val autoBackupStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 定时自动备份调度：启动时查一次，之后每小时查一次；周期/目录/
     * 保留份数每轮现读设置，改设置不用重启。成功更新上次时间落盘，
     * 失败由 AutoBackup 显式提示且不更新时间（下轮重试）。
     */
    fun startAutoBackup() {
        if (!autoBackupStarted.compareAndSet(false, true)) return
        autoBackupScope.launch {
            while (true) {
                runCatching { checkAutoBackupOnce() }
                    .onFailure { error ->
                        UserWarnings.post("⚠️ 自动备份检查失败: ${error.message}")
                    }
                kotlinx.coroutines.delay(60L * 60 * 1000)
            }
        }
    }

    /** 单轮检查（调度循环与单测共用口径）：到期才备份。 */
    fun checkAutoBackupOnce(now: Long = System.currentTimeMillis()): backup.AutoBackupResult {
        YaoConfig.ensureLoaded()
        val settings = YaoConfig.settings
        val result = backup.AutoBackup.runIfDue(
            workspaceRoot = FileSystemWorkspaceIO.defaultRoot(),
            mode = backup.AutoBackupMode.fromKey(settings.autoBackupMode),
            lastSuccessAt = settings.lastAutoBackupAt,
            keep = settings.autoBackupKeep,
            configuredDir = settings.autoBackupDir,
            includeWorkspace = settings.autoBackupIncludeWorkspace,
            now = now,
        )
        if (result.ran && result.error == null) {
            // 以当前设置再读一遍合并，避免覆盖检查期间 UI 改的其他字段。
            YaoConfig.updateSettings(
                YaoConfig.settings.copy(lastAutoBackupAt = now),
            )
        }
        return result
    }

    /**
     * 生成 SSH 密钥后的公钥部署：经既有 SSH 连接把公钥行幂等追加到
     * 远端 ~/.ssh/authorized_keys（已存在不重复加），并记 deploy_key 审计。
     * 调用方（vault_generate）以本次审批为 deploy_key 授权，部署后撤销临时授权。
     */
    private val publicKeyDeployer: vault.PublicKeyDeployer = { hostName, credentialName, publicKeyLine ->
        val host = sshHostStore.getByName(hostName)
            ?: error("SSH host not found: $hostName")
        require(!host.platform.equals("WINDOWS", ignoreCase = true)) {
            "public key deployment to authorized_keys is not supported for WINDOWS hosts"
        }
        val quoted = "'" + publicKeyLine.replace("'", "'\\''") + "'"
        val command = "mkdir -p ~/.ssh && chmod 700 ~/.ssh && touch ~/.ssh/authorized_keys && " +
            "chmod 600 ~/.ssh/authorized_keys && " +
            "(grep -qxF $quoted ~/.ssh/authorized_keys || echo $quoted >> ~/.ssh/authorized_keys) && " +
            "echo deployed"
        val result = sshConnector.exec(host, command, timeoutSeconds = 60)
        check(result.exitCode == 0) {
            "deploy to $hostName failed (exit ${result.exitCode}): ${result.stderr.take(200)}"
        }
        vaultStore.recordAudit(credentialName, "ai-tool-generate", "deploy_key")
        "public key deployed to $hostName (~/.ssh/authorized_keys)"
    }

    /**
     * 子代理调度器：并发上限现读设置；执行器跑独立上下文 agent 循环，
     * 工具子集经 resolveSubagentTools 解析（排除派发工具与助手停用项），
     * 审批走界面层挂入的同一审批门；无门接线时需审批工具显式拒绝。
     */
    val subagentManager: subagent.SubagentManager by lazy {
        subagent.SubagentManager(
            maxConcurrent = {
                YaoConfig.ensureLoaded()
                YaoConfig.settings.subagentMaxConcurrent
            },
            runner = subagent.SubagentRunner { task, onProgress ->
                val book = providerBook()
                val setting = book.selected()
                    ?: error("尚未配置提供商，子代理无法执行")
                val model = book.selectedModel(setting)
                    ?: setting.models.firstOrNull()
                    ?: providers.defaultChatModel(YaoConfig.modelId)
                val tools = subagent.resolveSubagentTools(
                    loadAgentTools(), task.requestedTools, subagentManager.toolEnabled,
                )
                val hooks = object : AgentHooks {
                    override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                        val system = UIMessage(
                            role = MessageRole.SYSTEM,
                            parts = listOf(
                                UIMessagePart.Text(
                                    uiText("你是子代理，只处理被派发的子任务，独立上下文。") +
                                        uiText("完成后给出简洁结论与关键证据；") +
                                        uiText("不要向用户提问，信息不足时说明缺口。") +
                                        skillMemoryPrompt(),
                                ),
                            ),
                        )
                        val rest = messages.filterNot { it.role == MessageRole.SYSTEM }
                        return StepRequest(
                            listOf(system) + rest,
                            TextGenerationParams(model = model),
                        )
                    }

                    override suspend fun decideApproval(
                        tool: UIMessagePart.Tool,
                        declaredApproval: Boolean,
                    ): ToolApprovalState {
                        val decider = subagentManager.approvalDecider
                        if (decider != null) return decider(tool, declaredApproval)
                        // 无审批门（无头/无人值守）：需审批工具显式拒绝，不绕过
                        return if (declaredApproval) {
                            ToolApprovalState.Denied(
                                "子代理无人值守：工具 ${tool.toolName} 需审批且无审批门接线，已拒绝",
                            )
                        } else {
                            tool.approvalState
                        }
                    }
                }
                val request = AgentRequest(
                    provider = providerManagerFor(setting).getProviderByType(setting),
                    providerSetting = setting,
                    messages = listOf(
                        UIMessage(
                            role = MessageRole.USER,
                            parts = listOf(UIMessagePart.Text(task.prompt)),
                        ),
                    ),
                    tools = tools,
                    stream = true,
                    maxSteps = 8,
                )
                var finalMessage: UIMessage? = null
                runAgent(request, hooks).collect { event ->
                    when (event) {
                        is AgentEvent.MessageUpdated -> {
                            val toolParts = event.message.parts
                                .filterIsInstance<UIMessagePart.Tool>()
                            val done = toolParts.count { it.isExecuted }
                            val last = toolParts.lastOrNull()?.toolName
                            onProgress(
                                if (last == null) "生成中"
                                else "工具 $done/${toolParts.size} · $last",
                            )
                        }
                        is AgentEvent.Finished -> finalMessage = event.message
                        is AgentEvent.Retrying -> onProgress("重试中")
                    }
                }
                finalMessage?.parts?.filterIsInstance<UIMessagePart.Text>()
                    ?.joinToString("\n") { it.text }?.takeIf { it.isNotBlank() }
                    ?: error("子代理执行无结果消息")
            },
        )
    }

    /** 全部桌面工具集；写操作审批由工具自身 needsApproval 声明。 */
    fun extraTools() = createSshTools(sshHostStore, sshConnector) +
        createVaultTools(vaultStore, vaultLock, deployer = publicKeyDeployer) +
        createTerminalTool(
            workspaceIO(),
            restrictedMode = {
                YaoConfig.ensureLoaded()
                YaoConfig.settings.restrictedMode
            },
            envResolver = ::resolveEnvCredential,
            fileResolver = ::resolveFileCredential,
            terminalConfig = {
                YaoConfig.ensureLoaded()
                YaoConfig.settings.let {
                    TerminalConfig(
                        shell = it.terminalShell, wslDistro = it.terminalWslDistro,
                        args = it.terminalArgs, cwd = it.terminalCwd, envText = it.terminalEnv,
                    )
                }
            },
        ).let { listOf(it) } +
        createFileTools(workspaceIO()) +
        createMcpTools(mcpManager) +
        createSearchTools(searchStore, searchCredentialResolver) +
        createMediaTools(
            workspaceIO(),
            mediaConfigStore,
            credentialResolver = { name ->
                (vaultStore.resolve(name, CredentialPurpose.HTTP_HEADER, caller = "media")
                    as? VaultResolution.Granted)?.value
            },
            registry = mediaTaskRegistry,
        ) +
        createWorkflowTools(workflowStore, runNow = { workflow ->
            workflowScheduler.runNow(workflow.id)
                ?: error("工作流不存在: ${workflow.id}")
        }) +
        llama.LlamaServices.tools(loadProviderBook = { providerBook() }, saveProviderBook = { providerStore.save(it) }) +
        createComputerTools(
            enabled = {
                YaoConfig.ensureLoaded()
                YaoConfig.settings.computerControlEnabled
            },
            screenshotDir = yaoDir.resolve("screenshots"),
        ) +
        createConnectorTools(connectorStore, ::resolveConnectorCredential) +
        createSkillMemoryTools(skillStore, memoryStore) +
        createKbTools(kbStore) +
        providers.createProviderIconTools(providerIconStore) +
        subagent.createSubagentTools(subagentManager) +
        smalltools.createSmallTools(
            translate = { text, target, source -> translateText(text, target, source) },
            ocr = { path, language -> ocrImage(path, language) },
        ) +
        browser.createBrowserTools(
            enabled = {
                YaoConfig.ensureLoaded()
                YaoConfig.settings.cdpEnabled
            },
            port = {
                YaoConfig.ensureLoaded()
                YaoConfig.settings.cdpPort
            },
            controller = browserController,
        )
}
