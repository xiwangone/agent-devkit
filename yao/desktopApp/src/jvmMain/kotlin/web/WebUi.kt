package web

import ui.uiText
import ui.uiTextFormat

import SessionStore
import YaoServices
import kotlinx.coroutines.launch
import YaoConfig
import YaoSettings
import YaoSettingsStore
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Web 服务单例：随应用进程存活，默认关，手动开启。 */
object WebServiceHolder {
    val server: YaoWebServer by lazy {
        YaoWebServer(
            SessionStore.default(),
            // 已配对设备读设置（撤销后立即失效）；配对成功把哈希落盘。
            pairedDevicesProvider = {
                YaoConfig.ensureLoaded()
                YaoConfig.settings.webPairedDevices
            },
            onPaired = { device ->
                YaoConfig.ensureLoaded()
                YaoConfig.updateSettings(
                    YaoConfig.settings.copy(
                        webPairedDevices =
                            YaoConfig.settings.webPairedDevices + device,
                    ),
                )
            },
        )
    }
}

/**
 * Web/调试配置落盘前整理：token 先 trim；调试配置不合法（token 太短
 * 或与 Web token 相同）时只关 debugEnabled，其余设置原样保留，
 * 不因一项不合法让整份设置保存失败/被重置。
 */
fun sanitizeWebDebugSettings(settings: YaoSettings): YaoSettings {
    val webToken = settings.webToken.trim()
    val debugToken = settings.debugToken.trim()
    val debugValid = debugToken.length >= DEBUG_MIN_TOKEN_LENGTH &&
        (webToken.isBlank() || debugToken != webToken)
    return settings.copy(
        webToken = webToken,
        debugToken = debugToken,
        debugEnabled = settings.debugEnabled && debugValid,
    )
}

/**
 * Web 服务设置最小 UI：开关/端口/局域网/token。
 * 默认只绑 127.0.0.1；打开局域网时显式警告。
 */
