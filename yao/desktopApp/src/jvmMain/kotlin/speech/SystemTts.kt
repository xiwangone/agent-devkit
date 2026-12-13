package speech

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * 桌面系统 TTS（provider `system`）：不走网络、不需要密钥，调用操作系统自带
 * 合成器把文本合成 WAV 字节，复用现有播放链路。
 *
 * - Windows：PowerShell + System.Speech（SAPI），脚本与文本都落临时文件，
 *   参数经进程参数传递，不拼 shell 命令，避免文本内容注入。
 * - Linux：espeak-ng（优先）或 espeak，文本经 stdin 传入，`-w` 写 WAV。
 * - macOS：`say` 写 WAV，文本经文件传入。
 *
 * 合成器缺失、退出非零、超时或未产出音频时一律抛带原因的 [IOException]，
 * 不静默失败、不返回空音频假装成功。音色留空用系统默认音色；填了但系统
 * 没有该音色时由合成器报错并原样显式抛出。
 */

/** 系统 TTS 单次文本上限，超限显式拒绝（长文本请分段朗读）。 */
const val MAX_SYSTEM_TTS_CHARS: Int = 20_000

/** 一次系统合成的执行计划：命令参数表（无 shell）与附带文件内容。 */
data class SystemTtsPlan(
    /** 合成器显示名，如 "Windows SAPI (System.Speech)"。 */
    val engine: String,
    val command: List<String>,
    /** 文本经 stdin 传入（espeak）；为 false 时文本已在临时文件里。 */
    val textViaStdin: Boolean = false,
    /** 需要先写入临时脚本文件的内容（Windows PowerShell），无则为 null。 */
    val scriptContent: String? = null,
)

/**
 * 纯函数：按操作系统与 PATH 中实际存在的可执行文件生成合成计划。
 * [available] 为 PATH 里找到的可执行文件名集合（小写、不含 .exe 后缀）。
 * 无可用合成器返回 null，调用方据此显式报错。
 */
fun buildSystemTtsPlan(
    osName: String,
    voice: String,
    wavFile: Path,
    textFile: Path,
    scriptFile: Path,
    available: Set<String>,
): SystemTtsPlan? {
    val os = osName.lowercase()
    return when {
        os.contains("windows") -> {
            val shell = when {
                "powershell" in available -> "powershell.exe"
                "pwsh" in available -> "pwsh.exe"
                else -> return null
            }
            SystemTtsPlan(
                engine = "Windows SAPI (System.Speech)",
                command = listOf(
                    shell, "-NoProfile", "-NonInteractive",
                    "-ExecutionPolicy", "Bypass",
                    "-File", scriptFile.toString(),
                    wavFile.toString(), textFile.toString(), voice,
                ),
                scriptContent = WINDOWS_SAPI_SCRIPT,
            )
        }
        os.contains("mac") || os.contains("darwin") -> {
            if ("say" !in available) return null
            val command = mutableListOf(
                "say", "-o", wavFile.toString(),
                "--data-format=LEI16@22050", "-f", textFile.toString(),
            )
            if (voice.isNotBlank()) {
                command += listOf("-v", voice)
            }
            SystemTtsPlan(engine = "macOS say", command = command)
        }
        else -> {
            val exe = when {
                "espeak-ng" in available -> "espeak-ng"
                "espeak" in available -> "espeak"
                else -> return null
            }
            val command = mutableListOf(exe, "-w", wavFile.toString())
            if (voice.isNotBlank()) {
                command += listOf("-v", voice)
            }
            SystemTtsPlan(
                engine = exe,
                command = command,
                textViaStdin = true,
            )
        }
    }
}

private const val WINDOWS_SAPI_SCRIPT: String = """
param([string]${'$'}WavPath, [string]${'$'}TextPath, [string]${'$'}Voice)
${'$'}ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Speech
${'$'}synth = New-Object System.Speech.Synthesis.SpeechSynthesizer
try {
    if (${'$'}Voice) { ${'$'}synth.SelectVoice(${'$'}Voice) }
    ${'$'}text = [System.IO.File]::ReadAllText(${'$'}TextPath, [System.Text.Encoding]::UTF8)
    ${'$'}synth.SetOutputToWaveFile(${'$'}WavPath)
    ${'$'}synth.Speak(${'$'}text)
} finally {
    ${'$'}synth.Dispose()
}
"""

object SystemTts {
    private const val TIMEOUT_SECONDS: Long = 120

