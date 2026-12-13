import ui.uiText
import ui.uiTextFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ssh.SshHost
import vault.CredentialPurpose

/** SSH 主机管理最小版：列表 / 新增 / 删除 / 测试连接。密码与私钥只进存储，不回显。 */
@Composable
fun SshHostsDialog(onDismiss: () -> Unit) {
    val store = YaoServices.sshHostStore
    val hosts = remember { mutableStateListOf<SshHost>().apply { addAll(store.list()) } }
    var name by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("22") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var vaultRef by remember { mutableStateOf("") }
    var jumpHost by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    fun refresh() {
        hosts.clear()
        hosts.addAll(store.list())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("SSH 主机")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LazyColumn(modifier = Modifier.heightIn(max = 180.dp)) {
                    items(hosts, key = { it.id }) { h ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                uiTextFormat("{0}  {1}@{2}:{3}", h.displayTitle(), h.user, h.host, h.port) +
                                    (h.jumpHost?.let { "  经 $it" } ?: ""),
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                message = "连接 ${h.name} 中…"
                                scope.launch {
                                    message = runCatching {
                                        val (_, info) = withContext(Dispatchers.IO) {
                                            YaoServices.sshConnector.connect(h)
                                        }
                                        "连接成功：${h.name}" +
                                            (if (info.newlyTrustedHostKey) "（首次信任主机密钥）" else "") +
                                            (if (info.warnings.isNotEmpty()) {
                                                "\n" + info.warnings.joinToString("\n")
                                            } else {
                                                ""
                                            })
                                    }.getOrElse { "连接失败：${it.message?.take(200)}" }
                                }
                            }) { Text(uiText("测试")) }
                            TextButton(onClick = {
                                store.deleteByName(h.name)
                                refresh()
                            }) { Text(uiText("删")) }
                        }
                    }
                }
                OutlinedTextField(name, { name = it }, label = { Text(uiText("名称")) }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(host, { host = it }, label = { Text(uiText("主机")) }, singleLine = true, modifier = Modifier.weight(2f))
                    OutlinedTextField(port, { port = it }, label = { Text(uiText("端口")) }, singleLine = true, modifier = Modifier.weight(1f))
                }
                OutlinedTextField(user, { user = it }, label = { Text(uiText("用户")) }, singleLine = true)
                OutlinedTextField(password, { password = it }, label = { Text(uiText("密码（可空）")) }, singleLine = true)
                OutlinedTextField(vaultRef, { vaultRef = it }, label = { Text(uiText("凭证库私钥引用名（可空）")) }, singleLine = true)
                OutlinedTextField(jumpHost, { jumpHost = it }, label = { Text(uiText("跳板主机名（可空）")) }, singleLine = true)
                if (message.isNotEmpty()) Text(message)
            }
        },
        confirmButton = {
            Button(onClick = {
                message = runCatching {
                    store.save(
                        SshHost(
                            name = name.trim(),
                            host = host.trim(),
                            port = port.trim().toIntOrNull() ?: error("端口无效"),
                            user = user.trim(),
                            password = password.ifEmpty { null },
                            vaultCredentialRef = vaultRef.trim().ifEmpty { null },
                            jumpHost = jumpHost.trim().ifEmpty { null },
                            createdAtMs = System.currentTimeMillis(),
                        )
                    )
                    password = ""
                    refresh()
                    "已保存"
                }.getOrElse { "保存失败：${it.message?.take(200)}" }
            }) { Text(uiText("保存主机")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("关闭")) } },
    )
}

