#!/bin/bash
set -e

# ---- 工具链 ----
export JAVA_HOME="/Applications/PyCharm CE.app/Contents/jbr/Contents/Home"
PATH="$JAVA_HOME/bin:$PATH"
SDK="$HOME/Library/Android/sdk"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"

PROJ="$(cd "$(dirname "$0")" && pwd)"
cd "$PROJ"

echo "== 清理 =="
rm -rf build gen
mkdir -p build/classes gen

echo "== 1) aapt 打包资源 + 生成 R.java =="
"$BT/aapt" package -f -m \
  -J gen \
  -M AndroidManifest.xml \
  -S res \
  -I "$ANDROID_JAR" \
  -F build/res.ap_

echo "== 2) javac 编译 =="
find src gen -name '*.java' > build/sources.txt
"$JAVA_HOME/bin/javac" -source 1.8 -target 1.8 \
  -classpath "$ANDROID_JAR" \
  -d build/classes \
  @build/sources.txt 2>&1 | grep -v "warning:" || true

echo "== 3) d8 转 dex =="
CLASSES=$(find build/classes -name '*.class')
"$BT/d8" --min-api 19 --lib "$ANDROID_JAR" --output build $CLASSES

echo "== 4) 把 classes.dex 塞进 apk =="
cp build/res.ap_ build/app-unsigned.apk
( cd build && "$BT/aapt" add app-unsigned.apk classes.dex >/dev/null )

echo "== 5) zipalign =="
"$BT/zipalign" -f 4 build/app-unsigned.apk build/app-aligned.apk

echo "== 6) 生成调试签名(若无) =="
KS="$PROJ/debug.keystore"
if [ ! -f "$KS" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -v \
    -keystore "$KS" -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"
fi

echo "== 7) apksigner 签名 =="
"$BT/apksigner" sign \
  --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --min-sdk-version 19 \
  --out "$PROJ/btpair.apk" \
  build/app-aligned.apk

echo "== 完成: $PROJ/btpair.apk =="
ls -l "$PROJ/btpair.apk"
