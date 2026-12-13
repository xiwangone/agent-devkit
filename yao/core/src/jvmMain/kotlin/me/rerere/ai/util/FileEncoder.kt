package me.rerere.ai.util

import me.rerere.ai.ui.UIMessagePart
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.util.Base64
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * 桌面版媒体编码：把消息里的图片/音频/视频部件转成请求可用的 base64。
 * 与移动端同口径的上限：长边 2048、像素约 2.5MP、JPEG 质量 85；
 * 本地与远端读取一律分块限额，不无界吃内存。
 */
private const val DEFAULT_IMAGE_MAX_DIMENSION = 2048
private const val DEFAULT_IMAGE_MAX_PIXELS = 2_500_000L
private const val DEFAULT_JPEG_QUALITY = 0.85f

/** 小于此体积的 data: 图直接透传（避免无谓的解码 + 重编码）。 */
private const val DATA_URL_PASSTHROUGH_LIMIT_BYTES = 512 * 1024

/** 本地文件单次读取上限（32MB），误选大文件时不在编码前整份读进内存。 */
internal const val MAX_LOCAL_READ_BYTES = 32L * 1024 * 1024

/** 分块读取输入流，累计超过 [maxBytes] 即抛 [java.io.IOException]。 */
internal fun InputStream.readBytesBounded(maxBytes: Long): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var total = 0L
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) {
            throw java.io.IOException("Read exceeds the $maxBytes byte limit")
        }
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

data class EncodedImage(
    val base64: String,
    val mimeType: String,
)

fun UIMessagePart.Image.encodeBase64(withPrefix: Boolean = true): Result<EncodedImage> = runCatching {
    when {
        url.startsWith("file://") -> {
            val file = File(URI(url))
            require(file.exists()) { "File does not exist: $url" }
            val bytes = file.inputStream().use { it.readBytesBounded(MAX_LOCAL_READ_BYTES) }
            encodeImageBytes(bytes, guessMimeType(file.name), withPrefix)
        }
        url.startsWith("data:") -> {
            val mimeType = url.substringAfter("data:").substringBefore(";")
            val rawPayload = url.substringAfter(",", missingDelimiterValue = "")
            if (rawPayload.length <= DATA_URL_PASSTHROUGH_LIMIT_BYTES / 3 * 4 + 4) {
                EncodedImage(base64 = if (withPrefix) url else rawPayload, mimeType = mimeType)
            } else {
                // 大图走同一条压缩路径，避免几 MB 原图直接进请求体
                val bytes = Base64.getMimeDecoder().decode(rawPayload)
                require(bytes.size <= MAX_LOCAL_READ_BYTES) { "Data URL image too large" }
                encodeImageBytes(bytes, mimeType, withPrefix)
            }
        }
        url.startsWith("http") -> EncodedImage(base64 = url, mimeType = "image/png")
        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

fun UIMessagePart.Video.encodeBase64(withPrefix: Boolean = true): Result<String> = runCatching {
    encodeFilePart(url, "video/mp4", withPrefix)
}

fun UIMessagePart.Audio.encodeBase64(withPrefix: Boolean = true): Result<String> = runCatching {
    encodeFilePart(url, "audio/mp3", withPrefix)
}

private fun encodeFilePart(url: String, mimeType: String, withPrefix: Boolean): String {
    require(url.startsWith("file://")) { "Unsupported URL format: $url" }
    val file = File(URI(url))
    require(file.exists()) { "File does not exist: $url" }
    val bytes = file.inputStream().use { it.readBytesBounded(MAX_LOCAL_READ_BYTES) }
    val encoded = Base64.getEncoder().encodeToString(bytes)
    return if (withPrefix) "data:$mimeType;base64,$encoded" else encoded
}

private fun guessMimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "png" -> "image/png"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    else -> "image/jpeg"
}

/** 解码后按上限缩放并重编码 JPEG；解码失败或已足够小时原样 base64。 */
private fun encodeImageBytes(bytes: ByteArray, mimeType: String, withPrefix: Boolean): EncodedImage {
    val image = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()
    val needsResize = image != null &&
        (maxOf(image.width, image.height) > DEFAULT_IMAGE_MAX_DIMENSION ||
            image.width.toLong() * image.height > DEFAULT_IMAGE_MAX_PIXELS)
    if (image == null || !needsResize) {
        val encoded = Base64.getEncoder().encodeToString(bytes)
        return EncodedImage(
            base64 = if (withPrefix) "data:$mimeType;base64,$encoded" else encoded,
            mimeType = mimeType,
        )
    }
    val scale = minOf(
        DEFAULT_IMAGE_MAX_DIMENSION.toDouble() / maxOf(image.width, image.height),
        kotlin.math.sqrt(DEFAULT_IMAGE_MAX_PIXELS.toDouble() / (image.width.toDouble() * image.height)),
    )
    val targetW = maxOf(1, (image.width * scale).toInt())
    val targetH = maxOf(1, (image.height * scale).toInt())
    val resized = BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB)
    val g: Graphics2D = resized.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    g.drawImage(image, 0, 0, targetW, targetH, null)
    g.dispose()
    val out = ByteArrayOutputStream()
    val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
    val param = writer.defaultWriteParam.apply {
        compressionMode = ImageWriteParam.MODE_EXPLICIT
        compressionQuality = DEFAULT_JPEG_QUALITY
    }
    ImageIO.createImageOutputStream(out).use { stream ->
        writer.output = stream
        writer.write(null, IIOImage(resized, null, null), param)
    }
    writer.dispose()
    val encoded = Base64.getEncoder().encodeToString(out.toByteArray())
    return EncodedImage(
        base64 = if (withPrefix) "data:image/jpeg;base64,$encoded" else encoded,
        mimeType = "image/jpeg",
    )
}
