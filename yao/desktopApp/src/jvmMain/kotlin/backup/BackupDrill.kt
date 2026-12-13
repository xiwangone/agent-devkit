package backup

import java.nio.file.Files
import java.nio.file.Path

/**
 * 备份恢复演练：在调用方给的临时目录里造一份样本工作区，
 * 导出备份 → 恢复到另一临时工作区 → 逐文件校验内容一致。
 * 全程只动临时目录，不读不写真实数据；任一步不一致抛错明示。
 */
data class BackupDrillResult(
    val fileCount: Int,
    val verifiedFiles: List<String>,
)

object BackupDrill {

    /** 样本文件（相对工作区根）：配置段 + 工作区文件各一份。 */
    private val SAMPLES: Map<String, String> = linkedMapOf(
        ".yao/sessions.json" to """[{"id":"drill","title":"演练会话","messages":[]}]""",
        ".yao/settings.json" to """{"drill":true}""",
        "notes/drill.md" to "# 备份演练\n往返校验样本。\n",
    )

    fun run(tempRoot: Path): BackupDrillResult {
        val source = tempRoot.resolve("drill-source")
        val target = tempRoot.resolve("drill-target")
        val archive = tempRoot.resolve("drill-backup.zip")
        SAMPLES.forEach { (rel, content) ->
            val file = source.resolve(rel)
            Files.createDirectories(file.parent)
            Files.writeString(file, content)
        }
        val exported = DesktopBackup.export(
            workspaceRoot = source,
            target = archive,
            password = null,
            includeWorkspace = true,
        )
        check(Files.isRegularFile(archive) && Files.size(archive) > 0) {
            "备份演练失败：导出包未生成（$archive）"
        }
        val restored = DesktopBackup.import(
            workspaceRoot = target,
            source = archive,
            password = null,
        )
        val verified = SAMPLES.map { (rel, content) ->
            val file = target.resolve(rel)
            check(Files.isRegularFile(file)) {
                "备份演练失败：恢复后缺少 $rel"
            }
            check(Files.readString(file) == content) {
                "备份演练失败：恢复后 $rel 内容与样本不一致"
            }
            rel
        }
        check(exported.fileCount == SAMPLES.size && restored.fileCount == SAMPLES.size) {
            "备份演练失败：文件数不一致（导出 ${exported.fileCount}，" +
                "恢复 ${restored.fileCount}，样本 ${SAMPLES.size}）"
        }
        return BackupDrillResult(fileCount = restored.fileCount, verifiedFiles = verified)
    }
}
