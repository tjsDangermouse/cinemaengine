# CinemaEngine

A dedicated home-cinema media player for Amazon Fire TV (Fire OS 8 / Android 11, armeabi-v7a), with its own playback engine. The goal is reliable Direct Play with the original audio bitstream sent to the AV receiver.

**Current stage: Phase 1, an audio passthrough validation app.** All media comes from the network. The app finds your Plex Media Server's DLNA server (or any UPnP media server), browses its library, and streams the original file of the film you pick. It lists the audio tracks and sends the selected one to the HDMI output using one of several output strategies. It shows exactly what Android accepted and lets you record what the Denon actually displays. Local and USB storage aren't supported: the films are far larger than the Fire Stick's storage. No video yet, and no native Plex API yet.

> Nothing in this app proves bitstream output on its own. AudioTrack accepting compressed data is not the same as the receiver receiving it. The only confirmation is the Denon's input signal display, which you record in the app.

## Repository layout

| Path | What |
|---|---|
| `app/src/main/cpp/` | Native engine (C++17, JNI): FFmpeg demux, audio probe, raw / IEC 61937 / PCM packetisers |
| `app/src/main/java/dev/cinemaengine/engine/` | Engine modules in Kotlin: `source`, `demux`, `audio`, `video`, `clock`, `player` (Player control: seeking, buffering, sync monitoring), `diagnostics`, `nativebridge` |
| `app/src/main/java/dev/cinemaengine/provider/` | Media providers, separate from the engine: `MediaProvider` interface, original-resource selection, delivery check, and `dlna/` (SSDP, device description, ContentDirectory, DIDL-Lite) |
| `app/src/main/java/dev/cinemaengine/validation/` | Saved Denon readings (shown next to Mode D) and encrypted recent URLs |
| `app/src/main/java/dev/cinemaengine/ui/` | Jetpack Compose for TV screens |
| `native/ffmpeg/build_ffmpeg.sh` | Reproducible FFmpeg build (pinned 7.1.1, SHA-256 verified, LGPL only) |
| `tools/` | Synthetic test-media generator, lip-sync test film (`make_sync_test.sh`), mock DLNA server, and output-dump comparison against host FFmpeg |
| `docs/` | Architecture, audio research, hardware test procedure, limitations |
| `LICENSES/` | Third-party licence notes |

## Build

### Prerequisites

- JDK 17
- Android SDK with platform 35, build-tools 35.0.0, **NDK 27.2.12479018**, **CMake 3.31.6** (`sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;27.2.12479018" "cmake;3.31.6" "platform-tools"`)
- `ANDROID_HOME` set, or `sdk.dir` in `local.properties`
- macOS or Linux host (the FFmpeg script uses `bash`, `make`, `curl` and `shasum`)

If you're behind a TLS-inspecting proxy, Java tools (`sdkmanager`, Gradle) need the proxy's root CA in a Java truststore. Pass it via `SDKMANAGER_OPTS` and `systemProp.javax.net.ssl.trustStore` in `~/.gradle/gradle.properties`.

### 1. Build FFmpeg (once)

```bash
ANDROID_HOME=/path/to/android-sdk ./native/ffmpeg/build_ffmpeg.sh            # armeabi-v7a (Fire TV)
```

This downloads the official FFmpeg 7.1.1 release, verifies its SHA-256, cross-compiles shared libraries for armeabi-v7a (API 30, NEON), and refuses to finish if the configuration isn't LGPL-only. Output goes to `native/ffmpeg/out/armeabi-v7a/` (git-ignored). `BUILD_INFO.txt` records the exact configure line.

For smoke tests on a 64-bit-only Android emulator, also build `arm64-v8a` (`build_ffmpeg.sh arm64-v8a`) and add `-PcinemaEngineAbis=arm64-v8a` to the Gradle command. That build is never the one to install on the Fire TV.

### 2. Build the APK

```bash
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk  (package dev.cinemaengine.debug)
./gradlew testDebugUnitTest    # JVM unit tests: output planning, verdicts, redaction, SSDP, DIDL-Lite, resource selection, delivery check
```

