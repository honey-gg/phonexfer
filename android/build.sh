#!/bin/bash
# 手搓 APK：aapt2 编译资源 -> javac -> d8 -> zipalign -> apksigner
# 不用 Gradle，不联网拉依赖 —— 和 build_app.sh 手搓 .app 一个思路。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}"
BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)"
PLATFORM_DIR="$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1)"
JAR="$PLATFORM_DIR/android.jar"

# gradle/Android Studio 的 JBR 就是现成的 JDK
for cand in "${JAVA_HOME:-}" \
            "/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
            "$(dirname "$(dirname "$(command -v javac 2>/dev/null || echo /none/none)")")"; do
  if [ -n "$cand" ] && [ -x "$cand/bin/javac" ]; then JAVA_HOME="$cand"; break; fi
done
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/javac" ]; then
  echo "找不到可用的 JDK（需要 javac）。装 Android Studio 或设 JAVA_HOME。" >&2
  exit 1
fi

OUT="$HERE/build"
APP="$HERE/dist/手机互传.apk"
KS="$HERE/phonexfer.jks"
KEYPASS="phonexfer"

# aapt2 / d8 / apksigner 都是 shell 脚本，内部用 PATH 里的 java；
# macOS 自带的 /usr/bin/java 只是个会报错的桩，必须把 JBR 的 bin 放到最前面。
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

echo "==> SDK:      $SDK"
echo "==> build-tools: $(basename "$BT")"
echo "==> platform:    $(basename "$PLATFORM_DIR")"
echo "==> JDK:         $JAVA_HOME"

rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/gen" "$OUT/classes" "$OUT/dex" "$(dirname "$APP")"

echo "==> 1/6 编译资源"
"$BT/aapt2" compile --dir "$HERE/res" -o "$OUT/compiled/res.zip"

echo "==> 2/6 链接资源与清单"
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$JAR" \
  --manifest "$HERE/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  "$OUT/compiled/res.zip"

echo "==> 3/6 编译 Java"
SRCS=$(find "$HERE/src" "$OUT/gen" -name '*.java')
"$JAVA_HOME/bin/javac" --release 17 -nowarn -encoding UTF-8 \
  -classpath "$JAR" -d "$OUT/classes" $SRCS

echo "==> 4/6 转 dex（d8）"
JAVA_HOME="$JAVA_HOME" "$BT/d8" --lib "$JAR" --min-api 26 \
  --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

echo "==> 5/6 打进 APK"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
( cd "$OUT" && zip -q -j unsigned.apk dex/classes.dex )

"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

if [ ! -f "$KS" ]; then
  echo "    生成签名用 keystore（一次性，之后复用同一个）"
  "$JAVA_HOME/bin/keytool" -genkeypair -v \
    -keystore "$KS" -storetype PKCS12 \
    -alias phonexfer -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KEYPASS" -keypass "$KEYPASS" \
    -dname "CN=phonexfer, OU=local, O=local, C=CN" >/dev/null 2>&1
fi

echo "==> 6/6 签名"
"$BT/apksigner" sign \
  --ks "$KS" --ks-key-alias phonexfer \
  --ks-pass "pass:$KEYPASS" --key-pass "pass:$KEYPASS" \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out "$APP" "$OUT/aligned.apk"

"$BT/apksigner" verify --print-certs "$APP" | head -4

SIZE=$(/usr/bin/stat -f%z "$APP")
echo "==> 完成：${APP}  (${SIZE} 字节 / $((SIZE / 1024)) KB)"
