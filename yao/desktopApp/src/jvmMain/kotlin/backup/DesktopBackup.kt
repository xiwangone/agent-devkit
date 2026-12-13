package backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.io.path.name

/**
 * 桌面端备份/恢复。
 *
 * 包结构（zip，可选 RHBE 口令加密整包）：
 * - `MANIFEST.json`：格式标记与统计
 * - `yao/<相对路径>`：工作区 `.yao/` 配置与会话（凭证密文原样带走，
 *   换机后 DPAPI/Keystore 密文不可解，须靠口令加密包内的逻辑段或重建凭证）
 * - `workspace/<相对路径>`：可选的工作区文件（不含 `.yao/`）
 *
 * 恢复口径：先全量校验并暂存，恢复前自动备份当前状态到
 * `.yao-backups/rollback-<时间戳>.zip`，任一步失败用回滚包还原，
 * 不留半覆盖状态。路径条目拒绝绝对路径/盘符/`..`。
 */
@Serializable
data class BackupManifest(
    val format: String = FORMAT,
    val version: Int = 1,
    val exportedAt: Long = 0,
    val includeWorkspace: Boolean = false,
    val fileCount: Int = 0,
) {
    companion object {
        const val FORMAT = "yao-desktop-backup"
    }
}

data class BackupReport(
    val fileCount: Int,
    val encrypted: Boolean,
    val rollbackFile: Path? = null,
    val notes: List<String> = emptyList(),
)

object DesktopBackup {
    private const val MAX_ENTRIES = 20_000
    private const val MAX_ENTRY_BYTES = 512L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val stampFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    /** 导出到 [target]；[password] 非空时整包口令加密（文件应以 .zip.enc 命名）。 */
    fun export(
        workspaceRoot: Path,
        target: Path,
        password: String?,
        includeWorkspace: Boolean,
    ): BackupReport {
        val entries = collectEntries(workspaceRoot, includeWorkspace)
        val manifest = BackupManifest(
            exportedAt = System.currentTimeMillis(),
            includeWorkspace = includeWorkspace,
            fileCount = entries.size,
        )
        val zipBytes = zipOf(
            listOf("MANIFEST.json" to json.encodeToString(BackupManifest.serializer(), manifest)
                .encodeToByteArray()) + entries,
        )
        val payload = if (password.isNullOrEmpty()) zipBytes
        else BackupCrypto.encrypt(zipBytes, password)
        target.parent?.let { Files.createDirectories(it) }
        val tmp = target.resolveSibling(".${target.name}.tmp")
        Files.write(tmp, payload)
        moveReplace(tmp, target)
        return BackupReport(entries.size, encrypted = !password.isNullOrEmpty())
    }

    /**
     * 从 [source] 恢复到 [workspaceRoot]。加密包须给 [password]。
     * 校验/解密失败直接抛错且不触碰现有数据；应用阶段失败自动回滚。
     */
    fun import(workspaceRoot: Path, source: Path, password: String?): BackupReport {
        val raw = Files.readAllBytes(source)
        val zipBytes = if (BackupCrypto.isEncrypted(raw)) {
            BackupCrypto.decrypt(raw, password.orEmpty())
        } else {
            raw
        }
        val entries = readZip(zipBytes)
        val manifestBytes = entries["MANIFEST.json"]
            ?: throw IllegalArgumentException("不是桌面端备份包：缺少 MANIFEST.json")
        val manifest = runCatching {
            json.decodeFromString(BackupManifest.serializer(), manifestBytes.decodeToString())
        }.getOrElse { throw IllegalArgumentException("备份包清单损坏: ${it.message}") }
        require(manifest.format == BackupManifest.FORMAT) {
            "不是桌面端备份包（format=${manifest.format}）"
        }
        val dataEntries = entries.filterKeys { it != "MANIFEST.json" }
        dataEntries.keys.forEach { validateEntryPath(it) }

        Files.createDirectories(workspaceRoot)
        // 恢复前备份当前状态（配置 + 将被覆盖的工作区文件），失败可回滚。
        val rollbackDir = workspaceRoot.resolve(".yao-backups")
        Files.createDirectories(rollbackDir)
        val rollbackFile = rollbackDir.resolve(
            "rollback-${LocalDateTime.now().format(stampFormat)}.zip",
        )
        val current = collectEntries(workspaceRoot, includeWorkspace = manifest.includeWorkspace)
        Files.write(rollbackFile, zipOf(current))

        try {
            applyEntries(workspaceRoot, dataEntries)
        } catch (e: Exception) {
            // 应用失败：用回滚包还原，仍失败则把回滚包路径报给用户手动恢复。
            runCatching {
                val rollbackEntries = readZip(Files.readAllBytes(rollbackFile))
                applyEntries(workspaceRoot, rollbackEntries)
            }.onFailure { rollbackError ->
                throw IllegalStateException(
                    "恢复失败且自动回滚未完成，请用回滚包手动恢复: $rollbackFile" +
                        "（恢复错误: ${e.message}；回滚错误: ${rollbackError.message}）",
                    e,
                )
            }
            throw IllegalStateException("恢复失败，已自动回滚到恢复前状态: ${e.message}", e)
        }
        return BackupReport(
            fileCount = dataEntries.size,
            encrypted = BackupCrypto.isEncrypted(raw),
            rollbackFile = rollbackFile,
        )
    }

