#!/usr/bin/env bash
set -euo pipefail

ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-36.0.0}"
PLATFORM_VERSION="${PLATFORM_VERSION:-android-34}"

BT="${ANDROID_HOME}/build-tools/${BUILD_TOOLS_VERSION}"
AJ="${ANDROID_HOME}/platforms/${PLATFORM_VERSION}/android.jar"
KEYSTORE="${KEYSTORE:-debug.keystore}"
KS_PASS="${KS_PASS:-android}"
KEY_ALIAS="${KEY_ALIAS:-androiddebugkey}"
KEY_PASS="${KEY_PASS:-android}"
OUT_APK="${OUT_APK:-build/ftv-ir-manager.apk}"

rm -rf build
mkdir -p build/classes build/dex

"${BT}/aapt2" link -o build/unsigned.apk -I "${AJ}" --manifest AndroidManifest.xml -A assets
javac -source 11 -target 11 -cp "${AJ}" -d build/classes src/com/ftvir/pusher/MainActivity.java
bash "${BT}/d8" --lib "${AJ}" --output build/dex build/classes/com/ftvir/pusher/*.class
(cd build/dex && zip -u ../unsigned.apk classes.dex)
"${BT}/zipalign" -f 4 build/unsigned.apk build/aligned.apk

if [[ ! -f "${KEYSTORE}" ]]; then
  keytool -genkey -v \
    -keystore "${KEYSTORE}" \
    -storepass "${KS_PASS}" \
    -alias "${KEY_ALIAS}" \
    -keypass "${KEY_PASS}" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=FTV IR Manager,O=Local,C=US"
fi

bash "${BT}/apksigner" sign \
  --ks "${KEYSTORE}" \
  --ks-pass "pass:${KS_PASS}" \
  --key-pass "pass:${KEY_PASS}" \
  --out "${OUT_APK}" \
  build/aligned.apk

echo "Built: ${OUT_APK}"
ls -lh "${OUT_APK}"