/** 凭证库管理最小版：列表（脱敏）/ 新建 / 删除 / 会话授权查看与授予。值只进不出，不回显。 */
@Composable
fun VaultDialog(onDismiss: () -> Unit) {
    val store = YaoServices.vaultStore
    val lock = YaoServices.vaultLock
    var version by remember { mutableStateOf(0) }
    val items = remember(version) { store.list() }
    var name by remember { mutableStateOf("") }
    var value by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var endpoint by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("凭证库")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    when {
                        !lock.hasPin() -> "未设 PIN（授权门照常）"
                        lock.isUnlocked() -> "已解锁"
                        else -> "已锁定，输入 PIN 解锁"
                    }
                )
                if (lock.hasPin() && !lock.isUnlocked()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(pin, { pin = it }, label = { Text(uiText("PIN")) }, singleLine = true, modifier = Modifier.weight(1f))
                        Button(onClick = {
                            message = if (lock.unlock(pin)) "已解锁" else "PIN 不对"
                            pin = ""
                            version++
                        }) { Text(uiText("解锁")) }
                    }
                }
                LazyColumn(modifier = Modifier.heightIn(max = 180.dp)) {
                    items(items, key = { it.name }) { info ->
                        val authorized = CredentialPurpose.entries
                            .filter { it.requiresAuthorization && lock.isAuthorized(it, info.name) }
                            .joinToString(",") { it.action }
                        Row(modifier = Modifier.fillMaxWidth()) {
                          Column(modifier = Modifier.weight(1f)) {
                            Text(
                                uiTextFormat("{0}  {1}  长度 {2}", info.name, info.type, info.valueLength) +
                                    uiTextFormat("  注入:{0}", vault.injectionModes(info.type).joinToString("/")) +
                                    if (authorized.isNotEmpty()) uiTextFormat("  已授权:{0}", authorized) else uiText(""),
                            )
                            val metaLine = listOfNotNull(
                                info.meta["subject"]?.let { "主体 $it" },
                                info.meta["issuer"]?.let { "颁发 $it" },
                                info.meta["san"]?.let { "SAN $it" },
                                info.meta["not_after"]?.toLongOrNull()?.let {
                                    "到期 ${java.time.Instant.ofEpochMilli(it)}"
                                },
                                info.meta["key_algorithm"]?.let { alg ->
                                    "算法 $alg" + (info.meta["key_bits"]?.let { " $it 位" } ?: "")
                                },
                                info.meta["fingerprint_sha256"]?.let { "指纹 ${it.take(24)}…" },
                                info.meta["current_context"]?.let { "上下文 $it" },
                                info.meta["provider"]?.let { "云 $it" },
                                vault.certExpiryWarning(info),
                            ).joinToString("  ")
                            if (metaLine.isNotBlank()) {
                                Text(metaLine)
                            }
                          }
                            TextButton(onClick = {
                                CredentialPurpose.entries.filter { it.requiresAuthorization }
                                    .forEach { lock.grant(it, info.name) }
                                message = "已授予 ${info.name} 全部用途 30 分钟"
                                version++
                            }) { Text(uiText("授权")) }
                            TextButton(onClick = {
                                store.delete(info.name)
                                version++
                            }) { Text(uiText("删")) }
                        }
                    }
                }
                OutlinedTextField(name, { name = it }, label = { Text(uiText("名称（如 MY_API_KEY）")) }, singleLine = true)
                OutlinedTextField(value, { value = it }, label = { Text(uiText("值")) }, singleLine = true)
                OutlinedTextField(description, { description = it }, label = { Text(uiText("描述（可空）")) }, singleLine = true)
                OutlinedTextField(endpoint, { endpoint = it }, label = { Text(uiText("绑定 endpoint（可空）")) }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(pin, { pin = it }, label = { Text(uiText("设置 PIN（可空）")) }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = {
                        message = runCatching {
                            lock.setPin(pin)
                            pin = ""
                            version++
                            "PIN 已设置"
                        }.getOrElse { "设置失败：${it.message?.take(120)}" }
                    }) { Text(uiText("设 PIN")) }
                }
                if (message.isNotEmpty()) Text(message)
            }
        },
        confirmButton = {
            Button(onClick = {
                message = runCatching {
                    store.create(
                        name = name.trim(),
                        value = value,
                        description = description.trim(),
                        meta = if (endpoint.isBlank()) emptyMap() else mapOf("endpoint" to endpoint.trim()),
                    )
                    value = ""
                    version++
                    "已保存"
                }.getOrElse { "保存失败：${it.message?.take(200)}" }
            }) { Text(uiText("保存凭证")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("关闭")) } },
    )
}

