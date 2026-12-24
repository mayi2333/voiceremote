#!/usr/bin/env bash
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
export JAVA_HOME="$ROOT/tools/jdk_tmp/jdk-21.0.13.1+2"
BT="$ROOT/tools/sdk/build-tools/34.0.0"
AJ="$ROOT/tools/sdk/platforms/android-34/android.jar"
OUT=android/build
rm -rf $OUT && mkdir -p $OUT/classes $OUT/dex dist

echo '[1] aapt2 link'
"$BT/aapt2.exe" link -o $OUT/base.apk \
  --manifest android/AndroidManifest.xml \
  -I "$AJ" \
  --min-sdk-version 24 --target-sdk-version 34 \
  --version-code 1 --version-name 1.0

echo '[2] javac'
find android/src -name '*.java' > $OUT/sources.txt
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$AJ" -classpath "$AJ" \
  -d $OUT/classes @$OUT/sources.txt 2>&1 | grep -v 'bootstrap class path' || true
ls $OUT/classes/com/family/voiceremote/

echo '[3] d8'
WB=$(cygpath -w "$ROOT")
cat > $OUT/d8.bat <<BAT
@echo off
set JAVA_HOME=$WB\tools\jdk_tmp\jdk-21.0.13.1+2
call "$WB\tools\sdk\build-tools\34.0.0\d8.bat" --release --min-api 24 --lib "$WB\tools\sdk\platforms\android-34\android.jar" --output "$WB\android\build\dex" "$WB\android\build\classes\com\family\voiceremote\MainActivity.class" "$WB\android\build\classes\com\family\voiceremote\VoiceService.class"
BAT
cmd //c "$WB\\android\\build\\d8.bat"
ls -la $OUT/dex

echo '[4] package dex'
python - <<PY
import shutil, zipfile, os
shutil.copy('$OUT/base.apk', '$OUT/app-unsigned.apk')
z = zipfile.ZipFile('$OUT/app-unsigned.apk', 'a', zipfile.ZIP_DEFLATED)
z.write('$OUT/dex/classes.dex', 'classes.dex')
z.close()
print('classes.dex added', os.path.getsize('$OUT/app-unsigned.apk'))
PY

echo '[5] zipalign'
"$BT/zipalign.exe" -f -p 4 $OUT/app-unsigned.apk $OUT/app-aligned.apk

echo '[6] sign'
if [ ! -f android/debug.keystore ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore android/debug.keystore -storepass android \
    -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"
fi
cat > $OUT/sign.bat <<BAT
@echo off
set JAVA_HOME=$WB\tools\jdk_tmp\jdk-21.0.13.1+2
call "$WB\tools\sdk\build-tools\34.0.0\apksigner.bat" sign --ks "$WB\android\debug.keystore" --ks-pass pass:android --key-pass pass:android --out "$WB\dist\voiceremote.apk" "$WB\android\build\app-aligned.apk"
BAT
cmd //c "$WB\\android\\build\\sign.bat"
ls -la dist/
"$BT/apksigner.bat" verify --print-certs dist/voiceremote.apk 2>&1 | head -5 || true
echo DONE
