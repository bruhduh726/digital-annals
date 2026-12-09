# Digital Annals Live: the PC side of the live viewer, as a tray icon.
#
#   InkNotesLive.ps1                    run (normally started from the "Digital Annals Live" shortcut)
#   InkNotesLive.ps1 -InstallShortcut   create the Desktop and Start menu shortcuts
#
# While running, it waits for the tablet (USB, or Wi-Fi with wireless debugging on), keeps the adb
# port forward alive (it is lost when the cable is unplugged or the adb server restarts) and opens
# the viewer window once the tablet is there. Double-click the tray icon to open the viewer again;
# right-click -> Connect over Wi-Fi to type the tablet's address, or Quit to stop.
param([switch]$InstallShortcut)

$ErrorActionPreference = "Stop"
$Port = 8765
$Url = "http://localhost:$Port/"
$Forward = "tcp:$Port localabstract:inknotes-live"
$DataDir = Join-Path $env:LOCALAPPDATA "InkNotes"
$IconPath = Join-Path $DataDir "inknotes-live.ico"

Add-Type -AssemblyName System.Windows.Forms, System.Drawing

# ------------------------------------------------------------------ icon (the app's pen wave)
function New-IconBitmap([int]$size) {
    $bmp = New-Object System.Drawing.Bitmap $size, $size
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = "AntiAlias"
    $g.ScaleTransform($size / 108.0, $size / 108.0)
    $g.FillEllipse([System.Drawing.Brushes]::White, 6, 6, 96, 96)
    $pen = New-Object System.Drawing.Pen ([System.Drawing.Color]::FromArgb(0x1E, 0x4F, 0xD8)), 7
    $pen.StartCap = "Round"; $pen.EndCap = "Round"; $pen.LineJoin = "Round"
    $path = New-Object System.Drawing.Drawing2D.GraphicsPath
    $path.AddBezier(28, 64, 35, 46, 42, 40, 47, 50)
    $path.AddBezier(47, 50, 52, 61, 57, 64, 64, 48)
    $path.AddBezier(64, 48, 68, 39, 73, 38, 80, 45)
    $g.DrawPath($pen, $path)
    $g.FillRectangle((New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(0x22, 0x22, 0x22))), 28, 73, 52, 5)
    $g.Dispose()
    $bmp
}

function Save-Icon {
    # A .ico holding one 256 px PNG (supported by Windows Vista and later).
    New-Item -ItemType Directory -Force $DataDir | Out-Null
    $png = New-Object System.IO.MemoryStream
    (New-IconBitmap 256).Save($png, [System.Drawing.Imaging.ImageFormat]::Png)
    $bytes = $png.ToArray()
    $out = New-Object System.IO.BinaryWriter ([System.IO.File]::Create($IconPath))
    $out.Write([UInt16]0); $out.Write([UInt16]1); $out.Write([UInt16]1)
    $out.Write([byte]0); $out.Write([byte]0); $out.Write([byte]0); $out.Write([byte]0)
    $out.Write([UInt16]1); $out.Write([UInt16]32); $out.Write([UInt32]$bytes.Length); $out.Write([UInt32]22)
    $out.Write($bytes)
    $out.Close()
}

if ($InstallShortcut) {
    Save-Icon
    $shell = New-Object -ComObject WScript.Shell
    $targets = @(
        (Join-Path ([Environment]::GetFolderPath("Desktop")) "Digital Annals Live.lnk"),
        (Join-Path ([Environment]::GetFolderPath("Programs")) "Digital Annals Live.lnk")
    )
    # Shortcuts from before the app was renamed.
    foreach ($old in @("Desktop", "Programs")) {
        Remove-Item (Join-Path ([Environment]::GetFolderPath($old)) "InkNotes Live.lnk") -ErrorAction SilentlyContinue
    }
    foreach ($lnk in $targets) {
        $s = $shell.CreateShortcut($lnk)
        $s.TargetPath = Join-Path $env:SystemRoot "System32\WindowsPowerShell\v1.0\powershell.exe"
        $s.Arguments = "-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$PSCommandPath`""
        $s.WorkingDirectory = $PSScriptRoot
        $s.IconLocation = $IconPath
        $s.Description = "Show the page open in Digital Annals on this PC"
        $s.Save()
        Write-Host "Created $lnk"
    }
    exit 0
}

# ------------------------------------------------------------------ one instance only
$created = $false
$mutex = New-Object System.Threading.Mutex($true, "Local\InkNotesLive", [ref]$created)
$repoRoot = Split-Path $PSScriptRoot -Parent

