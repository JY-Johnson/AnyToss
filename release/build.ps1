param([Parameter(Mandatory)][ValidateLength(1,2048)][string]$Notes)
$ErrorActionPreference='Stop'
Push-Location (Join-Path $PSScriptRoot '..')
try {
    $dir=Join-Path $env:LOCALAPPDATA 'AnyToss-Signing'
    function Read-SigningBytes([string]$name){
        $raw=[IO.File]::ReadAllBytes((Join-Path $dir $name))
        return ,([Security.Cryptography.ProtectedData]::Unprotect($raw,$null,'CurrentUser'))
    }
    function Get-AssetInfo([string]$path){
        return @{bytes=(Get-Item $path).Length;sha256=(Get-FileHash $path).Hash.ToLowerInvariant()}
    }
    $info=ConvertFrom-StringData (Get-Content -Raw core/src/main/resources/anytoss-version.properties)
    $v=$info.version
    if($v -notmatch '^\d+\.\d+\.\d+$'){throw 'Invalid version'}
    if(!$env:JAVA_HOME){$env:JAVA_HOME=Split-Path -Parent (Split-Path -Parent (Get-Command javac.exe).Source)}
    $apk="dist/AnyToss-$v.apk"
    $zip="dist/AnyToss-$v-Windows-x64.zip"
    $signer=Join-Path $env:ANDROID_HOME 'build-tools/35.0.0/apksigner.bat'
    .\gradlew.bat --configure-on-demand :desktop:test -Plarge :android:assembleRelease :android:lintRelease
    if($LASTEXITCODE){throw 'Gradle failed'}
    & .\windows\package.ps1
    try {
        $env:ANYTOSS_SIGN_PASSWORD=[Text.Encoding]::UTF8.GetString((Read-SigningBytes 'android.dpapi'))
        & $signer sign --ks "$dir/android.p12" --ks-key-alias anytoss --ks-pass env:ANYTOSS_SIGN_PASSWORD --v4-signing-enabled false --out $apk android/build/outputs/apk/release/android-release-unsigned.apk
        if($LASTEXITCODE){throw 'APK signing failed'}
    } finally {
        Remove-Item Env:ANYTOSS_SIGN_PASSWORD -ErrorAction SilentlyContinue
    }
    & $signer verify --print-certs $apk
    if($LASTEXITCODE){throw 'APK signature invalid'}
    $payload=[ordered]@{schema='AnyToss/1';version=$v;build=[int]$info.build;notes=$Notes
        android=Get-AssetInfo $apk
        windows=Get-AssetInfo $zip
    }
    $bytes=[Text.Encoding]::UTF8.GetBytes(($payload | ConvertTo-Json -Compress))
    $key=[Security.Cryptography.ECDsa]::Create()
    try {
        $read=0
        $key.ImportPkcs8PrivateKey((Read-SigningBytes 'manifest.dpapi'),[ref]$read)
        if([Convert]::ToBase64String($key.ExportSubjectPublicKeyInfo()) -cne (Get-Content -Raw core/src/main/resources/anytoss-update.pub).Trim()){
            throw 'Manifest signing key mismatch'
        }
        $signature=$key.SignData($bytes,[Security.Cryptography.HashAlgorithmName]::SHA256,[Security.Cryptography.DSASignatureFormat]::Rfc3279DerSequence)
        @{payload=[Convert]::ToBase64String($bytes);signature=[Convert]::ToBase64String($signature)} |
            ConvertTo-Json -Compress | Set-Content -Encoding utf8NoBOM dist/anytoss.json
    } finally { $key.Dispose() }
    Get-Item $apk,$zip,dist/anytoss.json | ForEach-Object {
        (Get-FileHash $_.FullName).Hash.ToLowerInvariant()+'  '+$_.Name
    } | Set-Content -Encoding ascii dist/SHA256SUMS.txt
} finally { Pop-Location }
