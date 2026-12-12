# PhonePeriph

Use an Android phone as a PC peripheral over USB tethering or LAN Wi-Fi:
1. Phone microphone -> PC virtual microphone (VB-Cable)
2. PC audio -> phone speaker
3. Phone audio -> PC speakers
4. Air mouse (gyroscope) & keyboard, phone -> PC

Target devices: **OnePlus 11 (Android 16, compileSdk/targetSdk 36)** and **Windows 11 PC (.NET 8)**.

## Repository Map

```text
.
├── AGENT.md             # Project charter, constraints, and working agreement
├── README.md            # Repository map, stage list, and manual test guide
├── .gitignore           # Android Studio & Visual Studio ignore rules
├── docs/
│   ├── DECISIONS.md     # Architectural & API decisions log
│   ├── PROTOCOL.md      # Wire protocol specification (single source of truth)
│   └── SPIKES.md        # Real-device spike results (S1–S7)
├── protocol-vectors/    # Shared cross-platform protocol test vectors
├── android/
│   └── protocol/        # Pure JVM Kotlin protocol module (:protocol, no Android deps)
├── windows/
│   ├── PcAgent.sln      # Windows .NET 8 solution (Protocol + Agent + Tests)
│   ├── PhonePeriph.sln  # Stage 1 Protocol-only solution
│   ├── Protocol/        # PhonePeriph.Protocol (.NET 8 class library)
│   ├── Protocol.Tests/  # PhonePeriph.Protocol.Tests (xUnit suite)
│   ├── Agent/           # PhonePeriph.Agent (WinForms tray app, net8.0-windows)
│   └── Agent.Tests/     # PhonePeriph.Agent.Tests (xUnit suite)
├── Phone/               # Android Studio Gradle root (:app + :protocol)
└── PC/                  # Reserved initial Windows placeholder directory
```

## Stage List

- **Stage 0 — Scaffolding** *(done)*: Repo structure, docs stubs (`DECISIONS.md`, `PROTOCOL.md`, `SPIKES.md`), `.gitignore`, `README.md`, and git initialization.
- **Stage 1 — Protocol Only** *(done)*: `docs/PROTOCOL.md` single source of truth, `protocol-vectors/` golden vectors, pure JVM `android/protocol` (`:protocol`), and `.NET 8` `windows/Protocol` (`PhonePeriph.Protocol`). No sockets, no UI.
- **Stage 2A — Android Skeleton** *(done)*: `:app` in `Phone/` (`com.phoneperiph`) with Gradle version catalog (`compileSdk/targetSdk 36`, `minSdk 29`), Hilt + KSP, Room (`PairedDevice`, `AppSettingsEntity`, `SessionLog`), `LogBuffer` (2000-line `StateFlow` ring buffer), extension seams (`Transport`, `EndpointResolver`, `Feature`, `FeatureRegistry`, `AudioCaptureBackend`, `AudioCodec`, `SettingsStore`) + dummy `echo` feature, `LinkService` (`connectedDevice` base FGS type), `BootReceiver`, and plain Compose UI.
- **Stage 2B — Windows Skeleton** *(done)*: Tray app, `config.json`, rolling logs, mirrored interfaces.
- **Stage 3 — The Link (No Audio)** *(done)*: Android `LinkService` TCP listener (`0.0.0.0:47800`), `ProtocolSession` (priority queue, mutual auth, 1 s Ping/Pong, 60 s RTT stats, `SessionLog` in Room), local IPv4 interface list on phone UI, Windows `TcpTransport` + `ConnectionManager` (`Idle -> Connecting -> Authenticating -> Connected -> Reconnecting`), and state-colored tray icon.
- **Stage 4 — Phone Mic -> PC Virtual Mic** *(done)*: Mic capture on Android 16 (`S1`) and VB-Cable/WAV sink on Windows (`S2`).
- **Stage 5 — PC Audio -> Phone Speaker** *(done)*: Windows `WasapiLoopbackSource` (`IMMNotificationClient` device switching) + Android `AudioTrack` low-latency playback with jitter/drift control.
- **Stage 6 — Phone Audio -> PC + Loop Prevention** *(done)*: Android audio-only `MediaProjectionCaptureBackend` (`S3`, no `VirtualDisplay`), Windows `PhoneAudioFeature` (`WasapiDefaultRenderSink` with `IMMNotificationClient`), and `ProcessExcludingLoopback` (`S4`, automatic loop prevention when both audio directions run).
- **Stage 7 — Automatic Endpoint Discovery & Transport Switching** *(done)*: Windows `IEndpointResolver` chain (`UsbTetherResolver` -> `LastKnownResolver` -> `MdnsResolver` via `Zeroconf`), staggered parallel racing (USB immediate, others +500 ms), first-auth-wins, `NetworkChange` monitoring, seamless higher-priority migration without dropping active audio features, and Android `NsdManager` (`_phoneperiph._tcp`) + `ConnectivityManager.NetworkCallback` transport logging.
- **Stage 8 — Shared Settings & Feature Orchestration** *(done)*: Synchronized `SettingsDocument` (`version` + `updatedBy` tie-breaking, unknown-field preservation), centralized `FeatureOrchestrator` (`desired = enabled && connected`), tray menu feature toggles, and high-priority `NeedsUserAction` notifications.
- **Stage 9 — Air Mouse & Keyboard** *(done)*: Gyroscope air mouse (`MouseFeature`, `AirMouseScreen`, 8 ms coalescing, configurable axis mapping + debug panel, `HIGH_SAMPLING_RATE_SENSORS`), live diff `KeyboardScreen` (emoji + Backspace + special keys + sticky modifiers), Windows `SendInput` + UIPI foreground elevation warning + Ping `RTT / 2` one-way delay logging, auto-started/stopped by screen lifecycle (`< 200 ms`).
- **Stage 10 — Reverse TLS, QR Pairing, Opus & Encrypted UDP** *(done)*: Reverse connection (Phone -> PC `:47801` TLS 1.2/1.3 with SHA-256 leaf cert fingerprint pinning), QR pairing (`QRCoder` + `GmsBarcodeScanning` + Paste URI fallback), PC mDNS (`_phoneperiph-pc._tcp`) + signed USB wake beacons (`:47803`), Concentus Opus audio (`kind = 1`, 32 kbps mono mic / 96 kbps stereo audio), and `AES-256-GCM` UDP (`:47802`) for audio + mouse motion while keeping control, keyboard, and mouse button clicks (`FLAG_RELIABLE`) on TLS TCP.

