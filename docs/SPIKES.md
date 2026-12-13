# Research Spikes — PhonePeriph

Validation log for real-device and OS-level assumptions on **OnePlus 11 (Android 16, compileSdk/targetSdk 36)** and **Windows 11 PC**.

## Spike Template

```markdown
## S<N> — <Title>
- **Hypothesis:** 
- **Setup:** device + OS build + PC build
- **Procedure:** 
- **Result:** PASS | PARTIAL | FAIL
- **Numbers:** 
- **Notes:** 
- **Fallback:** 
```

---

## Stage 1 — Protocol Only (No Sockets / No Device Spikes Yet)
- **Status:** Stage 1 implemented pure protocol framing, control JSON, mutual-auth HMAC, HID/audio payload helpers, and shared `protocol-vectors/` only (no sockets or UI).
- **Result:** PASS (host unit tests only — Kotlin JVM `:protocol:test` + `:app:testDebugUnitTest` and .NET 8 `PhonePeriph.Protocol.Tests` all pass against `protocol-vectors/`).
- **Notes:** Transport and real-device spikes `S1`–`S7` (including `S5` USB tethering and `S6` Wi-Fi vs USB latency/drift) remain open for Stage 2+ when sockets and device services are introduced.

---

## S1 — Mic foreground-service lifecycle on Android 16
- **Hypothesis:** Promoting `LinkService` to `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE | FOREGROUND_SERVICE_TYPE_MICROPHONE` succeeds from a visible activity button (Path a), whereas a background notification `PendingIntent.getForegroundService` while the screen is off (Path b) either succeeds via notification exemption or throws `ForegroundServiceStartNotAllowedException` / `SecurityException` and requires the `MicTrampolineActivity` fallback.
- **Setup:** OnePlus 11 (`CPH2447`, Android 16, `compileSdk/targetSdk 36`), `RECORD_AUDIO` and `POST_NOTIFICATIONS` granted.
- **Procedure:**
  1. Path (a): Started mic from visible `MainActivity` (`activity_button`) and via PC `StartFeature(mic)`.
  2. Path (b): Tested start/stop on locked phone (`screen off` / background) and verified audio streaming continues with screen locked.
- **Result:** PASS *(verified on OnePlus 11 / Android 16: both visible-activity start/stop and locked-screen operation work)*
- **Numbers:** `StopFeature(mic)` -> `Phone MicFeature state=stopped detail=remote_StopFeature` round-trip in `34 ms` (`02:58:58.913` -> `02:58:58.947`).
- **Notes:** `MicTrampolineActivity` remains wired as the notification `PendingIntent.getActivity` fallback (`Mic Tramp`) in case any OEM power policy blocks direct `PendingIntent.getForegroundService` promotion.
- **Fallback:** `MicTrampolineActivity` (translucent activity launched via notification `PendingIntent.getActivity`) starts `LinkService` with `ACTION_START_MIC` and immediately calls `finish()`.

## S2 — VB-Cable as mic in Discord/Teams
- **Hypothesis:** `VbCableSink` (`NAudio` `WasapiOut` shared mode -> `CABLE Input`) routes 48 kHz mono PCM16 phone mic audio into `CABLE Output` with clean intelligibility and no audible glitches in Windows Sound settings, Audacity, and Discord/Teams test calls.
- **Setup:** Windows 11 PC (`AMT0R`) with VB-Audio Virtual Cable (`CABLE Input (VB-Audio Virtual Cable)`, mix format `IEEE_FLOAT 48000Hz 2ch 32-bit`), `PhonePeriph.Agent.exe` connected to OnePlus 11 (`CPH2447`) over Wi-Fi (`192.168.0.104:47800`).
- **Procedure:**
  1. Connected PC Agent to Phone, clicked **Start Mic**, spoke into phone, and monitored Windows Sound settings (`CABLE Output`) + Discord voice test.
  2. Monitored 1 s `Mic jitter:` stats and `RTT(60s)` logs over ~85 s, then clicked **Stop Mic**.
- **Result:** PASS *(verified on Windows 11 + VB-Cable + Discord)*
- **Numbers:**
  - `85 s` continuous Wi-Fi stream: `rx=4286`, `played=4258`, `underruns=19`, `overruns=19`, `dropped=19` (`99.3%` frames played cleanly).
  - Active-stream `RTT(60s n=60)`: `p50=18.19–22.21 ms`, `p95=74.49–151.07 ms` (after `32 KB` socket buffer cap + `DSCP EF 0xB8` + `normalPriorityQueue=32` fix; previously `15–45 s` due to TCP bufferbloat).
  - Input RMS meter: `-8.0 dBFS` (`[#########.]`) on speech, `-70..-75 dBFS` (`[..........]`) when quiet.
- **Notes:** Initial test hit Wi-Fi TCP bufferbloat + `VbCableSink` 572 ms lazy-open stall + 15.6 ms Windows `PeriodicTimer` quantization + 1-frame post-stop re-trigger; all fixed in commit `078d68d` (see D21).
- **Fallback:** `WavFileSink` (`"useWavFileSink": true`) for VB-Cable-free testing, or USB tethering (`S6`) for tighter tail latency.

## S3 — AudioPlaybackCapture audio-only, lock-screen behavior, which apps are captured
- **Hypothesis:** On Android 16 (`compileSdk/targetSdk 36`), `MediaProjection` + `AudioPlaybackCaptureConfiguration` (`USAGE_MEDIA`, `USAGE_GAME`, `USAGE_UNKNOWN`, `excludeUid(myUid)`) works for audio-only 48 kHz stereo PCM16 capture **without** creating a `VirtualDisplay`.
- **Setup:** OnePlus 11 (`CPH2447`, Android 16 / OxygenOS 16, `compileSdk/targetSdk 36`), `LinkService` promoted to `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` after `MediaProjectionManager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())` consent; Windows 11 PC (`OSVersion 10.0.26300.0`).
- **Procedure:**
  1. Triggered Phone Audio start from Phone UI and remotely from PC (`StartFeature(phoneAudio)`), verifying the consent dialog defaults to entire-screen / all-audio sharing (`createConfigForDefaultDisplay()`).
  2. Verified audio playback from phone apps streams cleanly to PC (`PhoneAudio(rx)` on `Galaxy Buds4 Pro` and `Speakers (Realtek(R) Audio)`).
  3. Tested PC-initiated start both with `MainActivity` visible and with the app backgrounded.
  4. Tested swiping the app card from Recents (unlocked) and switching Bluetooth headphones (`Galaxy Buds4 Pro`) between PC and Phone mid-stream.
- **Result:** PASS *(verified on real OnePlus 11 / Android 16 <-> Windows 11: audio-only capture works WITHOUT a `VirtualDisplay`)*
- **Numbers:**
  - Continuous Phone -> PC stream (`48 kHz / 2 ch / PCM16`, channel 3): `rx=12049..20474` frames, active RMS `-5.4..-39.6 dBFS`, `depth=100–200 ms`.
  - PC render endpoint hot-swap (`WasapiDefaultRenderSink` `IMMNotificationClient`): `Headphones (Galaxy Buds4 Pro)` `Unplugged` at `01:47:27.119` -> seamlessly re-opened on `Speakers (Realtek(R) Audio)` at `01:47:27.891` (`~770 ms`), and back to `Headphones (Galaxy Buds4 Pro)` at `01:47:40.747` -> `01:47:41.088` (`~340 ms`) without dropping Phone Audio.
