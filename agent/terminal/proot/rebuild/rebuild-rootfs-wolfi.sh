#!/usr/bin/env bash
# 【默认配方】用 Wolfi(glibc + apk) 构建终端 rootfs，对标 rebuild-rootfs-v5.sh(Ubuntu)。
# 目的：拿 apk 的干净安装+小体积，又保 glibc 预编译链（manylinux aarch64 wheel / glibc 二进制 /
# node 原生 addon 全可用）。用 docker arm64（x86 宿主需已注册 qemu-aarch64 binfmt）。
# 产出 rootfs-arm64.bin.wolfi。
#
# 关键点：Wolfi 无 minirootfs tar 下载，用官方 wolfi-base OCI 镜像做基底(它本身就是最小 apk 环境)，
# 在其中 apk add L0 基线，再 tar 导出。顶层目录仍用 ubuntu-noble-aarch64/ 以复用设备端
# RootfsProvisioner 的 --strip-components=1 解包逻辑（改基底不改解包代码）。
set -euo pipefail
cd "$(dirname "$0")"

docker run --rm -i --platform linux/arm64 -v "$PWD:/work" -w /work \
  cgr.dev/chainguard/wolfi-base:latest sh <<'DOCKEOF'
  set -e
  # root 身份跑 apk（wolfi-base 默认 root）
  apk update
  # Python 3.12 与 glibc 锁定在同一条 Wolfi 发布线，避免 latest 基底与 apk 仓库错位。
  cat > /etc/apk/world <<'WORLDEOF'
apk-tools
busybox
ca-certificates-bundle
glibc-2.44
glibc-2.44-locale-posix
ld-linux-2.44
libcrypt1-2.44
libcrypto3
libgcc
libssl3
libxcrypt
wolfi-base
wolfi-baselayout
wolfi-keys
zlib
WORLDEOF
  apk upgrade --no-cache --available
  # L0 运行时基线：python/pip/venv、node22/npm、基础工具。对齐 v5 的 L0 定位，
  # 不预装任何上层业务定制 CLI（由调用方按清单装进隔离环境）。
  # 注：wolfi-base 已自带 busybox(tar/unzip/coreutils) + apk。tar/unzip 无需单独装。
  # 真正的 unzip(非 busybox) 与 gnutar 如需完整实现可另加，这里先用 busybox 版够用。
  # 中文渲染基线：font-wqy-microhei 是文泉驿微米黑(TTC/TrueType，~5MB)，供 reportlab 等
  #   仅认 TrueType 轮廓的库直接注册(不能用 font-noto-cjk——它是 OTF/CFF，reportlab 报
  #   "postscript outlines are not supported")。fontconfig 提供 fc-list/fc-cache，
  #   让脚本能动态发现字体路径(Wolfi 极简基底默认不含 fontconfig，缺它则 fc-list 不存在)。
  # ⚠️ node/npm 版本必须匹配：apk 的 `npm` 是独立滚动更新包（当前 12.x，engines
  #   要求 node ^22.22.2 || ^24 || >=26），装在 nodejs-20 上会 EBADENGINE 直接安装失败。
  #   因此基底 node 必须 ≥22.22.2。Wolfi nodejs-22=22.23.1 满足；用它配 apk npm 12。
  apk add --no-cache \
    python-3.12 py3.12-pip \
    nodejs-22 npm \
    bash ca-certificates git curl \
    font-wqy-microhei fontconfig \
    tzdata
  # 制作期即验证 glibc 工具链真能跑（不只 --version，还要真实装包）
  python3 --version
  python3 -m pip --version
  node --version   # 必须 v22.x（≥22.22.2，满足 apk npm 12 的 engines）
  case "$(node --version)" in v22.*) : ;; *) echo "FATAL: node 不是 v22.x"; exit 1 ;; esac
  npm --version
  # node/npm engines 兼容性硬校验：npm 自查若 EBADENGINE 会打印警告，这里直接让 npm 自己
  #   跑一次真实解析（下面的 npm install）来暴露不兼容；此处先确认 npm 能正常启动不报版本错。
  npx --version
  git --version
  # tzdata：Go 等工具依赖 IANA TZ + /usr/share/zoneinfo/，纯 env 无法修复时间偏移。
  test -f /usr/share/zoneinfo/Asia/Shanghai || (echo "FATAL: tzdata 未提供 Asia/Shanghai zoneinfo"; exit 1)
  # 中文字体基线验证：fc-list 可用且能查到中文字体(:lang=zh)，否则构建失败——
  # 避免产出一个跑不了中文 PDF 的镜像。TTC(TrueType)才是 reportlab 可注册的格式。
  fc-list --version
  fc-list :lang=zh | grep -qi "wqy" \
    && echo "CJK font OK: $(fc-list :lang=zh -f "%{file}\n" | head -1)" \
    || { echo "FATAL: 中文字体未装上(fc-list :lang=zh 无 wqy)"; exit 1; }
  # ── 真实装包验证：全局安装目录 ─────────────────────────────────────────
  # 去掉 PEP 668 标记，调用方与独立终端都能直接 python3 -m pip install。
  find /usr/lib -name EXTERNALLY-MANAGED -delete
  python3 -m pip install --no-cache-dir six && python3 -c 'import six' && python3 -m pip uninstall -y six
  npm config set prefix /opt/runtime
  test "$(npm prefix -g)" = /opt/runtime
  test "$(npm root -g)" = /opt/runtime/lib/node_modules
  cd /tmp && echo "{}" > package.json && npm install is-number --no-audit --no-fund \
    && node -e "require(\"is-number\")"
  rm -rf /tmp/package.json /tmp/node_modules /root/.npm /root/.cache
  # 用户级安装目录：运行时 PYTHONUSERBASE=/opt/runtime，pip 以 --user 装到这里。
  # user site 由解释器排在系统 site-packages 之前，且升级 rootfs 里已有的包时不会卸载 rootfs 那份。
  mkdir -p /opt/runtime/lib/python3.12/site-packages
  PYTHONUSERBASE=/opt/runtime python3 - <<'PYEOF'
