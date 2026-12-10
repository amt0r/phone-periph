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
- **Hypothesis:** 
- **Setup:** 
- **Procedure:** 
- **Result:** 
- **Numbers:** 
- **Notes:** 
- **Fallback:** 