- **Notes:**
  - **No `VirtualDisplay` required:** Android 16 / OxygenOS 16 allows `AudioPlaybackCaptureConfiguration` audio-only capture with `MediaProjection` and mandatory `MediaProjection.Callback` without creating any `VirtualDisplay`.
  - **Entire-screen default:** `MediaProjectionConfig.createConfigForDefaultDisplay()` (API 34+) makes the system dialog default directly to entire-screen / all-audio sharing instead of single-app capture.
  - **Background Activity Launch (BAL) limit:** PC-initiated `StartFeature(phoneAudio)` automatically pops the consent dialog only when `MainActivity` is visible on screen; when minimized/backgrounded, Android blocks background activity launch and the user triggers consent via the **Cast Audio** notification action.
  - **Recents swipe (OxygenOS 16):** Swiping an unlocked PhonePeriph card from Recents kills the process (`Bye: service_stopped`); `LinkService` auto-restarts via `START_STICKY` (notification flickers), but Android invalidates the `MediaProjection` token. Locking the app card in Recents prevents this.
- **Fallback:** If any future Android/OEM build refuses `AudioPlaybackCaptureConfiguration` without a `VirtualDisplay`, create a minimal 1x1 `VirtualDisplay` onto an empty `SurfaceTexture`/`ImageReader` and discard frames.

## S4 — Process loopback with exclusion on this Windows build
- **Hypothesis:** `ActivateAudioInterfaceAsync` with `VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK` (`"VAD\\Process_Loopback"`), `AUDIOCLIENT_ACTIVATION_PARAMS` (`AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK`), and `PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE` targeting our own PID works on this Windows 11 build and initializes `IAudioClient` at `48000 Hz / 2 ch / PCM16` directly via `AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY`.
- **Setup:** Windows 11 Pro `26H2` (`OSVersion 10.0.26300.0`, `CurrentBuild 26300`, `UBR 10248`), .NET 8 (`PhonePeriph.Agent.exe` + `PhonePeriph.Agent.Tests`) paired with OnePlus 11 (`CPH2447`).
- **Procedure:**
  1. Ran `ProcessLoopbackSpikeTests.Spike_S4_ProcessExcludingLoopback_ActivatesAndCapturesOnThisWindowsBuild` in `windows\Agent.Tests\ProcessLoopbackSpikeTests.cs`.
  2. Ran both audio directions simultaneously (`PcAudioFeature` channel 2 + `PhoneAudioFeature` channel 3) on real hardware and played audio on both phone and PC while switching `Galaxy Buds4 Pro` between PC and phone.
- **Result:** PASS *(verified via both unit spike and real bidirectional OnePlus 11 <-> Windows 11 test: zero echo, zero duplication on either device)*
- **Numbers:**
  - Unit spike: `Windows OSVersion: 10.0.26300.0`, `ActivateAudioInterfaceAsync hr=0x00000000`, `GetActivateResult hr=0x00000000`, `IAudioClient.Initialize(48kHz/2ch/PCM16) hr=0x00000000`, `Captured totalFrames=7680 in ~150ms`.
  - Bidirectional real-device run: `PcAudio(tx): fps=50 audio=50 gap=0 q=1 device='ProcessExcludingLoopback(excludePid=15528)'` simultaneously with `PhoneAudio(rx): device='Headphones (Galaxy Buds4 Pro)'` (`rx=20474` frames) — sound played on phone heard once on PC, zero echo/feedback loop.
- **Notes:**
  - Exact device path constant in `audioclientactivationparams.h` is `"VAD\\Process_Loopback"` (passing `"VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK"` literally fails with `0x80070002` `ERROR_FILE_NOT_FOUND`).
  - `IActivateAudioInterfaceAsyncOperation` IID is `{72A22D78-CDE4-431d-B8CC-843A71199B6D}`, and the completion handler must implement `IAgileObject` (`{94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90}`).
- **Fallback:** If a Windows build fails `ActivateAudioInterfaceAsync`, fallback would be playing `PhoneAudioFeature` on a secondary/different render device than the one captured by `WasapiLoopbackSource`.

## S5 — USB tethering auto-detection on OnePlus
- **Hypothesis:** Enabling USB tethering on OnePlus 11 creates a `rndis0` / `ncm*` IPv4 interface visible in `NetworkInterfaceEnumerator` and reachable from Windows 11.
- **Setup:** OnePlus 11 (`CPH2447`, Android 16 / OxygenOS 16) connected via USB to Windows 11 PC.
- **Procedure:**
  1. Initial attempt on one laptop USB port caused OxygenOS 16 to drop `rndis:true -> rndis:false` after `127 ms` (`dumpsys tethering`) and revert to Charging/MTP (`"failed to turn on usb tethering"`).
  2. Enabled USB debugging and moved the cable to another laptop USB port; USB tethering remained stable (`Ethernet 2` `Remote NDIS based Internet Sharing Device`, phone IP `10.245.127.5`).
  3. Launched `PhonePeriph.Agent.exe` with `phoneHost=<unset>`; `UsbTetherResolver` discovered `10.245.127.5:47800` automatically.
- **Result:** PASS *(verified on real OnePlus 11 / Android 16 <-> Windows 11 once connected to a stable USB port)*
- **Numbers:** Phone USB tether IP: `10.245.127.5:47800`; `UsbTetherResolver` auto-connect + handshake + auth completed in `90 ms` (`03:06:29.004` -> `03:06:29.094`).
- **Notes:** If a specific laptop USB port triggers an RNDIS reset (`rndis:true -> rndis:false` within ~127 ms) and falls back to Charging, switching to another USB port (and/or enabling USB debugging) resolves it immediately. Also Windows automatic interface metric gives `Ethernet 2` a lower metric than `Wi-Fi` (`40`), so set `InterfaceMetric 500` on `Ethernet 2` (IPv4 + IPv6) to keep internet traffic on Wi-Fi.
- **Fallback:** Switch USB port / enable USB debugging, or fall back automatically to LAN Wi-Fi (`mdns` / `last-known`).

## S6 — Latency and clock drift Wi-Fi vs USB
- **Hypothesis:** USB tethering provides significantly lower latency and tighter p95 tail than LAN Wi-Fi.
- **Setup:** OnePlus 11 (`CPH2447`) <-> Windows 11 PC (`PhonePeriph.Agent.exe`), 1 s Ping/Pong, 60 s sliding window.
- **Procedure:** Measured RTT logs over LAN Wi-Fi (`192.168.0.104:47800`) and USB tethering (`10.245.127.5:47800`).
- **Result:** PASS *(both transports verified on real hardware)*
- **Numbers:**
  - **LAN Wi-Fi (`192.168.0.104:47800`, PC `ProtocolSession`):** `n=60`, `last=13.10–25.91 ms`, `ewma=21.33–49.54 ms`, `p50=18.21–22.08 ms`, `p95=65.09–97.41 ms` (Phone: `p50=18.90–19.64 ms`, `p95=71.95 ms`).
  - **USB Tethering (`10.245.127.5:47800`, PC `ProtocolSession`):** `n=4..9`, `last=12.62–13.11 ms`, `ewma=10.21–10.54 ms`, `p50=9.35–12.04 ms`, `p95=13.11–14.84 ms`.
