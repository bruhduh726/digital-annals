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
    $onPath = Get-Command adb.exe -ErrorAction SilentlyContinue
    if ($onPath) { $candidates += $onPath.Source }
    # The newest one: adb programs of different versions on one PC stop each other's background
    # server ("server version doesn't match this client"), which drops the tablet's connection.
    $best = $null; $bestVersion = [version]"0.0"
    foreach ($c in ($candidates | Where-Object { $_ -and (Test-Path $_) } | Select-Object -Unique)) {
        $v = [version]"0.0.1"
        try {
            $out = (& $c version 2>$null | Out-String)
            if ($out -match "Version (\d+\.\d+\.\d+)") { $v = [version]$Matches[1] }
        } catch { }
        if ($v -gt $bestVersion) { $best = $c; $bestVersion = $v }
    }
    return $best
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

# Started again (e.g. the shortcut) while already in the tray: the running copy shows the viewer,
# or what to do when the tablet isn't there.
$ShowEventName = "Local\InkNotesLiveShow"
if (-not $created) {
    $ev = $null
    if ([System.Threading.EventWaitHandle]::TryOpenExisting($ShowEventName, [ref]$ev)) { [void]$ev.Set(); $ev.Dispose() }
    else { Open-Viewer } # an older copy is running
    exit 0
}
$showEvent = New-Object System.Threading.EventWaitHandle($false, [System.Threading.EventResetMode]::AutoReset, $ShowEventName)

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
    $prompt = "On the tablet: Settings > System > Developer options > Wireless debugging (turn it on).`n`nType the 'IP address & Port' shown there, e.g. 192.168.0.12:41051:"
    $a = [Microsoft.VisualBasic.Interaction]::InputBox($prompt, "Digital Annals Live over Wi-Fi", (Get-WifiAddress)).Trim()
    if (-not $a) { return }
    if ($a -match "^\d+\.\d+\.\d+\.\d+:\d+$") {
        Set-WifiAddress $a
        Write-Log "Connecting to $a ..."
        Start-Connect $a
    } else {
        Write-Log "'$a' is not an address like 192.168.0.12:41051"
    }
}

function Ask-Pair {
    # Needed once per PC for Wi-Fi only (a PC already allowed over USB usually needs no pairing).
    Add-Type -AssemblyName Microsoft.VisualBasic
    $prompt = "On the tablet: Developer options > Wireless debugging > 'Pair device with pairing code'.`n`n" +
        "Type the pairing 'IP address & Port' and the 6-digit code shown there, separated by a space, e.g.`n192.168.0.12:37123 482915"
    $a = [Microsoft.VisualBasic.Interaction]::InputBox($prompt, "Pair this PC with the tablet", "").Trim()
    if (-not $a) { return }
    if ($a -notmatch "^(\d+\.\d+\.\d+\.\d+:\d+)\s+(\d{6})$") { Write-Log "Pairing: expected 'IP:port code', got '$a'"; return }
    Write-Log "Pairing with $($Matches[1]) ..."
    $out = Invoke-Adb @("pair", $Matches[1], $Matches[2])
    Write-Log ("Pairing: " + ($out -replace "\s+", " "))
    Write-Log "Now click 'Connect over Wi-Fi...' and type the address from the Wireless debugging screen (not the pairing one)."
}

# ------------------------------------------------------------------ state and log
$script:state = ""
$script:stateTitle = "Starting..."
$script:stateHelp = ""
$script:opened = $false
$script:learnedFor = ""
$script:appOkFor = ""          # serial whose app answered; checked again when the device changes
$script:connectProc = $null
$script:connectOut = Join-Path $env:TEMP "digital-annals-live-connect.txt"
$script:lastAdbRestart = [DateTime]::MinValue
$script:checks = 0
$script:target = $null
$script:log = New-Object System.Collections.Generic.List[string]

function Write-Log([string]$line) {
    $entry = "{0:HH:mm:ss}  {1}" -f (Get-Date), $line
    $script:log.Add($entry)
    if ($script:log.Count -gt 300) { $script:log.RemoveAt(0) }
    if ($script:helpForm -and -not $script:helpForm.IsDisposed) {
        $script:logBox.Items.Add($entry) | Out-Null
        $script:logBox.TopIndex = [Math]::Max(0, $script:logBox.Items.Count - 1)
    }
}

