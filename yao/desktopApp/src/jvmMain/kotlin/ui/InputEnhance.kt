package ui

import java.io.File

/**
 * 输入框增强纯函数：斜杠命令解析、@文件引用补全、粘贴图片判定。
 * 与组合层解耦便于单测；执行动作（新建会话/切换模型等）在界面层。
 */

/** 斜杠命令：name 小写不带斜杠，args 为命令后原文（已 trim）。 */
data class SlashCommand(val name: String, val args: String)

/** 支持的斜杠命令清单（名称 -> 说明），/help 展示与补全共用。 */
val SLASH_COMMANDS: List<Pair<String, String>> = listOf(
    "new" to "新建会话",
    "clear" to "清空当前会话消息",
    "model" to "切换模型（/model 模型名片段，空开模型菜单）",
    "settings" to "打开设置",
    "browser" to "打开内嵌浏览器（可带网址）",
    "theme" to "切换主题（/theme 主题 id，空列出可用主题）",
    "translate" to "翻译文本（/translate 目标语言 文本，如 /translate en 你好）",
    "stop" to "停止生成",
    "help" to "列出斜杠命令",
)

/**
 * 解析斜杠命令：整段输入以 / 开头且命令名在清单内才算命令；
 * 未知 /xxx 不拦截（按普通消息发送，如路径/代码片段），返回 null。
 */
fun parseSlashCommand(input: String): SlashCommand? {
    val text = input.trim()
    if (!text.startsWith("/") || text.length < 2) return null
    val firstSpace = text.indexOfFirst { it.isWhitespace() }
    val name = (if (firstSpace < 0) text.substring(1) else text.substring(1, firstSpace))
        .lowercase()
    if (SLASH_COMMANDS.none { it.first == name }) return null
    val args = if (firstSpace < 0) "" else text.substring(firstSpace + 1).trim()
    return SlashCommand(name, args)
}

/** /translate 参数解析：首词是语言（代码/名称）则拆出，否则整段按默认目标语言。 */
fun parseTranslateArgs(args: String, defaultTarget: String): Pair<String, String> {
    val text = args.trim()
    if (text.isEmpty()) return defaultTarget to ""
    val firstSpace = text.indexOfFirst { it.isWhitespace() }
    if (firstSpace > 0) {
        val head = text.substring(0, firstSpace)
        val known = smalltools.TRANSLATE_LANGUAGES.any {
            it.first.equals(head, ignoreCase = true) || it.second == head
        } || head in setOf("中文", "英文", "英语", "日文", "日语", "韩文", "韩语")
        if (known) {
            return smalltools.normalizeLanguage(head) to text.substring(firstSpace + 1).trim()
        }
    }
    return defaultTarget to text
}

/**
 * 提取输入末尾正在输入的 @引用片段：最后一个 @ 后无空白且位于词首
 * （行首或空白后）才算；返回查询串（可为空串表示刚打 @），无则 null。
 */
fun trailingAtQuery(input: String): String? {
    val at = input.lastIndexOf('@')
    if (at < 0) return null
    if (at > 0 && !input[at - 1].isWhitespace()) return null
    val query = input.substring(at + 1)
    if (query.any { it.isWhitespace() }) return null
    return query
}

/** 用选中的文件路径替换末尾 @片段，补尾随空格方便继续输入。 */
fun applyAtCompletion(input: String, relativePath: String): String {
    val at = input.lastIndexOf('@')
    if (at < 0) return input
    return input.substring(0, at) + "@" + relativePath + " "
}

/** 从输入中提取全部 @文件引用（去重保序），发送时附引用说明。 */
fun extractAtReferences(input: String): List<String> =
    Regex("""(?:^|\s)@([^\s@]+)""").findAll(input)
        .map {
            it.groupValues[1]
                .takeWhile { ch -> ch !in "，。；、：？！,;:!?()（）[]【】\"'“”‘’" }
        }
        .filter { it.isNotBlank() }
        .distinct()
        .toList()

/**
 * 工作区文件候选：递归收集相对路径（跳过隐藏目录与构建产物目录），
 * 按查询子串过滤（不分大小写），文件名命中优先，封顶条数。
 */
fun fileCompletionCandidates(
    root: File,
    query: String,
    limit: Int = 8,
    maxScan: Int = 4000,
): List<String> {
    if (!root.isDirectory) return emptyList()
    val skipDirs = setOf(".git", ".yao", "build", "node_modules", ".gradle", "target")
    val collected = mutableListOf<String>()
    val stack = ArrayDeque<File>()
    stack.add(root)
    var scanned = 0
    while (stack.isNotEmpty() && scanned < maxScan) {
        val dir = stack.removeLast()
        val children = dir.listFiles()?.sortedBy { it.name.lowercase() } ?: continue
        for (child in children) {
            scanned += 1
            if (scanned >= maxScan) break
            if (child.isDirectory) {
                if (child.name !in skipDirs && !child.name.startsWith(".")) {
                    stack.add(child)
                }
            } else if (child.isFile) {
                collected += child.relativeTo(root).path.replace(File.separatorChar, '/')
            }
        }
    }
    val q = query.trim().lowercase()
    if (q.isEmpty()) return collected.sorted().take(limit)
    return collected
        .filter { it.lowercase().contains(q) }
        .sortedWith(
            compareBy<String> { !it.substringAfterLast('/').lowercase().contains(q) }
                .thenBy { it.length }
                .thenBy { it.lowercase() },
        )
        .take(limit)
}

/** 粘贴图片判定：剪贴板含图片数据即走附件（截图/复制图片），纯文本走默认粘贴。 */
fun shouldAttachPastedImage(hasImageFlavor: Boolean, hasTextFlavor: Boolean): Boolean =
    hasImageFlavor

/** 粘贴图片落盘文件名（时间戳 + 序号防重名）。 */
fun pastedImageFileName(nowMillis: Long, sequence: Int): String =
    "paste-$nowMillis${if (sequence > 0) "-$sequence" else ""}.png"
