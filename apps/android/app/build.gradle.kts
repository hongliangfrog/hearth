import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(libs.plugins.hearth.android.application)
    alias(libs.plugins.hearth.android.compose)
    alias(libs.plugins.hearth.android.hilt)
    alias(libs.plugins.kotlin.serialization)
}

// 出厂默认的千问 Key：从 local.properties（gitignored）读取，不进仓库。
// debug 包总是带上。BuildConfig 是编译期常量，正式包里带 Key 等于公开：APK 谁都能拆，
// 用量记在 Key 主人的账上。所以正式包默认不带，装上的人自己在「设置 → 手机直连云端」填；
// 要发给别人「装上就能用」时，在 local.properties 写 hearth.releaseEmbedKey=true，正式包才带
// （2026-11-01 主人决定：按量付费的 Key 随正式包发出去）。
//
// hearth.qwenBaseUrl：Key 与地址必须成对。百炼各套凭证各有各的 Base URL，混用直接 401
// （实测：按量付费的 Key，sk- 或 sk-ws- 开头，配 dashscope.aliyuncs.com/compatible-mode/v1；
// Token Plan 的 sk-sp- 配 token-plan.cn-beijing.maas.aliyuncs.com），所以地址不能写死在源码里；
// 留空时 CloudDefaultsModule 退回按量地址。
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val qwenKey = localProps.getProperty("hearth.qwenApiKey")?.trim() ?: ""
val qwenBase = localProps.getProperty("hearth.qwenBaseUrl")?.trim() ?: ""
val embedKeyInRelease = localProps.getProperty("hearth.releaseEmbedKey")?.trim() == "true"

// Key 不以明文进 BuildConfig：和一串掩码逐字节异或，写成「掩码 hex:结果 hex」，运行时 KeyVeil.open 还原。
// 只挡顺手扫 APK 找 sk- 的脚本，挡不住有心人。格式改了要同步 core/data 的 KeyVeil 和 KeyVeilTest。
fun veil(s: String): String {
    if (s.isEmpty()) return ""
    val b = s.toByteArray(Charsets.UTF_8)
    val m = MessageDigest.getInstance("SHA-256").digest("hearth-veil:$s".toByteArray(Charsets.UTF_8))
    val x = ByteArray(b.size) { i -> (b[i].toInt() xor m[i % m.size].toInt()).toByte() }
    fun hex(a: ByteArray) = a.joinToString("") { "%02x".format(it) }
    return hex(m) + ":" + hex(x)
}

android {
    namespace = "com.hearth.app"

    defaultConfig {
        applicationId = "com.hearth.app"
        // CI 用构建号作为 versionCode（docs/ITERATIONS.md V10）；本地构建为 1
        // 2.0：智能体团队（docs/RELEASE_2.0.md）
        versionCode = (System.getenv("HEARTH_VERSION_CODE") ?: "200").toInt()
        versionName = System.getenv("HEARTH_VERSION_NAME") ?: "2.0.0"
    }

    buildFeatures {
        buildConfig = true
    }

    // 正式签名：密钥库与密码只从环境变量读取，不进仓库；缺少时 release 用调试签名，方便本地试装
    val releaseStore = System.getenv("HEARTH_KEYSTORE")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (releaseStore != null) {
            create("release") {
                storeFile = releaseStore
                storePassword = System.getenv("HEARTH_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("HEARTH_KEY_ALIAS") ?: "hearth"
                keyPassword = System.getenv("HEARTH_KEY_PASSWORD") ?: System.getenv("HEARTH_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            // 调试版允许连本机开发服务的明文 HTTP（见 res/xml/network_security_config_debug.xml）
            manifestPlaceholders["networkSecurityConfig"] = "@xml/network_security_config_debug"
            // 调试包总带出厂 Key：开发机上编给自己用，不用每次重填
            buildConfigField("String", "HEARTH_QWEN_KEY_VEILED", "\"${veil(qwenKey)}\"")
            // 与 Key 配套的接入地址；空串 = 用按量付费那个默认地址
            buildConfigField("String", "HEARTH_QWEN_BASE", "\"$qwenBase\"")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            manifestPlaceholders["networkSecurityConfig"] = "@xml/network_security_config"
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            // 正式包默认不带 Key：没 Key 时 CloudDefaultsModule 会 enabled=false，
            // 对话页会引导去「设置 → 手机直连云端」填写，不会默默用别人的账户花钱。
            // 主人写了 hearth.releaseEmbedKey=true 才带（发给别人装上就能用，见文件开头）
            buildConfigField("String", "HEARTH_QWEN_KEY_VEILED", if (embedKeyInRelease) "\"${veil(qwenKey)}\"" else "\"\"")
            buildConfigField("String", "HEARTH_QWEN_BASE", if (embedKeyInRelease) "\"$qwenBase\"" else "\"\"")
        }
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // 端侧推理程序 libllama-server.so 必须解压到 nativeLibraryDir 才能被 exec（ONDEVICE §5.1）
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:designsystem"))
    implementation(project(":core:network"))
    implementation(project(":core:data"))
    implementation(project(":core:ui"))
    implementation(project(":feature:onboarding"))
    implementation(project(":feature:today"))
    implementation(project(":feature:chat"))
    implementation(project(":feature:advice"))
    implementation(project(":feature:reminders"))
    implementation(project(":feature:memory"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:butler"))
    implementation(project(":core:signals"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
}