$HelpUsb = @"
Over USB:
  1. Connect the tablet with a USB data cable (some cables only charge).
  2. On the tablet, turn on USB debugging: Settings > System > Developer options > USB debugging.
     No Developer options? Settings > About tablet > tap "Build number" 7 times.
  3. Unlock the tablet and accept "Allow USB debugging?" (tick "Always allow from this computer").
"@

$HelpWifi = @"
Over Wi-Fi (tablet and PC on the same network):
  1. On the tablet: Developer options > Wireless debugging > On.
     Android turns it off by itself after sleep or a Wi-Fi change, and the port changes each time.
  2. Click "Connect over Wi-Fi..." and type the "IP address & Port" shown on that screen.
  3. If the connection is refused on a new PC: tap "Pair device with pairing code" on the tablet
     and click "Pair...".
  Tip: connect USB once. This app then learns the Wi-Fi address by itself, and
  "Turn on wireless debugging" can switch it on for you while the cable is in.
"@

function Set-State([string]$state, [string]$tip, [string]$title, [string]$help) {
    $script:stateTitle = $title
    $script:stateHelp = $help
    if ($script:state -ne $state) {
        if ($script:state -like "connected-*" -and $state -notlike "connected-*") {
            $tray.ShowBalloonTip(6000, "Digital Annals Live", "$title. Click here to see what to do.", "Warning")
        }
        $script:state = $state
        # Windows refuses tray tooltips of 64 characters or more (an unhandled exception otherwise).
        $t = "Digital Annals Live: $tip"
        if ($t.Length -gt 63) { $t = $t.Substring(0, 63) }
        $tray.Text = $t
        Write-Log $title
    }
    Update-Help
}

function Test-App {
    # The tablet app answers on the forwarded port only while it runs.
    try {
        $req = [System.Net.HttpWebRequest]::Create("${Url}api/doc")
        $req.Timeout = 2500
        $req.ReadWriteTimeout = 2500
        $resp = $req.GetResponse()
        $resp.Close()
        return $true
    } catch { return $false }
}

function Restart-Adb {
    $script:lastAdbRestart = Get-Date
    Write-Log "adb is not responding properly: restarting it"
    # Only the server on the default port; other programs' adb servers are left alone.
    Invoke-Adb @("kill-server") | Out-Null
    Invoke-Adb @("start-server") | Out-Null
}

function Poll-Connect {
    # Result of the last background 'adb connect'.
    $p = $script:connectProc
    if (-not $p -or -not $p.HasExited) { return }
    $script:connectProc = $null
    $out = if (Test-Path $script:connectOut) { (Get-Content $script:connectOut -Raw) } else { "" }
    if ($out) { $out = ($out -replace "\s+", " ").Trim() }
    if ($out -and $out -ne $script:lastConnectResult) { Write-Log "Wi-Fi: $out" }
    $script:lastConnectResult = $out
}

