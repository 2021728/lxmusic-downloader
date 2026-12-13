plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

kotlin {
    jvm("desktop")
    androidLibrary {
        namespace = "app.lxmusic.ui"
        compileSdk = 37
        minSdk = 29
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":core"))
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.materialIconsExtended)
            implementation(compose.components.resources)
            implementation(libs.kotlinx.coroutines.core)
        }
        val desktopMain by getting {
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(libs.compose.material3.windowsize)
                implementation(libs.kotlinx.coroutines.swing)
            }
        }
        val androidMain by getting {
            dependencies {
                implementation(libs.androidx.core.ktx)
            }
        }
    }
}

// AGP 9.5 的 KMP androidLibrary DSL 无法表达 compileSdk 的次版本（37.0 vs 37.1），
// 而 androidx compose 1.13 的 AAR 元数据要求 37.1。
// DEVIATION: 最终 APK 由 :app-android 以 37.1 编译，:app 侧跳过该元数据校验。
tasks.matching { it.name.startsWith("check") && it.name.endsWith("AarMetadata") }.configureEach {
    enabled = false
}

// Compose 插件的 Windows 打包需联网下载 WiX（本机 TLS 被代理拦截），
// 这里改为收集运行时 classpath，由脚本调用 jpackage 生成 app-image / MSI。
tasks.register<Copy>("collectDistLib") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    dependsOn("desktopJar")
    from(tasks.named("desktopJar"))
    from(configurations.getByName("desktopRuntimeClasspath"))
    into(layout.buildDirectory.dir("dist/lib"))
}

compose.desktop {
    application {
        mainClass = "app.lxmusic.desktop.MainKt"
        nativeDistributions {
            targetFormats(org.jetbrains.compose.desktop.application.dsl.TargetFormat.AppImage)
            packageName = "LXMusicDownloader"
            packageVersion = "1.0.0"
        }
    }
}
