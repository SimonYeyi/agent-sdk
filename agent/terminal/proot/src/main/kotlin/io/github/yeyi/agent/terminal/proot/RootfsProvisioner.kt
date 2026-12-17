package io.github.yeyi.agent.terminal.proot

import io.github.yeyi.agent.log.LoggingTagged
import java.io.File
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest

/**
 * rootfs 供给器。
 * 优先从 APK assets 解包（开发阶段），assets 不存在时从网络下载。
 * sha256 校验确保完整性。
 *
 * @param rootfsUrl rootfs 网络下载地址（assets 缺失时使用）。
 * @param prootUrl proot 兜底二进制的网络下载地址（nativeLibDir 缺失时使用）。
 * @param expectedRootfsSha256 rootfs 归档的预期 sha256。
 * @param expectedProotSha256 proot 兜底二进制的预期 sha256。
 * @param dnsServersProvider 宿主当前 DNS 服务器提供器。proot guest 无法继承宿主 resolv.conf，
 *   必须由 app 层（ConnectivityManager）读取真实 DNS 注入。返回空列表表示当前无可用网络，
 *   此时按「明确失败」处理而非回退到写死的公网 DNS（公网 DNS 在部分网络不可达）。
 * @param rootfsVersion rootfs 内容版本号。每次 rootfs 内置内容变更时递增，设备上记录已解包版本，
 *   不一致时强制重新解包。
 * @param customHostsEntries 自定义 hosts 条目（hostname → IP），写入 rootfs /etc/hosts，绕过 DNS 解析。
 * @param nativeProotAvailable 宿主 native 库目录是否已提供 libproot.so；为 true 时跳过 proot 兜底二进制安装
 *   （运行时直接使用 nativeLibDir 的 libproot.so，无需再下载兜底）。
 */
