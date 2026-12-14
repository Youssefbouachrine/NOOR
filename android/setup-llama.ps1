# Clone ggml-org/llama.cpp into android/third_party/llama.cpp for on-device SmolVLM-500M.

$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$targetDir = Join-Path $scriptDir "third_party\llama.cpp"

if (Test-Path $targetDir) {
    Write-Host "llama.cpp already exists at $targetDir" -ForegroundColor Yellow
    exit 0
}

New-Item -ItemType Directory -Path (Split-Path -Parent $targetDir) -Force | Out-Null
git clone --depth 1 https://github.com/ggml-org/llama.cpp.git $targetDir
Write-Host "Cloned llama.cpp into $targetDir" -ForegroundColor Green
