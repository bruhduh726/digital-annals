# Installing Digital Annals (guide for people and AI agents)

Just want the app on a tablet? Download the APK from
[Releases](https://github.com/bruhduh726/digital-annals/releases/latest) and open it on the tablet (see README, "For friends").
No PC needed.

This is a complete, step-by-step guide to build Digital Annals from this repository on a PC and install
it on an Android tablet, and to set up the optional PC live viewer. It is written so an AI coding
agent with shell access can follow it without other context. The app is called
**"Digital Annals"** (launcher icon label **"DA"**); the package is `cz.inknotes` (from its earlier
name InkNotes, which is also why logs, file-format markers and some file names say "inknotes").

## 0. What you need

| | Requirement |
|---|---|
| Tablet | Android 12 or newer (minSdk 31), 64-bit ARM (`arm64-v8a`, nearly every tablet since 2017). A stylus is recommended; developed on a Lenovo Tab P11 Plus (TB-J616F) with the Lenovo Precision Pen 2. |
| PC | Windows 10/11 (scripted setup below), or Linux/macOS (manual setup, section 2b). About 3 GB of disk for the JDK, Android SDK and Gradle caches. No admin rights needed. |
| Cable | A USB data cable, or Wi-Fi with Android's *wireless debugging* (both on the same network). |
| Nextcloud | **Optional.** Without it the app works fully offline; see section 5. |

## 1. Prepare the tablet (once)

1. Settings → About tablet → tap **Build number** 7 times (enables Developer options).
2. Settings → System → Developer options → turn on **USB debugging**.
   For Wi-Fi instead, turn on **Wireless debugging** (see section 3b).
3. Connect the USB cable and accept the "Allow USB debugging?" prompt on the tablet
   (tick "Always allow from this computer").

## 2a. Build toolchain on Windows (scripted)

```powershell
git clone https://github.com/bruhduh726/digital-annals.git
cd digital-annals
powershell -ExecutionPolicy Bypass -File tools\setup-windows.ps1
```

The script installs, without admin rights and with SHA-256 checked downloads:
Temurin JDK 21 → `%USERPROFILE%\tools\jdk-21` (sets user `JAVA_HOME`), Android command-line tools
→ `%LOCALAPPDATA%\Android\Sdk`, the SDK packages `platform-tools` (adb), `platforms;android-36`,
`build-tools;35.0.0`, and writes `local.properties`. It shows the Android SDK licence, which the
human must read and accept (an agent should not accept licences on the user's behalf; ask them).
At the end it offers to create the "Digital Annals Live" desktop shortcut (section 6).

Open a **new** terminal afterwards so `JAVA_HOME` is picked up. adb is then at
`%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe` (it is not put on `PATH`).

> Agents running inside a sandboxed/packaged app may see a redirected `%LOCALAPPDATA%`; if the
> user cannot find files the agent installed there, install into `%USERPROFILE%\tools` instead and
> point `local.properties` (`sdk.dir=...`) at it.

## 2b. Build toolchain on Linux/macOS (manual)

1. Install a JDK 21 (e.g. Temurin) and set `JAVA_HOME`.
2. Download the Android *command-line tools* from developer.android.com/studio (section
   "Command line tools only"), unpack to `$HOME/Android/Sdk/cmdline-tools/latest`.
3. `$HOME/Android/Sdk/cmdline-tools/latest/bin/sdkmanager "platform-tools" "platforms;android-36" "build-tools;35.0.0"`
   (the user accepts the licence prompt).
4. In the repository root: `echo "sdk.dir=$HOME/Android/Sdk" > local.properties`

## 3. Build and install

From the repository root, with the tablet connected (`adb devices` must list it as `device`):

```powershell
.\gradlew installRelease          # Windows
./gradlew installRelease          # Linux/macOS
```

- Use the **release** build: it is shrunk (~5 MB) and much faster than a debug build.
- First build downloads Gradle 8.14.3 and dependencies (several minutes).
- Alternative: `gradlew assembleRelease`, then
  `adb install -r app/build/outputs/apk/release/app-release.apk`.
- With several devices connected, pick one: `adb -s <serial> install -r ...`.
- Unit tests (no device needed): `gradlew testDebugUnitTest`.

### 3b. Over Wi-Fi instead of USB

Developer options → Wireless debugging → on. The tablet shows "IP address & Port"
(e.g. `192.168.0.193:41051`). If this PC was never paired, tap "Pair device with pairing code"
and run `adb pair <ip>:<pairing port> <code>` first. Then `adb connect <ip>:<port>`.

Notes from practice: Android turns wireless debugging **off by itself** when Wi-Fi drops or the
tablet sleeps for long, and the port changes every time. adb's mDNS discovery often does not work
on Windows. If a USB cable is available, `adb shell settings put global adb_wifi_enabled 1`
switches it back on, and the port is the only listening TCP port between 30000 and 50000 in
`adb shell netstat -ltn`. If adb commands fail with `protocol fault (couldn't read status):
connection reset`, the adb server is stuck: end all `adb.exe` processes and run `adb start-server`.
If it keeps happening, or adb says `server version (40) doesn't match this client (41); killing...`,
another program brings its own adb and restarts it: e.g. the **SuperDisplay** service (tablet as a
second monitor), Android Studio, or phone-mirroring tools. Find it with
`Get-CimInstance Win32_Process -Filter "name='adb.exe'"` (look at the parent process) and stop it
while working with the tablet (SuperDisplay: Services → SuperDisplay → Stop; it needs admin).

### Signing keys (important for updates)

Android installs an update only if it is signed with the same key as the installed app.

- **Release key (private):** signs the APKs on GitHub Releases. It is never in git. A PC that
  has it names it in the user's `~/.gradle/gradle.properties` (outside the repository):
  ```
  DA_RELEASE_STORE_FILE=C:/path/to/digital-annals-release.jks
  DA_RELEASE_STORE_PASSWORD=...
  DA_RELEASE_KEY_ALIAS=digital-annals
  DA_RELEASE_KEY_PASSWORD=...
  ```
  Then `assembleRelease`/`installRelease` sign with it. Only the maintainer has this key.
- **Development key (public):** `app/signing/inknotes-debug.keystore` (password `android`) signs
  debug builds, and release builds on any PC without the properties above. Such builds install
  over each other, but **not** over an app installed from Releases, and vice versa.

If the keys don't match, `adb install` fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. The only
way round is uninstalling first, which deletes the app's settings, its stored Nextcloud login and
any rescue copies in its private storage (the notes themselves are ordinary files in the vault
folder and are **not** deleted). Never uninstall on someone's tablet without asking them; on a
friend's tablet with the Releases version, install updates from Releases instead.

### Publishing a release (maintainer)

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. `gradlew testDebugUnitTest assembleRelease` on the PC with the release key; check the
   signature: `java -jar <sdk>/build-tools/35.0.0/lib/apksigner.jar verify --print-certs
   app/build/outputs/apk/release/app-release.apk` must show `CN=Digital Annals`.
3. `gh release create v<version> "app/build/outputs/apk/release/app-release.apk#DigitalAnnals-<version>.apk" --title "Digital Annals <version>" --notes "..."`

## 4. First start on the tablet

1. Open **DA**. The welcome screen asks for **All files access** (button "Grant all files access",
   Android's "Manage all files" permission): the notes are ordinary files in a folder you choose,
   readable by other apps (Markdown editors, PDF readers, sync tools).
2. Choose the vault folder (e.g. `Digital Annals`) → "Use as vault". An existing folder of
   Markdown notes works.
3. Done: New note → Markdown or Handwritten (PDF notebook); SVG sketches live in the Sketches tab.

## 5. Without Nextcloud / WebDAV

Everything works without setting up sync: notes, handwritten notebooks, sketches, shapes,
snippets, undo, autosave and the PC live viewer. The vault is just a folder on the tablet; sync
is skipped silently until an account is configured. You can back the folder up or sync it with any
other tool (USB copy, Syncthing, a cloud app), since everything is plain `.md`, `.pdf`, `.svg` and
image files. Only the "files on the server, downloaded on demand" browsing needs Nextcloud.

To enable sync later: Settings menu → "Nextcloud sync…" → enter the server address → sign in on the
Nextcloud page that opens (Login Flow v2; the app receives an app password, stored encrypted with
the Android Keystore, never in the vault).

## 6. PC live viewer (optional)

Shows the page open on the tablet in a browser window on the PC, live. Two ways:

- **Over Wi-Fi, no PC setup:** in the app, the cast button in the drawing toolbar (or Settings →
  *Show on PC over Wi-Fi…*) → switch on. Open the shown address (`http://<tablet-ip>:8765/`) in a
  browser on a computer on the same network and type the 6-digit code once. Pairing tokens are
  stored per browser (cookie) and on the tablet (hashed); five wrong codes lock pairing until
  "New code" is tapped. The server listens only on the Wi-Fi address and only while the app is in
  the foreground. Plain HTTP: trusted networks only. Networks with client isolation (eduroam)
  block it.
- **Over adb (USB or wireless debugging),** nothing exposed to the network:

- **Windows:** `powershell -ExecutionPolicy Bypass -File tools\InkNotesLive.ps1 -InstallShortcut`
  creates "Digital Annals Live" on the Desktop and in the Start menu. It runs as a tray icon, waits for
  the tablet, keeps `adb forward tcp:8765 localabstract:inknotes-live` alive and opens the viewer.
  Right-click the tray icon → *Connect over Wi-Fi…* to type the wireless debugging address; while
  on USB it learns that address by itself. When the tablet isn't reachable, double-clicking the
  tray icon (or *Connection and log…*) opens a window that says what is wrong (no tablet, PC not
  allowed, app not running, Wi-Fi address not answering), what to do about it, a log of
  connection attempts, and buttons to connect, pair, start the app or turn on wireless debugging
  over USB. A stuck adb server is restarted automatically. It looks for adb in `local.properties`' SDK,
  `%ANDROID_HOME%`, `%LOCALAPPDATA%\Android\Sdk`, `%USERPROFILE%\tools\platform-tools`, then
  `PATH`, and offers to download Google's platform-tools if none is found.
- **Without the shortcut:** `tools\live-viewer.bat`; Linux/macOS: `tools/live-viewer.sh`.
  Then open http://localhost:8765/ .

## 7. Checking that it works

- `adb shell pidof cz.inknotes` prints a process id while the app is open.
- With the port forward active, `curl http://localhost:8765/api/doc` returns JSON describing the
  open document (`{"doc":null}` when none is open).
- Logs: `adb logcat -s InkNotes`.

## Rules for agents working on a real user's tablet

- The tablet holds the user's real notes. Test on copies (e.g. in a hidden vault folder such as
  `.perf/`), compare checksums of real files before and after, and delete test files afterwards.
- Installing an update restarts the app. Before that, check the open document is saved (the save
  button's content description is "Saved"; an orange dot means unsaved changes).
- Don't uninstall the app, clear its data, or bypass the lock screen.
- Verify the screen (screenshot or `uiautomator dump`) before tapping; coordinates from older
  screenshots go stale when menus animate.
