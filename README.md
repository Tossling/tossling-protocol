# tossling-protocol

What the Tossling apps send to each other: rooms, invites, messages and end-to-end encryption, as a Kotlin Multiplatform
module. the Android and iOS apps ([builds](https://github.com/Tossling/tossling-mobile-releases)) and
[tossling-desktop](https://github.com/Tossling/tossling-desktop) (Windows and Linux) build it from a git submodule, so
neither app depends on the other.

The wire format is described in
[PROTOCOL.md](https://github.com/Tossling/tossling-server/blob/main/docs/PROTOCOL.md) in the server repository.

## Layout

| Path | What it is |
| --- | --- |
| `kotlin/src/commonMain` | Messages, encryption, rooms, invites and project notifications, for every platform |
| `kotlin/src/jvmMain` | AES-GCM through `javax.crypto`, and the server client |
| `kotlin/src/iosMain` | AES-GCM through CryptoKit, and helpers for Swift. The framework is called `TosslingKit` |
| `kotlin/src/jvmTest/resources/vectors.json` | A copy of the server's `docs/vectors.json`, the file every implementation tests against |

Encryption goes through [cryptography-kotlin](https://github.com/whyoleg/cryptography-kotlin), except AES-GCM on the JVM.

## Build

JDK 21 is required. The iOS targets build only on a Mac.

```bash
./gradlew :protocol:jvmTest                 # JVM
./gradlew :protocol:iosSimulatorArm64Test   # iOS simulator, on a Mac
```

## Use it in an app

```bash
git submodule add https://github.com/Tossling/tossling-protocol.git external/tossling-protocol
```

```kotlin
// settings.gradle.kts
include(":protocol")
project(":protocol").projectDir = file("external/tossling-protocol/kotlin")
```

The app builds the module with its own version catalog `libs`, which must have every alias from
[`gradle/libs.versions.toml`](gradle/libs.versions.toml). The versions may differ.

## License

GPL-3.0, see LICENSE.
