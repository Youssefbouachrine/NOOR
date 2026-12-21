# Export yolov8n.pt to ONNX (320x320 for fast mobile CPU inference)
# and copy it into android/app/src/main/assets/yolov8n.onnx

param(
    [string]$ModelPath = "D:\Allan\Downloads\yolov8n.pt",
    [int]$ImgSize = 320
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path $ModelPath)) {
    Write-Error "Model not found at $ModelPath"
}

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$assetsDir = Join-Path $scriptDir "app\src\main\assets"
New-Item -ItemType Directory -Path $assetsDir -Force | Out-Null

Write-Host "Ensuring ultralytics + onnx are installed..." -ForegroundColor Cyan
python -m pip install --quiet --upgrade ultralytics onnx

$tempDir = Join-Path $env:TEMP "noor_yolo_export"
New-Item -ItemType Directory -Path $tempDir -Force | Out-Null
$tempPt = Join-Path $tempDir "yolov8n.pt"
Copy-Item $ModelPath $tempPt -Force

Push-Location $tempDir
try {
    python -c "from ultralytics import YOLO; YOLO('yolov8n.pt').export(format='onnx', imgsz=$ImgSize, simplify=False)"
    $onnxOut = Join-Path $tempDir "yolov8n.onnx"
    $dest = Join-Path $assetsDir "yolov8n.onnx"
    Copy-Item $onnxOut $dest -Force
    Write-Host "Exported $dest (imgsz=$ImgSize)" -ForegroundColor Green
} finally {
    Pop-Location
}
