# PhonePeriph

Use an Android phone as a PC peripheral over LAN Wi-Fi or USB tethering, with automatic discovery, TLS 1.2/1.3 certificate pinning via QR pairing, Concentus Opus audio, and `AES-256-GCM` encrypted UDP media transport.

## Features

1. **Phone Microphone -> PC Virtual Mic (`Mic`)**: Streams phone mic (`MIC` or `VOICE_COMMUNICATION`, configurable gain) to **VB-Cable** (`CABLE Input` -> `CABLE Output`) or a local WAV file.
2. **PC Audio -> Phone Speaker (`PC Audio`)**: Captures Windows loopback audio (`WASAPI` with automatic default output device switching) and plays it on the phone.
3. **Phone Audio -> PC Speakers (`Phone Audio`)**: Streams Android app/media audio via `MediaProjection` to Windows speakers, with automatic `ProcessExcludingLoopback` echo/loop prevention when `PC Audio` is active at the same time.
4. **Air Mouse (`Air Mouse`)**: Gyroscope-controlled cursor (`HOLD TO MOVE`), `LEFT` / `RIGHT` buttons (click, double-click, drag), `SCROLL` strip, sensitivity/deadzone settings, and configurable axis mapping.
5. **Remote Keyboard (`Keyboard`)**: Live text diff (typing, swipe/autocorrect, emoji), special keys (`Esc`, `Tab`, `Enter`, `Bksp`, `Del`, `←`, `↑`, `↓`, `→`), sticky modifiers (`Ctrl+`, `Alt+`, `Shift+`, `Win+`), and standalone modifier taps.

**Transport & Security:**
- **Reverse TLS 1.2/1.3 (`TCP 47801`)**: Phone connects outbound to the PC, pinning the PC's SHA-256 leaf certificate fingerprint scanned from QR.
- **Encrypted UDP Media (`UDP 47802`)**: Opus audio (`~32 kbps` mono mic, `~96 kbps` stereo audio) and high-rate gyroscope motion use `AES-256-GCM` UDP; control frames, keyboard events, and mouse clicks (`FLAG_RELIABLE`) stay on TLS TCP.
- **Automatic Discovery & Seamless USB Migration**: PC advertises `_phoneperiph-pc._tcp` via mDNS and sends signed USB wake beacons (`UDP 47803`) when USB tethering attaches, migrating live sessions seamlessly between `tls-lan` and `tls-usb`.
- **Single-Active-Phone Lock & Quick Switch**: The first connected phone keeps the active session; any second paired phone enters `PC busy (<name>)` standby without interrupting the active device, and can be promoted from the Windows tray menu or log window via **Switch to \<Phone\>**.

**Tested Baseline:** OnePlus 11 (`CPH2447`, Android 16 / OxygenOS 16, `compileSdk/targetSdk 36`, `minSdk 29`) and Windows 11 (`.NET 8`).

---

## How to Use

