import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.agenttools.AgentWorkspaceIO
import me.rerere.workspace.WorkspaceFileEntry
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlin.io.path.isDirectory
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.name

/**
 * Yao 桌面版的工作区适配层：把 agent-tools 的薄接口落到真实文件系统。
 *
 * 设计约束（全部来自 fork 内核 ConfigTools/OffloadTools 的隐式契约，改之前先读那边注释）：
 * 1. 路径是「相对工作区根」的正斜杠路径，如 config/settings.json、offloads/xxx.md。
 * 2. readText 在「不存在」与「读失败」时都抛 IOException；ConfigStore 靠 listFiles
 *    核对存在性来区分（fail-closed）。因此 listFiles 返回的 entry.path 必须与
 *    传入 path 完全同形，否则 fileExists 永远为 false。
 * 3. 父目录不存在时，listFiles 必须抛 IllegalArgumentException("Path does not exist: <dir>")，
 *    且 <dir> 不带尾斜杠 —— ConfigStore.fileExists 用精确字符串比对这个消息来放行首次写入。
 * 4. 写入上限 2MB，与 OffloadTools 描述里的 workspace write limit 对齐。
 * 5. 任何路径逃逸（..、绝对路径、软链）都必须拒绝：内核是沙箱语义，宿主不能开口子。
 */
