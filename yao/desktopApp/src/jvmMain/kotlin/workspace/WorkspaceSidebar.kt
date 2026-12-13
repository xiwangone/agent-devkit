package workspace

import ui.uiText
import ui.uiTextFormat

import ChatSession
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import ui.EmptyState
import ui.toolCardSummary
import java.awt.Desktop
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * 对话页右侧工作区侧边栏：文件树 / git diff / 操作记录三页签。
 * 只读展示（打开文件走系统默认程序），不改工作区内容。
 */

enum class SidebarTab(val key: String, val label: String) {
    FILES("files", "文件"),
    DIFF("diff", "变更"),
    OPS("ops", "操作"),
    DETAIL("detail", "详情"),
    ;

    companion object {
        fun fromKey(key: String): SidebarTab =
            entries.firstOrNull { it.key == key.lowercase() } ?: FILES
    }
}

/** 窄窗口自动收起侧边栏的宽度阈值（dp）。 */
const val SIDEBAR_AUTO_COLLAPSE_WIDTH_DP = 980

fun sidebarShouldAutoCollapse(windowWidthDp: Int): Boolean =
    windowWidthDp in 1 until SIDEBAR_AUTO_COLLAPSE_WIDTH_DP

data class FileTreeEntry(
    val relativePath: String,
    val isDirectory: Boolean,
    val depth: Int,
    val sizeBytes: Long,
)

/** 工作区文件树（深度/条数封顶，隐藏 .git 与构建产物目录）。 */
fun listWorkspaceFiles(
    root: Path,
    maxDepth: Int = 4,
    maxEntries: Int = 500,
): List<FileTreeEntry> {
    if (!Files.isDirectory(root)) return emptyList()
    val skip = setOf(".git", "build", ".gradle", "node_modules", ".yao")
    val out = mutableListOf<FileTreeEntry>()
    fun walk(dir: Path, depth: Int) {
        if (depth > maxDepth || out.size >= maxEntries) return
        val children = runCatching {
            Files.list(dir).use { stream -> stream.toList() }
        }.onFailure { error ->
            applog.AppLog.w("工作区") { "目录列举失败（$dir）: ${error.message}" }
        }.getOrDefault(emptyList())
            .filter { it.name !in skip }
            .sortedWith(compareByDescending<Path> { it.isDirectory() }.thenBy { it.name.lowercase() })
        for (child in children) {
            if (out.size >= maxEntries) return
            val rel = root.relativize(child).joinToString("/")
            val isDir = child.isDirectory()
            out += FileTreeEntry(
                relativePath = rel,
                isDirectory = isDir,
                depth = depth,
                sizeBytes = if (isDir) 0 else runCatching { Files.size(child) }.getOrDefault(0),
            )
            if (isDir) walk(child, depth + 1)
        }
    }
    walk(root, 0)
    return out
}

data class GitChange(val status: String, val path: String)

data class GitDiffResult(
    val isRepo: Boolean,
    val changes: List<GitChange>,
    val diffText: String,
    val message: String = "",
)

/** 解析 `git status --porcelain` 输出（含重命名 `old -> new`）。 */
fun parseGitStatus(output: String): List<GitChange> =
    output.lineSequence().filter { it.length > 3 }.map { line ->
        val status = line.substring(0, 2).trim().ifBlank { "?" }
        var path = line.substring(3).trim()
        if (" -> " in path) path = path.substringAfter(" -> ").trim()
        GitChange(status, path.trim('"'))
    }.toList()

/** 解析 unified diff：统计文件数与增删行，供侧边栏摘要。 */
data class DiffStats(val files: Int, val added: Int, val removed: Int)

fun diffStats(diffText: String): DiffStats {
    var files = 0
    var added = 0
    var removed = 0
    diffText.lineSequence().forEach { line ->
        when {
            line.startsWith("diff --git ") -> files++
            line.startsWith("+") && !line.startsWith("+++") -> added++
            line.startsWith("-") && !line.startsWith("---") -> removed++
        }
    }
    return DiffStats(files, added, removed)
}

private fun runGit(root: Path, vararg args: String): Pair<Int, String> {
    val process = ProcessBuilder(listOf("git") + args)
        .directory(root.toFile())
        .redirectErrorStream(true)
        .start()
    val text = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
    val finished = process.waitFor(15, TimeUnit.SECONDS)
    if (!finished) {
        process.destroyForcibly()
        return -1 to "git 命令超时"
    }
    return process.exitValue() to text
}

/** 读取工作区 git 变更与 diff（封顶 60k 字）；非 git 目录显式提示。 */
fun loadGitDiff(root: Path, maxDiffChars: Int = 60_000): GitDiffResult {
    if (!Files.isDirectory(root)) {
        return GitDiffResult(false, emptyList(), "", "工作区目录不存在：$root")
    }
    val (probeCode, _) = runCatching { runGit(root, "rev-parse", "--is-inside-work-tree") }
        .getOrElse { return GitDiffResult(false, emptyList(), "", "git 不可用：${it.message}") }
    if (probeCode != 0) {
        return GitDiffResult(false, emptyList(), "", "当前工作区不是 git 仓库，无变更可显示。")
    }
    val (_, statusOut) = runGit(root, "status", "--porcelain")
    val changes = parseGitStatus(statusOut)
    val (_, diffOut) = runGit(root, "diff", "HEAD", "--stat")
    val (_, patchOut) = runGit(root, "diff", "HEAD")
    val combined = buildString {
        if (diffOut.isNotBlank()) appendLine(diffOut.trimEnd())
        if (patchOut.isNotBlank()) {
            if (isNotEmpty()) appendLine()
            append(patchOut)
        }
    }
    val truncated = combined.length > maxDiffChars
    return GitDiffResult(
        isRepo = true,
        changes = changes,
        diffText = combined.take(maxDiffChars) +
            if (truncated) "\n…（diff 过长已截断）" else "",
        message = if (changes.isEmpty()) "工作区干净，无未提交变更。" else "",
    )
}