### Prerequisites
- **Windows 11 PC**: [.NET 8 SDK / Desktop Runtime](https://dotnet.microsoft.com/download/dotnet/8.0).
- **VB-Audio Virtual Cable** *(required only for Phone Microphone -> PC Virtual Mic)*: Install [VB-Cable](https://vb-audio.com/Cable/) so Windows has `CABLE Input` (playback) and `CABLE Output` (recording).
- **Android Phone**: Android 10+ (`minSdk 29`). To build and install from source: **Android Studio** (or JDK 17+ / Android SDK) and `adb` (USB or Wireless Debugging).

### 1. Allow Windows Firewall Ports (One-Time Setup)
Run **PowerShell as Administrator** on Windows to allow inbound Reverse TLS and UDP media from the phone on Private networks:

```powershell
New-NetFirewallRule -DisplayName "PhonePeriph TLS Inbound" -Direction Inbound -Protocol TCP -LocalPort 47801 -Action Allow -Profile Private
New-NetFirewallRule -DisplayName "PhonePeriph UDP Media" -Direction Inbound -Protocol UDP -LocalPort 47802 -Action Allow -Profile Private
```

> **Future Windows Installer Note:** Automated creation of these `TCP 47801` / `UDP 47802` (`Private` profile) firewall rules during elevated installation (and removal on uninstall) is a tracked requirement for the future Windows installer (see [docs/DECISIONS.md](docs/DECISIONS.md) D45).

### 2. Build & Install the Android App
From the repository root in PowerShell:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
cd Phone
.\gradlew.bat :protocol:test :app:testDebugUnitTest :app:assembleDebug
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r app\build\outputs\apk\debug\app-debug.apk
```

### 3. Run the Windows Agent
From the repository root:

```powershell
dotnet test windows\PcAgent.sln
dotnet run --project windows\Agent\PhonePeriph.Agent.csproj
```

Or launch the built executable directly: `windows\Agent\bin\Debug\net8.0-windows\PhonePeriph.Agent.exe`.

- The agent runs in the **Windows system tray** (single-instance) with a **Fluent Design (`WPF-UI` + Mica)** desktop dashboard.
  - **First-run / unpaired behavior:** When no phone is paired yet (`hasPairedPhone: false`), the main window opens automatically and prompts you to click **Show QR Code**.
  - **Paired behavior:** Starts quietly in the system tray; left-click or double-click the tray icon to open the dashboard, or right-click for quick audio toggles, **Show QR Code...**, and **Settings & Logs...**.
- **Tray icon status dot colors:**
  - **Gray** — `Idle` (waiting for phone)
  - **Amber** — `Connecting` or `Needs action on phone`
  - **SkyBlue** — `Authenticating`
  - **Green** — `Connected`
  - **Red-Orange** — `Reconnecting`

### 4. Pair Phone & PC (QR Code)
Make sure your phone and PC are on the same LAN Wi-Fi (or connected via USB tethering):

1. On **Windows**, click **Show QR Code** in the welcome window (or right-click the tray icon -> **Show QR Code...**).
2. On **Android**, open **PhonePeriph**:
   - Complete the first-launch setup checklist (**Notifications**, **Microphone**, optional **Quick Settings Tile** and **Background Battery**) and tap **Continue to Pairing**.
   - Tap **Scan QR Code** and scan the QR code on your PC screen *(uses Google Code Scanner, no Camera permission needed; if unavailable, click **Copy Pairing URI** on Windows and use **Paste Pairing URI** on Android)*.
3. Once paired, the Windows window transitions to the live dashboard and the Android home screen shows your paired PC. Tap **Connect** on the phone (or use the **PhonePeriph** Quick Settings tile) to connect.

To switch PCs or re-pair after regenerating the PC certificate/secret, open **Settings** (gear icon) -> **Unpair** on the phone and scan the new QR code.

### 5. Using Each Feature

Each feature card on Android and Windows displays a live status pill (**Off**, **Enabled**, **Starting...**, **Working**, or an inline permission/prerequisite action such as **Grant**, **Allow Cast**, or **Get VB-Cable**). Advanced tuning (presets, codec, frame size, bitrates, jitter buffer, UDP/TCP, diagnostics, and live logs) lives under the **Settings** (gear icon) screen on both platforms.

- **Quality & Latency Presets (Settings -> Audio & Quality):**
  - **Low Latency:** `Opus` `10 ms` frames, `48/128 kbps`, complexity `5`, FEC `off`, `20 ms` jitter target, `4 ms` Air Mouse poll.
  - **Balanced (Default):** `Opus` `20 ms` frames, `32/96 kbps`, complexity `5`, FEC `on`, `60 ms` jitter target, `8 ms` Air Mouse poll.
  - **High Quality:** `Opus` `20 ms` frames, `96/256 kbps`, complexity `10`, FEC `on`, `60 ms` jitter target, `8 ms` Air Mouse poll.
  - **Lossless PCM16:** Uncompressed `PCM16` `20 ms` frames over TLS TCP, `40 ms` jitter target, `8 ms` Air Mouse poll (Air Mouse stays on UDP).

- **Mic (Phone -> PC Virtual Mic):**
  1. Toggle **Mic** on from either the PC tray menu, **Show log & settings**, or the phone app.
  2. In Windows **Sound -> Input** or your target app (**Discord**, **Teams**, **OBS**, **Audacity**), select **CABLE Output (VB-Audio Virtual Cable)** as the microphone.
  3. On the phone (or PC **Show log & settings**), adjust **Gain** or switch input source between `MIC` and `VOICE_COMMUNICATION` (`V_COMM` on phone).
  4. *No VB-Cable?* Set `"useWavFileSink": true` in `%AppData%\PhonePeriph\config.json` to record captured mic audio to `%AppData%\PhonePeriph\mic-capture.wav` instead.

- **PC Audio (PC -> Phone Speaker):**
  - Toggle **PC Audio** on. Windows default playback audio streams to your phone speaker or connected headphones (controlled by the phone's **Media** volume). Switching Windows default output devices (e.g., plugging/unplugging PC headphones) switches loopback capture automatically.

- **Phone Audio (Phone -> PC Speakers):**
  1. Toggle **Phone Audio** on.
  2. Approve the Android screen/audio capture consent dialog when prompted. If the app was backgrounded when toggled from the PC, tap **Cast Audio** in the `PhonePeriph LinkService` notification or **Grant Cast Consent** in the app's `NeedsUserAction` banner.
  3. Audio plays through your Windows default speakers mixed with normal PC audio. If **PC Audio** is also enabled, Windows automatically excludes PhonePeriph's own output (`ProcessExcludingLoopback`) to prevent echo.

- **Air Mouse:**
  1. Tap **Air Mouse** on the phone home screen (automatically starts the mouse feature in `< 200 ms` and stops it when you press **Back** or lock/background the phone).
  2. Press and hold the **HOLD TO MOVE** pad while tilting/pointing the phone to move the PC cursor; release to pause cursor motion.
  3. Use **LEFT** and **RIGHT** for clicks, double-clicks, and drag-and-drop (hold **LEFT** + **HOLD TO MOVE**), and drag vertically on the **SCROLL** strip to scroll.
  4. Tune **Mouse Sensitivity** and **Mouse Deadzone** in the debug panel (or in Windows **Show log & settings**), or switch axis presets (`Yaw (-Z,-X)`, `Roll (+Y,-X)`, `X <-`, `Y <-`, `Inv`, `Scroll:Std`/`Scroll:Inv`).

- **Keyboard:**
  1. Tap **Keyboard** on the phone home screen (auto-starts/stops with screen lifecycle).
  2. Focus any non-elevated window on Windows and type normally (supports live text, swipe/autocorrect, and emoji).
  3. Use the top rows for sticky modifiers (`Ctrl+`, `Alt+`, `Shift+`, `Win+` combined with your next key), standalone modifier taps (`Ctrl`, `Alt`, `Shift`, `Win`), and special keys (`Esc`, `Tab`, `Enter`, `Bksp`, `Del`, `←`, `↑`, `↓`, `→`).

### 6. Recommended Daily Setup

- **Windows Autostart:** Open **Settings & Logs** -> **General** -> toggle **Start with Windows** (`HKCU\...\Run`).
- **Auto USB Tethering & Seamless Handover (Lower Latency than Wi-Fi):**
  1. **Android:** Enable **Developer options** (**Settings** -> **About device** -> **Version** -> tap **Build number** 7 times), then set **Settings** -> **System & update** -> **Developer options** -> **Default USB configuration** to **USB tethering**.
  2. **Windows 11 Interface Metric (keeps PC internet on Wi-Fi/Ethernet while PhonePeriph uses USB):**
     With USB tethering plugged in, run **PowerShell as Administrator**:
     ```powershell
     Get-NetIPInterface -AddressFamily IPv4 | Where-Object ConnectionState -eq 'Connected' | Format-Table ifIndex, InterfaceAlias, InterfaceMetric, AutomaticMetric -AutoSize
     # Replace "Ethernet 2" with your USB RNDIS adapter alias if different:
     Set-NetIPInterface -InterfaceAlias "Ethernet 2" -AddressFamily IPv4 -InterfaceMetric 500
     Set-NetIPInterface -InterfaceAlias "Ethernet 2" -AddressFamily IPv6 -InterfaceMetric 500
     Get-NetRoute -DestinationPrefix "0.0.0.0/0" -AddressFamily IPv4 | Sort-Object RouteMetric
     ```
     *(Alternatively via `Win + R` -> `ncpa.cpl` -> USB RNDIS adapter **Properties** -> **TCP/IPv4** and **TCP/IPv6** -> **Advanced...** -> uncheck **Automatic metric** and set **Interface metric** to `500`.)*
- **Android / OxygenOS 16 Background Survival:**
  1. Tap **Battery** in PhonePeriph (or **Settings** -> **Apps** -> **App management** -> **PhonePeriph** -> **Battery usage**) and set **Power consumption control** to **Allow background activity**.
  2. Turn **Manage app if unused** to **Off**.
  3. **Lock PhonePeriph in Recents** (open Recents -> card menu -> **Lock**). Even without locking, `LinkService` sets `android:stopWithTask="false"` and automatically recovers after abrupt OS kills unless **Stop service** was explicitly tapped; locking in Recents prevents OEM `o-kill(40)` from interrupting active `MediaProjection` (`Phone Audio`) sessions.

---

## Configuration & Logs

- **Config directory:** Open **Settings & Logs** -> **General** -> **Open Folder** (`%AppData%\PhonePeriph\`).
  - `config.json` — device identity, pairing secret, pairing state (`hasPairedPhone`), last known host/port, audio/UDP/Opus preferences, and synchronized shared settings.
  - `pc-cert.pfx` — auto-generated ECDSA certificate used for Reverse TLS pinning.
  - `logs\agent-YYYY-MM-DD.log` — daily rolling Windows agent logs (also viewable in **Settings & Logs** -> **Diagnostics & Logs**).
- **Android logs:** Open **Settings** (gear icon) -> **Live Logs** (2000-line in-app ring buffer with search & copy) and `adb logcat` (`PhonePeriph/*`).

Key `config.json` options:

| Key | Default | Purpose |
| :--- | :--- | :--- |
| `virtualMicDeviceName` | `"CABLE Input"` | Windows playback device name used by `VbCableSink` |
| `useWavFileSink` | `false` | Write incoming phone mic audio to WAV instead of VB-Cable |
| `wavSinkOutputPath` | `""` | Custom WAV output path (defaults to `%AppData%\PhonePeriph\mic-capture.wav`) |
| `listenPort` | `47801` | Inbound Reverse TLS TCP port |
| `udpPort` | `47802` | `AES-256-GCM` UDP media port |
| `preferOpus` | `true` | Use Concentus Opus (`kind = 1`) instead of raw PCM16 |
| `preferUdpMedia` | `true` | Route audio frames & air mouse motion over encrypted UDP |
| `usbInterfacePatterns` | `["RNDIS", "Remote NDIS", "Android", "USB Ethernet"]` | Adapter description/name patterns matched for USB wake beacons & tether routing |
| `allowLegacyPlaintextOutbound` | `false` | Legacy Stage 3–9 outbound plaintext TCP fallback (`47800`) |

---

## Troubleshooting

- **Phone cannot connect over Wi-Fi:** Ensure both devices are on the same subnet (no AP/client isolation), Windows network profile is **Private**, and inbound rules for `TCP 47801` and `UDP 47802` are enabled.
- **`TLS certificate pin mismatch`:** Occurs if `%AppData%\PhonePeriph\pc-cert.pfx` was deleted/regenerated on Windows. Tap **Unpair** on the phone and re-scan the QR code from **Pair Phone (QR)...**.
- **Feature stays in `NeedsUserAction`:** Tap the action button in the Android error banner or notification (**Grant Permission**, **Grant Cast Consent**, or **Start from Foreground**).
- **Mouse or keyboard stops working in a specific Windows app:** Windows **UIPI** blocks synthetic `SendInput` into elevated (Administrator) windows such as Task Manager or elevated PowerShell when `PhonePeriph.Agent.exe` runs un-elevated. Focus a normal window or run the agent elevated if needed.
- **Second phone shows `PC busy (<DeviceName>)`:** Another phone is already connected to this PC. Either keep using the active phone (the second phone stays in standby and connects automatically if the first disconnects), or click **Switch to \<Phone\>** in the Windows tray menu or **Show log & settings** window to hand over immediately.

---

## Repository Map

```text
.
├── AGENT.md             # Project charter, constraints, and working agreement
├── README.md            # Setup, usage guide, repository map, and test commands
├── .gitignore           # Android Studio & Visual Studio ignore rules
├── docs/
│   ├── DECISIONS.md     # Architectural & API decisions log
│   ├── PROTOCOL.md      # Wire protocol specification (single source of truth)
│   └── SPIKES.md        # Real-device spike results (S1–S7b)
├── protocol-vectors/    # Shared cross-platform protocol test vectors
├── android/
│   └── protocol/        # Pure JVM Kotlin protocol module (:protocol, no Android deps)
├── windows/
│   ├── PcAgent.sln      # Windows .NET 8 solution (Protocol + Agent + Tests)
│   ├── PhonePeriph.sln  # Protocol-only solution
│   ├── Protocol/        # PhonePeriph.Protocol (.NET 8 class library)
│   ├── Protocol.Tests/  # PhonePeriph.Protocol.Tests (xUnit suite)
│   ├── Agent/           # PhonePeriph.Agent (WinForms tray app, net8.0-windows)
│   └── Agent.Tests/     # PhonePeriph.Agent.Tests (xUnit suite)
└── Phone/               # Android Studio Gradle root (:app + :protocol)
```

---

## Development & Test Commands

```powershell
# Android protocol + app unit tests + debug APK
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
cd Phone
.\gradlew.bat :protocol:test :app:testDebugUnitTest :app:assembleDebug

# Windows protocol + agent unit tests
dotnet test windows\PcAgent.sln
```

### Stage History
- **Stage 0 — Scaffolding:** Repo structure, docs (`AGENT.md`, `DECISIONS.md`, `PROTOCOL.md`, `SPIKES.md`), `.gitignore`.
- **Stage 1 — Protocol Only:** `docs/PROTOCOL.md`, `protocol-vectors/`, Kotlin `:protocol`, `.NET 8` `PhonePeriph.Protocol`.
- **Stage 2A / 2B — Skeletons:** Android Hilt/Room/Compose/`LinkService` + `LogBuffer`; Windows tray app, `config.json`, rolling logs.
- **Stage 3 — Link & Session:** TCP session framing, mutual auth, Ping/Pong, 60 s RTT stats, reconnect backoff.
- **Stage 4 — Phone Mic -> PC Virtual Mic (`S1`, `S2`):** Android mic capture + Windows `VbCableSink` / `WavFileSink`.
- **Stage 5 — PC Audio -> Phone Speaker:** `WasapiLoopbackSource` (`IMMNotificationClient`) + Android `AudioTrack` jitter/drift control.
- **Stage 6 — Phone Audio -> PC + Loop Prevention (`S3`, `S4`):** Audio-only `MediaProjection`, `WasapiDefaultRenderSink`, `ProcessExcludingLoopback`.
- **Stage 7 — Automatic Discovery & Transport Switching:** USB tether + mDNS + seamless higher-priority migration.
- **Stage 8 — Shared Settings & Feature Orchestration:** Synchronized `SettingsDocument`, `FeatureOrchestrator`, tray toggles, `NeedsUserAction`.
- **Stage 9 — Air Mouse & Keyboard:** Gyroscope air mouse, live diff keyboard + sticky modifiers, `SendInput` + UIPI warning, screen-lifecycle auto-start.
- **Stage 10 — Reverse TLS, QR Pairing, Opus & Encrypted UDP:** Outbound TLS 1.2/1.3 cert pinning, QR pairing, Concentus Opus, `AES-256-GCM` UDP media, signed USB wake beacons.
- **S7b — Background Kill Recovery:** `android:stopWithTask="false"` + `LinkServiceRecoveryPolicy` for automatic `START_STICKY` recovery after OS kills while respecting explicit **Stop service**.

### Realistic Lifecycle Mode Verification Checklist (Quick Settings Tile, Empty Recents, Auto-Stop)
1. **Empty Recents & Opt-In Boot Start:** Install the APK, open `PhonePeriph` once (confirm **Start on phone boot** is **Off** by default), press Home/Back and open Android **Recents** — confirm no `PhonePeriph` card remains in Recents. Reboot the phone and confirm no `PhonePeriph LinkService` notification appears automatically.
2. **1-Tap Quick Settings Tile:** Swipe down Android Quick Settings, edit tiles, and add **PhonePeriph**. With the Windows Agent running, tap the **PhonePeriph** tile once: confirm `LinkService` starts without opening `MainActivity` (Recents remains empty), connects within `0.1–2 s`, and the tile subtitle updates to the PC name. Long-press the tile to verify `MainActivity` opens via `QS_TILE_PREFERENCES`.
3. **Auto-Stop on PC Exit / Windows Shutdown:** With the phone connected, right-click the Windows tray icon -> **Exit** (or shut down / sign out of Windows). Confirm the phone receives `Bye("pc_shutdown")`, stops `LinkService`, removes the notification, and resets the Quick Settings tile to `Off` without manual interaction.
4. **Auto-Stop on 3-Minute Unreachable Timeout:** Start `LinkService` via the Quick Settings tile while the PC Agent is closed, leave it disconnected for 3 minutes (`180 s`), and confirm `LinkService` logs `PC unreachable for 180s; auto-stopping LinkService` and clears the notification automatically.

### Modern UI Verification Checklist (Material 3 + Windows 11 Fluent)
1. **Unpaired First Launch:** Clear app data on Android and delete `config.json` on Windows. Launch Windows Agent -> verify `MainWindow` opens automatically with **Show QR Code**. Launch Android -> verify the first-launch permission checklist (Notifications, Microphone, Quick Settings Tile, Battery) flows cleanly into the **Pair with your PC** screen.
2. **Paired Quiet Tray & Dashboard:** Pair via QR code -> verify Windows switches to the live dashboard (and on next launch starts quietly in the system tray with the monochrome PhonePeriph icon + status dot). Verify Android skips onboarding and opens directly to the Material 3 Home dashboard (Dynamic Color on Android 12+).
3. **Feature Statuses & Missing Prerequisites:** On Windows without VB-Cable installed, verify **Phone Microphone** shows `VB-Cable required` with **Get VB-Cable** / **Recheck** actions. On Android with Microphone permission denied, verify **Phone Microphone** / **Phone Audio** indicate `Permission needed` with a working **Grant** / **Open Settings** action.
4. **Foreground Notification & Settings/Logs:** Connect and toggle features -> verify the Android ongoing notification displays the monochrome icon, `"Connected to <PC>"`, active feature summary, and contextual actions. Open **Settings** (gear icon) on both apps to verify advanced audio/network settings and live logs are cleanly separated from the main dashboard.

See [docs/PROTOCOL.md](docs/PROTOCOL.md), [docs/DECISIONS.md](docs/DECISIONS.md), and [docs/SPIKES.md](docs/SPIKES.md) for protocol details, architectural decisions, and real-device verification logs.