class FileSystemWorkspaceIO(
    root: Path = defaultRoot(),
) : AgentWorkspaceIO {

    val rootPath: Path = root.toAbsolutePath().normalize().let { base ->
        Files.createDirectories(base)
        // 若根本身是软链，固定解析到真实位置，避免后续 startsWith 判定被绕过
        base.toRealPath()
    }

    override suspend fun writeText(path: String, text: String, overwrite: Boolean) {
        withContext(Dispatchers.IO) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_WRITE_BYTES) {
                "Workspace write limit exceeded: ${bytes.size} bytes > $MAX_WRITE_BYTES"
            }
            val target = resolve(path)
            val parent = target.parent
            // 先查已有祖先链上的软链，再建目录：中间目录是预置软链时，
            // 不能先在根外把目录建出来才报错。
            rejectSymlinks(parent)
            Files.createDirectories(parent)
            rejectSymlinks(parent)
            if (Files.isSymbolicLink(target)) {
                throw IOException("Refusing to write through symlink: $path")
            }
            if (!overwrite && Files.exists(target)) {
                throw FileAlreadyExistsException(target.toString())
            }

            // 原子替换：先写同目录临时文件再 move，避免写一半留下损坏的 settings.json
            val tmp = parent.resolve(".${target.name}.${UUID.randomUUID()}.tmp")
            try {
                Files.write(tmp, bytes)
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(tmp)
            }
            Unit
        }
    }

    override suspend fun readText(path: String): String = withContext(Dispatchers.IO) {
        val target = resolve(path)
        rejectSymlinks(target.parent)
        if (Files.isSymbolicLink(target)) {
            throw IOException("Refusing to read through symlink: $path")
        }
        if (!Files.exists(target) || Files.isDirectory(target)) {
            throw NoSuchFileException(target.toString())
        }
        // 先查大小再读入，避免超大文件全量进内存后才发现超限
        val size = Files.size(target)
        require(size <= MAX_READ_BYTES) { "File too large to read: $path ($size bytes)" }
        val bytes = Files.readAllBytes(target)
        String(bytes, Charsets.UTF_8)
    }

    override suspend fun listFiles(path: String): List<WorkspaceFileEntry> = withContext(Dispatchers.IO) {
        val key = normalizeKey(path)
        val dir = if (key.isEmpty()) rootPath else resolve(key)
        if (!Files.exists(dir) || !Files.isDirectory(dir)) {
            throw IllegalArgumentException("Path does not exist: $key")
        }
        rejectSymlinks(dir)
        Files.list(dir).use { stream ->
            stream.map { child ->
                val attrs = Files.readAttributes(child, BasicFileAttributes::class.java)
                WorkspaceFileEntry(
                    path = relativePath(child),
                    name = child.name,
                    isDirectory = attrs.isDirectory,
                    sizeBytes = attrs.size(),
                    updatedAt = attrs.lastModifiedTime().toMillis(),
                    isSymlink = Files.isSymbolicLink(child),
                )
            }.toList().sortedBy { it.path }
        }
    }

    /** 把内核给的相对路径解析到根内，任何逃逸尝试都直接拒绝。 */
    private fun resolve(path: String): Path {
        val key = normalizeKey(path)
        require(key.isNotEmpty()) { "Empty workspace path" }
        val target = rootPath.resolve(key).normalize()
        if (!target.startsWith(rootPath)) {
            throw IllegalArgumentException("Path escapes workspace root: $path")
        }
        return target
    }

    /**
     * 本地工具（文件/终端）用：把相对路径解析到根内并做软链检查。
     * [allowRoot] 时空路径指根目录本身（列目录用）。
     */
    fun resolveToolPath(path: String, allowRoot: Boolean = false): Path {
        if (allowRoot && path.isBlank()) return rootPath
        val target = resolve(path)
        rejectSymlinks(target.parent)
        if (Files.isSymbolicLink(target)) {
            throw IOException("Refusing to operate through symlink: $path")
        }
        return target
    }

    /**
     * 统一成正斜杠相对路径。绝对路径（POSIX / 开头、UNC、盘符）明确拒绝，
     * 不降级为相对路径；.. 与 . 段、Windows 保留名、段尾点/空格一并拒绝，
     * 避免在 Windows 上产生怪异映射。
     */
    private fun normalizeKey(path: String): String {
        val unified = path.replace('\\', '/')
        if (unified.startsWith("/") || unified.contains(":")) {
            throw IllegalArgumentException("Absolute path is not allowed in workspace: $path")
        }
        val segments = unified.trim('/').split('/').filter { it.isNotEmpty() }
        for (segment in segments) {
            if (segment == ".." || segment == ".") {
                throw IllegalArgumentException("Path traversal is not allowed: $path")
            }
            if (segment.endsWith('.') || segment.endsWith(' ')) {
                throw IllegalArgumentException("Path segment must not end with dot or space: $path")
            }
            val stem = segment.substringBefore('.').uppercase()
            if (stem in WINDOWS_RESERVED_NAMES) {
                throw IllegalArgumentException("Windows reserved name is not allowed: $path")
            }
        }
        return segments.joinToString("/")
    }

    private fun relativePath(child: Path): String =
        rootPath.relativize(child.toAbsolutePath().normalize()).joinToString("/")

    /** 从目标逐级向上检查到根，任一环是软链就拒绝（fork 对软链是 fail-closed 口径）。 */
    private fun rejectSymlinks(start: Path?) {
        var cursor = start?.toAbsolutePath()?.normalize()
        while (cursor != null && cursor.startsWith(rootPath)) {
            if (Files.exists(cursor) && cursor.isSymbolicLink()) {
                throw IOException("Symlink in workspace path is not allowed: $cursor")
            }
            if (cursor == rootPath) break
            cursor = cursor.parent
        }
    }

    companion object {
        const val MAX_WRITE_BYTES = 2 * 1024 * 1024
        const val MAX_READ_BYTES = 8 * 1024 * 1024

        private val WINDOWS_RESERVED_NAMES: Set<String> =
            setOf("CON", "PRN", "AUX", "NUL") +
                (1..9).map { "COM$it" } + (1..9).map { "LPT$it" }

        /** 向导选定的工作区标记文件（用户目录下，重启后生效）。 */
        fun workspaceMarkerFile(): Path =
            Paths.get(System.getProperty("user.home"), ".yao", "workspace-path.txt")

        /** 写入工作区选择标记；下次启动 defaultRoot 优先采用（环境变量仍最高）。 */
        fun saveWorkspaceChoice(path: Path) {
            val marker = workspaceMarkerFile()
            Files.createDirectories(marker.parent)
            Files.writeString(marker, path.toAbsolutePath().normalize().toString())
        }

        fun defaultRoot(): Path {
            val fromEnv = System.getenv("YAO_WORKSPACE")
            if (!fromEnv.isNullOrBlank()) return Paths.get(fromEnv)
            // 首次向导选定的工作区：标记存在且非空时采用，读失败显式忽略
            // 并回退默认（标记损坏不应让应用起不来）。
            val chosen = runCatching {
                val marker = workspaceMarkerFile()
                if (Files.exists(marker)) Files.readString(marker).trim() else ""
            }.getOrDefault("")
            if (chosen.isNotBlank()) return Paths.get(chosen)
            val os = System.getProperty("os.name").orEmpty().lowercase()
            return if (os.contains("windows")) {
                Paths.get("C:/workspace/yao-data")
            } else {
                Paths.get(System.getProperty("user.home"), ".yao", "workspace")
            }
        }
    }
}
