# InkNotes

Android handwriting app for a Markdown vault, built for a Lenovo Tab P11 Plus (Android 12) with
the Lenovo Precision Pen 2. Sketches are SVG files embedded in Markdown notes; everything is
ordinary files in one vault folder, synced two-way with Nextcloud by the app itself.

## Status

| Milestone | State |
|---|---|
| M1 Inking (Jetpack Ink, palm rejection, eraser, undo) | done |
| M2 Canvas (pan/zoom, lock, fit width, grid, straight lines + angle), lasso select/move/copy/restyle | done |
| M3 Vault + SVG sketches (atomic writes, conflict copies, gallery) | done |
| S1 Built-in Nextcloud sync (WebDAV, Login Flow v2) | done |
| M4 Markdown notes (browser, editor, preview, insert sketch at cursor) | done |
| P0 PDF spike (PdfBox-Android + PdfRenderer, see docs/P0-pdf-spike.md) | done |
| M6 Handwritten notebooks (PDF, dot/line/grid paper, add/delete pages) | in testing |
| PC live viewer over USB (tools/live-viewer.bat) | in testing |
| M5 PDF annotation → M7 polish | planned |

## Using it

- **Pen**: lower side button = eraser, upper side button = lasso select. Hold the pen still at the
  end of a stroke to snap it to a straight line.
- **Fingers**: pan, pinch zoom, double-tap to fit the page width; the padlock disables them.
- **Notebooks**: New note → Handwritten creates a PDF (dots, lines, grid or blank). Ink is stored as
  standard PDF annotations, so it shows in any PDF reader; pages are added and deleted from the page bar.
- **PC live viewer**: double-click **InkNotes Live** on the desktop (created by
  `tools\InkNotesLive.ps1 -InstallShortcut`; the setup script offers it). It sits in the tray, waits
  for the tablet on USB, keeps the connection alive and opens the viewer window, which shows the
  sketch or notebook open on the tablet with its own pan/zoom (wheel scrolls, Ctrl+wheel zooms,
  F fits width, T follows the tablet). The blue frame is the tablet's view: drag it to move the
  tablet, drag a corner to zoom it, double-click anywhere to send the tablet there. Works over the
  USB debugging connection only; nothing is exposed to the network. Without the shortcut:
  `tools\live-viewer.bat` (Linux/macOS: `tools/live-viewer.sh`).
- **Saving**: the save button next to ✓ saves without leaving the page (dot = unsaved, red = the
  last save failed). Documents also save 30 s after the last stroke, on Done/back and when the app
  goes to the background. If a save fails, the strokes stay on the page and a rescue copy is written
  to the app's private storage; opening the document again offers to restore the missing strokes.
- **Sync**: Settings → Nextcloud sync. The vault mirrors your whole Nextcloud on demand: the notes
  browser lists every server folder, notes/notebooks/sketches are downloaded when opened (cloud
  icon until then), other files are grayed out and never downloaded. Files on the tablet and
  "folders kept on this tablet" (fully mirrored) sync after each save and when the app opens;
  nothing is ever overwritten (both versions are kept as `name (conflict …).ext`). Vaults from
  before this layout are moved once into `<old server folder>/…` on first start.

## Building on a new Windows computer

```powershell
git clone https://github.com/bruhduh726/inknotes.git
cd inknotes
powershell -ExecutionPolicy Bypass -File tools\setup-windows.ps1
.\gradlew installRelease
```

The setup script installs JDK 21 and the Android SDK into your user folders (no admin rights),
verifies the downloads' checksums, shows you the Android SDK license to accept, and writes
`local.properties`. On the tablet: Settings → About → tap *Build number* 7× to enable developer
options, then turn on *USB debugging* and accept the computer's key when you connect it.

The debug signing key is committed (`app/signing/`), so a build from any computer installs over
the existing app and keeps its settings and Nextcloud login.

Install the **release** build for daily use: it is shrunk (~5 MB instead of ~80 MB) and much faster
than a debug build. Both are signed with the same key, so either installs over the other.

Unit tests: `.\gradlew testDebugUnitTest`

### Versions

JDK 21 (Temurin), Android Gradle Plugin 8.13.2, Gradle 8.14.3 (wrapper), Kotlin 2.2.21,
compileSdk/targetSdk 36, minSdk 31, `androidx.ink` 1.0.0, Compose BOM 2025.12.01, OkHttp 4.12,
commonmark-java 0.30.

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
