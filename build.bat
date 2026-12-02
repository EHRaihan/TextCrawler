@echo off
REM One-click Windows build. Creates .venv, installs dependencies, builds dist\LinkBinder.exe
REM Extra arguments are passed through, e.g.:  build.bat --with-js
setlocal
cd /d "%~dp0"

where python >nul 2>nul
if errorlevel 1 (
    echo Python 3.9+ was not found on PATH. Install it from https://www.python.org/downloads/
    echo and tick "Add python.exe to PATH" during setup.
    exit /b 1
)

if not exist ".venv\Scripts\python.exe" (
    echo Creating virtual environment...
    python -m venv .venv || exit /b 1
)

".venv\Scripts\python.exe" build_app.py %*
if errorlevel 1 (
    echo.
    echo Build FAILED.
    exit /b 1
)
echo.
echo Done. Your app is in the dist folder.
endlocal
