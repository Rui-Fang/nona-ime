param(
    [string]$Serial = "",
    [string]$Package = "online.rayf.nonaime.debug"
)

$ErrorActionPreference = "Stop"
$Workspace = Split-Path -Parent $PSScriptRoot
$Adb = Join-Path $Workspace "tools\platform-tools\adb.exe"
$ModelRoot = Join-Path $Workspace "out\voice_models"
$StreamingSrc = Join-Path $ModelRoot "streaming"
$RefineSrc = Join-Path $ModelRoot "refine"
$TargetBase = "/sdcard/Android/data/$Package/files/asr"

if (!(Test-Path (Join-Path $StreamingSrc "encoder.int8.onnx")) -or !(Test-Path (Join-Path $RefineSrc "model.int8.onnx"))) {
    throw "Staged models not found under $ModelRoot. Run WSL staging first."
}

$AdbArgs = @()
if ($Serial -ne "") {
    $AdbArgs += @("-s", $Serial)
}

Write-Host "=== Pushing Two-Pass Offline ASR models to $TargetBase ==="
& $Adb @AdbArgs shell "mkdir -p '$TargetBase/streaming' '$TargetBase/refine'"
& $Adb @AdbArgs push (Join-Path $StreamingSrc "encoder.int8.onnx") "$TargetBase/streaming/"
& $Adb @AdbArgs push (Join-Path $StreamingSrc "decoder.onnx") "$TargetBase/streaming/"
& $Adb @AdbArgs push (Join-Path $StreamingSrc "joiner.int8.onnx") "$TargetBase/streaming/"
& $Adb @AdbArgs push (Join-Path $StreamingSrc "tokens.txt") "$TargetBase/streaming/"
& $Adb @AdbArgs push (Join-Path $StreamingSrc "bpe.model") "$TargetBase/streaming/"
& $Adb @AdbArgs push (Join-Path $RefineSrc "model.int8.onnx") "$TargetBase/refine/"
& $Adb @AdbArgs push (Join-Path $RefineSrc "tokens.txt") "$TargetBase/refine/"
& $Adb @AdbArgs shell "ls -lh '$TargetBase/streaming' '$TargetBase/refine'"
