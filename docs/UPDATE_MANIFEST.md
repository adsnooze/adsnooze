# AdSnooze releases and model updates

The service checks for updates at most once per 24 hours while connected,
awake and undimmed. It checks eligibility 30 seconds after connection and
every 30 minutes thereafter. A manual **Updates → Check now** bypasses the
daily interval. The timestamp includes failed attempts. Detection remains
usable offline.

Set `update_url` in `adsnooze.properties` to a single HTTPS URL for
`latest.json`. The default is
`https://releases.adsnooze.tv/latest.json`.
Use `off` or `none` to disable checks and installs. The server sees normal
HTTPS requests for release assets. The updater sends no settings or telemetry.
Use a trusted host and keep private URLs out of support reports.

## Release and VPS handoff

`adnet_models/detector.properties` defines the bundled `model_version`.
Increase it for every change to the detector or its settings. Keep the file
free of private comments. CI compares both published files byte for byte
with the assets inside the final APK. Code 45 was the first
`tv.adsnooze.app` build with the compatible Apex-Eff v2.1 runtime. Raise
the compatibility floor in the workflow when changing the runtime contract.

1. After authorized TV testing and approval, run
   `tools/release.sh 2.0.0 "Describe the changes in plain English"` from clean,
   current `main`. This increments the version code, sets the full version
   name, commits and pushes the branch and annotated tag together.
2. Review the tagged source and workflow before approving the protected
   GitHub `release` environment. Keep `KEYSTORE_B64` and `KEYSTORE_PASS` there.
   The build signs the APK and manifest, removes the key, verifies the four
   files together and uploads them as one artifact. Tag pushes also publish
   those files to GitHub. The tag message supplies the notes, with the commit
   subject as fallback. Manual runs use a disposable key and stop at the artifact.
3. Check the release body, version, assets and APK certificate against the
   expected production identity. The coordinator publishes the reviewed tag on
   the VPS. Set `RELEASE_CERT_SHA256` from the independently trusted certificate
   fingerprint. A matching APK and manifest alone cannot establish ownership.
   The production destination requires the pin.

```bash
gh release view v2.0.0 --repo adsnooze/adsnooze --json body,assets
export RELEASE_CERT_SHA256='<reviewed SHA-256 fingerprint>'
tools/publish-vps-release.sh v2.0.0
```

The helper needs Linux, Bash, GNU coreutils, flock, Python 3, OpenSSL, gh and
SDK Build Tools 35+ (`aapt2` and `apksigner` on PATH, `SDK` or `ANDROID_HOME`).
It downloads from `adsnooze/adsnooze` (override with `REPO`). To verify a
previously downloaded flat CI artifact in a separate directory, run
`OTA_ASSET_DIR=dist tools/publish-vps-release.sh v2.0.0 ./staging`.
No private key is used. The helper verifies the APK and extracts its public
certificate, verifies the manifest signature and checks sizes, SHA-256,
package, versions and asset URLs before entering the destination.

The default root is `/var/www/adsnooze-releases`. The three assets live
under `v2.0.0/` and the APK is mirrored as `adsnooze-2.0.0.apk`. Existing
tag directories must contain identical files. The helper locks the directory
and atomically renames `latest.json.tmp` to `latest.json` last. Verify the
served manifest and all three HTTPS assets against the reviewed release.
Publishing to GitHub alone leaves the TV feed unchanged.

After publication, run this check on the VPS to compare the public bytes with
the verified local copies. Serve `latest.json` with cache revalidation.

```bash
set -euo pipefail
for f in latest.json v2.0.0/{adsnooze.apk,detector.properties,aeff_v21_i8.aeff} adsnooze-2.0.0.apk; do
    curl -fsS "https://releases.adsnooze.tv/$f" | cmp - "/var/www/adsnooze-releases/$f"
done
```

## Generate a manifest locally

