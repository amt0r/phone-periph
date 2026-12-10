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
- **Hypothesis:** 
- **Setup:** 
- **Procedure:** 
- **Result:** 
- **Numbers:** 
- **Notes:** 
- **Fallback:** 

## S2 — VB-Cable as mic in Discord/Teams
- **Hypothesis:** 
- **Setup:** 
- **Procedure:** 
- **Result:** 
- **Numbers:** 
- **Notes:** 
- **Fallback:** 

## S3 — AudioPlaybackCapture audio-only, lock-screen behavior, which apps are captured
- **Hypothesis:** 
- **Setup:** 
- **Procedure:** 
- **Result:** 
- **Numbers:** 
- **Notes:** 
- **Fallback:** 

## S4 — Process loopback with exclusion on this Windows build
- **Hypothesis:** 
- **Setup:** 
- **Procedure:** 
- **Result:** 
- **Numbers:** 
- **Notes:** 
- **Fallback:** 

## S5 — USB tethering auto-detection on OnePlus
- **Hypothesis:** Enabling USB tethering on OnePlus 11 creates a `rndis0` / `ncm*` IPv4 interface visible in `NetworkInterfaceEnumerator` and reachable from Windows 11.
- **Setup:** OnePlus 11 (`CPH2447`, Android 16 / OxygenOS 16) connected via USB to Windows 11 PC (`tun0` / `vgate0` VPN interfaces active on phone).
- **Procedure:** Attempted to toggle USB tethering on in Android Settings while testing Stage 3 link.
- **Result:** FAIL *(device OS refused to enable USB tethering)*
- **Numbers:** N/A
- **Notes:** Phone displayed `"failed to turn on usb tethering"`. Local interfaces observed on phone via **Refresh IPs**: `tun0=172.31.226.250`, `vgate0=172.30.226.250`, `wlan0=192.168.0.104`, `rmnet_data2=10.157.179.249`.
- **Fallback:** Use LAN Wi-Fi (`wlan0`) for MVP; retry USB tethering later with VPN (`tun0`/`vgate0`) disabled, USB debugging/data cable verified, and Windows RNDIS driver checked in Device Manager.

## S6 — Latency and clock drift Wi-Fi vs USB
- **Hypothesis:** TCP link over LAN Wi-Fi (`wlan0`) achieves stable low-jitter RTT suitable for audio/HID prototyping, while USB tethering can be compared once enabled.
- **Setup:** OnePlus 11 (`CPH2447`, `wlan0=192.168.0.104`) <-> Windows 11 PC (`PhonePeriph.Agent.exe`) over LAN Wi-Fi, 1 s Ping/Pong, 60 s sliding window.
- **Procedure:** Connected PC `ConnectionManager` to `192.168.0.104:47800`, observed 5 s RTT logs on both sides over 60+ seconds.
- **Result:** PARTIAL *(Wi-Fi PASS; USB tethering pending S5)*
- **Numbers:**
  - **PC (`ProtocolSession`):** `n=60`, `last=13.10–25.91 ms`, `ewma=21.33–49.54 ms`, `p50=18.21–22.08 ms`, `p95=65.09–97.41 ms`.
  - **Phone (`ProtocolSession`):** `n=29..39`, `last=16.50–20.22 ms`, `ewma=24.84–37.95 ms`, `p50=18.90–19.64 ms`, `p95=71.95 ms`.
- **Notes:** Wi-Fi median RTT is ~19–22 ms with occasional ~72–97 ms p95 spikes.
- **Fallback:** Continue over Wi-Fi (`wlan0`); tune jitter buffer for ~20 ms p50 / ~97 ms p95 until USB tethering (S5) is resolved.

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
