import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
    id("org.jetbrains.compose")
}

kotlin {
    jvm()
    sourceSets {
        jvmMain.dependencies {
            // CMP 1.13 起统一发布全平台 artifact，打包时自动剔除无关 OS 二进制
            implementation("org.jetbrains.compose.ui:ui:1.13.0")
            implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
            implementation("org.jetbrains.compose.material3:material3:1.13.0")
            implementation("org.jetbrains.compose.desktop:desktop:1.13.0")
            implementation(project(":core"))
            // 版本与主仓 gradle/libs.versions.toml 对齐
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
            implementation("com.squareup.okhttp3:okhttp:5.4.0")
            implementation("com.squareup.okhttp3:okhttp-sse:5.4.0")
            implementation("com.github.mwiede:jsch:2.28.9")
            implementation("net.java.dev.jna:jna:5.17.0")
            // MCP 客户端（MIT）与 ktor 传输（Apache-2.0），版本与主仓对齐
            implementation("io.modelcontextprotocol:kotlin-sdk-client:0.15.0")
            implementation("io.ktor:ktor-client-core:3.6.2")
            implementation("io.ktor:ktor-client-okhttp:3.6.2")
            implementation("io.ktor:ktor-client-content-negotiation:3.6.2")
            implementation("io.ktor:ktor-serialization-kotlinx-json:3.6.2")
            implementation("org.jetbrains.kotlinx:kotlinx-io-core:0.9.3")
            // 搜索结果页解析（MIT），版本与主仓对齐
            implementation("org.jsoup:jsoup:1.23.2")
            // 内嵌 Web 服务（Apache-2.0），版本与主仓 ktor 对齐
            implementation("io.ktor:ktor-server-core:3.6.2")
            implementation("io.ktor:ktor-server-cio:3.6.2")
            // 安卓备份会话库只读解析（Apache-2.0）
            implementation("org.xerial:sqlite-jdbc:3.51.1.0")
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

compose.desktop {
    application {
        mainClass = "MainKt"
        nativeDistributions {
            // Windows: Msi/Exe；Linux: Deb/AppImage；macOS: Dmg（须在对应 OS 上打包，jpackage 不交叉）
            targetFormats(
                TargetFormat.Msi, TargetFormat.Exe,
                TargetFormat.Deb, TargetFormat.AppImage,
                TargetFormat.Dmg,
            )
            packageName = "Yao"
            packageVersion = "0.30.0"
            vendor = "Yao"
            description = "Yao desktop assistant"
            // jlink 裁剪运行时须显式声明源码用到的非默认 JDK 模块，缺失时发行版运行时崩溃
            modules("java.net.http", "java.sql", "jdk.httpserver", "java.management")
            linux {
                packageName = "yao"
                menuGroup = "Utility"
                appCategory = "Utility"
                iconFile.set(project.file("src/jvmMain/resources/yao.png"))
                // 运行时系统组件（可选，缺失时应用内显式提示回退）：
                // libsecret-tools（Secret Service）、python3-gi + at-spi2-core（AT-SPI）、
                // grim（Wayland 截图）、ydotool（Wayland 键鼠）
                debMaintainer = "Yao"
            }
            windows {
                menuGroup = "Yao"
            }
            macOS {
                bundleID = "com.yao.desktop"
                // CI 验证用：macOS jpackage 不接受 0 开头版本号
                packageVersion = "1.30.0"
                appCategory = "public.app-category.utilities"
                // 运行时系统组件（可选，缺失/未授权时应用内显式提示）：
                // security（Keychain）、osascript（辅助功能）、screencapture（截图）
                // 未做代码签名/公证：首次打开需在系统设置中允许（交付说明注明）
            }
        }
    }
}
