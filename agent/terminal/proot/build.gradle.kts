plugins {
    alias(libs.plugins.android.library)
}

group = "io.github.yeyi.agent"
version = "0.1.0-SNAPSHOT"

android {
    namespace = "io.github.yeyi.agent.terminal.proot"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    jvmToolchain(21)
    explicitApi()
}

dependencies {
    // 终端运行时契约（TerminalRuntime/ExecRequest/…）独立成纯 JVM 接口模块。
    api(project(":agent:terminal:api"))
    // 复用 agent-core 的日志门面（Logging/LoggingTagged），由调用方注入 Logcat 委托。
    api(project(":agent:core"))
    api(libs.kotlinx.coroutines.core)

    implementation(libs.androidx.annotation)
}
