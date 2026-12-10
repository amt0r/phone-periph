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
- **Hypothesis:** 
- **Setup:** 
- **Procedure:** 
- **Result:** 
- **Numbers:** 
- **Notes:** 
- **Fallback:** 

## S6 — Latency and clock drift Wi-Fi vs USB
- **Hypothesis:** 
- **Setup:** 
- **Procedure:** 
- **Result:** 
- **Numbers:** 
- **Notes:** 
- **Fallback:** 

## S7 — OxygenOS background killing and post-reboot behavior
- **Hypothesis:** `LinkService` started with base foreground service type `connectedDevice` (plus `WIFI_MODE_FULL_LOW_LATENCY` and `PARTIAL_WAKE_LOCK`) stays alive across screen-off on OnePlus 11 / OxygenOS 16 once background activity is allowed, and `BootReceiver` can start `LinkService` on `BOOT_COMPLETED` because `connectedDevice` is exempt from Android 15/16 boot-start FGS blocks when `CHANGE_WIFI_MULTICAST_STATE` is declared.
- **Setup:** OnePlus 11 (`CPH2447`), Android 16 (API 36), OxygenOS `CPH2447_16.0.5.1302(EX01)`, `compileSdk = 36.1`, `targetSdk = 36`, `minSdk = 29`.
- **Procedure:**
  1. Installed debug APK via ADB and launched `MainActivity`; verified `EchoFeature` registered via Hilt `@IntoMap` multibinding (`[echo]`).
  2. Started `LinkService` from UI; inspected `dumpsys activity services com.phoneperiph`, `dumpsys wifi`, and `dumpsys power`.
  3. Entered `host` (`192.168.1.50`) and `secret` (`mvp-secret-123`), ran `adb shell am force-stop com.phoneperiph`, relaunched `MainActivity`, and checked Room persistence.
  4. Inspected OxygenOS Settings via `ACTION_APPLICATION_DETAILS_SETTINGS` and `uiautomator dump` to verify exact menu labels.
  5. Attempted `adb shell am broadcast -a android.intent.action.BOOT_COMPLETED -n com.phoneperiph/.service.BootReceiver`.
- **Result:** PARTIAL *(core service, locks, FGS type, and Room persistence verified on device; 10-minute screen-off endurance and real post-reboot `BOOT_COMPLETED` require manual human check because wireless ADB disconnects on reboot and shell `uid=2000` cannot forge protected `BOOT_COMPLETED`)*
- **Numbers / Observed Outputs:**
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