Use the same SDK and JDK as `build.sh`. The helper accepts the HTTPS asset
directory, exact model version, oldest compatible app code (defaults to the
APK code) and optional notes. The signing defaults are `adsnooze.keystore`
and alias `adsnooze`. Supply `KS_PASS` securely or use the local password file.
Override the path and alias with `KEYSTORE` and `KEY_ALIAS`. The signing
certificate must match the verified APK's sole signer.

```bash
model=$(sed -n 's/^model_version=//p' adnet_models/detector.properties)
tools/gen-manifest.sh https://releases.adsnooze.tv/v2.0.0 "$model" 45 \
    "Improved detection during breaks." > latest.json.tmp && mv latest.json.tmp latest.json
```

## Wire format

UTF-8 JSON up to 64 KiB. This illustration abbreviates hashes and the
signature. Use the generator for real releases.

```json
{
  "apk": {
    "version_name": "2.0.0",
    "version_code": 51,
    "min_sdk": 29,
    "url": "https://releases.adsnooze.tv/v2.0.0/adsnooze.apk",
    "sha256": "...",
    "size_bytes": 3032273,
    "release_notes": "Improved detection during breaks."
  },
  "models": {
    "version": "2.1.0",
    "min_app_version_code": 45,
    "files": {
      "detector.properties": {"url":"https://releases.adsnooze.tv/v2.0.0/detector.properties","sha256":"...","size_bytes":227},
      "aeff_v21_i8.aeff": {"url":"https://releases.adsnooze.tv/v2.0.0/aeff_v21_i8.aeff","sha256":"...","size_bytes":2644880}
    }
  },
  "signature": "..."
}
```

- The top-level signature is required for both update paths. The public key
  comes from the installed package's single current X.509 signing certificate.
  A local test key and a production key establish different update channels.
- Version codes, SDK levels and sizes are positive JSON integers. A model
  version is a string of one to four dot-separated integers of up to nine
  digits each. Components compare numerically with missing parts treated as
  zero. The bundled version comes from the packaged properties. An OTA set
  must be newer than both the bundle and the current usable generation.
  An APK upgrade with an equal or newer bundle supersedes the OTA set.
- `version_name` begins with an ASCII letter or digit and allows letters,
  digits, dots, underscores, plus signs and hyphens up to 64 characters.
  `release_notes` may be empty and has a limit of 8192 UTF-16 code units.
- Asset URLs are absolute HTTPS URLs of up to 4096 characters without user
  info or fragments. TLS uses the platform trust store and hostname checks.
  Each redirect must also use HTTPS. The client follows at most five redirects,
  with 8-second connect and 15-second read timeouts and a five-minute work budget.
- SHA-256 is 64 hexadecimal digits. Exact byte counts are mandatory even for
  chunked responses. Limits are 64 MiB per APK, 32 MiB per model and 64 KiB
  for properties.

### Reproducing the signature

Sign the following values in order, each followed by one LF, including the
last. Encode the resulting text as UTF-8. Use decimal integers and preserve
string values after JSON decoding. All Base64 uses the standard padded alphabet
without line wrapping. JSON whitespace and object member order are immaterial.

1. Literal `AdSnooze release v1`.
2. APK version name, version code, minimum SDK, URL, SHA-256 and byte length.
3. Base64 of the UTF-8 release notes.
4. Model version and minimum app version code.
5. For `detector.properties` and then `aeff_v21_i8.aeff`, append filename,
   URL, SHA-256 and byte length.

Set `signature` to Base64 of the JCA `SHA256withRSA` signature. The client
authenticates these fields before using asset URLs. This format has one
trust key and no expiry or key rotation protocol. A host can withhold releases
or replay older signed metadata. The client checks versions against what is
installed and cannot detect a withheld newer release.

## Activation and recovery

