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
├── android/             # Android application workspace
├── windows/             # Windows (.NET 8 WinForms tray) application workspace
├── Phone/               # Initial Android Studio project directory (if present)
└── PC/                  # Initial Windows project directory (if present)
```

## Stage List

- **Stage 0 — Scaffolding** *(current)*: Repo structure, docs stubs (`DECISIONS.md`, `PROTOCOL.md`, `SPIKES.md`), `.gitignore`, `README.md`, and git initialization. No application code.
- **Stage 1 — Protocol & Transport Core**: `:protocol` module + C# equivalent, framing/mux, test vectors, and connection/transport spikes (S5, S6).
- **Stage 2 — Phone Mic -> PC Virtual Mic**: Foreground service mic capture on Android 16 (S1, S7) and VB-Cable sink on Windows (S2).
- **Stage 3 — PC Audio -> Phone Speaker**: Windows process loopback with exclusion (S4) and Android audio playback.
- **Stage 4 — Phone Audio -> PC Speakers**: `AudioPlaybackCapture` (S3) and PC playback mixing.
- **Stage 5 — Air Mouse & Keyboard (HID)**: Gyroscope air mouse and keyboard input from phone to PC.
- **Stage 6 — Hardening & Diagnostics**: End-to-end latency/drift measurement, ring-buffer/rolling-file logging, and OxygenOS resilience verification.

## How to Run and Manual Test

Stage 0 contains **scaffolding only** (no application code or builds yet).

To verify Stage 0:
1. Check that `docs/DECISIONS.md`, `docs/PROTOCOL.md`, `docs/SPIKES.md` (with template and S1–S7), `.gitignore`, `README.md`, `protocol-vectors/`, `android/`, and `windows/` exist.
2. Check `git status` and `git log -1` to confirm a clean working tree and the `stage 0` commit.
