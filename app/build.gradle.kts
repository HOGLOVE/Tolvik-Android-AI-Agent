import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.mobileagent"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tolvik.app"
        minSdk = 26
        // 保持 28 是**架构约束**，不是遗忘：内置 PRoot Linux 依赖 targetSdk ≤ 28 的
        // W^X 豁免来执行私有目录里的 proot/rootfs 二进制。升到 29+ 会让 Linux 环境
        // 整体失效（见 docs/RELEASE-BUILD.md「targetSdk 决策」）。升级路径与前置改造已记录。
        targetSdk = 28
        versionCode = 7
        versionName = "1.0.6"
        // 仪器测试（Keystore 真机验证）用；不影响 assemble / 单测
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val keystoreProps = Properties().apply {
        val f = rootProject.file("keystore.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    fun signingProp(envKey: String, propKey: String): String? =
        System.getenv(envKey)?.takeIf { it.isNotBlank() }
            ?: keystoreProps.getProperty(propKey)?.takeIf { it.isNotBlank() }

    val privateStorePath = signingProp("TOLVIK_STORE_FILE", "storeFile")
    val hasPrivateReleaseSigning = privateStorePath != null
    val sharedKeystoreFile = file("tolvik-debug.keystore")
    val hasSharedKeystore = sharedKeystoreFile.exists()

    signingConfigs {
        /**
         * 私有正式签名（优先读环境变量 TOLVIK_STORE_* 供 GitHub Actions 使用，
         * 其次读根目录 keystore.properties，均不入库；模板见 keystore.properties.example）。
         */
        if (hasPrivateReleaseSigning) {
            create("release") {
                storeFile = file(privateStorePath!!)
                storePassword = signingProp("TOLVIK_STORE_PASSWORD", "storePassword")
                keyAlias = signingProp("TOLVIK_KEY_ALIAS", "keyAlias")
                keyPassword = signingProp("TOLVIK_KEY_PASSWORD", "keyPassword")
            }
        }
        /**
         * 可选本地共享调试签名：仅当 app/tolvik-debug.keystore 实际存在时启用；
         * 外部贡献者未放置该文件时不会触发 keystore 缺失错误。
         */
        if (hasSharedKeystore) {
            create("shared") {
                storeFile = sharedKeystoreFile
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            // R8：体积从约 27 MB 降到 15~18 MB，并去掉未使用的调试路径。
            // keep 规则集中在 proguard-rules.pro，新增反射型依赖时在那里补。
            isMinifyEnabled = true
            isShrinkResources = true
            // 优先使用私有正式签名；其次兼容本机已放置的 shared keystore；
            // 均未配置时产出未签名 release APK（方便外部贡献者本地验证 R8 构建）。
            signingConfig = when {
                hasPrivateReleaseSigning -> signingConfigs.getByName("release")
                hasSharedKeystore -> signingConfigs.getByName("shared")
                else -> null
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            // 存在本地共享 keystore 时沿用之；否则用 Android 默认 debug 签名（新环境开箱即用）。
            if (hasSharedKeystore) {
                signingConfig = signingConfigs.getByName("shared")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        // 开 BuildConfig：关于页要读真实的 versionName（之前是写死的文案，改版本号界面也不会变）
        buildConfig = true
    }

    /**
     * Lint 基线（1.23.43）：CI 首次接入 lint，存量告警冻结在 app/lint-baseline.xml，
     * 之后只拦**新增**问题。基线里的 7 个 error 逐条核过，均非真实缺陷：
     * - MissingPermission ×2：调用点已用 runCatching 兜住 SecurityException，检测器不认；
     * - ProduceStateDoesNotAssignValue ×3：value 就在 producer 顶层赋值，检测器漏判；
     * - UnrememberedGetBackStackEntry：已 remember(navController)，只是 key 类型不符预期；
     * - ExpiredTargetSdkVersion：targetSdk 28 是 PRoot 的架构约束（见 defaultConfig 注释）。
     * 修掉任何一条后跑 `gradlew :app:updateLintBaseline` 收缩基线——别让它变成永久豁免。
     */
    lint {
        baseline = file("lint-baseline.xml")
        abortOnError = true
        // release 变体不再自动跑一遍：同一套规则 debug 已跑过；离线环境还常缺
        // lint-gradle 构件，会让 assembleRelease 在 R8 之后平白失败。
        checkReleaseBuilds = false
    }
}

// 导出 Room schema（app/schemas/databases/AgentDatabase/<version>.json），
// 让每次改实体/迁移的 schema 变化可被代码审查捕获，而不是只靠人工核对。
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// 仅在容器 PRoot 环境下构建且遇到 JVM File.delete() 删除目录失败时按需启用：
// 传 `-Ptolvik.prootKspClean=true` 或设置环境变量 `TOLVIK_PROOT_KSP_CLEAN=1`。
// 默认不启用，以保持 Windows 兼容性、KSP 增量编译以及 Gradle Configuration Cache 兼容。
val enableProotKspClean =
    providers.gradleProperty("tolvik.prootKspClean").orNull.equals("true", ignoreCase = true) ||
        providers.environmentVariable("TOLVIK_PROOT_KSP_CLEAN").orNull == "1"

if (enableProotKspClean) {
    val kspGenDir = layout.buildDirectory.dir("generated/ksp")
    val shellClean by tasks.registering(Exec::class) {
        commandLine("sh", "-c", "rm -rf '${kspGenDir.get().asFile.absolutePath}'")
    }
    tasks.matching { it.name.startsWith("ksp") }.configureEach {
        dependsOn(shellClean)
        doLast {
            kspGenDir.get().asFile.listFiles()?.forEach { variantDir ->
                File(variantDir, "kotlin").deleteRecursively()
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.webkit)
    implementation(libs.rhino)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // 仅测试用：在 JVM 上跑**真实 SQLite**，验证分页 SQL 的码点/UTF-16 语义
    // （1.23.33 融合修订版 Batch 3）。版本与 Room 编译器已在用的传递依赖一致，
    // 不进入 APK，也不改动运行时依赖。
    testImplementation("org.xerial:sqlite-jdbc:3.41.2.2")
    // 仅测试用：按千问基线接口签名编译**旧 Kotlin 二进制插件**，验证宿主接口的
    // 二进制兼容性（二次完善 Batch 8）。与项目 Kotlin 版本一致，不进入 APK。
    testImplementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.0.21")
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    // 仅 androidTest 用：Room 官方迁移测试工具（MigrationTestHelper），不进入 APK。
    androidTestImplementation("androidx.room:room-testing:2.6.1")
    // 仅 androidTest 用：Compose 真实手势/语义测试（长按语音主按钮、提示条、状态切换）。
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}

// 让 MigrationTestHelper 能从 assets 读到 app/schemas 导出的各版本 schema。
// schemas 内部结构已是 <数据库全限定名>/<version>.json，直接挂为 androidTest assets 根即可，
// 与官方默认 fixture 查找路径一致；srcDir 追加，不覆盖既有 assets。
android.sourceSets.getByName("androidTest") {
    assets.srcDir("$projectDir/schemas")
}
