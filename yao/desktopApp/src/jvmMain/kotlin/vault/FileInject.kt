package vault

import yao.UserWarnings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom

/**
 * 凭证文件注入：SSH 私钥 / TLS 证书 / kubeconfig 等文件形态凭证，
 * 批准后写临时文件供子进程使用，进程结束即删。
 *
 * 边界：
 * - 随机临时目录（系统临时区下 `yao-vault-*`），同凭证并发注入互不干扰；
 * - POSIX 目录 700 / 文件 600；Windows 用 ACL 只给当前用户；
 *   权限设置失败显式报错并删文件，不静默降级成宽松权限落盘；
 * - 内容永不回显：审计只记凭证名/用途/时长，日志只记路径；
 * - 删除失败显式提示（UserWarnings）并留审计，不静默残留。
 */
class InjectedCredentialFile internal constructor(
    val credentialName: String,
    val path: Path,
    private val dir: Path,
    private val startedAtMs: Long,
    private val audit: (credentialName: String, action: String) -> Unit,
    private val deleteFile: (Path) -> Boolean,
) : AutoCloseable {

    @Volatile
    private var closed = false

    /** 时长（毫秒），供审计与测试。 */
    fun durationMs(nowMs: Long = System.currentTimeMillis()): Long = nowMs - startedAtMs

    override fun close() {
        if (closed) return
        closed = true
        val fileGone = deleteWithRetry(path)
        val dirGone = deleteWithRetry(dir)
        if (fileGone && dirGone) {
            audit(credentialName, "file_inject_cleanup")
        } else {
            // 删除失败不静默：提示用户手动清理，审计留痕（只记路径不记内容）。
            audit(credentialName, "file_inject_cleanup_failed")
            UserWarnings.post(
                "⚠️ 凭证 $credentialName 的临时注入文件删除失败，请手动删除：$path",
            )
        }
    }

    private fun deleteWithRetry(target: Path): Boolean {
        repeat(3) { attempt ->
            if (runCatching { deleteFile(target) }.getOrDefault(false)) return true
            if (!Files.exists(target)) return true
            if (attempt < 2) Thread.sleep(50)
        }
        return !Files.exists(target)
    }
}

