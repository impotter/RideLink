# RIDE LINK — Architecture

## 1. The three hops

```
 Helmet A ──BT HFP/HSP SCO (mic+spk)──┐                         ┌──BT──> Helmet B
          ──BT A2DP (music, optional)─┤                         │
                                  Phone A <══ phone↔phone ══> Phone B <══> Phone C <══> Phone D
                                      │   Nearby : Wi-Fi Direct / shared Wi-Fi, UDP, no internet
                                      │   Distant: WebRTC → LiveKit SFU over the internet
```

* **Phone ↔ helmet** is the rider's own Bluetooth pairing, made in Android Bluetooth settings.
  RIDE LINK never pairs, connects, or sends commands to the intercom. It only *selects* the helmet
  as Android's audio route (`AudioManager`).
* **Phone ↔ phone** never uses Bluetooth.
* RIDE LINK does **not** touch Maxto/Zacro/other proprietary intercom-to-intercom (mesh/DMC/BT
  intercom) protocols. No officially supported SDK exists for them. Riders may keep using the
  helmet-to-helmet intercom in parallel. While it is active it usually holds the SCO link, so
  RIDE LINK shows the helmet as *Lost/Connecting* and recovers when the intercom call ends.

## 2. Bluetooth helmet layer (`audio/bluetooth`)

| Class | Job |
|---|---|
| `BluetoothProfileMonitor` | Observes HFP (`BluetoothHeadset`) and A2DP profile connections and ACL drops. Read-only. |
| `HelmetAudioRouter` | Detects capabilities per device from `AudioDeviceInfo` (SCO in/out, A2DP, LE Audio, SCO sample rates). Opens and holds the voice route. Re-opens it with backoff after drops. |
| `AudioFocusController` | Audio focus. A phone call or nav prompt mutes output and stops transmitting; regaining focus resumes. |

**Voice route**
* Android 12+: `setCommunicationDevice()` with the helmet's `TYPE_BLUETOOTH_SCO` or `TYPE_BLE_HEADSET`,
  confirmed by `OnCommunicationDeviceChangedListener`.
* Android 10/11: `startBluetoothSco()` + `ACTION_SCO_AUDIO_STATE_UPDATED`.
* `MODE_IN_COMMUNICATION` while the route is held.

**Reconnection.** `AudioDeviceCallback` and profile broadcasts drive the state machine:

```
Released → Connecting → VoiceActive ──(device removed / comm device changed / SCO dropped)──> Lost
                ↑            │                                                                 │
                └────────────┴──── retry 300 ms, 600 ms, 1.2 s, 2.5 s, then every 5 s ◄────────┘
                                   (+800 ms settle when the helmet re-appears)
```

After every transition to `VoiceActive`, the mic `AudioRecord` and the mixer `AudioTrack` are
re-pinned to the helmet (`setPreferredDevice`). Voice is transmitted only while the route is
`VoiceActive`, so the phone's own mic is never sent by accident.

**No uniform-capability assumption.** Each helmet gets a `HelmetCapabilities` record. A helmet without
HFP can still *listen* (A2DP), and an LE Audio helmet uses its LE voice link. The compatibility test
stores the measured behavior (`HelmetProfile`) per Bluetooth address.

### Audio route modes

Classic Bluetooth cannot run the helmet mic (SCO) and stereo music (A2DP) at the same time.

| Mode | Helmet link | Talk | Music quality | Use |
|---|---|---|---|---|
| **INTERCOM** (default) | SCO held for the whole ride | Hands-free VOX, instant | Narrowband (16 kHz mono with mSBC, 8 kHz with CVSD), mixed into the call channel | Riding |
| **HIFI_PTT** | A2DP; SCO only while the PTT is held | Push-to-talk (app button or helmet play/pause) | Wideband stereo | Music-heavy cruising |

LE Audio helmets give both at once and should use INTERCOM.

## 3. Audio engine (`audio/engine`, `audio/dsp`)

* **Mic.** `HelmetMicCapture` uses `AudioRecord(VOICE_COMMUNICATION)` at 16 kHz mono with AEC, NS
  (wind/engine) and AGC, pinned to the helmet mic. The VAD uses a minimum-statistics noise floor
  (3 s window) plus a 300 ms hangover and 60 ms pre-roll.
