import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "io.github.yeyi.agent.demo.team"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "io.github.yeyi.agent.demo.team"
        minSdk = 26
        versionCode = 1
        versionName = "0.1.0"

        val localProps = Properties().apply {
            val f = file("local.properties")
            if (f.exists()) f.inputStream().use { load(it) }
        }
        fun raw(key: String) = localProps.getProperty(key).orEmpty()
        buildConfigField("String", "MODEL_PROVIDER", "\"${raw("MODEL_PROVIDER")}\"")
        buildConfigField("String", "MODEL_BASE_URL", "\"${raw("MODEL_BASE_URL")}\"")
        buildConfigField("String", "MODEL_API_KEY", "\"${raw("MODEL_API_KEY")}\"")
        buildConfigField("String", "MODEL_NAME", "\"${raw("MODEL_NAME")}\"")
        buildConfigField("String", "VOLC_API_KEY", "\"${raw("VOLC_API_KEY")}\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            // Robolectric 需要 Android 资源与 merged manifest（ui-test-manifest 里的
            // ComponentActivity 声明）才能在 JVM 上跑 Compose 测试
            isIncludeAndroidResources = true
        }
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":agent:core"))
    implementation(project(":agent:session"))
    implementation(project(":team"))
    implementation(project(":agent:toolset"))
    implementation(project(":agent:skill"))
    implementation(project(":agent:subagent"))
    implementation(project(":agent:hook"))
    implementation(project(":agent:providers:openai"))
    implementation(project(":agent:providers:anthropic"))
    implementation(project(":realtime:audio:android"))
    // genui 卡片链路：IR（组件树/动作） + 产卡工具基类 + A2UI 渲染后端适配器
    implementation(project(":agent:genui:ir"))
    implementation(project(":agent:genui:tool"))
    implementation(project(":agent:genui:adapters:a2ui"))
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.websockets)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.foundation)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)

    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.junit)
    // Compose UI 测试：在 JVM 上跑（无需设备/模拟器）
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    // createComposeRule 所需 ComponentActivity 的 manifest 声明
    debugImplementation(libs.compose.ui.test.manifest)
}
