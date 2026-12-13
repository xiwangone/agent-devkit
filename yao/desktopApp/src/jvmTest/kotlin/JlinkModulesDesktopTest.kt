import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 守卫：源码用到的非 java.base JDK 模块必须在 nativeDistributions modules 声明中，
 * 否则 jlink 裁剪的发行版运行时缺类崩溃（完整 JDK 单测覆盖不到）。
 */
class JlinkModulesDesktopTest {

    // 包前缀 -> JDK 模块（只列非 java.base；java.base 包不入表）
    private val packageToModule = listOf(
        "java.net.http" to "java.net.http",
        "java.sql" to "java.sql",
        "javax.sql" to "java.sql",
        "com.sun.net.httpserver" to "jdk.httpserver",
        "java.awt" to "java.desktop",
        "javax.swing" to "java.desktop",
        "javax.imageio" to "java.desktop",
        "javax.sound" to "java.desktop",
        "java.beans" to "java.desktop",
        "java.lang.management" to "java.management",
        "javax.management" to "java.management",
        "javax.naming" to "java.naming",
        "javax.xml" to "java.xml",
        "org.w3c.dom" to "java.xml",
        "org.xml.sax" to "java.xml",
        "java.rmi" to "java.rmi",
        "javax.rmi" to "java.rmi",
        "java.security.auth" to "java.base",
        "javax.security.auth" to "java.base",
        "javax.net" to "java.base",
        "java.util.logging" to "java.logging",
        "java.util.prefs" to "java.prefs",
        "javax.script" to "java.scripting",
        "javax.tools" to "java.compiler",
        "java.lang.instrument" to "java.instrument",
        "jdk." to "jdk.unsupported",
        "sun.misc" to "jdk.unsupported",
    )

    // Compose Desktop 打包默认包含的模块（jlink 基础集）
    private val defaultModules = setOf(
        "java.base", "java.desktop", "java.logging", "java.prefs",
        "java.xml", "jdk.unsupported", "java.datatransfer",
    )

    private fun projectRoot(): File {
        var dir = File(System.getProperty("user.dir")).absoluteFile
        repeat(6) {
            if (File(dir, "settings.gradle.kts").isFile &&
                File(dir, "desktopApp/build.gradle.kts").isFile
            ) return dir
            dir = dir.parentFile ?: fail("找不到项目根（user.dir=${System.getProperty("user.dir")}）")
        }
        fail("找不到项目根（user.dir=${System.getProperty("user.dir")}）")
    }

    @Test
    fun allUsedJdkModulesDeclaredForJlink() {
        val root = projectRoot()
        val buildFile = File(root, "desktopApp/build.gradle.kts").readText()
        val declared = Regex("""modules\(([^)]*)\)""").findAll(buildFile)
            .flatMap { m -> Regex(""""([^"]+)"""").findAll(m.groupValues[1]).map { it.groupValues[1] } }
            .toSet()

        val usedModules = mutableMapOf<String, MutableList<String>>()
        val importRegex = Regex("""(?m)^\s*import\s+([\w.]+)""")
        val fqnRegex = Regex("""\b(java|javax|jdk|com\.sun|sun|org\.w3c|org\.xml)\.[\w.]+""")
        listOf("desktopApp/src/jvmMain", "core/src").forEach { rel ->
            File(root, rel).walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .forEach { file ->
                    val text = file.readText()
                    val names = importRegex.findAll(text).map { it.groupValues[1] } +
                        fqnRegex.findAll(text).map { it.value }
                    names.forEach { name ->
                        packageToModule.firstOrNull { (pkg, _) ->
                            name == pkg || name.startsWith("$pkg.")
                        }?.let { (_, module) ->
                            usedModules.getOrPut(module) { mutableListOf() }
                                .add("${file.relativeTo(root).path}: $name")
                        }
                    }
                }
        }

        val missing = usedModules.keys - declared - defaultModules
        assertTrue(
            missing.isEmpty(),
            "jlink 未声明模块 $missing，引用示例：" +
                missing.joinToString { m -> "$m <- ${usedModules[m]?.firstOrNull()}" } +
                "；请在 desktopApp/build.gradle.kts nativeDistributions modules(...) 中补齐",
        )
        // 已知三处必须在声明中，防止误删
        listOf("java.net.http", "java.sql", "jdk.httpserver").forEach {
            assertTrue(it in declared, "modules 声明缺少 $it")
        }
    }
}
