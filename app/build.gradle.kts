// FrpDock 应用模块。
// 版本与打包决策见 docs/design/06-build-test-release.md。

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.frpdock"
    compileSdk = 36

    // 本机 SDK 是只读的（Program Files），无法接受新 license 或安装包，
    // 因此显式钉住已安装的 build-tools 37.0.0，避免 AGP 去要默认的 35.0.0。
    // CI 上用 -Pfrpdock.buildTools=36.0.0 覆盖成 runner 上装得到的版本。
    buildToolsVersion = (project.findProperty("frpdock.buildTools") as String?) ?: "37.0.0"

    defaultConfig {
        applicationId = "com.frpdock"
        minSdk = 26
        targetSdk = 36
        versionCode = 200
        versionName = "0.2.0"
    }

    androidResources {
        // 只要中英，砍掉其余 locale 资源（体积与构建时间）。
        localeFilters += listOf("zh", "en")
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 发布签名必须独立于 debug keystore：
            // debug keystore 的别名/口令是公开的（androiddebugkey / android），
            // 用它签 release 等于任何人都能签出同包名、可覆盖安装的"升级包"。
            // 口令从 ~/.gradle/gradle.properties 或 -P 传入，不写进仓库。
            val ksPath = (project.findProperty("FRPDOCK_STORE_FILE") as String?) ?: ""
            if (ksPath.isNotBlank()) {
                signingConfigs.create("release") {
                    storeFile = file(ksPath)
                    storePassword = project.findProperty("FRPDOCK_STORE_PASSWORD") as String?
                    keyAlias = project.findProperty("FRPDOCK_KEY_ALIAS") as String?
                    keyPassword = project.findProperty("FRPDOCK_KEY_PASSWORD") as String?
                }
                signingConfig = signingConfigs.getByName("release")
            } else {
                logger.warn("FRPDOCK_STORE_FILE 未设置：release 将产出未签名包（assembleRelease 不适用于分发）")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // 关键：不要用 jvmToolchain(17)，那会触发下载一个 JDK。
    // 本机是 JDK 21，直接把它编译到 17 字节码。
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        // 必须为 true：让 libfrpc.so 在安装后被解压并带可执行位。
        // 详见 docs/design/06-build-test-release.md §2.3。
        jniLibs {
            useLegacyPackaging = true
            // 只打 arm64，减小体积；本项目不面向 32 位设备。
            keepDebugSymbols += "**/*.so"
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "/META-INF/LICENSE*",
                "/META-INF/NOTICE*",
                "META-INF/*.kotlin_module",
            )
        }
    }

    androidResources {
        noCompress += listOf("so")
    }

    lint {
        // 严格模式：lint 一旦报 Error 就让构建失败，别等发布前才发现
        // （P1 审计里 9 个 Error 里有 2 个是 minSdk 26 上必崩的 NewApi 调用）。
        abortOnError = true
        // release 变体不重复跑 lint：同一份源码，debug 已经查过，纯浪费 2 分钟。
        checkReleaseBuilds = false
        warningsAsErrors = false
        // 这几类是"有新版本可用"的提示，与本项目刻意钉版本的决策冲突，
        // 留着只会淹没真问题。升级决策走 docs/BUILD-NOTES.md 的版本钉值表。
        disable += listOf(
            "GradleDependency",
            "NewerVersionAvailable",
            "AndroidGradlePluginVersion",
        )
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.datastore.preferences)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
}
