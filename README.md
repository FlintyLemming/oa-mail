# OA Mail

Native Android placeholder application built with Kotlin, Jetpack Compose, and Material 3 Expressive.

## App Identity

- Release package name: `moe.flinty.oamail` (`OA Mail`)
- Debug package name: `moe.flinty.oamail.debug` (`OA Mail Preview`)

## Release Signing

Copy `keystore.properties.example` to `keystore.properties` at the repository root and point it to your local release keystore outside the repository. `keystore.properties` is ignored by Git.

## Build

```bash
./gradlew assembleDebug
./gradlew assembleRelease
./gradlew testDebugUnitTest
```
