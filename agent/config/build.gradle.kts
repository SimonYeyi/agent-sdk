plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

group = "io.github.yeyi.agent"
version = "0.1.0-SNAPSHOT"

kotlin {
    jvmToolchain(21)
    explicitApi()
}

dependencies {
    api(project(":agent:core"))
    api(project(":agent:hook"))
    api(project(":agent:providers:anthropic"))
    api(project(":agent:providers:openai"))
    api(project(":agent:tool:lazy-loading"))
    api(project(":agent:toolset"))
    api(project(":agent:mcp"))
    api(project(":agent:memory:shared"))
    api(project(":agent:skill"))
    api(project(":agent:skill-loader"))
    api(project(":agent:subagent"))
    api(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.junit)
    // 集成测试：session 恢复闭环（test 依赖反向，不污染生产依赖方向）
    testImplementation(project(":agent:session"))
}

tasks.test {
    useJUnit()
}
