package speech

import java.awt.Desktop
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.DataLine
import javax.sound.sampled.LineEvent
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.TargetDataLine
import javax.sound.sampled.UnsupportedAudioFileException

/**
 * 桌面音频播放与录音，基于 JDK Java Sound，无第三方依赖。
 *
 * 播放：WAV 等 Java Sound 可解码的格式直接用 Clip 播放并阻塞到播完；
 * MP3 等无解码器的格式回退到系统默认播放器打开临时文件，并通过
 * [PlaybackResult.route] 显式告知调用方用了回退（此时不等待播完，
 * 也无法用 [stopPlayback] 停止）。无音频设备、桌面环境不支持打开文件等
 * 情况一律抛带原因的 [IOException]，不静默失败、不崩溃。
 *
 * 录音：[DesktopRecorder] 以 16kHz / 16bit / 单声道采集，stop 返回 WAV 字节；
 * 无录音设备时 start 显式报错。
 */

/** 实际使用的播放路径。 */
enum class PlaybackRoute {
    /** Java Sound Clip 直接播放，playAudio 返回时已播完。 */
    JAVA_SOUND,

    /** 交给系统默认播放器打开临时文件，playAudio 立即返回。 */
    SYSTEM_PLAYER,
}

data class PlaybackResult(
    val route: PlaybackRoute,
    /** 面向用户的说明，如回退原因；直接播放成功时为空串。 */
    val detail: String = "",
)

object DesktopAudio {
    @Volatile
    private var currentClip: Clip? = null

    /**
     * 播放一段音频字节，阻塞到播完（系统播放器回退时立即返回）。
     * [formatHint] 为格式提示（如 "mp3" / "wav"），用于回退临时文件扩展名；
     * 不传时按文件头嗅探。调用方应在 IO 线程调用。
     */
    fun playAudio(bytes: ByteArray, formatHint: String? = null): PlaybackResult {
        require(bytes.isNotEmpty()) { "音频数据为空，无可播放内容" }
        val hint = (formatHint ?: sniffAudioFormat(bytes))?.lowercase()?.trimStart('.')
        val decodeError: String
        try {
            playWithJavaSound(bytes)
            return PlaybackResult(PlaybackRoute.JAVA_SOUND)
        } catch (e: UnsupportedAudioFileException) {
            decodeError = "Java Sound 无 ${hint ?: "该格式"} 解码器"
        } catch (e: LineUnavailableException) {
            decodeError = "无可用音频输出设备（${e.message}）"
        } catch (e: IllegalArgumentException) {
            decodeError = "音频设备不支持该格式（${e.message}）"
        }
        return playWithSystemPlayer(bytes, hint, decodeError)
    }

    /** 停止当前 Java Sound 播放；系统播放器回退的播放无法由此停止。 */
    fun stopPlayback() {
        currentClip?.let { clip ->
            runCatching { clip.stop() }
            runCatching { clip.close() }
        }
        currentClip = null
    }

    private fun playWithJavaSound(bytes: ByteArray) {
        val stream: AudioInputStream =
            AudioSystem.getAudioInputStream(ByteArrayInputStream(bytes))
        stream.use { input ->
            val format = input.format
            // 压缩格式（如带 SPI 的 MP3）先解码为 PCM 再进 Clip。
            val pcmFormat = AudioFormat(
                AudioFormat.Encoding.PCM_SIGNED,
                format.sampleRate, 16, format.channels,
                format.channels * 2, format.sampleRate, false,
            )
            val decoded = if (format.encoding == AudioFormat.Encoding.PCM_SIGNED) {
                input
            } else {
                AudioSystem.getAudioInputStream(pcmFormat, input)
            }
            val clip = AudioSystem.getClip()
            currentClip = clip
            try {
                clip.open(decoded)
                val done = Object()
                clip.addLineListener { event ->
                    if (event.type == LineEvent.Type.STOP) {
                        synchronized(done) { done.notifyAll() }
                    }
                }
                clip.start()
                // 等待播完；stopPlayback 触发 STOP 事件同样唤醒。
                // 上限为音频时长加 5 秒余量，设备异常时不无限等待。
                val deadline = System.currentTimeMillis() +
                    clip.microsecondLength / 1000 + 5_000
                synchronized(done) {
                    while (clip.isRunning || clip.framePosition < clip.frameLength) {
                        if (currentClip !== clip) break
                        if (System.currentTimeMillis() > deadline) break
                        done.wait(200)
                        if (!clip.isRunning && clip.framePosition >= clip.frameLength) break
                    }
                }
            } finally {
                runCatching { clip.close() }
                if (currentClip === clip) currentClip = null
            }
        }
    }