function Start-Connect([string]$address) {
    # adb connect can hang for seconds on an unreachable address: run it in the background and
    # read its answer on a later check.
    if (-not $address -or $script:connectProc) { return }
    $script:lastConnectTry = Get-Date
    $script:connectProc = Start-Process -FilePath $adb -ArgumentList @("connect", $address) -WindowStyle Hidden `
        -RedirectStandardOutput $script:connectOut -PassThru
}

function Check {
    $script:checks++
    Poll-Connect
    $raw = Invoke-Adb @("devices")
    if ($raw -match "protocol fault|cannot connect to daemon|failed to start daemon") {
        if (((Get-Date) - $script:lastAdbRestart).TotalSeconds -ge 30) { Restart-Adb }
        Set-State "adb" "adb is restarting" "adb (the Android connection tool) had a problem" `
            "It is being restarted automatically. If this message stays, unplug the tablet, wait a moment and plug it in again."
        return
    }
    # "serial<TAB>state" lines; Wi-Fi devices are "ip:port".
    $devices = @($raw -split "`r?`n" | Where-Object { $_ -match "^(\S+)\s+(device|unauthorized|offline)$" } |
        ForEach-Object { [pscustomobject]@{ Serial = ($_ -split "\s+")[0]; State = ($_ -split "\s+")[1] } })
    $usb = $devices | Where-Object { $_.State -eq "device" -and $_.Serial -notmatch ":" } | Select-Object -First 1
    $wifi = $devices | Where-Object { $_.State -eq "device" -and $_.Serial -match ":" } | Select-Object -First 1
    $target = if ($usb) { $usb } else { $wifi }
    $script:target = $target
    if (-not $target) {
        $script:appOkFor = ""
        if ($devices | Where-Object { $_.State -eq "unauthorized" }) {
            Set-State "unauthorized" "allow debugging on the tablet" "The tablet is asking whether to trust this PC" (
                "Unlock the tablet and accept ""Allow USB debugging?"" (tick ""Always allow from this computer"").`r`n`r`n" +
                "No prompt? Unplug the cable and plug it in again. If it still does not appear: Developer options >" +
                " ""Revoke USB debugging authorizations"", then reconnect.")
            return
        }
        if ($devices | Where-Object { $_.State -eq "offline" }) {
            if (((Get-Date) - $script:lastAdbRestart).TotalSeconds -ge 60) { Restart-Adb }
            Set-State "offline" "tablet not responding" "The tablet is connected but not responding" (
                "Unlock the tablet. If this stays: unplug and reconnect the cable, or turn USB debugging (or Wireless" +
                " debugging) off and on again in Developer options.")
            return
        }
        $addr = Get-WifiAddress
        $wifiNote = if ($addr) {
            $r = if ($script:lastConnectResult) { "Last answer: $($script:lastConnectResult)" } else { "No answer yet." }
            "`r`n`r`nTrying the remembered Wi-Fi address $addr every 20 s. $r`r`nIf Wireless debugging was switched on again, its port has changed: use ""Connect over Wi-Fi..."" with the new address."
        } else { "" }
        Set-State "waiting" "waiting for the tablet (USB or Wi-Fi)" "Tablet not found" (
            (($HelpUsb + "`n`n" + $HelpWifi) -replace "`r?`n", "`r`n") + $wifiNote)
        if (((Get-Date) - $script:lastConnectTry).TotalSeconds -ge 20) { Start-Connect $addr }
        # Opened from the shortcut and nothing there: show what to do.
        if ($script:checks -eq 3 -and -not $script:helpShownOnce) { Show-Help }
        return
    }
    if ($usb -and $script:learnedFor -ne $usb.Serial) {
        $script:learnedFor = $usb.Serial
        $before = Get-WifiAddress
        Learn-WifiAddress $usb.Serial
        $after = Get-WifiAddress
        if ($after -and $after -ne $before) { Write-Log "Learned the tablet's Wi-Fi address: $after" }
    }
    $serial = $target.Serial
    $list = Invoke-Adb @("forward", "--list")
    if (-not ($list -split "`r?`n" | Where-Object { $_.StartsWith("$serial ") -and $_.Contains($Forward) })) {
        Invoke-Adb @("forward", "--remove", "tcp:$Port") | Out-Null
        Invoke-Adb @("-s", $serial, "forward", "tcp:$Port", "localabstract:inknotes-live") | Out-Null
        $script:appOkFor = ""
    }
    $how = if ($usb) { "USB" } else { "Wi-Fi" }
    if ($script:appOkFor -ne $serial) {
        if (-not (Test-App)) {
            Set-State "noapp-$how" "on $how, open the app on the tablet" "Tablet connected over $how, but Digital Annals is not running" (
                "Open Digital Annals (DA) on the tablet, or click ""Start the app on the tablet"".`r`n`r`n" +
                "If it is open and this stays: the installed version may be older than the live viewer; update the app.")
            return
        }
        $script:appOkFor = $serial
    }
    Set-State "connected-$how" "on $how - double-click to open the viewer" "Connected over $how" (
        "The viewer shows the page open on the tablet. Double-click the tray icon to open it again.`r`n`r`n" +
        "If the viewer says the tablet is not answering, make sure Digital Annals is open on the tablet.")
    if (-not $script:opened) { $script:opened = $true; Open-Viewer }
}

# ------------------------------------------------------------------ connection window
$script:helpForm = $null
$script:helpShownOnce = $false

