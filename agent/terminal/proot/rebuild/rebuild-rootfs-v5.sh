#!/usr/bin/env bash
# 重建定制 rootfs v5（Ubuntu 24.04 备用配方）：(1)node 用 NodeSource 20.x（满足 import
# attributes 等 Node20.11+ 语法）；(2)不预装任何上层业务定制 CLI——rootfs 只做最精简的通用
# 执行环境，业务工具由调用方按清单装进隔离环境；(3)激进裁剪体积。用 docker arm64（x86 宿主需
# 已注册 qemu-aarch64 binfmt）。产出 rootfs-arm64.bin.v5。
set -euo pipefail
cd "$(dirname "$0")"

docker run --rm --platform linux/arm64 -v "$PWD:/work" -w /work ubuntu:24.04 bash -c '
  set -e
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -q && apt-get install -y --no-install-recommends curl xz-utils ca-certificates gnupg
  # 1. 下载上游基底并解包
  curl -fsSL -o base.tar.xz https://github.com/termux/proot-distro/releases/download/v4.18.0/ubuntu-noble-aarch64-pd-v4.18.0.tar.xz
  rm -rf rootfs && mkdir -p rootfs && tar -xJf base.tar.xz -C rootfs --strip-components=1
  # 2. chroot 安装 L0 运行时基线（node 用 NodeSource 20.x，不用 apt 的 nodejs=18）
  echo "nameserver 223.5.5.5" > rootfs/etc/resolv.conf
  cp /usr/bin/qemu-aarch64-static rootfs/usr/bin/ 2>/dev/null || true
  chroot rootfs bash -c "
    export DEBIAN_FRONTEND=noninteractive
    apt-get update -q
    # python / 基础工具走 apt
    apt-get install -y --no-install-recommends \
      python3 python3-pip python3-venv \
      ca-certificates tar curl unzip git gnupg
    # Node 20 LTS：NodeSource 官方源（自带 npm/npx）。不预装任何业务定制 CLI。
    curl -fsSL https://deb.nodesource.com/setup_20.x | bash -
    apt-get install -y --no-install-recommends nodejs
    # 关键：制作期即验证 node20/npm/npx + pip/venv 真能跑
    python3 -m pip --version
    python3 -m ensurepip --version
    node --version    # 必须 v20.x
    npm --version
    npx --version
    # ── 激进裁剪（L0 只保留通用执行能力）──────────────────────────────────────
    # node 原生扩展头文件：L0 禁现场编译，运行不需要（54M）
    rm -rf /usr/include/node
    # node 自带 corepack（yarn/pnpm shim），用不到
    rm -rf /usr/lib/node_modules/corepack /usr/bin/corepack
    # npm 自带文档/man
    rm -rf /usr/lib/node_modules/npm/docs /usr/lib/node_modules/npm/man
    # 全局 node_modules 里的 *.d.ts / markdown（运行不需要）
    find /usr/lib/node_modules -name '"'"'*.d.ts'"'"' -delete 2>/dev/null || true
    find /usr/lib/node_modules -iname '"'"'*.md'"'"' -delete 2>/dev/null || true
    # doc/man/info/systemd/locale（保留 en*/C*）
    rm -rf /usr/share/doc /usr/share/man /usr/share/info /usr/share/lintian \
           /usr/lib/systemd /usr/lib/aarch64-linux-gnu/systemd \
           /usr/share/bash-completion
    find /usr/share/locale -mindepth 1 -maxdepth 1 -type d ! -name \"en*\" ! -name \"C*\" -exec rm -rf {} + 2>/dev/null || true
    # i18n locales 源（16M，编译后的 locale 不需要这些源）
    rm -rf /usr/share/i18n/locales /usr/share/i18n/charmaps
    # perl 文档/pod（git 依赖 perl 本体，但 pod/doc 不需要）
    find /usr/share/perl -type d -name pod -exec rm -rf {} + 2>/dev/null || true
    # python __pycache__ 与测试目录
    find /usr/lib/python3.* -depth -type d -name __pycache__ -exec rm -rf {} + 2>/dev/null || true
    find /usr/lib/python3.* -depth -type d -name test -exec rm -rf {} + 2>/dev/null || true
    find /usr/lib/python3.* -depth -type d -name tests -exec rm -rf {} + 2>/dev/null || true
    # apt 缓存/列表
    apt-get clean && rm -rf /var/lib/apt/lists/* /var/cache/apt/* /var/log/*
    # ── 裁剪后再验一次：系统 pip + 固定 npm 全局安装目录 ──────────────────────────
    find /usr/lib -name EXTERNALLY-MANAGED -delete
    python3 -m pip install --no-cache-dir six && python3 -c \"import six\" && python3 -m pip uninstall -y six
    npm config set prefix /opt/runtime
    test \"\$(npm prefix -g)\" = /opt/runtime
    test \"\$(npm root -g)\" = /opt/runtime/lib/node_modules
    cd /tmp && echo \"{}\" > package.json && npm install is-number --no-audit --no-fund && node -e \"require('"'"'is-number'"'"')\"
    rm -rf /tmp/package.json /tmp/node_modules /root/.npm /root/.cache 2>/dev/null || true
  "
  rm -f rootfs/usr/bin/qemu-aarch64-static
  # 3. 重打包 gzip tar：真实顶层目录 ubuntu-noble-aarch64/（禁用 --transform，避免污染软链）
  rm -rf ubuntu-noble-aarch64 && mv rootfs ubuntu-noble-aarch64
  tar -czf /work/rootfs-arm64.bin.v5 --exclude="./ubuntu-noble-aarch64/dev/*" ubuntu-noble-aarch64
  rm -rf ubuntu-noble-aarch64 base.tar.xz
  echo "=== BUILD DONE ==="
  cd /work && ls -la rootfs-arm64.bin.v5 && sha256sum rootfs-arm64.bin.v5
'