The worker checks for dimming and sleep between reads and before activation.
It writes both verified model files in private `files/models_staging_<version>_<time>`.
It strips lines starting with `#` or `!` after optional whitespace, requires
`models=aeff_v21_i8.aeff`, `engine=apex-eff-v2.1`, `policy_kind=1` and a
matching `model_version`, checks the policy and rejects external libraries.
The worker saves a checksum for detecting subsequent disk corruption.
A real `CommercialDetector` must load the candidate and run a non-silent tick before
one atomic settings write switches `active_models_dir` and
`installed_models_version` and saves the previous pair. A failed probe leaves
the current detector and selection intact. The next detector load picks up
the new set. The first install check in a fresh process probes downloaded
models again, tries the previous directory on load failure and falls back to
the bundled assets if both fail. Stale stages are pruned during updates.
The event log and Diagnostics show results. Test model quality separately before publishing.

Only an explicit **Install** action starts the APK flow. If Android requires
approval for this source, grant it for AdSnooze and select **Install** again.
The app checks the signed hash, length, package name, version name and code,
minimum SDK and exact SHA-256 fingerprint of the current signer. The code
must exceed the installed code. The private cache file is removed after the
attempt. Bytes are hashed again while writing the installer session, which
is synced before commit. A private broadcast receiver launches the native
confirmation prompt. No file sharing, uninstall or automatic APK installation
is involved.

## Remote controls

Relay actions `check_update` and `install_update` take no arguments. On LAN,
POST to `/api/check-update` or `/api/install-update` with the paired
`X-AdSnooze-Token` header. Underscore spellings also work. Install requires a
current offer from the configured source. Success means queued. Poll status
for `update_available`, `update_version`, `models_version`, `update_progress`
(percent), `update_status` and `update_state`. The states are `idle`, `checking`,
`available`, `downloading`, `verifying`, `ready_to_install` and `error`.
Treat the paired remote and relay operator as trusted to initiate these actions.

## Host verification

Run after `build.sh`. The JVM needs Android's own libcore JSON implementation
ahead of the SDK stub jar. On Ubuntu use `libandroid-json-java` or set
`ANDROID_JSON_JAR` to the equivalent AOSP jar. It is only used by host tests.
The tests create a disposable TLS key and an HTTPS server on loopback.

```bash
cp="${ANDROID_JSON_JAR:-/usr/share/java/com.android.json.jar}:build/obj:$SDK/android.jar"
javac --release 8 -cp "$cp" -d build/tests tests/{UpdaterTest,PlatformTest}.java
java -cp "build/tests:$cp" tv.adsnooze.app.PlatformTest
java -cp "build/tests:$cp" tv.adsnooze.app.UpdaterTest
```

For a release round trip, append the generated manifest path and the DER
signing certificate path as two arguments to `UpdaterTest`. It verifies the
signature, lengths and hashes against the three assets in this checkout.

On ARM64 ART, compile both tests with the app classes using d8 and run
`dalvikvm64` in a disposable shell directory. Supply
`-Dupdater.testStore=loopback.p12` for a disposable TLS fixture (alias
`test`, password `loopback`, RSA, SAN IP `127.0.0.1`, generated with
`keytool -J-Dkeystore.pkcs12.legacy`). With both model files in
`adnet_models/`, add `-Dupdater.native=true` and set `-Djava.library.path`
to the ARM64 library directory to exercise native activation and rejection.
Keep the test keystore separate from the app signing keystore.

The Android 13 shell VM can fail during Conscrypt handshake logging because
the standalone process lacks the framework stats service. For this test
process only, omit the optional stats module from its boot class path.
Run from the staged directory containing the dex jar, release assets,
test certificate and native libraries.

```sh
boot=$(echo "$BOOTCLASSPATH" | sed 's@:/apex/com.android.os.statsd/javalib/framework-statsd.jar@@')
dalvikvm64 -Xbootclasspath:"$boot" -Dupdater.testStore=loopback.p12 \
    -Djava.library.path="$PWD/native/lib/arm64-v8a" -Dupdater.native=true \
    -cp runner.jar tv.adsnooze.app.UpdaterTest latest.json test.der
dalvikvm64 -cp runner.jar tv.adsnooze.app.PlatformTest
```
