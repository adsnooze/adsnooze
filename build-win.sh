#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
# Git Bash uses POSIX paths, while the SDK batch files need Windows paths.
SDK_ROOT=${SDK_ROOT:-${ANDROID_HOME:?Set SDK_ROOT or ANDROID_HOME}}
BT=$(printf '%s\n' "$SDK_ROOT"/build-tools/* | sort -V | tail -1)
JAR=$(printf '%s\n' "$SDK_ROOT"/platforms/android-*/android.jar | sort -V | tail -1)
export JAVA_HOME=${JDK:-${JAVA_HOME:?Set JDK or JAVA_HOME}}
export PATH="$JAVA_HOME/bin:$PATH"
w() { cygpath -w "$1"; }

rm -rf build && mkdir -p build/obj build/dex
find src -name '*.java' > build/sources
javac -encoding UTF-8 --release 8 -classpath "$(w "$JAR")" -d build/obj @build/sources
jar cf build/app.jar -C build/obj .
"$BT/d8.bat" --release --lib "$(w "$JAR")" --min-api 29 --output build/dex build/app.jar
"$BT/aapt2.exe" compile --dir res -o build/res.zip

mkdir -p build/assets/models
cp LICENSE THIRD_PARTY_NOTICES.txt build/assets/
# Keep export metadata out of the APK even when replacing the bundled models.
grep -Ev '^[[:space:]]*[#!]' adnet_models/detector.properties > build/assets/models/detector.properties
if [[ ! -s "adnet_models/aeff_v21_i8.aeff" ]]; then
    ./tools/fetch-models.sh
fi
test -s "adnet_models/aeff_v21_i8.aeff" || { echo "Missing or empty aeff_v21_i8.aeff" >&2; exit 1; }
cp "adnet_models/aeff_v21_i8.aeff" build/assets/models/
# Use jar to preserve forward slashes in APK asset names on Windows.
"$BT/aapt2.exe" link -o build/unsigned.apk -I "$(w "$JAR")" --manifest AndroidManifest.xml --min-sdk-version 29 --target-sdk-version 30 build/res.zip
jar -u -M -f build/unsigned.apk -C build/dex .
jar -u -0 -M -f build/unsigned.apk \
    -C native lib/arm64-v8a/libaeff.so \
    -C native lib/armeabi-v7a/libaeff.so
jar -u -0 -M -f build/unsigned.apk -C build assets
"$BT/zipalign.exe" -P 16 -f 4 build/unsigned.apk build/aligned.apk

# Local signing only. Keep the same key across installs.
umask 077
if [[ ! -f adsnooze.keystore ]]; then
    if [[ -z ${KS_PASS:-} ]]; then
        openssl rand -hex 24 > adsnooze.keystore.pass
        KS_PASS=$(<adsnooze.keystore.pass)
    fi
    export KS_PASS
    keytool -genkeypair -keystore adsnooze.keystore -storepass:env KS_PASS -keypass:env KS_PASS \
        -alias adsnooze -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=AdSnooze Local"
elif [[ -z ${KS_PASS:-} && -s adsnooze.keystore.pass ]]; then
    KS_PASS=$(<adsnooze.keystore.pass)
fi
: "${KS_PASS:?Set KS_PASS for the existing local keystore}"
export KS_PASS
"$BT/apksigner.bat" sign --ks adsnooze.keystore --ks-pass env:KS_PASS --key-pass env:KS_PASS \
    --out adsnooze.apk build/aligned.apk
echo "built $(pwd)/adsnooze.apk"
