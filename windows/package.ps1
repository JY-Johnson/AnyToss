# Run with PowerShell 7, a complete JDK 17 or 21, and .NET SDK 9.
param([switch]$LocalTest)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
Push-Location $root
try {
    if (!$env:JAVA_HOME) {
        $env:JAVA_HOME = Split-Path -Parent (Split-Path -Parent (Get-Command javac.exe).Source)
    }
    $jlink = Join-Path $env:JAVA_HOME 'bin/jlink.exe'
    if (!(Test-Path -LiteralPath $jlink)) { throw 'JAVA_HOME must point to a JDK' }
    .\gradlew.bat --configure-on-demand :desktop:jar
    if ($LASTEXITCODE) { throw 'Java build failed' }

    $version = (ConvertFrom-StringData (Get-Content -Raw core/src/main/resources/anytoss-version.properties)).version
    if($version -notmatch '^\d+\.\d+\.\d+$'){throw 'Invalid version'}
    $out = if($LocalTest){"dist/local/$version"}else{"dist"}
    $target = Join-Path $root "$out/AnyToss-$version-Windows-x64"
    if(Test-Path $target){
        $backup=Join-Path $root ("build/previous-" + [guid]::NewGuid())
        Move-Item -LiteralPath $target -Destination $backup
    }
    $zip = "$target.zip"
    $runtime = Join-Path $target 'runtime'
    $null = New-Item -ItemType Directory -Force -Path $target
    dotnet publish windows/AnyToss.csproj -c Release -r win-x64 --self-contained true -p:Version=$version -p:RuntimeFrameworkVersion=9.0.23 -p:DebugType=None -p:IncludeSourceRevisionInInformationalVersion=false -o $target
    if ($LASTEXITCODE) { throw 'Windows publish failed' }
    if (!(Test-Path -LiteralPath $runtime)) {
        & $jlink --add-modules java.base,java.desktop,java.logging,jdk.unsupported,jdk.charsets,jdk.crypto.ec,jdk.crypto.mscapi --strip-debug --no-header-files --no-man-pages --compress=2 --output $runtime
        if ($LASTEXITCODE) { throw 'JDK runtime build failed' }
    }
    foreach ($name in 'AnyToss.exe','AnyToss.jar','ui/index.html','ui/app.js','ui/collab.js','ui/i18n.js','ui/styles.css','ui/art.js','runtime/bin/keytool.exe','runtime/bin/java.exe') {
        if (!(Test-Path -LiteralPath (Join-Path $target $name))) { throw "Missing $name" }
    }
    & "$runtime/bin/java.exe" -jar "$target/AnyToss.jar"
    if ($LASTEXITCODE) { throw 'Bundled JRE failed' }
    $notes=Join-Path $target 'NOTICE.txt'
    Set-Content -LiteralPath (Join-Path $target 'AnyToss.portable') -Value $version -Encoding ascii
    $licenses = New-Item -Force -ItemType Directory (Join-Path $target 'licenses')
    Copy-Item third-party/* -Destination $licenses
    if(Test-Path LICENSE){Copy-Item LICENSE -Destination $target}
    if(Test-Path agent/anytoss_mcp.py){
        $agentDir=New-Item -ItemType Directory -Path "$target/agent" -Force
        Copy-Item agent/*.py,agent/*.md -Exclude 'test*' -Destination $agentDir
    }
    if(Test-Path relay/anytoss_relay.py){
        $relayDir=New-Item -ItemType Directory -Path "$target/relay" -Force
        Copy-Item relay/*.py,relay/*.md -Exclude 'test*' -Destination $relayDir
    }
    $nuget = if($env:NUGET_PACKAGES){$env:NUGET_PACKAGES}else{Join-Path $HOME '.nuget/packages'}
    Copy-Item "$nuget/microsoft.netcore.app.runtime.win-x64/9.0.23/LICENSE.TXT" "$licenses/dotnet.txt"
    Copy-Item "$nuget/microsoft.netcore.app.runtime.win-x64/9.0.23/THIRD-PARTY-NOTICES.TXT" "$licenses/dotnet-notices.txt"
    Copy-Item "$nuget/microsoft.windowsdesktop.app.runtime.win-x64/9.0.23/LICENSE" "$licenses/windowsdesktop.txt"
    Copy-Item "$nuget/microsoft.web.webview2/1.0.4402.50/LICENSE.txt" "$licenses/webview2.txt"
    Copy-Item "$nuget/microsoft.web.webview2/1.0.4402.50/NOTICE.txt" "$licenses/webview2-notices.txt"
    @(
        "AnyToss · 随传 | Windows x64 | $version"
        $(if($LocalTest){'Local test build | MPL-2.0'}else{"Source under MPL-2.0: https://github.com/JY-Johnson/AnyToss/tree/v$version"})
        'ZXing Core 3.5.4: Apache License 2.0, https://github.com/zxing/zxing'
        '解压整个目录后启动 AnyToss.exe。需要 Windows 系统组件 Microsoft Edge WebView2 Runtime。'
        'OpenJDK legal notices are included in runtime/legal/.'
        '.NET runtime and WebView2 SDK licensing: https://github.com/dotnet/runtime and https://www.nuget.org/packages/Microsoft.Web.WebView2/'
        'Gson and Error Prone annotations: Apache License 2.0, https://github.com/google/gson and https://github.com/google/error-prone'
    ) | Set-Content -LiteralPath $notes -Encoding utf8
    $tempZip = Join-Path $root ("build/AnyToss-" + [guid]::NewGuid() + '.zip')
    $null = New-Item -ItemType Directory -Path (Split-Path $tempZip) -Force
    [IO.Compression.ZipFile]::CreateFromDirectory($target,$tempZip,[IO.Compression.CompressionLevel]::Fastest,$true)
    [IO.File]::Move($tempZip,$zip,$true)
    Get-Item -LiteralPath $zip
} finally {
    Pop-Location
}
