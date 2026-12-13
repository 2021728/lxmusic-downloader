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
// 改为收集运行时 classpath，由脚本调用 jpackage 生成 app-image / MSI。
//
// ⚠️ 必须按 group 区分重名 jar：
// org.jetbrains.compose.runtime:runtime-desktop 是 4.9KB 的空壳，
// androidx.compose.runtime:runtime-desktop 才是真实现（811 个 class，含 Composer）。
// 直接 Copy 到同一目录会让空壳覆盖真包，打包版启动即
// NoClassDefFoundError: androidx/compose/runtime/Composer。
tasks.register("collectDistLib") {
    dependsOn("desktopJar")

    val jarFile = tasks.named<Jar>("desktopJar").flatMap { it.archiveFile }
    val runtimeClasspath = configurations.getByName("desktopRuntimeClasspath")
    val outDir = layout.buildDirectory.dir("dist/lib")

    doLast {
        val dir = outDir.get().asFile
        dir.deleteRecursively()
        dir.mkdirs()
        jarFile.get().asFile.copyTo(File(dir, "app-desktop.jar"), overwrite = true)

        val seen = mutableSetOf<String>()
        runtimeClasspath.resolvedConfiguration.resolvedArtifacts
            .sortedBy { it.file.name }
            .forEach { artifact ->
                val file = artifact.file
                if (!file.name.endsWith(".jar")) return@forEach
                val id = artifact.moduleVersion.id
                var target = File(dir, file.name)
                if (!seen.add(target.name)) {
                    target = File(dir, id.group.replace('.', '_') + "_" + file.name)
                    seen.add(target.name)
                }
                file.copyTo(target, overwrite = true)
            }
        logger.lifecycle("collectDistLib -> " + dir.absolutePath + " (" + (dir.listFiles()?.size ?: 0) + " files)")
    }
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
