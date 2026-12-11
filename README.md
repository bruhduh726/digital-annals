# Digital Annals

Android handwriting app for a Markdown vault: handwritten PDF notebooks, SVG sketches embedded in
Markdown notes, shapes and plots, all stored as ordinary files in one folder. Optionally synced
two-way with Nextcloud by the app itself; without Nextcloud it works fully offline. Built on a
Lenovo Tab P11 Plus (Android 12) with the Lenovo Precision Pen 2. The launcher icon is labelled
"DA". (Earlier name: InkNotes, which still appears in the code's package `cz.inknotes` and in the
file-format markers, so that existing notes keep working.)

Free and open source under the [MIT licence](LICENSE).

## For friends: installing the app

1. On the tablet, open **[Releases](https://github.com/bruhduh726/digital-annals/releases/latest)** and download the
   `.apk` file of the newest version.
2. Open it. Android asks to allow installing apps from your browser or file manager: allow it,
   then tap Install. (Play Protect may warn that the app is unknown; choose "Install anyway".)
3. Open **DA**, grant "All files access" (the notes are normal files in a folder you choose) and
   pick or create the notes folder.

**Requirements:** Android 12 or newer, 64-bit (almost every tablet from the last years). A stylus
is strongly recommended. Tested only on a Lenovo Tab P11 Plus with the Lenovo Precision Pen 2:
on other tablets things may behave differently, so please report what you find. The pen's two side
buttons are used as eraser (lower) and lasso (upper); pens with other buttons may not match yet.

**Syncing your notes:**
- **Nextcloud** (some universities and many self-hosters run one): built in. Settings menu →
  "Nextcloud sync…". Notes are uploaded after each save and fetched when the app opens.
- **Google Drive, OneDrive, Dropbox, another PC:** the notes folder is a plain folder, so a
  folder-sync app can keep it in sync, e.g. *FolderSync*, *Autosync for Google Drive/OneDrive*, or
  *Syncthing* (to your PC). Let only one tool sync the folder.
- **Nothing:** everything works offline. Back the folder up now and then.

**Updates:** install the new `.apk` from Releases over the old one; notes and settings stay. On
GitHub, "Watch → Custom → Releases" notifies you about new versions. Only install Digital Annals
APKs from this page: an APK from anywhere else is not this app.

**Problems or ideas:** open an issue at https://github.com/bruhduh726/digital-annals/issues or message me.

**Building it yourself / installing from a PC: see [INSTALL.md](INSTALL.md)** (step by step, also
for AI agents).

## Status

| Milestone | State |
|---|---|
| M1 Inking (Jetpack Ink, palm rejection, eraser, undo) | done |
| M2 Canvas (pan/zoom, lock, fit width, grid, straight lines + angle), lasso select/move/copy/restyle | done |
| M3 Vault + SVG sketches (atomic writes, conflict copies, gallery) | done |
| S1 Built-in Nextcloud sync (WebDAV, Login Flow v2) | done |
| M4 Markdown notes (browser, editor, preview, insert sketch at cursor) | done |
| P0 PDF spike (PdfBox-Android + PdfRenderer, see docs/P0-pdf-spike.md) | done |
| M6 Handwritten notebooks (PDF, dot/line/grid paper, add/delete pages) | done |
| Shapes (rectangle, circle, plot axes with grid; reshape by handles), snippets, images | done |
| PC live viewer over USB or wireless debugging (tray app `tools/InkNotesLive.ps1`, "Digital Annals Live") | done |
| M5 PDF annotation → M7 polish | planned |

## Using it

- **Pen**: lower side button = eraser, upper side button = lasso select. Hold the pen still at the
  end of a stroke to snap it to a straight line.
- **Fingers**: pan, pinch zoom, double-tap to fit the page width; double two-finger tap = undo;
  the padlock disables them.
- **Shapes**: the shape button draws rectangles, circles and plot axes with a grid (tap it again
  for the menu). Select a shape (tap it with the lasso tool) to drag its handles: corners keep
  right angles, a plot's grid keeps its step and its origin (round handle) snaps to grid crossings,
  a straight line's ends move with angle snapping.
- **Snippets**: the scissors copy a rectangle of a notebook (page, images, ink) as an image;
  the clipboard button pastes it into any notebook.
- **Notebooks**: New note → Handwritten creates a PDF (dots, lines, grid or blank). Ink is stored as
  standard PDF annotations, so it shows in any PDF reader; pages are added and deleted from the page bar.
- **Show on PC over Wi-Fi**: the cast button in the drawing toolbar (or Settings → *Show on PC over
  Wi-Fi…*). Switch it on and open the address it shows in any browser on a computer on the same
  Wi-Fi; the first time, the browser asks for the 6-digit code shown on the tablet and remembers
  the computer afterwards. Shows the open notebook or sketch live, lets you move the tablet's view
  and drop images onto the page. Only while the app is in front; unencrypted, so for your own
  Wi-Fi or a phone hotspot (university networks usually block devices from reaching each other).
- **PC live viewer over USB** (needs adb, i.e. Developer options: an advanced feature): double-click
  **Digital Annals Live** on the desktop (created by
  `tools\InkNotesLive.ps1 -InstallShortcut`; the setup script offers it). It sits in the tray, waits
  for the tablet on USB or Wi-Fi (wireless debugging), keeps the connection alive and opens the viewer window, which shows the
  sketch or notebook open on the tablet with its own pan/zoom (wheel scrolls, Ctrl+wheel zooms,
  F fits width, T follows the tablet). The blue frame is the tablet's view: drag it to move the
  tablet, drag a corner to zoom it, double-click anywhere to send the tablet there. Works over the
  adb debugging connection only (USB or wireless debugging); nothing is exposed to the network.
  The viewer only polls while its browser tab is visible. Without the shortcut:
  `tools\live-viewer.bat` (Linux/macOS: `tools/live-viewer.sh`).
- **Saving**: the save button next to ✓ saves without leaving the page (dot = unsaved, red = the
  last save failed). Documents also save 30 s after the last stroke, on Done/back and when the app
  goes to the background. If a save fails, the strokes stay on the page and a rescue copy is written
  to the app's private storage; opening the document again offers to restore the missing strokes.
- **Sync** (optional): Settings → Nextcloud sync. The vault mirrors your whole Nextcloud on demand: the notes
  browser lists every server folder, notes/notebooks/sketches are downloaded when opened (cloud
  icon until then), other files are grayed out and never downloaded. Files on the tablet and
  "folders kept on this tablet" (fully mirrored) sync after each save and when the app opens;
  nothing is ever overwritten (both versions are kept as `name (conflict …).ext`). Vaults from
  before this layout are moved once into `<old server folder>/…` on first start.

## Building on a new Windows computer

Short version; [INSTALL.md](INSTALL.md) has the full steps, Linux/macOS, Wi-Fi install and troubleshooting.

```powershell
git clone https://github.com/bruhduh726/digital-annals.git
cd digital-annals
powershell -ExecutionPolicy Bypass -File tools\setup-windows.ps1
.\gradlew installRelease
```

The setup script installs JDK 21 and the Android SDK into your user folders (no admin rights),
verifies the downloads' checksums, shows you the Android SDK license to accept, and writes
`local.properties`. On the tablet: Settings → About → tap *Build number* 7× to enable developer
options, then turn on *USB debugging* and accept the computer's key when you connect it.

Signing: published APKs are signed with a private release key that is not in the repository.
Builds on a computer without it are signed with the shared development key in `app/signing/`, so
they install over each other but **not** over an app installed from Releases (see INSTALL.md).

Install the **release** build for daily use: it is shrunk (~5 MB instead of ~80 MB) and much faster
than a debug build.

Unit tests: `.\gradlew testDebugUnitTest`

### Versions

JDK 21 (Temurin), Android Gradle Plugin 8.13.2, Gradle 8.14.3 (wrapper), Kotlin 2.2.21,
compileSdk/targetSdk 36, minSdk 31 (Android 12), arm64-v8a only, `androidx.ink` 1.1.0-alpha10,
Compose BOM 2025.12.01, OkHttp 4.12, commonmark-java 0.30, PdfBox-Android 2.0.27. All
dependencies are open source under permissive licences (Apache 2.0; commonmark: BSD-2).

## Performance and safety notes

- **Saving a notebook** appends an incremental update to the PDF without parsing it again
  (`pdf/PdfAppend`): new strokes plus the changed pages' annotation lists, written to a temp file
  that atomically replaces the PDF. Unchanged strokes are recognised by their annotation name
  (`/NM`), so a save costs the same for 50 or 50,000 strokes (~50-200 ms on the tablet). PdfBox
  writes only when the structure needs it (first save of an older page, conflict copies, adding or
  deleting pages, PDFs with cross-reference streams).
- **Opening** parses the PDF once (PdfBox 2.0 parses every object up front) and decodes the strokes
  on all cores. Stroke centre lines (`/InkList`) are simplified to 0.1 pt, which makes files ~30 %
  smaller and faster to parse; the exact stroke data is stored separately and is never simplified.
- **Drawing** keeps the committed strokes in bitmap tiles per band of the page (`canvas/StrokeBands`),
  so panning is as fast as on an empty page; only bands near the view keep a tile.
- **Shapes** are previewed as plain lines while the pen moves and become ink strokes once, when it
  lifts (building an ink stroke costs ~1 ms, too much to redo for a plot's grid on every frame).
  They are ordinary ink strokes, recognisable later by a fixed timestamp step per shape kind.
- **Sync** after autosaves waits until writing pauses (2 min); leaving the page uploads at once.
- `app/src/test/.../tools/StressFileTool` builds a large notebook for measurements.

## Layout

```
app/src/main/java/cz/inknotes/
  canvas/    InkCanvasView (input routing, pan/zoom, eraser, lasso, straight lines), viewport, grid
  model/     pure Kotlin: InkStroke, EditHistory (undo), Lasso, LineAngle
  svg/       SVG writer/reader (outline paths + JSON stroke data in <metadata>)
  markdown/  relative paths, embed insertion, headings, line endings, parser (commonmark)
  vault/     VaultFs (atomic writes), DocumentStore (conflict copies), file names
  sync/      SyncEngine (two-way, pure Kotlin), WebDAV client, Nextcloud login, SyncManager
  ui/        Compose screens (the note preview is native Compose, no WebView)
```

Everything outside `canvas/` and `ui/` is plain Kotlin with JVM unit tests.
