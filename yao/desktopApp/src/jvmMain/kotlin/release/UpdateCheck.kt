package release

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * 更新检查：只查用户配置的版本清单 JSON 地址（默认空=不检查并明示），
 * 解析版本号/下载地址/sha256 后与当前版本比较；下载须用户显式点击，
 * 下载后先校验哈希、通过才落到目标文件，绝不静默更新或自动安装。
 */
data class UpdateManifest(
    val version: String,
    val downloadUrl: String,
    val sha256: String,
    val notes: String = "",
)

sealed interface UpdateCheckResult {
    /** 未配置清单地址：不发任何网络请求。 */
    data object NotConfigured : UpdateCheckResult
    data class UpToDate(val current: String, val latest: String) : UpdateCheckResult
    data class Available(val current: String, val manifest: UpdateManifest) :
        UpdateCheckResult
}

/** 版本号比较：点分数字段逐段比，缺段按 0；预发布后缀（-beta 等）低于正式版。 */
fun compareVersions(a: String, b: String): Int {
    fun parse(raw: String): Pair<List<Int>, String> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
        val core = cleaned.substringBefore('-').substringBefore('+')
        val suffix = cleaned.substringAfter('-', "").substringBefore('+')
        val parts = core.split('.').map { segment ->
            segment.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
        return parts to suffix
    }
    val (partsA, suffixA) = parse(a)
    val (partsB, suffixB) = parse(b)
    val length = maxOf(partsA.size, partsB.size)
    for (index in 0 until length) {
        val diff = partsA.getOrElse(index) { 0 }.compareTo(partsB.getOrElse(index) { 0 })
        if (diff != 0) return diff
    }
    return when {
        suffixA.isEmpty() && suffixB.isEmpty() -> 0
        suffixA.isEmpty() -> 1
        suffixB.isEmpty() -> -1
        else -> suffixA.compareTo(suffixB)
    }
}

private fun requireSafeUrl(url: String, label: String): String {
    val trimmed = url.trim()
    val uri = runCatching { URI(trimmed) }.getOrNull()
        ?: throw IllegalArgumentException("$label 地址格式不正确: $url")
    val host = uri.host?.lowercase()
        ?: throw IllegalArgumentException("$label 地址缺少主机名: $url")
    val local = host == "localhost" || host == "127.0.0.1" || host == "::1"
    require(uri.scheme == "https" || (uri.scheme == "http" && local)) {
        "$label 地址必须使用 https（本地 localhost 可用 http）: $url"
    }
    return trimmed
}

/**
 * 解析版本清单 JSON。字段：version（必填）、downloadUrl 或 url（必填）、
 * sha256（必填，64 位十六进制）、notes（可选）。任一不合法显式抛错，
 * 不把坏清单当「无更新」吞掉。
 */
fun parseUpdateManifest(text: String): UpdateManifest {
    val root: JsonObject = runCatching { Json.parseToJsonElement(text).jsonObject }
        .getOrElse { throw IllegalArgumentException("更新清单不是合法 JSON 对象: ${it.message}") }
    fun field(vararg names: String): String = names.firstNotNullOfOrNull { name ->
        root[name]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    } ?: ""
    val version = field("version")
    require(version.isNotEmpty()) { "更新清单缺少 version 字段" }
    require(version.removePrefix("v").substringBefore('-').split('.')
        .all { it.isNotEmpty() && it.all(Char::isDigit) }) {
        "更新清单版本号格式不正确: $version"
    }
    val downloadUrl = requireSafeUrl(
        field("downloadUrl", "url").ifEmpty {
            throw IllegalArgumentException("更新清单缺少 downloadUrl 字段")
        },
        "更新下载",
    )
    val sha256 = field("sha256").lowercase()
    require(sha256.matches(Regex("[0-9a-f]{64}"))) {
        "更新清单 sha256 必须是 64 位十六进制"
    }
    return UpdateManifest(version, downloadUrl, sha256, field("notes"))
}

