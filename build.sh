#!/usr/bin/env bash
# 构建 .gyt：dist/zkz-zw.gyt
#
# 需要 JDK 17、Android SDK（ANDROID_HOME / ANDROID_SDK_ROOT，或 local.properties 的 sdk.dir）。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

echo "[1/3] 编译插件"
bash "$ROOT/gradlew" -p "$ROOT" :plugin:assembleRelease --console=plain -q
PLUGIN_JAR="$(find plugin/build/intermediates -name classes.jar -path '*release*' | head -1)"
[ -n "$PLUGIN_JAR" ] || { echo "找不到插件 classes.jar"; exit 1; }

echo "[2/3] d8 生成 classes.dex"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ] && [ -f local.properties ]; then
  SDK="$(sed -n 's/^sdk\.dir=//p' local.properties | head -1)"
fi
[ -n "$SDK" ] || { echo "找不到 Android SDK"; exit 1; }
D8="$(ls "$SDK"/build-tools/*/d8.bat 2>/dev/null | sort -V | tail -1)"
[ -n "$D8" ] || D8="$(ls "$SDK"/build-tools/*/d8 2>/dev/null | sort -V | tail -1)"
ANDROID_JAR="$(ls "$SDK"/platforms/android-37*/android.jar 2>/dev/null | sort -V | tail -1)"
[ -n "$ANDROID_JAR" ] || ANDROID_JAR="$(ls "$SDK"/platforms/android-36*/android.jar 2>/dev/null | sort -V | tail -1)"
[ -n "$D8" ] && [ -n "$ANDROID_JAR" ] || { echo "找不到 d8 或 android.jar"; exit 1; }

OUT="$ROOT/build/plugin-dex"
rm -rf "$OUT"
mkdir -p "$OUT"
if ! "$D8" --release --min-api 26 --lib "$ANDROID_JAR" --output "$OUT" "$PLUGIN_JAR" > "$OUT/d8.log" 2>&1; then
  cat "$OUT/d8.log"
  exit 1
fi

echo "[3/3] 打包 .gyt"
mkdir -p dist
if command -v python >/dev/null 2>&1; then PY=python; else PY=python3; fi
"$PY" pack_gyt.py \
  --dex "$OUT/classes.dex" \
  --manifest gyt-manifest.json \
  --out dist/zkz-zw.gyt

echo "完成：dist/zkz-zw.gyt"