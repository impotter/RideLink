# RIDE LINK

Group intercom and synchronized music for motorcycle riders. It uses each rider's **existing
Bluetooth helmet intercom** (Maxto, Zacro, generic, any HFP/HSP or LE Audio headset) as mic and
speaker, and links the riders' **Android phones** to each other. Nearby riders connect over
Wi-Fi Direct or local Wi-Fi with no internet. Distant riders connect over WebRTC through an SFU.

```
Helmet A ⇄BT⇄ Phone A ⇄ Wi-Fi / WebRTC ⇄ Phone B ⇄BT⇄ Helmet B   (… C, D)
```

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the full design.

## Rider setup
1. Pair the helmet intercom in **Android Settings → Bluetooth** (keep *Phone calls* and *Media audio* on).
2. Open RIDE LINK → **Helmet test** → *Run test*. Check mic, speaker and routing before the tour.
3. **Settings**: your name, the same **group code** for everyone, mode (Intercom / HiFi PTT).
   * Nearby: everyone joins the same Wi-Fi/hotspot, or set one rider as Wi-Fi Direct **Leader** and
     the others as **Join**.
   * Internet: SFU URL (`wss://…`) and token URL (`https://…/token`) from `server/`.
4. **Start ride**. The ride keeps running with the screen off. **Share files** or **Share phone audio**
   streams music to the group. Voice always ducks the music.

## Project layout
```
app/src/main/java/com/ridelink/
  audio/bluetooth/  HelmetAudioRouter, BluetoothProfileMonitor, AudioFocusController, HelmetModels
  audio/engine/     HelmetMicCapture, WebRtcMicTap, MixerEngine, JitterBuffer, OutputSink
  audio/dsp/        PCM utils, resampler, VAD
  codec/            Opus via platform MediaCodec
  transport/        Packets, RiderLink; lan/ (UDP mesh, Wi-Fi Direct); sfu/ (LiveKit WebRTC)
  music/            MusicHost, MusicReceiver, ClockSync, file and playback-capture sources
  compat/           CompatibilityTester (Bluetooth compatibility test logic)
  core/             RideSession (orchestrator), Prefs
  service/          RideLinkService (foreground, helmet buttons)
  ui/               Compose: Ride, Helmet test, Settings
server/             LiveKit SFU (docker compose) + token service (Node)
```

## Build
Android Studio (Ladybug or newer) or `./gradlew :app:assembleDebug`. minSdk 29, target/compile 35.

CI: `.github/workflows/android.yml` builds the debug APK and runs the unit tests on every push to
`main` and every pull request. The APK is attached to each run as the `ridelink-debug-apk` artifact.

SFU: `cd server && cp .env.example .env` (set the key/secret, mirrored in `livekit.yaml`), then
`docker compose up -d`, and put TLS (Caddy, nginx) in front of ports 7880 and 8080.

## Known limitations (by design of Bluetooth / Android)
* **Mic + stereo music at once is impossible on Classic Bluetooth.** Intercom mode gives
  narrowband music; HiFi mode gives stereo music with push-to-talk. LE Audio helmets avoid this.
* Helmet buttons: AVRCP play/pause is captured. While SCO is open, many intercoms send HFP call
  commands instead, which Android does not pass to apps.
* An active helmet-to-helmet (proprietary) intercom call usually takes the SCO link. RIDE LINK waits
  and reconnects automatically.
* "Share phone audio" only captures apps that allow playback capture. Many DRM streaming apps block
  it; use *Share files* for those. With capture, the host hears the music ~0.35 s ahead of the group.
* Music sync depends on each phone reporting Bluetooth output latency. Use the per-helmet
  **sync trim** in Settings for helmets that report it wrong.
* Wi-Fi Direct: some phones ask the leader to accept each join once.

## Verification status
* All Kotlin outside `ui/` compiles with Kotlin 2.1 against the Android API 34 framework and the
  real LiveKit 2.32 / WebRTC jars. `ui/` compiles against Compose 1.7 APIs.
* `app/src/test`: unit tests for the packet format, VAD, resampling/mixing and music-sync sample
  selection pass.
* **Not yet run on devices.** Bluetooth routing, Wi-Fi Direct and SFU behavior must be validated on
  real phones and helmets (use the in-app Helmet test).
