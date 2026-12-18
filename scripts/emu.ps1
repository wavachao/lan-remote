# Android 15 Emulator helper for LAN Remote Control
# Configure ANDROID_HOME (or ANDROID_SDK_ROOT), optional ANDROID_AVD_HOME and ANDROID_AVD_NAME.
# Usage: pwsh -File scripts\emu.ps1 <command> [args]
# Commands: start | wait | stop | devices | install <apk> | shot <out.png> | tap <x> <y> | swipe <x1> <y1> <x2> <y2> [ms] | key <code> | text <str> | dump <out.xml> | log [filter] | clear

param(
  [Parameter(Position = 0)][string]$Command = "devices",
  [Parameter(Position = 1)][string]$A1 = "",
  [Parameter(Position = 2)][string]$A2 = "",
  [Parameter(Position = 3)][string]$A3 = "",
  [Parameter(Position = 4)][string]$A4 = "",
  [Parameter(Position = 5)][string]$A5 = ""
)

$ErrorActionPreference = "Continue"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$sdk = if ($env:ANDROID_HOME -and (Test-Path $env:ANDROID_HOME)) {
  $env:ANDROID_HOME
} elseif ($env:ANDROID_SDK_ROOT -and (Test-Path $env:ANDROID_SDK_ROOT)) {
  $env:ANDROID_SDK_ROOT
} elseif ($env:LOCALAPPDATA -and (Test-Path (Join-Path $env:LOCALAPPDATA "Android\Sdk"))) {
  Join-Path $env:LOCALAPPDATA "Android\Sdk"
} else {
  ""
}

if ($sdk -and (Test-Path "$sdk\platform-tools\platform-tools\adb.exe")) {
  $adb = "$sdk\platform-tools\platform-tools\adb.exe"
} elseif ($sdk -and (Test-Path "$sdk\platform-tools\adb.exe")) {
  $adb = "$sdk\platform-tools\adb.exe"
} else {
  $adbCmd = Get-Command adb -ErrorAction SilentlyContinue
  $adb = if ($adbCmd) { $adbCmd.Source } else { "adb" }
}

$emu = if ($sdk -and (Test-Path "$sdk\emulator\emulator.exe")) {
  "$sdk\emulator\emulator.exe"
} else {
  $emuCmd = Get-Command emulator -ErrorAction SilentlyContinue
  if ($emuCmd) { $emuCmd.Source } else { "emulator" }
}

$avdName = if ($env:ANDROID_AVD_NAME) {
  $env:ANDROID_AVD_NAME
} else {
  $list = @(& $emu -list-avds 2>$null | Where-Object { $_.Trim() -ne "" })
  if ($list.Count -gt 0) { $list[0].Trim() } else { "android15" }
}

$serial = "emulator-5554"
$logDir = Join-Path $repoRoot ".local\emu"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null

function Adb { & $adb -s $serial @args }

switch ($Command) {
  "env" {
    Write-Output "ADB=$adb"
    Write-Output "SDK=$sdk"
    Write-Output "JAVA_HOME=$env:JAVA_HOME"
    Write-Output "AVD=$avdName"
  }
  "devices" {
    & $adb devices -l
  }
  "start" {
    $running = (& $adb devices) -match "^emulator-5554\s+device"
    if ($running) {
      Write-Output "emulator-5554 already running"
      exit 0
    }
    Start-Process -FilePath $emu -ArgumentList @(
      "-avd", $avdName,
      "-no-snapshot-save",
      "-no-boot-anim",
      "-gpu", "swiftshader_indirect",
      "-no-audio",
      "-netdelay", "none",
      "-netspeed", "full"
    ) -RedirectStandardOutput "$logDir\emulator.stdout.log" -RedirectStandardError "$logDir\emulator.stderr.log" -WindowStyle Hidden
    Write-Output "Started emulator $avdName (logs in $logDir)"
  }
  "wait" {
    & $adb wait-for-device
    $deadline = (Get-Date).AddSeconds(180)
    while ((Get-Date) -lt $deadline) {
      $boot = (& $adb -s $serial shell getprop sys.boot_completed 2>$null).Trim()
      if ($boot -eq "1") {
        Write-Output "emulator-5554 booted and ready"
        exit 0
      }
      Start-Sleep -Seconds 2
    }
    Write-Error "Timed out waiting for emulator-5554 boot"
    exit 1
  }
  "stop" {
    Adb emu kill 2>$null
    Write-Output "Sent kill to emulator-5554"
  }
  "install" {
    Adb install -r -g $A1
  }
  "shot" {
    $out = if ($A1) { $A1 } else { "$logDir\shot.png" }
    $parent = Split-Path -Parent $out
    if ($parent) { New-Item -ItemType Directory -Force -Path $parent | Out-Null }
    $p = New-Object System.Diagnostics.Process
    $p.StartInfo.FileName = $adb
    $p.StartInfo.Arguments = "-s $serial exec-out screencap -p"
    $p.StartInfo.UseShellExecute = $false
    $p.StartInfo.RedirectStandardOutput = $true
    $p.Start() | Out-Null
    $fs = [System.IO.File]::Create($out)
    $p.StandardOutput.BaseStream.CopyTo($fs)
    $fs.Close()
    $p.WaitForExit()
    Write-Output "Saved screenshot to $out ($((Get-Item $out).Length) bytes)"
  }
  "tap" {
    Adb shell input tap $A1 $A2
  }
  "swipe" {
    $dur = if ($A5) { $A5 } else { "300" }
    Adb shell input swipe $A1 $A2 $A3 $A4 $dur
  }
  "key" {
    Adb shell input keyevent $A1
  }
  "text" {
    Adb shell input text $A1
  }
  "dump" {
    $out = if ($A1) { $A1 } else { "$logDir\ui.xml" }
    Adb shell uiautomator dump /sdcard/window_dump.xml
    Adb pull /sdcard/window_dump.xml $out
  }
  "log" {
    if ($A1) { Adb logcat -d | Select-String $A1 | Select-Object -Last 100 }
    else { Adb logcat -d -t 100 }
  }
  "clear" {
    Adb logcat -c
  }
  default {
    Write-Error "Unknown command: $Command"
    exit 1
  }
}