function Update-Help {
    $f = $script:helpForm
    if (-not $f -or $f.IsDisposed) { return }
    $script:titleLabel.Text = $script:stateTitle
    if ($script:helpBox.Text -ne $script:stateHelp) {
        $script:helpBox.Text = $script:stateHelp
        $script:helpBox.SelectionStart = 0; $script:helpBox.SelectionLength = 0
    }
    $connected = $script:state -like "connected-*"
    $script:titleLabel.ForeColor = if ($connected) { [System.Drawing.Color]::FromArgb(0x2E, 0x7D, 0x32) } else { [System.Drawing.Color]::FromArgb(0xC6, 0x28, 0x28) }
    $script:viewerButton.Enabled = $connected
    $script:startAppButton.Enabled = [bool]$script:target
    $script:wifiOnButton.Enabled = [bool]($script:target -and $script:target.Serial -notmatch ":")
}

function Show-Help {
    $script:helpShownOnce = $true
    if ($script:helpForm -and -not $script:helpForm.IsDisposed) { $script:helpForm.Activate(); return }
    $f = New-Object System.Windows.Forms.Form
    $f.Text = "Digital Annals Live - connection"
    $f.Icon = $tray.Icon
    $f.Size = New-Object System.Drawing.Size(720, 640)
    $f.MinimumSize = New-Object System.Drawing.Size(560, 480)
    $f.StartPosition = "CenterScreen"
    $f.Font = New-Object System.Drawing.Font("Segoe UI", 9.5)

    $layout = New-Object System.Windows.Forms.TableLayoutPanel
    $layout.Dock = "Fill"; $layout.Padding = New-Object System.Windows.Forms.Padding(12)
    $layout.ColumnCount = 1; $layout.RowCount = 5
    [void]$layout.RowStyles.Add((New-Object System.Windows.Forms.RowStyle("AutoSize")))
    [void]$layout.RowStyles.Add((New-Object System.Windows.Forms.RowStyle("Percent", 60)))
    [void]$layout.RowStyles.Add((New-Object System.Windows.Forms.RowStyle("AutoSize")))
    [void]$layout.RowStyles.Add((New-Object System.Windows.Forms.RowStyle("Percent", 40)))
    [void]$layout.RowStyles.Add((New-Object System.Windows.Forms.RowStyle("AutoSize")))

    $script:titleLabel = New-Object System.Windows.Forms.Label
    $script:titleLabel.AutoSize = $true
    $script:titleLabel.Font = New-Object System.Drawing.Font("Segoe UI", 13, [System.Drawing.FontStyle]::Bold)
    $script:titleLabel.Margin = New-Object System.Windows.Forms.Padding(0, 0, 0, 8)

    $script:helpBox = New-Object System.Windows.Forms.TextBox
    $script:helpBox.Multiline = $true; $script:helpBox.ReadOnly = $true; $script:helpBox.Dock = "Fill"
    $script:helpBox.ScrollBars = "Vertical"; $script:helpBox.BackColor = [System.Drawing.SystemColors]::Window
    $script:helpBox.Font = New-Object System.Drawing.Font("Segoe UI", 10)
    $script:helpBox.TabStop = $false

    $logLabel = New-Object System.Windows.Forms.Label
    $logLabel.Text = "Log"; $logLabel.AutoSize = $true; $logLabel.Margin = New-Object System.Windows.Forms.Padding(0, 10, 0, 2)

    $script:logBox = New-Object System.Windows.Forms.ListBox
    $script:logBox.Dock = "Fill"; $script:logBox.IntegralHeight = $false; $script:logBox.HorizontalScrollbar = $true
    $script:logBox.Font = New-Object System.Drawing.Font("Consolas", 9)
    foreach ($l in $script:log) { [void]$script:logBox.Items.Add($l) }
    $script:logBox.TopIndex = [Math]::Max(0, $script:logBox.Items.Count - 1)

    $buttons = New-Object System.Windows.Forms.FlowLayoutPanel
    $buttons.AutoSize = $true; $buttons.Dock = "Fill"; $buttons.Margin = New-Object System.Windows.Forms.Padding(0, 10, 0, 0)
    function New-Button([string]$text, [scriptblock]$action) {
        $b = New-Object System.Windows.Forms.Button
        $b.Text = $text; $b.AutoSize = $true; $b.Padding = New-Object System.Windows.Forms.Padding(6, 2, 6, 2)
        $b.add_Click($action)
        [void]$buttons.Controls.Add($b)
        $b
    }
    [void](New-Button "Connect over Wi-Fi..." { Ask-WifiAddress; Invoke-CheckNow })
    [void](New-Button "Pair..." { Ask-Pair })
    $script:wifiOnButton = New-Button "Turn on wireless debugging" {
        $t = $script:target
        if (-not $t -or $t.Serial -match ":") { return }
        Write-Log "Turning on wireless debugging over USB ..."
        Invoke-Adb @("-s", $t.Serial, "shell", "settings put global adb_wifi_enabled 1") | Out-Null
        Start-Sleep -Milliseconds 2500
        Learn-WifiAddress $t.Serial
        $a = Get-WifiAddress
        if ($a) { Write-Log "Wireless debugging is on at $a. You can unplug the cable now."; Start-Connect $a } else { Write-Log "Could not read the Wi-Fi address (is the tablet on Wi-Fi?)" }
    }
    $script:startAppButton = New-Button "Start the app on the tablet" {
        $t = $script:target
        if (-not $t) { return }
        Write-Log "Starting Digital Annals on the tablet ..."
        Invoke-Adb @("-s", $t.Serial, "shell", "monkey -p cz.inknotes -c android.intent.category.LAUNCHER 1") | Out-Null
        Start-Sleep -Milliseconds 1500
        Invoke-CheckNow
    }
    [void](New-Button "Try again now" { Write-Log "Checking again ..."; $script:lastConnectTry = [DateTime]::MinValue; Invoke-CheckNow })
    $script:viewerButton = New-Button "Open viewer" { Open-Viewer }

    $layout.Controls.Add($script:titleLabel, 0, 0)
    $layout.Controls.Add($script:helpBox, 0, 1)
    $layout.Controls.Add($logLabel, 0, 2)
    $layout.Controls.Add($script:logBox, 0, 3)
    $layout.Controls.Add($buttons, 0, 4)
    $f.Controls.Add($layout)
    $script:helpForm = $f
    Update-Help
    $f.Show()
    $f.Activate()
    $script:helpBox.SelectionStart = 0; $script:helpBox.SelectionLength = 0
}

