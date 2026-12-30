# AdSnooze

AdSnooze dims the picture and lowers playback volume during commercial breaks on
Android TV. Tap a remote button to dim or restore immediately, or let the
on-device detector do it. Playback continues underneath the overlay.

Runs on Android 10 or later (API 29+) with an ARM64 or ARMv7 userspace.
The APK includes the Apex-Eff v2.1 runtime and model. Detection works offline.

## Get started

1. Sideload the APK from [adsnooze.tv/install](https://adsnooze.tv/install) (or
   `https://releases.adsnooze.tv/latest.apk`). To update with the same signing
   key via ADB, use `adb install -r adsnooze.apk`. A different signing key
   prevents an in-place update. Uninstalling erases app data.
2. Open **AdSnooze** and select **Open Accessibility Settings** to enable its
   accessibility service. It draws the dim overlay, handles an optional spare
   remote button and detects app changes for **Auto-Start Apps**.
3. Select **Allow Audio Capture** when prompted so AdSnooze can analyze TV
   playback audio locally.
4. Select **Enable AdSnooze**, try **Test 5-Second Dim**, and choose your
   sports apps under **Auto-Start Apps** (include **Google Cast / Casting** if
   you cast games from your phone).

Some players block playback capture. If **Compatibility** shows silence,
try stereo PCM output. Fixed-volume outputs (soundbars/receivers) support
temporary audio ducking. Picture-only mode works without volume control.
Detection can make mistakes: tap **Restore Screen** on your phone remote,
press a mapped TV remote button under **Diagnostics & Support → Remote Button**,
or toggle detection off anytime.

## What stays on the TV

**AdSnooze processes playback audio in memory. It never saves or uploads raw
audio.** Android requires audio permission and MediaProjection consent for
[playback capture](https://developer.android.com/media/platform/av-capture).
The app does not sample the microphone or record video. It releases the audio
recorder when detection stops or the screen sleeps.

The app keeps settings, rotating event logs and crash diagnostics locally.
Advanced settings live in `adsnooze.properties` in the app's files directory.
Set `record=1` to log timestamps, decisions and scores to CSV. The optional
`launch_mute_package` setting accepts a package name to quiet an app briefly
when switching to it.

### Phone Remote

With **Phone Remote** on, open AdSnooze on the TV. Scan the QR code or enter
the four letters at **remote.adsnooze.tv** and tap **Connect**. Bookmark the page
that opens. Tap the TV name to rename it, switch TVs or add another TV.

The code lasts ten minutes and refreshes while setup is open. Your bookmark
keeps working after the code expires. If you have a bookmark from before the
four-letter codes, pair again once. **Diagnostics & Support → Unpair phones**
resets the TV's identity and disconnects all paired phones.

Keep QR codes, bookmarks and settings files private. Anyone with a valid
remote link can control the TV and read diagnostics, including app names,
settings, audio levels, crash details and recent logs. If the relay is offline,
scan the local QR on the same Wi-Fi. Use a trusted network and never forward
the local server's port (8765).

For a self-hosted relay, set `relay_host` to a bare hostname in
`adsnooze.properties` and toggle the remote off and on. The TV connects to
`wss://<host>/ws/tv` on port 443 and sends status including the foreground app.
Trust the relay operator. Set `relay_host=off` to use only the local remote.

Run `node relay/server.mjs` behind a local HTTPS reverse proxy. Set
`PUBLIC_ORIGIN` to the public HTTPS origin and have the proxy append the
client IP to `X-Forwarded-For` for the shared limit of eight pairing attempts
per minute per IP. Keep `PAIRINGS_FILE` (default `pairings.json`) on private,
persistent storage. It holds room tokens and hashed TV secrets. Four-letter
codes live only in memory and expire on disconnect or after `PAIR_TTL_MS`
(default 600000). Run `node --test tests/relay.test.mjs` to check pairing.

Tap **Flag false dim** or **Flag missed ad** on the phone to report a detection
mistake. The TV keeps up to 60 seconds of timestamps, dim states, detector
scores and audio levels in memory. A flag includes those numbers, the active
app, TV model, app and detector versions, and the phone's TV label when
provided. It contains no audio. The TV logs the flag ID and kind locally.
Both remotes use the TV's relay connection for review. If the relay is
disconnected, a LAN flag stays local and won't be retried.

## Updates

The service checks `https://releases.adsnooze.tv/latest.json` once a day
while the TV is awake and undimmed, and the phone remote relay can also send a
zero-trust update nudge when a new release is out. The TV verifies the release
signature and installs newer compatible Apex-Eff models automatically.
Open **Updates** on the TV (or the **System** tab on the phone remote) to check
manually, review notes or install a new APK.

Set `update_url=off` in `adsnooze.properties` to disable updates, or point it
to your own HTTPS manifest. See [the release format and hosting guide](docs/UPDATE_MANIFEST.md).

## How detection works

| Stage | Implementation |
| --- | --- |
| Capture | `AudioTap` queues 250 ms blocks of 48 kHz stereo PCM from Android playback capture. |
| Inference | `CommercialDetector` passes 12,000 stereo frames at a time to the bundled `libaeff.so` runtime. |
| Decision | Apex-Eff v2.1 applies its decoder policy every 250 ms. Exact digital silence holds the last decision. |
| Output | `SnoozeService` applies the dim, manages volume or ducking and restores the previous levels. |

### Model weights and updates

The build packages `adnet_models/detector.properties` and the verified
Apex-Eff v2.1 weight file (`aeff_v21_i8.aeff`). If `adnet_models/aeff_v21_i8.aeff`
is not present in a source checkout, `./build.sh` automatically runs
`./tools/fetch-models.sh` to download and SHA-256-verify it from
`https://releases.adsnooze.tv/models/aeff_v21_i8.aeff`.

## Build from source

Use Bash, JDK 17 or 21, Android SDK Platform 34 or newer, Build Tools 35 or
newer, OpenSSL, `curl`, `sha256sum` and `zip`. With `JAVA_HOME` and
`ANDROID_HOME` pointing to those installations, run the following from the
checkout.

```bash
./build.sh
```

The script selects the newest installed SDK tools and platform. For a flat
SDK directory containing `android.jar`, `aapt2`, `d8`, `zipalign` and `apksigner`,
use `SDK=/path/to/sdk JDK=/path/to/jdk ./build.sh`. On Windows, run
`SDK_ROOT=/path/to/android-sdk JDK=/path/to/jdk bash build-win.sh` in Git Bash.
The Windows build uses the JDK's `jar` tool in place of `zip`.

The output is `adsnooze.apk`. The first build creates a local signing key
and random password in `adsnooze.keystore` and `adsnooze.keystore.pass`.
Keep both private for future updates. For an existing local key, supply
`KS_PASS` through the environment. Release signing is separate.

## Contributing and licensing

See [CONTRIBUTING.md](CONTRIBUTING.md) for checks and release procedures.
AdSnooze source code is available under the [MIT License](LICENSE).
Pretrained model weights (`aeff_v21_i8.aeff`) are licensed separately for
personal use with AdSnooze — see [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt),
which also includes the SIL Open Font License 1.1 notice for Onest.
