#!/usr/bin/env bash
# 重打「影视」触屏版 APK（FongMi mobile 5.9.9 -> 包名 com.family.hometv.app + 投屏直通/自动全屏补丁）
# 依赖（jar 不进仓库，按需从 Maven Central 下到 tools/fongmi_patch/jars/）：
#   org/smali/{smali,baksmali,dexlib2,util}/2.5.2/*.jar
#   com/google/guava/guava/27.1-android/guava-27.1-android.jar
#   com/google/code/findbugs/jsr305/3.0.2/jsr305-3.0.2.jar
#   com/beust/jcommander/1.64/jcommander-1.64.jar
#   org/antlr/antlr/3.5.2/antlr-3.5.2.jar, org/antlr/antlr-runtime/3.5.2/*.jar,
#   org/antlr/stringtemplate/3.2.1/stringtemplate-3.2.1.jar
# 另需：dist/fongmi-mobile-arm64-5.9.9.apk（原始触屏版，未改包名）
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

export JAVA_HOME="$ROOT/tools/jdk_tmp/jdk-21.0.13.1+2"
BT="$ROOT/tools/sdk/build-tools/35.0.0"
JARS="$ROOT/tools/fongmi_patch/jars"
CP="$(cygpath -w "$JARS/smali-2.5.2.jar");$(cygpath -w "$JARS/baksmali-2.5.2.jar");$(cygpath -w "$JARS/dexlib2-2.5.2.jar");$(cygpath -w "$JARS/util-2.5.2.jar");$(cygpath -w "$JARS/guava-27.1-android.jar");$(cygpath -w "$JARS/jsr305-3.0.2.jar");$(cygpath -w "$JARS/jcommander-1.64.jar");$(cygpath -w "$JARS/antlr-3.5.2.jar");$(cygpath -w "$JARS/antlr-runtime-3.5.2.jar");$(cygpath -w "$JARS/stringtemplate-3.2.1.jar")"
SRC="$ROOT/dist/fongmi-mobile-arm64-5.9.9.apk"
WORK="$ROOT/.workbuddy/tmp/fongmi_build"
OUT="$ROOT/dist/fongmi-hometv.apk"

rm -rf "$WORK"
mkdir -p "$WORK"

echo '[1] 取原始 classes.dex'
python - "$(cygpath -w "$SRC")" "$(cygpath -w "$WORK/classes.dex")" <<'PY'
import sys, zipfile
z = zipfile.ZipFile(sys.argv[1])
open(sys.argv[2], "wb").write(z.read("classes.dex"))
PY

echo '[2] baksmali'
"$JAVA_HOME/bin/java" -Xmx2g -cp "$CP" org.jf.baksmali.Main d "$(cygpath -w "$WORK/classes.dex")" -o "$(cygpath -w "$WORK/smali")"

echo '[3] 打补丁'
python "$(cygpath -w "$ROOT/tools/fongmi_patch/apply_cast_patch.py")" "$(cygpath -w "$WORK/smali")"

echo '[4] smali 回 dex'
"$JAVA_HOME/bin/java" -Xmx2g -cp "$CP" org.jf.smali.Main a "$(cygpath -w "$WORK/smali")" -o "$(cygpath -w "$WORK/classes_patched.dex")"

echo '[5] 改包名 + 换 dex'
python "$(cygpath -w "$ROOT/tools/repack_fongmi.py")" "$(cygpath -w "$SRC")" "$(cygpath -w "$WORK/classes_patched.dex")" "$(cygpath -w "$WORK/unsigned.apk")"

echo '[6] zipalign'
"$BT/zipalign.exe" -f -p 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

echo '[7] 签名'
{
  echo '@echo off'
  echo "set JAVA_HOME=$(cygpath -w "$JAVA_HOME")"
  echo "call \"$(cygpath -w "$BT/apksigner.bat")\" sign --ks \"$(cygpath -w "$ROOT/android/debug.keystore")\" --ks-pass pass:android --key-pass pass:android --out \"$(cygpath -w "$OUT")\" \"$(cygpath -w "$WORK/aligned.apk")\""
} > "$WORK/sign.bat"
cmd //c "$(cygpath -w "$WORK/sign.bat")"

ls -la "$OUT"
md5sum "$OUT"
