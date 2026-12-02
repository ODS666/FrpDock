#!/usr/bin/env bash
# 把官方 frpc 装到 app/src/main/jniLibs/arm64-v8a/libfrpc.so 并校验 sha256。
#
# 注意：本机火绒会把裸 frpc 判毒并删除（~400ms），所以这条路只用于
# **调试/本地验证**。正式出包走 scripts/build.sh（frpc 全程在内存与 zip 容器里）。
#
# 为什么必须叫 libfrpc.so：Android 只允许在 nativeLibraryDir 里 exec，
# 而该目录的文件必须由 jniLibs 打包、且文件名形如 lib*.so。
# 详见 docs/design/06-build-test-release.md §2.3。
#
# 用法：bash scripts/fetch-frpc.sh [版本]   # 版本必须与 scripts/frpc-meta.json 一致
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

META_VERSION="$(node -e "process.stdout.write(require('./scripts/frpc-meta.json').version)")"
VERSION="${1:-$META_VERSION}"
if [ "$VERSION" != "$META_VERSION" ]; then
    echo "版本 $VERSION 与 scripts/frpc-meta.json 的 $META_VERSION 不一致，拒绝继续" >&2
    exit 1
fi

DEST_DIR="$ROOT/app/src/main/jniLibs/arm64-v8a"
DEST="$DEST_DIR/libfrpc.so"
mkdir -p "$DEST_DIR"

# 复用 pack-frpc.js：它负责下载、校验发行包与包内 frpc 的 sha256、再压成 .gz。
node scripts/pack-frpc.js

echo "==> 解压到 jniLibs（裸 ELF 落盘，火绒可能秒删；正式出包请用 build.sh）"
node -e "
const fs=require('fs'),zlib=require('zlib'),c=require('crypto');
const meta=require('./scripts/frpc-meta.json');
const elf=zlib.gunzipSync(fs.readFileSync('.bootstrap/frpc.bin.gz'));
const sha=c.createHash('sha256').update(elf).digest('hex');
if(meta.frpcSha256 && sha!==meta.frpcSha256){console.error('sha256 不符');process.exit(1)}
fs.writeFileSync(process.argv[1],elf,{mode:0o755});
fs.writeFileSync(process.argv[1]+'.sha256',sha+'\n');
console.log('installed',elf.length,'bytes sha256='+sha);
" "$DEST"

chmod 755 "$DEST" || true

echo "==> 静态链接校验（应无输出）"
if command -v readelf >/dev/null 2>&1; then
    readelf -d "$DEST" | grep -i needed || echo "OK: no NEEDED entries (静态链接)"
fi
ls -lh "$DEST" 2>/dev/null || echo "(文件已被 AV 删除，符合预期；请用 build.sh 出包)"
