package io.github.yeyi.agent.terminal.proot

/**
 * proot 运行时共用的 guest 内安装位置与宿主侧相对路径。
 *
 * 层级约定：rootfs 系统目录相当于发行版 `/usr`（预装依赖随 rootfs 交付），
 * 用户级全局安装目录 [GUEST_GLOBAL_INSTALL_DIR] 相当于 `/usr/local`（运行时后装的包）。
 * 查找顺序用户级优先：user site 由解释器排在系统 site-packages 之前，
 * `NODE_PATH` 里全局目录排在 rootfs 预装目录之前。
 */
public object ProotRuntimeLocations {
    /** guest 内工作目录（cwd 的 bind 目标）。 */
    public const val GUEST_WORK_DIR: String = "/workspace"

    /** guest 内 HOME（调用方 home 的 bind 目标，无 home 时用 rootfs 默认 `/root`）。 */
    public const val GUEST_HOME: String = "/root"

    /** 外部存储桥接目录在 guest 内的挂载点。 */
    public const val GUEST_SDCARD: String = "/sdcard"

    /** pip/npm 下载缓存的 guest 挂载根。 */
    public const val GUEST_CACHE_DIR: String = "/root/.cache"

    public const val GUEST_PIP_CACHE_DIR: String = "$GUEST_CACHE_DIR/pip"
    public const val GUEST_NPM_CACHE_DIR: String = "$GUEST_CACHE_DIR/npm"

    /** 用户级全局安装目录（guest 内，相当于 `/usr/local`）。 */
    public const val GUEST_GLOBAL_INSTALL_DIR: String = "/opt/runtime"

    /** pip `--user` 的安装根：用户级目录，rootfs 系统目录自带预装依赖。 */
    public const val GUEST_PYTHON_USER_BASE: String = GUEST_GLOBAL_INSTALL_DIR
    public const val GUEST_PYTHON_SITE_PACKAGES: String = "$GUEST_GLOBAL_INSTALL_DIR/lib/python3.12/site-packages"

    public const val GUEST_NPM_PREFIX: String = GUEST_GLOBAL_INSTALL_DIR
    public const val GUEST_NPM_GLOBAL_BIN: String = "$GUEST_GLOBAL_INSTALL_DIR/bin"
    public const val GUEST_NPM_GLOBAL_ROOT: String = "$GUEST_GLOBAL_INSTALL_DIR/lib/node_modules"

    /** rootfs 自带的预装 npm 包目录。 */
    public const val GUEST_ROOTFS_NODE_MODULES: String = "/usr/lib/node_modules"
    public const val GUEST_ROOTFS_PYTHON_SITE_PACKAGES: String = "/usr/lib/python3.12/site-packages"

    /** 用户级全局安装目录在宿主数据目录下的相对路径。 */
    public const val HOST_GLOBAL_INSTALL_DIR_RELATIVE: String = "opt-runtime"
}
