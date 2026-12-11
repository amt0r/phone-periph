# PhonePeriph Wire Protocol Specification (`v1`)

> **Single Source of Truth:** This document defines the wire protocol between the Android peripheral (`Phone`) and the Windows host (`PC`). Both implementations (`android/protocol` in Kotlin and `windows/Protocol` in C#) MUST conform byte-for-byte to this specification and pass all vectors in `protocol-vectors/`.

---

## 1. General Conventions

1. **Byte Order:** All multi-byte integer fields (`u16`, `u32`, `u64`, `i16`) and PCM16 audio samples MUST be encoded in **little-endian (LE)** byte order.
2. **Signedness:**
   - `u8`, `u16`, `u32`, `u64` are unsigned integers (`8`, `16`, `32`, `64` bits).
   - `i16` is signed two's complement `16`-bit integer (`-32768..32767`).
3. **Strings:** All text strings (JSON control messages, `deviceId`, keyboard UTF-8 text) MUST be **UTF-8** without BOM.
4. **Base64:** Standard Base64 (RFC 4648 alphabet `A-Z`, `a-z`, `0-9`, `+`, `/`, with `=` padding).
5. **Compatibility & Non-Fatal Rules:**
   - Unknown channels MUST be ignored (skip `payloadLength` bytes after header validation), **never fatal**.
   - Unknown JSON object fields in control messages MUST be ignored, **never fatal**.
   - Unknown control message types (`"t"` values not recognized by the receiver) MUST be ignored, **never fatal**.
   - Unknown keyboard `op` codes MUST be ignored, **never fatal**.
   - Reserved header flag bits (`bits 1..15`) MUST be set to `0` by senders and ignored by receivers.

---

## 2. Framing Layer

Every message on the byte stream is encoded as a **Frame** consisting of a fixed **16-byte header** immediately followed by **`payloadLength` payload bytes**. There is no delimiter or trailer between frames; frames are concatenated back-to-back on the stream.

### 2.1 Header Layout (16 bytes, Little-Endian)

| Offset | Size | Type | Field | Description |
|---:|---:|---|---|---|
| `0` | `4` | `u32` LE | `payloadLength` | Byte length of `payload` only (does **not** include the 16-byte header). Range `0..1048576`. |
| `4` | `1` | `u8` | `channel` | Logical channel ID (`0..255`). |
| `5` | `1` | `u8` | `kind` | Channel sub-format / payload kind (`0` for all MVP channels; `1..255` reserved). |
| `6` | `2` | `u16` LE | `flags` | Bitfield of frame flags (`bit 0` = `0x0001` gap/silence; `bits 1..15` reserved = `0`). |
| `8` | `8` | `u64` LE | `timestampUs` | Sender monotonic clock timestamp in microseconds (`0..2^64-1`). |
| `16` | `payloadLength` | `byte[]` | `payload` | Raw channel payload bytes. |

### 2.2 Frame Size Limits & Error Handling

- **Maximum Payload Length (`MAX_PAYLOAD_LENGTH`):** `1 MiB` = `1,048,576` bytes (`1024 * 1024`, `0x00100000`).
- **Oversize Rule:** If a decoded header specifies `payloadLength > 1048576`, it is a **fatal protocol error**. The receiver MUST **immediately** raise a protocol error and close the transport connection without attempting to allocate or read `payloadLength` bytes.
- **Streaming Tolerance:** Transport reads may deliver arbitrary chunk sizes (including 1 byte at a time, partial headers, partial payloads, or multiple coalesced frames in one read). A decoder MUST buffer incomplete frames until all `16 + payloadLength` bytes are available and emit every complete frame in arrival order.
- **Zero-Length Payload:** `payloadLength == 0` is valid (e.g., audio gap/silence frames with `flags & 0x0001 != 0`). As soon as the 16-byte header with `payloadLength == 0` is received, the frame is complete and MUST be emitted immediately without waiting for additional bytes.

### 2.3 Header `flags` Bitmask

| Bit | Mask | Name | Meaning |
|---:|---:|---|---|
| `0` | `0x0001` | `FLAG_GAP_OR_SILENCE` | Valid on audio channels (`1..3`): marks a silence/comfort-gap interval. Payload MAY be empty (`payloadLength == 0`) or zero-filled PCM16. |
| `1..15` | `0xFFFE` | *(reserved)* | MUST be `0` when sending; receivers MUST ignore reserved bits. |

### 2.4 Header `kind` Field

- In protocol `v1` (MVP), `kind` MUST be `0` for all defined channels (`0..5`).
- `kind` values `1..255` are reserved for future per-channel sub-formats (e.g., alternative encodings). If a receiver encounters an unrecognized `kind` on a known channel, it MUST ignore the frame (non-fatal) rather than closing the connection.

---

## 3. Channel Allocation

| Channel ID | Name | Direction | Payload Format |
|---:|---|---|---|
| `0` | `control` | Bidirectional | UTF-8 JSON object with `"t"` type discriminator (`kind = 0`). |
| `1` | `mic` | Phone -> PC | Raw PCM16 LE interleaved audio (`20 ms` per non-empty frame). |
| `2` | `pcAudio` | PC -> Phone | Raw PCM16 LE interleaved audio (`20 ms` per non-empty frame). |
| `3` | `phoneAudio` | Phone -> PC | Raw PCM16 LE interleaved audio (`20 ms` per non-empty frame). |
| `4` | `mouse` | Phone -> PC | 7-byte little-endian air-mouse / pointer delta struct. |
| `5` | `keyboard` | Phone -> PC | `u8 op` + UTF-8 text or `u16` LE virtual-key code. |
| `6..15` | *(reserved)* | — | Reserved for future non-video features. Ignored if received. |
| `16..255` | *(reserved: video/future)* | — | Reserved for video and future extensions (out of MVP scope). Ignored if received. |

Frames received on any unknown or unimplemented channel (including `6..255`) MUST still have their 16-byte header validated against `MAX_PAYLOAD_LENGTH` (`1 MiB`), have their `payloadLength` bytes consumed from the stream, and then be discarded without error.

---

## 4. Control Channel (`channel = 0`, `kind = 0`)

Each frame on channel `0` carries a single **UTF-8 JSON object** with a required string field `"t"` identifying the message type.

### 4.1 JSON Compatibility Rules

- `"t"` MAY appear at any key position inside the JSON object (implementations MUST NOT assume `"t"` is the first key).
- Unknown JSON fields inside any control object MUST be ignored.
- An unknown `"t"` string MUST be ignored (decoded as an unknown/ignored control message), **never fatal**.
- Non-object JSON (arrays, primitives), malformed JSON, missing `"t"`, non-string `"t"`, or a known message type missing a required field is a **protocol error** on channel `0`.

### 4.2 Control Message Types

#### 1. `Hello`
Exchanged by both peers immediately after transport connection opens, before authentication.
```json
{
  "t": "Hello",
  "v": 1,
  "deviceId": "pc-win11-01",
  "deviceName": "Workstation",
  "nonce": "EBESExQVFhcYGRobHB0eHw==",
  "caps": ["mic", "pcAudio", "phoneAudio", "mouse", "keyboard"]
}
```
- `v` (integer, required, `>= 1`): Maximum protocol version supported by sender (`1` for MVP).
- `deviceId` (string, required, non-empty): Persistent unique device identifier (e.g., UUID string). MUST NOT be empty.
- `deviceName` (string, required): Human-readable device display name.
- `nonce` (string, required): Standard Base64 encoding of **16 cryptographically random bytes** (`24` Base64 chars). Receivers MUST verify that Base64 decoding succeeds and produces exactly `16` bytes.
- `caps` (array of strings, optional on decode / defaults to `[]`, always included on send): Capability identifiers supported by the sender. Standard MVP capability names: `"mic"`, `"pcAudio"`, `"phoneAudio"`, `"mouse"`, `"keyboard"`.

#### 2. `AuthProof`
Sent by each peer after receiving the peer's `Hello` to prove knowledge of the pre-shared 32-byte `secret`.
```json
{
  "t": "AuthProof",
  "proof": "NrwVenTWFU4zI+b7ttGaAycosZuGrJ0qK5TB1G7WTRE="
}
```
- `proof` (string, required): Standard Base64 encoding of the `32`-byte HMAC-SHA256 authentication tag (`44` Base64 chars).

#### 3. `AuthOk`
Sent after successfully verifying the peer's `AuthProof`.
```json
{ "t": "AuthOk" }
```

#### 4. `AuthFail`
Sent when handshake validation or `AuthProof` verification fails, immediately before closing the connection.
```json
{
  "t": "AuthFail",
  "reason": "invalid_proof"
}
```
- `reason` (string, required): Diagnostic reason code/message (e.g., `"invalid_proof"`, `"unsupported_version"`, `"invalid_nonce"`).

#### 5. `Ping`
Keepalive / round-trip latency probe.
```json
{
  "t": "Ping",
  "id": 42
}
```
- `id` (integer, required, `64`-bit integer): Sender-chosen correlation ID.

#### 6. `Pong`
Response to `Ping`, echoing the same `id`.
```json
{
  "t": "Pong",
  "id": 42
}
```
- `id` (integer, required, `64`-bit integer): Copied verbatim from the corresponding `Ping.id`.

#### 7. `StartFeature`
Requests starting a feature stream and declares its parameters.
```json
{
  "t": "StartFeature",
  "feature": "mic",
  "params": {
    "sampleRate": 48000,
    "channels": 1,
    "codec": "pcm16"
  }
}
```
- `feature` (string, required): Feature identifier (`"mic"`, `"pcAudio"`, `"phoneAudio"`, `"mouse"`, `"keyboard"`).
- `params` (JSON object, optional on decode / defaults to `{}`): Feature-specific parameters. For audio features (`"mic"`, `"pcAudio"`, `"phoneAudio"`), `params` MUST contain:
  - `sampleRate` (integer): Sample rate in Hz (e.g., `48000`, `44100`, `16000`).
  - `channels` (integer): Channel count (`1` = mono, `2` = stereo).
  - `codec` (string): `"pcm16"` (`"opus"` reserved for future use).

#### 8. `StopFeature`
Requests stopping an active feature stream.
```json
{
  "t": "StopFeature",
  "feature": "mic"
}
```
- `feature` (string, required): Feature identifier.

#### 9. `FeatureState`
Reports lifecycle state changes of a feature back to the peer.
```json
{
  "t": "FeatureState",
  "feature": "mic",
  "state": "running",
  "detail": "48kHz mono"
}
```
- `feature` (string, required): Feature identifier.
- `state` (string, required): Lifecycle state (e.g., `"starting"`, `"running"`, `"stopped"`, `"needs_user_action"`, `"error"`).
- `detail` (string or null, optional): Optional human-readable status, required action code (e.g., `"MEDIA_PROJECTION_CONSENT"` when `state == "needs_user_action"` on `"phoneAudio"`), or error detail.

#### 10. `Settings`
Synchronizes shared configuration state between peers.
```json
{
  "t": "Settings",
  "version": 7,
  "updatedBy": "pc-win11-01",
  "doc": {
    "micGainDb": 0,
    "airMouseSensitivity": 1.25,
    "autoConnect": true
  }
}
```
- `version` (integer, required, `64`-bit integer): Monotonic settings revision number.
- `updatedBy` (string, required): `deviceId` (or role tag) of the peer that produced this revision.
- `doc` (JSON object, required): Arbitrary settings key/value object.

#### 11. `Bye`
Graceful session termination notification sent before closing the transport.
```json
{
  "t": "Bye",
  "reason": "user_disconnect"
}
```
- `reason` (string, optional on decode / defaults to `""`): Human-readable disconnect reason.

---

## 5. Mutual Authentication (`v1`, No Encryption in MVP)

PhonePeriph `v1` provides **mutual authentication** over an unencrypted local transport (USB tethering or trusted LAN Wi-Fi) using a pre-shared **256-bit (32-byte) secret** provisioned in both device configs as Base64.

### 5.1 Roles
- **`A` (Initiator / Connecting Side):** The **PC** (connects outbound to the listening phone).
- **`B` (Responder / Listening Side):** The **Phone** (accepts inbound connection).

### 5.2 Proof Formula
Both sides compute the HMAC-SHA256 tag over the canonical transcript input:

```text
input = UTF8("phoneperiph-v1")
     || nonceA                (16 raw bytes from Hello of A/PC)
     || nonceB                (16 raw bytes from Hello of B/phone)
     || UTF8(deviceIdA)       (UTF-8 bytes of Hello.deviceId from A/PC)
     || UTF8(deviceIdB)       (UTF-8 bytes of Hello.deviceId from B/phone)

proof = HMAC-SHA256(key = secret[32 bytes], message = input)  -> 32 bytes
```

Notes:
- `||` denotes raw byte concatenation with **no** separator or length prefix.
- `"phoneperiph-v1"` is the exact 14-byte ASCII prefix `70 68 6f 6e 65 70 65 72 69 70 68 2d 76 31`.
- `nonceA` and `nonceB` are the **decoded 16 raw bytes**, NOT their Base64 text strings.
- `secret` MUST be exactly **32 bytes** (`256` bits).
- `deviceIdA` and `deviceIdB` MUST be non-empty UTF-8 strings (UUIDs recommended).

### 5.3 Handshake Flow & Verification
1. Transport connects (`PC` -> `Phone`).
2. Both peers send `Hello` (containing their `v`, `deviceId`, `deviceName`, fresh random 16-byte `nonce`, and `caps`).
3. Upon receiving peer `Hello`:
   - Verify `peerHello.v >= 1`; otherwise send `AuthFail("unsupported_version")` and close.
   - Verify `peerHello.deviceId` is non-empty and `peerHello.nonce` decodes to exactly 16 bytes; otherwise send `AuthFail("invalid_hello")` and close.
   - Compute `negotiatedVersion = min(localHello.v, peerHello.v)`.
4. Each side computes `expectedProof = HMAC-SHA256(secret, input)` and sends `AuthProof(proof = Base64(expectedProof))`.
5. Each side decodes the peer's `AuthProof.proof` (must decode to exactly `32` bytes) and compares it to `expectedProof` using a **constant-time byte comparison**:
   - Kotlin/JVM: `java.security.MessageDigest.isEqual(expected, actual)`
   - C#/.NET: `System.Security.Cryptography.CryptographicOperations.FixedTimeEquals(expected, actual)`
6. If equal, the verifier sends `AuthOk`. If unequal or invalid Base64/length, it sends `AuthFail("invalid_proof")` and closes the connection.
7. Application feature frames (`channels 1..5`) and `StartFeature` / `StopFeature` / `Settings` MUST NOT be accepted until both sides have completed mutual authentication (`AuthOk` sent and received).

---

## 6. Version Negotiation & Graceful Degradation (`Hello.v` & `caps`)

1. **Negotiated Version:** After exchanging `Hello`, both peers compute:
   `negotiatedVersion = min(helloA.v, helloB.v)`
   If `negotiatedVersion < 1`, the peer sends `AuthFail("unsupported_version")` and closes.
2. **Capabilities (`caps`):** Each peer advertises the features/extensions it supports in `Hello.caps` (e.g. `["mic", "pcAudio", "phoneAudio", "mouse", "keyboard"]`). A feature SHOULD only be started if it is supported by the target peer's `caps`.
3. **How a Newer Peer (`v > 1`) Degrades to an Older Peer (`v = 1`):**
   - Because `Hello` is exchanged *before* `AuthProof`, a newer peer (e.g., `v = 2`) knows `negotiatedVersion = 1` prior to sending `AuthProof` or any feature frame.
   - When `negotiatedVersion == 1`, the newer peer MUST:
     - Use the `v1` authentication proof construction and handshake sequence.
     - Emit only `v1`-compatible control messages, header fields (`kind = 0`, `flags` bit 0 only), and `v1` audio/HID payload layouts.
     - Restrict active features to those advertised in the older peer's `caps` (e.g., do not start `v2`-only features or require `opus` if only `pcm16` is supported).
   - Conversely, if a newer peer sends optional additive JSON fields, unknown `"t"` control types, or frames on channels `6..255`, an older `v1` peer MUST ignore them without failing (Section 1.5).

---

## 7. Audio Channels (`1`, `2`, `3`)

- **Channels:**
  - `1` (`mic`): Phone microphone -> PC virtual microphone.
  - `2` (`pcAudio`): PC audio -> Phone speaker.
  - `3` (`phoneAudio`): Phone playback audio -> PC speakers.
- **Format:** Raw **PCM16 little-endian interleaved** signed 16-bit samples (`i16` LE). For stereo (`channels = 2`), sample order is `[Left0, Right0, Left1, Right1, ...]`.
- **Frame Duration:** Each non-empty audio frame MUST contain **exactly 20 ms** of audio:
  ```text
  samplesPerChannel = sampleRate * 20 / 1000
  payloadBytes      = samplesPerChannel * channels * 2
  ```
  Common frame sizes:
  - `48000 Hz`, `1 ch`, `pcm16`: `960 * 1 * 2 = 1920` bytes
  - `48000 Hz`, `2 ch`, `pcm16`: `960 * 2 * 2 = 3840` bytes
  - `44100 Hz`, `1 ch`, `pcm16`: `882 * 1 * 2 = 1764` bytes
  - `44100 Hz`, `2 ch`, `pcm16`: `882 * 2 * 2 = 3528` bytes
  - `16000 Hz`, `1 ch`, `pcm16`: `320 * 1 * 2 = 640` bytes
- **Stream Declaration:** `sampleRate`, `channels`, and `codec` (`"pcm16"`; `"opus"` reserved) MUST be declared in `StartFeature.params` before streaming begins on that channel.
- **Gap / Silence Marker:** Header `flags` bit 0 (`0x0001`). When set, the payload MAY be empty (`payloadLength == 0`), signaling a 20 ms comfort-silence/gap interval without wasting bandwidth.

---

## 8. HID Channels (`4` Mouse, `5` Keyboard)

### 8.1 Mouse (`channel = 4`, `kind = 0`, Phone -> PC)

Fixed **7-byte** little-endian payload:

| Offset | Size | Type | Field | Description |
|---:|---:|---|---|---|
| `0` | `2` | `i16` LE | `dx` | Relative horizontal pointer delta (`+` right, `-` left). |
| `2` | `2` | `i16` LE | `dy` | Relative vertical pointer delta (`+` down, `-` up). |
| `4` | `2` | `i16` LE | `wheel` | Relative vertical scroll wheel delta (`+` scroll up / away from user, `-` scroll down; e.g. Windows `WHEEL_DELTA = 120` units). |
| `6` | `1` | `u8` | `buttonsMask` | Bitmask of currently pressed buttons: `bit 0 (0x01)` = Left, `bit 1 (0x02)` = Right, `bit 2 (0x04)` = Middle; `bits 3..7` reserved (`0` on send, ignored on receive). |

### 8.2 Keyboard (`channel = 5`, `kind = 0`, Phone -> PC)

Variable-length payload starting with a 1-byte operation code `op`:

| Offset | Size | Type | Field | Description |
|---:|---:|---|---|---|
| `0` | `1` | `u8` | `op` | `1` = UTF-8 text input, `2` = `keyDown`, `3` = `keyUp`. Other values ignored. |
| `1` | `payloadLength - 1` | `byte[]` | `data` | Depends on `op` (see below). |

- **`op = 1` (`text`):** `data` is UTF-8 encoded text bytes (any valid UTF-8 length `>= 0`).
- **`op = 2` (`keyDown`):** `data` is a `2`-byte `u16` LE Windows Virtual-Key code (`VK_*`, e.g., `0x000D` for `VK_RETURN`). Total payload length MUST be `3` bytes.
- **`op = 3` (`keyUp`):** `data` is a `2`-byte `u16` LE Windows Virtual-Key code (`VK_*`). Total payload length MUST be `3` bytes.
- **`op` outside `1..3`:** Receivers MUST ignore unrecognized `op` codes (non-fatal).

---

## 9. Byte-Level Worked Example

This worked example encodes a control `Ping` frame (`id = 42`) sent at `timestampUs = 1,000,000` (`1.0 s`), and also computes the mutual-auth `AuthProof` for the sample session in `protocol-vectors/auth_vectors.json`.

### 9.1 Frame Worked Example (`control_ping_worked_example`)

- **Fields:**
  - `channel` = `0` (`control`)
  - `kind` = `0`
  - `flags` = `0` (`0x0000`)
  - `timestampUs` = `1,000,000` = `0x00000000000F4240`
  - `payload` = UTF-8 string `{"t":"Ping","id":42}` (`20` bytes = `0x00000014`)
- **Payload Bytes (20 bytes, UTF-8):**
  ```text
  7b 22 74 22 3a 22 50 69 6e 67 22 2c 22 69 64 22 3a 34 32 7d
  {  "  t  "  :  "  P  i  n  g  "  ,  "  i  d  "  :  4  2  }
  ```
- **Header Bytes (16 bytes, Little-Endian):**
  - Bytes `0..3` (`u32` LE `payloadLength = 20 = 0x00000014`): `14 00 00 00`
  - Byte `4` (`u8 channel = 0`): `00`
  - Byte `5` (`u8 kind = 0`): `00`
  - Bytes `6..7` (`u16` LE `flags = 0`): `00 00`
  - Bytes `8..15` (`u64` LE `timestampUs = 0x00000000000F4240`): `40 42 0f 00 00 00 00 00`
- **Complete Wire Frame (36 bytes total):**
  ```text
  Offset  Bytes                                             Meaning
  00..03  14 00 00 00                                       payloadLength = 20 (u32 LE)
  04      00                                                channel = 0 (control)
  05      00                                                kind = 0
  06..07  00 00                                             flags = 0 (u16 LE)
  08..15  40 42 0f 00 00 00 00 00                           timestampUs = 1000000 (u64 LE)
  16..35  7b 22 74 22 3a 22 50 69 6e 67 22 2c 22 69 64 22   payload = {"t":"Ping","id":42}
          3a 34 32 7d
  ```
  Full concatenated hex:
  `140000000000000040420f00000000007b2274223a2250696e67222c226964223a34327d`

### 9.2 Auth Proof Worked Example (`worked_example_ascii`)

- `secret` (32 bytes, hex): `000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f`
  - Base64: `AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=`
- `nonceA` (16 bytes from PC, hex): `101112131415161718191a1b1c1d1e1f`
  - Base64: `EBESExQVFhcYGRobHB0eHw==`
- `nonceB` (16 bytes from phone, hex): `202122232425262728292a2b2c2d2e2f`
  - Base64: `ICEiIyQlJicoKSorLC0uLw==`
- `deviceIdA` (`"pc-win11-01"`): `70632d77696e31312d3031` (11 bytes)
- `deviceIdB` (`"phone-op11-01"`): `70686f6e652d6f7031312d3031` (13 bytes)
- Concatenated HMAC input (`14 + 16 + 16 + 11 + 13 = 70` bytes, hex):
  `70686f6e657065726970682d7631101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f70632d77696e31312d303170686f6e652d6f7031312d3031`
- `HMAC-SHA256(secret, input)` (32 bytes, hex):
  `36bc157a74d6154e3323e6fbb6d19a032728b19b86ac9d2a2b94c1d46ed64d11`
- Base64 `AuthProof.proof`:
  `NrwVenTWFU4zI+b7ttGaAycosZuGrJ0qK5TB1G7WTRE=`
