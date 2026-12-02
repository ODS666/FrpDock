#!/usr/bin/env bash
# 一键出包：assembleDebug → 注入 frpc → zipalign → 重新签名。
#
# 为什么要注入而不是直接放进 jniLibs：
# 本机火绒把 frpc 判为 HackTool/Linux.Frp.a!crit，任何落盘的 frpc 会在
# ~400ms 内被删除（实测），但装在 zip(APK) 里的同名 ELF 可长期存活。
# 详见 docs/BUILD-NOTES.md。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
# gw.sh 内部会 source env.sh，但 apksigner 需要 JAVA_HOME，这里显式再来一次。
source scripts/env.sh >/dev/null

VARIANT="${1:-debug}"
TASK=":app:assemble${VARIANT^}"
APK_DIR="app/build/outputs/apk/$VARIANT"
BASE_APK="$APK_DIR/app-$VARIANT.apk"
BT="/c/Program Files (x86)/Android/android-sdk/build-tools/37.0.0"

echo "==> [1/5] Gradle $TASK"
bash scripts/gw.sh --no-daemon "$TASK"

echo "==> [2/5] 准备 frpc.bin.gz"
if [ ! -f .bootstrap/frpc.bin.gz ]; then
    # 从零可自举：pack-frpc.js 会按 scripts/frpc-meta.json 里的 URL 下载官方发行包，
    # 校验发行包 sha256 与包内 frpc sha256 后再压成 .gz。不依赖任何本机已存在的字节。
    echo "   缺少 .bootstrap/frpc.bin.gz，从官方发行包重建"
    node scripts/pack-frpc.js
fi

echo "==> [3/5] 注入 lib/arm64-v8a/libfrpc.so"
INJECTED="$APK_DIR/app-$VARIANT-frpc-unsigned.apk"
ALIGNED="$APK_DIR/app-$VARIANT-frpc-aligned.apk"
node scripts/inject-frpc.js "$BASE_APK" .bootstrap/frpc.bin.gz "$INJECTED"

echo "==> [4/5] zipalign"
"$BT/zipalign.exe" -f -p 4 "$INJECTED" "$ALIGNED"

echo "==> [5/5] 重新签名"
SIGNED="$APK_DIR/app-$VARIANT-frpc.apk"
# release 不允许再用 debug keystore：必须通过 FRPDOCK_KS / FRPDOCK_KS_PASS / FRPDOCK_KEY_ALIAS 显式给。
if [ "$VARIANT" = "release" ]; then
    : "${FRPDOCK_KS:?release 必须提供 FRPDOCK_KS（keystore 路径）}"
    : "${FRPDOCK_KS_PASS:?release 必须提供 FRPDOCK_KS_PASS}"
    : "${FRPDOCK_KEY_ALIAS:?release 必须提供 FRPDOCK_KEY_ALIAS}"
    KS="$FRPDOCK_KS"; KS_PASS="$FRPDOCK_KS_PASS"; KS_ALIAS="$FRPDOCK_KEY_ALIAS"
    KEY_PASS_ARGS=()
    [ -n "${FRPDOCK_KEY_PASS:-}" ] && KEY_PASS_ARGS=(--key-pass "pass:$FRPDOCK_KEY_PASS")
else
    KS=".android/debug.keystore"; KS_PASS="android"; KS_ALIAS="androiddebugkey"
    KEY_PASS_ARGS=(--key-pass pass:android)
fi
"$BT/apksigner.bat" sign \
    --ks "$KS" \
    --ks-pass "pass:$KS_PASS" "${KEY_PASS_ARGS[@]}" \
    --ks-key-alias "$KS_ALIAS" \
    --out "$SIGNED.tmp" "$ALIGNED"
mv "$SIGNED.tmp" "$SIGNED"
rm -f "$INJECTED" "$ALIGNED"

echo "==> 完成: $SIGNED ($(du -h "$SIGNED" | cut -f1))"
echo "    安装: adb install -r $SIGNED"
"$BT/apksigner.bat" verify "$SIGNED" && echo "    签名校验通过"