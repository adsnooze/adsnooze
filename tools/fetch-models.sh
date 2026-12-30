#!/usr/bin/env bash
# Fetch the verified Apex-Eff v2.1 model weights into adnet_models/ for building from source.
# Weights are licensed solely for use with AdSnooze (see LICENSE and THIRD_PARTY_NOTICES.txt).
# Usage: tools/fetch-models.sh [target dir, default: adnet_models]
set -euo pipefail
cd "$(dirname "$0")/.."

DEST=${1:-adnet_models}
MODEL_FILE=aeff_v21_i8.aeff
MODEL_URL=${AEFF_MODEL_URL:-https://releases.adsnooze.tv/models/$MODEL_FILE}
EXPECTED_SHA256=${AEFF_MODEL_SHA256:-f3424d598bad40646c7259cc90aa7a7b60fa78a500f61d4dafb2ab5806d244a3}

mkdir -p "$DEST"
TMP=$(mktemp "$DEST/.$MODEL_FILE.XXXXXX")
trap 'rm -f "$TMP"' EXIT

curl -fsSL "$MODEL_URL" -o "$TMP"
ACTUAL_SHA256=$(sha256sum "$TMP" | awk '{print $1}')
if [[ "$ACTUAL_SHA256" != "$EXPECTED_SHA256" ]]; then
    echo "SHA-256 mismatch for $MODEL_FILE: got $ACTUAL_SHA256, expected $EXPECTED_SHA256" >&2
    exit 1
fi
mv -f "$TMP" "$DEST/$MODEL_FILE"
ls -lh "$DEST/$MODEL_FILE"
