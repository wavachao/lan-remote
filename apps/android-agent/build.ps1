$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = (Resolve-Path (Join-Path $ScriptDir "..\..")).Path

# Resolve JDK 17+
$JavaHome = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) {
    $env:JAVA_HOME
} else {
    $javacCmd = Get-Command javac -ErrorAction SilentlyContinue
    if ($javacCmd) {
        Split-Path -Parent (Split-Path -Parent $javacCmd.Source)
    } else {
        ""
    }
}
$Javac = if ($JavaHome) { Join-Path $JavaHome "bin\javac.exe" } else { "" }
$Java = if ($JavaHome) { Join-Path $JavaHome "bin\java.exe" } else { "" }

if (-not $Javac -or -not (Test-Path $Javac)) {
    throw "javac not found. Set JAVA_HOME to a JDK 17+ installation or add javac to PATH."
}

# Resolve Android SDK
$AndroidSdk = if ($env:ANDROID_SDK_ROOT -and (Test-Path $env:ANDROID_SDK_ROOT)) {
    $env:ANDROID_SDK_ROOT
} elseif ($env:ANDROID_HOME -and (Test-Path $env:ANDROID_HOME)) {
    $env:ANDROID_HOME
} elseif ($env:LOCALAPPDATA -and (Test-Path (Join-Path $env:LOCALAPPDATA "Android\Sdk"))) {
    Join-Path $env:LOCALAPPDATA "Android\Sdk"
} else {
    ""
}

if (-not $AndroidSdk) {
    throw "Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT."
}

$AndroidJar = Join-Path $AndroidSdk "platforms\android-35\android.jar"
if (-not (Test-Path $AndroidJar)) {
    throw "android.jar not found at $AndroidJar"
}

$BuildToolsDir = Join-Path $AndroidSdk "build-tools"
$D8Bat = Get-ChildItem -Path $BuildToolsDir -Filter "d8.bat" -Recurse |
    Sort-Object FullName -Descending |
    Select-Object -First 1 -ExpandProperty FullName
if (-not $D8Bat) {
    throw "d8.bat not found under $BuildToolsDir"
}

$BuildDir = Join-Path $ScriptDir "build"
$ClassesDir = Join-Path $BuildDir "classes"
$DexOutDir = Join-Path $BuildDir "dex"
$TestClassesDir = Join-Path $BuildDir "test-classes"
$AgentDex = Join-Path $BuildDir "android-agent.dex"

if (Test-Path $BuildDir) {
    Remove-Item -Recurse -Force $BuildDir
}
New-Item -ItemType Directory -Force -Path $ClassesDir, $DexOutDir, $TestClassesDir | Out-Null

# 1. Compile Android agent sources against android-35/android.jar
$SrcFiles = Get-ChildItem -Path (Join-Path $ScriptDir "src") -Filter "*.java" -Recurse |
    Select-Object -ExpandProperty FullName

Write-Host "[1/3] Compiling $($SrcFiles.Count) Java sources against android-35..."
& $Javac -encoding UTF-8 -source 11 -target 11 -classpath $AndroidJar -d $ClassesDir @SrcFiles
if ($LASTEXITCODE -ne 0) {
    throw "javac failed with exit code $LASTEXITCODE"
}

# 2. Package classes into android-agent.dex via d8
$ClassFiles = Get-ChildItem -Path $ClassesDir -Filter "*.class" -Recurse |
    Select-Object -ExpandProperty FullName

Write-Host "[2/3] Packaging $($ClassFiles.Count) class files into android-agent.dex via d8..."
$env:JAVA_HOME = $JavaHome
& $D8Bat --min-api 29 --lib $AndroidJar --output $DexOutDir @ClassFiles
if ($LASTEXITCODE -ne 0) {
    throw "d8 failed with exit code $LASTEXITCODE"
}

$ClassesDex = Join-Path $DexOutDir "classes.dex"
if (-not (Test-Path $ClassesDex)) {
    throw "d8 did not produce $ClassesDex"
}
Copy-Item -Force $ClassesDex $AgentDex
$DexSize = (Get-Item $AgentDex).Length
Write-Host "      Built $AgentDex ($DexSize bytes)"

# 3. Compile & run pure-JVM GoldenVectorTest against all 26 protocol/golden/*.bin
$RcProtoSrc = Join-Path $ScriptDir "src\com\lanremote\agent\RcProto.java"
$GoldenTestSrc = Join-Path $ScriptDir "test\GoldenVectorTest.java"
$GoldenDir = Join-Path $RepoRoot "protocol\golden"

Write-Host "[3/3] Compiling & running GoldenVectorTest against $GoldenDir..."
& $Javac -encoding UTF-8 --release 11 -d $TestClassesDir $RcProtoSrc $GoldenTestSrc
if ($LASTEXITCODE -ne 0) {
    throw "GoldenVectorTest javac failed with exit code $LASTEXITCODE"
}

& $Java -cp $TestClassesDir GoldenVectorTest $GoldenDir
if ($LASTEXITCODE -ne 0) {
    throw "GoldenVectorTest failed with exit code $LASTEXITCODE"
}

Write-Host "SUCCESS: android-agent.dex built and all 26 golden vectors verified."
