import ui.uiText
import ui.uiTextFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import oauth.OAuthProvider
import providers.subscriptionProvider
import speech.DesktopRecorder
import speech.playAudio
import speech.synthesizeSpeech
import speech.transcribeFile
import workflow.CronExpr
import workflow.DesktopWorkflow
import workflow.MissedPolicy
import java.nio.file.Files
import java.util.UUID

/** 朗读一段文本：合成后桌面播放，失败抛错由调用方显式展示。 */
suspend fun readAloud(text: String) {
    val settings = YaoServices.speechStore.load()
    val key = if (settings.tts.provider == "system") "" else YaoServices.resolveSpeechCredential(settings.tts.credentialRef)
    val audio = synthesizeSpeech(settings.tts, text.take(4000), key)
    withContext(Dispatchers.IO) { playAudio(audio) }
}

@Composable
fun SpeechDialog(onDismiss: () -> Unit, onTranscribed: (String) -> Unit) {
    val initial = remember { YaoServices.speechStore.load() }
    var ttsProvider by remember { mutableStateOf(initial.tts.provider) }
    var ttsBase by remember { mutableStateOf(initial.tts.baseUrl) }
    var ttsModel by remember { mutableStateOf(initial.tts.model) }
    var ttsVoice by remember { mutableStateOf(initial.tts.voice) }
    var ttsRef by remember { mutableStateOf(initial.tts.credentialRef) }
    var asrProvider by remember { mutableStateOf(initial.asr.provider) }
    var asrBase by remember { mutableStateOf(initial.asr.baseUrl) }
    var asrModel by remember { mutableStateOf(initial.asr.model) }
    var asrRef by remember { mutableStateOf(initial.asr.credentialRef) }
    var autoRead by remember { mutableStateOf(initial.autoReadAloud) }
    var status by remember { mutableStateOf("") }
    var recording by remember { mutableStateOf(false) }
    val recorder = remember { DesktopRecorder() }
    val scope = rememberCoroutineScope()

    fun current() = initial.copy(
        tts = initial.tts.copy(
            provider = ttsProvider, baseUrl = ttsBase, model = ttsModel,
            voice = ttsVoice, credentialRef = ttsRef,
        ),
        asr = initial.asr.copy(
            provider = asrProvider, baseUrl = asrBase, model = asrModel,
            credentialRef = asrRef,
        ),
        autoReadAloud = autoRead,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("语音（TTS / ASR）")) },
        text = {
            Column(
                Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(uiText("TTS provider（openai/groq/xai/gemini/minimax/elevenlabs/fish/step/qwen/deepseek/mimo/volcengine/system/custom 已接，custom 为 OpenAI 兼容自定义地址）"))
                OutlinedTextField(ttsProvider, { ttsProvider = it }, label = { Text(uiText("TTS provider")) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(ttsBase, { ttsBase = it }, label = { Text(uiText("TTS 地址")) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(ttsModel, { ttsModel = it }, label = { Text(uiText("TTS 模型")) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(ttsVoice, { ttsVoice = it }, label = { Text(uiText("音色")) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(ttsRef, { ttsRef = it }, label = { Text(uiText("TTS 凭证引用（\$\$名称）")) }, modifier = Modifier.fillMaxWidth())
                Row {
                    Checkbox(autoRead, { autoRead = it })
                    Text(uiText("回复完成后自动朗读"), Modifier.padding(top = 12.dp))
                }
                OutlinedButton(onClick = {
                    scope.launch {
                        status = runCatching {
                            YaoServices.speechStore.save(current())
                            readAloud("你好，这是 Yao 桌面版语音测试。")
                            "朗读完成"
                        }.getOrElse { "朗读失败: ${it.message}" }
                    }
                }) { Text(uiText("测试朗读")) }
                Text(uiText("ASR provider（openai/groq/deepseek/mimo/step 文件转写、openai_realtime/dashscope/volcengine 实时流式、custom OpenAI 兼容自定义地址已接；本地模型 ASR 未做）"))
                OutlinedTextField(asrProvider, { asrProvider = it }, label = { Text(uiText("ASR provider")) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(asrBase, { asrBase = it }, label = { Text(uiText("ASR 地址")) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(asrModel, { asrModel = it }, label = { Text(uiText("ASR 模型")) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(asrRef, { asrRef = it }, label = { Text(uiText("ASR 凭证引用（\$\$名称）")) }, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = {
                    if (!recording) {
                        runCatching { recorder.start() }
                            .onSuccess { recording = true; status = "录音中，再点一次停止并转写" }
                            .onFailure { status = "录音启动失败: ${it.message}" }
                    } else {
                        recording = false
                        scope.launch {
                            status = runCatching {
                                YaoServices.speechStore.save(current())
                                val wav = withContext(Dispatchers.IO) { recorder.stop() }
                                val tmp = Files.createTempFile("yao-asr-", ".wav")
                                try {
                                    Files.write(tmp, wav)
                                    val settings = YaoServices.speechStore.load()
                                    val key = YaoServices.resolveSpeechCredential(settings.asr.credentialRef)
                                    val text = transcribeFile(settings.asr, tmp, key)
                                    onTranscribed(text)
                                    "转写完成，已填入输入框"
                                } finally {
                                    Files.deleteIfExists(tmp)
                                }
                            }.getOrElse { "转写失败: ${it.message}" }
                        }
                    }
                }) { Text(if (recording) uiText("停止录音并转写") else uiText("录音转写")) }
                if (status.isNotBlank()) Text(status)
            }
        },
        confirmButton = {
            Button(onClick = {
                runCatching { YaoServices.speechStore.save(current()) }
                    .onSuccess { onDismiss() }
                    .onFailure { status = "保存失败: ${it.message}" }
            }) { Text(uiText("保存")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("关闭")) } },
    )
}

@Composable
fun OAuthDialog(onDismiss: () -> Unit) {
    var status by remember { mutableStateOf("") }
    var version by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val flow = remember { YaoServices.oauthFlow }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("OAuth 登录（Codex / Gemini / Grok）")) },
        text = {
            Column(
                Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    uiText("授权页只在本机系统浏览器打开；令牌经凭证库加密保存。") +
                        uiText("订阅模型只用 OAuth 令牌请求，过期自动刷新，") +
                        uiText("刷新失败显式报错，不会改用 API key。"),
                )
                OAuthProvider.entries.forEach { provider ->
                    val info = remember(version) {
                        YaoServices.oauthStore.list().firstOrNull { it.provider == provider }
                    }
                    val setting = remember(version) {
                        YaoServices.providerBook().providers.firstOrNull {
                            it.subscriptionProvider() == provider
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            uiTextFormat("{0}：", provider.name) + if (info == null) {
                                "未登录（订阅模型不可用，请先登录）"
                            } else {
                                "已登录 ${info.accountLabel.ifBlank { "（无账号标签）" }}" +
                                    if (info.expiresAtMillis > 0) {
                                        "，令牌过期时间 " +
                                            java.time.Instant.ofEpochMilli(info.expiresAtMillis)
                                    } else {
                                        "，令牌有效期未知（请求前自动刷新）"
                                    }
                            },
                        )
                        Text(
                            if (info == null) {
                                "订阅模型：登录后拉取清单"
                            } else if (setting == null || setting.models.isEmpty()) {
                                "订阅模型：尚未拉取，点击「拉取模型」"
                            } else {
                                "订阅模型（${setting.models.size}）：" +
                                    setting.models.take(8).joinToString("、") { it.modelId } +
                                    if (setting.models.size > 8) " 等" else ""
                            },
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            OutlinedButton(onClick = {
                                status = "${provider.name} 登录中，等待浏览器授权…"
                                scope.launch {
                                    status = runCatching {
                                        val account = withContext(Dispatchers.IO) {
                                            if (provider == OAuthProvider.GROK) {
                                                flow.loginWithDeviceCode(
                                                    onBrowserOpenFailed = { url, _ ->
                                                        status = "浏览器打开失败，请手动打开: $url"
                                                    },
                                                )
                                            } else {
                                                flow.loginWithBrowser(
                                                    provider,
                                                    onBrowserOpenFailed = { url, _ ->
                                                        status = "浏览器打开失败，请手动打开: $url"
                                                    },
                                                )
                                            }
                                        }
                                        YaoServices.oauthStore.save(account)
                                        YaoServices.oauthStore.grantSession(provider)
                                        version++
                                        "${provider.name} 登录成功，可拉取订阅模型"
                                    }.getOrElse { "${provider.name} 登录失败: ${it.message}" }
                                }
                            }) { Text(if (info == null) uiText("登录") else uiText("重新登录")) }
                            if (info != null) {
                                OutlinedButton(onClick = {
                                    // 会话授权在内存中，重启后失效：显式重新授予，
                                    // 不要求重新走浏览器登录。
                                    runCatching { YaoServices.oauthStore.grantSession(provider) }
                                        .onSuccess {
                                            status = "${provider.name} 已重新授权（7 天）"
                                        }
                                        .onFailure { status = "重新授权失败: ${it.message}" }
                                }) { Text(uiText("重新授权")) }
                                OutlinedButton(onClick = {
                                    status = "${provider.name} 拉取订阅模型中…"
                                    scope.launch {
                                        status = runCatching {
                                            val book = YaoServices.providerBook()
                                            val target = book.providers.firstOrNull {
                                                it.subscriptionProvider() == provider
                                            } ?: error("未找到 ${provider.name} 订阅提供商条目")
                                            val models = withContext(Dispatchers.IO) {
                                                YaoServices.providerManagerFor(target)
                                                    .getProviderByType(target)
                                                    .listModels(target)
                                            }
                                            check(models.isNotEmpty()) { "服务端未返回可用模型" }
                                            val updated = target.copyProvider(models = models)
                                            YaoServices.providerStore.save(
                                                book.copy(
                                                    providers = book.providers.map {
                                                        if (it.id == target.id) updated else it
                                                    },
                                                ),
                                            )
                                            version++
                                            "${provider.name} 已拉取 ${models.size} 个订阅模型，" +
                                                "可在顶部模型菜单选择"
                                        }.getOrElse {
                                            "${provider.name} 拉取模型失败: ${it.message}"
                                        }
                                    }
                                }) { Text(uiText("拉取模型")) }
                                TextButton(onClick = {
                                    runCatching {
                                        YaoServices.oauthStore.revokeSession(provider)
                                        YaoServices.oauthStore.delete(provider)
                                    }.onSuccess { version++; status = "${provider.name} 已退出" }
                                        .onFailure { status = "退出失败: ${it.message}" }
                                }) { Text(uiText("退出")) }
                            }
                        }
                    }
                }
                if (status.isNotBlank()) Text(status)
            }
        },
        confirmButton = { Button(onClick = onDismiss) { Text(uiText("关闭")) } },
    )
}

@Composable
fun WorkflowDialog(onDismiss: () -> Unit) {
    var version by remember { mutableStateOf(0) }
    var name by remember { mutableStateOf("") }
    var cron by remember { mutableStateOf("0 9 * * *") }
    var prompt by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val workflows = remember(version) { YaoServices.workflowStore.list() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("定时工作流")) },
        text = {
            Column(
                Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(uiText("本地调度；错过默认补跑一次。无人值守时需审批的工具一律拒绝并记录。"))
                workflows.forEach { workflow ->
                    val last = YaoServices.workflowStore.listRuns(workflow.id, limit = 1).firstOrNull()
                    Column {
                        Text(uiTextFormat("{0} · {1} · {2}", workflow.name, workflow.cron, if (workflow.enabled) "启用" else "停用"))
                        Text(
                            uiTextFormat("最近运行：{0}", last?.let { "${it.status} ${it.detail.take(80)}" } ?: "无"),
                        )
                        Row {
                            TextButton(onClick = {
                                scope.launch {
                                    status = runCatching {
                                        val record = YaoServices.workflowScheduler.runNow(workflow.id)
                                        version++
                                        "运行结果：${record?.status} ${record?.detail?.take(120)}"
                                    }.getOrElse { "运行失败: ${it.message}" }
                                }
                            }) { Text(uiText("立即运行")) }
                            TextButton(onClick = {
                                YaoServices.workflowStore.save(
                                    workflow.copy(enabled = !workflow.enabled),
                                )
                                version++
                            }) { Text(if (workflow.enabled) uiText("停用") else uiText("启用")) }
                            TextButton(onClick = {
                                YaoServices.workflowStore.delete(workflow.id); version++
                            }) { Text(uiText("删除")) }
                        }
                    }
                }
                OutlinedTextField(name, { name = it }, label = { Text(uiText("名称")) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(cron, { cron = it }, label = { Text(uiText("Cron（分 时 日 月 周）")) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(prompt, { prompt = it }, label = { Text(uiText("到点执行的提示词")) }, modifier = Modifier.fillMaxWidth())
                if (status.isNotBlank()) Text(status)
            }
        },
        confirmButton = {
            Button(onClick = {
                status = runCatching {
                    require(name.isNotBlank()) { "名称不能为空" }
                    require(prompt.isNotBlank()) { "提示词不能为空" }
                    val expr = CronExpr.parse(cron)
                    val now = java.time.LocalDateTime.now()
                    YaoServices.workflowStore.save(
                        DesktopWorkflow(
                            id = UUID.randomUUID().toString(),
                            name = name.trim(),
                            enabled = true,
                            cron = cron.trim(),
                            prompt = prompt.trim(),
                            missedPolicy = MissedPolicy.RUN_ONCE,
                            nextRunAtMillis = workflow.localDateTimeToEpochMillis(
                                expr.nextFire(now),
                            ),
                            createdAtMillis = System.currentTimeMillis(),
                        ),
                    )
                    version++
                    "已创建"
                }.getOrElse { "创建失败: ${it.message}" }
            }) { Text(uiText("新建")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("关闭")) } },
    )
}
