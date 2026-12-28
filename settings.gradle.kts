pluginManagement {
    repositories {
        // 阿里云镜像优先，规避 dl.google.com 不可达
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/public")
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("androidx.*")
                includeGroupByRegex("com\\.google.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // 阿里云镜像优先，规避 dl.google.com 不可达
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
        maven { url = uri("https://artifact.bytedance.com/repository/Volcengine/") }
    }
}

rootProject.name = "agent-sdk"

include(":demos:agent")
include(":demos:team")
include(":demos:realtime")
include(":demos:terminal")

include(":agent:core")
include(":agent:capability")
include(":agent:config")
include(":agent:session")
include(":agent:skill")
include(":agent:skill-loader")
include(":agent:hook")
include(":agent:approval")
include(":agent:mcp")
include(":agent:subagent")
include(":agent:memory:shared")
include(":agent:toolset")
include(":agent:tool:serialization")
include(":agent:tool:compression")
include(":agent:tool:lazy-loading")
include(":agent:terminal:api")
include(":agent:terminal:proot")
// genui 两级嵌套；叶级项目名 ir/tool 全局唯一，规避 Gradle 同名项目解析混淆
include(":agent:genui:ir")
project(":agent:genui:ir").projectDir = file("agent/genui/ir")
include(":agent:genui:tool")
project(":agent:genui:tool").projectDir = file("agent/genui/tool")
include(":agent:genui:adapters:api")
include(":agent:genui:adapters:default")
include(":agent:genui:adapters:a2ui")
include(":agent:providers:openai")
include(":agent:providers:anthropic")

include(":gateway:app")
include(":gateway:jvm")
include(":gateway:core")
include(":gateway:platforms:feishu")
include(":gateway:platforms:telegram")
include(":gateway:platforms:weixin")

include(":team")

include(":realtime:core")
include(":realtime:providers:volc")
include(":realtime:audio:android")
include(":realtime:providers:volc-android")
