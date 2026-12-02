#!/usr/bin/env bash
# FrpDock 环境引导：本机沙箱禁止写 C:\Users\<user>\.gradle，
# 因此所有 Gradle 状态都收敛到工程内部。每次开新 shell 都要 source 一次。
#
#   source scripts/env.sh
#
set -u

FRPDOCK_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export FRPDOCK_ROOT

# JDK 21（Android Studio 自带），AGP 8.13 要求 17+。
export JAVA_HOME='C:\Program Files\Android\openjdk\jdk-21.0.8'

# Android SDK。
export ANDROID_HOME='C:\Program Files (x86)\Android\android-sdk'
export ANDROID_SDK_ROOT="$ANDROID_HOME"

# Gradle 状态全部落在工程内（沙箱限制）。
# 必须转成 Windows 形式：Gradle 是原生 Windows 程序，不认 /c/... 这类 MSYS 路径，
# 传错会表现为 "Could not initialize native services / native-platform.dll"。
export GRADLE_USER_HOME="$(cygpath -w "$FRPDOCK_ROOT/.gradle-home" 2>/dev/null || echo "$FRPDOCK_ROOT/.gradle-home")"

# Gradle 发行版（bootstrap 下载解压后的本地副本，供首次生成 wrapper 用）。
export GRADLE_BIN="$FRPDOCK_ROOT/.bootstrap/gradle-8.14.3/bin"

# MSYS 路径转换要小心：JAVA_HOME 必须是 Windows 形式，PATH 里给 POSIX 形式。
export PATH="/c/Program Files (x86)/Android/android-sdk/platform-tools:/c/Program Files/Android/openjdk/jdk-21.0.8/bin:$PATH"

echo "JAVA_HOME=$JAVA_HOME"
echo "ANDROID_HOME=$ANDROID_HOME"
echo "GRADLE_USER_HOME=$GRADLE_USER_HOME"