    /**
     * 同步合成一段文本，返回 WAV 字节。阻塞当前线程，调用方应在 IO 线程调用。
     * [voice] 留空用系统默认音色。失败抛 [IOException] 并说明原因。
     */
    fun synthesize(text: String, voice: String = ""): ByteArray {
        require(text.isNotBlank()) { "合成文本不能为空" }
        require(text.length <= MAX_SYSTEM_TTS_CHARS) {
            "系统 TTS 单次文本上限 $MAX_SYSTEM_TTS_CHARS 字，实际 ${text.length} 字，请分段朗读"
        }
        val trimmedVoice = voice.trim()
        require(!trimmedVoice.startsWith("-") && trimmedVoice.none { it.isISOControl() }) {
            "系统 TTS 音色名不合法: $voice"
        }
        val osName = System.getProperty("os.name").orEmpty()
        val dir = Files.createTempDirectory("yao-system-tts-")
        try {
            val wavFile = dir.resolve("speech.wav")
            val textFile = dir.resolve("speech.txt")
            val scriptFile = dir.resolve("speech.ps1")
            Files.writeString(textFile, text)
            val plan = buildSystemTtsPlan(
                osName = osName,
                voice = trimmedVoice,
                wavFile = wavFile,
                textFile = textFile,
                scriptFile = scriptFile,
                available = findExecutablesOnPath(osName),
            ) ?: throw IOException(
                "系统 TTS 不可用：当前系统（$osName）未找到可用的本地合成器" +
                    "（Windows 需 PowerShell + SAPI，Linux 需 espeak-ng 或 espeak，" +
                    "macOS 需 say）；请安装后重试，或改选在线 TTS provider"
            )
            plan.scriptContent?.let { Files.writeString(scriptFile, it) }
            runPlan(plan, text)
            if (!Files.isRegularFile(wavFile) || Files.size(wavFile) == 0L) {
                throw IOException(
                    "系统 TTS（${plan.engine}）未产出音频文件，未生成可播放内容"
                )
            }
            return Files.readAllBytes(wavFile)
        } finally {
            runCatching {
                Files.walk(dir).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }.onFailure { error ->
                applog.AppLog.w("语音") { "系统 TTS 临时目录清理失败（$dir）: ${error.message}" }
            }
        }
    }

    private fun runPlan(plan: SystemTtsPlan, text: String) {
        val process = try {
            ProcessBuilder(plan.command).start()
        } catch (e: IOException) {
            throw IOException("系统 TTS 启动失败（${plan.engine}）: ${e.message}")
        }
        // stderr 单独线程排空，避免管道填满导致合成器阻塞。
        val stderr = StringBuilder()
        val drainer = Thread({
            runCatching {
                process.errorStream.bufferedReader().use { reader ->
                    val buf = CharArray(4096)
                    while (true) {
                        val read = reader.read(buf)
                        if (read < 0) break
                        synchronized(stderr) {
                            if (stderr.length < 8192) stderr.append(buf, 0, read)
                        }
                    }
                }
            }
        }, "yao-system-tts-stderr").apply { isDaemon = true; start() }
        try {
            process.outputStream.use { stdin ->
                if (plan.textViaStdin) stdin.write(text.toByteArray(Charsets.UTF_8))
            }
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IOException(
                    "系统 TTS（${plan.engine}）合成超时（${TIMEOUT_SECONDS}s），已终止进程"
                )
            }
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw IOException("系统 TTS 合成被中断")
        }
        drainer.join(2_000)
        val exit = process.exitValue()
        if (exit != 0) {
            val detail = synchronized(stderr) { stderr.toString() }
                .replace(Regex("\\s+"), " ").trim().take(512)
            throw IOException(
                "系统 TTS（${plan.engine}）合成失败，退出码 $exit" +
                    if (detail.isNotEmpty()) ": $detail" else "（无错误输出）"
            )
        }
    }

    /** 扫描 PATH，返回关心的合成器可执行文件名集合（小写、不含 .exe）。 */
    internal fun findExecutablesOnPath(osName: String): Set<String> {
        val wanted = listOf("powershell", "pwsh", "espeak-ng", "espeak", "say")
        val isWindows = osName.lowercase().contains("windows")
        val dirs = System.getenv("PATH").orEmpty()
            .split(File.pathSeparator)
            .filter { it.isNotBlank() }
        return wanted.filter { name ->
            dirs.any { dir ->
                val plain = File(dir, name)
                val exe = File(dir, "$name.exe")
                (plain.isFile && plain.canExecute()) ||
                    (isWindows && exe.isFile)
            }
        }.toSet()
    }
}
