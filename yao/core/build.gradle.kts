plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
}

// 内核模块：纯 JVM，无平台 UI 依赖。版本与主仓 gradle/libs.versions.toml 对齐。
kotlin {
    jvm()
    sourceSets {
        jvmMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
            implementation("com.squareup.okhttp3:okhttp:5.4.0")
            implementation("com.squareup.okhttp3:okhttp-sse:5.4.0")
            implementation("org.apache.commons:commons-text:1.15.0")
        }
    }
}