* **Single capture rule.** Android delivers mic audio to only one `VOICE_COMMUNICATION` capture at a
  time. When the SFU is connected, WebRTC owns the capture, and the LAN link is fed from WebRTC's raw
  samples callback (`WebRtcMicTap`).
* **Mixer.** `MixerEngine` runs one output `AudioTrack` and one 20 ms loop paced by the blocking write:
  per-rider `JitterBuffer` (60 ms target, loss concealment) + music → soft-clip → helmet.
* **Voice over music.** Music ducks to `duckLevel` (default about −16 dB) with a ~40 ms attack and
  ~600 ms release whenever any rider speaks. That includes SFU riders, via LiveKit active-speaker events.

## 4. Phone ↔ phone links (`transport`)

Wire format (`Packets`): `'RL' | ver | type | groupHash | riderId(16B) | body`. The same packets
travel over both links.

### Nearby: `LanMeshLink` (+ `WifiDirectController`)
* UDP port 47800. HELLO beacon every 1 s to the broadcast address of every up IPv4 interface
  (`wlan0`, `p2p-*`, hotspot `ap0`), plus unicast to known peers. Peers expire after 4 s.
* Media goes as unicast to each peer (Wi-Fi multicast is unacknowledged and uses the lowest rate),
  marked DSCP EF for the WMM voice queue. `WIFI_MODE_FULL_LOW_LATENCY` lock and multicast lock are held.
* Network: either all riders join one Wi-Fi/hotspot, or Wi-Fi Direct. With Wi-Fi Direct, the leader
  calls `createGroup` and advertises DNS-SD `_ridelink._udp` with the group hash; members discover it,
  match the group, and `connect` with `groupOwnerIntent=0`.
* Voice is PCM16 16 kHz, 20 ms frames (~270 kbps while talking, nothing while silent).

### Distant: `SfuLink` (WebRTC + LiveKit SFU)
* LiveKit Android SDK 2.32 with a `NoAudioHandler`, so LiveKit never changes AudioManager. The ADM
  records `VOICE_COMMUNICATION` and plays on the mode's usage, following the helmet route.
* Voice uses a WebRTC Opus track. Music, clock, and control use the data channel (lossy for media).
* **Duplicate suppression.** Riders visible on both links are heard via LAN; their SFU track gets
  `setVolume(0)`. Music frames are deduped by sequence number.
* Token via `GET {tokenUrl}?room=GROUP&identity=riderId&name=..` (see `server/`).

## 5. Synchronized music (`music`)

* **Host.** `MusicHost` takes a `FileMusicSource` (MediaExtractor/MediaCodec → 48 kHz stereo) or a
  `PlaybackCaptureSource` (Android 10+ AudioPlaybackCapture of other apps). It encodes Opus at
  128 kbps (platform MediaCodec), falling back to PCM on LAN only. Every frame carries
  **`ptsHost = now + playoutDelay`** (350 ms LAN, 900 ms when internet riders are present).
* **Clock.** `ClockSync` sends NTP-style pings to the host every 300 ms, then every 2 s, and keeps the
  minimum-RTT sample of the last 16. Expected accuracy is a few ms on Wi-Fi.
* **Receiver.** `MusicReceiver` is asked by the mixer for "audio heard at local time T". T = now +
  measured `AudioTrack` latency (`getTimestamp`, which includes A2DP delay reporting) + per-helmet trim.
  T is converted to host time and the exact samples are copied. Drift > 2 ms slews 1 sample per 20 ms;
  errors > 40 ms jump.
* The host hears its own file stream through the same path, so it is in sync too. With playback
  capture, the source app plays directly on the host, so the host is `playoutDelay` ahead of the group.
* The newest host wins. Its `MUSIC_CTRL` is repeated every 1 s so late joiners start in sync.

## 6. Background operation

`RideLinkService` is a foreground service of types `microphone|connectedDevice|mediaPlayback`, plus
`mediaProjection` while sharing phone audio. It also holds a partial wake lock and the Wi-Fi
low-latency lock. A `MediaSession` turns helmet AVRCP play/pause into PTT (HIFI) or mute (INTERCOM).

## 7. Bluetooth compatibility test (`compat`)

Steps: permissions → detect + capability report → open voice link (timed) → helmet-mic level and the
actual routed input device → 3 beeps on the helmet speaker (rider confirms) → mic→speaker loopback →
A2DP stereo L/R → A2DP→SCO switch time → optional intercom power-cycle reconnect. The result is
stored as the phone's preferred helmet and recommended mode.
