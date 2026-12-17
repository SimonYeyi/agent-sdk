package io.github.yeyi.agent.terminal.proot

import io.github.yeyi.agent.log.LoggingTagged
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths

/**
 * 用户级全局安装目录（guest `/opt/runtime`，相当于 `/usr/local`）的准备工作。
 *
 * 预装依赖随 rootfs 装在系统目录（相当于 `/usr`），运行时的包装进这里：
 * pip 以 `--user` 安装（`PYTHONUSERBASE=/opt/runtime`），升级 rootfs 已有的包时不会卸载 rootfs 那份；
 * npm 以 `/opt/runtime` 为全局 prefix。
 *
 * @param globalInstallDirRelative 全局安装目录在数据目录下的相对路径。
 * @param runtimeFamily rootfs 家族标识（与 [RootfsProvisioner] 写入 `.rootfs_version` 的首段一致），
 *   由调用方显式给出，用于旧 rootfs 迁移判定。
 */
public class GlobalInstallDirSetup(
    private val globalInstallDirRelative: String = ProotRuntimeLocations.HOST_GLOBAL_INSTALL_DIR_RELATIVE,
    private val runtimeFamily: String = RUNTIME_FAMILY_WOLFI,
) {
    private val log = LoggingTagged("agent.terminal.proot.GlobalInstallDirSetup")

    /**
     * 在 rootfs 首次替换前迁移旧 rootfs 里用户装的全局 pip/npm 包。
     *
     * 只迁 `usr/local` 下的内容：`usr/lib` 是 rootfs 自带的系统目录（含预装依赖），
     * 新 rootfs 会带上新版本；把旧的整份拷进用户级目录会因 user site 优先而盖住新版本。
     */
    public fun migrateLegacyRootfs(dataDir: File, oldRootfsDir: File) {
        val globalInstallDir = File(dataDir, globalInstallDirRelative)
        val marker = File(globalInstallDir, LEGACY_MIGRATION_MARKER)
        if (marker.isFile) return
        globalInstallDir.mkdirs()
        val oldVersion = File(oldRootfsDir, ".rootfs_version").takeIf { it.isFile }
            ?.readText()?.trim()?.substringBefore('-')
        if (oldVersion != runtimeFamily) {
            // 不写 marker：家族判定依赖旧 rootfs 的版本标记，判错一次就永久放弃迁移会让
            // 旧全局包静默消失。下次 rootfs 解包时重试。
            log.info("legacy dependency migration skipped for a different rootfs family")
            return
        }

        mergeMissing(
            File(oldRootfsDir, "usr/local/lib/node_modules"),
            File(globalInstallDir, "lib/node_modules"),
            skipTopLevel = LEGACY_ROOTFS_PREINSTALLED_NPM,
        )
        mergeLegacyNpmBins(File(oldRootfsDir, "usr/local/bin"), File(globalInstallDir, "bin"))
        for (siteDirectory in legacyUserPythonSiteDirectories(oldRootfsDir)) {
            mergeMissing(siteDirectory, File(globalInstallDir, "lib/python3.12/site-packages"))
        }
        marker.writeText("migrated")
        log.info("migrated legacy global dependency directories")
    }

    /** 为基础解释器配置用户级 pip 安装（`--user`），并让已激活的 venv 继续使用自己的解释器。 */
    public fun configureGlobalInstallDir(dataDir: File) {
        val binDir = File(dataDir, "$globalInstallDirRelative/bin")
            .also { it.mkdirs() }
        val pythonWrapper = """#!/bin/sh
if [ -n "${'$'}{VIRTUAL_ENV:-}" ]; then
  exec "${'$'}VIRTUAL_ENV/bin/python3" "${'$'}@"
fi
if [ "${'$'}1" = "-m" ] && [ "${'$'}{2:-}" = "pip" ]; then
  PIP_USER=1 exec /usr/bin/python3 "${'$'}@"
fi
exec /usr/bin/python3 "${'$'}@"
"""
        listOf("python3", "python3.12").forEach { name ->
            writeExecutable(File(binDir, name), pythonWrapper)
        }
        writeExecutable(File(binDir, "pip"), pipWrapper)
        writeExecutable(File(binDir, "pip3"), pipWrapper)
        writeExecutable(File(binDir, "pip3.12"), pipWrapper)
        val pythonLink = File(binDir, "python")
        if (Files.isSymbolicLink(pythonLink.toPath()) &&
            Files.readSymbolicLink(pythonLink.toPath()) != Paths.get("python3")
        ) {
            Files.delete(pythonLink.toPath())
        }
        if (!Files.isSymbolicLink(pythonLink.toPath())) {
            if (pythonLink.exists()) pythonLink.delete()
            Files.createSymbolicLink(pythonLink.toPath(), Paths.get("python3"))
        }
    }

    private fun writeExecutable(file: File, content: String) {
        file.writeText(content)
        check(file.setExecutable(true, false)) { "failed to mark runtime command executable: ${file.absolutePath}" }
    }

    /** 只添加缺少的文件：用于旧 rootfs 的存量迁移，不覆盖全局安装目录里已有的内容。 */
    private fun mergeMissing(source: File, destination: File, skipTopLevel: Set<String> = emptySet()) {
        if (!source.isDirectory) return
        destination.mkdirs()
        source.listFiles()?.filterNot { it.name in skipTopLevel }?.forEach { sourceEntry ->
            val destinationEntry = File(destination, sourceEntry.name)
            val destinationExists = Files.exists(destinationEntry.toPath(), LinkOption.NOFOLLOW_LINKS)
            if (Files.isSymbolicLink(sourceEntry.toPath())) {
                if (!destinationExists) {
                    destinationEntry.parentFile?.mkdirs()
                    Files.createSymbolicLink(destinationEntry.toPath(), Files.readSymbolicLink(sourceEntry.toPath()))
                }
            } else if (sourceEntry.isDirectory) {
                if (!destinationExists) destinationEntry.mkdirs()
                check(destinationEntry.isDirectory) { "global install dir path is not a directory: ${destinationEntry.absolutePath}" }
                mergeMissing(sourceEntry, destinationEntry)
            } else if (!destinationExists) {
                destinationEntry.parentFile?.mkdirs()
                Files.copy(sourceEntry.toPath(), destinationEntry.toPath())
                destinationEntry.setExecutable(sourceEntry.canExecute(), false)
            }
        }
    }

    private fun mergeLegacyNpmBins(source: File, destination: File) {
        if (!source.isDirectory) return
        destination.mkdirs()
        source.listFiles()?.forEach { sourceEntry ->
            val destinationEntry = File(destination, sourceEntry.name)
            val exists = Files.exists(destinationEntry.toPath(), LinkOption.NOFOLLOW_LINKS)
            if (Files.isSymbolicLink(sourceEntry.toPath())) {
                if (!exists) {
                    Files.createSymbolicLink(destinationEntry.toPath(), Files.readSymbolicLink(sourceEntry.toPath()))
                }
            } else if (!exists && sourceEntry.isFile) {
                Files.copy(sourceEntry.toPath(), destinationEntry.toPath())
                destinationEntry.setExecutable(sourceEntry.canExecute(), false)
            }
        }
    }

    private fun legacyUserPythonSiteDirectories(rootfsDir: File): List<File> =
        File(rootfsDir, "usr/local/lib").listFiles()
            ?.filter { it.isDirectory && it.name.matches(Regex("python3\\.\\d+")) }
            .orEmpty()
            .flatMap { versionRoot ->
                listOf("site-packages", "dist-packages")
                    .map { File(versionRoot, it) }
                    .filter { it.isDirectory }
            }

    public companion object {
        private const val LEGACY_MIGRATION_MARKER: String = ".legacy-global-install-migrated"
        public const val RUNTIME_FAMILY_WOLFI: String = "wolfi"
        public const val RUNTIME_FAMILY_UBUNTU: String = "ubuntu"

        /** 旧 rootfs 在 `usr/local/lib/node_modules` 里自带的预装包，新 rootfs 在 `usr/lib/node_modules` 自带新版本。 */
        private val LEGACY_ROOTFS_PREINSTALLED_NPM: Set<String> = setOf("docx")

        private val pipWrapper: String = """#!/bin/sh
if [ -n "${'$'}{VIRTUAL_ENV:-}" ]; then
  exec "${'$'}VIRTUAL_ENV/bin/python3" -m pip "${'$'}@"
fi
PIP_USER=1 exec /usr/bin/python3 -m pip "${'$'}@"
"""
    }
}
