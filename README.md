# DS Touch Screen

Minimal, clean-sheet Android wireless Touch Screen for desktop [Azahar](https://azahar-emu.org/) (3DS) and [melonDS](https://melonds.kuribo64.net/) (NDS/DSi).

## Features

- **Zero external runtime dependencies:** Pure Kotlin and Android platform APIs (`minSdk 29`, `targetSdk 35`) for a tiny APK and fast builds.
- **Low-latency H.264 decoding:** Hardware `MediaCodec` with adaptive playback (`1280×960` max), capability-checked low-latency configuration, and a dedicated output-drain thread that always renders the newest frame.
- **1:1 4:3 touch input:** Single-pointer touch tracking with resting-palm protection, edge-gesture exclusion, tail-only `ACTION_MOVE` coalescing, and single-syscall 9-byte writes (`TCP_NODELAY`).
- **Game library & savestate drawer:** When connected to a host with the JSON control channel (Azahar), browse and boot games directly from the tablet and pause/resume or save/load states via an in-game drawer; degrades cleanly to a pure 4:3 touch surface for video-only hosts (melonDS).
- **mDNS discovery + manual IPv4 fallback:** Discovers `_azahar._tcp.` hosts (`Azahar-<hostname>` and `melonDS-<hostname>`), auto-reconnects with exponential backoff, refreshes DHCP IP changes, and accepts direct `IPv4[:port]` entry.
- **Modern Android 10–15 ergonomics:** Edge-to-edge display cutout and landscape IME insets, sticky immersive mode, and predictive back support.

## Wire Protocol

- **Discovery:** mDNS `_azahar._tcp.`, default port `27500`, instance names `Azahar-<hostname>` / `melonDS-<hostname>`.
- **Desktop → Device:** Repeated big-endian frames:
  `u32 size (1..4_000_000) | u32 flags (1=keyframe, 2=codec_config, 0x100=json_control) | u8 payload[size]`.
- **Device → Desktop:** Fixed 9-byte big-endian touch packets (`u8 action (0=down, 1=move, 2=up) | f32 norm_x | f32 norm_y`), plus length-prefixed JSON control commands (`u8 action=10 | u32 len | u8 json[len]`) when advertised by the host.

## Building & Testing

Requires JDK 17 and Android SDK platform 35 (`ANDROID_HOME` or `local.properties`).

```bash
# Unit tests and formatting check
./gradlew testDebugUnitTest spotlessCheck

# Debug APK
./gradlew assembleDebug

# Release APK (falls back to debug signing when release signing vars are unset)
./gradlew assembleRelease
```

APKs are written to `app/build/outputs/apk/debug/app-debug.apk` and
`app/build/outputs/apk/release/app-release.apk`.

## Release Signing & F-Droid Publishing

Pass release signing credentials via environment variables or Gradle `-P` properties
(the password is read from a sidecar file so secrets never appear in command arguments):

```bash
SIGNING_KEYSTORE=/path/to/apk-signing.p12 \
SIGNING_KEY_ALIAS=my-alias \
SIGNING_PASSWORD_FILE=/path/to/apk-signing.pass \
  ./gradlew assembleRelease
```

To publish to a personal F-Droid repository:

```bash
cp app/build/outputs/apk/release/app-release.apk \
   /path/to/fdroid/repo/cx.linke.dstouchscreen_<versionCode>.apk
cd /path/to/fdroid && fdroid update && fdroid deploy -v
```

## Development Hooks

Install the repository git hooks (license headers, formatting check, private-pattern scan):

```bash
scripts/install-hooks
```

## License

MIT License — see [LICENSE](LICENSE).
