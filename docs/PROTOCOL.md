# PhonePeriph Wire Protocol (Stub)

> **Single Source of Truth:** This document defines the wire protocol between the Android app and the Windows PC app.
>
> **Compatibility Rules:**
> - Unknown channels and unknown fields MUST be ignored, never fatal.
> - Channels `16+` are reserved for video (out of scope for MVP).

## Status
Stage 0 stub — framing, authentication/pairing, channel multiplexing, and feature payload schemas will be defined in upcoming stages and verified against `protocol-vectors/`.

## Planned Sections
1. Transport & Framing
2. Handshake & Authentication
3. Channel Allocation (`0..15` MVP, `16+` reserved)
4. Audio Channels (Phone Mic -> PC, PC Audio -> Phone, Phone Audio -> PC)
5. HID Channels (Air Mouse / Gyroscope, Keyboard)
6. Control & Telemetry (Heartbeat, Clock/Latency Stats)
7. Test Vectors (`protocol-vectors/`)
