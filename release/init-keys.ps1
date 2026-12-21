# Run once from PowerShell 7 on the Windows signing account.
$ErrorActionPreference = 'Stop'
$dir = Join-Path $env:LOCALAPPDATA 'AnyToss-Signing'
$null = New-Item -ItemType Directory -Force -Path $dir
$pub = Join-Path $PSScriptRoot '../core/src/main/resources/anytoss-update.pub'
$manifest = Join-Path $dir 'manifest.dpapi'
$password = Join-Path $dir 'android.dpapi'
$store = Join-Path $dir 'android.p12'
foreach ($file in $manifest,$password,$store,$pub) {
    if (Test-Path -LiteralPath $file) { throw "Refusing to replace $file" }
}
function Protect-SigningBytes([byte[]]$bytes,[string]$path) {
    [IO.File]::WriteAllBytes($path,[Security.Cryptography.ProtectedData]::Protect($bytes,$null,'CurrentUser'))
}
$key = [Security.Cryptography.ECDsa]::Create([Security.Cryptography.ECCurve+NamedCurves]::nistP256)
try {
    $env:ANYTOSS_SIGN_PASSWORD = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
    Protect-SigningBytes ([Text.Encoding]::UTF8.GetBytes($env:ANYTOSS_SIGN_PASSWORD)) $password
    & keytool -genkeypair -keystore $store -storetype PKCS12 -alias anytoss -storepass:env ANYTOSS_SIGN_PASSWORD -keyalg RSA -keysize 3072 -validity 12000 -dname 'CN=AnyToss, O=JY-Johnson'
    if ($LASTEXITCODE) { throw 'Android key generation failed' }
    Protect-SigningBytes $key.ExportPkcs8PrivateKey() $manifest
    $null = New-Item -ItemType Directory -Force -Path (Split-Path $pub)
    Set-Content -LiteralPath $pub -Value ([Convert]::ToBase64String($key.ExportSubjectPublicKeyInfo())) -Encoding ascii -NoNewline
} finally {
    $key.Dispose()
    Remove-Item Env:ANYTOSS_SIGN_PASSWORD -ErrorAction SilentlyContinue
}
