# FlacSync

Synchronised FLAC playback on two Android phones over the same Wi-Fi network —
no server, no internet, no third device.

Either phone picks a FLAC file; it is transferred to the other phone
(bit-perfect, SHA-256 verified), then playback starts on **both devices at the
same instant** and stays locked together, with per-device compensation for
Bluetooth earbud latency.

## Getting the app

Every push builds the APK on GitHub Actions:

1. Open the repo's **Actions** tab → newest **Build & Test** run.
2. Download the **flacsync-apk** artifact and unzip it.
3. Install `app-release.apk` on **both** phones (enable "install from unknown
   sources" if prompted). Requires Android 10 or newer.

## Using it

1. Connect both phones to the **same Wi-Fi network**.
2. Open FlacSync on both. They find each other automatically (mDNS) — the
   header switches to *"Connected to \<device\>"* and clock sync starts.
3. On either phone tap **Choose a FLAC file** and pick a track. It is copied
   to the other phone; a progress bar shows the transfer.
4. When both phones say *ready*, press **Play on both devices** on either
   phone. Playback starts in sync (scheduled ~1.5 s ahead on a shared clock).
5. Pause / seek from either phone; the other follows.

### Dialling in Bluetooth latency

Bluetooth adds delay that Android cannot measure (Redmi Buds 5 Pro ≈ 200 ms;
wired IEMs ≈ 0 ms). FlacSync starts Bluetooth outputs at 200 ms compensation
and wired at 0 ms.

While music plays on both devices, use the **latency slider** on the phone
that sounds *late* or *early*:

- That phone sounds **late** → lower its slider.
- That phone sounds **early** → raise its slider.

The value is saved **per output device**, so your buds and your IEMs each keep
their own setting forever.

## How the sync works

- **Discovery**: NSD/mDNS (`_flacsync._tcp`) on the local network; the two
  apps establish one TCP connection. The accepting side becomes the
  *clock master*.
- **Clock sync**: NTP-style ping/pong every second over the same connection.
  Offset = median of the lowest-RTT samples in a sliding window, which makes
  the estimate immune to Wi-Fi congestion spikes (typically < 1 ms error on a
  home LAN).
- **Transfer**: the file is streamed in 64 KiB chunks and SHA-256 verified
  before it can be played.
- **Start**: a `Play` command carries *(track, position, master-clock start
  time)*. Each device converts that instant to its own monotonic clock,
  subtracts its own audio-output latency, and starts ExoPlayer exactly then.
- **Drift control**: every 500 ms each device compares actual player position
  with where the master clock says it should be. Small drift (≤ 30 ms) is
  ignored; moderate drift is absorbed inaudibly by playing at ±2 % speed;
  large drift (> 250 ms, e.g. after an audio underrun) triggers a hard reseek.

## Project layout

| Module | What it is |
| ------ | ---------- |
| `core/` | Pure-JVM sync engine: wire protocol, NTP-style clock sync, start-time/drift math, chunked verified file transfer, session management. Fully unit-tested (`./gradlew :core:test`), including end-to-end tests over real TCP with skewed clocks. |
| `app/`  | Thin Android layer: NSD discovery, foreground service, Media3/ExoPlayer playback, UI. Needs the Android SDK (`ANDROID_HOME`) to build; CI builds and packages it. |

## Building locally

```
./gradlew :core:test           # sync-engine tests, no Android SDK needed
./gradlew :app:assembleRelease # full APK, needs Android SDK + Java 17+
```
