# Full build, lint, and test verification script
$ErrorActionPreference = "Stop"
$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
Set-Location $RepoRoot

if (Test-Path "apps\desktop\package.json") {
  Write-Host "=== 1. Tauri Desktop Frontend install, typecheck & build ===" -ForegroundColor Cyan
  Push-Location apps\desktop
  if (-not (Test-Path "node_modules")) {
    npm ci
    if ($LASTEXITCODE -ne 0) { throw "npm ci failed" }
  }
  npm run typecheck
  if ($LASTEXITCODE -ne 0) { throw "npm run typecheck failed" }
  npm run build
  if ($LASTEXITCODE -ne 0) { throw "npm run build failed" }
  Pop-Location
}

Write-Host "=== 2. Rust fmt check ===" -ForegroundColor Cyan
cargo fmt --all -- --check
if ($LASTEXITCODE -ne 0) { throw "cargo fmt failed" }

Write-Host "=== 3. Rust clippy (zero warnings) ===" -ForegroundColor Cyan
cargo clippy --workspace --all-targets -- -D warnings
if ($LASTEXITCODE -ne 0) { throw "cargo clippy failed" }

Write-Host "=== 4. Rust workspace tests ===" -ForegroundColor Cyan
cargo test --workspace
if ($LASTEXITCODE -ne 0) { throw "cargo test failed" }

if (Test-Path "apps\android-agent\build.ps1") {
  Write-Host "=== 5. Android Privileged Agent DEX build & 26 golden vectors ===" -ForegroundColor Cyan
  pwsh -File apps\android-agent\build.ps1
  if ($LASTEXITCODE -ne 0) { throw "android-agent build failed" }
}

if (Test-Path "apps\android\gradlew.bat") {
  Write-Host "=== 6. Android App unit tests (26 golden vectors) & debug APK ===" -ForegroundColor Cyan
  if (-not $env:ANDROID_HOME -and $env:ANDROID_SDK_ROOT) {
    $env:ANDROID_HOME = $env:ANDROID_SDK_ROOT
  }
  if (-not $env:ANDROID_SDK_ROOT -and $env:ANDROID_HOME) {
    $env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
  }
  Push-Location apps\android
  .\gradlew.bat testDebugUnitTest assembleDebug --no-daemon --offline
  if ($LASTEXITCODE -ne 0) {
    Write-Warning "Offline Gradle run failed; retrying online..."
    .\gradlew.bat testDebugUnitTest assembleDebug --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "Android Gradle build/test failed" }
  }
  Pop-Location
}

Write-Host "=== ALL VERIFICATION GATES PASSED ===" -ForegroundColor Green
