#!/usr/bin/env bash
# 一键打包 voiceremote.apk（Windows + 便携 JDK/SDK，无需 Gradle）
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

export JAVA_HOME="$ROOT/tools/jdk_tmp/jdk-21.0.13.1+2"
BT="$ROOT/tools/sdk/build-tools/35.0.0"
AJ="$ROOT/tools/sdk/platforms/android-34/android.jar"
SJ="$ROOT/tools/sherpa/aar/classes.jar"   # sherpa-onnx 的 Java 包装类（Kws 依赖）
KT="$ROOT/tools/kt/kotlin-stdlib.jar"     # 上面那些类是用 Kotlin 写的，运行时必须一起进 dex
OUT="android/build"
VER_CODE=29
VER_NAME=5.10

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" dist

echo '[1] aapt2 link'
# res 里目前只有一个无障碍服务配置；没有 res 目录时自动跳过（向后兼容）
RES_ARGS=""
if [ -d android/res ]; then
  "$BT/aapt2.exe" compile --dir android/res -o "$OUT/res.zip"
  RES_ARGS="-R $OUT/res.zip"
fi
"$BT/aapt2.exe" link -o "$OUT/base.apk" \
  --manifest android/AndroidManifest.xml \
  -I "$AJ" -A android/assets $RES_ARGS \
  --min-sdk-version 24 --target-sdk-version 25 \
  --version-code "$VER_CODE" --version-name "$VER_NAME"

echo '[2] javac'
find android/src -name '*.java' > "$OUT/sources.txt"
# classpath 必须用 Windows 路径 + 分号，Git Bash 不会自动转换含分号的列表
AJ_W=$(cygpath -w "$AJ")
SJ_W=$(cygpath -w "$SJ")
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$AJ_W" -classpath "$AJ_W;$SJ_W" \
  -d "$(cygpath -w "$OUT/classes")" @"$OUT/sources.txt" > "$OUT/javac.log" 2>&1 || {
    cat "$OUT/javac.log"; echo 'javac failed'; exit 1; }
grep -Ev 'bootstrap class path|^Note:' "$OUT/javac.log" || true
ls "$OUT/classes/com/family/voiceremote/"

echo '[3] jar'
"$JAVA_HOME/bin/jar" cf "$OUT/classes.jar" -C "$OUT/classes" .

echo '[4] d8 (build-tools 35，34 的 d8 对匿名内部类会 NPE)'
# 关键：sherpa 的 Java 包装类是用 Kotlin 写的，必须连 kotlin-stdlib 一起进 dex，
# 否则 Kws.init 会抛 NoClassDefFoundError(kotlin/jvm/internal/Intrinsics)，
# 表现为「唤醒词模型不可用」。
{
  echo '@echo off'
  echo "set JAVA_HOME=$(cygpath -w "$JAVA_HOME")"
  echo "call \"$(cygpath -w "$BT/d8.bat")\" --release --min-api 24 --lib \"$(cygpath -w "$AJ")\" --output \"$(cygpath -w "$OUT/dex")\" \"$(cygpath -w "$OUT/classes.jar")\" \"$(cygpath -w "$SJ")\" \"$(cygpath -w "$KT")\""
} > "$OUT/d8.bat"
cmd //c "$(cygpath -w "$OUT/d8.bat")"
ls -la "$OUT/dex"

echo '[5] package dex + assets + native libs'
python - <<PY
import os, shutil, zipfile
out = r'$OUT'
shutil.copy(os.path.join(out, 'base.apk'), os.path.join(out, 'app-unsigned.apk'))
z = zipfile.ZipFile(os.path.join(out, 'app-unsigned.apk'), 'a', zipfile.ZIP_DEFLATED)
z.write(os.path.join(out, 'dex', 'classes.dex'), 'classes.dex')
for abi in ('arm64-v8a', 'armeabi-v7a'):
    d = os.path.join('android', 'jni', abi)
    for f in sorted(os.listdir(d)):
        if f.endswith('.so'):
            z.write(os.path.join(d, f), 'lib/%s/%s' % (abi, f))
z.close()
print('apk', os.path.getsize(os.path.join(out, 'app-unsigned.apk')))
PY

echo '[6] zipalign'
"$BT/zipalign.exe" -f -p 4 "$OUT/app-unsigned.apk" "$OUT/app-aligned.apk"

echo '[7] sign'
if [ ! -f android/debug.keystore ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore android/debug.keystore -storepass android \
    -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"
fi
{
  echo '@echo off'
  echo "set JAVA_HOME=$(cygpath -w "$JAVA_HOME")"
  echo "call \"$(cygpath -w "$BT/apksigner.bat")\" sign --ks \"$(cygpath -w "$ROOT/android/debug.keystore")\" --ks-pass pass:android --key-pass pass:android --out \"$(cygpath -w "$ROOT/dist/voiceremote.apk")\" \"$(cygpath -w "$OUT/app-aligned.apk")\""
} > "$OUT/sign.bat"
cmd //c "$(cygpath -w "$OUT/sign.bat")"

ls -la dist/voiceremote.apk
echo DONE
