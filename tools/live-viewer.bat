@echo off
rem Digital Annals PC live viewer: connects to the tablet over USB and opens the viewer in the browser.
rem The tablet must be connected with USB debugging allowed, and Digital Annals must be running.
setlocal
set PORT=8765
set ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe
if not exist "%ADB%" set ADB=adb
"%ADB%" forward tcp:%PORT% localabstract:inknotes-live
if errorlevel 1 (
  echo.
  echo Could not reach the tablet. Is it connected with USB debugging allowed?
  pause
  exit /b 1
)
start "" http://localhost:%PORT%/