/** 提供商管理最小版：列表 / 新增（四协议）/ 删除 / 切换当前提供商与模型 / 拉取模型列表。密钥只填凭证库引用。 */
@Composable
fun ProvidersDialog(onDismiss: () -> Unit) {
    val store = YaoServices.providerStore
    var book by remember { mutableStateOf(YaoServices.providerBook()) }
    var protocol by remember { mutableStateOf("openai") }
    var name by remember { mutableStateOf("") }
    var baseUrl by remember { mutableStateOf("https://api.openai.com/v1") }
    var apiKeyRef by remember { mutableStateOf("") }
    var modelId by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    fun save(newBook: providers.ProviderBook) {
        try {
            store.save(newBook)
            book = newBook
            message = "已保存"
        } catch (e: Exception) {
            message = e.message ?: "保存失败"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("提供商")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LazyColumn(modifier = Modifier.heightIn(max = 220.dp)) {
                    items(book.providers, key = { it.id.toString() }) { setting ->
                        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Row(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    uiTextFormat("{0}（{1}）", setting.name, setting.providerKey) +
                                        if (setting.id.toString() == book.selectedProviderId) uiText(" · 当前") else uiText(""),
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = {
                                    save(
                                        book.copy(
                                            selectedProviderId = setting.id.toString(),
                                            selectedModelId = setting.models.firstOrNull()?.modelId ?: "",
                                        ),
                                    )
                                }) { Text(uiText("选用")) }
                                TextButton(onClick = {
                                    message = "拉取模型中…"
                                    scope.launch {
                                        message = runCatching {
                                            val models = withContext(Dispatchers.IO) {
                                                YaoServices.providerManagerFor(setting)
                                                    .getProviderByType(setting)
                                                    .listModels(setting)
                                            }
                                            if (models.isEmpty()) {
                                                "未拉到模型（检查地址/密钥授权）"
                                            } else {
                                                val updated = setting.copyProvider(models = models)
                                                save(
                                                    book.copy(
                                                        providers = book.providers.map {
                                                            if (it.id == setting.id) updated else it
                                                        },
                                                    ),
                                                )
                                                "已拉取 ${models.size} 个模型"
                                            }
                                        }.getOrElse { "拉取失败：${it.message?.take(160)}" }
                                    }
                                }) { Text(uiText("拉模型")) }
                                TextButton(onClick = {
                                    save(book.copy(providers = book.providers.filter { it.id != setting.id }))
                                }) { Text(uiText("删")) }
                            }
                            if (setting.models.isNotEmpty()) {
                                Row(modifier = Modifier.fillMaxWidth()) {
                                    setting.models.take(6).forEach { model ->
                                        TextButton(onClick = {
                                            save(
                                                book.copy(
                                                    selectedProviderId = setting.id.toString(),
                                                    selectedModelId = model.modelId,
                                                ),
                                            )
                                        }) {
                                            Text(
                                                model.modelId.take(24) +
                                                    if (model.modelId == book.selectedModelId &&
                                                        setting.id.toString() == book.selectedProviderId
                                                    ) {
                                                        " ✓"
                                                    } else {
                                                        ""
                                                    },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                val selectedSetting = book.providers.firstOrNull {
                    it.id.toString() == book.selectedProviderId
                }
                if (selectedSetting != null) {
                    ProxyEditor(
                        title = "当前提供商代理（${selectedSetting.name}）",
                        initial = book.providerProxies[selectedSetting.id.toString()]
                            ?: providers.ProxyConfig(),
                        allowInherit = true,
                        onSave = { cfg ->
                            save(
                                book.copy(
                                    providerProxies = book.providerProxies +
                                        (selectedSetting.id.toString() to cfg),
                                ),
                            )
                            "已保存：${cfg.summary()}"
                        },
                        onTest = { cfg ->
                            YaoServices.testProxy(
                                providers.effectiveProxy(cfg, YaoConfig.settings.globalProxy),
                            )
                        },
                    )
                }
                ProxyEditor(
                    title = "全局代理（提供商未单独设置时跟随）",
                    initial = YaoConfig.settings.globalProxy,
                    allowInherit = false,
                    onSave = { cfg ->
                        YaoConfig.updateSettings(YaoConfig.settings.copy(globalProxy = cfg))
                        "已保存全局代理：${cfg.summary()}"
                    },
                    onTest = { cfg -> YaoServices.testProxy(cfg) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("openai", "claude", "google", "deepseek").forEach { p ->
                        TextButton(onClick = {
                            protocol = p
                            baseUrl = when (p) {
                                "claude" -> "https://api.anthropic.com/v1"
                                "google" -> "https://generativelanguage.googleapis.com/v1beta"
                                "deepseek" -> "https://api.deepseek.com/v1"
                                else -> "https://api.openai.com/v1"
                            }
                        }) { Text(if (protocol == p) uiTextFormat("{0} ✓", p) else p) }
                    }
                }
                OutlinedTextField(name, { name = it }, label = { Text(uiText("名称")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(baseUrl, { baseUrl = it }, label = { Text(uiText("API 地址（https）")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(apiKeyRef, { apiKeyRef = it }, label = { Text(uiText("密钥引用（\$\$凭证名）")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(modelId, { modelId = it }, label = { Text(uiText("模型（可空，之后拉列表）")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (message.isNotBlank()) Text(message)
            }
        },
        confirmButton = {
            Button(onClick = {
                try {
                    val setting = providers.newProviderSetting(protocol, name, baseUrl, apiKeyRef, modelId)
                    save(
                        book.copy(
                            providers = book.providers + setting,
                            selectedProviderId = setting.id.toString(),
                            selectedModelId = modelId.trim(),
                        ),
                    )
                    name = ""; apiKeyRef = ""; modelId = ""
                } catch (e: Exception) {
                    message = e.message ?: "新增失败"
                }
            }) { Text(uiText("新增")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(uiText("关闭")) }
        },
    )
}

/**
 * 代理编辑器（全局/提供商级共用）：模式切换 + 主机/端口/账号/密码引用。
 * 密码只填凭证引用；保存与连通性测试由调用方处理，失败显式展示。
 */
@Composable
fun ProxyEditor(
    title: String,
    initial: providers.ProxyConfig,
    allowInherit: Boolean,
    onSave: (providers.ProxyConfig) -> String,
    onTest: (providers.ProxyConfig) -> String,
) {
    var mode by remember(initial) { mutableStateOf(initial.mode) }
    var host by remember(initial) { mutableStateOf(initial.host) }
    var port by remember(initial) {
        mutableStateOf(if (initial.port > 0) initial.port.toString() else "")
    }
    var username by remember(initial) { mutableStateOf(initial.username) }
    var passwordRef by remember(initial) { mutableStateOf(initial.passwordRef) }
    var localMessage by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    fun current() = providers.ProxyConfig(
        mode = mode, host = host, port = port.toIntOrNull() ?: 0,
        username = username, passwordRef = passwordRef,
    )

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val modes = if (allowInherit) {
                listOf("inherit" to "跟随全局", "direct" to "直连", "http" to "HTTP", "socks5" to "SOCKS5")
            } else {
                listOf("direct" to "直连", "http" to "HTTP", "socks5" to "SOCKS5")
            }
            modes.forEach { (value, label) ->
                TextButton(onClick = { mode = value }) {
                    Text(if (mode == value) uiTextFormat("{0} ✓", label) else label)
                }
            }
        }
        if (mode == "http" || mode == "socks5") {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(
                    host, { host = it }, label = { Text(uiText("代理主机")) },
                    singleLine = true, modifier = Modifier.weight(2f),
                )
                OutlinedTextField(
                    port, { port = it.filter { c -> c.isDigit() } },
                    label = { Text(uiText("端口")) }, singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(
                    username, { username = it }, label = { Text(uiText("账号（可空）")) },
                    singleLine = true, modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    passwordRef, { passwordRef = it },
                    label = { Text(uiText("密码引用（\$\$凭证名）")) },
                    singleLine = true, modifier = Modifier.weight(1f),
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = {
                localMessage = runCatching { onSave(current().validated()) }
                    .getOrElse { "保存失败：${it.message}" }
            }) { Text(uiText("保存代理")) }
            OutlinedButton(onClick = {
                localMessage = "测试中…"
                scope.launch {
                    localMessage = withContext(Dispatchers.IO) {
                        runCatching { onTest(current().validated()) }
                            .getOrElse { "连通性测试失败：${it.message}" }
                    }
                }
            }) { Text(uiText("测试连通性")) }
        }
        if (localMessage.isNotBlank()) Text(localMessage)
    }
}
