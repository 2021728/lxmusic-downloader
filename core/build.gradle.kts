plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.sqldelight)
}

kotlin {
    jvm()
    androidLibrary {
        namespace = "app.lxmusic.core"
        compileSdk = 37
        minSdk = 29
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        val jvmAndroidMain by creating {
            dependsOn(sourceSets.getByName("commonMain"))
        }
        getByName("jvmMain").dependsOn(jvmAndroidMain)
        getByName("androidMain").dependsOn(jvmAndroidMain)

        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
            api(libs.ktor.client.core)
            implementation(libs.quickjs.kt)
            implementation(libs.sqldelight.runtime)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmAndroidMain.dependencies {
            implementation(libs.ktor.client.okhttp)
            implementation(libs.zxing.core)
        }
        getByName("jvmMain").dependencies {
            implementation(libs.jaudiotagger)
            implementation(libs.sqldelight.sqlite.driver)
        }
        getByName("androidMain").dependencies {
            implementation(libs.jaudiotagger)
            implementation(libs.androidx.core.ktx)
            implementation(libs.sqldelight.android.driver)
        }
    }
}

// 把外部的 -D 参数透传给测试 JVM（真实脚本目录 / 联网用例开关）
tasks.withType<Test>().configureEach {
    listOf("lx.liveTest", "lx.scripts", "lx.scripts.dir").forEach { key ->
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
}

sqldelight {
    databases {
        create("LxDatabase") {
            packageName.set("app.lxmusic.core.db")
        }
    }
}
