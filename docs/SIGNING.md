# VaultFlow Release Signing

> [!NOTE]
> Under the 2026-12-24 **build first, harden later** policy, development uses **debug builds only** until hardening phase **H3**. Release builds and signing are deferred until H3.

Both `androidCore` (`com.vaultflow.core`) and `androidLink` (`com.vaultflow.link`) are signed
with a **single** release keystore stored **outside** the repository at:

```text
C:\Dev\lifeos-keys\vaultflow-release.jks
C:\Dev\lifeos-keys\signing.properties
```

## Creating the Keystore (First Time Only)
Run the helper script yourself in PowerShell (do not run it through an AI agent):

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\create-release-key.ps1
```

This creates:
- `C:\Dev\lifeos-keys\vaultflow-release.jks` (PKCS12, RSA 4096-bit, 10,000-day validity, alias `vaultflow-release`)
- `C:\Dev\lifeos-keys\signing.properties` (read at build time by Gradle only)
- `C:\Dev\lifeos-keys\mappings\` (archived R8 mapping files per release version)

Release builds **fail closed** if `signing.properties` is missing. Release never falls back to debug signing.

## Backup Requirements
> [!CAUTION]
> **If you lose `vaultflow-release.jks` or its passwords, Android will refuse to install future updates over the existing apps.** You would have to uninstall and reinstall, which wipes app-private data (including the air-gapped CORE database unless restored from an age-encrypted backup).

1. Copy `C:\Dev\lifeos-keys\vaultflow-release.jks` and `signing.properties` to an offline USB drive (encrypted volume recommended).
2. Store a second written copy of `storePassword` and `keyPassword` on paper in a safe physical location.
3. Never commit, sync to cloud drives, paste into AI chats, or store inside `C:\Dev\lifeos`.

## R8 Mapping Files
Each release build copies its R8 `mapping.txt` to:

```text
C:\Dev\lifeos-keys\mappings\<versionName>\androidCore-mapping.txt
C:\Dev\lifeos-keys\mappings\<versionName>\androidLink-mapping.txt
```

Keep these outside git alongside the keystore so local crash traces can be deobfuscated if needed.