For a release build, provide a signing key outside the repo (in `~/.gradle/gradle.properties` or as environment variables):

```properties
CINEMAENGINE_KEYSTORE=/path/to/cinemaengine.jks
CINEMAENGINE_KEYSTORE_PASSWORD=...
CINEMAENGINE_KEY_ALIAS=...
CINEMAENGINE_KEY_PASSWORD=...
```

then `./gradlew assembleRelease`. Without these settings, the release build is signed with the debug key so it can still be sideloaded.

## Install on the Fire TV Stick (ADB over the network)

1. On the Fire Stick, go to **Settings > My Fire TV > About**, select the device name 7 times to enable Developer Options.
2. **Settings > My Fire TV > Developer Options**: turn on **ADB debugging** (and **Apps from Unknown Sources** if shown).
3. Find the IP address: **Settings > My Fire TV > About > Network**.
4. From the computer (same LAN):

```bash
adb connect 192.168.1.50:5555          # accept the "Allow USB debugging?" prompt on the TV
adb devices                            # should list 192.168.1.50:5555  device
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n dev.cinemaengine.debug/dev.cinemaengine.MainActivity
```

To update, rebuild and run the same `adb install -r` command. Settings and saved results are kept.

### Prepare the Plex server

Nothing to change for the native Plex client: on the Home screen choose **Sign in to Plex**, enter the code shown at **plex.tv/link** on a phone or computer, then pick your server. The token is kept in Android Keystore-encrypted storage and sent only as a header to plex.tv and your servers; revoke it any time in your Plex account under Authorized Devices. Only original part files are streamed, never a transcode (posters and backdrops are the one exception: Plex shrinks them to card size).

For the DLNA fallback, in Plex Media Server: **Settings > DLNA > Enable the DLNA server**. Plex's DLNA server listens on port 32469. The Fire Stick and the server must be on the same network. SSDP discovery uses multicast, which some routers or mesh systems filter (IGMP snooping). If discovery finds nothing, add the server by IP address in the app.

### Direct URL (diagnostic)

**Direct URL** on the home screen streams a single HTTP(S) URL without DLNA. Use it to tell discovery or browsing problems apart from streaming or audio problems. You can send a URL from the computer instead of typing on the remote:

```bash
adb shell am start -n dev.cinemaengine.debug/dev.cinemaengine.MainActivity \
  --es url 'http://192.168.1.10:32469/<resource path from the diagnostic log>'
```

A DLNA resource URL needs no token. If you ever use a Plex API URL with `X-Plex-Token`, the app stores it with Android Keystore-backed encryption and redacts the token from every screen, log and export. Never commit a token to this repository.

### Scripted tests from the computer

The launch intent can also pick the track and output method, then start playback, or dump the output to a file instead of playing it:

```bash
A="adb shell am start -n dev.cinemaengine.debug/dev.cinemaengine.MainActivity"
$A --es url 'http://<server>/<file>' --ei stream 1 --es mode B --ez autostart true   # play stream 1 via IEC 61937
$A --es url 'http://<server>/<file>' --es mode A --ez dump true                      # write Mode A output to dumps/
```