import site, sys, sysconfig
user = site.getusersitepackages()
system = sysconfig.get_path("purelib")
if not site.ENABLE_USER_SITE or user != "/opt/runtime/lib/python3.12/site-packages":
    sys.exit("FATAL: user site 不是 /opt/runtime: %s" % user)
if sys.path.index(user) > sys.path.index(system):
    sys.exit("FATAL: user site 未排在系统 site-packages 之前")
PYEOF
  rm -rf /opt/runtime
  # ── L1 预装依赖：装进 rootfs 系统目录，随 rootfs 一起交付和升级 ──────────────────
  # 相当于发行版的 /usr；调用方与独立终端后装的包在 /opt/runtime（相当于 /usr/local），查找时优先。
  # 注：L1 预装清单是「参考默认」，各 app 按需裁剪；运行时本身只依赖上面的 L0 基线。
  python3 -m pip install --no-cache-dir --only-binary=:all: \
    requests==2.34.2 defusedxml==0.7.1 lxml==6.1.1 openpyxl==3.1.5 pandas==3.0.5 \
    pypdf==6.15.0 pdfplumber==0.11.10 reportlab==5.0.0 pytesseract==0.3.13 \
    pdf2image==1.17.0 Pillow==12.3.0
  python3 - <<'PYEOF'
import importlib, sys
mods = ["requests", "defusedxml", "lxml", "openpyxl", "pandas", "numpy",
        "pypdf", "pdfplumber", "reportlab", "pytesseract", "pdf2image", "PIL"]
bad = []
for m in mods:
    try:
        importlib.import_module(m)
    except Exception as e:
        bad.append("%s: %s" % (m, e))
if bad:
    print("FATAL: 预置依赖 import 失败:"); [print(" -", b) for b in bad]; sys.exit(1)
print("L1 preinstall OK: %d modules" % len(mods))
PYEOF
  # docx 装进 rootfs 全局 node_modules（/usr/lib/node_modules），运行时经 NODE_PATH 可见。
  npm install -g --prefix /usr --no-audit --no-fund docx@9.7.1
  NODE_PATH=/usr/lib/node_modules node -p "Object.keys(require('docx')).includes('Document') ? 'L1 npm preinstall OK: docx' : process.exit(1)"
  NODE_PATH=/usr/lib/node_modules node - <<'NODEOF'