    /** 收集待打包条目：`.yao/` 配置（跳过临时/损坏备份文件）+ 可选工作区文件。 */
    internal fun collectEntries(
        workspaceRoot: Path,
        includeWorkspace: Boolean,
    ): List<Pair<String, ByteArray>> {
        val out = mutableListOf<Pair<String, ByteArray>>()
        val yaoDir = workspaceRoot.resolve(".yao")
        if (Files.isDirectory(yaoDir)) {
            Files.walk(yaoDir).use { stream ->
                stream.filter { Files.isRegularFile(it) }.sorted().forEach { file ->
                    val rel = yaoDir.relativize(file).toString().replace('\\', '/')
                    if (rel.contains(".corrupt-") || rel.endsWith(".tmp")) return@forEach
                    out += "yao/$rel" to Files.readAllBytes(file)
                }
            }
        }
        if (includeWorkspace && Files.isDirectory(workspaceRoot)) {
            Files.walk(workspaceRoot).use { stream ->
                stream.filter { Files.isRegularFile(it) }.sorted().forEach { file ->
                    val rel = workspaceRoot.relativize(file).toString().replace('\\', '/')
                    if (rel.startsWith(".yao/") || rel.startsWith(".yao-backups/")) return@forEach
                    out += "workspace/$rel" to Files.readAllBytes(file)
                }
            }
        }
        return out
    }

    private fun applyEntries(workspaceRoot: Path, entries: Map<String, ByteArray>) {
        for ((name, bytes) in entries) {
            val target = when {
                name.startsWith("yao/") ->
                    workspaceRoot.resolve(".yao").resolve(name.removePrefix("yao/"))
                name.startsWith("workspace/") ->
                    workspaceRoot.resolve(name.removePrefix("workspace/"))
                else -> throw IllegalArgumentException("备份包含未知条目: $name")
            }
            val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
            val normalizedTarget = target.toAbsolutePath().normalize()
            require(normalizedTarget.startsWith(normalizedRoot)) {
                "备份包条目越界: $name"
            }
            Files.createDirectories(normalizedTarget.parent)
            val tmp = normalizedTarget.resolveSibling(".${normalizedTarget.name}.restore-tmp")
            Files.write(tmp, bytes)
            moveReplace(tmp, normalizedTarget)
        }
    }

    internal fun validateEntryPath(name: String) {
        require(name.isNotBlank()) { "备份包含空条目名" }
        require(!name.startsWith("/") && !name.startsWith("\\")) { "备份包条目为绝对路径: $name" }
        require(!Regex("^[A-Za-z]:").containsMatchIn(name)) { "备份包条目含盘符: $name" }
        require(name.split('/').none { it == ".." }) { "备份包条目含 ..: $name" }
        require(name.startsWith("yao/") || name.startsWith("workspace/")) {
            "备份包含未知条目: $name"
        }
    }

    internal fun zipOf(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** 读 zip 全量到内存并做条数/体积上限校验，防解压炸弹。 */
    internal fun readZip(zipBytes: ByteArray): Map<String, ByteArray> {
        val entries = linkedMapOf<String, ByteArray>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                require(entries.size < MAX_ENTRIES) { "备份包条目过多（>$MAX_ENTRIES）" }
                val bytes = zip.readBytes()
                require(bytes.size <= MAX_ENTRY_BYTES) { "备份包单条目过大: ${entry.name}" }
                total += bytes.size
                require(total <= MAX_TOTAL_BYTES) { "备份包解压后过大" }
                entries[entry.name.replace('\\', '/')] = bytes
            }
        }
        require(entries.isNotEmpty()) { "备份包为空或不是 zip" }
        return entries
    }

    private fun moveReplace(tmp: Path, target: Path) {
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
