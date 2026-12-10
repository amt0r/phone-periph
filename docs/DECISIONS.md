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
