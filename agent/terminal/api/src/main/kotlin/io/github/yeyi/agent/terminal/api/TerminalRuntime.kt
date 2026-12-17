package io.github.yeyi.agent.terminal.api

import java.io.File

/**
 * 终端运行时接口：在隔离的 Linux 用户态环境中执行命令。
 *
 * 平台实现各自覆盖 [exec] 与 [toRuntimePath]（proot / 本机 shell / 远程 PTY）。
 * 本仓库当前提供 proot 实现（`:agent:terminal:proot` 模块）。
 *
 * 隔离粒度由调用方通过 [ExecRequest.id] 与 [ExecRequest.home] 表达：
 * 运行时只负责「拼 proot 命令 → 起进程 → 收结果」，不绑定任何上层领域语义。
 */
public interface TerminalRuntime {
    /** 运行时就绪检查：proot 二进制、rootfs 解包、DNS 配置等是否就绪。 */
    public suspend fun ensureReady(): ProvisionState

    /** 执行一次命令。 */
    public suspend fun exec(request: ExecRequest): TerminalResult

    /** 回收 [ExecRequest.id] 因 [ExecRequest.retainBackgroundSession] 保留的后台进程。幂等。 */
    public suspend fun releaseBackgroundSession(id: String): Unit {}

    /**
     * 宿主路径 → 运行时可用的路径字符串（供命令片段如 pip/npm 的 `--cache` 参数，与注入的 env 使用）。
     * 默认恒等返回宿主绝对路径，适用于与宿主共享文件系统的运行时；带 rootfs 隔离的实现须覆盖，
     * 按自身 bind 映射做前缀翻译，无对应映射的宿主路径应明确报错。
     */
    public fun toRuntimePath(hostPath: File): String = hostPath.absolutePath

    /** 检查某二进制是否可用。 */
    public suspend fun check(bin: String): RuntimeCheckResult

    /** 该 id 当前是否有正在执行的命令。 */
    public fun hasActiveExec(id: String): Boolean = false
}

/**
 * 一次命令执行请求。
 *
 * @param id 记账键（调用方自定义，如 sessionId / packageId），用于 [TerminalRuntime.hasActiveExec]
 *   与 [TerminalRuntime.releaseBackgroundSession]。
 * @param command 命令文本（经 `bash -c` 执行，多行 heredoc 等由调用方自行组织）。
 * @param cwd 宿主侧工作目录，运行时 bind 到 guest 内的工作目录。
 * @param env 注入 guest 的环境变量（密钥等，运行时保留键会被拒绝）。
 * @param home 宿主侧 HOME 目录；非空时 bind 到 guest 的 HOME，实现跨调用隔离。
 *   null 则使用 rootfs 默认 HOME（跨调用共享，调用方自行评估风险）。
 * @param timeoutMs 命令超时（毫秒）。
 * @param allowLinkToSymlink 是否允许 proot 启用 `--link2symlink`（仅 dpkg/apt 装包场景需要，
 *   会破坏 npm cacache 原子 rename，npm/pip/普通命令一律不开）。
 * @param retainBackgroundSession 命令结束后保留 proot 进程，使其留下的后台进程继续可用。
 */
public data class ExecRequest(
    public val id: String,
    public val command: String,
    public val cwd: File,
    public val env: Map<String, String> = emptyMap(),
    public val home: File? = null,
    public val timeoutMs: Long = 30_000L,
    public val allowLinkToSymlink: Boolean = false,
    public val retainBackgroundSession: Boolean = false,
)

public data class TerminalResult(
    public val exitCode: Int,
    public val stdout: String,
    public val stderr: String,
    public val timedOut: Boolean = false,
    /** 本次执行产出并交付到用户可见目录的文件路径（宿主绝对路径）。 */
    public val producedFiles: List<String> = emptyList(),
)

public sealed interface ProvisionState {
    public data object Ready : ProvisionState

    /**
     * 运行时未就绪。
     * @param reason 供日志/展示的原因文本
     * @param kind 失败分类，默认 [RuntimeFailureKind.GENERIC]；NO_NETWORK 表示因无网络无法准备环境。
     */
    public data class NotReady(
        public val reason: String,
        public val kind: RuntimeFailureKind = RuntimeFailureKind.GENERIC,
    ) : ProvisionState
}

/** 运行时准备失败分类，用于把「无网络」这一根因干净上抛，而非靠字符串匹配。 */
public enum class RuntimeFailureKind {
    /** 通用失败（proot 缺失、解包失败、配置异常等）。 */
    GENERIC,

    /** 宿主无可用网络，无法为 guest 配置 DNS/联网。 */
    NO_NETWORK,
}

public data class RuntimeCheckResult(
    public val bin: String,
    public val present: Boolean,
    public val path: String? = null,
)
