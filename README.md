# OpenCode for Android

The OpenCode app for Android, in Kotlin with Jetpack Compose and Material 3
Expressive. The iOS app is the spec: same features, flows, copy and server contract, with
Android-native visuals. Contributor and agent rules are in [AGENTS.md](AGENTS.md); parity with
iOS is tracked file by file in [docs/parity](docs/parity/README.md).

## About this fork

This is a fork of [anomalyco/opencode-android](https://github.com/anomalyco/opencode-android)
that adds **Run on This Phone**: the OpenCode server running on the phone itself (Debian under
PRoot, no computer, root or Termux needed), a **Terminal** in each session's folder (the
session's ⋮ menu; it uses the server's `/api/pty`, so it works with any server), and the phone
server's files in Android's Files app. Upstream's `dev` is merged in regularly.

The terminal is Termux's `terminal-emulator` and `terminal-view` (GPLv3, with Apache 2.0 parts),
vendored in `feature/session/src/main/java/com/termux`; their licences ship in the APK.

Report problems with this fork in its
[issues](https://github.com/henryz78/opencode-android/issues), not upstream's.

## Try it on Android

Download the APK from the
[latest release](https://github.com/henryz78/opencode-android/releases/latest) on your phone
and open it. It runs on Android 13 or newer; Run on This Phone needs a 64-bit ARM phone.

1. Android asks to allow installing apps from your browser: tap **Settings**, turn on
   **Allow from this source**, then go back and tap **Install**.
2. Open **OpenCode** and either tap **Run on This Phone** (also under Servers in Settings), or pair
   with your computer: run `opencode pair --remote` there or type `/pair` in OpenCode, then scan the code.
   **Enter a Server Manually** works too.

Releases are signed with the same key, so a new one installs over the last. Its package name
(`ai.opencode.mobilecode.sideload`) differs from the official app's, so both can be installed.
The version (Settings, at the bottom) ends with the commit it was built from.

Every push to `dev` also builds a debug APK as the
[`dev-latest` pre-release](https://github.com/henryz78/opencode-android/releases/tag/dev-latest).
Each CI build is signed with a different debug key: uninstall the previous one before updating.

To install from a computer instead: `adb install -r <file>.apk`.

Every push to `dev` also publishes a debug build as the rolling
[`dev-latest` pre-release](https://github.com/anomalyco/opencode-android/releases/tag/dev-latest).
It installs beside the release app, and its version (Settings, at the bottom) ends with the
commit it was built from (for example `0.1.0-6be3053`). Each one is signed with a new debug key,
so uninstall the previous debug build before installing the next.

## Build

```sh
scripts/check.sh                 # assemble, lint and unit tests for every module (what CI runs)
./gradlew :app:assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleSideload  # release-optimized; signed with OC_SIDELOAD_KEYSTORE if set:
                                 # app/build/outputs/apk/sideload/app-sideload.apk
```

Needs JDK 17 and the Android SDK with platform 37.

## License

OpenCode Android is licensed under the [MIT License](LICENSE).
