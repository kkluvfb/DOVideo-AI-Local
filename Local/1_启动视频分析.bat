@echo off
chcp 65001 >nul
setlocal
set PYTHONUTF8=1
cd /d "%~dp0"
set "PWSH=%LOCALAPPDATA%\Microsoft\WindowsApps\pwsh.exe"
if not exist "%PWSH%" set "PWSH=pwsh.exe"
set "SWITCH="
if /i "%~1"=="check" set "SWITCH=-CheckOnly"
if /i "%~1"=="silent" set "SWITCH=-NoBrowser"
"%PWSH%" -NoProfile -File "%CD%\run.ps1" %SWITCH%
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" pause
exit /b %RC%
