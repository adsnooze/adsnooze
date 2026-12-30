# Contributing to AdSnooze

For a bug report, include the Android API level, CPU architecture, audio
output mode, steps to reproduce and the expected and actual behavior.
Review the support code before sharing it. Keep logs, app lists, recordings,
remote links, signing files and personal identifiers out of public issues.
Report sensitive security concerns privately to the maintainers.

## App changes

- Keep one Android TV build. Use settings for output and device differences.
- Preserve the playback consent flow, immediate manual override, sleep cleanup
  and volume restoration. Avoid blocking the audio reader or the UI thread.
- Keep model development and personal data outside this repository. For a
  dependency or model change, document provenance, permission to redistribute,
  version, checksums and changes to the tensor contract. Update the notices.
- Explain the reason for a change and how you tested it. Keep unrelated
  formatting changes out of the same commit.

## Verify a change

Follow the [build instructions](README.md#build-from-source). With the selected
SDK Build Tools directory on `PATH`, check the resulting APK from the repo root.

```bash
set -euo pipefail
git diff --check
git diff --cached --check
apksigner verify --print-certs adsnooze.apk
zipalign -c -P 16 4 adsnooze.apk
for f in LICENSE THIRD_PARTY_NOTICES.txt; do
    unzip -p adsnooze.apk "assets/$f" | cmp - "$f"
done
unzip -p adsnooze.apk assets/models/detector.properties > build/packed.properties
grep -q '^models=' build/packed.properties
if grep -Eq '^[[:space:]]*[#!]' build/packed.properties; then exit 1; fi
```

Before pushing app changes to `main`, test on an authorized TV. Check consent,
manual dim and restore, automatic detection, an override, sleep and wake,
and the remote's off state. Test the remote only on a trusted network.
Report which checks ran and any skips. Never uninstall to resolve a signing
mismatch without explicit consent and verified backups.

## Maintainer releases

Manual **Build APK** runs produce locally signed test APKs. Each fresh runner
generates a different key. These builds cannot update an official install.

Keep `KEYSTORE_B64` and `KEYSTORE_PASS` only in the protected GitHub
`release` environment. Restrict deployments to approved version tags, protect
tag creation and review the tagged workflow before approving signing.
The protected build runs the tagged build and manifest scripts with the
signing key. The publish job receives only the verified artifact. See the
[release and VPS guide](docs/UPDATE_MANIFEST.md) for the coordinator handoff.

From clean, up-to-date `main`, run `tools/release.sh x.y.z "Summary of changes"`
with a real version and plain-English release notes. This bumps the manifest,
commits it and pushes the branch and annotated tag together. Check the workflow,
the published notes and the signing certificate against the expected release
fingerprint before distributing the APK.