function Find-Adb {
    $candidates = @()
    $props = Join-Path $repoRoot "local.properties"
    if (Test-Path $props) {
        $line = Select-String -Path $props -Pattern '^sdk\.dir=(.*)$' | Select-Object -First 1
        if ($line) { $candidates += (($line.Matches[0].Groups[1].Value -replace '\\(.)', '$1') + "\platform-tools\adb.exe") }
    }
    if ($env:ANDROID_HOME) { $candidates += "$env:ANDROID_HOME\platform-tools\adb.exe" }
    $candidates += "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
    # Outside AppData\Local: tools run inside a packaged (MSIX) app see a private, redirected copy
    # of AppData\Local, so an SDK installed from there is invisible to this launcher.
    $candidates += "$env:USERPROFILE\tools\platform-tools\adb.exe"
    $candidates += (Join-Path $DataDir "platform-tools\adb.exe")
    foreach ($c in $candidates) { if (Test-Path $c) { return $c } }
    $onPath = Get-Command adb.exe -ErrorAction SilentlyContinue
    if ($onPath) { return $onPath.Source }
    return $null
}

function Install-PlatformTools {
    # Google's standalone adb package (a few MB), for PCs without the Android SDK.
    $zip = Join-Path $DataDir "platform-tools.zip"
    New-Item -ItemType Directory -Force $DataDir | Out-Null
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest -UseBasicParsing "https://dl.google.com/android/repository/platform-tools-latest-windows.zip" -OutFile $zip
    Expand-Archive -Path $zip -DestinationPath $DataDir -Force
    Remove-Item $zip -ErrorAction SilentlyContinue
}

function Open-Viewer {
    # A window of its own: app mode in Edge/Chrome, otherwise a new browser window.
    $apps = @(
        "${env:ProgramFiles(x86)}\Microsoft\Edge\Application\msedge.exe",
        "$env:ProgramFiles\Microsoft\Edge\Application\msedge.exe",
        "$env:ProgramFiles\Google\Chrome\Application\chrome.exe",
        "$env:LOCALAPPDATA\Google\Chrome\Application\chrome.exe"
    )
    foreach ($a in $apps) {
        if (Test-Path $a) { Start-Process $a "--app=$Url --window-size=1400,950"; return }
    }
    $firefox = "$env:ProgramFiles\Mozilla Firefox\firefox.exe"
    if (Test-Path $firefox) { Start-Process $firefox "-new-window $Url"; return }
    Start-Process $Url
}

if (-not $created) {
    # Already running in the tray: just show the viewer.
    Open-Viewer
    exit 0
}

# The shortcuts point at this icon; recreate it if it's gone.
if (-not (Test-Path $IconPath)) { try { Save-Icon } catch { } }

$adb = Find-Adb
if (-not $adb) {
    $answer = [System.Windows.Forms.MessageBox]::Show(
        "adb (the Android USB tool) was not found on this PC.`n`nDownload it from Google now (about 7 MB)?",
        "Digital Annals Live", "YesNo", "Question")
    if ($answer -eq "Yes") {
        try { Install-PlatformTools } catch {
            [System.Windows.Forms.MessageBox]::Show("Download failed: $($_.Exception.Message)", "Digital Annals Live") | Out-Null
        }
        $adb = Find-Adb
    }
    if (-not $adb) { exit 1 }
}

function Invoke-Adb([string[]]$adbArgs) {
    # Errors (no device, server restarting) come back as output; never throw.
    $old = $ErrorActionPreference; $ErrorActionPreference = "Continue"
    try { (& $adb @adbArgs 2>&1 | Out-String).Trim() } finally { $ErrorActionPreference = $old }
}

# ------------------------------------------------------------------ Wi-Fi (wireless debugging)
# The tablet's wireless debugging address changes whenever it is switched on again, and adb's
# own discovery (mDNS) is often blocked on Windows. So the address is learned while the tablet
# is on USB, remembered, and reconnected to in the background; it can also be typed in.
$WifiFile = Join-Path $DataDir "wifi-address.txt"
$script:lastConnectTry = [DateTime]::MinValue

function Get-WifiAddress { if (Test-Path $WifiFile) { (Get-Content $WifiFile -TotalCount 1).Trim() } else { "" } }
function Set-WifiAddress([string]$a) { New-Item -ItemType Directory -Force $DataDir | Out-Null; Set-Content -Path $WifiFile -Value $a -Encoding ascii }

function Start-Connect([string]$address) {
    # adb connect can hang for seconds on an unreachable address: never wait for it here.
    if (-not $address) { return }
    $script:lastConnectTry = Get-Date
    Start-Process -FilePath $adb -ArgumentList @("connect", $address) -WindowStyle Hidden | Out-Null
}

function Learn-WifiAddress([string]$usbSerial) {
    # The tablet's Wi-Fi IP, and the port adbd listens on for wireless debugging (the only
    # listening TCP port in the debugging range; a wrong guess just fails to connect).
    $ip = Invoke-Adb @("-s", $usbSerial, "shell", "ip -4 addr show wlan0")
    if ($ip -notmatch "inet (\d+\.\d+\.\d+\.\d+)/") { return }
    $addr = $Matches[1]
    $listening = Invoke-Adb @("-s", $usbSerial, "shell", "netstat -ltn")
    $ports = [regex]::Matches($listening, "(?m)^tcp6?\s+\d+\s+\d+\s+(?:\[::\]|0\.0\.0\.0|::):(\d+)\s") |
        ForEach-Object { [int]$_.Groups[1].Value } | Where-Object { $_ -ge 30000 -and $_ -le 50000 }
    if (@($ports).Count -eq 1) { Set-WifiAddress "${addr}:$(@($ports)[0])" }
}

