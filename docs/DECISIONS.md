# Architectural & Technical Decisions — PhonePeriph

<!-- Record non-obvious API findings, library versions (with official doc links), and scope/assumption decisions here. -->

## Stage 1 — Wire Protocol

### D1. Repository Module Placement (`Phone/` + `android/protocol` and `windows/`)
- **Decision:** Keep the pure JVM Kotlin module at `android/protocol/` (zero Android dependencies) and include it in the existing Android Studio Gradle root `Phone/settings.gradle.kts` via `project(":protocol").projectDir = file("../android/protocol")`, with `:app` depending on `project(":protocol")`. Host the .NET 8 solution and protocol library under `windows/PhonePeriph.sln`, `windows/Protocol/`, and `windows/Protocol.Tests/`.
- **Rationale:** Preserves the Stage 0 Android Studio project in `Phone/` without breaking IDE sync while placing the protocol modules at the exact paths (`android/protocol`, `windows/Protocol`) expected across stages.

### D2. `kotlinx.serialization` Version Compatibility with Kotlin `2.2.10`
- **Decision:** Use `org.jetbrains.kotlin.plugin.serialization` `2.2.10` with `org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0`.
- **Source:** [Kotlin/kotlinx.serialization Releases](https://github.com/Kotlin/kotlinx.serialization/releases) — `kotlinx.serialization` `1.9.0` requires Kotlin `2.2+`.

### D3. `.NET 8` `System.Text.Json` Polymorphic Discriminator (`"t"`) Position
- **Decision:** Implement a custom `ControlMessageJsonConverter : JsonConverter<ControlMessage>` in `windows/Protocol/ControlMessage.cs` instead of `[JsonPolymorphic(TypeDiscriminatorPropertyName = "t")]`.
- **Finding & Source:** Per [Microsoft Learn — System.Text.Json Polymorphism](https://learn.microsoft.com/en-us/dotnet/standard/serialization/system-text-json/polymorphism), `AllowOutOfOrderMetadataProperties` was added in **.NET 9**. On `.NET 8` (`net8.0`), `[JsonPolymorphic]` fails if the discriminator is not the very first JSON property. Using a custom `JsonConverter<ControlMessage>` allows `"t"` to appear anywhere in the JSON object, ignores unknown fields, and maps unrecognized `"t"` values to `ControlMessage.Unknown`.

### D4. Mutual Authentication (`v1`) Transcript & Future `v2` Hardening
- **Decision:** Implement the exact `v1` proof formula `HMAC-SHA256(secret, "phoneperiph-v1" || nonceA || nonceB || deviceIdA || deviceIdB)` with constant-time comparison (`MessageDigest.isEqual` on JVM, `CryptographicOperations.FixedTimeEquals` on .NET 8).
- **Note:** Because `v1` uses a single symmetric transcript MAC without a role separator byte, both `A` and `B` compute the identical 32-byte tag for a given `(nonceA, nonceB, deviceIdA, deviceIdB)`. Adding an explicit prover role tag (`"A"` / `"B"`) is deferred to a future `v2` protocol revision.

### D5. Framing & Payload Conventions
- **Decision:**
  - `kind = 0` for all `v1` channels (`0..5`); unknown `kind` values on known channels are ignored (non-fatal).
  - Unknown `"t"` control types decode to `ControlMessage.Unknown(type)` and are ignored by session handlers rather than failing.
  - Keyboard `op = 2` (`keyDown`) and `op = 3` (`keyUp`) carry 16-bit little-endian Windows Virtual-Key codes (`VK_*`); unknown `op` codes decode to `KeyboardEvent.Unknown` and are ignored.
  - `Frame.timestampUs` uses bit-exact 64-bit little-endian wire encoding (`Long` on JVM, `ulong` on .NET 8).

---

## Stage 2A — Android Skeleton

### D6. Android App Location & Package (`Phone/app`, `com.phoneperiph`)
- **Decision:** Per D1, keep `:app` in `Phone/app/` under the `Phone/` Gradle root depending on `project(":protocol")` (`android/protocol/`), and rename the app namespace/applicationId from the Stage 0 template `com.example.phoneperiph` to `com.phoneperiph`.
- **Rationale:** Matches `com.phoneperiph.protocol`, avoids duplicating Gradle roots, and keeps Android Studio IDE sync intact.

### D7. Gradle Version Catalog & `compileSdk 36` Compatibility (AGP `9.4.1`)
- **Decision:** Use `compileSdk { version = release(36) { minorApiLevel = 1 } }` (matching installed `android-36.1`), `targetSdk = 36`, `minSdk = 29`, with:
  - **Hilt:** `2.60.1` ([Google Dagger Releases](https://github.com/google/dagger/releases)) — avoids the `ComponentTreeDeps` packaging bug in Hilt `2.59` with AGP 9 built-in Kotlin.
  - **KSP:** `2.3.15` ([Google KSP Releases](https://github.com/google/ksp/releases)) — standalone KSP 2.3+ compatible with AGP `9.4.1` built-in Kotlin (`2.2.10`).
  - **Room:** `2.8.5` ([AndroidX Room Releases](https://developer.android.com/jetpack/androidx/releases/room)) via KSP (`exportSchema = true` to `Phone/app/schemas/`).
  - **Coroutines:** `1.11.0` ([kotlinx.coroutines Releases](https://github.com/Kotlin/kotlinx.coroutines/releases)).
  - **AndroidX Core / Lifecycle / Activity-Compose:** `core-ktx` `1.18.0`, `lifecycle-*` `2.10.0`, `activity-compose` `1.12.4` (the Stage 0 template versions `1.19.1` / `2.11.1` / `1.13.0` fail `checkDebugAarMetadata` under `compileSdk 36` because they require `compileSdk 37`).

### D8. Foreground Service Type (`connectedDevice` Base Type)
- **Decision:** Declare `android:foregroundServiceType="connectedDevice|microphone|mediaProjection"` on `LinkService` in `AndroidManifest.xml`, and start it via `ServiceCompat.startForeground(..., ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)` using the `connectedDevice` base type only.
- **Finding & Source:** Per [Android FGS Types](https://developer.android.com/develop/background-work/services/fgs/service-types) and [FGS Background Start Restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start), `dataSync` is time-limited since Android 15 and blocked from `BOOT_COMPLETED`. `connectedDevice` is designed for external peripherals, satisfies its manifest prerequisite via `CHANGE_WIFI_MULTICAST_STATE` + `FOREGROUND_SERVICE_CONNECTED_DEVICE` without requiring dangerous runtime permissions at start, and is exempt from the Android 15/16 `BOOT_COMPLETED` FGS block.

### D9. `WifiLock` & `WakeLock` Policy
- **Decision:** Acquire `WifiManager.WIFI_MODE_FULL_LOW_LATENCY` and `PowerManager.PARTIAL_WAKE_LOCK` only while at least one `Feature` in `FeatureRegistry` is `Starting` or `Active`, releasing both when idle.
- **Finding & Source:** Per [Android WifiManager](https://developer.android.com/reference/android/net/wifi/WifiManager#WIFI_MODE_FULL_LOW_LATENCY), `WIFI_MODE_FULL_HIGH_PERF` was deprecated in API 34 and mapped to `WIFI_MODE_FULL_LOW_LATENCY`. Verified on OnePlus 11 (`CPH2447`, Android 16): `dumpsys wifi` records `WifiLock{PhonePeriph:WifiLowLatencyLock type=4}` with `is_low_latency_activated=true`.

### D10. Plain-Text Secret Storage (MVP)
- **Decision:** Store `PairedDevice.secret` as plain text in Room (`phoneperiph.db`) for MVP.
- **Rationale:** Acceptable for Stage 2A local-network spike; migrating to Android Keystore / encrypted storage is deferred to hardening.

---

## Stage 2B — Windows Skeleton (`windows/PcAgent.sln`)

### D11. Windows Solution Layout (`PcAgent.sln`)
- **Decision:** Add `windows/PcAgent.sln` containing `Protocol` (`PhonePeriph.Protocol`), `Protocol.Tests` (`PhonePeriph.Protocol.Tests`), `Agent` (`PhonePeriph.Agent`, WinForms `net8.0-windows`), and `Agent.Tests` (`PhonePeriph.Agent.Tests`). Keep `windows/PhonePeriph.sln` intact for Stage 1 compatibility.
- **Rationale:** Matches the Stage 2B specification while preserving Stage 1 solution references.

### D12. Synchronous `[STAThread]` Main with `Microsoft.Extensions.Hosting`
- **Decision:** Keep `Program.Main` synchronous with `[STAThread]`, calling `host.Start()`, `Application.Run(trayContext)`, and `host.StopAsync().GetAwaiter().GetResult()` in `finally`.
- **Rationale:** WinForms (`NotifyIcon`, `Clipboard.SetText`, `Form`) requires an STA thread; an `async Task Main` can resume on an MTA threadpool thread after `await`, breaking WinForms/OLE clipboard calls.

### D13. Single-Instance Mutex & First-Run Secret Visibility
- **Decision:** Guard startup with `Local\PhonePeriph.PcAgent.SingleInstance` `Mutex`. Generate the 32-byte Base64 `secret` only when `config.json` lacks one, exposing `FirstRunSecret` in `AgentConfigStore` for that first-run session only so `LogForm` displays it with a `Copy` button once.
- **Rationale:** Ensures second launches exit immediately without disturbing the running tray instance, and prevents re-exposing the secret in the UI on subsequent runs.

---

## Stage 3 — The Link

### D14. Android 16 Local Network Access Rules (`ACCESS_LOCAL_NETWORK`)
- **Finding & Source:** Per [Android Developer Docs — Local Network Protections](https://developer.android.com/privacy-and-security/local-network-permission), **Android 16 (API 36)** introduced Local Network Protections as an **opt-in** compatibility change (`adb shell am compat enable RESTRICT_LOCAL_NETWORK com.phoneperiph`). Apps targeting Android 16 (`targetSdk = 36`) retain implicit LAN/USB-tether socket access via `INTERNET` without a runtime prompt. Mandatory enforcement of `android.permission.ACCESS_LOCAL_NETWORK` (under Nearby Devices) begins in **Android 17 (API 37)**.
- **Impact:** If the PC cannot reach `0.0.0.0:47800` on Android 16, it is not blocked by `ACCESS_LOCAL_NETWORK` unless `RESTRICT_LOCAL_NETWORK` was manually enabled via `am compat`; check Windows Firewall, USB tethering IP/subnet, or AP isolation on Wi-Fi.

### D15. TCP Socket Options, Write Timeouts & Authenticated Session Replacement
- **Decision:** Both `TcpTransport` implementations set `TCP_NODELAY` (`NoDelay = true`) and `SO_KEEPALIVE` (`KeepAlive = true`). Because `java.net.Socket.setSoTimeout` only applies to reads, Android `TcpTransport` enforces the 5 s write timeout via coroutine `withTimeout` + closing the socket on stall.
- **Session Replacement:** `LinkService` (port `47800`, `0.0.0.0`) only replaces the active authenticated `ProtocolSession` *after* a newly accepted connection completes mutual authentication (`AuthOk` sent and received), preventing unauthenticated clients from dropping an active session. Failed auth attempts are rate-limited per remote IP (`AuthRateLimiter`: 3 failures / 60 s -> 15 s block).

### D16. Priority Outbound Queuing
- **Decision:** Both `ProtocolSession` implementations route `control` (`0`), `mouse` (`4`), and `keyboard` (`5`) frames through a high-priority outbound channel drained strictly before the normal-priority channel (`mic` `1`, `pcAudio` `2`, `phoneAudio` `3`).

### D17. `config.json` Base64 Secret Escaping (`\u002B`)
- **Finding:** `System.Text.Json` with default `JavaScriptEncoder.Default` escapes `+` in Base64 strings as `\u002B` when writing `config.json`. Copying directly from `config.json` requires replacing `\u002B` with `+`, whereas the **Copy** button in `LogForm` copies the raw unescaped Base64 string.
- **Follow-up:** Switch `AgentConfigStore.JsonOptions` to `JavaScriptEncoder.UnsafeRelaxedJsonEscaping` in the next build so `config.json` writes `+` literally.

---

## Stage 4 — Microphone (Phone -> PC Virtual Mic)

### D18. `NAudio 2.2.1` WASAPI Shared Mode + `BufferedWaveProvider` (`VbCableSink`)
- **Decision:** Add `NAudio` `2.2.1` ([NuGet NAudio 2.2.1](https://www.nuget.org/packages/NAudio/2.2.1)) to `PhonePeriph.Agent.csproj` (`net8.0-windows`). `VbCableSink` enumerates active WASAPI render endpoints (`DataFlow.Render`) matching `virtualMicDeviceName` (`"CABLE Input"` default) and opens `WasapiOut` in `AudioClientShareMode.Shared` (`useEventSync = true`, `latency = 40` ms) backed by a `BufferedWaveProvider` (`ReadFully = true`, `DiscardOnBufferOverflow = true`).
- **Rationale:** `WasapiOut` in shared mode automatically handles PCM format conversion (e.g., `48000 Hz` mono PCM16 from the phone to the VB-Cable device mix format) without manual resamplers or kernel drivers. `WavFileSink` (`WaveFileWriter`) provides an independent disk-verification sink when `useWavFileSink = true`.

### D19. Android 16 `FOREGROUND_SERVICE_TYPE_MICROPHONE` Promotion & Notification Fallback
- **Decision:** `LinkService` starts with `connectedDevice` base type and promotes to `connectedDevice | microphone` when `MicFeature` starts (`ServiceCompat.startForeground`). Two start paths are wired:
  - **(a) Activity button:** `MainActivity` **"Start Mic"** sends `ACTION_START_MIC` (`reason = "activity_button"`).
  - **(b) Notification action (background + screen off):** Notification action **"Mic BG"** sends `PendingIntent.getForegroundService(..., ACTION_START_MIC, reason = "notification_bg")`. If `startForeground(..., microphone)` throws (`ForegroundServiceStartNotAllowedException` / `SecurityException`), `LinkService` logs the exact exception and falls back to `MicTrampolineActivity` (translucent trampoline activity launched from **"Mic Tramp"** `PendingIntent.getActivity(...)`).
- **Source:** [Android FGS While-in-Use Restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) — `microphone` is a while-in-use FGS type requiring `RECORD_AUDIO` and a valid foreground/notification exemption.

### D20. `AgentConfigStore` JSON Escaping Fix
- **Decision:** Updated `AgentConfigStore.JsonOptions` to `JavaScriptEncoder.UnsafeRelaxedJsonEscaping` (resolving D17 so `+` in Base64 secrets is written literally to `config.json`).

### D21. Wi-Fi Audio Bufferbloat, Windows Timer Resolution & Stop-Drain Guard
- **Decision:**
  - Cap TCP socket `SendBufferSize` / `ReceiveBufferSize` to `32 KB` on both peers, set `trafficClass = 0xB8` (DSCP EF / WMM `AC_VO`) on Android, and bound `ProtocolSession.normalPriorityQueue` to `32` frames (`BufferOverflow.DROP_OLDEST`).
  - Pre-open `VbCableSink` in `MicFeature.StartAsync` (keeping it open for the session), use `winmm.dll` `timeBeginPeriod(1)` / `timeEndPeriod(1)` around Windows `PeriodicTimer(20 ms)`, and apply a `500 ms` post-stop drain suppression window in `RequestStopMicAsync` so in-flight TCP frames do not re-trigger `_streamActive`.
- **Rationale:** Real-device testing showed default kernel TCP buffers + `256`-frame app queue caused `15–45 s` RTT bufferbloat and bursty `overruns`/`underruns`, while un-quantized `PeriodicTimer(20 ms)` ticked at `15.6/31.2 ms`. Fixing all three dropped active-stream Wi-Fi RTT `p50` to `~18–22 ms` with clean Discord audio.

---

## Stage 5 — PC Audio -> Phone Speaker

### D22. `ILoopbackSource` + `WasapiLoopbackSource` (`NAudio` + `IMMNotificationClient`)
- **Decision:** Abstract PC loopback capture behind `ILoopbackSource`, with `WasapiLoopbackSource` as the Stage 5 implementation using `NAudio.Wave.WasapiLoopbackCapture` on `DataFlow.Render` (`Role.Multimedia`), `BufferedWaveProvider` + `ToSampleProvider()` + `MonoToStereoSampleProvider` / `MultiplexingSampleProvider` + `WdlResamplingSampleProvider(48000)` + `SampleToWaveProvider16` to emit exact 20 ms (`3840`-byte) 48 kHz stereo PCM16 LE frames regardless of the endpoint mix format.
- **Device Change Handling:** Register `IMMNotificationClient` via `MMDeviceEnumerator.RegisterEndpointNotificationCallback` (keeping a strong reference for the capture lifetime). `OnDefaultDeviceChanged`, `OnDeviceRemoved`, and `OnDeviceStateChanged` (`Unplugged`/`Disabled`/`NotPresent`) dispatch serialized async re-initialization onto the new default render endpoint and log the transition.
- **Gap Cadence:** Because WASAPI loopback emits zero bytes when no audio is playing on Windows, `PcAudioFeature` drives a `timeBeginPeriod(1)`-quantized `PeriodicTimer(20 ms)` loop that emits a `FlagGapOrSilence` (`0x0001`, empty payload) frame whenever the loopback queue has no audio frame, keeping the phone jitter buffer from oscillating.
- **Sources:** [NAudio WasapiLoopbackCapture](https://github.com/naudio/NAudio/blob/master/Docs/WasapiLoopbackCapture.md), [Microsoft Learn — IMMNotificationClient](https://learn.microsoft.com/en-us/windows/win32/api/mmdeviceapi/nn-mmdeviceapi-immnotificationclient).

### D23. Android `AudioTrack` Low-Latency Playback & Drift Control
- **Decision:** `PcAudioFeature` uses `AudioTrack.Builder` with `USAGE_MEDIA`, `CONTENT_TYPE_MUSIC`, `MODE_STREAM`, `PERFORMANCE_MODE_LOW_LATENCY`, `48000 Hz` stereo `ENCODING_PCM_16BIT`, and `AudioTrack.WRITE_BLOCKING` on a dedicated `THREAD_PRIORITY_AUDIO` thread. It does **not** request audio focus so playback volume tracks the phone's media volume.
- **Jitter & Drift Control (`PcAudioJitterBuffer`):** Target `60 ms` (3 frames), max `250 ms` (12 frames = `240 ms`), underrun => silence + re-prime, overflow => drop oldest. If depth stays `> target + 40 ms` (`> 100 ms`) for `2 s`, drops one frame; if depth stays `< target - 30 ms` (`< 30 ms`) for `2 s`, repeats one frame. Logs depth, underruns, drops, and estimated drift `ppm` every second.
- **Source:** [Android Developer Docs — AudioTrack.Builder](https://developer.android.com/reference/android/media/AudioTrack.Builder).

---

## Stage 6 — Phone Audio -> PC + Loop Prevention

### D24. Android `MediaProjectionCaptureBackend` (Audio-Only, No `VirtualDisplay`)
- **Decision:** Implement `MediaProjectionCaptureBackend : AudioCaptureBackend` (`id = "media_projection"`) using `MediaProjectionManager.createScreenCaptureIntent()` -> `LinkService` promotion to `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` -> `getMediaProjection()` -> mandatory `MediaProjection.Callback` registration -> `AudioPlaybackCaptureConfiguration.Builder(projection)` with `USAGE_MEDIA`, `USAGE_GAME`, `USAGE_UNKNOWN`, and `excludeUid(Process.myUid())` -> `AudioRecord` at `48000 Hz` stereo PCM16 in 20 ms (`3840`-byte) frames on channel 3. No `VirtualDisplay` or video is created.
- **Consent Flow & Android 16 BAL Restriction:** When no valid `MediaProjection` exists, `PhoneAudioFeature` transitions to `FeatureState.NeedsUserAction("MEDIA_PROJECTION_CONSENT")`, emits a consent request on `consentRequests`, and notifies the PC (`state="needs_user_action"`, `detail="MEDIA_PROJECTION_CONSENT"`). On Android 14–16, Background Activity Launch (BAL) restrictions prevent a background service from directly opening the system consent dialog: PC-initiated `StartFeature("phoneAudio")` automatically opens the consent dialog when `MainActivity` is visible in the foreground, whereas when backgrounded `LinkService` updates its notification with `"Phone Audio requested • Tap 'Cast Audio'"` so the user can trigger the consent dialog via the **Cast Audio** notification action (or the **Grant & Cast Phone Audio** button in the app). On Android 14+ (API 34+), `MainActivity` uses `MediaProjectionConfig.createConfigForDefaultDisplay()` so the system dialog defaults to sharing all device audio (entire screen) rather than a single app.
- **OxygenOS 16 Recents Behavior:** Swiping an unlocked PhonePeriph card out of Recents terminates the process (`Bye: service_stopped`); `LinkService` restarts via `START_STICKY` (causing the notification to briefly disappear and reappear), but the single-use `MediaProjection` token is invalidated by Android and must be re-granted. Locking the app card in Recents prevents process termination.
- **Sources:** [Android AudioPlaybackCapture](https://developer.android.com/media/grow/audio-playback-capture), [Android MediaProjection](https://developer.android.com/media/grow/media-projection), [Android MediaProjectionConfig](https://developer.android.com/reference/android/media/projection/MediaProjectionConfig), [Android Restrictions on Starting Activities from the Background](https://developer.android.com/guide/components/activities/background-starts).

### D25. Windows `ProcessExcludingLoopback` (`VAD\Process_Loopback`) & Automatic Loop Prevention
- **Decision:** Implement `ProcessExcludingLoopback : ILoopbackSource` via P/Invoke to `mmdevapi.dll` `ActivateAudioInterfaceAsync` with device path `"VAD\\Process_Loopback"`, `AUDIOCLIENT_ACTIVATION_PARAMS` (`AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK`, `PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE`, `TargetProcessId = Environment.ProcessId`), `IAgileObject` completion handler, and `IAudioClient.Initialize` with `AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY` at `48000 Hz / 2 ch / PCM16`.
- **Automatic Switching & Output Device Changes:** `PhoneAudioFeature` plays channel 3 through `WasapiDefaultRenderSink` (`WasapiOut` shared mode on the default render endpoint) using `AudioJitterBuffer` (`60 ms` target / `200 ms` max) and calls `PcAudioFeature.SetExcludeSelfProcessAsync(true/false)` so `PcAudioFeature` automatically hot-swaps to `ProcessExcludingLoopback` whenever `PhoneAudioFeature` is active, preventing any feedback loop when both audio directions run simultaneously. `WasapiDefaultRenderSink` registers an `IMMNotificationClient` (plus `PlaybackStopped` error recovery) so disconnecting/reconnecting Bluetooth headphones (e.g. `Galaxy Buds4 Pro` <-> `Speakers (Realtek(R) Audio)`) seamlessly re-opens playback on the new default render endpoint without dropping the stream.
- **Source:** [Microsoft Learn — Application Loopback Capture (`AUDIOCLIENT_ACTIVATION_PARAMS`)](https://learn.microsoft.com/en-us/windows/win32/api/audioclientactivationparams/ns-audioclientactivationparams-audioclient_activation_params).

### D26. Deferred Scope Note — Zero-Config Auto-Connect on PC Boot (Post-Stage 6)
- **Note:** Currently `PhonePeriph.Agent.exe` supports Windows **Autostart** (`HKCU\...\Run`) and connects outbound to the configured `phoneHost:47800` while `LinkService` listens on `:47800` (auto-started on phone reboot via `BootReceiver`). Automatic zero-config discovery/connection when the PC boots without manually editing `phoneHost` (via LAN/USB mDNS or UDP discovery `_phoneperiph._tcp`, and optional reverse/phone-initiated reconnect) is out of Stage 6 scope and deferred to a later stage.

---

## Stage 7 — Automatic Endpoint Discovery & Transport Switching

### D27. Windows mDNS Library (`Zeroconf 3.7.16`)
- **Decision:** Add NuGet package `Zeroconf` `3.7.16` ([NuGet Zeroconf 3.7.16](https://www.nuget.org/packages/Zeroconf/3.7.16), [Novotnyllc/Zeroconf](https://github.com/novotnyllc/Zeroconf)) to `PhonePeriph.Agent.csproj` (`net8.0-windows`) for `MdnsResolver` (`_phoneperiph._tcp.local.`).
- **Finding:** In `Zeroconf 3.7.16`, `IService.Properties` is typed as `IReadOnlyList<IReadOnlyDictionary<string, string>>` (one dictionary per TXT block), so `MdnsResolver` iterates all dictionaries in `service.Properties` case-insensitively to extract `deviceId`.

### D28. Staggered Parallel Resolver Racing & Seamless Higher-Priority Migration
- **Decision:** `ConnectionManager` runs all registered `IEndpointResolver` implementations in parallel with staggered starts:
  1. `UsbTetherResolver` (`Priority = 1`, `StartDelay = 0 ms`) — enumerates `Up` non-loopback interfaces matching configurable `usbInterfacePatterns` (`["RNDIS", "Remote NDIS", "Android", "USB Ethernet"]`), extracts IPv4 gateway addresses, and probes port `47800` with a `300 ms` timeout.
  2. `LastKnownResolver` (`Priority = 2`, `StartDelay = 500 ms`) — reads `lastKnownHost:lastKnownPort` (and optional `phoneHost` fallback) from `config.json`.
  3. `MdnsResolver` (`Priority = 3`, `StartDelay = 500 ms`) — queries `_phoneperiph._tcp.local.` and extracts `deviceId` from TXT records.
- **First-Auth-Wins & Migration:** The first endpoint that completes mutual authentication wins and cancels competing dial attempts. While connected on a lower-priority endpoint (`Priority > 1`), `ConnectionManager` monitors `SystemNetworkChangeMonitor` (`NetworkChange.NetworkAddressChanged` / `NetworkAvailabilityChanged`, debounced 300 ms) plus a 3 s lightweight higher-priority probe. When a higher-priority endpoint authenticates, `FeatureRegistry.MigrateAllAsync` swaps the active `ISession` inside `MicFeature`, `PcAudioFeature`, and `PhoneAudioFeature` without closing audio sinks/loopback sources or dropping `MediaProjection` consent, then sends `Bye("migrated_to_higher_priority")` on the old session.
- **Read Idle Timeout:** Both `ProtocolSession` implementations enforce a 4 s read-idle check (`ping_timeout`) in their 1 s ping loop so silent cable unplugs or Wi-Fi roams close stale sockets promptly instead of waiting for TCP keepalive (~2 hours on Windows).

### D29. Android `NsdManager` Registration & `ConnectivityManager.NetworkCallback`
- **Decision:** `NsdAdvertiser` registers `_phoneperiph._tcp` with TXT attributes `deviceId` and `v=1` via `NsdManager.registerService` (`PROTOCOL_DNS_SD`) whenever `LinkService` runs, using debounced (500 ms) unregister-then-reregister with a fresh `RegistrationListener` instance whenever `ConnectivityManager.NetworkCallback` (`NetworkRequest.Builder().build()` without `NET_CAPABILITY_INTERNET` filter so local/tether links are observed) or `android.net.conn.TETHER_STATE_CHANGED` fires.
- **Seamless Handover on Android:** In `LinkService.handleInboundConnection`, when replacing an existing authenticated session, `featureRegistry.startAll(candidateSession)` re-attaches `MicFeature`, `PcAudioFeature`, and `PhoneAudioFeature` to the new session *before* closing the old session (`replaced_by_new_session`), preserving active `AudioTrack`, `AudioRecord`, and `MediaProjection` without calling `featureRegistry.stopAll()`.
- **Sources:** [Android NsdManager](https://developer.android.com/reference/android/net/nsd/NsdManager), [Android NsdServiceInfo.setAttribute](https://developer.android.com/reference/android/net/nsd/NsdServiceInfo#setAttribute(java.lang.String,%20java.lang.String)), [Android ConnectivityManager.NetworkCallback](https://developer.android.com/reference/android/net/ConnectivityManager.NetworkCallback).

---

## Stage 8 — Shared Settings & Feature Orchestration

### D30. Shared Settings Schema, Unknown-Field Preservation & Room Row Separation
- **Decision:** Model the shared configuration in `SettingsSync.kt` / `SettingsSync.cs` as `SettingsDocument(version, updatedBy, contentDoc)` serialized in storage as `{ version, updatedBy, features: { mic: {enabled, source, gain}, pcAudio: {enabled}, phoneAudio: {enabled} }, mouse: {sensitivity, deadzone}, keyboard: {} }` and on the wire as `ControlMessage.Settings(version, updatedBy, doc)`. Every mutation (`localEdit`) and normalization preserves unknown keys at all nesting levels (root, `features`, each feature object, `mouse`, and `keyboard`), and `AgentConfigStore` transparently unwraps legacy Stage 2B–7 `{ version, doc }` sections on load.
- **Room Schema Compatibility:** Store the shared `SettingsDocument` in `AppSettingsEntity(id = 2)` (`RoomSettingsStore.SHARED_SETTINGS_ROW_ID = 2`) while keeping `LocalAppConfig` at `id = 1`, preserving `PhonePeriphDatabase` at schema version `1` with zero destructive migration on existing paired devices.

### D31. Deterministic Sync Rule (`version` + `updatedBy`) & Canonical Content Equality
- **Decision:** Both peers exchange `ControlMessage.Settings` immediately after `AuthOk` and upon every local edit (`version++`, `updatedBy = localDeviceId`). `SettingsSync.merge(local, remote)` resolves conflicts deterministically: higher `version` wins; on equal `version`, `SettingsSync.contentEquals` compares JSON objects order-insensitively and numbers numerically (`1 == 1.0`, returning `NO_CHANGE` if equal); if content differs, the lexicographically larger `updatedBy` (`compareTo` / `String.CompareOrdinal`) wins.

### D32. Post-`AuthOk` Handshake Gate & Pre-Subscriber Control Frame Buffering
- **Decision:** In both `ProtocolSession` implementations, receiving `ControlMessage.AuthOk` awaits `postAuthReady` (completed immediately after setting `SessionState.Authenticated`) before processing subsequent frames in the same TCP read buffer, preventing a back-to-back `Settings` frame from tripping the pre-auth rejection guard. Additionally, post-auth `Channels.CONTROL` frames arriving before `FeatureOrchestrator` subscribes are buffered (up to 64 frames) and replayed cleanly on first subscription.

### D33. Centralized `FeatureOrchestrator` (`desired = enabled && connected`) & `NeedsUserAction` Notification
- **Decision:** Replace per-feature `StartFeature`/`StopFeature` control loops with a symmetric `FeatureOrchestrator` on both Android and Windows. `FeatureOrchestrator` reconciles `desired = enabled && connected` for `mic`, `pcAudio`, and `phoneAudio`, starts/stops features, migrates active streams seamlessly on transport handover, and reports every local `FeatureState` transition (`Off`, `Starting`, `Active`, `NeedsUserAction(PERMISSION | MEDIA_PROJECTION_CONSENT | START_FROM_FOREGROUND)`, `Error`) to the peer.
- **Android High-Priority Action Notification:** `LinkService` creates notification channel `phoneperiph_user_action` (`NotificationManager.IMPORTANCE_HIGH`) and posts an actionable notification (`Grant Permission`, `Grant Cast Consent`, or `Start from Foreground`) whenever a managed feature enters `NeedsUserAction`, mirroring the exact same action button in `MainActivity`.

---

## Stage 9 — Air Mouse & Keyboard (Screen-Lifecycle Auto-Start)

### D34. Android `HIGH_SAMPLING_RATE_SENSORS` & Gyroscope Integration
- **Decision:** Request `android.permission.HIGH_SAMPLING_RATE_SENSORS` (already declared in `AndroidManifest.xml`), register `Sensor.TYPE_GYROSCOPE` (fallback `TYPE_GYROSCOPE_UNCALIBRATED`) on a dedicated `HandlerThread` (`THREAD_PRIORITY_URGENT_DISPLAY`) with `SENSOR_DELAY_FASTEST`, and fall back cleanly to `5000 µs` (200 Hz) / `10000 µs` (100 Hz) if `SecurityException` occurs.
- **Finding & Source:** Per [Android SensorManager / Sampling Rate Limits](https://developer.android.com/reference/android/hardware/SensorManager), apps targeting API 31+ are capped at 200 Hz (`5000 µs`) unless `HIGH_SAMPLING_RATE_SENSORS` is declared in the manifest, throwing `SecurityException` on shorter periods (`SENSOR_DELAY_FASTEST`).
- **Math & Coalescing:** `AirMouseIntegrator` computes `dx, dy = angularRate × dt × sensitivity × 1000` with radial deadzone and fractional sub-pixel remainder carry, while `MousePacketCoalescer` coalesces channel 4 packets to at most 1 packet per `8 ms` while queueing rapid button down/up transitions without drops. Axis mapping (`GyroAxis`, invert flags, scroll invert) is persisted in Android `SharedPreferences` (`phoneperiph_air_mouse`) so `SettingsDocument` stays strictly backwards-compatible with Stage 8 normalization.

### D35. On-Demand Screen-Lifecycle Features vs Persistent Settings Features
- **Decision:** Keep `mouse` and `keyboard` out of persistent `SettingsDocument.features.*.enabled` toggles; instead `FeatureOrchestrator` tracks `ON_DEMAND_FEATURES = ["mouse", "keyboard"]` driven directly by `AirMouseScreen` / `KeyboardScreen` lifecycle (`ON_START` + `onDispose` -> `StartFeature` on channel 0; `ON_STOP` / `onDispose` -> `StopFeature` on channel 0).
- **Rationale:** Compose screen navigation does not trigger `Activity.onStop()`, so pairing `LifecycleEventObserver` (`ON_START` / `ON_STOP`) with idempotent `DisposableEffect.onDispose` guarantees `StopFeature` runs both on navigating back and on backgrounding/locking the phone, while keeping `FLAG_KEEP_SCREEN_ON` + `view.keepScreenOn` active only while `AirMouseScreen` is started.

### D36. Win32 `SendInput`, UTF-16 Surrogate Pairs & UIPI Elevation Detection
- **Decision:** Implement `Win32InputInjector` using `SendInput` with the full `InputUnion` (`MOUSEINPUT`, `KEYBDINPUT`, `HARDWAREINPUT`) so `Marshal.SizeOf<INPUT>()` matches the native ABI (`40` bytes on x64, `28` bytes on x86).
  - **Unicode & Surrogate Pairs:** `KeyboardEvent.Text` uses `KEYEVENTF_UNICODE` (`wVk = 0`, `wScan = UTF-16 code unit`), emitting supplementary characters (emoji `> U+FFFF`) in exact `[high DOWN, low DOWN, high UP, low UP]` order, and `NewLine` (`\r`/`\n`) as `VK_RETURN` down/up. Special keys and non-Shift modifier chords (`Ctrl`/`Alt`/`Win`) emit `VK_*` down/up with `KEYEVENTF_EXTENDEDKEY` on extended keys (`arrows`, `Delete`, `LWin`, etc.).
  - **UIPI Elevation Check:** `ForegroundElevationChecker` inspects `GetForegroundWindow()` -> `GetWindowThreadProcessId()` -> `OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION)` -> `OpenProcessToken(TOKEN_QUERY)` -> `GetTokenInformation(TokenElevation)`, treating `ERROR_ACCESS_DENIED (5)` when the agent is non-elevated as an elevated target window and logging a warning once per elevated `HWND`.
- **Sources:** [Microsoft Learn — SendInput](https://learn.microsoft.com/en-us/windows/win32/api/winuser/nf-winuser-sendinput), [INPUT](https://learn.microsoft.com/en-us/windows/win32/api/winuser/ns-winuser-input), [KEYBDINPUT](https://learn.microsoft.com/en-us/windows/win32/api/winuser/ns-winuser-keybdinput), [MOUSEINPUT](https://learn.microsoft.com/en-us/windows/win32/api/winuser/ns-winuser-mouseinput), [GetForegroundWindow](https://learn.microsoft.com/en-us/windows/win32/api/winuser/nf-winuser-getforegroundwindow), [TOKEN_ELEVATION](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-token_elevation).

### D37. Ping RTT/2 Clock-Offset One-Way Delay Estimation
- **Decision:** Estimate the monotonic clock offset (`clockOffsetUs = (recvUs - rttUs / 2) - pong.TimestampUs`) on every `ControlMessage.Pong` in Windows `ProtocolSession` (using `RttTracker` EWMA smoothing) and compute per-frame one-way delay in `OneWayDelayTracker` as `(pcNowUs - (frame.TimestampUs + clockOffsetUs)) / 1000.0` ms, logged alongside `rtt/2` in `Mouse(rx)` and `Keyboard(rx)` 1 s stats.
- **Note:** Because both `Ping`/`Pong` and channel 4/5 frames on Android stamp `System.nanoTime() / 1000`, `clockOffsetUs` cancels constant monotonic clock skew between the phone and PC without requiring wall-clock NTP sync.

---

## Stage 10 — Reverse TLS Connection, QR Pairing, Opus & Encrypted UDP

### D38. Reverse Connection Architecture & USB Wake Beacon (`:47801` / `:47803`)
- **Decision:** Invert the primary connection topology so the **PC** listens on `0.0.0.0:47801` (TLS) and advertises `_phoneperiph-pc._tcp` via `Makaretu.Dns.Multicast.New` (`0.38.0`), while the **Phone** initiates outbound pinned TLS connections prioritizing: (1) signed `UsbWakePacket` UDP beacons on `:47803`, (2) QR/saved PC IPv4 hosts, and (3) mDNS `_phoneperiph-pc._tcp`.
- **Rationale:** Matches real usage (PC is stationary at home/office, phone moves across networks and initiates reconnection cleanly without needing Windows to hunt for dynamic phone IPs). Legacy `:47800` plaintext remains disabled by default (`allowLegacyPlaintext = false`).

### D39. Self-Signed ECDSA P-256 Cert with SHA-256 Pinning & Windows Schannel PFX Reload
- **Decision:** Generate a persistent ECDSA P-256 X.509 certificate in `%AppData%\PhonePeriph\pc-cert.pfx`, and **always reload** it via `new X509Certificate2(pfxPath, password, X509KeyStorageFlags.UserKeySet | X509KeyStorageFlags.Exportable)` before passing it to `SslStream`. Android pins `SHA-256(leafCert.encoded)` in `PinnedTrustManager` using constant-time `MessageDigest.isEqual`.
- **Finding:** Ephemeral in-memory `CertificateRequest.CreateSelfSigned` certificates on Windows fail in `SslStream.AuthenticateAsServerAsync` with Schannel key-handle errors unless exported to PKCS#12 and reloaded with persisted key storage flags (`UserKeySet`).

### D40. QR Pairing Stack (`QRCoder 1.9.0` + `play-services-code-scanner 16.1.0`)
- **Decision:** Render `phoneperiph://pair?...` QR codes on Windows using `QRCoder` `1.9.0` (`PngByteQRCode`) and scan on Android using Google Play Services Code Scanner (`com.google.android.gms:play-services-code-scanner:16.1.0`), plus a **Paste URI** dialog fallback.
- **Rationale:** `GmsBarcodeScanning` delegates camera UI out-of-process to Play Services and requires **zero** `CAMERA` permission in `AndroidManifest.xml`.

### D41. Pure Managed Opus (`Concentus 2.2.3` / `io.github.jaredmdobson:concentus:1.0.2`) & Encrypted UDP (`AES-256-GCM`)
- **Decision:** Use pure managed Concentus (`2.2.3` on .NET 8, `1.0.2` on Android JVM) for RFC 6716 Opus (`48 kHz` 20 ms frames: mono VoIP `32 kbps` for `mic`, stereo Audio `96 kbps` for `pcAudio` / `phoneAudio`, `complexity = 5`, in-band FEC enabled) carried with `kind = 1` (`AUDIO_OPUS`).
- **UDP Media Transport:** Derive directional 256-bit AES-GCM keys and 4-byte `sessionTag` from `(secret, nonceA, nonceB, deviceIdA, deviceIdB)` (`phoneperiph-udp-v2`), wrap `FrameCodec` bytes with `[sessionTag(4B)][seq(8B)][ciphertext+tag(16B)]` + 64-packet `ReplayWindow` on port `47802`, disable Windows `SIO_UDP_CONNRESET` (`-1744830452`), and route `mic`/`pcAudio`/`phoneAudio`/`mouse` motion over UDP while forcing `control`, `keyboard`, and mouse button transitions (`FLAG_RELIABLE = 0x0002`) strictly over TLS TCP.
- **Note:** On .NET 8, `new AesGcm(key, tagSizeInBytes: 16)` avoids `SYSLIB0053` deprecation warnings.

### D42. Android `NsdManager.registerServiceInfoCallback` (API 34+) & Windows Firewall
- **Decision:** In `NsdPcDiscovery.kt`, branch on `Build.VERSION_CODES.UPSIDE_DOWN_CAKE` (API 34+) to use `NsdManager.registerServiceInfoCallback` + `NsdServiceInfo.hostAddresses` instead of deprecated `resolveService` / `host`, keeping `resolveService` fallback for API 29–33.
- **Operational Note:** Because PC now accepts inbound TCP `:47801` and UDP `:47802`, Windows Defender Firewall must permit inbound `TCP 47801` and `UDP 47802` for `PhonePeriph.Agent.exe` (or private profile ports).

---

## Multi-Phone Exclusivity & PC-Controlled Device Switching

### D43. Single-Active-Phone Session Lock (`deviceId`-Keyed), `AuthFail("busy")`, and PC-Controlled Switch
- **Problem:** When the app runs on two paired phones on the same network, both initiate Reverse TLS connections to `:47801`, and unconditional session replacement in `ConnectionManager.ActivateReverseSessionAsync` caused the two phones to continuously kick each other off (`replaced_by_new_session`).
- **Decision:** Key exclusive session ownership on `Hello.deviceId` and enforce admission inside the handshake *after* `AuthProof` verification and *before* `AuthOk` / UDP socket binding (`ProtocolSession` `peerAdmissionValidator`):
  1. **First-Connected Wins & Same-Device Handover Preserved:** Connections matching the active `PeerDeviceId` (or an empty slot) are admitted and seamlessly migrate features (`tls-lan` <-> `tls-usb`, or quick reconnect). Connections from any other `deviceId` while a session is active (or authenticating) are rejected with `AuthFail("busy:<activePeerName>")` without touching the active session and without incrementing per-IP auth failure rate limits (`RecordAuthFailure`).
  2. **Polite Standby on Android:** Upon receiving `AuthFail("busy...")`, `LinkService` displays `PC busy (<activePeerName>)` in the UI and foreground notification (`• Standby`) and backs off to a `5 s` retry interval (suppressing 1.5 s USB wake beacon fast-retries while busy).
  3. **PC-Controlled Switch (`SwitchToPeerAsync`):** Rejected valid phones are tracked in `ConnectionManager.WaitingPeers` (`30 s` TTL) and surfaced in the Windows tray menu and `LogForm` as **`Switch to <PhoneName>`**. Clicking it disconnects the active phone with `Bye("switched_to_other_device")` (causing the displaced phone to pause reconnect for `5 s`) and holds a `20 s` switch reservation for the target `deviceId` so it claims the session cleanly without racing the previous phone.
- **Alternative Considered:** Stopping `PcMdnsAdvertiser` / `TcpListener` when connected was rejected because it would break same-phone `tls-lan` <-> `tls-usb` seamless handover and prevent discovering/switching to a second waiting phone from the PC.

---

## Realistic Lifecycle Mode (Quick Settings Tile, Empty Recents, Auto-Stop)

### D44. On-Demand 1-Tap Quick Settings Tile, Empty Recents & PC Shutdown Auto-Stop
- **Decision:** Replace always-on `BootReceiver` background presence with an on-demand, zero-Recents lifecycle:
  1. **Empty Recents (`android:excludeFromRecents="true"`):** `MainActivity` is excluded from Android Recents so neither connecting via the tile nor opening Air Mouse / Keyboard leaves an app card in Recents (also avoiding accidental OxygenOS `o-kill(40)` swipes). Long-pressing the Quick Settings tile (`QS_TILE_PREFERENCES`) or tapping the launcher icon opens `MainActivity` when UI controls are needed.
  2. **1-Tap Quick Settings Tile (`PhonePeriphTileService`):** `TileService` starts/stops `LinkService` (`connectedDevice` FGS) directly in 1 tap without opening `MainActivity` and displays live connection state (`Off`, `Connecting...`, `<PC Name>`, `PC busy`, `Scan QR`). Note: `ACTIVE_TILE=true` was intentionally removed from `AndroidManifest.xml` because on OxygenOS 16 SystemUI logs `bindServiceWhenListening: false when isActiveTile && isTileReady`, skipping `onStartListening()` and leaving stale `STATE_ACTIVE` across device reboots; standard listening mode plus `BootReceiver` calling `PhonePeriphTileService.requestUpdate(context)` ensures the tile refreshes accurately after reboot.
  3. **Opt-In Boot Start (Default `false`):** `BootReceiver` checks `LinkService.isAutoStartOnBootEnabled(context)` (persisted synchronously in `SharedPreferences` and mirrored to `LocalAppConfig.autoStartOnBoot`, exposed as **Start on phone boot** in `MainActivity`) so phones do not keep a persistent notification when the PC is off.
  4. **Automatic Stop on PC Exit/Shutdown & 3-Minute Unreachable Timeout:** Windows `ConnectionManager.StopAsync` immediately closes the listener/mDNS and sends `Bye("pc_shutdown")` to the connected phone (also hooked into `SystemEvents.SessionEnding` for Windows logoff/shutdown). `LinkService` stops itself cleanly (`stopSelfCleanly`) upon receiving `Bye("pc_shutdown")` / `Bye("agent_stopped")` or after `180 s` (`DEFAULT_DISCONNECTED_AUTO_STOP_MS`) without reaching the paired PC, clearing all service and `NeedsUserAction` notifications.

### D45. Future Windows Installer Requirement — Automated Windows Defender Firewall Rules
- **Requirement:** Currently users run one-time PowerShell commands (`New-NetFirewallRule`) manually for `TCP 47801` and `UDP 47802`. Any future Windows installer or packaging stage (`MSI`/`WiX`, `Inno Setup`, or `NSIS`) MUST run elevated during installation to automatically add inbound Windows Defender Firewall rules allowing `TCP 47801` (Reverse TLS) and `UDP 47802` (Encrypted UDP media) on the `Private` profile (preferably scoped to the installed `PhonePeriph.Agent.exe` path), and MUST remove those rules cleanly on uninstall.

### D46. Minimum-Click Quick Settings Tile Activation via Transparent `QuickStartActivity`, Mic FGS Pre-Warm & Consolidated Action Notification
- **Problem:** Starting `LinkService` directly from `PhonePeriphTileService` runs without a visible `Activity` (`allowWiu:-1`), so Android 16 blocks `FOREGROUND_SERVICE_TYPE_MICROPHONE` (`mic` fails to start from background) and `MediaProjection` consent cannot be launched from background due to BAL restrictions and single-use tokens on Android 14+.
- **Decision:**
  1. **Synchronous Tile Snapshot:** `FeatureOrchestrator` and `MainViewModel`/`LinkService` mirror `paired`, `micEnabled`, and `phoneAudioEnabled` synchronously into `phoneperiph_service_state` `SharedPreferences`. `PhonePeriphTileService.onClick()` evaluates `QuickStartPolicy.planTileStart(snapshot)` without blocking the main thread:
     - `pcAudio` only (or unpaired): direct 1-tap `startForegroundService` (`connectedDevice` only, zero Activity).
     - `mic` and/or `phoneAudio` enabled (paired): launches transparent `QuickStartActivity` via `TileService.startActivityAndCollapse(PendingIntent)` on API 34+ (wrapping in `unlockAndRun` when `isLocked`).
  2. **Transparent `QuickStartActivity` (Replacing `MicTrampolineActivity`):** Uses `Theme.PhonePeriph.Transparent` (`windowIsTranslucent=true`, zero animations, `excludeFromRecents="true"`, `taskAffinity=""`, and **no** `android:noHistory="true"` so system consent dialogs pause it without destroying the `ActivityResult` flow). While in `TOP` foreground state, it:
     - Requests `RECORD_AUDIO` / `POST_NOTIFICATIONS` if missing;
     - Starts/promotes `LinkService` with `EXTRA_PREWARM_MICROPHONE=true` and awaits `fgsAckSeq` (~50 ms), entering `connectedDevice|microphone` immediately while foregrounded (falling back to `connectedDevice` if blocked);
     - Immediately chains `MediaProjectionManager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())` when `phoneAudio` is needed, awaits `mediaProjectionAckSeq`, and finishes back to the user's previous screen.
  3. **Idempotent FGS Promotion & Auto-Demotion:** `LinkService.promoteToMicrophone()` and `promoteToMediaProjection()` treat an already-active FGS type as a no-op (updating notification text only without re-invoking `startForeground()` from background). If remote settings later disable `mic` or `phoneAudio` while `Off`, `LinkService` automatically demotes the unused FGS type.
  4. **Consolidated `NeedsUserAction` Notification & `MainActivity` Auto-Resolve:** Multiple simultaneous `NeedsUserAction` states collapse into a single high-priority notification (`QuickStartPolicy.consolidateNeedsUserActions`) routed to `QuickStartActivity` (suppressed while `quickStartActive == true`). When `MainActivity` is `RESUMED`, `START_FROM_FOREGROUND` retries automatically and toggling `phoneAudio` on opens the `MediaProjection` consent dialog in 1 tap (`foreground_auto`).
- **Sources:** [Android TileService.startActivityAndCollapse(PendingIntent)](https://developer.android.com/reference/android/service/quicksettings/TileService#startActivityAndCollapse(android.app.PendingIntent)), [Android FGS While-in-Use Restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start), [Android MediaProjection](https://developer.android.com/media/grow/media-projection).

---

### D47. PC-Initiated Minimal-Click Audio Activation & Consolidated Tray Alert
- **Problem:** Enabling `mic`, `pcAudio`, and `phoneAudio` from the Windows PC Agent individually triggers separate `Settings` version bumps (causing intermediate disconnects/reconciles on Android) and leaves the user wondering why `mic` or `phoneAudio` has not started yet on a backgrounded phone.
- **Decision:**
  1. **Atomic Enable/Disable All Audio (`FeatureOrchestrator.SetAllAudioEnabledAsync`):** Updates `mic`, `pcAudio`, and `phoneAudio` together under the orchestrator lock in a single `Settings` revision increment (`version + 1`), avoiding sequential multi-version sync churn.
  2. **1-Click PC Controls (`TrayApplicationContext` & `LogForm`):** Expose an **"Enable All Audio"** / **"Disable All Audio"** action directly in the tray menu and desktop status window so turning all three audio features on or off takes **1 PC click**.
  3. **Debounced Tray Balloon on Remote `NeedsUserAction`:** When Android reports `FeatureStatus.NeedsUserAction` (`START_FROM_FOREGROUND`, `PERMISSION`, or `MEDIA_PROJECTION_CONSENT`), `TrayApplicationContext` batches notifications for `400 ms` and displays a single Windows tray balloon (*"PhonePeriph — Confirm on phone"*) naming only the features waiting on an Android prompt.
  4. **Click Budget from PC:**
     - `pcAudio` (`playback`): **0 clicks** on the phone (always starts from background).
     - `mic`: **0 clicks** on the phone if `LinkService` was started from the foreground (`allowWiu:12`, `PROC_STATE_TOP` latched, or already pre-warmed with `microphone`); **1 phone tap** (on the single consolidated high-priority notification `id=2001` -> transparent `QuickStartActivity`) when `LinkService` was started purely from background (`allowWiu:-1`).
     - `phoneAudio`: **2 phone taps** (`Notification 2001` -> system `MediaProjection` consent dialog; **1 tap** if `MainActivity` is already open in foreground). When PC enables all 3 features at once from background, `pcAudio` starts in `0` clicks and `mic` + `phoneAudio` share **1 consolidated notification** (`id=2001`) followed by the single OS `MediaProjection` prompt.
- **Sources:** [Android FGS While-in-Use Restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start), [Android MediaProjection](https://developer.android.com/media/grow/media-projection).

### D48. `CompanionDeviceManager` BLE PC Presence Auto-Connect Architecture & WinRT/API 36 Constraints *(Superseded by D51)*
- **Problem:** Requiring a manual Quick Settings tile tap before the phone connects adds friction when sitting down at the PC; we want Android to wake `LinkService` (`connectedDevice`) automatically when the PC Agent starts.
- **Decision:**
  1. **Shared BLE Presence Constants (`ProtocolConstants`):** Define `BLE_PRESENCE_SERVICE_UUID` (`7b8f4c10-9a2e-4f3b-8c1d-5e6a7b8c9d01`), `BLE_MANUFACTURER_ID` (`0x1337`), and `BLE_PRESENCE_PAYLOAD` (`"PhonePeriph"`) across `PhonePeriph.Protocol` (`Windows`) and `:protocol` (`Kotlin`).
  2. **Windows BLE Peripheral (`PcBleAdvertiser` on `net8.0-windows10.0.19041.0`):**
     - `Windows.Devices.Bluetooth.Advertisement.BluetoothLEAdvertisementPublisher` throws `System.ArgumentException` if `ServiceUuids` are added directly (Windows reserves Service UUID AD types on raw publishers), and on `Realtek Bluetooth Adapter` (`USB\VID_0BDA&PID_4853`, driver `1.9.1051.3004`, `IsExtendedAdvertisingSupported=False`), `ManufacturerData` (`0x1337`) reported `Started (error=Success)` without observable packets on Android.
     - `PcBleAdvertiser` therefore registers a `GattServiceProvider` (`BLE_PRESENCE_SERVICE_UUID`) with a plain read-only `GattLocalCharacteristic` (`7b8f4c10-9a2e-4f3b-8c1d-5e6a7b8c9d02`, static `"PhonePeriph"` value) and `GattServiceProviderAdvertisingParameters { IsDiscoverable = true, IsConnectable = true }`, started/stopped alongside the Reverse TLS listener (`ConnectionManager`).
  3. **Android 16 (API 36) `CompanionDeviceManager` Presence (`CompanionPresenceManager` & `PhonePeriphCompanionService`):**
     - `ObservingDevicePresenceRequest.Builder().setUuid(ParcelUuid)` requires the signature/system permission `REQUEST_OBSERVE_DEVICE_UUID_PRESENCE` and throws `SecurityException` for third-party apps. Third-party apps must associate a companion device first and pass `ObservingDevicePresenceRequest.Builder().setAssociationId(assoc.id).build()` under normal permission `REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE` (falling back to legacy MAC `startObservingDevicePresence(mac)` on API 31–35).
     - `buildBleAssociationRequest(pairedPcName)` combines a `BluetoothLeDeviceFilter` (`ScanFilter.setServiceUuid(BLE_PRESENCE_SERVICE_UUID)` + `setRenameFromBytes("PC-", "", 0, 1, ByteOrder.BIG_ENDIAN)`) and, when QR-paired `pcName` is known, a `BluetoothDeviceFilter` (`setNamePattern`) with `setSingleDevice(false)` so an already-Bluetooth-paired PC (`AMT0R`) can be associated reliably. Discovering the PC via `BluetoothDeviceFilter` during initial setup requires temporarily enabling Windows **More Bluetooth settings -> Discovery -> Allow Bluetooth devices to find this PC** (which enables Classic Inquiry Scan), and that checkbox should be disabled immediately after the association is saved (ongoing `PhonePeriph` / `CompanionDeviceManager` operation does not require permanent discoverability).
     - `PhonePeriphCompanionService` (`BIND_COMPANION_DEVICE_SERVICE`, `REQUEST_COMPANION_RUN_IN_BACKGROUND`, `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND`) handles `onDevicePresenceEvent(DevicePresenceEvent)` (`EVENT_BLE_APPEARED` / `EVENT_BT_CONNECTED`, plus `onDeviceAppeared` for API 33–35) and starts `LinkService` (`connectedDevice` base type, `prewarmMic = false`). Note: CDM exempts background start of `connectedDevice` FGS only — `microphone` FGS while-in-use and BAL (`MediaProjection`) still obey D46/D47 rules.
     - `PhonePeriphApp` and `BootReceiver` call `companionPresenceManager.refreshAndEnsureObserving()` so presence observation survives app restarts and reboots.
- **Sources:** [Android Companion Device Presence](https://developer.android.com/develop/connectivity/bluetooth/companion-device-pairing#keep-apps-awake), [Android ObservingDevicePresenceRequest.Builder](https://developer.android.com/reference/android/companion/ObservingDevicePresenceRequest.Builder), [Microsoft GattServiceProvider Class](https://learn.microsoft.com/en-us/uwp/api/windows.devices.bluetooth.genericattributeprofile.gattserviceprovider), [Microsoft BluetoothLEAdvertisementPublisher Class](https://learn.microsoft.com/en-us/uwp/api/windows.devices.bluetooth.advertisement.bluetoothleadvertisementpublisher).

### D49. `PhoneAudio` Drop Root-Cause Fixes (`8 s` Read-Idle Timeout, Reconnect Preservation, `MicFeature` Backend Isolation)
- **Problem:** `PhoneAudio` (`MediaProjection` playback capture) intermittently disconnected during Bluetooth/Wi-Fi jitter (`reason=eof`, audio gaps, `RTT p95 > 2.6 s`) and forced the user to re-grant `MediaProjection` consent, and toggling `Mic` OFF also stopped `PhoneAudio`.
- **Decision:**
  1. **Increase Read-Idle Timeout (`4 s -> 8 s`):** Raise `ProtocolSession.DEFAULT_READ_IDLE_TIMEOUT_MS` (`Phone`) and `_readIdleTimeout` (`windows/Agent`) from `4 s` to `8 s` so transient LAN / Bluetooth jitter (`vgate0` + Galaxy Buds congestion) does not prematurely drop healthy sessions.
  2. **Preserve `MediaProjection` Across Transient Disconnects:** Update `FeatureOrchestrator.onSessionDisconnected(preserveMediaProjection = !willAutoStop)` to invoke `PhoneAudioFeature.pauseForReconnect()`, which stops the playback `AudioRecord` capture loop without releasing the single-use `MediaProjection` token or demoting FGS. Clear stale `captureJob`/`statsJob` before `attachProjectionResult()` in `PhoneAudioFeature.onMediaProjectionConsentResult()`.
  3. **Isolate `MicFeature` Capture Backend (`selectMicBackend`):** Stop iterating over all Hilt-multibound `captureBackends.values` in `MicFeature.stopCaptureOnlyLocked()` and `stopStreamingInternal()`; select `"standard"` (excluding `MediaProjectionCaptureBackend.ID = "media_projection"`) so stopping `Mic` never terminates `PhoneAudio`'s `MediaProjection`.

### D50. Foreground Preservation, Universal `allowWiu:12` Tile Latch, Instant `Start service` Consent & `SYSTEM_ALERT_WINDOW` Overlay
- **Problem:** Using `FLAG_ACTIVITY_CLEAR_TASK` on `QuickStartActivity` kicked users out of foreground apps (e.g., YouTube) to Home Launcher; QS tile starts without `Mic` enabled left `allowWiu:-1`; `MainActivity` waited for PC connect before requesting consent; and `NeedsUserAction` only posted a shade notification while another app was in focus.
- **Decision:**
  1. **Preserve Active Foreground App (`QuickStartActivity` & `LinkService`):** Remove `Intent.FLAG_ACTIVITY_CLEAR_TASK` from all `QuickStartActivity` factories and finish via `moveTaskToBack(true); finishAndRemoveTask(); disableTransitionAnimations()`. Route `LinkService`'s `Start Mic` notification action through direct `PendingIntent.getService` whenever `foregroundWiuLatched == true`.
  2. **Always Latch `allowWiu:12` on Paired QS Tile Start (`QuickStartPolicy.planTileStart`):** Always use `TileLaunchMode.QUICK_START_ACTIVITY` when `paired == true`, giving `LinkService` a `PROC_STATE_TOP` while-in-use grant on every tile start so subsequent PC-initiated `Mic` activation succeeds with `0` phone clicks.
  3. **Immediate `Start service` Consent & `MainActivity` Visibility Suppression:** Launch missing `RECORD_AUDIO` / `MediaProjection` prompts immediately when tapping `Start service` in `MainActivity`, set `autoPromptedConsentForCurrentNeeds = true` inside `launchMediaProjectionConsent`, and pass `lifecycleState.isAtLeast(Lifecycle.State.STARTED)` to `setMainActivityResumed` to suppress notification `id=2001` while `MainActivity` is on screen.
  4. **Optional `SYSTEM_ALERT_WINDOW` Overlay Prompt (`OverlayActionPromptController`):** Display a compact `TYPE_APPLICATION_OVERLAY` card over other apps on `NeedsUserAction`, attempt a guarded `overlay_auto` launch to `QuickStartActivity`, and keep a `1-tap` fallback button with a `20 s` auto-dismiss timeout, plus an `Overlay` status/permission button in `MainActivity`.
- **Sources:** [Android Background Activity Launch Restrictions](https://developer.android.com/guide/components/activities/background-starts), [Android FGS While-in-Use Restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start).

---

### D51. Removal of BLE / `CompanionDeviceManager` Presence Auto-Connect
- **Problem:** As recorded in [docs/SPIKES.md](SPIKES.md) S10 Test B, Windows BLE advertisements (`GattServiceProvider` / `BluetoothLEAdvertisementPublisher`) reported `Started (error=Success)` without transmitting observable over-the-air packets on tested adapters/drivers (`Realtek Bluetooth Adapter` `1.9.1051.3004`), so `CompanionDeviceManager` presence auto-connect did not trigger reliably and added unused UI, permissions, and WinRT coupling.
- **Decision:** Remove BLE presence auto-connect across Windows, Android, and shared protocol modules:
  - Remove `PcBleAdvertiser`, `CompanionPresenceManager`, `PhonePeriphCompanionService`, BLE constants (`BLE_PRESENCE_SERVICE_UUID`, `BLE_MANUFACTURER_ID`, `BLE_PRESENCE_PAYLOAD` / `BlePresenceServiceUuid`, `BleManufacturerId`, `BlePresencePayload`), CDM manifest feature/permissions/service, and the `Link PC BLE` / `BLE:` status UI.
  - Revert `PhonePeriph.Agent.csproj` and `PhonePeriph.Agent.Tests.csproj` from `net8.0-windows10.0.19041.0` back to `net8.0-windows`.
  - Rely on the 1-tap Quick Settings tile (`PhonePeriphTileService`), `MainActivity` **Start service**, optional `BootReceiver` start-on-boot, mDNS, and USB wake beacons for connection startup.

---

### D52. Synchronized Quality & Latency Tuning Settings (`audio`, `transport`, `mouse.pollIntervalMs`)
- **Decision:** Extend `SettingsDocument` (`SettingsSync.kt` / `SettingsSync.cs`) with normalized, unknown-field-preserving sections for quality vs. latency tuning and 4 atomic presets (`LowLatency`, `Balanced`, `HighQuality`, `LosslessPcm16`):
  - `audio`: `codec` (`"opus"` | `"pcm16"`), `frameDurationMs` (`10` | `20` | `40`), `micBitrateKbps` (`16..128`), `audioBitrateKbps` (`32..256`), `opusComplexity` (`0..10`), `opusFec` (`bool`), `jitterTargetMs` (`20..160`).
  - `transport`: `preferUdpMedia` (`bool` — live toggles encrypted UDP vs. TLS TCP routing via `Session.preferUdpMedia` / `ISession.PreferUdpMedia`).
  - `mouse`: `pollIntervalMs` (`4..32` — live updates `MousePacketCoalescer`).
- **Hot Reconfiguration & `MediaProjection` Preservation:**
  - `OpusAudioCodec` supports live `updateEncoderConfig` (bitrate, complexity, in-band FEC) and decodes up to `60 ms` (`2880` samples/channel) so 10/20/40 ms transitions never throw.
  - `PcAudioJitterBuffer` / `AudioJitterBuffer` support live `Reconfigure(targetMs, maxMs)` without recreating the audio stream, and `VbCableSink` / `WasapiDefaultRenderSink` scale `WasapiLatencyMs` (`20 ms` when `jitterTargetMs <= 40`, `40 ms` otherwise).
  - Changing `frameDurationMs` on Android `PhoneAudioFeature` restarts only the `AudioRecord` capture loop while preserving the active `MediaProjection` token and `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`. Receivers ignore transient mismatched-length frames during a hot frame-duration switch.

---

## UI/UX Modernization (Product Stage)

### D53. Android Material 3 Dynamic Color & Windows WPF + `WPF-UI` Fluent Modernization
- **Decision:** Transition PhonePeriph from the MVP diagnostic UI to a clean, English-only consumer product UI on both platforms while preserving every transport, session, orchestrator, and lifecycle invariant:
  1. **Android (`Phone/app`, Material 3 + Dynamic Color):**
     - Stay on `compose-bom:2026.02.01` (`material3 1.4.0`, `compileSdk/targetSdk 36`) so `targetSdk` remains `36` (preserving D14). Enable `dynamicLightColorScheme` / `dynamicDarkColorScheme` on Android 12+ with an ocean-indigo/teal fallback palette for Android 10–11 and full `enableEdgeToEdge()`.
     - Split UI into focused screens: first-launch `OnboardingScreen` (permissions + Quick Settings tile prompt via `StatusBarManager.requestAddTileService` on API 33+ + battery check), pairing-first `PairingScreen`, clean `HomeScreen` (Connection Hero + Audio feature cards with clear `Off` / `Enabled` / `Starting` / `Working` / `Action needed` status pills + inline permission/consent actions + Air Mouse/Keyboard cards), refreshed `AirMouseScreen` (`showDebug = false` by default) & `KeyboardScreen`, and a dedicated `SettingsScreen` + `LogsScreen` containing all advanced tuning, permissions management, diagnostics, legacy manual host/secret, and 2000-line logs.
     - Update `LinkService` ongoing foreground notification to use a monochrome vector `ic_notification_phoneperiph`, `CATEGORY_SERVICE`, `VISIBILITY_PUBLIC`, silent updates, dynamic human-readable status, and contextual actions (`Start Mic`/`Stop Mic`, `Cast Audio`/`Stop Cast`, `Disconnect` when connected; `Reconnect`, `Stop` when disconnected). Note: Android 16 `Notification.ProgressStyle` (`POST_PROMOTED_NOTIFICATIONS`) is reserved for time-bounded progress journeys (rideshare, delivery, navigation) and is intentionally not used for a persistent peripheral link service.
  2. **Windows (`windows/Agent`, WPF + `WPF-UI` 4.x Fluent/Mica + `NotifyIcon` Tray):**
     - Adopt `<UseWPF>true</UseWPF>` alongside `<UseWindowsForms>true</UseWindowsForms>` on `net8.0-windows` with `WPF-UI` (`FluentWindow`, `WindowBackdropType="Mica"`, `SystemThemeWatcher.Watch`) while keeping WinForms `NotifyIcon` / `ContextMenuStrip` isolated inside `TrayService.cs` and `TrayIconFactory.cs` (adapting monochrome tray glyph to Windows taskbar light/dark theme + status badge dot).
     - Persist `hasPairedPhone` and `lastPairedDeviceName` in `config.json` (`AgentConfigStore`), updated automatically on `AuthOk` and reset on `RegenerateSecretAsync`. On startup, show `MainWindow` automatically with the QR pairing prompt when unpaired, and launch silently in the system tray when already paired.
     - Surface VB-Cable availability (`VbCableSink.IsAvailable()`) and remote `NeedsUserAction` hints directly inside the Windows feature cards, while moving advanced audio/network tuning, diagnostics, and live rolling logs into `SettingsWindow`.
  3. **Unified Branding:** Custom PhonePeriph smartphone-with-waves icon (`#16325B` -> `#0D7A84` gradient) across Android adaptive/monochrome/notification/QS icons and Windows multi-size `Assets/PhonePeriph.ico`.
