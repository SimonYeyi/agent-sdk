plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

group = "io.github.yeyi.agent.team"
version = "0.1.0-SNAPSHOT"

kotlin {
    jvmToolchain(21)
    explicitApi()
}

dependencies {
    api(project(":agent:core"))
    api(project(":agent:capability"))
    api(project(":agent:config"))
    api(project(":agent:memory:shared"))
    api(project(":agent:tool:lazy-loading"))
    api(project(":agent:toolset"))
    api(project(":agent:mcp"))
    api(project(":agent:skill"))
    api(project(":agent:subagent"))

    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(testFixtures(project(":agent:core")))
}

tasks.test {
    useJUnit()
}