/** 默认清单抓取：限大小、限超时，失败抛错由界面显式展示。 */
fun fetchUpdateManifestText(url: String): String {
    val safeUrl = requireSafeUrl(url, "更新清单")
    val connection = URI(safeUrl).toURL().openConnection() as HttpURLConnection
    connection.connectTimeout = 10_000
    connection.readTimeout = 15_000
    connection.setRequestProperty("Accept", "application/json")
    try {
        val code = connection.responseCode
        require(code in 200..299) { "更新清单请求失败: HTTP $code" }
        val bytes = connection.inputStream.use { it.readNBytes(MAX_MANIFEST_BYTES + 1) }
        require(bytes.size <= MAX_MANIFEST_BYTES) { "更新清单过大（超过 256KB）" }
        return bytes.toString(Charsets.UTF_8)
    } finally {
        connection.disconnect()
    }
}

/**
 * 检查更新。[manifestUrl] 为空直接返回 [UpdateCheckResult.NotConfigured]，
 * 不发请求；[fetcher] 可注入以便单测，默认走真实网络。
 */
fun checkForUpdate(
    manifestUrl: String,
    currentVersion: String = ReleaseInfo.version,
    fetcher: (String) -> String = ::fetchUpdateManifestText,
): UpdateCheckResult {
    if (manifestUrl.isBlank()) return UpdateCheckResult.NotConfigured
    val manifest = parseUpdateManifest(fetcher(manifestUrl.trim()))
    return if (compareVersions(manifest.version, currentVersion) > 0) {
        UpdateCheckResult.Available(currentVersion, manifest)
    } else {
        UpdateCheckResult.UpToDate(currentVersion, manifest.version)
    }
}

fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

/** 哈希校验：大小写不敏感、定长比较；不匹配返回 false。 */
fun verifySha256(bytes: ByteArray, expectedHex: String): Boolean =
    MessageDigest.isEqual(
        sha256Hex(bytes).encodeToByteArray(),
        expectedHex.trim().lowercase().encodeToByteArray(),
    )

/**
 * 下载更新包到 [destDir] 并校验哈希：先写临时文件边下边算哈希，
 * 校验通过才改名为目标文件；不匹配删除临时文件并显式抛错，
 * 目标文件不留半成品。只下载不安装，装不装由用户决定。
 * [opener] 可注入以便单测，默认走真实网络。
 */
fun downloadUpdateVerified(
    manifest: UpdateManifest,
    destDir: Path,
    opener: (String) -> InputStream = { url ->
        val connection = URI(requireSafeUrl(url, "更新下载")).toURL()
            .openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        val code = connection.responseCode
        require(code in 200..299) { "更新包下载失败: HTTP $code" }
        connection.inputStream
    },
): Path {
    Files.createDirectories(destDir)
    val fileName = URI(manifest.downloadUrl).path.substringAfterLast('/')
        .ifBlank { "yao-${manifest.version}.bin" }
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
    val target = destDir.resolve(fileName)
    val temp = destDir.resolve(".$fileName.part")
    val digest = MessageDigest.getInstance("SHA-256")
    var total = 0L
    try {
        opener(manifest.downloadUrl).use { input ->
            Files.newOutputStream(temp).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    require(total <= MAX_UPDATE_BYTES) { "更新包过大（超过 512MB），已中止" }
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        require(
            MessageDigest.isEqual(
                actual.encodeToByteArray(),
                manifest.sha256.encodeToByteArray(),
            ),
        ) {
            "更新包哈希校验失败：清单 ${manifest.sha256}，实测 $actual；" +
                "文件已删除，未安装。请确认下载地址与清单来源可信后重试。"
        }
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
        }
        return target
    } catch (error: Throwable) {
        runCatching { Files.deleteIfExists(temp) }
            .onFailure { cleanup ->
                applog.AppLog.w("更新") { "更新临时文件清理失败（$temp）: ${cleanup.message}" }
            }
        throw error
    }
}

private const val MAX_MANIFEST_BYTES = 256 * 1024
private const val MAX_UPDATE_BYTES = 512L * 1024 * 1024
