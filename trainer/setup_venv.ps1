$ErrorActionPreference = "Stop"

$venvDir = Join-Path $PSScriptRoot ".venv"
$pythonCandidates = @(
    "$env:LOCALAPPDATA\Programs\Python\Python312\python.exe",
    "$env:LOCALAPPDATA\Programs\Python\Python310\python.exe",
    "python"
)

$basePython = $null
foreach ($cand in $pythonCandidates) {
    if ($cand -eq "python" -or (Test-Path $cand)) {
        $basePython = $cand
        break
    }
}

if (-not $basePython) {
    Write-Error "Python 3.10+ not found."
    exit 1
}

if (-not (Test-Path (Join-Path $venvDir "Scripts\python.exe"))) {
    Write-Host "Creating virtual environment in $venvDir using $basePython..."
    & $basePython -m venv $venvDir
}

$venvPip = Join-Path $venvDir "Scripts\pip.exe"
$venvPython = Join-Path $venvDir "Scripts\python.exe"

Write-Host "Installing trainer dependencies..."
& $venvPython -m pip install --upgrade pip
& $venvPip install -r (Join-Path $PSScriptRoot "requirements.txt")

Write-Host "`nReady! Next step:"
Write-Host "  $venvPython $PSScriptRoot\train_kws.py"
