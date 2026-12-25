#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK_DIR" || ! -d "$SDK_DIR" ]]; then
  echo "ERROR: Set ANDROID_HOME or ANDROID_SDK_ROOT." >&2
  exit 1
fi

BT_DIR="$(ls -d "$SDK_DIR"/build-tools/* | sort -V | tail -n 1)"
PLAT_DIR="$(ls -d "$SDK_DIR"/platforms/android-* | sort -V | tail -n 1)"
ANDROID_JAR="$PLAT_DIR/android.jar"

BUILD="$ROOT/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/stubs" "$BUILD/classes" "$BUILD/dex" "$BUILD/res_compiled" "$BUILD/out"

echo "[1/6] Compiling Xposed compile-only stubs..."
javac -source 11 -target 11 -cp "$ANDROID_JAR" -d "$BUILD/stubs" \
  "$ROOT/stubs/de/robv/android/xposed/XC_MethodHook.java" \
  "$ROOT/stubs/de/robv/android/xposed/XposedBridge.java" \
  "$ROOT/stubs/de/robv/android/xposed/IXposedHookLoadPackage.java" \
  "$ROOT/stubs/de/robv/android/xposed/callbacks/XC_LoadPackage.java"

echo "[2/6] Compiling module sources..."
javac -source 11 -target 11 -cp "$ANDROID_JAR:$BUILD/stubs" -d "$BUILD/classes" \
  "$ROOT/src/io/github/likezhy/geminifontcache/FontCacheHook.java"

echo "[3/6] Building DEX via d8..."
mapfile -t CLASS_FILES < <(find "$BUILD/classes" -name '*.class')
"$BT_DIR/d8" --release --min-api 28 --lib "$ANDROID_JAR" --output "$BUILD/dex" "${CLASS_FILES[@]}"

echo "[4/6] Linking resources via aapt2..."
"$BT_DIR/aapt2" compile --dir "$ROOT/res" -o "$BUILD/res_compiled/res.zip"
"$BT_DIR/aapt2" link -o "$BUILD/out/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/AndroidManifest.xml" \
  "$BUILD/res_compiled/res.zip" \
  -A "$ROOT/assets" \
  --auto-add-overlay

echo "[5/6] Packaging classes.dex & zipalign..."
cp "$BUILD/out/unsigned.apk" "$BUILD/out/with_dex.apk"
(cd "$BUILD/dex" && zip -0 -q "$BUILD/out/with_dex.apk" classes.dex)
"$BT_DIR/zipalign" -f -p 4 "$BUILD/out/with_dex.apk" "$BUILD/out/aligned.apk"

echo "[6/6] Signing APK..."
KEYSTORE="${KEYSTORE:-$BUILD/debug.keystore}"
KS_PASS="${KS_PASS:-android}"
KEY_ALIAS="${KEY_ALIAS:-debug}"
KEY_PASS="${KEY_PASS:-android}"
if [[ ! -f "$KEYSTORE" ]]; then
  keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KS_PASS" \
    -alias "$KEY_ALIAS" -keypass "$KEY_PASS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=GeminiFontCache,O=LikeZHY,C=CN" >/dev/null 2>&1
fi

OUT_APK="${OUT_APK:-$BUILD/out/GeminiFontCache.apk}"
mkdir -p "$(dirname "$OUT_APK")"
"$BT_DIR/apksigner" sign --ks "$KEYSTORE" \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KEY_PASS" \
  --out "$OUT_APK" "$BUILD/out/aligned.apk"
"$BT_DIR/apksigner" verify "$OUT_APK"

sha256sum "$OUT_APK"
ls -lh "$OUT_APK"
