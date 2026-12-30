#!/usr/bin/env bash
# tools/publish-vps-release.sh vX.Y.Z [dest_dir]
# Set OTA_ASSET_DIR for a downloaded CI artifact. See docs/UPDATE_MANIFEST.md.
set -euo pipefail
tag=${1:?Expected vX.Y.Z [dest_dir]}
live=/var/www/adsnooze-releases
dest=${2:-$live}
[[ $# -le 2 && $tag =~ ^v[0-9]+\.[0-9]+\.[0-9]+(-[A-Za-z0-9.-]+)?$ ]] || {
    echo "Invalid release tag or arguments" >&2; exit 1;
}
if [[ $(realpath -ms -- "$dest") == "$live" || $(realpath -m -- "$dest") == "$live" ]]; then
    : "${RELEASE_CERT_SHA256:?Set the independently reviewed release certificate SHA-256}"
fi
if [[ -n ${SDK:-} ]]; then
    export PATH="$SDK:$PATH"
elif [[ -n ${ANDROID_HOME:-} ]]; then
    BT=$(printf '%s\n' "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
    export PATH="$BT:$PATH"
fi
work=$(mktemp -d)
stage=
cleanup() {
    rm -rf -- "$work"
    if [[ -n $stage ]]; then rm -rf -- "$stage"; fi
}
trap cleanup EXIT
files=(adsnooze.apk detector.properties aeff_v21_i8.aeff)
if [[ -n ${OTA_ASSET_DIR:-} ]]; then
    for f in "${files[@]}" latest.json; do cp -- "$OTA_ASSET_DIR/$f" "$work/"; done
else
    gh release download "$tag" --repo "${REPO:-adsnooze/adsnooze}" --dir "$work" \
        --pattern adsnooze.apk --pattern detector.properties --pattern aeff_v21_i8.aeff --pattern latest.json
fi
python3 "$(dirname "$0")/verify-release.py" "$work" "$tag"

# Only verified bytes may enter the web root. Serialize competing publishers on this filesystem.
mkdir -p -- "$dest"
exec 9<"$dest"
flock -x 9
stage=$(mktemp -d -- "$dest/.publish.XXXXXXXX")
mirror=adsnooze-${tag#v}.apk
if [[ -e $dest/$tag || -L $dest/$tag ]]; then
    [[ -d $dest/$tag && ! -L $dest/$tag ]]
    for f in "${files[@]}"; do
        if [[ ! -f $dest/$tag/$f || -L $dest/$tag/$f ]] || ! cmp -- "$work/$f" "$dest/$tag/$f"; then
            echo "Refusing to replace immutable $tag/$f" >&2; exit 1;
        fi
    done
else
    install -d -m 755 -- "$stage/assets"
    for f in "${files[@]}"; do install -m 644 -- "$work/$f" "$stage/assets/$f"; done
    mv -T -- "$stage/assets" "$dest/$tag"
fi
install -m 644 -- "$work/adsnooze.apk" "$stage/$mirror"
mv -fT -- "$stage/$mirror" "$dest/$mirror"
install -m 644 -- "$work/adsnooze.apk" "$stage/latest.apk"
mv -fT -- "$stage/latest.apk" "$dest/latest.apk"
install -m 644 -- "$work/latest.json" "$stage/latest.json"
mv -fT -- "$stage/latest.json" "$dest/latest.json.tmp"
mv -fT -- "$dest/latest.json.tmp" "$dest/latest.json"
echo "Published $tag to $dest"
