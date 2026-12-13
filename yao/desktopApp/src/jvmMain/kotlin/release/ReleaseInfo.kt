package release

import YaoConfig
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 一条第三方组件的许可证记录；[bundled] 为 false 表示系统组件、不随包分发。 */
data class LicenseEntry(
    val name: String,
    val version: String,
    val license: String,
    val bundled: Boolean = true,
    val note: String = "",
)

/**
 * 版本信息页数据：版本取 [YaoConfig.VERSION]；构建时间运行时取
 * 代码包文件（jar/发行目录）的修改时间，取不到明示未知，不编造。
 * 许可证清单与 desktopApp/core 的构建声明逐项对应；零新增依赖时
 * 本清单即全部捆绑组件，系统组件单独标注不捆绑。
 */
object ReleaseInfo {
    val version: String get() = YaoConfig.VERSION

    /** 包文件修改时间（epoch 毫秒）；定位不到代码源返回 null。 */
    fun packageTimeMillis(
        codeSource: File? = runCatching {
            File(
                ReleaseInfo::class.java.protectionDomain.codeSource.location.toURI(),
            )
        }.getOrNull(),
    ): Long? {
        val file = codeSource ?: return null
        if (!file.exists()) return null
        val modified = file.lastModified()
        return modified.takeIf { it > 0 }
    }

    /** 构建/包时间展示文本；未知时明示，不用当前时间冒充。 */
    fun buildTimeText(millis: Long? = packageTimeMillis()): String {
        if (millis == null) return "未知（未能定位代码包文件时间）"
        val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault())
        return formatter.format(Instant.ofEpochMilli(millis)) +
            "（运行时取包文件时间）"
    }

    val licenses: List<LicenseEntry> = listOf(
        LicenseEntry("Kotlin 标准库与协程/序列化/日期库", "2.5.0 / 1.11.0 / 0.8.0", "Apache-2.0"),
        LicenseEntry("Compose Multiplatform（UI/Foundation/Material3/Desktop）", "1.13.0", "Apache-2.0"),
        LicenseEntry("OkHttp / OkHttp SSE", "5.4.0", "Apache-2.0"),
        LicenseEntry("Ktor 客户端与内嵌服务（CIO）", "3.6.2", "Apache-2.0"),
        LicenseEntry("kotlinx-io", "0.9.3", "Apache-2.0"),
        LicenseEntry("MCP Kotlin SDK 客户端", "0.15.0", "MIT"),
        LicenseEntry("Jsoup", "1.23.2", "MIT"),
        LicenseEntry("JSch（mwiede 分支）", "2.28.9", "BSD-3-Clause"),
        LicenseEntry(
            "JNA", "5.17.0", "Apache-2.0",
            note = "双许可组件，本应用按 Apache-2.0 使用",
        ),
        LicenseEntry("SQLite JDBC（xerial）", "3.51.1.0", "Apache-2.0"),
        LicenseEntry("Apache Commons Text", "1.15.0", "Apache-2.0"),
        LicenseEntry(
            "JDK 运行时（jlink 裁剪后随发行包）", "17+", "GPL-2.0 with Classpath Exception",
            note = "仅发行包内嵌运行时适用；源码包不含 JDK",
        ),
        LicenseEntry(
            "tesseract（本地 OCR，可选）", "系统版本", "Apache-2.0",
            bundled = false, note = "零捆绑：调用系统已装命令，缺失时显式提示",
        ),
        LicenseEntry(
            "libsecret-tools / python3-gi + at-spi2-core / grim / ydotool",
            "系统版本", "各发行版许可证",
            bundled = false, note = "零捆绑：Linux 可选系统组件，缺失时显式提示回退",
        ),
        LicenseEntry(
            "security / osascript / screencapture / launchctl（macOS 系统命令）",
            "系统版本", "Apple 系统组件条款",
            bundled = false, note = "零捆绑：Keychain/辅助功能/截图/LaunchAgent，缺失或未授权时显式提示",
        ),
        LicenseEntry(
            "尾网桥（tailnet/ Go 源码，单独构建）", "随源码", "见 tailnet/go.mod 各依赖",
            bundled = false, note = "不进桌面发行包；用户自行构建放置后才启用",
        ),
    )

    fun licenseSummaryText(): String = licenses.joinToString("\n") { entry ->
        val scope = if (entry.bundled) "捆绑" else "不捆绑（系统组件）"
        val note = if (entry.note.isBlank()) "" else "；${entry.note}"
        "· ${entry.name} ${entry.version} — ${entry.license}（$scope$note）"
    }
}
