# CHARTER - PhonePeriph

## Product
Use an Android phone as a PC peripheral over USB tethering or LAN Wi-Fi:
1. phone microphone -> PC virtual microphone
2. PC audio -> phone speaker
3. phone audio -> PC speakers (mixed by Windows with PC audio)
4. air mouse (gyroscope) and 5. keyboard, phone -> PC
Test devices: OnePlus 11 on Android 16 (compileSdk/targetSdk 36); Windows 11 PC.

## Product Goal
PhonePeriph is a full-featured consumer peripheral product: clean, intuitive, modern English UI on both Android (Material 3 with Dynamic Color) and Windows (Windows 11 Fluent Design + system tray), with clear pairing, permission guidance, per-feature live statuses, and advanced settings/diagnostics tucked cleanly into Settings.

## Hard constraints
- Android: Kotlin, coroutines/Flow, Hilt, Room (KSP), Jetpack Compose (Material 3 with Dynamic Color). No ADB, no dependency on USB debugging, no root, no video/camera/screen capture.
- Windows: C# .NET 8, WPF + `WPF-UI` Fluent Design + WinForms system tray integration, NAudio. No kernel drivers. Virtual mic = VB-Cable installed manually by the user. Any future Windows installer/packaging stage MUST configure inbound Windows Defender Firewall rules (`TCP 47801`, `UDP 47802`, `Private` profile) during elevated install and remove them on uninstall (see `docs/DECISIONS.md` D42 & D45).
- No cloud, no accounts, no analytics.
- Library versions and Android/Windows API behavior MUST be checked against official docs and current releases (use web search), not memory. Record non-obvious findings in docs/DECISIONS.md with a link.

## Architecture rules (extension seams exist from day one)
- Three layers: Transport (bytes) -> Session (frames, auth, channel mux) -> Features (plugins). Features never know which transport is used.
- Interfaces, mirrored in Kotlin and C#: Transport, EndpointResolver, Feature, FeatureRegistry (Hilt multibinding @IntoMap / DI collection), AudioCaptureBackend (only the 'Standard' impl now; a 'Privileged/ADB' impl must be addable without touching features), VirtualMicSink, AudioCodec (only PCM16 now), SettingsStore.
- docs/PROTOCOL.md is the single source of truth. Unknown channels and fields are ignored, never fatal. Channels 16+ are reserved for video.
- Android packages: transport, session, feature, audio, data (room), di, ui. UI never touches sockets or audio directly.
- Only :protocol is a separate Gradle module for now.

## Working agreement
- Do ONLY the current stage. If something outside scope is needed, note it in docs/DECISIONS.md and do not build it.
- Do not ask questions unless truly blocked: make the most reasonable assumption and write it in DECISIONS.md.
- Log every state change and connection event; log buffer/latency stats once per second. Android: in-app ring buffer (2000 lines) plus logcat. PC: log window plus rolling file.
- Never hide failures. If something does not work on OnePlus 11 / Android 16, record the exact exception or behavior, what you tried, and a fallback in docs/SPIKES.md.
- End of every stage: both projects build; protocol tests pass; README section 'how to run and manual test'; SPIKES.md entry; git commit 'stage N: ...'. Then STOP and summarize what the human must test.