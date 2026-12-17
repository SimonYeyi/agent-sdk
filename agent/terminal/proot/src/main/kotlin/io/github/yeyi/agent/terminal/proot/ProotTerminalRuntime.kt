package io.github.yeyi.agent.terminal.proot

import android.content.Context
import io.github.yeyi.agent.log.LoggingTagged
import io.github.yeyi.agent.terminal.api.ExecRequest
import io.github.yeyi.agent.terminal.api.ProvisionState
import io.github.yeyi.agent.terminal.api.RuntimeCheckResult
import io.github.yeyi.agent.terminal.api.RuntimeFailureKind
import io.github.yeyi.agent.terminal.api.TerminalResult
import io.github.yeyi.agent.terminal.api.TerminalRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * proot 终端运行时：在普通 Android app 进程内，用 proot（ptrace 用户态虚拟化）跑完整 Linux rootfs。
 *
 * 不绑定任何上层 skill/agent 领域语义，只做「拼 proot 命令 → 起进程 → 收结果」。
 * 隔离粒度由 [ExecRequest.id] 与 [ExecRequest.home] 表达，见 [TerminalRuntime]。
 *
 * @param dataDir App 私有数据目录（Context.filesDir），rootfs / 缓存 / 全局安装目录都落在此。
 * @param nativeLibDir App native library 目录（ApplicationInfo.nativeLibraryDir），放 libproot.so 等。
 * @param provisioner rootfs 供给器（解包 / 下载 / sha256 / hosts / 镜像源 / fake-proc / DNS）。
 * @param globalInstallDirSetup 用户级全局安装目录准备与旧 rootfs 迁移。
 * @param appContext 应用 Context，用于外部存储产物 MediaStore 索引；可空（测试时不做索引）。
 * @param externalBridgeHostRoot 外部存储桥接宿主根目录（如 /storage/emulated/0/Download/MyApp），
 *   bind 到 guest 的 [ProotRuntimeLocations.GUEST_SDCARD]，使命令写入的产物对用户可见；null 表示不桥接。
 * @param onNetworkChanged DNS 实际变化时回调（供上层使依赖镜像源选择缓存失效）。
 */
