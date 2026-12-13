package platform

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * 系统托盘与开机自启（零新增依赖，走 JDK AWT 探测 + 平台原生登记）：
 * - 托盘：Compose Desktop Tray 渲染，[traySupported] 先探测平台支持，
 *   不支持时界面显式提示、关窗按退出处理，绝不静默失效。
 * - 自启：Windows 写注册表 HKCU Run 键，Linux 写 autostart .desktop，
 *   macOS 写 LaunchAgent plist 并 launchctl 加载；其他平台显式报错；
 *   写入失败抛错由界面展示，不假装已开启。
 */

/** 平台是否支持系统托盘（无头/不支持的桌面环境返回 false）。 */
fun traySupported(): Boolean = runCatching {
    !java.awt.GraphicsEnvironment.isHeadless() &&
        java.awt.SystemTray.isSupported()
}.getOrDefault(false)

/** 托盘开关的显式状态文案：开启但平台不支持时明示后果。 */
fun trayStatusText(enabled: Boolean, supported: Boolean = traySupported()): String =
    when {
        enabled && supported -> "已开启：关闭窗口将最小化到托盘，右键托盘图标可显示/新会话/退出。"
        enabled && !supported ->
            "⚠️ 已开启但当前平台不支持系统托盘：关闭窗口将直接退出，不会最小化到托盘。"
        !enabled && supported -> "未开启：关闭窗口直接退出。开启后关闭窗口最小化到托盘。"
        else -> "未开启；当前平台不支持系统托盘，开启也无法最小化到托盘（会显式提示）。"
    }

/** 自启登记的启动命令：发行包启动器直用；开发运行（java 进程）拼 classpath 入口。 */
fun buildLaunchCommand(
    processCommand: String?,
    jpackageAppPath: String?,
    classPath: String?,
    mainClass: String = "MainKt",
): List<String> {
    if (!jpackageAppPath.isNullOrBlank()) return listOf(jpackageAppPath)
    val command = processCommand?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("无法确定当前程序路径，不能登记开机自启")
    val baseName = Paths.get(command).fileName?.toString()?.lowercase().orEmpty()
    val isJavaLauncher = baseName == "java" || baseName == "java.exe" ||
        baseName == "javaw" || baseName == "javaw.exe"
    return if (isJavaLauncher) {
        val cp = classPath?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("开发运行缺少 classpath，不能登记开机自启")
        listOf(command, "-cp", cp, mainClass)
    } else {
        listOf(command)
    }
}

fun currentLaunchCommand(): List<String> = buildLaunchCommand(
    processCommand = ProcessHandle.current().info().command().orElse(null),
    jpackageAppPath = System.getProperty("jpackage.app-path"),
    classPath = System.getProperty("java.class.path"),
)

/** Windows 注册表 Run 键命令（开启/关闭），纯函数可单测。 */
fun windowsAutostartCommand(enabled: Boolean, launchCommand: List<String>): List<String> {
    val key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    return if (enabled) {
        val value = launchCommand.joinToString(" ") { part ->
            if (part.contains(' ')) "\"$part\"" else part
        }
        listOf("reg", "add", key, "/v", "Yao", "/t", "REG_SZ", "/d", value, "/f")
    } else {
        listOf("reg", "delete", key, "/v", "Yao", "/f")
    }
}

/** Linux autostart .desktop 内容，纯函数可单测。 */
fun linuxAutostartDesktopEntry(launchCommand: List<String>): String {
    val exec = launchCommand.joinToString(" ") { part ->
        if (part.any { it.isWhitespace() || it == '"' }) {
            "\"" + part.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        } else {
            part
        }
    }
    return """
        [Desktop Entry]
        Type=Application
        Name=Yao
        Comment=Yao desktop assistant
        Exec=$exec
        Terminal=false
        X-GNOME-Autostart-enabled=true
    """.trimIndent() + "\n"
}

fun linuxAutostartFile(home: Path = Paths.get(System.getProperty("user.home"))): Path =
    home.resolve(".config/autostart/yao.desktop")

