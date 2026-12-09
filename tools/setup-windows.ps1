# Installs the build toolchain for Digital Annals on a Windows PC, without admin rights:
#   - Eclipse Temurin JDK 21           -> %USERPROFILE%\tools\jdk-21   (sets user JAVA_HOME)
#   - Android command-line tools        -> %LOCALAPPDATA%\Android\Sdk
#   - SDK packages: platform-tools (adb), platforms;android-36, build-tools;35.0.0
#   - local.properties pointing at the SDK
# Downloads are verified against published SHA-256 checksums. The Android SDK license prompt is
# shown to you; read and accept it yourself.
#
# Usage (from the repository root):  powershell -ExecutionPolicy Bypass -File tools\setup-windows.ps1

param(
    [string]$JdkDir = "$env:USERPROFILE\tools\jdk-21",
    [string]$SdkDir = "$env:LOCALAPPDATA\Android\Sdk"
)

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"   # Invoke-WebRequest is very slow with the progress bar
$RepoRoot = Split-Path -Parent $PSScriptRoot
$Temp = Join-Path $env:TEMP "inknotes-setup"
New-Item -ItemType Directory -Force $Temp | Out-Null

# Android command-line tools release used for this project (from developer.android.com/studio).
$CmdlineToolsZip = "commandlinetools-win-15859902_latest.zip"
$CmdlineToolsSha256 = "90ae805d20434428bffcb699c290860f19bb5f66a67e6b330067e3de801fb04a"
$SdkPackages = @("platform-tools", "platforms;android-36", "build-tools;35.0.0")

function Assert-Sha256($file, $expected) {
    $actual = (Get-FileHash -Algorithm SHA256 $file).Hash.ToLower()
    if ($actual -ne $expected.ToLower()) { throw "Checksum mismatch for $file`n  expected $expected`n  actual   $actual" }
}

# ---------------------------------------------------------------- JDK
if (Test-Path "$JdkDir\bin\java.exe") {
    Write-Host "JDK already installed: $JdkDir"
} else {
    Write-Host "Downloading Temurin JDK 21..."
    $asset = (Invoke-RestMethod "https://api.adoptium.net/v3/assets/latest/21/hotspot?os=windows&architecture=x64&image_type=jdk")[0].binary.package
    $zip = Join-Path $Temp $asset.name
    Invoke-WebRequest $asset.link -OutFile $zip
    Assert-Sha256 $zip $asset.checksum
    $extract = Join-Path $Temp "jdk"
    Remove-Item -Recurse -Force $extract -ErrorAction SilentlyContinue
    Expand-Archive $zip $extract
    New-Item -ItemType Directory -Force (Split-Path -Parent $JdkDir) | Out-Null
    Move-Item (Get-ChildItem $extract -Directory | Select-Object -First 1).FullName $JdkDir
    Write-Host "JDK installed: $JdkDir"
}
[Environment]::SetEnvironmentVariable("JAVA_HOME", $JdkDir, "User")
$env:JAVA_HOME = $JdkDir
Write-Host "JAVA_HOME set for your user account (open a new terminal to pick it up elsewhere)."

# ---------------------------------------------------------------- Android SDK
$SdkManager = "$SdkDir\cmdline-tools\latest\bin\sdkmanager.bat"
if (Test-Path $SdkManager) {
    Write-Host "Android command-line tools already installed."
} else {
    Write-Host "Downloading Android command-line tools..."
    $zip = Join-Path $Temp $CmdlineToolsZip
    Invoke-WebRequest "https://dl.google.com/android/repository/$CmdlineToolsZip" -OutFile $zip
    Assert-Sha256 $zip $CmdlineToolsSha256
    $extract = Join-Path $Temp "clt"
    Remove-Item -Recurse -Force $extract -ErrorAction SilentlyContinue
    Expand-Archive $zip $extract
    New-Item -ItemType Directory -Force "$SdkDir\cmdline-tools" | Out-Null
    Move-Item "$extract\cmdline-tools" "$SdkDir\cmdline-tools\latest"
}

Write-Host ""
Write-Host "The Android SDK license will be shown now. Read it and answer 'y' to accept." -ForegroundColor Yellow
& $SdkManager "--sdk_root=$SdkDir" --licenses
& $SdkManager "--sdk_root=$SdkDir" @SdkPackages

# ---------------------------------------------------------------- project
$escaped = $SdkDir.Replace('\', '/').Replace(':', '\:')
Set-Content -Encoding ascii (Join-Path $RepoRoot "local.properties") "sdk.dir=$escaped"
Remove-Item -Recurse -Force $Temp -ErrorAction SilentlyContinue

Write-Host ""
Write-Host "Done. Connect the tablet (USB debugging on) and run:" -ForegroundColor Green
Write-Host "  .\gradlew installRelease"
Write-Host "adb is at $SdkDir\platform-tools\adb.exe"
Write-Host ""
$answer = Read-Host "Create the 'Digital Annals Live' desktop shortcut for the PC live viewer? [Y/n]"
if ($answer -notmatch '^[nN]') { & (Join-Path $PSScriptRoot "InkNotesLive.ps1") -InstallShortcut }
