# Per-user Windows installer for AnyToss · 随传 (no administrator privileges required).
param(
    [string]$Source = '',
    [string]$Target = (Join-Path $env:LOCALAPPDATA 'Programs\AnyToss'),
    [switch]$Launch,
    [switch]$Uninstall
)
$ErrorActionPreference = 'Stop'

function Remove-Shortcut([string]$Path) {
    if (Test-Path -LiteralPath $Path) { Remove-Item -LiteralPath $Path -Force }
}

$desktopShortcut = Join-Path ([Environment]::GetFolderPath('Desktop')) 'AnyToss 随传.lnk'
$startMenuDir = Join-Path ([Environment]::GetFolderPath('Programs')) 'AnyToss'
$startMenuShortcut = Join-Path $startMenuDir 'AnyToss 随传.lnk'

if ($Uninstall) {
    $running = Get-Process -Name 'AnyToss' -ErrorAction SilentlyContinue |
        Where-Object { $_.Path -and $_.Path.StartsWith($Target, [StringComparison]::OrdinalIgnoreCase) }
    if ($running) { throw '请先退出正在运行的 AnyToss 后再卸载。' }
    Remove-Shortcut $desktopShortcut
    Remove-Shortcut $startMenuShortcut
    if (Test-Path -LiteralPath $startMenuDir) {
        if ((Get-ChildItem -LiteralPath $startMenuDir | Measure-Object).Count -eq 0) {
            Remove-Item -LiteralPath $startMenuDir -Force
        }
    }
    if (Test-Path -LiteralPath $Target) { Remove-Item -LiteralPath $Target -Recurse -Force }
    Write-Host "已卸载程序目录：$Target（用户收件箱与本地配置已保留）"
    exit 0
}

if (-not $Source) {
    $dir = $PSScriptRoot
    $zip = Get-ChildItem -LiteralPath $dir -Filter 'AnyToss-*-Windows-x64.zip' -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($zip) {
        $Source = $zip.FullName
    } elseif (Test-Path -LiteralPath (Join-Path $dir 'AnyToss.exe')) {
        $Source = $dir
    } else {
        throw '未找到 Windows 安装包，请通过 -Source 指定 zip 文件或解压后的目录。'
    }
}

$resolved = (Resolve-Path -LiteralPath $Source).Path
$running = Get-Process -Name 'AnyToss' -ErrorAction SilentlyContinue |
    Where-Object { $_.Path -and $_.Path.StartsWith($Target, [StringComparison]::OrdinalIgnoreCase) }
if ($running) { throw '请先退出正在运行的 AnyToss 后再安装或覆盖升级。' }

$staging = Join-Path ([IO.Path]::GetTempPath()) ('anytoss-install-' + [guid]::NewGuid().ToString('N'))
$backup = $null
try {
    New-Item -ItemType Directory -Path $staging -Force | Out-Null
    if ((Get-Item -LiteralPath $resolved).PSIsContainer) {
        $appRoot = $resolved
    } else {
        [IO.Compression.ZipFile]::ExtractToDirectory($resolved, $staging)
        $exe = Get-ChildItem -LiteralPath $staging -Filter 'AnyToss.exe' -Recurse | Select-Object -First 1
        if (-not $exe) { throw '压缩包中缺少 AnyToss.exe' }
        $appRoot = $exe.DirectoryName
    }
    foreach ($req in 'AnyToss.exe','AnyToss.jar','ui\index.html','runtime\bin\java.exe') {
        if (-not (Test-Path -LiteralPath (Join-Path $appRoot $req))) { throw "安装包不完整，缺少 $req" }
    }
    $parent = Split-Path -Parent $Target
    New-Item -ItemType Directory -Path $parent -Force | Out-Null
    $next = Join-Path $parent ('AnyToss.staging.' + [guid]::NewGuid().ToString('N'))
    Copy-Item -LiteralPath $appRoot -Destination $next -Recurse -Force
    if (Test-Path -LiteralPath $Target) {
        $backup = Join-Path $parent ('AnyToss.previous.' + [guid]::NewGuid().ToString('N'))
        Move-Item -LiteralPath $Target -Destination $backup
    }
    try {
        Move-Item -LiteralPath $next -Destination $Target
    } catch {
        if ($backup -and (Test-Path -LiteralPath $backup) -and -not (Test-Path -LiteralPath $Target)) {
            Move-Item -LiteralPath $backup -Destination $Target
        }
        throw
    }

    $exePath = Join-Path $Target 'AnyToss.exe'
    $shell = New-Object -ComObject WScript.Shell
    New-Item -ItemType Directory -Path $startMenuDir -Force | Out-Null
    foreach ($lnkPath in $desktopShortcut, $startMenuShortcut) {
        $sc = $shell.CreateShortcut($lnkPath)
        $sc.TargetPath = $exePath
        $sc.WorkingDirectory = $Target
        $sc.IconLocation = "$exePath,0"
        $sc.Description = 'AnyToss · 随传'
        $sc.Save()
    }
    Write-Host "已安装 AnyToss 到：$Target"
    if ($backup) { Write-Host "旧版备份保留在：$backup" }
    if ($Launch) { Start-Process -FilePath $exePath -WorkingDirectory $Target }
} finally {
    if (Test-Path -LiteralPath $staging) { Remove-Item -LiteralPath $staging -Recurse -Force -ErrorAction SilentlyContinue }
}