/** macOS LaunchAgent 标签与 plist 路径。 */
const val MAC_LAUNCH_AGENT_LABEL = "com.yao.desktop"

fun macLaunchAgentFile(home: Path = Paths.get(System.getProperty("user.home"))): Path =
    home.resolve("Library/LaunchAgents/$MAC_LAUNCH_AGENT_LABEL.plist")

private fun xmlEscape(value: String): String = value
    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\"", "&quot;")

/** macOS LaunchAgent plist 内容（RunAtLoad），纯函数可单测。 */
fun macLaunchAgentPlist(launchCommand: List<String>): String {
    val args = launchCommand.joinToString("\n") { part ->
        "        <string>${xmlEscape(part)}</string>"
    }
    return """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Label</key>
    <string>$MAC_LAUNCH_AGENT_LABEL</string>
    <key>ProgramArguments</key>
    <array>
$args
    </array>
    <key>RunAtLoad</key>
    <true/>
    <key>ProcessType</key>
    <string>Interactive</string>
</dict>
</plist>
"""
}

/**
 * 应用开机自启开关。成功返回显式说明；平台不支持或写入失败抛
 * [IllegalStateException]，调用方必须展示并回退开关状态。
 * [runner]/[home] 可注入以便单测。
 */
fun applyLaunchAtStartup(
    enabled: Boolean,
    os: HostOs = hostOs(),
    launchCommand: List<String> = if (enabled) currentLaunchCommand() else emptyList(),
    home: Path = Paths.get(System.getProperty("user.home")),
    runner: (List<String>) -> CommandResult = { argv -> runCommand(argv) },
): String = when (os) {
    HostOs.WINDOWS -> {
        val result = runner(windowsAutostartCommand(enabled, launchCommand))
        // 关闭时键不存在 reg 返回非零，视为已关闭而非失败。
        if (result.exitCode != 0 && enabled) {
            throw IllegalStateException(
                "开机自启写入注册表失败（退出码 ${result.exitCode}）：" +
                    result.stderr.trim().take(200),
            )
        }
        if (enabled) "开机自启已写入注册表 Run 键（Yao）。"
        else "开机自启已从注册表 Run 键移除（Yao）。"
    }
    HostOs.LINUX -> {
        val file = linuxAutostartFile(home)
        if (enabled) {
            runCatching {
                Files.createDirectories(file.parent)
                Files.writeString(file, linuxAutostartDesktopEntry(launchCommand))
            }.getOrElse { error ->
                throw IllegalStateException(
                    "开机自启写入 $file 失败: ${error.message}",
                )
            }
            "开机自启已写入 $file。"
        } else {
            runCatching { Files.deleteIfExists(file) }.getOrElse { error ->
                throw IllegalStateException(
                    "开机自启删除 $file 失败: ${error.message}",
                )
            }
            "开机自启已移除（$file）。"
        }
    }
    HostOs.MACOS -> {
        val file = macLaunchAgentFile(home)
        if (enabled) {
            runCatching {
                Files.createDirectories(file.parent)
                Files.writeString(file, macLaunchAgentPlist(launchCommand))
            }.getOrElse { error ->
                throw IllegalStateException(
                    "开机自启写入 $file 失败: ${error.message}",
                )
            }
            // launchctl 加载失败不回滚 plist（下次登录仍生效），但显式说明
            val load = runCatching {
                runner(listOf("launchctl", "load", "-w", file.toString()))
            }.getOrNull()
            if (load == null || load.exitCode != 0) {
                "开机自启已写入 $file；launchctl 加载未成功，下次登录时生效。"
            } else {
                "开机自启已写入并加载 LaunchAgent（$file）。"
            }
        } else {
            runCatching {
                runner(listOf("launchctl", "unload", "-w", file.toString()))
            }
            runCatching { Files.deleteIfExists(file) }.getOrElse { error ->
                throw IllegalStateException(
                    "开机自启删除 $file 失败: ${error.message}",
                )
            }
            "开机自启已移除（$file）。"
        }
    }
    else -> throw IllegalStateException(
        "当前平台（$os）暂不支持开机自启登记，未做任何修改。",
    )
}
