package io.github.yeyi.agent.terminal.proot

import java.io.File

/**
 * 所有 proot 命令共用的下载缓存与全局安装目录挂载，以及指向全局安装目录的 npm/pip 环境变量。
 * 全局安装目录是用户级目录（相当于 `/usr/local`），查找时排在 rootfs 自带的预装依赖之前。
 * 依赖预置与业务执行必须看到同一份全局安装目录。
 */
internal object ProotGlobalInstallMounts {
    /** 返回 proot `-b` 参数；目录由框架创建，不依赖调用方事先建好。 */
    public fun bindArgs(hostCacheDir: File, hostGlobalInstallDir: File): List<String> {
        File(hostCacheDir, "pip").mkdirs()
        File(hostCacheDir, "npm").mkdirs()
        hostGlobalInstallDir.mkdirs()
        return listOf(
            "-b", "${hostCacheDir.absolutePath}:${ProotRuntimeLocations.GUEST_CACHE_DIR}",
            "-b", "${hostGlobalInstallDir.absolutePath}:${ProotRuntimeLocations.GUEST_GLOBAL_INSTALL_DIR}",
        )
    }

    /** guest 内 `/usr/bin/env` 的赋值参数。 */
    public val envArgs: List<String> = listOf(
        "NODE_PATH=${ProotRuntimeLocations.GUEST_NPM_GLOBAL_ROOT}:${ProotRuntimeLocations.GUEST_ROOTFS_NODE_MODULES}",
        "PYTHONUSERBASE=${ProotRuntimeLocations.GUEST_PYTHON_USER_BASE}",
        "npm_config_prefix=${ProotRuntimeLocations.GUEST_NPM_PREFIX}",
        "PIP_CACHE_DIR=${ProotRuntimeLocations.GUEST_PIP_CACHE_DIR}",
        "npm_config_cache=${ProotRuntimeLocations.GUEST_NPM_CACHE_DIR}",
    )
}