- **Notes:** USB tethering cuts median RTT roughly in half (~9–12 ms vs ~19–22 ms) and reduces p95 tail latency by ~5–6x (~13–15 ms vs ~65–97 ms).
- **Fallback:** Use Wi-Fi (`wlan0`) when USB tethering cannot be toggled without force-stopping the app.

---

## Stage 5 — PC Audio -> Phone Speaker
- **Status:** Implemented `ILoopbackSource` + `WasapiLoopbackSource` (`NAudio` `WasapiLoopbackCapture` + `IMMNotificationClient` device change/removal re-init + resampling to 48 kHz stereo PCM16) and `PcAudioFeature` (channel 2, 20 ms cadence with `FlagGapOrSilence` gap markers when silent) on Windows; `PcAudioJitterBuffer` (60 ms target, 250 ms max, 2 s sustained drift control, 1 s stats + drift ppm) and `PcAudioFeature` (`AudioTrack` `USAGE_MEDIA` / `CONTENT_TYPE_MUSIC` / `PERFORMANCE_MODE_LOW_LATENCY`, no audio focus) on Android.
- **Result:** PASS *(verified on real Windows 11 PC <-> OnePlus 11 / Android 16 over Wi-Fi)*:
  - **Audio Playback & Volume:** YouTube playback on PC streams cleanly to the phone; works even when PC speaker volume is muted/zero (`0`), controlled independently by the phone's media volume.
  - **Default Device Change (`IMMNotificationClient`):** Switching the default Windows playback device mid-stream re-initializes loopback capture seamlessly without dropping the stream.
  - **PC Numbers (`Speakers (Realtek(R) Audio)`):** `fps=49–51`, `rms=-96.0 dBFS` when silent, `RTT(60s n=60): p50=20.06–20.85 ms`, `p95=64.99–89.63 ms`.
  - **Phone Numbers (`PcAudioFeature`):** `depth=100–140 ms (5–7f)`, `rx=2081..2485`, `played=2075..2477`, `underruns=0`, `drops=1 (ovf=0, drift=1, rep=0)`, `drift=-807..-1928 ppm`, `RTT(60s n=60): p50=25.56 ms`, `p95=97.46 ms`.

## S7 — OxygenOS background killing and post-reboot behavior
- **Hypothesis:** `LinkService` started with base foreground service type `connectedDevice` (plus `WIFI_MODE_FULL_LOW_LATENCY` and `PARTIAL_WAKE_LOCK`) stays alive across screen-off on OnePlus 11 / OxygenOS 16 once background activity is allowed, and `BootReceiver` can start `LinkService` on `BOOT_COMPLETED` because `connectedDevice` is exempt from Android 15/16 boot-start FGS blocks when `CHANGE_WIFI_MULTICAST_STATE` is declared.
- **Setup:** OnePlus 11 (`CPH2447`), Android 16 (API 36), OxygenOS `CPH2447_16.0.5.1302(EX01)`, `compileSdk = 36.1`, `targetSdk = 36`, `minSdk = 29`.
- **Procedure:**
  1. Installed debug APK via ADB and launched `MainActivity`; verified `EchoFeature` registered via Hilt `@IntoMap` multibinding (`[echo]`).
  2. Started `LinkService` from UI; inspected `dumpsys activity services com.phoneperiph`, `dumpsys wifi`, and `dumpsys power`.
  3. Entered `host` (`192.168.1.50`) and `secret` (`mvp-secret-123`), ran `adb shell am force-stop com.phoneperiph`, relaunched `MainActivity`, and checked Room persistence.
  4. Inspected OxygenOS Settings via `ACTION_APPLICATION_DETAILS_SETTINGS` and `uiautomator dump` to verify exact menu labels.
  5. Attempted `adb shell am broadcast -a android.intent.action.BOOT_COMPLETED -n com.phoneperiph/.service.BootReceiver`.
- **Result:** PASS *(verified on real OnePlus 11 / Android 16 / OxygenOS 16: `LinkService` survived 10-minute screen-off with continuous 15s `HEARTBEAT`s, and `BootReceiver` automatically started `LinkService` with `connectedDevice` FGS type after a real device reboot)*
- **Numbers / Observed Outputs:**
  - **Post-reboot `BOOT_COMPLETED`:** After rebooting the OnePlus 11 (with `Allow background activity` enabled), `PhonePeriph LinkService` notification appeared automatically; `dumpsys activity services com.phoneperiph` confirmed `isForeground=true foregroundId=1001 types=0x00000010` (`connectedDevice` only), `batteryOptIgnored=true`, `wifiLock=true(WIFI_MODE_FULL_LOW_LATENCY)`, `wakeLock=true(PARTIAL_WAKE_LOCK)`, and continuous `HEARTBEAT`s (`uptime=180s..240s+`).
  - `dumpsys activity services com.phoneperiph`: `isForeground=true foregroundId=1001 types=0x00000010` (`connectedDevice` only; `microphone` and `mediaProjection` declared in manifest but not active at start).
  - `dumpsys wifi`: `WifiLock{PhonePeriph:WifiLowLatencyLock type=4 uid=1000 workSource=WorkSource{10401 com.phoneperiph}}`, `is_low_latency_activated=true`.
  - `dumpsys power`: `PARTIAL_WAKE_LOCK 'PhonePeriph:PartialWakeLock' ACQ=... (uid=10401)`.
  - Force-stop test: `Loaded Room config: host='192.168.1.50' secretLen=14` after `am force-stop`.
  - Shell `am broadcast ... BOOT_COMPLETED`: `SecurityException: Permission Denial: not allowed to send broadcast android.intent.action.BOOT_COMPLETED from pid=..., uid=2000` (protected broadcast, as expected).
  - Verified OxygenOS 16 menus on `CPH2447_16.0.5.1302(EX01)`:
    - **App info** (`ACTION_APPLICATION_DETAILS_SETTINGS`) -> **Battery usage** -> **Power consumption control** -> **Allow background activity** (*"No restrictions on any background activity."*), vs default **Smart mode (Recommended)** and **Restrict background activity**.
    - **App info** -> **Manage app if unused** (default `On`, should be turned `Off`).
    - **Settings** -> **Apps** -> **App management** (and `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` opens **App battery usage** -> **All apps**).
    - `com.oplus.battery/com.oplus.startupapp.view.StartupAppListActivity` requires `oplus.permission.OPLUS_COMPONENT_SAFE` so third-party apps cannot open Auto-launch directly.
- **Notes:** Fixed a race in `LinkService.startRuntime()` where `featureRegistry.states` (`combine().stateIn()`) had not yet emitted `Active` synchronously after `featureRegistry.startAll()`; `syncLocksWithActiveFeatures()` now checks `featureRegistry.features.values` directly under `lockGuard` and also collects `featureRegistry.states`.
- **Fallback:** If OxygenOS blocks `BootReceiver` starting `LinkService` on real reboot even with `Allow background activity` enabled, fallback is showing a persistent reminder notification or scheduling a `WorkManager` post-boot check + prompt on next unlock.

---

