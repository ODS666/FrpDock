#!/usr/bin/env bash
# gradlew 的替代启动器。
#
# 为什么需要它：本机 DSH 的 bash 环境里 PATH 被破坏（分隔符全变成 ';'），
# 导致 gradlew 内部 `cygpath --path --mixed` 返回 "C;C:/..." 这种畸形路径，
# 报错 `Unable to access jarfile C;/...`。
# 这里跳过 gradlew 的路径推断逻辑，直接用 java 调 wrapper 的 main 类。
#
# 用法与 gradlew 完全一致：scripts/gw.sh :app:assembleDebug
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$ROOT/scripts/env.sh" >/dev/null
export ANDROID_USER_HOME="$(cygpath -w "$ROOT/.android")"

JAVA="/c/Program Files/Android/openjdk/jdk-21.0.8/bin/java"
WRAPPER_JAR="$ROOT/gradle/wrapper/gradle-wrapper.jar"

exec "$JAVA" \
    -Dorg.gradle.appname=gradlew \
    -classpath "$WRAPPER_JAR" \
    org.gradle.wrapper.GradleWrapperMain "$@"