#!/bin/bash
# Usage: tools/release.sh <x.y.z> "<release notes>"
set -euo pipefail
cd "$(dirname "$0")/.."
VER=${1:?version x.y.z}
NOTES=${2:?release notes}
[[ $VER =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[A-Za-z0-9.-]+)?$ ]] || { echo "Invalid version" >&2; exit 1; }
[[ $NOTES =~ [^[:space:]] && $NOTES != "AdSnooze $VER" ]] || { echo "Describe the changes" >&2; exit 1; }
[[ $(git branch --show-current) == main && -z $(git status --porcelain) ]] || {
    echo "Run from a clean main branch" >&2
    exit 1
}
git pull -q --ff-only origin main
[[ $(git rev-parse HEAD) == "$(git rev-parse FETCH_HEAD)" ]] || {
    echo "Publish and verify local changes before releasing" >&2
    exit 1
}
if git rev-parse -q --verify "refs/tags/v$VER" >/dev/null; then
    echo "Tag v$VER already exists" >&2
    exit 1
fi
CODE=$(( $(grep -o 'versionCode="[0-9]*"' AndroidManifest.xml | grep -o '[0-9]*') + 1 ))
sed -i "s/versionCode=\"[0-9]*\"/versionCode=\"$CODE\"/; s/versionName=\"[^\"]*\"/versionName=\"$VER\"/" AndroidManifest.xml
git commit -qm "Version $VER" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>" -- AndroidManifest.xml
git tag -a "v$VER" -m "$NOTES"
git push --atomic origin main "refs/tags/v$VER"
echo "Tagged v$VER (versionCode $CODE). Check Build APK and the published release notes."