/** 文件注入器：[audit] 记凭证名与动作（不记内容）；[tempRoot] 可注入供测试。 */
class CredentialFileInjector(
    private val audit: (credentialName: String, action: String) -> Unit = { _, _ -> },
    private val tempRoot: Path = Path.of(System.getProperty("java.io.tmpdir")),
    private val deleteFile: (Path) -> Boolean = { Files.deleteIfExists(it) },
) {

    /**
     * 把 [value] 写成临时文件。文件名 = 净化后的凭证名 + [suffix]
     * （suffix 只允许 `.pem` 这类扩展名形状，防路径穿越）。
     * 写失败/权限失败抛异常且不留残文件。
     */
    fun inject(credentialName: String, value: String, suffix: String = ""): InjectedCredentialFile {
        require(SUFFIX_REGEX.matches(suffix)) { "文件后缀不合法: $suffix" }
        val safeName = credentialName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "credential" }
        val dir = createPrivateDir()
        val file = dir.resolve(safeName + suffix)
        try {
            Files.writeString(file, value)
            restrictToOwner(file, directory = false)
        } catch (e: Exception) {
            // 清理失败不静默残留含凭证的临时文件：显式提示手动删除。
            runCatching { Files.deleteIfExists(file) }
            runCatching { Files.deleteIfExists(dir) }
            if (Files.exists(file)) {
                UserWarnings.post(
                    "⚠️ 凭证 $credentialName 注入失败且临时文件删除失败，请手动删除：$file",
                )
            }
            throw IllegalStateException("凭证 $credentialName 文件注入失败：${e.message}", e)
        }
        audit(credentialName, CredentialPurpose.FILE_INJECT.action)
        return InjectedCredentialFile(
            credentialName = credentialName,
            path = file,
            dir = dir,
            startedAtMs = System.currentTimeMillis(),
            audit = audit,
            deleteFile = deleteFile,
        )
    }

    private fun createPrivateDir(): Path {
        repeat(10) {
            val candidate = tempRoot.resolve("yao-vault-" + randomToken())
            try {
                Files.createDirectory(candidate)
                restrictToOwner(candidate, directory = true)
                return candidate
            } catch (e: java.nio.file.FileAlreadyExistsException) {
                // 随机名撞了就换一个，不复用已有目录。
            } catch (e: Exception) {
                runCatching { Files.deleteIfExists(candidate) }
                if (Files.exists(candidate)) {
                    UserWarnings.post("⚠️ 凭证临时目录清理失败，请手动删除：$candidate")
                }
                throw IllegalStateException("创建凭证临时目录失败：${e.message}", e)
            }
        }
        throw IllegalStateException("创建凭证临时目录失败：随机名多次冲突")
    }

    private fun randomToken(): String {
        val bytes = ByteArray(9)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val SUFFIX_REGEX = Regex("^\\.[A-Za-z0-9]{1,10}$|^$")

        /**
         * 把文件/目录权限收紧到仅当前用户。
         * POSIX：目录 700、文件 600。Windows：ACL 只留当前用户全权。
         * 两条路都走不通时抛异常（调用方删文件报错），不静默放宽。
         */
        fun restrictToOwner(path: Path, directory: Boolean) {
            val posix = runCatching {
                Files.getFileAttributeView(path, java.nio.file.attribute.PosixFileAttributeView::class.java)
            }.getOrNull()
            if (posix != null) {
                val perms = if (directory) {
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE,
                    )
                } else {
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
                }
                Files.setPosixFilePermissions(path, perms)
                return
            }
            val acl = runCatching {
                Files.getFileAttributeView(path, java.nio.file.attribute.AclFileAttributeView::class.java)
            }.getOrNull() ?: throw IllegalStateException("当前文件系统不支持权限收紧：$path")
            val owner = acl.owner
            val entry = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(AclEntryPermission.entries.toSet())
                .build()
            acl.acl = listOf(entry)
        }

        /** 导出到用户指定持久路径时同样收紧权限（写完再收，失败删文件报错）。 */
        fun writeRestrictedFile(target: Path, value: String) {
            target.parent?.let { Files.createDirectories(it) }
            Files.writeString(target, value)
            try {
                restrictToOwner(target, directory = false)
            } catch (e: Exception) {
                runCatching { Files.deleteIfExists(target) }
                if (Files.exists(target)) {
                    UserWarnings.post(
                        "⚠️ 导出文件权限收紧失败且删除失败，请手动删除：$target",
                    )
                    throw IllegalStateException(
                        "导出文件权限收紧失败且未能删除，请手动删除 $target：${e.message}", e,
                    )
                }
                throw IllegalStateException("导出文件权限收紧失败，已删除：${e.message}", e)
            }
        }

        /** 命令输出遮罩：注入值若被命令回显，替换为占位符，内容永不回显。 */
        fun maskValues(text: String, values: Collection<String>): String {
            var result = text
            for (value in values) {
                if (value.length >= 4) result = result.replace(value, "***")
            }
            return result
        }
    }
}

/** 凭证支持的注入方式（供列表/UI 展示）：按类型给出，其余类型全支持。 */
fun injectionModes(type: String): List<String> = when (type) {
    CredentialType.SSH_KEY -> listOf("file", "ssh")
    CredentialType.TOTP -> listOf("local")
    CredentialType.CERTIFICATE, CredentialType.CERT_CHAIN,
    CredentialType.KUBECONFIG -> listOf("file")
    CredentialType.CLOUD_CREDENTIALS, CredentialType.CLOUD_AK -> listOf("env", "file")
    else -> listOf("env", "file", "http")
}

/** 临时注入文件是否仍存在（测试/诊断用，不读内容）。 */
fun InjectedCredentialFile.existsOnDisk(): Boolean = Files.exists(path) || File(path.toUri()).exists()
