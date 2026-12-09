# Notes for AI agents

- **Install / build / deploy:** follow [INSTALL.md](INSTALL.md). Build with
  `gradlew testDebugUnitTest assembleRelease`, install with `gradlew installRelease` or
  `adb install -r app/build/outputs/apk/release/app-release.apk`.
- **Code map and design notes:** [README.md](README.md) (sections "Layout" and
  "Performance and safety notes"). Everything outside `canvas/` and `ui/` is plain Kotlin with JVM
  unit tests in `app/src/test`.
- **Nextcloud is optional**; the app is fully usable offline with a local vault folder.
- **Name:** the app is "Digital Annals" (launcher label "DA"); it was called InkNotes, which stays
  in the package `cz.inknotes`, log tag, socket names and **file-format markers** (`/InkNotesData`,
  `inknotes-` annotation names, `<metadata id="inknotes-data">`, PDF creator "InkNotes"). Never
  rename those: existing notes would no longer be recognised.
- **Signing:** see "Signing keys" in INSTALL.md. Without the private release key, builds cannot
  update an app installed from GitHub Releases; don't uninstall to work around it without asking.
- **A real tablet holds real notes.** Read "Rules for agents working on a real user's tablet" at
  the end of INSTALL.md before installing, tapping or writing files on a device.
- Debug hooks on the device: the live viewer API (`adb forward tcp:8765 localabstract:inknotes-live`,
  then `GET /api/doc`, `GET /api/viewport`), logs via `adb logcat -s InkNotes`, and opening a
  document at launch with
  `adb shell am start -n cz.inknotes/.MainActivity -e cz.inknotes.OPEN "'<vault-relative path>'"`
  (read only when the app starts, so force-stop it first, after checking the document is saved).
