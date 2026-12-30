#!/usr/bin/env bash
# tools/gen-manifest.sh HTTPS_ASSET_DIRECTORY MODEL_VERSION [MIN_APP_CODE] [NOTES] > latest.json
set -euo pipefail
cd "$(dirname "$0")/.."
: "${1:?Provide an HTTPS release asset directory}" "${2:?Provide a model version}"
export JAVA_HOME=${JDK:-${JAVA_HOME:?Set JDK or JAVA_HOME}}
export PATH="$JAVA_HOME/bin:$PATH"
if [[ -n ${SDK:-} ]]; then
    BT=$SDK
    JAR=$SDK/android.jar
else
    : "${ANDROID_HOME:?Set SDK or ANDROID_HOME}"
    BT=$(printf '%s\n' "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
    JAR=$(printf '%s\n' "$ANDROID_HOME"/platforms/android-*/android.jar | sort -V | tail -1)
fi
if [[ -z ${KS_PASS:-} && -s adsnooze.keystore.pass ]]; then KS_PASS=$(<adsnooze.keystore.pass); fi
export KS_PASS=${KS_PASS:?Provide the signing key password}
badging=$("$BT/aapt2" dump badging adsnooze.apk)
grep -q "^package: name='tv.adsnooze.app' " <<<"$badging"
version=$(sed -n "s/^package: .*versionName='\\([^']*\\)'.*/\\1/p" <<<"$badging")
code=$(sed -n "s/^package: .*versionCode='\\([0-9]*\\)'.*/\\1/p" <<<"$badging")
min=$(sed -n "s/^\\(minSdkVersion\\|sdkVersion\\):'\\([0-9]*\\)'.*/\\2/p" <<<"$badging")
signers=$("$BT/apksigner" verify --print-certs adsnooze.apk | tr -d '\r')
cert=$(sed -En 's/^.*Signer.*certificate SHA-256 digest:[[:space:]]*([0-9a-fA-F]{64})[[:space:]]*$/\1/p' <<<"$signers" | tr '[:upper:]' '[:lower:]' | sort -u)
[[ $cert =~ ^[0-9a-f]{64}$ ]] || { echo "Expected one APK signer" >&2; echo "$signers" >&2; exit 1; }
mkdir -p build
out=$(mktemp -d build/manifest.XXXXXX)
trap 'rm -rf "$out"' EXIT
javac --release 8 -Xlint:-options -cp "$JAR" -d "$out" tools/GenerateManifest.java \
    src/tv/adsnooze/app/{UpdateManifest,UpdateIO,ModelFiles,AeffV21Policy}.java
java -cp "$out:$JAR" tv.adsnooze.app.GenerateManifest \
    "${1%/}" "$2" "${3:-$code}" "${4:-}" "$version" "$code" "$min" "$cert" \
    "${KEYSTORE:-adsnooze.keystore}" "${KEY_ALIAS:-adsnooze}"
