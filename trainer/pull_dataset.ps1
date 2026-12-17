param(
    [string]$TargetDir = "$PSScriptRoot\data"
)

$adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) {
    $adb = "adb"
}

$remoteDir = "/sdcard/Android/data/com.example.trolyao/files/kws_dataset"
New-Item -ItemType Directory -Force -Path $TargetDir | Out-Null

Write-Host "Checking connected device..."
& $adb get-state | Out-Null
if ($LASTEXITCODE -ne 0) {
    Write-Error "No ADB device connected. Plug in your phone with USB Debugging enabled."
    exit 1
}

Write-Host "Pulling dataset from $remoteDir -> $TargetDir"
& $adb pull "$remoteDir/." $TargetDir
if ($LASTEXITCODE -ne 0) {
    Write-Error "Failed to pull dataset. Record at least one sample in the app first."
    exit $LASTEXITCODE
}

Write-Host "`nSample counts per label:"
Get-ChildItem -Directory $TargetDir | ForEach-Object {
    $count = (Get-ChildItem -File $_.FullName -Filter "*.wav").Count
    Write-Host ("  {0,-20} {1} wav files" -f $_.Name, $count)
}
