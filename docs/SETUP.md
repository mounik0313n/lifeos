# VaultFlow Fresh Machine Setup

## Prerequisites
- **JDK 21** (Temurin recommended; ensure `JAVA_HOME` is set)
- **Android SDK** (`ANDROID_HOME`):
  - Platforms: `android-37.1` (for `compileSdk 37.1` / Compose Multiplatform `1.13.0`)
  - Build-Tools: `36.0.0`
  - Platform-Tools (`adb`)
  - Command-line Tools (latest)
- **Git**

## Gradle Wrapper Verification
- Gradle distribution: `9.9.4` (`gradle-9.9.4-bin.zip`)
  - `distributionSha256Sum`: `b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b`
- Wrapper JAR (`gradle/wrapper/gradle-wrapper.jar`) SHA-256:
  - `621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8`
  - Verified against Gradle's official published checksum for `9.9.4`.

### Network Timeout / CDN Redirect Workaround
On some networks Java's `HttpURLConnection` times out following the redirect from `services.gradle.org`.
If `.\gradlew.bat --version` times out downloading the distribution:
1. Set `JAVA_OPTS=-Djava.net.preferIPv4Stack=true` and retry.
2. If it still times out, download `https://services.gradle.org/distributions/gradle-9.9.4-bin.zip` using `curl.exe` or a browser, verify its SHA-256 equals `b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b`, and copy it into the directory Gradle created under `%USERPROFILE%\.gradle\wrapper\dists\gradle-9.9.4-bin\<hash>\`.

## Local Configuration
Create `local.properties` (git-ignored) in the repo root:
```properties
sdk.dir=C\:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
```

## Git Pre-Commit Hook
Install the local guardrail hook so commits run `.\gradlew.bat check` automatically:
```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\install-hooks.ps1
```

## Release Signing
See [SIGNING.md](SIGNING.md). Development uses **debug builds only** until hardening phase H3. `check` works without the keystore; `assembleDebug`, `installDebug`, `assembleRelease`, and `installRelease` fail closed if `C:\Dev\lifeos-keys\signing.properties` is missing (debug variants are signed with the persistent keystore so H3 is an in-place upgrade).

## Common Commands
- Run all checks: `.\gradlew.bat check`
- Run Desk with Compose Hot Reload: `.\gradlew.bat :desk:hotRun --mainClass com.vaultflow.desk.MainKt --auto`
- Build release APKs (requires keystore): `.\gradlew.bat :androidCore:assembleRelease :androidLink:assembleRelease`