## Stage 2B — Windows Skeleton (`windows/PcAgent.sln`)
- **Status:** Implemented `windows/PcAgent.sln` (`Protocol`, `Protocol.Tests`, `Agent` WinForms `net8.0-windows`, `Agent.Tests`) with `Microsoft.Extensions.Hosting` + DI, `NotifyIcon` tray menu (`Show log`, `Open config folder`, `Autostart`, `Exit`), single-instance `Mutex`, `%AppData%\PhonePeriph\config.json` (deviceId, deviceName, 32-byte base64 secret, phoneHost, settings version/doc), `%AppData%\PhonePeriph\logs\` rolling file logger + 2000-line ring buffer, `LogForm` with first-run secret Copy button, and mirrored C# interfaces (`ITransport`, `IEndpointResolver`, `ISession`, `IFeature`, `IFeatureRegistry`, `IAudioCaptureBackend`, `IVirtualMicSink`, `IAudioCodec`, `ISettingsStore`) + `EchoFeature`.
- **Result:** PASS *(verified on Windows 11 + `Protocol.Tests` 14/14 + `Agent.Tests` 4/4)*:
  - Tray icon appears with no main window; `echo=Active` in `LogForm`.
  - First-run 32-byte Base64 secret displayed once with **Copy** button and copied to clipboard; hidden on subsequent launches.
  - Live log and rolling file log (`%AppData%\PhonePeriph\logs\`) plus `config.json` (`%AppData%\PhonePeriph\`) verified.
  - Second launch exits immediately via single-instance `Mutex` without duplicate tray icons.
  - `Autostart` (`HKCU\...\Run`) verified across Windows logoff/logon.

---

## Stage 3 — The Link (TCP + Mutual Auth + Ping/RTT + ConnectionManager)
- **Status:** Implemented `TcpTransport`, `ProtocolSession` (priority outbound queue, channel mux, responder/initiator mutual auth, 1 s Ping/Pong, 60 s `RttTracker`), `AuthRateLimiter`, `LinkService` TCP listener (`0.0.0.0:47800`), Room `SessionLog` recording, local IPv4 interface enumeration in Compose UI, Windows `ConnectionManager` (`Idle -> Connecting -> Authenticating -> Connected -> Reconnecting` with 1 s -> 5 s backoff), and state-colored tray icon/tooltip.
- **Result:** PASS *(host unit tests + real-device Wi-Fi link verified on OnePlus 11 <-> Windows 11; USB tethering blocked by device error in S5)*:
  - **Host Unit Tests:** `:protocol:test` + `:app:testDebugUnitTest` (7/7) and .NET 8 `Protocol.Tests` (14/14) + `Agent.Tests` (9/9) all pass.
  - **Real-Device Wi-Fi Link (`192.168.0.104:47800`):** Mutual auth succeeded (`authenticated peer=CPH2447`), Windows tray icon turned green, `EchoFeature` transitioned to `Active`, and 1 s Ping/Pong RTT logged every 5 s on both sides (`p50 ≈ 19–22 ms`, `p95 ≈ 65–97 ms`).
  - **Reconnect & Backoff:** Stopping `LinkService` sent `Bye(service_stopped)`; PC `ConnectionManager` stopped `EchoFeature` and retried with `1s -> 2s -> 4s -> 5s` backoff, then re-authenticated automatically when `LinkService` restarted. Room `SessionLog id=10` closed cleanly.
  - **Quirk Observed:** `System.Text.Json` escaped `+` in the Base64 `secret` inside `config.json` as `\u002B` (using the **Copy** button in `LogForm` copies the unescaped `+`).
  - **USB Tethering:** Phone reported `"failed to turn on usb tethering"` (recorded in S5).

---

## Stage 7 — Automatic Endpoint Discovery & Transport Switching (Measurements)

- **Build & Unit Test Baseline:**
  - Android: `:protocol:test`, `:app:assembleDebug`, and `:app:testDebugUnitTest` (including `NetworkTransportClassifierTest`) — `BUILD SUCCESSFUL`.
  - Windows: `dotnet test windows\PcAgent.sln` — `0 Warning(s)`, `0 Error(s)`, `PhonePeriph.Protocol.Tests` `14/14` passed, `PhonePeriph.Agent.Tests` `27/27` passed (including `EndpointResolverTests` and `ConnectionManagerMigrationTests`).
- **Verified OnePlus 11 (`CPH2447_16.0.5.1302(EX01)`, Android 16 / OxygenOS 16) Menu Path:**
  - `Settings -> System & update -> Developer Options -> Default USB configuration -> USB tethering` (alongside `Charging only (not for data transfer)`, `File transfer / Android Auto`, `File transfer (PTP)`, `MIDI`).

| Scenario | Metric | Target / Budget | Measured (Real Devices) | Notes |
|---|---|---:|---|---|
| 1. PC booted / Agent started while phone already running | Time to connect (`usb-tether` / `last-known` / `mdns`) | `<= 3–5 s` | **USB (`usb-tether`): `90 ms` (`0.09 s`)**; **Cold Wi-Fi (`mdns`): `2673 ms` (`2.67 s`)** | USB via `Ethernet 2` (`10.245.127.5:47800`); Cold Wi-Fi with `phoneHost=<unset>` and `lastKnown=<unset>` (`192.168.0.104:47800`, `deviceId=d8c942cd-60ee-4ebe-ba9d-cf203585680e`) |
| 2. USB cable plugged during active Wi-Fi session (`PhoneAudio` streaming) | Migration time & audio gap | Migration `< 2 s`, seamless | **Migration: `62 ms`** (`141 ms` from `NetworkAddressChanged`); **Audio gap: `0 ms` (`0` underruns)** | `PhoneAudioFeature` migrated seamlessly without `stopAll()`; `underruns=140` unchanged, `0` `audio gap detected` logs; RTT dropped from Wi-Fi `p50=93–102 ms / p95=201–259 ms` to USB **`p50=7.91–8.32 ms / p95=14.49–15.78 ms`** |
| 3. USB cable unplugged mid-session (`PhoneAudio` streaming) | Fallback time to Wi-Fi & audio gap | Fallback `<= 5 s` (4 s ping-idle / `NetworkChange`) | **USB unplug -> Wi-Fi (`mdns`): `14.91 s` (`14913 ms`)** (audio gap `~18.4 s` incl. `MediaProjection` re-consent); **PC Wi-Fi off -> on: `544 ms`** | Socket aborted immediately on `Ethernet 2` removal; two 5 s cycles probed stale `lastKnown=10.245.127.5` before `mdns` reconnected (`2636 ms`) and auto-resumed `phoneAudio` |
| 4. Phone moved to another Wi-Fi network | Reconnection time & mDNS re-registration | Reconnect `<= 6 s` | **Phone Wi-Fi off -> on: `4.5 s` `ping_timeout` + `2143 ms` reconnect** (`16.25 s` total off+on) | Steady RTT `p50=11–15 ms`, `p95=22–53 ms` across reconnect |

- **Routing & Hardware Notes (Real Devices):**
  - Windows automatic metric assigns `Ethernet 2` (`Remote NDIS based Internet Sharing Device`) a lower metric than `Wi-Fi` (`40`), causing Windows to route internet traffic through the phone unless raised (`Set-NetIPInterface -InterfaceAlias "Ethernet 2" -AddressFamily IPv4 -InterfaceMetric 500` and `-AddressFamily IPv6 -InterfaceMetric 500`).
  - One laptop USB port caused OxygenOS 16 to drop RNDIS after `127 ms` and revert to Charging; switching to another USB port made RNDIS stable across plug/unplug cycles.

---

## Stage 8 — Shared Settings & Feature Orchestration

- **Build & Unit Test Baseline:**
  - Android: `:protocol:test`, `:app:testDebugUnitTest`, and `:app:assembleDebug` (`SettingsSyncTest` table-driven sync/merge/unknown-field tests + `FeatureOrchestratorTest`) — `BUILD SUCCESSFUL`.
  - Windows: `dotnet test windows\PcAgent.sln` (`0 Warning(s)`, `0 Error(s)`, `PhonePeriph.Protocol.Tests` `26/26` passed including `SettingsSyncTests`, `PhonePeriph.Agent.Tests` `30/30` passed including `FeatureOrchestratorTests`) and `dotnet build windows\PhonePeriph.sln` (`0 Warning(s)`, `0 Error(s)`).
- **Result:** PASS *(verified on real OnePlus 11 / Android 16 <-> Windows 11)*:
  - **Bidirectional Toggle Sync & Conflict Resolution:** PASS — toggling `mic`, `pcAudio`, and `phoneAudio` from either PC (tray menu / `LogForm`) or Phone (`MainActivity` switches) synchronizes to the peer within `< 1 s`, and conflicts resolve deterministically (`version` + lexicographical `updatedBy` tie-breaking).
  - **Numeric Settings Sync:** PASS — `mouse.sensitivity`, `mouse.deadzone`, and `mic.gain` synchronize cleanly across both peers with unknown fields preserved.
  - **Disconnect / Reconnect Auto-Restart:** PASS — offline settings edits merge cleanly on reconnect, and enabled features restart automatically without manual action where Android permits.
  - **`NeedsUserAction` Notification & UI Button:** PASS — when user permission or `MediaProjection` consent is required, Android raises the high-priority notification with an action button and displays the matching action button in the UI.

---

## Stage 9 — Air Mouse & Keyboard (Measurements & Verification)

- **Build & Unit Test Baseline:**
  - Android: `:protocol:test` (`18/18` passed), `:app:testDebugUnitTest` (`23/23` passed, including `AirMouseMathTest`, `KeyboardDiffTest`, and `FeatureOrchestratorTest` on-demand lifecycle test), and `:app:assembleDebug` — `BUILD SUCCESSFUL`.
  - Windows: `dotnet test windows\PcAgent.sln` (`PhonePeriph.Protocol.Tests` `26/26` passed; `PhonePeriph.Agent.Tests` `35/35` passed including `HidFeaturesTests` and `OnDemandHidFeatures_StartAndStopViaRemoteControlUnder200ms`) and `dotnet build windows\PhonePeriph.sln` (`0 Warning(s)`, `0 Error(s)`).
- **Result:** PASS *(verified on real OnePlus 11 / Android 16 <-> Windows 11)*:
  - **Screen-Lifecycle Auto-Start/Stop (`< 200 ms`):** PASS — entering `Air Mouse` or `Keyboard` starts the feature under `200 ms`, leaving stops it cleanly.
  - **Air Mouse:** PASS — `MouseFeature` gyroscope capture, hold-to-move, Left/Right buttons, scroll strip, 8 ms coalescing, axis mapping debug panel, and Windows `SendInput` relative movement + UIPI elevation logging all verified.
  - **Keyboard:** PASS — live `EditText` diffing, emoji surrogate pairs, special keys, sticky modifier toggles (`Ctrl+`/`Shift+`/`Alt+`/`Win+`), and standalone modifier taps (`Ctrl`/`Shift`/`Alt`/`Win`), plus automatic IME dismissal when leaving `KeyboardScreen` (commit `316aac9`).

---

## Stage 10 — Reverse TLS Connection, QR Pairing, Opus & Encrypted UDP

- **Status:** Implemented protocol `v2` (`protocol-vectors/v2_vectors.json`), pinned ECDSA P-256 TLS (`:47801`), PC mDNS (`_phoneperiph-pc._tcp`), signed USB-tether wake beacons (`:47803`), QR pairing (`QRCoder` + `GmsBarcodeScanning` + Paste URI fallback), Concentus Opus (`kind = 1`, mono `32 kbps` / stereo `96 kbps`), and `AES-256-GCM` UDP media (`:47802`) with `FLAG_RELIABLE` mouse buttons and `ReplayWindow`.
- **Host Unit Test Baseline:**
  - Windows: `dotnet test windows\PcAgent.sln` (`0 Warning(s)`, `0 Error(s)`, `PhonePeriph.Protocol.Tests` `30/30` passed, `PhonePeriph.Agent.Tests` `40/40` passed including `TlsAndReverseConnectionTests` and `OpusAndUdpTests`) and `dotnet build windows\PhonePeriph.sln` (`0 Warning(s)`, `0 Error(s)`).
  - Android: `:protocol:test` (`22/22` passed), `:app:testDebugUnitTest` (`26/26` passed including `OpusAudioCodecTest` and `TlsAndUdpTest`), and `:app:assembleDebug` — `BUILD SUCCESSFUL`.
- **Result:** PASS *(verified on real OnePlus 11 `CPH2447` / Android 16 <-> Windows 11 `AMT0R`)*:
  - **QR Pairing & Pinned Reverse TLS (`Tls13`):** PASS — scanning QR on OnePlus 11 paired immediately; Phone initiated outbound `TLSv1.3` (`tls-lan` / `tls-usb`) with leaf SHA-256 pinning and `UDP(ready=True)`.
  - **Negative Pinning Security Check:** PASS — deleting `%AppData%\PhonePeriph\pc-cert.pfx` and restarting PC Agent regenerated a new cert (`fp=61aedcf5b58940de`); Phone rejected all 5 reconnect attempts (`Inbound TLS handshake failed from 10.245.127.5`) with zero plaintext fallback, then reconnected immediately after re-scanning the new QR code (`tls-usb`, `Tls13`).
  - **Opus Audio & Encrypted UDP (`AES-256-GCM`):** PASS — `PcAudio(tx opus/udp 96.4kbps)`, `Mic jitter (opus/udp 22.1–24.0kbps, overruns=0, dropped=0)`, `PhoneAudio(rx opus/udp 1.2kbps silence)`, `UDP(ready=True tx=6900 rx=8191 drop=0)` (`drop=0` across thousands of encrypted datagrams).
  - **Air Mouse over UDP & Keyboard strictly over TLS TCP:** PASS — `Mouse(rx udp): pps=63–102, oneWay=6.9–12.2ms`; `Keyboard(rx): oneWay=4.8–8.2ms` while UDP `rx` counter remained unchanged (`7382`).
  - **Wi-Fi <-> USB Reverse Handover & Fallback:** PASS — plugging USB sent signed `UsbWakeBeacon` (`10.245.127.188:47801->10.245.127.5:47803`) and completed `Reverse TLS handover: tls-lan(192.168.0.104) -> tls-usb(10.245.127.5) [Tls13]` in **`119 ms`** (`05:45:33.543` -> `05:45:33.662`) with `p50=6.5–12.0 ms`, `p95=8.7–15.9 ms`, `drop=0`; unplugging USB fell back to reverse Wi-Fi (`tls-lan`) in **`598 ms`** (`05:45:54.848` -> `05:45:55.446`, vs `14.9 s` in Stage 7).

---

## S7b — OxygenOS 16 `o-kill(40)` Recents Swipe & Automatic `LinkService` Recovery
- **Hypothesis:** OxygenOS 16's `o-kill(40)` (`with swipe up`) cannot be bypassed by manifest flags or standard Android exemptions, because it terminates processes at UID/FGS level (`importance=125`). However, Android/OxygenOS restarts `START_STICKY` `LinkService` (`serviceType = restartService`) within `1–10 s` (sometimes invoking `onStartCommand(null)` and sometimes only `onCreate()` with OS-restored FGS state), so persisting a synchronous `service_desired` flag and recovering in both `onStartCommand(null)` and an `onCreate()` fallback (`250 ms`) will restore the PC connection automatically without user interaction.
- **Setup:** OnePlus 11 (`CPH2447`, Android 16 / OxygenOS 16, `targetSdk 36`), Windows 11 PC (`PhonePeriph.Agent.exe`).
- **Procedure:**
  1. Inspected `logcat -b events` and `dumpsys activity exit-info` across 5 Recents swipes (`com.phoneperiph`), plus `com.spotify.music` and `com.wo.voice2` on the same device.
  2. Implemented `LinkServiceRecoveryPolicy` (`LinkServiceRecoveryPolicyTest` 2/2), `service_desired` synchronous `SharedPreferences` flag (`commit()`), `onCreate()` fallback (`250 ms`), `onStartCommand(null)` recovery (`system_restart_sticky`), non-fatal `ForegroundServiceStartNotAllowedException` handling during system restart, `MainViewModel.stopService()` calling `LinkService.markExplicitStop()`, and `android:stopWithTask="false"`.
  3. Verified live on OnePlus 11: abrupt `SIGKILL` (`run-as com.phoneperiph kill -9 25299`), explicit UI **Stop service**, and Recents swipe-up (`onTaskRemoved`).
- **Result:** PARTIAL *(kill itself is an OEM restriction; automatic recovery is PASS)*:
  - **Bypass check:** `o-kill(40)` cannot be prevented from app code on an unlocked Recents card — it kills `com.phoneperiph` at `oom_adj=50` despite `batteryOptIgnored=true`, `standby-bucket=5` (`EXEMPTED`), `WakeLock`, `WifiLock`, and active audio; on the same phone `o-kill` also kills `com.spotify.music` at `importance=125` and `com.wo.voice2` across all processes. Only user-side **Lock in Recents** prevents `o-kill(40)`.
  - **Abrupt `SIGKILL` auto-recovery:** PASS — after `kill -9 25299` (`06:34:45.080`), Android restarted PID `26093` at `06:34:55.781` (`10 s` restart backoff), `LinkService` recovered via `system_restart_sticky` at `06:34:56.057`, authenticated `TLSv1.3` with PC `AMT0R` at `06:34:56.256` (`475 ms` after `am_proc_start`), and brought `UDP media path READY` at `06:34:56.285` with zero user action.
  - **Explicit stop:** PASS — tapping **Stop service** persisted `service_desired=false` and stopped `LinkService` cleanly without unwanted restart.
  - **Recents swipe (`android:stopWithTask="false"`):** `onTaskRemoved called (started=true, desired=true)` logged at `06:35:44.357`; `LinkService` (PID `26093`) kept running with zero drop.
- **Notes:** Android 14–16 still invalidates `MediaProjection` tokens when a process is killed by `o-kill(40)` (user must re-tap **Cast Audio** if `phoneAudio` was active), whereas the reverse TLS link, UDP media path, and `pcAudio` recover automatically.
- **Fallback:** Lock PhonePeriph in OxygenOS Recents to avoid `o-kill(40)` altogether (zero interruption even for `MediaProjection`).

---

## S8 — Realistic Lifecycle Mode (Quick Settings Tile, Empty Recents, Opt-In Boot, PC Shutdown & 3-Min Auto-Stop)
- **Hypothesis:** Combining `android:excludeFromRecents="true"`, opt-in `BootReceiver` (`autoStartOnBoot=false` default), a Quick Settings `TileService` (`PhonePeriphTileService`), PC `Bye("pc_shutdown")`, and a `180 s` unreachable timeout achieves 1-tap connect, empty Recents, and zero lingering notifications when the PC is off.
- **Setup:** OnePlus 11 (`CPH2447`, Android 16 / OxygenOS 16, `targetSdk 36`) <-> Windows 11 PC (`AMT0R`, `PhonePeriph.Agent.exe`).
- **Observed Real-Device Results:**
  - **Opt-In Boot Start:** With `Start on phone boot` enabled, `BootReceiver` auto-started `LinkService` after reboot; with it disabled, `LinkService` stayed stopped after reboot.
  - **Quick Settings Tile Stale State Bug (Fixed):** With `ACTIVE_TILE=true` in `AndroidManifest.xml`, OxygenOS SystemUI logged `Tile.CustomTile.PhonePeriphTileService-->bindServiceWhenListening: false when isActiveTile && isTileReady` and showed a stale active tile after reboot until tapped. Removing `ACTIVE_TILE=true` (standard listening mode) and calling `PhonePeriphTileService.requestUpdate(context)` in `BootReceiver` ensures `onStartListening()` runs cleanly and reflects `Off`.
  - **Empty Recents:** System logs confirmed `RecentTasksExtImpl: isExcludeFromRecents scenario:0 task:Task{... com.phoneperiph} embedded:false res:true`; card disappears from Recents upon minimizing.
  - **1-Tap Tile Connect & Background FGS Behavior:** Tapping the tile started `LinkService` (`Background started FGS: Allowed ... reasonCode:SYSTEM_ALLOW_LISTED`), completed `TLSv1.3` + `UDP media path READY` + `pcAudio=Active` in **~1.2 s** (`16:48:31.788` -> `16:48:33.014`). Android 16 logged `Foreground service started from background can not have location/camera/microphone access` (`allowWiu:-1`) for background-started FGS: `pcAudio` works immediately, while `mic` uses the foreground prompt fallback if needed.
  - **PC Exit Auto-Stop (`Bye("pc_shutdown")`):** Clicking **Exit** in the Windows tray at `16:48:35.826` closed the session by `16:48:35.959` and automatically stopped `LinkService` on the phone.
  - **3-Minute Unreachable Auto-Stop:** Tile started at `16:49:06.915` with PC offline auto-stopped after `180 s` (`16:52:13`), and Android froze the cached process (`freezing 8859 com.phoneperiph` at `16:53:43`).
- **Result:** PASS *(all behaviors verified on real OnePlus 11 / OxygenOS 16 + Windows 11; `ACTIVE_TILE` stale-state bug identified and fixed)*.

---

## S9 — Minimum-Click Quick Settings Tile Activation (Mic Pre-Warm + MediaProjection Consent)
- **Hypothesis:** Launching a transparent `QuickStartActivity` via `TileService.startActivityAndCollapse(PendingIntent)` pre-warms `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE | FOREGROUND_SERVICE_TYPE_MICROPHONE` while in `TOP` foreground state and immediately chains single-use `MediaProjection` consent without opening `MainActivity` or adding a Recents card, reducing full activation to **1 tap** (`PC Audio + Mic`) or **2 taps** (`PC Audio + Mic + Phone Audio`).
- **Setup:** OnePlus 11 (`CPH2447`, Android 16 / OxygenOS 16, `targetSdk 36`) <-> Windows 11 PC (`AMT0R`, `PhonePeriph.Agent.exe`), verified via wireless ADB (`cmd statusbar click-tile`, `uiautomator dump`, `dumpsys activity services`, `dumpsys notification`, `dumpsys activity recents`, `logcat`).
- **Observed Real-Device Results:**
  - **Scenario 1 — `PC Audio + Mic` via QS Tile (1 tap):**
    - `QuickStartActivity` launched and finished transparently in `~63 ms` (`17:48:00.442` -> `17:48:00.505`), returning focus to Launcher with `isExcludeFromRecents ... res:true`.
    - `LinkService` entered `isForeground=true foregroundId=1001 types=0x00000090` (`connectedDevice|microphone`), `MicFeature` reused pre-warmed FGS (`FGS promote(microphone) already active (prewarmed)`), and streamed live non-silent audio (`fps=50`, `rms=-37.1..-46.1 dBFS`, `opus/udp`) alongside active `PcAudioFeature` (`opus/udp`, `depth=120ms`). Zero `ForegroundServiceStartNotAllowedException` or `allowWiu:-1` blocks.
  - **Scenario 2 — `PC Audio + Mic + Phone Audio` via QS Tile (2 taps):**
    - Tap 1 (`click-tile`) started `LinkService` (`connectedDevice|microphone`) and opened the system `MediaProjection` consent dialog (`Share your screen with PhonePeriph?`, `Share entire screen` preselected) directly over the current screen without opening `MainActivity`.
    - Tap 2 (`Share screen`) promoted `LinkService` to `types=0x000000B0` (`connectedDevice|microphone|mediaProjection`) and returned focus to Launcher (`QuickStartActivity` skipped in Recents). All 3 streams ran simultaneously (`Mic` `fps=50 rms=-42.7..-45.2 dBFS`, `PcAudio` `depth=40–60ms`, `PhoneAudio` `fps=50–51`, `RTT p50=10.90 ms`, `UDP drop=0`), with a single active notification (`id=1001`).
  - **Scenario 3 — `PC Audio` only (1 tap) & Tile Turn-Off (1 tap):**
    - `PC Audio` only used `DIRECT_BACKGROUND_SERVICE` (`types=0x00000010`, zero Activity) and reached `PcAudio=Active` in `150 ms` (`17:49:05.204` -> `17:49:05.354`). Tile tap stopped `LinkService` cleanly in 1 tap.
  - **Scenario 4 — `MainActivity` 1-Tap `Phone Audio` Auto-Prompt:**
    - Toggling `Phone Audio` ON while `MainActivity` was visible (`RESUMED`) automatically launched the system `MediaProjection` consent dialog (`Launching MediaProjection consent dialog (trigger=foreground_auto)`) in `~80 ms` without tapping any secondary banner.
- **Result:** PASS *(all scenarios verified live on OnePlus 11 / Android 16 via wireless ADB; unit tests `QuickStartPolicyTest` + `:protocol:test` + `:app:testDebugUnitTest` + `:app:assembleDebug` pass)*.

---

## S10 — PC-Initiated Audio Toggles & `CompanionDeviceManager` BLE Presence (Real Device)
- **Hypothesis:**
  1. `CompanionDeviceManager` (`ObservingDevicePresenceRequest.Builder().setAssociationId` on API 36) detects PC BLE presence advertisements from `PhonePeriph.Agent.exe` and wakes `PhonePeriphCompanionService` -> `LinkService` with zero phone taps.
  2. Enabling audio features from the PC starts `pcAudio` with `0` phone clicks everywhere, `mic` with `0` clicks on foreground-started sessions (`allowWiu:12`) or `1` consolidated notification tap on background-started sessions (`allowWiu:-1`), and `mic + pcAudio + phoneAudio` together cleanly via a single consolidated action notification (`id=2001`).
- **Setup:** OnePlus 11 (`CPH2447`, Android 16 / OxygenOS 16, `targetSdk 36`, `bluetooth_on=1`, `ble_scan_always_enabled=1`, `location_mode=3`) <-> Windows 11 PC (`AMT0R`, OS build `26300`, `Realtek Bluetooth Adapter` `USB\VID_0BDA&PID_4853\00E04C000001`, driver `1.9.1051.3004`, MAC `B8:1E:A4:70:0F:32`, `IsLowEnergySupported=True`, `IsPeripheralRoleSupported=True`, `IsExtendedAdvertisingSupported=False`, `MaxAdvertisementDataLength=31`), verified via wireless ADB (`192.168.0.104` <-> `192.168.0.102`).
- **Observed Real-Device Results:**
  - **Test A — CDM Association (`Link PC BLE`):**
    - Before enabling Classic Bluetooth discoverability on Windows, `CompanionAssociationActivity` returned 0 results (`Looking for a device`). Once the user temporarily checked **More Bluetooth settings -> Discovery -> Allow Bluetooth devices to find this PC** (`bthprops.cpl`), tapping `Link PC BLE` discovered `AMT0R` (`b8:1e:a4:70:0f:32`) in ~3 s via `BluetoothDeviceFilter` (`onDeviceFound() (BT) b8:1e:a4:70:0f:32 'AMT0R'`).
    - Selecting `AMT0R` created `Association{mId=5, mPackageName='com.phoneperiph', mDeviceMacAddress=b8:1e:a4:70:0f:32, mDisplayName='AMT0R', mNotifyOnDeviceNearby=true}` in `dumpsys companiondevice`, logged `Observing BLE presence (API 36+) for assocId=5`, and switched UI to `BLE Auto-Connect: Linked (AMT0R, observing)`. Afterward, the Windows discovery checkbox can be unchecked immediately without affecting the saved association.
  - **Test B — Zero-Tap PC Startup Presence Detection (Hardware/Driver Limitation Observed):**
    - Both `BluetoothLEAdvertisementPublisher` (`CompanyId=0x1337`, `"PhonePeriph"`, `UseExtendedAdvertisement=false`) and `GattServiceProvider` (`7b8f4c10-9a2e-4f3b-8c1d-5e6a7b8c9d01` + read characteristic `...9d02`, `IsDiscoverable=true`, `IsConnectable=true`) reported `Started (error=Success)` in Windows logs.
    - Across a 25 s cold-start window (`PhonePeriph.Agent.exe` started while `LinkService` was stopped and phone sat on Launcher), `dumpsys bluetooth_manager` showed `BleCompanionDeviceScanner` actively scanning (`ScanMode=LOW_POWER, callbackType=[FIRST_MATCH | LOST], BluetoothLeScanFilter [ DeviceAddress=B8:1E:A4:70:0F:32 ]`) plus foreground `LOW_LATENCY` discovery scans (`ManufacturerId=4919`, `ManufacturerId=65535`, `ServiceUuid=7b8f4c10-...`), **all recording `0 results`** (`CompanionDevice Present: <empty>`). Neither `EVENT_BLE_APPEARED` nor `EVENT_BT_CONNECTED` (verified by cycling phone Bluetooth) fired without an active Bluetooth ACL connection on this Realtek `1.9.1051.3004` adapter/driver.
    - Conclusion: Android CDM registration, API 36 presence observation (`assocId=5`, `mNotifyOnDeviceNearby=true`), and `PhonePeriphCompanionService` manifest/service wiring work as designed, while over-the-air BLE advertisement emission from this Realtek `1.9.1051.3004` controller is silently dropped in Windows/hardware; 1-tap `PhonePeriphTileService` remains the reliable instant connect path on affected PC adapters.
  - **Test C1 — PC-Initiated `All Audio ON` (`v306`) from QS-Tile Background Start (`allowWiu:-1`):**
    - Started `LinkService` via Quick Settings tile with `v305` (`all OFF`) -> `allowWiu:-1`, `types=0x00000010` (`connectedDevice`).
    - When PC connected with `Settings v=306` (`mic=true, pcAudio=true, phoneAudio=true`): `PcAudioFeature` started in **0 phone clicks** (`opus/udp 96.4 kbps`), `MicFeature` transitioned to `NeedsUserAction(START_FROM_FOREGROUND)` (`allowWiu:-1`), `PhoneAudioFeature` transitioned to `NeedsUserAction(MEDIA_PROJECTION_CONSENT)`, and `LinkService` posted **1 consolidated notification** (`id=2001`, `false|true|true|mic,phoneAudio`).
    - Activating `notification_consolidated_action` launched `QuickStartActivity` -> promoted `Mic` (`Active`, `FGS: connectedDevice|microphone`) + `MediaProjection` consent (`FGS: connectedDevice|microphone|mediaProjection`, audio-only `Playback AudioRecord`, no `VirtualDisplay`), running all 3 audio streams simultaneously (`Mic` `fps=50` `rms=-21.0..-22.3 dBFS`, `PcAudio` `fps=50` `depth=60–80ms`, `PhoneAudio` `fps=50`, `RTT ewma=11.6–12.9 ms`).
  - **Test C2 — PC-Initiated `Mic ON` (`v308`) from Foreground-Started `LinkService` (`allowWiu:12`):**
    - Restarted `LinkService` from `MainActivity` (`allowWiu:12`, `PROC_STATE_TOP`, `mic=Off`), pressed `KEYCODE_HOME` so phone sat in background on Launcher, then pushed `Settings v=308` (`mic=true`) from PC.
    - Result: `LinkService` promoted `FGS promote(microphone) SUCCEEDED path=orchestrator` -> `Mic=Active` (`50 fps`, `opus/udp 32.5 kbps`) with **0 clicks on the phone** thanks to the latched `PROC_STATE_TOP` while-in-use grant.
- **Result:** PARTIAL *(Tests A, C1, and C2 PASS; Test B's Android CDM association & `BleCompanionDeviceScanner` filter registration PASS, while over-the-air Windows BLE emission did not produce observable scan packets on Realtek `USB\VID_0BDA&PID_4853` driver `1.9.1051.3004`)*.

---

## S11 — YouTube Focus Preservation, `PhoneAudio` Reconnect Survival & `SYSTEM_ALERT_WINDOW` Overlay (Real Device)
- **Hypothesis:**
  1. Starting via QS tile over another active app (YouTube) latches `allowWiu:12` and returns directly to YouTube without dropping to Home Launcher, enabling subsequent `0-click` PC `Mic` activation.
  2. `MainActivity` `Start service` triggers consent immediately, and `PhoneAudio` (`MediaProjection`) survives both manual `Mic` toggle-off and transient PC Agent EOF disconnects with `0-click` auto-resume on reconnect.
  3. Granting `SYSTEM_ALERT_WINDOW` renders `OverlayActionPromptController` over YouTube and surfaces the `MediaProjection` prompt when PC requests `phoneAudio`.
- **Setup:** OnePlus 11 (`CPH2447`, Android 16 / OxygenOS 16, `targetSdk 36`) <-> Windows 11 PC (`AMT0R`) via wireless ADB (`adb-e0213a36-ukHMKp`).
- **Observed Real-Device Results (Tests 1–5):**
  - **Test 1 — QS Tile Start Over YouTube (`paired=true, mic=false, phoneAudio=false`):** PASS. After `QuickStartActivity` finished, `OnAppSwitchObserver: onAppExit, resuming = com.google.android.youtube` kept YouTube (`com.google.android.apps.youtube.app.watchwhile.MainActivity`) as `Recent #0` (`mHiddenTasks` hid `com.phoneperiph`), while `LinkService` latched `allowWiu:12` (`PROC_STATE_TOP`) and connected TLSv1.3.
  - **Test 2 — `0-Click` PC `Mic` Over YouTube:** PASS. With YouTube active in foreground (`mic=Off`, `allowWiu:12` from Test 1), pushing PC settings (`v=381, mic=true`) ran `FGS promote(microphone) SUCCEEDED path=orchestrator` -> `MicFeature: Starting -> Active` with `0` phone clicks and without interrupting YouTube.
  - **Test 3 — `MainActivity` Instant `Start service` Consent (All 3 Audio Toggles ON):** PASS. Tapping `Start service` opened `Share your screen with PhonePeriph?` immediately; 1 consent tap started `Mic` (`50–51 fps`, `30.9 kbps`), `PcAudio` (`50 fps`, `96.4 kbps`), and `PhoneAudio` (`50 fps`, `1.2 kbps`, `RTT ewma=14.20 ms`). Note: OxygenOS 16 transitions `MainActivity` to `STOPPED` while `MediaProjectionPermissionActivity` is shown, so notification `id=2001` appeared transiently during the system dialog and was automatically removed once consent completed (active `NotificationRecord` afterward showed only `id=1001`).
  - **Test 4 — `PhoneAudio` Survival Across `Mic` Toggle-Off & EOF Reconnect:** PASS.
    - Tapping `Stop Mic` transitioned `MicFeature: Active -> Off`, while `PhoneAudio` continued streaming `50–51 fps` and `dumpsys media_projection` kept `(com.phoneperiph, uid=10403): TYPE_SCREEN_CAPTURE`.
    - Killing `PhonePeriph.Agent.exe` (`reason=read_error:Connection reset`) stopped capture with `PhoneAudio streaming stopped (reason=session_disconnected_keep_projection, totalFrames=4724)` while `dumpsys media_projection` preserved `TYPE_SCREEN_CAPTURE`.
    - Restarting `PhonePeriph.Agent.exe` reconnected TLSv1.3 and resumed `PhoneAudioFeature: Off -> Starting -> Active` (`Playback AudioRecord started (NO VirtualDisplay)`, `50–51 fps`) with `0` phone clicks and no `NeedsUserAction(MEDIA_PROJECTION_CONSENT)`.
  - **Test 5 — `SYSTEM_ALERT_WINDOW` Overlay Prompt Over YouTube:** PASS. With `SYSTEM_ALERT_WINDOW=allow`, `LinkService` started via QS tile over YouTube (`v=387` all OFF), then starting PC Agent with `phoneAudio=true` (`v=388`) logged `OverlayPrompt: Displayed overlay action prompt (Grant Cast Consent)` followed by `ActivityTaskManager: START ... QuickStartActivity (BAL_ALLOW_ALLOWLISTED_COMPONENT (Companion App)) result code=0` (`reason=overlay_auto`), bringing `MediaProjectionPermissionActivity` directly up over YouTube. Granting consent started `PhoneAudio` (`50–51 fps`, `trigger=overlay_auto`, `TYPE_SCREEN_CAPTURE`) and returned focus to `com.google.android.youtube/.app.honeycomb.Shell$HomeActivity`.
- **Result:** PASS *(Tests 1–5 verified on OnePlus 11 / Android 16 via wireless ADB)*.
