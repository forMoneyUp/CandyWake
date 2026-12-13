import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.tasks.TaskAction
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ltd.aibit.candywake"
    compileSdk = 37

    defaultConfig {
        applicationId = "ltd.aibit.candywake"
        minSdk = 24
        targetSdk = 37
        versionCode = 2
        versionName = "1.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // 🛠️ 临时全量关闭混淆与优化，打包出完全明文、可调试的 Release 测试包
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )

        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3) // 👈 强固 Material 3 高级组件库支持
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.compose.material.icons.extended)
    // SSH 底层核心算法依赖
    implementation(libs.jsch)
    implementation(libs.bcprov)

    implementation(libs.androidx.datastore.preferences)

    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)

    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)

}
abstract class FullDebugInstallTask : DefaultTask() {

    @get:InputFile
    abstract val localPropertiesFile: RegularFileProperty

    @get:InputDirectory
    abstract val apkDirectory: DirectoryProperty

    @TaskAction
    fun install() {

        if (!localPropertiesFile.get().asFile.exists()) {
            throw GradleException(
                "找不到 local.properties，无法确定 Android SDK 路径"
            )
        }

        val properties =
            Properties().apply {
                localPropertiesFile.get().asFile.inputStream().use {
                    load(it)
                }
            }
        val sdkDir =
            properties.getProperty("sdk.dir")
                ?: throw GradleException(
                    "local.properties 中没有 sdk.dir"
                )

        val adb =
            File(
                sdkDir,
                "platform-tools/adb.exe"
            )

        if (!adb.exists()) {
            throw GradleException(
                "找不到 adb：${adb.absolutePath}"
            )
        }

        val apk =
            File(
                apkDirectory.get().asFile,
                "app-debug.apk"
            )

        if (!apk.exists()) {
            throw GradleException(
                "找不到 Debug APK：${apk.absolutePath}"
            )
        }

        val process =
            ProcessBuilder(
                adb.absolutePath,
                "install",
                "-r",
                apk.absolutePath
            )
                .inheritIO()
                .start()

        val exitCode =
            process.waitFor()

        if (exitCode != 0) {
            throw GradleException(
                "adb 安装失败，退出码：$exitCode"
            )
        }
    }
}

tasks.register<FullDebugInstallTask>("fullDebugInstall") {
    localPropertiesFile.set(
        rootProject.layout.projectDirectory.file("local.properties")
    )

    apkDirectory.set(
        layout.buildDirectory.dir("outputs/apk/debug")
    )

    dependsOn("assembleDebug")
}