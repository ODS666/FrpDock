#!/usr/bin/env bash
# 真机快速部署：装包 → 灌一份测试配置 → 拉起 → 截图。
# 只用于开发期验证，不参与正式发布。
set -euo pipefail

export PATH="/c/Program Files (x86)/Android/android-sdk/platform-tools:$PATH"
cd "$(dirname "$0")/.."

APK="${1:-app/build/outputs/apk/debug/app-debug-frpc.apk}"
PKG=com.frpdock.debug

echo "==> 安装 $APK"
adb install -r "$APK" | tail -2

echo "==> 灌入测试配置"
node - "$FRP_TOKEN" > /tmp/tunnels.json <<'JS'
const t=process.argv[2]; if(!t){console.error('请先 export FRP_TOKEN=你的 frps token');process.exit(1)}
process.stdout.write("{\n    \"version\": 1,\n    \"profiles\": [\n        {\n            \"id\": \"default\",\n            \"name\": \"阿里云测试\",\n            \"addr\": \"127.0.0.1\",\n            \"port\": 7000,\n            \"token\": \"__TOKEN__\",\n            \"useTls\": true,\n            \"tcpMux\": true\n        }\n    ],\n    \"tunnels\": [\n        {\n            \"id\": \"t1\",\n            \"name\": \"demo-tcp\",\n            \"profileId\": \"default\",\n            \"type\": \"TCP\",\n            \"localIp\": \"127.0.0.1\",\n            \"localPort\": 8080,\n            \"remotePort\": 16000,\n            \"enabled\": true\n        }\n    ],\n    \"activeProfileId\": \"default\"\n}".replace('__TOKEN__', t))
JS
adb push /tmp/tunnels.json /data/local/tmp/tunnels.json >/dev/null
adb shell "run-as $PKG mkdir -p files/config"
adb shell "run-as $PKG cp /data/local/tmp/tunnels.json files/config/tunnels.json"

echo "==> 启动"
adb shell am force-stop "$PKG"
adb shell am start -n "$PKG/com.frpdock.MainActivity" >/dev/null
sleep 3
adb exec-out screencap -p > preview/device-1-list.png
echo "==> 截图 preview/device-1-list.png"