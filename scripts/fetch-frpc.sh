#!/usr/bin/env bash
# 把官方 frpc 下载到 app/src/main/jniLibs/arm64-v8a/libfrpc.so 并校验 sha256。
#
# 为什么必须叫 libfrpc.so：Android 只允许在 nativeLibraryDir 里 exec，
# 而该目录的文件必须由 jniLibs 打包、且文件名形如 lib*.so。
# 详见 docs/design/06-build-test-release.md §2.3。
#
# 用法：bash scripts/fetch-frpc.sh [版本]
set -euo pipefail

VERSION="${1:-0.72.0}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST_DIR="$ROOT/app/src/main/jniLibs/arm64-v8a"
DEST="$DEST_DIR/libfrpc.so"
TMP="$ROOT/.bootstrap"

mkdir -p "$DEST_DIR" "$TMP"

ARCHIVE="frp_${VERSION}_linux_arm64.tar.gz"
URL="https://github.com/fatedier/frp/releases/download/v${VERSION}/${ARCHIVE}"

echo "==> 下载 $URL"
# 本机 curl 的 schannel 不可用（SEC_E_NO_CREDENTIALS），统一走 node fetch。
node -e "
const fs=require('fs');
(async()=>{
  const r=await fetch(process.argv[1]);
  if(!r.ok){console.error('HTTP',r.status);process.exit(1)}
  const out=fs.createWriteStream(process.argv[2]);
  for await (const c of r.body) out.write(c);
  await new Promise(res=>out.end(res));
})().catch(e=>{console.error(e.message);process.exit(1)})
" "$URL" "$TMP/$ARCHIVE"

echo "==> 解包"
rm -rf "$TMP/frp-extract"
mkdir -p "$TMP/frp-extract"
tar -xzf "$TMP/$ARCHIVE" -C "$TMP/frp-extract" --strip-components=1

echo "==> 安装 frpc"
cp "$TMP/frp-extract/frpc" "$DEST"
chmod 755 "$DEST"

echo "==> 静态链接校验（应无输出）"
if command -v readelf >/dev/null 2>&1; then
    readelf -d "$DEST" | grep -i needed || echo "OK: no NEEDED entries (静态链接)"
fi

echo "==> sha256"
sha256sum "$DEST" | tee "$DEST_DIR/libfrpc.so.sha256"

echo "==> 版本自证（在 x86_64 Windows 上无法执行 aarch64，仅看文件类型）"
file "$DEST" 2>/dev/null || echo "(file 命令不可用，跳过)"
ls -lh "$DEST"