function Invoke-CheckNow { try { Check } catch { Write-Log "Error: $($_.Exception.Message)" } }

# ------------------------------------------------------------------ tray icon
$tray = New-Object System.Windows.Forms.NotifyIcon
$tray.Icon = [System.Drawing.Icon]::FromHandle((New-IconBitmap 32).GetHicon())
$tray.Text = "Digital Annals Live: starting"
$tray.Visible = $true
$menu = New-Object System.Windows.Forms.ContextMenuStrip
$menu.Items.Add("Open viewer", $null, { Show-Main }) | Out-Null
$menu.Items.Add("Connection and log...", $null, { Show-Help }) | Out-Null
$menu.Items.Add("Connect over Wi-Fi...", $null, { Ask-WifiAddress; Invoke-CheckNow }) | Out-Null
$menu.Items.Add("Quit", $null, {
    Invoke-Adb @("forward", "--remove-all") | Out-Null
    $tray.Visible = $false
    [System.Windows.Forms.Application]::Exit()
}) | Out-Null
$tray.ContextMenuStrip = $menu
# Double-click: the viewer when the tablet is there, otherwise what to do about it.
function Show-Main { if ($script:state -like "connected-*") { Open-Viewer } else { Show-Help } }
$tray.add_MouseDoubleClick({ Show-Main })
$tray.add_BalloonTipClicked({ Show-Help })

Write-Log "Started (adb: $adb)"
$timer = New-Object System.Windows.Forms.Timer
$timer.Interval = 3000
$timer.add_Tick({ $timer.Stop(); try { Invoke-CheckNow } finally { $timer.Start() } })
# The shortcut was used again (see $showEvent).
$showTimer = New-Object System.Windows.Forms.Timer
$showTimer.Interval = 400
$showTimer.add_Tick({ if ($showEvent.WaitOne(0)) { $timer.Stop(); try { Invoke-CheckNow; Show-Main } finally { $timer.Start() } } })
$showTimer.Start()
Invoke-CheckNow
$timer.Start()
[System.Windows.Forms.Application]::Run()
$tray.Dispose()
$mutex.ReleaseMutex()