public class RootfsProvisioner(
    private val rootfsUrl: String,
    private val prootUrl: String,
    private val expectedRootfsSha256: String,
    private val expectedProotSha256: String,
    private val dnsServersProvider: () -> List<String>,
    private val rootfsVersion: String = "1",
    private val customHostsEntries: Map<String, String> = emptyMap(),
    private val nativeProotAvailable: () -> Boolean = { false },
) {
    private val log = LoggingTagged("agent.terminal.proot.RootfsProvisioner")

    public sealed interface ProvisionResult {
        public data object Success : ProvisionResult
        public data class Failed(public val reason: String) : ProvisionResult
    }

    public fun interface ProgressListener {
        public fun onProgress(stage: String, percent: Int)
    }

    public var progressListener: ProgressListener? = null

    /** assets 流提供器。由 app 层注入（Context.assets.open）。返回 null 表示 asset 不存在。 */
    public var assetProvider: ((assetPath: String) -> InputStream?)? = null

    /** rootfs 版本标记文件：记录设备上已解包 rootfs 的内容版本。 */
    private fun versionMarker(dataDir: File): File = versionMarkerIn(File(dataDir, "rootfs"))

    private fun versionMarkerIn(rootfsDir: File): File = File(rootfsDir, ".rootfs_version")

    /**
     * 是否需要（重新）解包 rootfs：目录缺失/为空，或版本标记与当前内置版本不一致。
     * 版本不一致 = 内置了新 rootfs，老用户旧 rootfs 需被替换。
     */
    public fun needsProvision(dataDir: File): Boolean {
        val rootfsDir = File(dataDir, "rootfs")
        if (!rootfsDir.exists() || rootfsDir.list()?.isEmpty() != false) return true
        val installed = versionMarker(dataDir).takeIf { it.isFile }?.readText()?.trim()
        if (installed != rootfsVersion) {
            log.info("rootfs version mismatch (installed=$installed, current=$rootfsVersion), re-provisioning")
            return true
        }
        return false
    }

    public fun provision(dataDir: File): ProvisionResult {
        val rootfsDir = File(dataDir, "rootfs")
        val prootFile = File(dataDir, "proot")

        return try {
            // proot 兜底二进制（nativeLibDir 已有 libproot.so 时无需此项）
            if (!prootFile.exists() && !nativeProotAvailable()) {
                progressListener?.onProgress("安装 proot", 0)
                val assetStream = assetProvider?.invoke("proot/proot-arm64")
                if (assetStream != null) {
                    log.info("extracting proot from assets")
                    assetStream.use { input -> prootFile.outputStream().use { output -> input.copyTo(output) } }
                } else {
                    log.info("downloading proot...")
                    downloadAndVerify(prootUrl, prootFile, expectedProotSha256)
                }
                prootFile.setExecutable(true)
                progressListener?.onProgress("安装 proot", 100)
            }

            // rootfs（目录缺失/为空，或版本不一致时重新解包）
            if (needsProvision(dataDir)) {
                progressListener?.onProgress("安装 rootfs", 0)
                val tarFile = obtainRootfsArchive(dataDir)
                progressListener?.onProgress("安装 rootfs", 50)

                val tempRootfsDir = File(dataDir, "rootfs.tmp")
                tempRootfsDir.deleteRecursively()
                log.info("extracting rootfs...")
                try {
                    extractTar(tarFile, tempRootfsDir)
                    configureRootfs(tempRootfsDir)
                    // 写版本标记：标志本次解包的 rootfs 内容版本
                    runCatching { versionMarkerIn(tempRootfsDir).writeText(rootfsVersion) }
                        .onFailure { log.error("failed to write rootfs version marker: ${it.message}") }
                    replaceRootfs(dataDir, rootfsDir, tempRootfsDir)
                } finally {
                    tarFile.delete()
                    tempRootfsDir.deleteRecursively()
                }
                progressListener?.onProgress("安装 rootfs", 100)
            }

            log.info("rootfs ready: ${rootfsDir.absolutePath}")
            ProvisionResult.Success
        } catch (e: Exception) {
            log.error("rootfs provision failed: ${e.message}")
            ProvisionResult.Failed(e.message ?: "未知错误")
        }
    }

    private fun obtainRootfsArchive(dataDir: File): File {
        val assetStream = assetProvider?.invoke("proot/rootfs-arm64.bin")
        return if (assetStream != null) {
            log.info("extracting rootfs from assets")
            File(dataDir, "rootfs.tar.gz").also { tarFile ->
                assetStream.use { input -> tarFile.outputStream().use { output -> input.copyTo(output) } }
            }
        } else {
            log.info("downloading rootfs...")
            val suffix = if (rootfsUrl.endsWith(".tar.xz") || rootfsUrl.endsWith(".txz")) {
                "rootfs.tar.xz"
            } else {
                "rootfs.tar.gz"
            }
            File(dataDir, suffix).also { tarFile ->
                downloadAndVerify(rootfsUrl, tarFile, expectedRootfsSha256)
            }
        }
    }

    private fun replaceRootfs(dataDir: File, rootfsDir: File, tempRootfsDir: File) {
        val backupRootfsDir = File(dataDir, "rootfs.backup")
        backupRootfsDir.deleteRecursively()

        if (rootfsDir.exists() && !rootfsDir.renameTo(backupRootfsDir)) {
            throw IllegalStateException("旧 rootfs 备份失败: ${rootfsDir.absolutePath}")
        }
        if (!tempRootfsDir.renameTo(rootfsDir)) {
            if (backupRootfsDir.exists()) {
                rootfsDir.deleteRecursively()
                backupRootfsDir.renameTo(rootfsDir)
            }
            throw IllegalStateException("新 rootfs 启用失败: ${tempRootfsDir.absolutePath}")
        }
        backupRootfsDir.deleteRecursively()
    }

    /** rootfs 初始化：hosts、镜像源、fake /proc 等运行所需的基础系统文件。 */
    private fun configureRootfs(rootfsDir: File) {
        // hosts：基础回环 + 自定义内网域名
        writeHostsFile(rootfsDir)
        // 镜像源 / fake-proc：与 DNS 无关，解包时写入
        configureMirrorSources(rootfsDir)
        writeFakeProcData(rootfsDir)
        // DNS：解包时尽力写一遍，但【不强制】——此刻网络可能尚未就绪。
        // resolv.conf 由每次 ensureReady 的 refreshDynamicRuntimeConfig 幂等刷新。
        runCatching { writeResolvConf(rootfsDir) }
            .onFailure { log.warn("解包阶段写 resolv.conf 跳过（${it.message}），将由后续 ensureReady 刷新") }
        log.info("rootfs 基础配置完成 (hosts + 镜像源 + fake-proc)")
    }

    /**
     * 进程内一次性运行时配置：hosts、镜像源、fake /proc。
     * 这些内容只随 APK 版本变化，同一进程内重复写入无新增收益，由调用方在首次就绪时跑一遍，
     * 使升级后的老 rootfs 也能获得新配置，无需强制重新解包整个 rootfs。
     */
    public fun ensureStaticRuntimeConfig(rootfsDir: File) {
        writeHostsFile(rootfsDir)
        configureMirrorSources(rootfsDir)
        writeFakeProcData(rootfsDir)
        ensureTmpDir(rootfsDir)
        ensureWorkspaceDir(rootfsDir)
    }

    /**
     * 每次就绪检查都要刷新的运行时配置：仅 DNS。
     * resolv.conf 随宿主网络切换（WiFi↔数据）变化，不能随 [ensureStaticRuntimeConfig] 一起被
     * 「进程内只跑一次」短路掉。服务器列表和文件内容都没变时不再重写。
     *
     * @return resolv.conf 是否实际被改写。内容相同则为 false。
     */
    public fun refreshDynamicRuntimeConfig(rootfsDir: File): Boolean = writeResolvConf(rootfsDir)

    /** 写入 /etc/hosts：基础回环解析 + 自定义内网域名映射。 */
    private fun writeHostsFile(rootfsDir: File) {
        val etc = File(rootfsDir, "etc").also { it.mkdirs() }
        val content = buildString {
            appendLine("127.0.0.1 localhost")
            appendLine("::1 localhost ip6-localhost ip6-loopback")
            for ((host, ip) in customHostsEntries) {
                appendLine("$ip $host")
            }
        }
        File(etc, "hosts").writeText(content)
        if (customHostsEntries.isNotEmpty()) {
            log.info("写入自定义 hosts 条目: ${customHostsEntries.entries.joinToString(", ") { "${it.key}=${it.value}" }}")
        }
    }

    /** 配置 apt/pip 国内镜像源。apt 用清华 ubuntu-ports，pip 用清华 pypi。 */
    private fun configureMirrorSources(rootfsDir: File) {
        val aptList = File(rootfsDir, "etc/apt/sources.list")
        aptList.parentFile?.mkdirs()
        val mirror = "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports"
        aptList.writeText(
            buildString {
                listOf("noble", "noble-updates", "noble-security").forEach { suite ->
                    appendLine("deb $mirror $suite main universe multiverse restricted")
                }
            }
        )
        val pipConf = File(rootfsDir, "etc/pip.conf")
        pipConf.writeText(
            "[global]\nindex-url = https://pypi.tuna.tsinghua.edu.cn/simple\ntrusted-host = pypi.tuna.tsinghua.edu.cn\n"
        )
        log.info("镜像源配置完成 (apt=tuna, pip=tuna)")
    }

    /**
     * 写入假的 /proc 数据文件（proot-distro 方案）。apt/dpkg/部分工具读 /proc/stat 等会失败，
     * 这些文件由 proot 启动时 `-b $rootfs/proc/.stat:/proc/stat` 绑定生效。
     * 数据取自 proot-distro 的标准 fake sysdata（典型 Linux 值，仅用于让读取不报错）。
     */
    private fun writeFakeProcData(rootfsDir: File) {
        val proc = File(rootfsDir, "proc").also { it.mkdirs() }
        File(proc, ".loadavg").writeText("0.12 0.07 0.02 2/165 765\n")
        File(proc, ".uptime").writeText("124.08 932.80\n")
        File(proc, ".version").writeText(
            "Linux version 6.2.1 (proot@termux) (gcc (GCC) 13.3.0, GNU ld (GNU Binutils) 2.42) #1 SMP PREEMPT_DYNAMIC\n"
        )
        File(proc, ".stat").writeText(FAKE_PROC_STAT)
        File(proc, ".vmstat").writeText(FAKE_PROC_VMSTAT)
        File(proc, ".sysctl_entry_cap_last_cap").writeText("40\n")
        File(proc, ".sysctl_inotify_max_user_watches").writeText("4096\n")
        log.info("fake /proc 数据写入完成")
    }

    /** 确保 /tmp 目录存在且可写（Node.js os.tmpdir() / Python tempfile 依赖）。 */
    private fun ensureTmpDir(rootfsDir: File) {
        val tmp = File(rootfsDir, "tmp")
        if (!tmp.exists()) {
            tmp.mkdirs()
            // 777 权限：临时目录需对所有用户可写（虽然 proot -0 只有 root）
            tmp.setWritable(true, false)
            tmp.setReadable(true, false)
            tmp.setExecutable(true, false)
            log.info("/tmp 目录已创建")
        }
    }

    /** guest 内预建工作目录（cwd 的 bind 目标），供 [ProotRuntimeLocations.GUEST_WORK_DIR] 挂载。 */
    private fun ensureWorkspaceDir(rootfsDir: File) {
        val workspace = File(rootfsDir, ProotRuntimeLocations.GUEST_WORK_DIR.removePrefix("/"))
        if (!workspace.exists()) {
            workspace.mkdirs()
            log.info("/workspace directory created")
        }
    }

    /**
     * 写入 resolv.conf。用宿主当前 DNS（dnsServersProvider）而非写死公网 DNS。
     * 宿主无可用 DNS 时抛异常——明确失败，不静默回退到不可达的公网 DNS。
     */
    private fun writeResolvConf(rootfsDir: File): Boolean {
        val servers = dnsServersProvider()
        if (servers.isEmpty()) {
            throw HostNetworkUnavailableException()
        }
        val content = servers.joinToString("\n", postfix = "\n") { "nameserver $it" }
        val resolv = File(rootfsDir, "etc/resolv.conf")
        if (resolv.isFile && resolv.readText() == content) return false
        resolv.parentFile?.mkdirs()
        resolv.writeText(content)
        log.info("写入 resolv.conf: ${servers.joinToString(", ")}")
        return true
    }

    private fun downloadAndVerify(url: String, target: File, expectedSha256: String) {
        target.parentFile?.mkdirs()
        URL(url).openStream().use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        if (expectedSha256.isBlank() || expectedSha256.startsWith("TO_BE_FILLED")) {
            log.warn("跳过 sha256 校验: $url (sha256 未配置)")
            return
        }
        val actual = sha256Hex(target)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            target.delete()
            throw SecurityException("sha256 校验失败: expected=$expectedSha256, actual=$actual")
        }
    }

    private fun extractTar(tarFile: File, outputDir: File) {
        outputDir.mkdirs()
        val decompressFlag = when {
            tarFile.name.endsWith(".tar.xz") || tarFile.name.endsWith(".txz") -> "J"
            tarFile.name.endsWith(".tar.gz") || tarFile.name.endsWith(".tgz") -> "z"
            else -> ""
        }
        // proot-distro 的 tarball 有顶层目录（如 ubuntu-noble-aarch64/），用 --strip-components=1 去掉
        // dev/* 是设备节点，Android 无权创建，跳过（proot 运行时用 -b 绑定宿主 /dev）
        val args = mutableListOf("tar", "-x${decompressFlag}f", tarFile.absolutePath, "-C", outputDir.absolutePath)
        args.add("--strip-components=1")
        args.add("--exclude=dev")
        args.add("--exclude=dev/*")

        val process = ProcessBuilder(args)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        // 设备节点创建失败（Operation not permitted）可忽略；只要核心文件解出即可
        val onlyDevErrors = output.lines()
            .filter { it.contains("can't create") || it.contains("Cannot") || it.contains("error") }
            .all { it.contains("/dev/") || it.contains("had errors") }
        if (exitCode != 0 && !onlyDevErrors) {
            throw RuntimeException("tar 解压失败 (exitCode=$exitCode): $output")
        }
        // 校验核心目录是否解出
        if (!File(outputDir, "bin").exists() && !File(outputDir, "usr").exists()) {
            throw RuntimeException("tar 解压后缺少核心目录 (bin/usr): $output")
        }
        log.info("rootfs 解压完成: ${outputDir.absolutePath}")
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            var read: Int
            while (input.read(buf).also { read = it } > 0) {
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        // proot-distro 标准 fake /proc/stat（典型 8 核 Linux 值，仅供读取不报错用）
        val FAKE_PROC_STAT = """
            cpu  1957 0 2877 93280 262 342 254 87 0 0
            cpu0 31 0 226 12027 82 10 4 9 0 0
            cpu1 45 0 664 11144 21 263 233 12 0 0
            cpu2 494 0 537 11283 27 10 3 8 0 0
            cpu3 359 0 234 11723 24 26 5 7 0 0
            cpu4 295 0 268 11772 10 12 2 12 0 0
            cpu5 270 0 251 11833 15 3 1 10 0 0
            cpu6 430 0 520 11386 30 8 1 12 0 0
            cpu7 30 0 172 12108 50 8 1 13 0 0
            intr 127541 38 290 0 0 0 0 4 0 1 0 0 25329 258 0 5777 277 0 0 0
            ctxt 140223
            btime 1680020856
            processes 772
            procs_running 2
            procs_blocked 0
            softirq 75663 0 5903 6 25375 10774 0 243 11685 0 21677
        """.trimIndent() + "\n"

        // proot-distro 标准 fake /proc/vmstat（精简到常被读取的关键项）
        val FAKE_PROC_VMSTAT = """
            nr_free_pages 1743136
            nr_zone_inactive_anon 179281
            nr_zone_active_anon 7183
            nr_zone_inactive_file 22858
            nr_zone_active_file 51328
            nr_zone_unevictable 642
            nr_zone_write_pending 0
            nr_mlock 0
            nr_bounce 0
            nr_free_cma 0
            nr_inactive_anon 179281
            nr_active_anon 7183
            nr_inactive_file 22858
            nr_active_file 51328
            nr_unevictable 642
            pgfault 176973
            pgmajfault 488
        """.trimIndent() + "\n"
    }
}

/**
 * 宿主无可用网络（拿不到活动网络的 DNS）导致 proot guest 无法联网。
 * 专用类型而非裸 IllegalStateException：供上层按类型识别，将「无网络」这一根因干净地分类上抛。
 */
public class HostNetworkUnavailableException :
    IllegalStateException("无法获取宿主 DNS（当前无可用网络），proot guest 联网不可用")