@Composable
fun WebDialog(onDismiss: () -> Unit) {
    YaoConfig.ensureLoaded()
    // 已存调试配置不合法时只按关闭展示，其余设置不受影响。
    val initialSettings = remember { sanitizeWebDebugSettings(YaoConfig.settings) }
    var port by remember { mutableStateOf(initialSettings.webPort.toString()) }
    var lan by remember { mutableStateOf(initialSettings.webLan) }
    var token by remember { mutableStateOf(initialSettings.webToken) }
    var running by remember { mutableStateOf(WebServiceHolder.server.isRunning) }
    var message by remember { mutableStateOf("") }
    var confirmLan by remember { mutableStateOf(false) }
    var debugEnabled by remember { mutableStateOf(initialSettings.debugEnabled) }
    var debugToken by remember { mutableStateOf(initialSettings.debugToken) }
    var confirmDebug by remember { mutableStateOf(false) }
    var tailnetHostname by remember { mutableStateOf(YaoConfig.settings.tailnetHostname) }
    var tailnetControlUrl by remember { mutableStateOf(YaoConfig.settings.tailnetControlUrl) }
    var tailnetAuthKeyRef by remember { mutableStateOf(YaoConfig.settings.tailnetAuthKeyRef) }
    var tailnetBinaryPath by remember { mutableStateOf(YaoConfig.settings.tailnetBinaryPath) }
    var tailnetStatus by remember { mutableStateOf(YaoServices.tailnetBridge.status) }
    var pairingCode by remember { mutableStateOf("") }
    var pairingMessage by remember { mutableStateOf("") }
    var pairedDevices by remember {
        mutableStateOf(YaoConfig.settings.webPairedDevices)
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    /** 保存设置；返回需显式告知用户的整理说明（无则空串）。 */
    fun persist(): String {
        token = token.trim()
        debugToken = debugToken.trim()
        val updated = sanitizeWebDebugSettings(
            YaoConfig.settings.copy(
                webPort = port.toIntOrNull() ?: 8765,
                webLan = lan,
                webToken = token,
                debugEnabled = debugEnabled,
                debugToken = debugToken,
                tailnetHostname = tailnetHostname,
                tailnetControlUrl = tailnetControlUrl,
                tailnetAuthKeyRef = tailnetAuthKeyRef,
                tailnetBinaryPath = tailnetBinaryPath,
            ),
        )
        val note = if (debugEnabled && !updated.debugEnabled) {
            debugEnabled = false
            "调试配置不合法（debug token 太短或与 Web token 相同），" +
                "已只关闭调试接口，其余设置已保存。"
        } else {
            ""
        }
        YaoConfig.updateSettings(updated)
        return note
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("Web 服务")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (running) {
                        val cfg = WebServiceHolder.server.runningConfig
                        "运行中，可访问地址：\n" +
                            (cfg?.let { accessibleAddresses(it).joinToString("\n") } ?: "")
                    } else {
                        "未运行（默认关，手动开启；默认仅本机 127.0.0.1）"
                    },
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter { c -> c.isDigit() } },
                    label = { Text(uiText("端口")) },
                    singleLine = true,
                    enabled = !running,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = lan,
                        onCheckedChange = { if (it) confirmLan = true else lan = false },
                        enabled = !running,
                    )
                    Text(uiText("允许局域网访问（0.0.0.0）"))
                }
                if (lan) {
                    Text(
                        uiText("⚠️ 局域网已开启：同网段设备凭 token 即可读会话、发消息、") +
                            uiText("批准工具调用。请确认网络可信，token 不要外泄。"),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    uiText("绑定方式：默认仅本机 127.0.0.1（同机浏览器/尾网转发可达）；") +
                        uiText("局域网绑定 0.0.0.0 后同网段手机可直连（红色警告见上）；") +
                        uiText("尾网方式不绑局域网，手机经尾网地址访问本机端口，") +
                        uiText("不暴露到局域网。当前绑定：") + if (running) {
                            val cfg = WebServiceHolder.server.runningConfig
                            if (cfg == null) "未知"
                            else "${webBindHost(cfg.lan)}:${cfg.port}" +
                                if (cfg.lan) "（局域网）" else "（仅本机）"
                        } else {
                            "未运行（配置为 ${webBindHost(lan)}:" +
                                "${port.toIntOrNull() ?: 8765}）"
                        },
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    uiText("安卓远程对接：会话列表/新建/发消息/停止、审批决定，") +
                        uiText("消息与审批推送走 SSE 事件流") +
                        uiText("（/api/sessions/{id}/events、/api/approvals/events）。"),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(uiText("设备配对（手机输入一次性配对码换绑定 token）"))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = {
                        if (!WebServiceHolder.server.isRunning) {
                            pairingMessage =
                                "配对失败：Web 服务未运行，请先启动服务再生成配对码。"
                        } else {
                            val (code, expiresAt) =
                                WebServiceHolder.server.pairingManager.generate()
                            pairingCode = code
                            pairingMessage =
                                "配对码 5 分钟内有效、最多错 5 次、成功即作废；" +
                                    "过期时刻 " +
                                    java.time.Instant.ofEpochMilli(expiresAt)
                        }
                    }) { Text(uiText("生成配对码")) }
                    OutlinedButton(onClick = {
                        WebServiceHolder.server.pairingManager.cancel()
                        pairingCode = ""
                        pairingMessage = "配对码已撤销，手机再输入将显式失败。"
                    }) { Text(uiText("撤销配对码")) }
                    OutlinedButton(onClick = {
                        pairedDevices = YaoConfig.settings.webPairedDevices
                        pairingMessage = "已刷新已配对设备列表。"
                    }) { Text(uiText("刷新设备")) }
                }
                if (pairingCode.isNotEmpty()) {
                    Text(
                        uiTextFormat("配对码：{0}（在手机端输入）", pairingCode),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                if (pairingMessage.isNotEmpty()) {
                    Text(pairingMessage, style = MaterialTheme.typography.bodySmall)
                }
                if (pairedDevices.isEmpty()) {
                    Text(
                        uiText("暂无已配对设备。"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                pairedDevices.forEach { device ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            uiTextFormat("{0}（配对于 ", device.label) +
                                uiTextFormat("{0}）", java.time.Instant.ofEpochMilli(device.createdAt)),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        OutlinedButton(onClick = {
                            runCatching {
                                YaoConfig.updateSettings(
                                    YaoConfig.settings.copy(
                                        webPairedDevices = revokePairedDevice(
                                            YaoConfig.settings.webPairedDevices,
                                            device.id,
                                        ),
                                    ),
                                )
                                pairedDevices = YaoConfig.settings.webPairedDevices
                            }.onSuccess {
                                pairingMessage =
                                    "已撤销设备「${device.label}」的 token，立即失效。"
                            }.onFailure { error ->
                                pairingMessage = "撤销失败: ${error.message}"
                            }
                        }) { Text(uiText("撤销")) }
                    }
                }
                if (pairedDevices.isNotEmpty()) {
                    OutlinedButton(onClick = {
                        runCatching {
                            YaoConfig.updateSettings(
                                YaoConfig.settings.copy(webPairedDevices = emptyList()),
                            )
                            pairedDevices = emptyList()
                        }.onSuccess {
                            pairingMessage = "已撤销全部已配对设备 token，立即失效。"
                        }.onFailure { error ->
                            pairingMessage = "撤销全部失败: ${error.message}"
                        }
                    }) { Text(uiText("撤销全部已配对设备")) }
                }
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text(uiText("访问 token")) },
                    singleLine = true,
                    enabled = !running,
                )
                OutlinedButton(
                    enabled = !running,
                    onClick = { token = generateWebToken() },
                ) { Text(uiText("生成新 token")) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = debugEnabled,
                        onCheckedChange = {
                            if (it) confirmDebug = true else debugEnabled = false
                        },
                        enabled = !running,
                    )
                    Text(uiText("外部 AI 调试接口（/debug/*）"))
                }
                if (debugEnabled) {
                    Text(
                        uiText("⚠️ 调试接口已开启：凭独立 debug token 可读会话导出、") +
                            uiText("工具清单、遮罩配置、凭证元信息与日志，并可切会话/停止生成。") +
                            uiText("仅回环来源可达（局域网绑定不开放，尾网转发除外），") +
                            uiText("debug token 不要外泄、不要与 Web token 共用。") +
                            uiText("开关与 token 在服务下次启动时生效。"),
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedTextField(
                        value = debugToken,
                        onValueChange = { debugToken = it },
                        label = { Text(uiText("debug token（独立，至少 16 字符）")) },
                        singleLine = true,
                        enabled = !running,
                    )
                    OutlinedButton(
                        enabled = !running,
                        onClick = { debugToken = generateWebToken() },
                    ) { Text(uiText("生成新 debug token")) }
                }
                Text(uiText("尾网节点（tsnet 内嵌，手机经尾网直连控制）"))
                Text(
                    uiTextFormat("状态：{0} {1}", tailnetStatus.state, tailnetStatus.message) +
                        if (tailnetStatus.ips.isNotEmpty()) {
                            "\n尾网地址：\n" + tailnetStatus
                                .accessAddresses(port.toIntOrNull() ?: 8765)
                                .joinToString("\n")
                        } else {
                            ""
                        } +
                        if (tailnetStatus.loginUrl.isNotBlank()) {
                            "\n登录链接：${tailnetStatus.loginUrl}"
                        } else {
                            ""
                        },
                )
                OutlinedTextField(
                    tailnetHostname, { tailnetHostname = it },
                    label = { Text(uiText("节点名")) }, singleLine = true,
                )
                OutlinedTextField(
                    tailnetControlUrl, { tailnetControlUrl = it },
                    label = { Text(uiText("控制面（空=官方，自建填 Headscale 地址）")) },
                    singleLine = true,
                )
                OutlinedTextField(
                    tailnetAuthKeyRef, { tailnetAuthKeyRef = it },
                    label = { Text(uiText("auth key 引用（\$\$凭证名，空=登录链接）")) },
                    singleLine = true,
                )
                OutlinedTextField(
                    tailnetBinaryPath, { tailnetBinaryPath = it },
                    label = { Text(uiText("桥二进制路径（空=.yao/bin/yao-tailnet）")) },
                    singleLine = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(onClick = {
                        message = runCatching {
                            token = token.trim()
                            debugToken = debugToken.trim()
                            if (token.isBlank()) token = generateWebToken()
                            if (debugEnabled && debugToken.length < DEBUG_MIN_TOKEN_LENGTH) {
                                debugToken = generateWebToken()
                            }
                            val note = persist()
                            if (!WebServiceHolder.server.isRunning) {
                                WebServiceHolder.server.start(
                                    WebServerConfig(
                                        port = port.toIntOrNull() ?: 8765,
                                        lan = false,
                                        token = token,
                                        debugEnabled = debugEnabled,
                                        debugToken = debugToken,
                                    ),
                                )
                                running = true
                            }
                            YaoServices.startTailnet(port.toIntOrNull() ?: 8765)
                            "尾网节点启动中（Web 服务已在本机端口运行）" +
                                if (note.isEmpty()) "" else "\n$note"
                        }.getOrElse { "尾网启动失败：${it.message}" }
                        tailnetStatus = YaoServices.tailnetBridge.status
                    }) { Text(uiText("启动尾网")) }
                    OutlinedButton(onClick = {
                        YaoServices.tailnetBridge.stop()
                        tailnetStatus = YaoServices.tailnetBridge.status
                        message = "尾网节点已停止"
                    }) { Text(uiText("停止尾网")) }
                    OutlinedButton(onClick = {
                        YaoServices.tailnetBridge.requestStatus()
                        scope.launch {
                            kotlinx.coroutines.delay(500)
                            tailnetStatus = YaoServices.tailnetBridge.status
                        }
                    }) { Text(uiText("刷新状态")) }
                }
                if (message.isNotEmpty()) Text(message)
            }
        },
        confirmButton = {
            if (running) {
                Button(onClick = {
                    WebServiceHolder.server.stop()
                    running = false
                    message = "已停止"
                }) { Text(uiText("停止")) }
            } else {
                Button(onClick = {
                    message = runCatching {
                        token = token.trim()
                        debugToken = debugToken.trim()
                        if (token.isBlank()) token = generateWebToken()
                        if (debugEnabled && debugToken.length < DEBUG_MIN_TOKEN_LENGTH) {
                            debugToken = generateWebToken()
                        }
                        val note = persist()
                        WebServiceHolder.server.start(
                            WebServerConfig(
                                port = port.toIntOrNull() ?: 8765,
                                lan = lan,
                                token = token,
                                debugEnabled = debugEnabled,
                                debugToken = debugToken,
                            ),
                        )
                        running = true
                        "已启动，token 已保存到设置" +
                            if (note.isEmpty()) "" else "\n$note"
                    }.getOrElse { "启动失败: ${it.message}" }
                }) { Text(uiText("启动")) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(uiText("关闭")) }
        },
    )

    if (confirmLan) {
        AlertDialog(
            onDismissRequest = { confirmLan = false },
            title = { Text(uiText("开启局域网访问？")) },
            text = {
                Text(
                    uiText("服务将绑定 0.0.0.0，同网段任何设备凭 token 都能远程控制：") +
                        uiText("读会话、发消息、批准或拒绝工具调用、停止生成。") +
                        uiText("只在可信网络开启，token 妥善保管。"),
                    color = MaterialTheme.colorScheme.error,
                )
            },
            confirmButton = {
                Button(onClick = { lan = true; confirmLan = false }) {
                    Text(uiText("确认开启"))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmLan = false }) { Text(uiText("取消")) }
            },
        )
    }

    if (confirmDebug) {
        AlertDialog(
            onDismissRequest = { confirmDebug = false },
            title = { Text(uiText("开启外部 AI 调试接口？")) },
            text = {
                Text(
                    uiText("开启后，持有独立 debug token 的本机/尾网转发来源可读会话导出、") +
                        uiText("工具与审批分级、遮罩配置、凭证元信息（不含值）与日志尾巴，") +
                        uiText("并可切会话、停止生成、触发自检。默认关、仅回环可达、") +
                        uiText("全程限速并写审计。debug token 与 Web token 分开保管，不要外泄。"),
                    color = MaterialTheme.colorScheme.error,
                )
            },
            confirmButton = {
                Button(onClick = { debugEnabled = true; confirmDebug = false }) {
                    Text(uiText("确认开启"))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDebug = false }) { Text(uiText("取消")) }
            },
        )
    }
}
