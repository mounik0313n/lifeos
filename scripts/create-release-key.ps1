# Creates VaultFlow's single release keystore and signing.properties OUTSIDE the repo.
# Run this script yourself — never share or commit the generated files or passwords.
$ErrorActionPreference = 'Stop'

$keysDir = 'C:\Dev\lifeos-keys'
$keystorePath = Join-Path $keysDir 'vaultflow-release.jks'
$propsPath = Join-Path $keysDir 'signing.properties'
$mappingsDir = Join-Path $keysDir 'mappings'
$keyAlias = 'vaultflow-release'

if (Test-Path $keystorePath) {
    throw "Keystore already exists at $keystorePath. Aborting so it is never overwritten."
}
if (Test-Path $propsPath) {
    throw "signing.properties already exists at $propsPath. Aborting so it is never overwritten."
}

New-Item -ItemType Directory -Force -Path $keysDir | Out-Null
New-Item -ItemType Directory -Force -Path $mappingsDir | Out-Null

function New-StrongPassword {
    param([int]$Length = 32)
    $chars = 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_'
    $bytes = New-Object byte[] $Length
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
    } finally {
        $rng.Dispose()
    }
    -join ($bytes | ForEach-Object { $chars[$_ % $chars.Length] })
}

$storePassword = New-StrongPassword -Length 32
# PKCS12 keystores use the same password for the store and the key entry.
$keyPassword = $storePassword

$keytool = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
if (-not (Test-Path $keytool)) {
    $found = Get-Command keytool -ErrorAction SilentlyContinue
    if ($found) { $keytool = $found.Source } else { throw 'keytool not found. Ensure JDK 21 is installed and on PATH.' }
}

& $keytool -genkeypair `
    -v `
    -keystore $keystorePath `
    -alias $keyAlias `
    -keyalg RSA `
    -keysize 4096 `
    -validity 10000 `
    -dname "CN=VaultFlow, O=Personal, C=IN" `
    -storetype PKCS12 `
    -storepass $storePassword `
    -keypass $keyPassword

if ($LASTEXITCODE -ne 0) {
    throw "keytool failed with exit code $LASTEXITCODE"
}

$escapedStoreFile = $keystorePath.Replace('\', '\\')
$propsContent = @"
storeFile=$escapedStoreFile
storePassword=$storePassword
keyAlias=$keyAlias
keyPassword=$keyPassword
"@
[System.IO.File]::WriteAllText($propsPath, $propsContent, [System.Text.UTF8Encoding]::new($false))

Write-Host ""
Write-Host "=== VaultFlow Release Key Created ===" -ForegroundColor Green
Write-Host "Keystore:    $keystorePath"
Write-Host "Properties:  $propsPath"
Write-Host "Mappings:    $mappingsDir"
Write-Host "Key alias:   $keyAlias"
Write-Host ""
Write-Host "WRITE THESE PASSWORDS DOWN (offline paper backup) AND BACK UP $keysDir TO USB:" -ForegroundColor Yellow
Write-Host "storePassword = $storePassword"
Write-Host "keyPassword   = $keyPassword"
Write-Host ""
Write-Host "Next: reply 'key created' in the chat. Do NOT paste passwords into chat."