    private fun playWithSystemPlayer(
        bytes: ByteArray,
        hint: String?,
        reason: String,
    ): PlaybackResult {
        val ext = hint?.takeIf { it.matches(Regex("[a-z0-9]{2,5}")) } ?: "mp3"
        if (!Desktop.isDesktopSupported() ||
            !Desktop.getDesktop().isSupported(Desktop.Action.OPEN)
        ) {
            throw IOException(
                "无法播放音频：$reason，且当前环境不支持系统播放器回退；" +
                    "请改用 WAV 格式合成，或保存音频文件后手动播放"
            )
        }
        val tmp = Files.createTempFile("yao-tts-", ".$ext")
        try {
            Files.write(tmp, bytes)
            tmp.toFile().deleteOnExit()
            Desktop.getDesktop().open(tmp.toFile())
        } catch (e: IOException) {
            runCatching { Files.deleteIfExists(tmp) }
            throw IOException(
                "无法播放音频：$reason，系统播放器回退也失败（${e.message}）；" +
                    "请改用 WAV 格式合成，或保存音频文件后手动播放"
            )
        }
        return PlaybackResult(
            route = PlaybackRoute.SYSTEM_PLAYER,
            detail = "$reason，已改用系统默认播放器打开（${tmp.fileName}），播放进度不受应用控制",
        )
    }
}

/** 便捷入口，语义同 [DesktopAudio.playAudio]。 */
fun playAudio(bytes: ByteArray, formatHint: String? = null): PlaybackResult =
    DesktopAudio.playAudio(bytes, formatHint)

/** 停止当前 Java Sound 播放，语义同 [DesktopAudio.stopPlayback]。 */
fun stopPlayback() = DesktopAudio.stopPlayback()

/** 按文件头嗅探常见音频格式，识别不了返回 null。 */
fun sniffAudioFormat(bytes: ByteArray): String? = when {
    bytes.size >= 12 &&
        bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) &&
        bytes.copyOfRange(8, 12).contentEquals("WAVE".toByteArray()) -> "wav"
    bytes.size >= 3 && bytes.copyOfRange(0, 3).contentEquals("ID3".toByteArray()) -> "mp3"
    bytes.size >= 2 && bytes[0] == 0xFF.toByte() && (bytes[1].toInt() and 0xE0) == 0xE0 -> "mp3"
    bytes.size >= 4 && bytes.copyOfRange(0, 4).contentEquals("OggS".toByteArray()) -> "ogg"
    bytes.size >= 4 && bytes.copyOfRange(0, 4).contentEquals("fLaC".toByteArray()) -> "flac"
    else -> null
}

/**
 * 桌面录音器：16kHz / 16bit / 单声道 PCM 采集，[stop] 返回封装好的 WAV 字节，
 * 可直接交给 [AsrClient.transcribeFile]（落临时文件）或保存。
 * 单次录音上限 [MAX_RECORD_BYTES]，超限后停止采集并在 [stop] 显式报错，
 * 避免无界占用内存。实例不可重入：start 后必须 stop 才能再次 start。
 */
