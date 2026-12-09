package io.github.yeyi.agent.memory.shared

import io.github.yeyi.agent.AgentBuilder
import io.github.yeyi.agent.llm.LlmProvider
import java.nio.file.Path

/**
 * 注册共享记忆插件到 Agent —— 本模块的 DSL 入口。
 *
 * 与 core 的 `AgentBuilder.memory(Memory, maxRounds)`(短期会话历史)区分开,所以不叫 `memory(...)`:
 * `sharedMemory` 是跨会话的 markdown 记忆,两者正交。
 *
 * 同一个目录派生同一份记忆,所以“配一次、多 agent 共享”的宿主可改用配置版:
 * `sharedMemory(SharedMemoryConfig(directory, ...))`,或把配置交给 config 层的 AgentRuntime
 * (后者在 spawn 时安装本插件;本模块不依赖该模块,故不链接)。
 *
 * @param directory 记忆文件根目录,宿主必传(不存在会自动创建)。
 *   同一目录在进程内共享同一份快照、同一套锁与同一个条数上限,多个 Agent 传同一目录即共享同一份记忆。
 * @param maxFileCount 目录里最多保留的记忆条数,超出则按最久未访问淘汰。
 *   默认取 [SharedMemoryConfig.DEFAULT_MAX_FILE_COUNT]
 * @param maxFileCharSize 单条记忆的字符数上限(≈ 上下文/token 预算),超则同步压缩。
 *   默认取 [SharedMemoryConfig.DEFAULT_MAX_FILE_CHAR_SIZE]
 *   注意这是**软上限**:压缩失败时超长正文照存;超过 `maxFileCharSize × 4` 的入参才直接拒绝。
 * @param llmProvider 压缩用 LLM;null 时回退到 AgentContext.llmProvider。默认 null
 */
public fun AgentBuilder.sharedMemory(
    directory: Path,
    maxFileCount: Int = SharedMemoryConfig.DEFAULT_MAX_FILE_COUNT,
    maxFileCharSize: Int = SharedMemoryConfig.DEFAULT_MAX_FILE_CHAR_SIZE,
    llmProvider: LlmProvider? = null,
) {
    sharedMemory(SharedMemoryConfig(directory, maxFileCount, maxFileCharSize, llmProvider))
}

/**
 * 用配置对象注册共享记忆插件:参数与 [SharedMemoryConfig] 一一对应,默认值与校验只写在那里。
 */
public fun AgentBuilder.sharedMemory(config: SharedMemoryConfig) {
    plugin(
        SharedMemoryPlugin(
            loader = SharedMemoryLoader.of(config.directory, config.maxFileCount),
            maxFileCharSize = config.maxFileCharSize,
            llmProvider = config.llmProvider,
        )
    )
}

/**
 * 共享记忆的装配参数。
 *
 * 默认值以伴生常量为唯一来源(DSL 重载也引用它们),取值范围校验在本类 [init],
 * 发生在 [SharedMemoryLoader.of] 之前——参数非法时不会先建目录。
 *
 * 配置在构造时就已定型(插件没有 config block):之后改参数只能新建一个实例,
 * 已安装的插件不会被改写。
 */
public data class SharedMemoryConfig(
    /** 记忆文件根目录,不存在会自动创建;同一目录进程内共享快照、锁与条数上限。 */
    public val directory: Path,
    /** 目录里最多保留的记忆条数,超出则按最久未访问淘汰。 */
    public val maxFileCount: Int = DEFAULT_MAX_FILE_COUNT,
    /** 单条记忆的字符数上限(软上限:压缩失败时超长正文照存)。 */
    public val maxFileCharSize: Int = DEFAULT_MAX_FILE_CHAR_SIZE,
    /** 压缩用 LLM;null 时回退到 AgentContext.llmProvider。 */
    public val llmProvider: LlmProvider? = null,
) {
    public companion object {
        /** 目录里默认最多保留的记忆条数。 */
        public const val DEFAULT_MAX_FILE_COUNT: Int = 20

        /** 单条记忆默认的字符数上限。 */
        public const val DEFAULT_MAX_FILE_CHAR_SIZE: Int = 8000
    }

    init {
        require(maxFileCount > 0) { "maxFileCount must be positive: $maxFileCount" }
        require(maxFileCharSize > 0) { "maxFileCharSize must be positive: $maxFileCharSize" }
    }
}