function Ask-WifiAddress {
    Add-Type -AssemblyName Microsoft.VisualBasic
    $prompt = "On the tablet: Settings > System > Developer options > Wireless debugging.`nType the 'IP address & Port' shown there:"
    $a = [Microsoft.VisualBasic.Interaction]::InputBox($prompt, "Digital Annals Live over Wi-Fi", (Get-WifiAddress)).Trim()
    if ($a -match "^\d+\.\d+\.\d+\.\d+:\d+$") { Set-WifiAddress $a; Start-Connect $a }
}

# ------------------------------------------------------------------ tray icon
$tray = New-Object System.Windows.Forms.NotifyIcon
$tray.Icon = [System.Drawing.Icon]::FromHandle((New-IconBitmap 32).GetHicon())
$tray.Text = "Digital Annals Live: starting"
$tray.Visible = $true
$menu = New-Object System.Windows.Forms.ContextMenuStrip
$menu.Items.Add("Open viewer", $null, { Open-Viewer }) | Out-Null
$menu.Items.Add("Connect over Wi-Fi...", $null, { Ask-WifiAddress }) | Out-Null
$menu.Items.Add("Quit", $null, {
    Invoke-Adb @("forward", "--remove-all") | Out-Null
    $tray.Visible = $false
    [System.Windows.Forms.Application]::Exit()
}) | Out-Null
$tray.ContextMenuStrip = $menu
$tray.add_MouseDoubleClick({ Open-Viewer })

$script:state = ""
$script:opened = $false
$script:learnedFor = ""
function Set-State([string]$state, [string]$text) {
    if ($script:state -eq $state) { return }
    $script:state = $state
    # Windows refuses tray tooltips of 64 characters or more (an unhandled exception otherwise).
    $tip = "Digital Annals Live: $text"
    if ($tip.Length -gt 63) { $tip = $tip.Substring(0, 63) }
    $tray.Text = $tip
    if ($state -eq "waiting") { $tray.ShowBalloonTip(4000, "Digital Annals Live", "Waiting for the tablet: USB, or Wi-Fi with wireless debugging on (right-click > Connect over Wi-Fi).", "Info") }
}

function Check {
    # "serial<TAB>state" lines; Wi-Fi devices are "ip:port".
    $devices = @((Invoke-Adb @("devices")) -split "`r?`n" | Where-Object { $_ -match "^(\S+)\s+(device|unauthorized)$" } |
        ForEach-Object { [pscustomobject]@{ Serial = ($_ -split "\s+")[0]; State = ($_ -split "\s+")[1] } })
    $usb = $devices | Where-Object { $_.State -eq "device" -and $_.Serial -notmatch ":" } | Select-Object -First 1
    $wifi = $devices | Where-Object { $_.State -eq "device" -and $_.Serial -match ":" } | Select-Object -First 1
    $target = if ($usb) { $usb } else { $wifi }
    if (-not $target) {
        if ($devices | Where-Object { $_.State -eq "unauthorized" }) { Set-State "unauthorized" "allow debugging on the tablet"; return }
        Set-State "waiting" "waiting for the tablet (USB or Wi-Fi)"
        if (((Get-Date) - $script:lastConnectTry).TotalSeconds -ge 20) { Start-Connect (Get-WifiAddress) }
        return
    }
    if ($usb -and $script:learnedFor -ne $usb.Serial) { $script:learnedFor = $usb.Serial; Learn-WifiAddress $usb.Serial }
    $serial = $target.Serial
    $list = Invoke-Adb @("forward", "--list")
    if (-not ($list -split "`r?`n" | Where-Object { $_.StartsWith("$serial ") -and $_.Contains($Forward) })) {
        Invoke-Adb @("forward", "--remove", "tcp:$Port") | Out-Null
        Invoke-Adb @("-s", $serial, "forward", "tcp:$Port", "localabstract:inknotes-live") | Out-Null
    }
    $how = if ($usb) { "USB" } else { "Wi-Fi" }
    Set-State "connected-$how" "on $how - double-click to open the viewer"
    if (-not $script:opened) { $script:opened = $true; Open-Viewer }
}

$timer = New-Object System.Windows.Forms.Timer
$timer.Interval = 3000
$timer.add_Tick({ $timer.Stop(); try { Check } finally { $timer.Start() } })
Check
$timer.Start()
[System.Windows.Forms.Application]::Run()
$tray.Dispose()
$mutex.ReleaseMutex()
