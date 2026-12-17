# terminal/proot/rebuild —— rootfs 与 proot 的「配方 / 产线」

本目录是 `terminal/proot` 运行时的**上游产线**：产出 proot 运行所需的 rootfs 镜像，并说明
proot 本体与三个 native 库的来源。运行时代码、命令拼装、进程管理都在 `..`（proot 模块），本目录只放
「怎么把 rootfs / proot 造出来」的配方脚本与说明。

> 本目录**不是** Gradle 模块，不会打进任何 AAR。它是给需要重新产出 rootfs 的人看的产线说明，
> 与运行时完全解耦。

## 一、运行时到底需要什么

`ProotTerminalRuntime` 启动一次 Linux 命令，实际依赖三类东西：

| 依赖 | 位置 | 说明 |
|------|------|------|
| 3 个 native 库 | `../src/main/jniLibs/arm64-v8a/` | `libproot.so`（proot 主程序）、`libproot-loader.so`（loader）、`liblibtalloc.so.2.so`（talloc 依赖，运行时由代码还原成 `libtalloc.so.2`） |
| rootfs 镜像 | 由 app 以 assets 或网络 URL 供给 | 完整 Linux 用户态根文件系统，含 node/python/pip 等基线 |
| proot 兜底二进制 | app assets `proot/proot-arm64` | nativeLibDir 已有 `libproot.so` 时此项仅作网络兜底 |

**native 库打进 AAR，rootfs 不进 AAR**（体积 ~140M，由宿主 app 决定 assets 打包还是网络下发）。
rootfs 的供给、解包、sha256 校验、版本标记重解包逻辑见 `RootfsProvisioner`。

## 二、rootfs 产线

两条配方，产物都是 gzip tar（顶层目录 `ubuntu-noble-aarch64/`，运行时用 `--strip-components=1` 解包）：

| 脚本 | 基底 | 产物 | 定位 |
|------|------|------|------|
| `rebuild-rootfs-wolfi.sh` | Wolfi（glibc + apk） | `rootfs-arm64.bin.wolfi` | **默认**，更小更干净，node 22 / python 3.12 |
| `rebuild-rootfs-v5.sh` | Ubuntu 24.04 | `rootfs-arm64.bin.v5` | 备用，node 20 / python 3.12 |

两条配方都产出「**L0 通用执行基线**」：node / npm / npx、python3 / pip / venv、bash、git、curl、
tar、unzip、tzdata 等。**不预装任何上层业务定制 CLI**——这些由调用方在 proot 内按需 pip/npm 安装。

### 用户级全局安装目录对齐

两条脚本里所有 `/opt/runtime` 都与运行时常量 `ProotRuntimeLocations.GUEST_GLOBAL_INSTALL_DIR`
一致（相当于 `/usr/local`）。预装依赖随 rootfs 装在系统目录（相当于 `/usr`），运行时后装的包
进 `/opt/runtime`（pip `--user` / npm 全局 prefix），查找时用户级目录优先，rootfs 升级不丢用户级包。

### 制作步骤

```sh
# x86 宿主先注册 qemu arm64 binfmt（仅首次）
docker run --privileged --rm tonistiigi/binfmt --install arm64

# 默认：Wolfi 配方
bash rebuild-rootfs-wolfi.sh

# 备用：Ubuntu 配方
bash rebuild-rootfs-v5.sh
```

脚本在制作期即做实跑校验（不只 `--version`，还真实 `npm install` / `pip install` / import），
裁出一个 import 就崩的镜像比不裁更糟。产出的 `sha256sum` 要回填到 app 层 `RootfsProvisioner`
的 `expectedRootfsSha256`，并递增 `rootfsVersion`（见下）。

## 三、产线产物 → 运行时的映射

1. 把产出的 rootfs 重命名为 `rootfs-arm64.bin`，放到 app 的 `assets/proot/rootfs-arm64.bin`；
   或上传到服务器，把下载 URL 填进 `RootfsProvisioner.rootfsUrl`。
2. `rootfsVersion` 格式建议 `{家族}-{序号}`，首段家族与 `GlobalInstallDirSetup.runtimeFamily`
   对齐（`wolfi` / `ubuntu`）。版本不一致时设备端会强制重新解包，并触发旧 rootfs 全局依赖迁移。
3. `expectedRootfsSha256` 填产出 tar 的 sha256；不上线网络下发时可用占位值跳过校验。

## 四、proot 二进制来源与自编

proot 本体是 [proot-me/proot](https://github.com/proot-me/proot)，**GPLv2 or later**；talloc 是
Samba 项目，LGPLv3+。当前 jniLibs 里的 3 个 native 库取自
[Operit](https://github.com/AAswordman/Operit) 所用的 Android proot 构建产物，其上游是
[green-green-avk/build-proot-android](https://github.com/green-green-avk/build-proot-android)
——一套用 Android NDK 交叉编译 proot + loader + libtalloc 的脚本 + 预编译产物。

自行编译（锁版本 / 打补丁 / 规避供应链风险）时，推荐直接复用 build-proot-android，产出后替换
`../src/main/jniLibs/arm64-v8a/` 下的三个文件。

### ⚠️ GPLv2 合规义务

proot 是 GPLv2。**只要 SDK 产物对外分发（上架、交付客户），无论用预编译还是自编二进制，都必须
履行 GPLv2 义务**：随产品提供 proot 部分的对应源码，或提供书面 offer 告知获取方式。发布前需
法务/合规确认。

## 五、native 库清单

| 文件 | 说明 |
|------|------|
| `libproot.so` | proot 主程序（ARM64 动态链接版），运行时实际执行的就是它 |
| `libproot-loader.so` | proot loader（静态链接），用于注入跟踪子进程 |
| `liblibtalloc.so.2.so` | proot 依赖的 talloc 内存库。怪名是 Android jniLibs 强制 `lib*.so` 命名所致，运行时在可写目录建 `libtalloc.so.2` 符号链接还原 |