class DesktopRecorder(
    private val sampleRate: Int = 16000,
) {
    @Volatile
    private var line: TargetDataLine? = null

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var overflow = false

    private val buffer = ByteArrayOutputStream()

    val isRecording: Boolean get() = line != null

    /**
     * 开始录音。无录音设备或设备被占用时抛 [IOException] 并说明原因。
     */
    @Synchronized
    fun start() {
        check(line == null) { "录音已在进行中，请先停止" }
        val format = AudioFormat(sampleRate.toFloat(), 16, 1, true, false)
        val info = DataLine.Info(TargetDataLine::class.java, format)
        if (!AudioSystem.isLineSupported(info)) {
            throw IOException("无可用录音设备：系统未提供 ${sampleRate}Hz 单声道采集线路")
        }
        val target = try {
            (AudioSystem.getLine(info) as TargetDataLine).apply {
                open(format)
                start()
            }
        } catch (e: LineUnavailableException) {
            throw IOException("录音设备不可用（可能被其他程序占用）: ${e.message}")
        } catch (e: IllegalArgumentException) {
            throw IOException("录音设备不支持 ${sampleRate}Hz/16bit/单声道格式: ${e.message}")
        }
        synchronized(buffer) { buffer.reset() }
        overflow = false
        line = target
        worker = Thread({
            val chunk = ByteArray(4096)
            while (line === target) {
                val read = runCatching { target.read(chunk, 0, chunk.size) }.getOrDefault(-1)
                if (read <= 0) break
                synchronized(buffer) {
                    if (buffer.size() + read > MAX_RECORD_BYTES) {
                        overflow = true
                    } else {
                        buffer.write(chunk, 0, read)
                    }
                }
                if (overflow) break
            }
        }, "yao-recorder").apply { isDaemon = true; start() }
    }

    /**
     * 停止录音并返回 WAV 字节。未在录音时抛 [IllegalStateException]；
     * 录到的数据为空或超过上限时抛 [IOException] 说明原因，不返回空音频假装成功。
     */
    @Synchronized
    fun stop(): ByteArray {
        val target = line ?: throw IllegalStateException("未在录音，无可停止的采集")
        line = null
        runCatching { target.stop() }
        runCatching { target.close() }
        worker?.join(2000)
        worker = null
        if (overflow) {
            throw IOException(
                "录音超过单次上限 ${MAX_RECORD_BYTES / (1024 * 1024)}MB" +
                    "（约 ${MAX_RECORD_BYTES / (sampleRate * 2) / 60} 分钟），本次录音已丢弃，请分段录制"
            )
        }
        val pcm = synchronized(buffer) { buffer.toByteArray() }
        if (pcm.isEmpty()) {
            throw IOException("未录到任何音频数据，请检查麦克风权限与设备选择")
        }
        return pcmToWavBytes(pcm, sampleRate = sampleRate)
    }

    companion object {
        /** 单次录音 PCM 上限：16kHz/16bit/单声道下约 17 分钟。 */
        const val MAX_RECORD_BYTES: Int = 32 * 1024 * 1024
    }
}

/**
 * 录制固定时长并返回 WAV 字节，阻塞当前线程，调用方应在 IO 线程调用。
 * 时长范围 100ms..10min，超出显式拒绝。
 */
fun recordWav(durationMs: Long): ByteArray {
    require(durationMs in 100..600_000) {
        "录音时长须在 100ms..10min 之间，实际 ${durationMs}ms"
    }
    val recorder = DesktopRecorder()
    recorder.start()
    try {
        Thread.sleep(durationMs)
    } catch (e: InterruptedException) {
        runCatching { recorder.stop() }
        Thread.currentThread().interrupt()
        throw IOException("录音被中断")
    }
    return recorder.stop()
}

/** 把裸 PCM（小端）封装为 WAV 字节。 */
fun pcmToWavBytes(
    pcm: ByteArray,
    sampleRate: Int = 16000,
    channels: Int = 1,
    bitsPerSample: Int = 16,
): ByteArray {
    require(sampleRate > 0 && channels > 0 && bitsPerSample in setOf(8, 16, 24, 32)) {
        "WAV 参数不合法: sampleRate=$sampleRate channels=$channels bits=$bitsPerSample"
    }
    val byteRate = sampleRate * channels * bitsPerSample / 8
    val blockAlign = channels * bitsPerSample / 8
    val out = ByteArrayOutputStream(44 + pcm.size)
    fun writeAscii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
    fun writeIntLE(v: Int) {
        out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
        out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
    }
    fun writeShortLE(v: Int) {
        out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
    }
    writeAscii("RIFF"); writeIntLE(36 + pcm.size); writeAscii("WAVE")
    writeAscii("fmt "); writeIntLE(16); writeShortLE(1); writeShortLE(channels)
    writeIntLE(sampleRate); writeIntLE(byteRate); writeShortLE(blockAlign)
    writeShortLE(bitsPerSample)
    writeAscii("data"); writeIntLE(pcm.size)
    out.write(pcm)
    return out.toByteArray()
}
