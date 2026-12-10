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
├── README.md            # Repository map and stage list
├── .gitignore           # Android Studio & Visual Studio ignore rules
├── docs/
│   ├── DECISIONS.md     # Architectural & API decisions log
│   ├── PROTOCOL.md      # Wire protocol specification (single source of truth)
│   └── SPIKES.md        # Real-device spike results (S1–S7)
├── protocol-vectors/    # Shared cross-platform protocol test vectors
├── android/
│   └── protocol/        # Pure JVM Kotlin protocol module (:protocol, no Android deps)
├── windows/
│   ├── PhonePeriph.sln  # Windows .NET 8 solution
│   ├── Protocol/        # PhonePeriph.Protocol (.NET 8 class library)
│   └── Protocol.Tests/  # PhonePeriph.Protocol.Tests (xUnit suite)
├── Phone/               # Android Studio Gradle root (includes :app and :protocol)
└── PC/                  # Reserved initial Windows placeholder directory
```

## Stage List

- **Stage 0 — Scaffolding** *(done)*: Repo structure, docs stubs (`DECISIONS.md`, `PROTOCOL.md`, `SPIKES.md`), `.gitignore`, `README.md`, and git initialization.
- **Stage 1 — Protocol Only** *(current)*: `docs/PROTOCOL.md` single source of truth, `protocol-vectors/` golden vectors, pure JVM `android/protocol` (`:protocol`), and `.NET 8` `windows/Protocol` (`PhonePeriph.Protocol`). No sockets, no UI.
- **Stage 2 — Phone Mic -> PC Virtual Mic**: Transport layer + foreground service mic capture on Android 16 (S1, S7) and VB-Cable sink on Windows (S2).
- **Stage 3 — PC Audio -> Phone Speaker**: Windows process loopback with exclusion (S4) and Android audio playback.
- **Stage 4 — Phone Audio -> PC Speakers**: `AudioPlaybackCapture` (S3) and PC playback mixing.
- **Stage 5 — Air Mouse & Keyboard (HID)**: Gyroscope air mouse and keyboard input from phone to PC.
- **Stage 6 — Hardening & Diagnostics**: End-to-end latency/drift measurement, ring-buffer/rolling-file logging, and OxygenOS resilience verification.

## How to Run and Manual Test

Stage 1 implements the **wire protocol only** (no sockets, no UI). Both test suites verify byte-for-byte parity against the shared golden vectors in `protocol-vectors/`.

### 1. Run Kotlin / Android Build & Protocol Tests
From PowerShell (using Android Studio's JBR if `JAVA_HOME` is not set globally):
```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
cd Phone
.\gradlew.bat :protocol:test :app:assembleDebug :app:testDebugUnitTest
```

### 2. Run Windows (.NET 8) Build & Protocol Tests
```powershell
dotnet test windows\PhonePeriph.sln
```

### 3. Manual Verification Checklist (Human)
1. Confirm both commands above pass with zero errors.
2. Review [docs/PROTOCOL.md](docs/PROTOCOL.md) (including Section 9 byte-level worked example) and confirm it matches `protocol-vectors/*.json`.
3. Confirm `android/protocol` has no Android dependencies in `android/protocol/build.gradle.kts`.