data class OperationEntry(val toolName: String, val summary: String, val executed: Boolean)

/** 本会话工具操作流水（按消息顺序，入参经摘要函数遮罩）。 */
fun sessionOperations(session: ChatSession): List<OperationEntry> =
    session.messages.flatMap { message ->
        message.parts.filterIsInstance<UIMessagePart.Tool>().map { tool ->
            OperationEntry(
                toolName = tool.toolName,
                summary = toolCardSummary(tool.toolName, tool.input),
                executed = tool.isExecuted,
            )
        }
    }

@Composable
fun WorkspaceSidebar(
    root: Path,
    session: ChatSession,
    tab: SidebarTab,
    onTabChange: (SidebarTab) -> Unit,
    detailContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.width(300.dp).fillMaxHeight(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SidebarTab.entries.forEach { entry ->
                if (entry == tab) {
                    OutlinedButton(onClick = { onTabChange(entry) }) { Text(entry.label) }
                } else {
                    TextButton(onClick = { onTabChange(entry) }) { Text(entry.label) }
                }
            }
        }
        HorizontalDivider()
        when (tab) {
            SidebarTab.FILES -> FilesTab(root)
            SidebarTab.DIFF -> DiffTab(root)
            SidebarTab.OPS -> OpsTab(session)
            SidebarTab.DETAIL -> detailContent()
        }
    }
}

@Composable
private fun FilesTab(root: Path) {
    var refresh by remember(root) { mutableStateOf(0) }
    val entries by produceState(emptyList<FileTreeEntry>(), root, refresh) {
        value = withContext(Dispatchers.IO) { listWorkspaceFiles(root) }
    }
    var hint by remember { mutableStateOf("") }
    Row {
        Text(
            uiTextFormat("工作区文件（{0}）", entries.size),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = { refresh++ }) { Text(uiText("刷新")) }
    }
    if (hint.isNotEmpty()) {
        Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    if (entries.isEmpty()) {
        EmptyState(title = "工作区为空", hint = "文件会显示在这里，点击文件用系统默认程序打开。")
        return
    }
    LazyColumn(modifier = Modifier.fillMaxHeight()) {
        items(entries, key = { it.relativePath }) { entry ->
            Text(
                text = uiText("  ").repeat(entry.depth) +
                    (if (entry.isDirectory) "📁 " else "📄 ") + entry.relativePath +
                    if (!entry.isDirectory && entry.sizeBytes > 0) uiTextFormat("  ({0} B)", entry.sizeBytes) else uiText(""),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth()
                    .clickable(enabled = !entry.isDirectory) {
                        hint = runCatching {
                            Desktop.getDesktop().open(root.resolve(entry.relativePath).toFile())
                            ""
                        }.getOrElse { "打开失败：${it.message}" }
                    }
                    .padding(vertical = 2.dp),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun DiffTab(root: Path) {
    var refresh by remember(root) { mutableStateOf(0) }
    val result by produceState<GitDiffResult?>(null, root, refresh) {
        value = withContext(Dispatchers.IO) { loadGitDiff(root) }
    }
    Row {
        Text(uiText("git 变更"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        TextButton(onClick = { refresh++ }) { Text(uiText("刷新")) }
    }
    val current = result
    if (current == null) {
        Text(uiText("读取中…"), style = MaterialTheme.typography.bodySmall)
        return
    }
    if (!current.isRepo) {
        EmptyState(title = "无 git 变更", hint = current.message)
        return
    }
    if (current.message.isNotEmpty()) {
        Text(current.message, style = MaterialTheme.typography.bodySmall)
    }
    current.changes.forEach { change ->
        Text(
            uiTextFormat("{0}  {1}", change.status, change.path),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            maxLines = 1,
        )
    }
    if (current.diffText.isNotBlank()) {
        val stats = diffStats(current.diffText)
        Text(
            uiTextFormat("diff：{0} 文件 +{1} −{2}", stats.files, stats.added, stats.removed),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SelectionContainer {
            Text(
                current.diffText,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxHeight().verticalScroll(rememberScrollState()),
            )
        }
    }
}

@Composable
private fun OpsTab(session: ChatSession) {
    val ops = remember(session.id, session.messages.size) { sessionOperations(session) }
    Text(uiTextFormat("本会话操作（{0}）", ops.size), style = MaterialTheme.typography.titleSmall)
    if (ops.isEmpty()) {
        EmptyState(title = "尚无工具操作", hint = "本会话的工具调用会按顺序列在这里。")
        return
    }
    LazyColumn(modifier = Modifier.fillMaxHeight()) {
        items(ops) { op ->
            Column(Modifier.padding(vertical = 3.dp)) {
                Text(
                    uiTextFormat("{0} {1}", if (op.executed) "✓" else "…", op.toolName),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
                if (op.summary.isNotBlank()) {
                    Text(
                        op.summary,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                    )
                }
            }
        }
    }
}
