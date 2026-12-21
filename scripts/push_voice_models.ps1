param(
    [string]$Serial = "",
    [string]$Package = "online.rayf.nonaime.debug",
    [string]$ModelRoot = ""
)

$ErrorActionPreference = "Stop"
$Workspace = Split-Path -Parent $PSScriptRoot

# Resolve adb from PATH, ANDROID_HOME, or local workspace fallback
$AdbCmd = Get-Command adb -ErrorAction SilentlyContinue
if ($AdbCmd) {
    $Adb = $AdbCmd.Source
} elseif ($env:ANDROID_HOME -and (Test-Path (Join-Path $env:ANDROID_HOME "platform-tools\adb.exe"))) {
    $Adb = Join-Path $env:ANDROID_HOME "platform-tools\adb.exe"
} elseif (Test-Path (Join-Path $Workspace "tools\platform-tools\adb.exe")) {
    $Adb = Join-Path $Workspace "tools\platform-tools\adb.exe"
} else {
    throw "adb.exe not found. Add platform-tools to PATH or set ANDROID_HOME."
}

if ([string]::IsNullOrWhiteSpace($ModelRoot)) {
    if ($env:MODEL_ROOT) {
        $ModelRoot = $env:MODEL_ROOT
    } else {
        $ModelRoot = Join-Path $Workspace "out\voice_models"
    }
}

$StreamingSrc = Join-Path $ModelRoot "streaming"
$RefineSrc = Join-Path $ModelRoot "refine"

if (!(Test-Path (Join-Path $StreamingSrc "encoder.int8.onnx")) -or !(Test-Path (Join-Path $RefineSrc "model.int8.onnx"))) {
    throw "Staged models not found under $ModelRoot. Pass -ModelRoot <dir> containing streaming/ and refine/."
}

$AdbArgs = @()
if ($Serial -ne "") {
    $AdbArgs += @("-s", $Serial)
}

Write-Host "Note: On Android 15+, FUSE external storage (/sdcard/Android/data) may restrict UID access for release builds."
Write-Host "For release APKs, prefer in-app import (.zip / .tar.bz2) in Settings -> Keyboard -> Voice Input."

$TargetBase = "/sdcard/Android/data/$Package/files/asr"
Write-Host "=== Pushing Two-Pass Offline ASR models to $TargetBase ==="
& $Adb @AdbArgs shell "mkdir -p '$TargetBase/streaming' '$TargetBase/refine'"
& $Adb @AdbArgs push (Join-Path $StreamingSrc "encoder.int8.onnx") "$TargetBase/streaming/"
& $Adb @AdbArgs push (Join-Path $StreamingSrc "decoder.onnx") "$TargetBase/streaming/"
& $Adb @AdbArgs push (Join-Path $StreamingSrc "joiner.int8.onnx") "$TargetBase/streaming/"
& $Adb @AdbArgs push (Join-Path $StreamingSrc "tokens.txt") "$TargetBase/streaming/"
if (Test-Path (Join-Path $StreamingSrc "bpe.model")) {
    & $Adb @AdbArgs push (Join-Path $StreamingSrc "bpe.model") "$TargetBase/streaming/"
}
& $Adb @AdbArgs push (Join-Path $RefineSrc "model.int8.onnx") "$TargetBase/refine/"
& $Adb @AdbArgs push (Join-Path $RefineSrc "tokens.txt") "$TargetBase/refine/"
& $Adb @AdbArgs shell "ls -lh '$TargetBase/streaming' '$TargetBase/refine'"
