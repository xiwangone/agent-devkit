import ui.uiText
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.delay
import yao.UserWarnings

fun main() {
    perf.Perf.processStartedAt // 记录进程入口时间，供启动耗时自检
    // 无头自检：YAO_SELFTEST=1 时跑一遍真实工具链，不启动窗口
    if (System.getenv("YAO_SELFTEST") == "1") {
        runSelfTest()
        return
    }
    // 真实网关端到端验证：YAO_LIVE_TEST=1，凭证走环境变量
    if (System.getenv("YAO_LIVE_TEST") == "1") {
        runLiveTest()
        return
    }
    // 崩溃日志收集：未捕获异常落盘 .yao/crash/（遮罩版），链式不吞。
    release.CrashLog.install()
    YaoConfig.ensureLoaded()
    // 开机自启已开启时启动重申登记（程序路径变化后自愈）；失败显式提示。
    if (YaoConfig.settings.launchAtStartup) {
        runCatching { platform.applyLaunchAtStartup(enabled = true) }
            .onFailure { error ->
                UserWarnings.post("⚠️ 开机自启登记失败: ${error.message}")
            }
    }
    // 托盘开启但平台不支持：显式提示，关窗按退出处理，不静默失效。
    val trayEnabled = YaoConfig.settings.minimizeToTray
    val traySupported = platform.traySupported()
    if (trayEnabled && !traySupported) {
        UserWarnings.post(
            "⚠️ 已开启最小化到托盘，但当前平台不支持系统托盘：" +
                "关闭窗口将直接退出。",
        )
    }
    application {
        // CI/无头验证：窗口渲染 3 秒后自动正常退出
        val smokeTest = System.getenv("RIKKA_SMOKE_TEST") == "1" ||
            System.getenv("YAO_SMOKE_TEST") == "1"
        val windowState = rememberWindowState(
            width = YaoConfig.settings.windowWidth.dp,
            height = YaoConfig.settings.windowHeight.dp,
        )
        var windowVisible by remember { mutableStateOf(true) }
        var newSessionSignal by remember { mutableStateOf(0) }
        var quickAskVisible by remember { mutableStateOf(false) }
        var quickAskSignal by remember { mutableStateOf(0) }
        var quickAskText by remember { mutableStateOf("") }
        // 全局热键：开启时注册唤起/快速提问；不支持或冲突显式提示，不静默失效。
        DisposableEffect(Unit) {
            var registration: platform.GlobalHotkeyRegistration? = null
            if (YaoConfig.settings.globalHotkeyEnabled && !smokeTest) {
                registration = runCatching {
                    platform.registerGlobalHotkeys(
                        mapOf(
                            YaoConfig.settings.wakeHotkey to { windowVisible = true },
                            YaoConfig.settings.quickAskHotkey to { quickAskVisible = true },
                        ),
                    )
                }.onFailure { error ->
                    UserWarnings.post("⚠️ 全局热键注册失败: ${error.message}")
                }.getOrNull()
            }
            onDispose { registration?.close() }
        }
        val useTray = trayEnabled && traySupported && !smokeTest
        if (useTray) {
            val trayState = rememberTrayState()
            val trayIcon = remember {
                runCatching {
                    val stream = Thread.currentThread().contextClassLoader
                        .getResourceAsStream("yao.png")
                        ?: MainKtMarker::class.java.getResourceAsStream("/yao.png")
                    stream?.use { input ->
                        javax.imageio.ImageIO.read(input)?.toComposeImageBitmap()
                    }?.let { BitmapPainter(it) }
                }.getOrNull()
            }
            if (trayIcon != null) {
                Tray(
                    icon = trayIcon,
                    state = trayState,
                    tooltip = "Yao",
                    onAction = { windowVisible = true },
                ) {
                    Item(uiText("显示窗口"), onClick = { windowVisible = true })
                    Item(uiText("新会话"), onClick = {
                        windowVisible = true
                        newSessionSignal++
                    })
                    Item(uiText("退出"), onClick = { exitApplication() })
                }
            } else {
                LaunchedEffect(Unit) {
                    UserWarnings.post(
                        "⚠️ 托盘图标资源加载失败：关闭窗口将直接退出，不最小化到托盘。",
                    )
                }
            }
        }
        Window(
            onCloseRequest = {
                // 窗口尺寸记忆：关窗前落盘，失败不拦退出（设置文件损坏另有备份提示通道）
                runCatching {
                    YaoConfig.updateSettings(
                        YaoConfig.settings.copy(
                            windowWidth = windowState.size.width.value.toInt(),
                            windowHeight = windowState.size.height.value.toInt(),
                        ),
                    )
                }.onFailure { error ->
                    // 关窗不拦退出，但尺寸记忆失败留日志，不静默。
                    applog.AppLog.w("窗口") { "窗口尺寸保存失败: ${error.message}" }
                }
                if (useTray) {
                    // 最小化到托盘：隐藏窗口，托盘菜单可显示/新会话/退出。
                    windowVisible = false
                } else {
                    exitApplication()
                }
            },
            title = "Yao",
            state = windowState,
            visible = windowVisible,
        ) {
            CompositionLocalProvider(LocalLayoutDirection provides ui.UiLocalization.layoutDirection()) {
                if (smokeTest) {
                    LaunchedEffect(Unit) {
                        delay(3000)
                        exitApplication()
                    }
                }
                // 重模块懒加载：工作流调度与自动备份在首帧后启动，不阻塞窗口出现
                LaunchedEffect(Unit) {
                    delay(300)
                    YaoServices.startWorkflowScheduler()
                    YaoServices.startAutoBackup()
                }
                ChatScreen(
                    newSessionSignal = newSessionSignal,
                    quickAskSignal = quickAskSignal,
                    quickAskText = quickAskText,
                )
            }
        }
        if (quickAskVisible) {
            Window(
                onCloseRequest = { quickAskVisible = false },
                title = uiText("Yao 快速提问"),
                state = rememberWindowState(width = 520.dp, height = 180.dp),
                alwaysOnTop = true,
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides ui.UiLocalization.layoutDirection()) {
                    var question by remember { mutableStateOf("") }
                    MaterialTheme {
                        Surface {
                            Column(modifier = Modifier.padding(16.dp)) {
                                OutlinedTextField(
                                    value = question,
                                    onValueChange = { question = it },
                                    label = { Text(uiText("快速提问（发送后新开会话）")) },
                                    singleLine = false,
                                    modifier = Modifier.padding(bottom = 12.dp),
                                )
                                Button(
                                    enabled = question.isNotBlank(),
                                    onClick = {
                                        quickAskText = question.trim()
                                        quickAskSignal++
                                        quickAskVisible = false
                                        windowVisible = true
                                    },
                                ) { Text(uiText("发送")) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 托盘图标资源定位锚点（默认包类无法直接取 class 引用时用）。 */
private object MainKtMarker