## How to Run and Manual Test

### 1. Build & Test Android (`:protocol` and `:app`)
From PowerShell (using Android Studio's JBR if `JAVA_HOME` is not set globally):
```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
cd Phone
.\gradlew.bat :protocol:test :app:assembleDebug :app:testDebugUnitTest
```
Install on the OnePlus 11 (USB or Wireless Debugging):
```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r app\build\outputs\apk\debug\app-debug.apk
```

### 2. Run Windows (.NET 8) Build, Agent & Tests
```powershell
dotnet test windows\PcAgent.sln
dotnet run --project windows\Agent\PhonePeriph.Agent.csproj
```

### 2b. Stage 2B Manual Verification Checklist (Windows 11)
1. **First run & Secret copy:** Delete `%AppData%\PhonePeriph\config.json` if present, then launch `windows\Agent\bin\Debug\net8.0-windows\PhonePeriph.Agent.exe`. Confirm the tray icon appears in the system tray (no main window) and a balloon tip announces the first-run secret.
2. **Log window & Config:** Right-click the tray icon -> **Show log**. Confirm `EchoFeature` is `Active`, logs are streaming, and the first-run Base64 secret is shown with a **Copy** button. Click **Copy** and verify the clipboard holds the 44-char Base64 secret.
3. **Rolling file log & Config folder:** Right-click tray icon -> **Open config folder**. Confirm `%AppData%\PhonePeriph\config.json` exists with `deviceId`, `deviceName`, `secret`, `phoneHost`, and `settings` (`version`, `doc`), and `%AppData%\PhonePeriph\logs\agent-YYYY-MM-DD.log` is being written.
4. **Single-instance mutex:** Launch `PhonePeriph.Agent.exe` a second time; confirm it exits immediately and does not create a duplicate tray icon.
5. **Secret shown once:** Right-click tray icon -> **Exit**, then launch `PhonePeriph.Agent.exe` again and open **Show log**. Confirm the first-run secret banner is no longer shown.
6. **Autostart (HKCU Run):** Right-click tray icon -> toggle **Autostart** on (checked). Log off and log back into Windows 11, and confirm `PhonePeriph.Agent.exe` starts automatically in the system tray.

### 3. OnePlus 11 (OxygenOS 16) Manual Background Setup
Verified directly on **OnePlus 11 (`CPH2447`, OxygenOS `CPH2447_16.0.5.1302(EX01)`, Android 16)**:

1. **Allow background activity:**
   - Tap **Open battery settings** in PhonePeriph (opens **App info** -> **PhonePeriph**), or open **Settings** -> **Apps** -> **App management** -> **PhonePeriph**.
   - Tap **Battery usage**.
   - Under **Power consumption control**, change from *Smart mode (Recommended)* to **Allow background activity** (*"No restrictions on any background activity."*).
2. **Prevent auto-hibernation when unused:**
   - On **App info** -> **PhonePeriph**, toggle **Manage app if unused** to **Off**.
3. **Allow auto-launch (if available on your OxygenOS build/region):**
   - Check **Settings** -> **Apps** -> **App management** (or **Settings** -> **Battery** -> **More settings** / **Auto-launch** if present on your regional build) and enable PhonePeriph. *(Note: `CPH2447_16.0.5.1302(EX01)` exposes `Allow background activity` per-app; `StartupAppListActivity` is protected by `OPLUS_COMPONENT_SAFE` and not directly launchable from third-party apps.)*
4. **Lock app in Recents:**
   - Open PhonePeriph, swipe up from the bottom and hold to open **Recents**.
   - Tap the three-dot/menu icon on the PhonePeriph card and select **Lock** (a padlock icon appears on the card) so "Close all" does not kill the process.

### 4. Stage 2A Manual Verification Checklist (Human)
1. **Permissions & UI:** Open PhonePeriph, tap **Grant permissions**, and allow Microphone (`RECORD_AUDIO`) and Notifications (`POST_NOTIFICATIONS`). Verify status line shows `Mic=true | Notif=true`.
2. **Room persistence after force-stop:** Type a `Host` (e.g. `192.168.1.50`) and `Secret`, wait ~1 second, open Android **App info** -> **Force stop**, then relaunch PhonePeriph. Confirm `Host` and `Secret` are still populated and logged as `Loaded Room config`.
3. **Service + 10-minute screen-off survival:** Tap **Start service**. Confirm notification appears (`PhonePeriph LinkService`), status line shows `Service: RUNNING | FGS: connectedDevice`, `Features: echo=Active`, `WifiLock: true (WIFI_MODE_FULL_LOW_LATENCY)`, `WakeLock: true (PARTIAL_WAKE_LOCK)`. Lock the screen for **10 minutes**, unlock, and check the scrolling log view for continuous 15-second `HEARTBEAT` entries and `SCREEN_OFF` / `SCREEN_ON` logs with no process restart.
4. **Boot auto-start (S7):** With the service/app previously opened (not force-stopped), reboot the OnePlus 11, unlock, and check `adb logcat -d -s "PhonePeriph/BootReceiver:*" "PhonePeriph/LinkService:*"` (or check if the `PhonePeriph LinkService` notification started automatically). Record whether `BootReceiver` succeeded or threw an exception on your build in `docs/SPIKES.md` (S7).

### 5. Stage 3 Manual Verification Checklist (Human — Phone <-> PC Link)
1. **Install & Launch Phone:** Build and install `Phone\app\build\outputs\apk\debug\app-debug.apk` on OnePlus 11. Open PhonePeriph, paste the 44-char Base64 secret from Windows (`%AppData%\PhonePeriph\config.json` or **Show log**), and tap **Start service**.
2. **Read Phone IPv4:** Check the `IPs:` line on the phone screen (tap **Refresh IPs** after enabling USB tethering if needed) to read the USB-tether (`rndis0` / `ncm*`) or Wi-Fi (`wlan0`) IPv4 address.
3. **Configure & Run PC Agent:** Put the phone's IPv4 address into `"phoneHost"` in `%AppData%\PhonePeriph\config.json`, then run `windows\Agent\bin\Debug\net8.0-windows\PhonePeriph.Agent.exe`.
4. **Verify Link & RTT:** Confirm the Windows tray icon turns **Green** (`PhonePeriph: Connected (...)`), both Android and Windows logs print `RTT(60s ...)` every 5 s, and the phone screen shows `Session: Authenticated(...)` with live `last / ewma / p50 / p95` RTT values.
5. **Verify Reconnect & SessionLog:** Tap **Stop service** on the phone (or unplug USB); confirm the Windows tray icon turns **OrangeRed** (`Reconnecting`) and dials back with 1 s -> 5 s backoff. Tap **Start service** again and confirm it reconnects automatically.

---

### Stage 4 — Phone Microphone -> PC Virtual Mic (`S1`, `S2`)

#### Prerequisites
- Install **VB-Audio Virtual Cable** on Windows 11 (creates `CABLE Input` playback and `CABLE Output` recording devices).
- On the phone, tap **Grant permissions** and allow `RECORD_AUDIO` and `POST_NOTIFICATIONS`.

#### How to Run & Manual Test
1. **Verify Without VB-Cable (Optional `WavFileSink`):**
   - Set `"useWavFileSink": true` in `%AppData%\PhonePeriph\config.json`, restart `PhonePeriph.Agent.exe`, connect to the phone, and click **Start Mic** in `LogForm` (or tray menu).
   - Speak into the phone for a few seconds, click **Stop Mic**, and play `%AppData%\PhonePeriph\mic-capture.wav`.
2. **Verify Live Virtual Mic (`VbCableSink`):**
   - Ensure `"useWavFileSink": false` (default) and `"virtualMicDeviceName": "CABLE Input"` in `config.json`.
   - Connect PC Agent to Phone (`Connected` green tray icon) and click **Start Mic** in `LogForm` (or tap **Start Mic** on the phone).
   - Confirm 1 s stats logs appear on both sides (`Mic jitter: depth=...ms underruns=... overruns=... rms=... dBFS` on PC; `Mic(MIC/tx): fps=50 ... rms=... dBFS` on Phone).
   - Optionally toggle **Src: MIC / VOICE_COMM** on the phone to compare `AudioSource.MIC` vs `VOICE_COMMUNICATION`.
   - Open **Windows Settings -> System -> Sound -> Input -> CABLE Output** and verify the input meter moves when speaking into the phone.
   - Record from **CABLE Output** in **Audacity** and run a **Discord** or **Microsoft Teams** mic test call.
3. **Verify Android 16 Mic Foreground Service Paths (Spike S1):**
   - **Path (a) — Visible Activity:** With `MainActivity` open, tap **Start Mic** and verify `FGS promote(microphone) SUCCEEDED path=activity_button` in the app log.
   - **Path (b) — Background + Screen Off:** Tap **Stop Mic**, press Home to background the app, turn the screen **off**, then expand the `PhonePeriph LinkService` notification and tap **Mic BG**. Unlock and check the app log for whether `FGS promote(microphone)` succeeded or threw `ForegroundServiceStartNotAllowedException` / `SecurityException`. If blocked, tap **Mic Tramp** to verify the `MicTrampolineActivity` fallback.

---

### Stage 5 — PC Audio -> Phone Speaker

#### How to Run & Manual Test
1. **Build & Install:**
   - Rebuild and install the updated Android debug APK (`Phone\app\build\outputs\apk\debug\app-debug.apk`), and run `windows\Agent\bin\Debug\net8.0-windows\PhonePeriph.Agent.exe`.
2. **Start PC Audio Streaming:**
   - Connect PC Agent to Phone (`Connected` green tray icon).
   - Click **Start PC Audio** in `LogForm` (or tray menu) — or tap **Start PC Audio** on the phone.
   - Confirm 1 s stats logs appear on both sides:
     - PC: `PcAudio(tx): fps=50 audio=... gap=... device='...' rms=... dBFS`
     - Phone: `PcAudio jitter: depth=60ms (3f) rx=... played=... underruns=... drops=... drift=...ppm`
3. **Verify Silence Cadence & YouTube Playback:**
   - With nothing playing on PC, verify `gap=50` on PC and steady `depth=60ms` with `underruns=0` on Phone.
   - Play a **YouTube** video on the PC (PC speakers can stay on) and verify clean audio plays on the phone speaker/headphones controlled by the phone's **Media volume** rocker.
4. **Verify Default Device Change (`IMMNotificationClient`):**
   - While PC Audio is streaming, change the Windows default playback device (or unplug/replug headphones) in **Windows Sound settings** and confirm the PC log records `Default render device changed` / `Active render device ... removed` and re-initializes loopback capture without stopping the stream.

---

### Stage 6 — Phone Audio -> PC + Loop Prevention (`S3`, `S4`)

#### How to Run & Manual Test
1. **Build & Install:**
   - Rebuild and install `Phone\app\build\outputs\apk\debug\app-debug.apk` on OnePlus 11, and run `windows\Agent\bin\Debug\net8.0-windows\PhonePeriph.Agent.exe`.
2. **Start Phone Audio -> PC:**
   - Connect PC Agent to Phone (`Connected` green tray icon).
   - Click **Start Phone Audio** in `LogForm` (or tray menu). If `MainActivity` is visible on the phone, the Android consent dialog opens automatically (defaulting to entire-screen / all-audio sharing via `MediaProjectionConfig.createConfigForDefaultDisplay()`). If the phone app is minimized/backgrounded, Android BAL restrictions require tapping **Cast Audio** in the `PhonePeriph LinkService` notification (or **Grant & Cast Phone Audio** in the app).
   - Play music/video on the phone (e.g., YouTube or Spotify). Confirm `PhoneAudio(tx): fps=50` on Phone, `PhoneAudio(rx): depth=...ms ...` on PC, and that the phone's audio is heard cleanly on the PC speakers/headphones mixed with other Windows audio (including across Bluetooth headphone reconnects).
3. **Verify Loop Prevention (Both Audio Directions On):**
   - With **Phone Audio** still active, click **Start PC Audio** in `LogForm`.
   - Confirm the PC log records `ProcessExcludingLoopback` (`excludePid=...`) is active for `PcAudioFeature`.
   - Play a sound on the phone: confirm it is heard **exactly once** on the PC speakers (and NOT echoed back to the phone).
   - Play a sound on the PC (e.g., YouTube): confirm it is heard cleanly on the phone speaker.
   - Leave both directions running for **5 minutes** and verify no echo or feedback builds up.
4. **Verify `MediaProjection.Callback.onStop` (Spike S3):**
   - Lock the phone screen or stop casting from the system status bar; confirm the phone log records `MediaProjection.Callback.onStop: reason=...` and transitions cleanly.

---

### Stage 7 — Automatic Endpoint Discovery & Transport Switching

#### 1. OnePlus 11 (OxygenOS 16): Auto-Start USB Tethering on Cable Plug-In
Verified directly on **OnePlus 11 (`CPH2447`, OxygenOS `CPH2447_16.0.5.1302(EX01)`, Android 16)**:

1. **Enable Developer Options** (if not already enabled):
   - Open **Settings** -> **About device** -> **Version** and tap **Build number** (or **Version number**) 7 times, then enter your PIN.
2. **Set Default USB Configuration to USB Tethering**:
   - Open **Settings** -> **System & update** -> **Developer Options**.
   - Scroll to the **Networking** section and tap **Default USB configuration** (*"Select USB configuration"*).
   - Select **USB tethering** (options shown: *Charging only (not for data transfer)*, *File transfer / Android Auto*, *File transfer (PTP)*, *USB tethering*, *MIDI*).
   - *(Tip: if **Default USB configuration** appears disabled/greyed out, unplug the USB cable first or enable **USB debugging** under **Debugging** while changing the setting. If OxygenOS immediately drops USB tethering back to Charging on one PC USB port, try another USB port on the laptop/motherboard.)*

#### 2. Windows 11: Set USB Tethering Interface Metric (Keep Internet on Wi-Fi / Ethernet)
By default Windows assigns the USB RNDIS adapter (`Ethernet 2` / `Remote NDIS based Internet Sharing Device`) a low automatic metric (~`25`), which is lower than `Wi-Fi` (e.g. `40`), causing Windows to route internet traffic through the phone's connection. Raise the USB adapter's **IPv4 and IPv6** metric to `500` so internet traffic stays on your PC's Wi-Fi/Ethernet adapter while local USB-tether traffic to the phone gateway (`10.x.x.x:47800`) still uses USB:

- **Option A — PowerShell (Run as Administrator, with USB tethering plugged in):**
  1. List connected adapters and find the USB tethering alias (typically `Ethernet 2` or `Remote NDIS based Internet Sharing Device`):
     ```powershell
     Get-NetIPInterface -AddressFamily IPv4 | Where-Object ConnectionState -eq 'Connected' | Format-Table ifIndex, InterfaceAlias, InterfaceMetric, AutomaticMetric -AutoSize
     ```
  2. Set both IPv4 and IPv6 interface metrics to `500` (replace `Ethernet 2` if your alias differs):
     ```powershell
     Set-NetIPInterface -InterfaceAlias "Ethernet 2" -AddressFamily IPv4 -InterfaceMetric 500
     Set-NetIPInterface -InterfaceAlias "Ethernet 2" -AddressFamily IPv6 -InterfaceMetric 500
     ```
  3. Verify the default route (`0.0.0.0/0`) prefers your PC `Wi-Fi` / `Ethernet` adapter (lowest `RouteMetric + InterfaceMetric`):
     ```powershell
     Get-NetRoute -DestinationPrefix "0.0.0.0/0" -AddressFamily IPv4 | Sort-Object RouteMetric
     ```
- **Option B — Windows GUI (`ncpa.cpl`):**
  1. Press `Win + R`, run `ncpa.cpl`, right-click the **Remote NDIS based Internet Sharing Device** / **USB Ethernet/RNDIS** adapter -> **Properties**.
  2. Double-click **Internet Protocol Version 4 (TCP/IPv4)** -> **Advanced...**, uncheck **Automatic metric**, enter **Interface metric**: `500`, and click **OK**.
  3. Repeat for **Internet Protocol Version 6 (TCP/IPv6)** -> **Advanced...** -> **Interface metric**: `500`.

#### 3. How to Run & Manual Test (Stage 7)
1. **Build & Install:**
   - Build and install `Phone\app\build\outputs\apk\debug\app-debug.apk` on OnePlus 11.
   - Start `LinkService` on the phone (make sure the shared 32-byte Base64 `secret` matches `%AppData%\PhonePeriph\config.json`, and note that `"phoneHost"` in `config.json` can now be left empty `""`).
   - Run `windows\Agent\bin\Debug\net8.0-windows\PhonePeriph.Agent.exe` (or `dotnet run --project windows\Agent\PhonePeriph.Agent.csproj`).
2. **Test 1 — PC boot / Agent start while phone is already running:**
   - Start `PhonePeriph.Agent.exe` with `"phoneHost": ""` (no manual IP). Confirm it discovers the phone via USB tether (`usb-tether`), `last-known`, or mDNS (`_phoneperiph._tcp`, TXT `deviceId`), authenticates, saves `lastKnownHost` / `lastKnownDeviceId` to `config.json`, and logs `Connected via ... in ...ms`.
3. **Test 2 — Cable plugged during an active Wi-Fi session (Seamless Migration):**
   - Start connected over Wi-Fi (`mdns` or `last-known`) with **Mic** or **PC Audio** streaming.
   - Plug the USB cable into the PC (with Default USB configuration = **USB tethering**).
   - Confirm PC logs `Detected higher-priority endpoint ... via usb-tether`, `MicFeature/PcAudioFeature/PhoneAudioFeature migrated seamlessly`, `Migrated session ... -> usb-tether(...) in ...ms`, and Phone logs `Session ... carried by transport=USB tether interface=rndis0 ...` + `Seamless handover` without stopping audio or invalidating `MediaProjection`.
4. **Test 3 — Cable unplugged (Automatic Fallback):**
   - Unplug the USB cable mid-session; confirm PC detects disconnect (`NetworkChange` / `ping_timeout` <= 4 s), falls back to Wi-Fi (`last-known` / `mdns`), logs `Reconnection/fallback completed in ...ms`, and auto-resumes active audio features.
5. **Test 4 — Phone moved to another Wi-Fi network:**
   - Switch the phone (and/or PC) to another Wi-Fi network/AP; confirm Android `ConnectivityManager.NetworkCallback` logs the network transition and re-registers `_phoneperiph._tcp` via `NsdManager`, and PC re-discovers and reconnects automatically.
   - Record all measured times and audio gaps in `docs/SPIKES.md`.

### Stage 8: Shared Settings & Feature Orchestration

1. **Build & Run:**
   - Android: build/install `Phone\app\build\outputs\apk\debug\app-debug.apk` on OnePlus 11 and start `LinkService`.
   - Windows: run `windows\Agent\bin\Debug\net8.0-windows\PhonePeriph.Agent.exe` (or `dotnet run --project windows\Agent\PhonePeriph.Agent.csproj`).
2. **Test 1 — Toggle Reflection (< 1 s) & Tray Menu:**
   - Toggle **Mic**, **PC Audio**, or **Phone Audio** from either the Windows tray menu (checkboxes + `Local` / `Remote` status lines), Windows **Show log & settings** window, or the Android **MainActivity** switches.
   - Confirm the toggle state and `Settings v<N>` update on the opposite side within `< 1 s`, and the corresponding audio feature starts/stops automatically (`desired = enabled && connected`).
3. **Test 2 — Mouse Numeric Fields & Unknown-Field Preservation:**
   - Edit **Mouse Sensitivity** and **Mouse Deadzone** on either side and confirm the updated values appear on the peer within `< 1 s` and persist in `%AppData%\PhonePeriph\config.json` and Room across restarts.
   - Optionally add an unknown field under `settings` (or `settings.features.mic` / `settings.mouse` / `settings.keyboard`) in `config.json`, toggle a feature, and confirm the unknown field is preserved.
4. **Test 3 — Offline Edits & Reconnect Auto-Restart:**
   - Disconnect the session (e.g., stop `LinkService` or toggle airplane mode), change a feature toggle on one or both sides, and reconnect.
   - Confirm higher `version` wins (or lexicographically larger `updatedBy` `deviceId` wins on equal `version`), and enabled features (`mic`, `pcAudio`) restart automatically without manual intervention.
5. **Test 4 — `NeedsUserAction` Notification & UI Button:**
   - Revoke `RECORD_AUDIO` permission or enable **Phone Audio** without prior `MediaProjection` consent.
   - Confirm the phone raises a high-priority notification with an action button (`Grant Permission`, `Grant Cast Consent`, or `Start from Foreground`) and displays the matching button in `MainActivity`, while PC tray/log shows `Remote: NeedsUserAction(...)`. Tap the button to grant and confirm the feature transitions directly to `Active`.

---

### Stage 9 — Air Mouse & Keyboard (Screen-Lifecycle Auto-Start)

1. **Build & Install:**
   - Rebuild and install `Phone\app\build\outputs\apk\debug\app-debug.apk` on OnePlus 11.
   - Run `windows\Agent\bin\Debug\net8.0-windows\PhonePeriph.Agent.exe` (or `dotnet run --project windows\Agent\PhonePeriph.Agent.csproj`) and wait for the green tray icon (`Connected`).
2. **Test 1 — Screen-Lifecycle Auto-Start (< 200 ms) & Auto-Stop:**
   - On the phone home screen, tap **Air Mouse**. Confirm `AirMouseScreen` opens with screen kept on, sends `StartFeature(mouse)`, and `L:Active | R:Active | start=<200ms` appears in the header; confirm PC logs `Remote StartFeature(mouse) received` and `MouseFeature started`.
   - Press **Back** (or lock/background the phone) and confirm PC logs `Remote StopFeature(mouse) received` and `MouseFeature stopped`.
   - Repeat with **Keyboard**: tap **Keyboard**, confirm `< 200 ms` start, then press **Back** and confirm `KeyboardFeature stopped`.
3. **Test 2 — Air Mouse Orientation, Hold-to-Move, Buttons, Scroll & Coalescing:**
   - Open **Air Mouse** and inspect the **Debug** panel (`Raw(rad/s): gx, gy, gz`, `Sensor`, `minDelay`, `gyroHz`, `txPps`).
   - Hold the **HOLD TO MOVE** pad and move the phone like a pointer; if horizontal/vertical axes or signs don't match your grip, tap `X <-`, `Y <-`, `Inv`, or the `Yaw (-Z,-X)` / `Roll (+Y,-X)` presets until orientation feels natural, and tune **Sensitivity** / **Deadzone**.
   - Release the **HOLD TO MOVE** pad and confirm cursor stops moving even while rotating the phone.
   - Test **LEFT** and **RIGHT** buttons (click, double-click, and drag while holding **LEFT** + **HOLD TO MOVE**) and vertical dragging on the **SCROLL** strip.
   - Confirm PC log prints `Mouse(rx): pps<=125 ... oneWay=.../...ms (rtt/2=...ms)`.
4. **Test 3 — Live Keyboard Diff, Emoji Surrogates & Shortcuts:**
   - Open **Keyboard**, click a standard text editor (e.g., Notepad) on Windows, and type words, autocorrect/swipe, newlines, and emoji (e.g. `😀`). Confirm characters and emoji appear live on PC, and deleting an emoji sends a single Backspace.
   - Test special keys (`Esc`, `Tab`, `Enter`, `Bksp`, `Del`, `←`, `↑`, `↓`, `→`) and sticky modifiers (`Ctrl` + `c` / `Ctrl` + `v`, `Alt` + `Tab`, `Win`).
   - Confirm PC log prints `Keyboard(rx): events=... oneWay=.../...ms (rtt/2=...ms)`.
5. **Test 4 — UIPI Elevated Window Note:**
   - Focus an elevated Windows window (e.g., **Task Manager** or an Administrator PowerShell window) and move the mouse or type from the phone.
   - Confirm Windows Agent logs `UIPI note: foreground window '...' (pid=...) is elevated (...); Windows UIPI blocks mouse/keyboard input into elevated windows.` while normal non-elevated windows resume working immediately.

---

### Stage 10 — Reverse TLS, QR Pairing, Opus & Encrypted UDP

#### 1. Windows Firewall (Allow Inbound Reverse TLS & UDP Media)
Because the PC now accepts inbound connections from the phone (`TCP 47801` for TLS and `UDP 47802` for encrypted audio/mouse), allow both ports on Private networks (Run PowerShell as Administrator once):
```powershell
New-NetFirewallRule -DisplayName "PhonePeriph TLS Inbound" -Direction Inbound -Protocol TCP -LocalPort 47801 -Action Allow -Profile Private
New-NetFirewallRule -DisplayName "PhonePeriph UDP Media" -Direction Inbound -Protocol UDP -LocalPort 47802 -Action Allow -Profile Private
```

#### 2. Build, Install & Launch
1. Build and install Android APK on OnePlus 11:
   ```powershell
   $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
   cd Phone
   .\gradlew.bat :protocol:test :app:testDebugUnitTest :app:assembleDebug
   & "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r app\build\outputs\apk\debug\app-debug.apk
   ```
2. Run Windows Agent:
   ```powershell
   dotnet test windows\PcAgent.sln
   dotnet run --project windows\Agent\PhonePeriph.Agent.csproj
   ```

#### 3. Manual Verification Checklist
1. **QR Pairing & Reverse TLS Pinning:**
   - On Windows, right-click the tray icon -> **Pair Phone (QR)...** (or click **Pair Phone (QR)** in **Show log & settings**).
   - On OnePlus 11, open **PhonePeriph**, tap **Scan QR to Pair** (no Camera permission prompt needed via Google Code Scanner; or use **Paste URI** with the copied URI), and tap **Start service** if not already started.
   - Confirm Phone connects **outbound** to PC (`Mode: Reverse TLS | TLS: TLSv1.3 (pin=...) | UDP: ready`), Windows tray icon turns **Green**, and Windows log shows `Phone connected via reverse tls-lan (...)` + `UDP media path READY`.
2. **Opus Audio & Encrypted UDP Verification:**
   - Toggle **Mic**, **PC Audio**, and **Phone Audio** on and verify:
     - Phone logs: `Mic(MIC/tx opus/udp ~32kbps)`, `PcAudio jitter (opus/udp ~96kbps)`, `PhoneAudio(tx opus/udp ~96kbps)`.
     - PC logs: `Mic jitter (opus/udp ~32kbps)`, `PcAudio(tx opus/udp ~96kbps)`, `PhoneAudio(rx opus/udp ~96kbps)`.
3. **Encrypted UDP Air Mouse & Reliable Keyboard/Clicks:**
   - Open **Air Mouse**: verify PC logs `Mouse(rx udp): pps<=125 ...` while moving, and verify clicks/drag (`FLAG_RELIABLE` on TLS TCP) never drop.
   - Open **Keyboard**: type text/emoji and confirm keyboard stays strictly on TLS TCP (`Keyboard(rx)`).
4. **Reverse Reconnect & USB Migration:**
   - Toggle Wi-Fi off/on or restart `PhonePeriph.Agent.exe` -> Phone automatically reconnects to PC over Reverse TLS.
   - Plug in USB cable with **USB tethering** enabled -> PC sends signed `UsbWakePacket` (`:47803`), Phone migrates to `tls-usb` seamlessly without dropping active audio, and Windows logs `Reverse TLS handover: tls-lan(...) -> tls-usb(...)`.
5. **Security Pin Rejection (Negative Test):**
   - Delete `%AppData%\PhonePeriph\pc-cert.pfx` and restart `PhonePeriph.Agent.exe` (regenerates a new ECDSA cert without re-scanning QR).
   - Confirm Phone refuses to connect (`TLS certificate pin mismatch`) and never falls back to plaintext until you re-scan the new QR code.
