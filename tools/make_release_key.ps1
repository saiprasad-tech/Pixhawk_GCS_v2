# Creates the release signing key for Pixhawk GCS and the settings file app/build.gradle.kts reads
# (~/.android/pixhawk-gcs-keystore.properties, next to the key: outside the project, so it is never
# committed or synced to the cloud with it). Run it once, from the repository root:
#   powershell -ExecutionPolicy Bypass -File tools\make_release_key.ps1
#
# The password is typed here and handed to keytool through an environment variable, never on the
# command line. Back up BOTH the .jks file and the password: every future update of the app must
# be signed with this same key, and a lost key cannot be recovered.
param(
    [string]$KeyStore = (Join-Path $env:USERPROFILE '.android\pixhawk-gcs-release.jks'),
    [string]$Alias = 'pixhawkgcs',
    [string]$Name = 'saiprasad-tech'
)
$ErrorActionPreference = 'Stop'
$props = Join-Path $env:USERPROFILE '.android\pixhawk-gcs-keystore.properties'
if (Test-Path $KeyStore) { throw "$KeyStore already exists. Delete or move it first if you really want a new key." }

$keytool = @(
    (Join-Path $env:JAVA_HOME 'bin\keytool.exe'),
    'C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe'
) | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
if (-not $keytool) { throw 'keytool not found: install Android Studio or set JAVA_HOME to a JDK.' }

function Read-Plain([string]$prompt) {
    $s = Read-Host $prompt -AsSecureString
    $b = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($s)
    try { [Runtime.InteropServices.Marshal]::PtrToStringBSTR($b) } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($b) }
}
$p1 = Read-Plain 'Choose a key password (at least 8 characters)'
$p2 = Read-Plain 'Type it again'
if ($p1 -ne $p2) { throw 'The passwords do not match.' }
if ($p1.Length -lt 8) { throw 'Use at least 8 characters.' }

New-Item -ItemType Directory -Force (Split-Path $KeyStore) | Out-Null
$env:PGCS_KEY_PASS = $p1
try {
    & $keytool -genkeypair -keystore $KeyStore -storetype PKCS12 -alias $Alias -keyalg RSA -keysize 4096 `
        -validity 10000 -dname "CN=$Name, O=Pixhawk GCS" -storepass:env PGCS_KEY_PASS -keypass:env PGCS_KEY_PASS
    if ($LASTEXITCODE -ne 0) { throw "keytool failed ($LASTEXITCODE)" }
} finally { Remove-Item Env:PGCS_KEY_PASS -ErrorAction SilentlyContinue }

$store = $KeyStore -replace '\\', '/'
@("storeFile=$store", "storePassword=$p1", "keyAlias=$Alias", "keyPassword=$p1") |
    Set-Content -Path $props -Encoding ascii
Write-Host ""
Write-Host "Release key created: $KeyStore"
Write-Host "Build settings written: $props"
Write-Host "Back up the .jks file and your password somewhere safe now."