const {Document, Packer, Paragraph} = require('docx');
Packer.toBuffer(new Document({sections:[{children:[new Paragraph('ok')]}]})).then(b => {
  if (b.slice(0, 2).toString() !== 'PK') process.exit(1);
}).catch(e => { console.error(e); process.exit(1); });
NODEOF
  rm -rf /root/.npm
  # ── 裁剪（Wolfi 本就极简，主要裁 doc/man/pyc/node 头文件）────────────────────
  rm -rf /usr/share/doc /usr/share/man /usr/share/info /usr/include/node 2>/dev/null || true
  find /usr/lib/node_modules -iname "*.md" -delete 2>/dev/null || true
  find /usr/lib/node_modules -name "*.d.ts" -delete 2>/dev/null || true
  find /usr/lib/python3.* -depth -type d \( -name __pycache__ -o -name test -o -name tests \) \
    -exec rm -rf {} + 2>/dev/null || true
  rm -rf /var/cache/apk/* 2>/dev/null || true
  # 裁剪后复验：上面的 find 会删掉 pandas/tests、numpy/**/tests(合计约 90MiB)。
  # 这些目录运行期不该被 import，但必须实测确认——裁出一个 import 就崩的镜像比不裁更糟。
  python3 - <<PYEOF
import importlib, sys
mods = ["requests", "defusedxml", "lxml", "openpyxl", "pandas", "numpy",
        "pypdf", "pdfplumber", "reportlab", "pytesseract", "pdf2image", "PIL"]
bad = []
for m in mods:
    try:
        importlib.import_module(m)
    except Exception as e:
        bad.append("%s: %s" % (m, e))
if bad:
    print("FATAL: 裁剪后 import 失败:"); [print(" -", b) for b in bad]; sys.exit(1)
# 真实功能抽验：DataFrame 构造(pandas+numpy C 扩展)、xlsx 写入、PDF 生成。
# 只验不依赖外部二进制的三条主路径——pytesseract/pdf2image 需 tesseract/poppler，基线不含。
import pandas as pd, openpyxl, io
from reportlab.pdfgen import canvas
assert pd.DataFrame({"a": [1, 2]}).sum()["a"] == 3
wb = openpyxl.Workbook(); wb.active["A1"] = "ok"; wb.save("/tmp/_t.xlsx")
buf = io.BytesIO(); c = canvas.Canvas(buf); c.drawString(10, 10, "ok"); c.save()
assert buf.getvalue()[:4] == b"%PDF"
print("L1 post-trim OK: import + pandas/openpyxl/reportlab smoke passed")
PYEOF
  rm -f /tmp/_t.xlsx
  NODE_PATH=/usr/lib/node_modules node <<'NODEOF'
const {Document, Packer, Paragraph} = require('docx');
const doc = new Document({sections:[{children:[new Paragraph('ok')]}]});
Packer.toBuffer(doc).then(b => {
  if (b.slice(0,2).toString() !== 'PK') {
    console.log('FATAL: docx 输出不是 zip'); process.exit(1);
  }
  console.log('L1 post-trim OK: docx-js 真实生成 .docx (' + b.length + ' bytes)');
}).catch(e => { console.log('FATAL: docx 生成失败 ' + e); process.exit(1); });
NODEOF
  # 打包：真实顶层目录 ubuntu-noble-aarch64/（复用设备端 strip-components=1，禁 --transform）
  rm -rf /work/ubuntu-noble-aarch64 && mkdir -p /work/ubuntu-noble-aarch64
  tar -c --exclude=./proc/* --exclude=./sys/* --exclude=./dev/* --exclude=./work \
    -C / . | tar -x -C /work/ubuntu-noble-aarch64
  # /proc、/sys 目录项本身继承自宿主容器的活动 procfs/sysfs 挂载点权限（dr-xr-xr-x/0555，
  # 只读），而非普通目录。上面的 --exclude 只排掉了内容，目录项权限被原样打包进 tar。
  # 设备端 RootfsProvisioner.writeFakeProcData() 要往解包后的 proc/ 里写 fake 文件，
  # 0555 会导致 EACCES。改成普通可写目录，对齐 Ubuntu 基底（其 tar 内 proc/sys 本就是 0755）。
  chmod 755 /work/ubuntu-noble-aarch64/proc /work/ubuntu-noble-aarch64/sys
  cd /work && tar -czf rootfs-arm64.bin.wolfi ubuntu-noble-aarch64
  rm -rf ubuntu-noble-aarch64
  echo "=== BUILD DONE ==="
  ls -la rootfs-arm64.bin.wolfi && sha256sum rootfs-arm64.bin.wolfi
DOCKEOF