public class ProotTerminalRuntime(
    private val dataDir: File,
    private val nativeLibDir: File,
    private val provisioner: RootfsProvisioner,
    private val globalInstallDirSetup: GlobalInstallDirSetup = GlobalInstallDirSetup(),
    private val appContext: Context? = null,
    private val externalBridgeHostRoot: (() -> File?)? = null,
    private val onNetworkChanged: () -> Unit = {},
) : TerminalRuntime {
    private val log = LoggingTagged("agent.terminal.proot.ProotTerminalRuntime")

    // ensureReady 全程串行化。清除数据后多个协程会同时调 ensureReady，其中的准备动作作用在
    // 同一批共享路径上（libtalloc 符号链接 / rootfs 解包目录 / 全局安装目录），并发跑会互相踩。
    private val readyMutex = Mutex()

    // 进程内一次性准备是否已完成（talloc 链接 / rootfs 解包 / 静态配置 / link2symlink 探测）。
    // 置位后 ensureReady 只刷新 DNS，不再重复跑准备动作——这些内容在同一进程生命周期内不会变。
    @Volatile
    private var staticallyReady = false

    // 活跃 exec 计数（hasActiveExec 判断依据），按 id 记账，归零即移除。
    private val activeExecs = ConcurrentHashMap<String, AtomicInteger>()

    // per-id 保留的 proot 进程（exec 的 retainBackgroundSession=true 时登记）。
    // 三方 CLI 的 OAuth 等待进程依赖 proot 做路径翻译与 ptrace 跟踪，须活到回收阶段；
    // 由 releaseBackgroundSession 回收。同一 id 再次保留前先回收上一个，避免进程堆积。
    private val retainedSessions = ConcurrentHashMap<String, Process>()

    private val bridgeIndexer: BridgeOutputIndexer? = appContext?.let { ctx ->
        BridgeOutputIndexer(ctx) { externalBridgeHostRoot?.invoke() }
    }

    private val rootfsDir: File get() = File(dataDir, "rootfs")
    private val prootBin: File get() = File(nativeLibDir, "libproot.so")
    private val loaderBin: File get() = File(nativeLibDir, "libproot-loader.so")

    // proot 动态链接 libtalloc.so.2：nativeLibDir 里该库被 Android 打包为 liblibtalloc.so.2.so
    // （jniLibs 强制 lib*.so 命名），SONAME 与文件名不匹配，动态链接器找不到。
    // 解决：在可写目录建名为 libtalloc.so.2 的符号链接指向真实文件，并把该目录加入 LD_LIBRARY_PATH。
    private val tallocSrc: File get() = File(nativeLibDir, "liblibtalloc.so.2.so")
    private val libDir: File get() = File(dataDir, "proot_lib")
    private val tallocLink: File get() = File(libDir, "libtalloc.so.2")

    // --link2symlink 支持探测结果（懒检测一次后缓存）。dpkg/apt 装包大量用 hardlink，
    // Android 私有目录 hardlink 受限会 Permission denied；该参数把 hardlink 透明转 symlink 绕过。
    // 并非所有 proot/内核组合都支持，盲加可能导致 proot 启动失败，故先探测。
    @Volatile
    private var link2symlinkSupported: Boolean? = null

    override suspend fun ensureReady(): ProvisionState = readyMutex.withLock {
        if (!staticallyReady) {
            val staticResult = prepareStatic()
            if (staticResult is ProvisionState.NotReady) return@withLock staticResult
            staticallyReady = true
        }
        // DNS 每次刷新：rootfs 已存在时不会走 provision，切网后必须在此更新 guest resolv.conf。
        try {
            val networkChanged = provisioner.refreshDynamicRuntimeConfig(rootfsDir)
            if (networkChanged) onNetworkChanged()
        } catch (e: HostNetworkUnavailableException) {
            return@withLock ProvisionState.NotReady(
                e.message ?: "当前无可用网络",
                RuntimeFailureKind.NO_NETWORK,
            )
        } catch (e: Exception) {
            return@withLock ProvisionState.NotReady("运行时配置失败: ${e.message}")
        }
        ProvisionState.Ready
    }

    /**
     * 进程内一次性准备动作。由 [ensureReady] 在持锁状态下调用，故内部所有共享路径的写入
     * （libtalloc 符号链接、rootfs 解包目录、全局安装目录）都是独占的。
     */
    private fun prepareStatic(): ProvisionState {
        // proot 与 loader 都在 nativeLibDir，由 Android PackageManager 管理，始终可执行。
        if (!prootBin.exists()) {
            return ProvisionState.NotReady("proot 二进制不存在: ${prootBin.absolutePath}")
        }
        if (!loaderBin.exists()) {
            return ProvisionState.NotReady("proot loader 不存在: ${loaderBin.absolutePath}")
        }
        if (!ensureTallocLink()) {
            return ProvisionState.NotReady("libtalloc.so.2 准备失败: ${tallocSrc.absolutePath}")
        }
        // rootfs 需要解包（不存在/为空，或内置版本已更新——解决 APK 升级后老 rootfs 不刷新）。
        if (provisioner.needsProvision(dataDir)) {
            try {
                globalInstallDirSetup.migrateLegacyRootfs(dataDir, rootfsDir)
            } catch (e: Exception) {
                return ProvisionState.NotReady("迁移旧版全局依赖失败: ${e.message}")
            }
            val provisionResult = provisioner.provision(dataDir)
            if (provisionResult is RootfsProvisioner.ProvisionResult.Failed) {
                return ProvisionState.NotReady(provisionResult.reason)
            }
        }
        // 预装依赖随 rootfs 装在系统目录；用户级全局安装目录排在系统目录之前。
        globalInstallDirSetup.configureGlobalInstallDir(dataDir)
        File(rootfsDir, ProotRuntimeLocations.GUEST_GLOBAL_INSTALL_DIR.removePrefix("/")).mkdirs()
        // 静态运行时配置：hosts / 镜像源 / fake proc / tmp / workspace，使升级后的老 rootfs 获得新配置。
        try {
            provisioner.ensureStaticRuntimeConfig(rootfsDir)
        } catch (e: Exception) {
            return ProvisionState.NotReady("运行时配置失败: ${e.message}")
        }
        link2symlinkSupported = probeLink2Symlink()
        log.info("--link2symlink supported: $link2symlinkSupported")
        return ProvisionState.Ready
    }

    /**
     * 探测当前 proot/内核是否支持 --link2symlink：用该参数跑一条空命令，退出码为 0 即支持。
     * 不支持时不启用该参数（apt/dpkg 的 hardlink 操作会失败，但普通命令不受影响）。
     */
    private fun probeLink2Symlink(): Boolean {
        val tmpDir = File(dataDir, "proot_tmp").also { it.mkdirs() }
        val cmd = listOf(
            prootBin.absolutePath,
            "-r", rootfsDir.absolutePath,
            "-0",
            "--link2symlink",
            "/usr/bin/env", "PATH=/usr/bin:/bin", "/usr/bin/bash", "-c", "exit 0",
        )
        return try {
            val pb = ProcessBuilder(cmd).directory(dataDir).redirectErrorStream(true)
            pb.environment().apply {
                put("PROOT_LOADER", loaderBin.absolutePath)
                put("PROOT_TMP_DIR", tmpDir.absolutePath)
                put("LD_LIBRARY_PATH", "${libDir.absolutePath}:${nativeLibDir.absolutePath}")
            }
            val process = pb.start()
            val completed = process.waitFor(10, TimeUnit.SECONDS)
            if (!completed) {
                process.destroyForcibly()
                false
            } else {
                process.exitValue() == 0
            }
        } catch (e: Exception) {
            log.warn("--link2symlink probe failed: ${e.message}")
            false
        }
    }

    /**
     * 建立 libtalloc.so.2 符号链接（指向 nativeLibDir 的 liblibtalloc.so.2.so），
     * 使 proot 启动时动态链接器能按 SONAME 找到它。
     */
    private fun ensureTallocLink(): Boolean {
        if (!tallocSrc.exists()) return false
        return try {
            libDir.mkdirs()
            val link = tallocLink.toPath()
            // 重建链接，确保指向当前安装的真实库（APK 升级后 nativeLibDir 路径会变）。
            // 先建临时链接再 ATOMIC_MOVE 替换：ATOMIC_MOVE 即 rename(2)，覆盖已存在目标时无中间窗口；
            // REPLACE_EXISTING 默认实现是 delete + rename 两步，并发读取时可能露出「链接不存在」的瞬间。
            val tmp = libDir.resolve("libtalloc.so.2.tmp.${Thread.currentThread().id}").toPath()
            java.nio.file.Files.deleteIfExists(tmp)
            java.nio.file.Files.createSymbolicLink(tmp, tallocSrc.toPath())
            java.nio.file.Files.move(tmp, link, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            true
        } catch (e: Exception) {
            log.error("failed to create libtalloc link: ${e.message}")
            false
        }
    }

    override suspend fun exec(request: ExecRequest): TerminalResult = withContext(Dispatchers.IO) {
        val reserved = request.env.keys.intersect(RESERVED_ENV_KEYS)
        if (reserved.isNotEmpty()) {
            return@withContext TerminalResult(
                exitCode = -1,
                stdout = "",
                stderr = "env must not contain reserved variables: ${reserved.sorted().joinToString()}",
            )
        }

        val tmpDir = File(dataDir, "proot_tmp").also { it.mkdirs() }
        val hostWorkDir = request.cwd.also { it.mkdirs() }
        val hostHome = request.home?.also { it.mkdirs() }

        // 输出走文件而非管道（关键）：命令 stdout/stderr 在 guest 内分别重定向到 rootfs 里的
        // 本次执行专属文件，宿主从对应宿主路径读取并保持双流语义。
        // 为什么不用管道：某些程序 init 会 fork 常驻 daemon，该 daemon 继承父进程的 stdout/stderr
        // 管道写端；主进程正常退出但 daemon 不死、管道写端不关 → 宿主读管道永远等不到 EOF。
        // 改用文件后，daemon 继承的是文件 fd（与宿主无关），宿主只需「等主进程退出 → 读文件」。
        val execId = "${System.currentTimeMillis()}-${UUID.randomUUID()}"
        val hostExecDir = File(rootfsDir, "var/runtime/exec").also { it.mkdirs() }
        val guestOutFile = "/var/runtime/exec/$execId.out"
        val hostOutFile = File(hostExecDir, "$execId.out")
        val guestErrFile = "/var/runtime/exec/$execId.err"
        val hostErrFile = File(hostExecDir, "$execId.err")
        // 退出码持久化到状态文件：daemon 场景下 proot 不退出、拿不到 process.exitValue()，
        // 必须从 shell 内把命令真实 $? 写入文件，否则会把失败的 init/install 误报成功。
        val guestStatusFile = "/var/runtime/exec/$execId.status"
        val hostStatusFile = File(hostExecDir, "$execId.status")
        val prootTz = buildProotTz()

        val execCounter = activeExecs.computeIfAbsent(request.id) { AtomicInteger(0) }
        execCounter.incrementAndGet()

        try {
            val prootCmd = buildProotCommand(
                command = request.command,
                hostWorkDir = hostWorkDir,
                hostHome = hostHome,
                guestOutFile = guestOutFile,
                guestErrFile = guestErrFile,
                guestStatusFile = guestStatusFile,
                prootTz = prootTz,
                allowLinkToSymlink = request.allowLinkToSymlink,
            )
            bridgeIndexer?.ensureWatching()

            log.info("exec: id=${request.id}, cmd=${request.command}, cwd=${request.cwd}")

            val processBuilder = ProcessBuilder(prootCmd)
                .directory(dataDir)
                .redirectErrorStream(true)
            val pbEnv = processBuilder.environment()
            // 关键：loader 指向 nativeLibDir 中的可执行文件（app 私有目录文件被 SELinux 禁止执行）。
            pbEnv["PROOT_LOADER"] = loaderBin.absolutePath
            pbEnv["PROOT_TMP_DIR"] = tmpDir.absolutePath
            // 关键：不设 PROOT_NO_SECCOMP。在 Android app 进程（untrusted_app 域）下，
            // 强制纯 ptrace 模式会导致 node 的 uv_cwd 报 ENOSYS；用默认 seccomp 加速模式 node 才能正常运行。
            pbEnv["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            pbEnv["HOME"] = ProotRuntimeLocations.GUEST_HOME
            pbEnv["TERM"] = "xterm-256color"
            // rootfs 有 tzdata 时用 IANA（glibc 与 Go 均可用）；无 tzdata 时用 POSIX LOC-*（仅 glibc）。
            pbEnv["TZ"] = prootTz
            // 关键：proot 自身（宿主进程）动态链接 libtalloc.so.2，需让宿主链接器找到它。
            pbEnv["LD_LIBRARY_PATH"] = "${libDir.absolutePath}:${nativeLibDir.absolutePath}"
            // 注入调用方 env（密钥等），在 guest 内可见。
            pbEnv.putAll(request.env)

            val process = processBuilder.start()
            // 命令输出已重定向到文件；proot/bash 启动失败时会直接写到这里，必须保留诊断信息。
            val prootOutput = StringBuilder()
            val prootOutputError = AtomicReference<Throwable?>()
            // 框架主动终止 proot 时 destroyForcibly 会关闭输出管道，读线程随之抛 Stream closed；
            // 该异常是主动终止的预期结果，不代表诊断读取失败，退出码以状态文件为准。
            val prootTerminatedByUs = AtomicBoolean(false)
            val prootOutputThread = Thread {
                try {
                    process.inputStream.bufferedReader().forEachLine {
                        synchronized(prootOutput) { prootOutput.appendLine(it) }
                    }
                } catch (error: Exception) {
                    if (!prootTerminatedByUs.get()) prootOutputError.set(error)
                }
            }.also { it.isDaemon = true; it.start() }

            val rootPid = processPid(process)
            val deadline = System.currentTimeMillis() + request.timeoutMs
            var completed = false
            var childFinished = false
            // waitFor 不响应协程取消；取消时必须杀进程，否则执行锁不放。
            while (isActive) {
                if (process.waitFor(300, TimeUnit.MILLISECONDS)) { completed = true; break }
                // 收口策略：等「命令主体（proot 的子进程 node/bash）退出」，而非死等 proot 本身退出。
                // proot 是 ptrace tracer，会 do_wait 等 daemon 化的后台进程，比命令主体晚退出。
                // 用状态文件判断命令主体已结束：daemon 场景 proot 不退出、拿不到 exitValue()，
                // 必须以 status 文件落盘作为主体已收口的信号。
                if (rootPid > 0) {
                    if (!hasChildProcess(rootPid) && hostStatusFile.exists()) {
                        childFinished = true
                        break
                    }
                }
                if (System.currentTimeMillis() >= deadline) break
            }
            if (!isActive) {
                terminateProcessTree(process)
                throw CancellationException("terminal command cancelled")
            }

            if (!completed && !childFinished) {
                prootTerminatedByUs.set(true)
                terminateProcessTree(process)
                log.warn("command timed out: id=${request.id}, cmd=${request.command}")
                prootOutputThread.join(1_000)
                val partial = runCatching { hostOutFile.readText() }.getOrDefault("")
                val diagnostics = mergeDiagnostics(
                    runCatching { hostErrFile.readText() }.getOrDefault(""),
                    synchronized(prootOutput) { prootOutput.toString() },
                )
                cleanupExecutionFiles(hostOutFile, hostErrFile, hostStatusFile)
                return@withContext TerminalResult(
                    exitCode = -1,
                    stdout = partial,
                    stderr = buildString {
                        append("command timed out (${request.timeoutMs}ms)")
                        if (diagnostics.isNotBlank()) {
                            appendLine()
                            append(diagnostics)
                        }
                    },
                    timedOut = true,
                    producedFiles = bridgeIndexer?.rescanIncremental() ?: emptyList(),
                )
            }

            val output = runCatching { hostOutFile.readText() }.getOrDefault("")
            val persistedExitCode = readPersistedExitCode(hostStatusFile)
            val exitCode = if (persistedExitCode >= 0) {
                persistedExitCode
            } else if (completed) {
                runCatching { process.exitValue() }.getOrDefault(-1)
            } else {
                -1
            }

            if (childFinished && request.retainBackgroundSession) {
                // 命令主体已退出、结果已收口，但它 setsid 留下的后台进程仍需 proot 提供
                // 路径翻译与 ptrace 跟踪，故本次不终止 proot（proot 自身 do_wait 等这些后台进程）。
                // 进程登记待 releaseBackgroundSession 回收。
                log.info("command finished; retaining proot for background session: id=${request.id}")
                retainedSessions.put(request.id, process)?.let { previous ->
                    log.info("releasing previous retained session for the same id: id=${request.id}")
                    terminateProcessTree(previous)
                }
            } else if (childFinished) {
                log.info("command finished; terminating proot: id=${request.id}")
                prootTerminatedByUs.set(true)
                terminateProcessTree(process)
            }
            prootOutputThread.join(1_000)
            prootOutputError.get()?.let { log.warn("cannot read proot diagnostics: ${it.message}") }
            val finalDiagnostics = mergeDiagnostics(
                runCatching { hostErrFile.readText() }.getOrDefault(""),
                synchronized(prootOutput) { prootOutput.toString() },
            )
            cleanupExecutionFiles(hostOutFile, hostErrFile, hostStatusFile)
            // 增量补扫：命令产出的文件若被 observer 漏投递（inotify 溢出 / 空窗），
            // 增量对比快照后补触发 MediaStore 索引。无产物时快照不变，零开销。
            val producedFiles = bridgeIndexer?.rescanIncremental() ?: emptyList()
            TerminalResult(exitCode, output, finalDiagnostics, producedFiles = producedFiles)
        } catch (e: CancellationException) {
            cleanupExecutionFiles(hostOutFile, hostErrFile, hostStatusFile)
            throw e
        } catch (e: Exception) {
            cleanupExecutionFiles(hostOutFile, hostErrFile, hostStatusFile)
            log.error("command execution failed: ${e.message}")
            TerminalResult(-1, "", "执行异常: ${e.message}")
        } finally {
            execCounter.decrementAndGet()
        }
    }

    override suspend fun releaseBackgroundSession(id: String): Unit = withContext(Dispatchers.IO) {
        val retained = retainedSessions.remove(id) ?: return@withContext
        log.info("releasing retained proot background session: id=$id")
        terminateProcessTree(retained)
    }

    override fun hasActiveExec(id: String): Boolean = (activeExecs[id]?.get() ?: 0) > 0

    override suspend fun check(bin: String): RuntimeCheckResult = withContext(Dispatchers.IO) {
        val result = exec(
            ExecRequest(
                id = "__system__",
                command = "command -v $bin",
                cwd = File(dataDir, "workspace").also { it.mkdirs() },
                timeoutMs = 5_000L,
            )
        )
        val present = result.exitCode == 0 && result.stdout.isNotBlank()
        if (!present) {
            log.warn(
                "check $bin failed: exitCode=${result.exitCode}, timedOut=${result.timedOut}, " +
                    "stderr=${result.stderr.trim().take(200)}",
            )
        }
        RuntimeCheckResult(bin, present, result.stdout.trim().takeIf { present })
    }

    /**
     * 宿主路径 → guest 内路径：按运行时自身的 bind 映射做前缀翻译。
     *
     * 目前只有两条前缀映射：受管下载缓存（[hostCacheDir] → [ProotRuntimeLocations.GUEST_CACHE_DIR]）
     * 与用户级全局安装目录（[hostGlobalInstallDir] → [ProotRuntimeLocations.GUEST_GLOBAL_INSTALL_DIR]）。
     * 调用方只传宿主路径，不得自行拼写 guest 路径。
     * 不在任何 bind 前缀内的宿主路径在 guest 内没有对应位置，明确报错而不返回宿主路径。
     */
    override fun toRuntimePath(hostPath: File): String {
        val host = hostPath.absolutePath
        val cacheRoot = hostCacheDir().absolutePath
        val globalRoot = hostGlobalInstallDir().absolutePath
        return when {
            host == cacheRoot -> ProotRuntimeLocations.GUEST_CACHE_DIR
            host.startsWith("$cacheRoot${File.separator}") ->
                ProotRuntimeLocations.GUEST_CACHE_DIR + host.removePrefix(cacheRoot)
            host == globalRoot -> ProotRuntimeLocations.GUEST_GLOBAL_INSTALL_DIR
            host.startsWith("$globalRoot${File.separator}") ->
                ProotRuntimeLocations.GUEST_GLOBAL_INSTALL_DIR + host.removePrefix(globalRoot)
            else -> throw IllegalArgumentException("no bind mapping for host path: $host")
        }
    }

    private fun hostCacheDir(): File = File(dataDir, "cache")

    private fun hostGlobalInstallDir(): File =
        File(dataDir, ProotRuntimeLocations.HOST_GLOBAL_INSTALL_DIR_RELATIVE)

    private fun cleanupExecutionFiles(outFile: File, errFile: File, statusFile: File) {
        runCatching { outFile.delete() }
        runCatching { errFile.delete() }
        runCatching { statusFile.delete() }
    }

    private fun mergeDiagnostics(commandStderr: String, runtimeStderr: String): String = buildString {
        append(commandStderr)
        if (commandStderr.isNotEmpty() && runtimeStderr.isNotEmpty() && !commandStderr.endsWith('\n')) {
            appendLine()
        }
        append(runtimeStderr)
    }

    /**
     * 读 shell 持久化的退出码状态文件。childFinished 收口时命令主体（node/bash）刚退出，
     * 但 bash 写状态文件（`echo $? > statusfile`）可能略晚于子进程从 ppid 视图消失，故短暂重试等待。
     * 读不到时返回 -1，让上层按失败处理而非误判成功。
     */
    private fun readPersistedExitCode(statusFile: File, maxWaitMs: Long = 1_500L): Int {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            val code = runCatching { statusFile.readText().trim().toIntOrNull() }.getOrNull()
            if (code != null) return code
            Thread.sleep(50)
        }
        log.warn(
            "unable to read exit code status file, treating as failure: ${statusFile.absolutePath}; " +
                "if SELinux is Enforcing, proot ptrace may be denied by policy",
        )
        return -1
    }

    /** 是否存在 ppid == [parentPid] 的进程（命令主体是否仍在运行）。 */
    private fun hasChildProcess(parentPid: Int): Boolean = childPidsOf(parentPid).isNotEmpty()

    /**
     * 终止 proot 及其子进程树。daemon 场景下只 destroy proot 父进程不够：guest 内 fork 出来的
     * 进程可能仍以宿主子进程形式存活，并继续持有 stdout/stderr 管道。超时语义必须明确杀掉整棵树。
     */
    private fun terminateProcessTree(process: Process) {
        val rootPid = processPid(process)
        if (rootPid > 0) {
            // 必须杀整棵子孙树，而不只是 proot 的直接子进程：命令链是 proot → bash 包装 → bash → pip，
            // 只杀直接子进程时内层 bash 与 pip 会被孤儿化（ppid→1）继续跑。
            // 先 SIGSTOP 冻结再收集，避免收集期间进程继续 fork 出漏网的新进程。
            val tree = freezeProcessTree(rootPid)
            tree.forEach { pid ->
                runCatching { android.os.Process.killProcess(pid) }
                    .onFailure { log.warn("failed to kill process: pid=$pid, reason=${it.message}") }
            }
        }
        process.destroyForcibly()
    }

    /** 冻结 [rootPid] 及其全部子孙进程，返回冻结到的 pid（根在前）。新发现的子进程会继续冻结直到树不再增长。 */
    private fun freezeProcessTree(rootPid: Int): List<Int> {
        val frozen = linkedSetOf(rootPid)
        stopProcess(rootPid)
        while (true) {
            val parents = parentMap()
            val found = parents.filter { (pid, ppid) -> ppid in frozen && pid !in frozen }.keys
            if (found.isEmpty()) return frozen.toList()
            found.forEach { pid ->
                stopProcess(pid)
                frozen += pid
            }
        }
    }

    private fun stopProcess(pid: Int) {
        runCatching { android.os.Process.sendSignal(pid, SIGSTOP) }
            .onFailure { log.warn("failed to stop process: pid=$pid, reason=${it.message}") }
    }

    /** 扫一次 /proc/<pid>/stat，返回 pid → ppid。 */
    private fun parentMap(): Map<Int, Int> {
        val pidDirs = File("/proc").listFiles { f -> f.isDirectory && f.name.all { it.isDigit() } } ?: return emptyMap()
        return pidDirs.mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            val ppid = readParentPid(dir) ?: return@mapNotNull null
            pid to ppid
        }.toMap()
    }

    private fun readParentPid(procDir: File): Int? {
        val stat = runCatching { File(procDir, "stat").readText() }.getOrNull() ?: return null
        val rparen = stat.lastIndexOf(')')
        if (rparen < 0) return null
        return stat.substring(rparen + 1).trim().split(Regex("\\s+")).getOrNull(1)?.toIntOrNull()
    }

    /** 反射读取 Process 的 pid；不同实现/版本字段可能不存在，失败返回 -1。 */
    private fun processPid(process: Process): Int = runCatching {
        val pidField = process.javaClass.getDeclaredField("pid")
        pidField.isAccessible = true
        (pidField.get(process) as Number).toInt()
    }.getOrElse {
        log.warn("failed to read pid via reflection, falling back to destroyForcibly: ${it.message}")
        -1
    }

    /** 扫 /proc/<pid>/stat，返回 ppid == [parentPid] 的进程 pid 列表。 */
    private fun childPidsOf(parentPid: Int): List<Int> =
        parentMap().filterValues { it == parentPid }.keys.toList()

    /**
     * 构造 proot guest 的 TZ 环境变量。rootfs 有 tzdata 时用 IANA（如 Asia/Shanghai），
     * glibc 与 Go 均可用；无 tzdata 时退回 POSIX（glibc/python 可用，Go 时间仍会差整时区偏移）。
     */
    private fun buildProotTz(): String {
        val deviceZone = TimeZone.getDefault().id
        val zoneinfoFile = File(rootfsDir, "usr/share/zoneinfo/$deviceZone")
        if (zoneinfoFile.isFile) return deviceZone
        return buildPosixTz()
    }

    /** POSIX TZ 回退（如 UTC+8 → "LOC-8"）。仅在没有 tzdata 时使用。 */
    private fun buildPosixTz(): String {
        val offsetMs = TimeZone.getDefault().getOffset(System.currentTimeMillis())
        val totalMinutes = offsetMs / 60_000
        val absMinutes = kotlin.math.abs(totalMinutes)
        val hours = absMinutes / 60
        val minutes = absMinutes % 60
        // 东半球（totalMinutes >= 0）→ POSIX 偏移为负；西半球 → 为正（可省略 +）。
        val sign = if (totalMinutes >= 0) "-" else ""
        val offset = if (minutes == 0) "$sign$hours" else "$sign$hours:${"%02d".format(minutes)}"
        return "LOC$offset"
    }

    private fun buildProotCommand(
        command: String,
        hostWorkDir: File,
        hostHome: File?,
        guestOutFile: String,
        guestErrFile: String,
        guestStatusFile: String,
        prootTz: String,
        allowLinkToSymlink: Boolean,
    ): List<String> {
        val guestPath = "${ProotRuntimeLocations.GUEST_NPM_GLOBAL_BIN}:" +
            "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        val cmd = mutableListOf(
            prootBin.absolutePath,
            "-r", rootfsDir.absolutePath,  // rootfs 根
            "-0",                           // 模拟 root（uid 0）
        )
        // --link2symlink 把 dpkg/apt 的 hardlink 透明转 symlink，绕过 Android 私有目录 hardlink 限制。
        // 但它会破坏 npm cacache 的原子 rename，故默认不加，仅在调用方显式声明 dpkg 兼容场景
        // 且探测支持时才启用。
        if (link2symlinkSupported == true && allowLinkToSymlink) {
            cmd.add("--link2symlink")
        }
        cmd.addAll(
            listOf(
                "-b", "/dev",
                "-b", "/proc",
                "-b", "/sys",
                "-b", "${hostWorkDir.absolutePath}:${ProotRuntimeLocations.GUEST_WORK_DIR}",
            )
        )
        // 下载缓存与全局安装目录。
        cmd.addAll(ProotGlobalInstallMounts.bindArgs(hostCacheDir(), hostGlobalInstallDir()))
        // HOME 覆盖 bind：调用方 home 非空时，bind 到 guest 的 /root，实现跨调用隔离。
        // proot 后绑定覆盖先绑定；null 时使用 rootfs 默认 /root（跨调用共享）。
        if (hostHome != null) {
            cmd.add("-b")
            cmd.add("${hostHome.absolutePath}:${ProotRuntimeLocations.GUEST_HOME}")
        }
        // 外部存储桥接：把调用方指定的宿主目录 bind 到 guest 的 /sdcard，
        // 使命令写入的产物对用户可见、用户投喂的文件可被读。目录须已存在。
        val bridgeHostRoot = externalBridgeHostRoot?.invoke()
        if (bridgeHostRoot != null && bridgeHostRoot.isDirectory) {
            cmd.add("-b")
            cmd.add("${bridgeHostRoot.absolutePath}:${ProotRuntimeLocations.GUEST_SDCARD}")
        }
        // fake /proc：Android /proc/stat 等被限，apt/dpkg 读取会失败。用 rootfs 内预置的假文件
        // 覆盖绑定（在 -b /proc 之后，单文件绑定优先级更高）。文件不存在则跳过该项。
        listOf(
            ".stat" to "/proc/stat",
            ".vmstat" to "/proc/vmstat",
            ".loadavg" to "/proc/loadavg",
            ".uptime" to "/proc/uptime",
            ".version" to "/proc/version",
        ).forEach { (fakeName, guestProcPath) ->
            val fake = File(rootfsDir, "proc/$fakeName")
            if (fake.exists()) {
                cmd.add("-b")
                cmd.add("${fake.absolutePath}:$guestProcPath")
            }
        }
        cmd.addAll(
            listOf(
                // 工作目录由 proot 自身设置（-w），proot 内部完成 chdir，不经过子 shell 的
                // chdir syscall——后者在 Android app 进程的 seccomp 策略下会被拦截返回 ENOSYS。
                "-w", ProotRuntimeLocations.GUEST_WORK_DIR,
                // 用 guest 内 env 重置 PATH（proot 会透传宿主 PATH，必须覆盖）。
                "/usr/bin/env",
                "PATH=$guestPath",
                "HOME=${ProotRuntimeLocations.GUEST_HOME}",
            ) + ProotGlobalInstallMounts.envArgs + listOf(
                // 关键：关闭 libuv 的 io_uring。node 的异步 fs（mkdir/writeFile/rename）默认走
                // io_uring，其 SQE 提交不经 ptrace/seccomp 拦截，proot 无法做 guest→host 路径翻译，
                // 异步 fs 会拿 guest 路径直打宿主内核 → ENOENT。置 0 强制 libuv 走线程池 syscall。
                "UV_USE_IO_URING=0",
                // 临时目录：覆盖宿主继承的 Android 路径，使 guest 内程序使用 rootfs 内的 /tmp。
                "TMPDIR=/tmp",
                "TEMP=/tmp",
                "TMP=/tmp",
                "TZ=$prootTz",
                "USER=root",
                "LOGNAME=root",
                "SHELL=/usr/bin/bash",
                // command 作为独立 argv 元素传给 bash -c，ProcessBuilder 不做 shell 分词，无需转义。
                // 不用 -l(login shell)：proot 下每次跑 /etc/profile 全套初始化是隐藏的大开销，
                // PATH/HOME/全局安装目录已由 /usr/bin/env 显式注入、不依赖 profile。
                // 用户命令放在子 shell 中执行：① 顶层 exit/exec 只结束子 shell，外层仍能写 status；
                // ② heredoc 结束标记（EOF）保持独占一行，不被重定向污染。
                "/usr/bin/bash", "-c",
                "(\n$command\n) > '$guestOutFile' 2> '$guestErrFile'\n" +
                    "__runtime_status=\$?\n" +
                    "echo \$__runtime_status > '$guestStatusFile'\n" +
                    "exit \$__runtime_status",
            )
        )
        return cmd
    }

    private companion object {
        /** Linux SIGSTOP（arm64/x86 相同）；android.os.Process 未提供该常量。 */
        const val SIGSTOP = 19

        /**
         * 运行时管理的环境变量键。调用方 [ExecRequest.env] 不得包含这些键：
         * 前三个是 guest 内由 `/usr/bin/env` 显式注入的基准环境，后三个是 proot 宿主进程
         * 自身的动态链接/临时目录关键配置，被覆盖会直接破坏执行。
         */
        val RESERVED_ENV_KEYS: Set<String> = setOf(
            "HOME", "PATH", "NODE_PATH",
            "PROOT_LOADER", "PROOT_TMP_DIR", "LD_LIBRARY_PATH",
        )
    }
}