`--es mode` takes `A`, `B`, `C` or `D`. Without `--ei stream`, the default audio track is used. Dumps can be checked against host FFmpeg with `tools/compare_dumps.py` (see the script's header).

### Collect diagnostics

```bash
adb pull /sdcard/Download/CinemaEngine ./cinemaengine-diagnostics
adb logcat -s CinemaEngine CinemaEngine/native CinemaEngine/ffmpeg AudioTrack AudioFlinger
```

`logs/` holds one JSON-lines file per app session. `exports/` holds the validation results, capability reports and engine build information, written when you press **Export diagnostics**. `dumps/` holds output dumps. The folder is in shared storage because `adb` can't read `/sdcard/Android/data` on Android 11. Tokens are redacted before anything is written.

## Using the app

1. Before testing, set **Settings > Display & Sounds > Audio > Surround Sound = Best Available** on the Fire TV.
2. Open **Audio capabilities** to see what Fire OS advertises for HDMI: encodings, `isDirectPlaybackSupported`, and minimum buffer sizes.
3. Choose the media server (found automatically, or **Add server by address**). Browse to a film and select it. The app picks the original file, rejects transcoded versions, then shows the audio tracks and a **Source delivery** check.
4. Pick an audio track.
5. On the dashboard, choose an output method:
   - **A**: AudioTrack with the codec's own encoding (`ENCODING_AC3`, `E_AC3`, `E_AC3_JOC`, `DOLBY_TRUEHD`, `DTS`, `DTS_HD`).
   - **B**: `ENCODING_IEC61937` bursts built by FFmpeg's spdif muxer.
   - **C**: FFmpeg decode to PCM. A reference only; never used automatically for Dolby or DTS.
   - **D**: the newest method you've confirmed as a pass for this codec. Fails with an explanation if there isn't one.
6. Press **Start**, read the Denon's input signal information, select what it shows, then **Save result**.

See [docs/HARDWARE_TEST_PROCEDURE.md](docs/HARDWARE_TEST_PROCEDURE.md) for the hardware validation checklist.

### Developing without the hardware

`tools/mock_plex_server.py` imitates a Plex Media Server (libraries, a show, collections, search, versions, timeline, stream choice, GDM discovery) from a folder of MKVs, with two traps: a part that is a transcode URL (must be refused, never requested) and a part whose size differs (must be flagged SUSPECT). Any request containing `transcode` is logged as an ERROR, except Plex's image shrinker for artwork (`/photo/:/transcode`, needs `ffmpeg`), which is logged as `IMAGE SHRINK`. Run `tools/mock_plex_server.py <dir> --bind 0.0.0.0 --gdm` and it appears on the Fire TV's Home screen as **Mock PMS**; add `--token T` to test the 401 handling.

`tools/mock_dlna_server.py` is a small DLNA server that serves files from a folder. It includes deliberately awkward items (transcoded-only, unflagged, mislabelled, converted-at-HTTP-level) and 100 fillers for pagination. On an Android emulator, add it by address as `10.0.2.2`. See the script header.

## Documentation

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): engine modules, interfaces, data flow
- [docs/AUDIO_PASSTHROUGH_RESEARCH.md](docs/AUDIO_PASSTHROUGH_RESEARCH.md): Android 11 audio APIs, how ExoPlayer, Kodi and FFmpeg do passthrough, and what each mode tests
- [docs/HARDWARE_TEST_PROCEDURE.md](docs/HARDWARE_TEST_PROCEDURE.md): step-by-step validation on the Fire Stick and Denon
- [docs/KNOWN_LIMITATIONS.md](docs/KNOWN_LIMITATIONS.md): limitations and open technical questions
- [LICENSES/THIRD_PARTY.md](LICENSES/THIRD_PARTY.md): FFmpeg (LGPL) and other components

## Roadmap

| Phase | Scope | Status |
|---|---|---|
| 1 | Audio passthrough validation app | **Done**: validated on the Fire TV + Denon (docs/KNOWN_LIMITATIONS.md) |
| 2 | FFmpeg demux + MediaCodec video (H.264, HEVC, HDR10, Dolby Vision 5/7/8.1), frame-rate matching | **Done**: Dolby Vision P8 and converted P7 FEL confirmed on the LG |
| 3 | A/V sync, accurate seeking, pause, chapters, audio track switching, buffer recovery, audio delay, failure timeouts | **Built and verified on the Fire TV with test films**; lip-sync on the LG/Denon and a full-length film to be checked |
| 4 | Native Plex API: PIN sign-in, GDM/account/manual servers, libraries, collections, search, continue watching, recently added, versions, audio/subtitle choice, resume and watched sync; original part files only | **Built**; tested on the Fire TV against `tools/mock_plex_server.py`. Sign-in and a real film on your server to be confirmed. Subtitles are chosen but not drawn yet |
| 5 | Home-cinema interface | Not started |
