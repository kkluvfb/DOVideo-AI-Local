@echo off
chcp 65001 >nul
setlocal
set PYTHONUTF8=1
cd /d "%~dp0"
set "PWSH=%LOCALAPPDATA%\Microsoft\WindowsApps\pwsh.exe"
if not exist "%PWSH%" set "PWSH=pwsh.exe"
"%PWSH%" -NoProfile -File "%CD%\run.ps1" -CheckOnly
set "RC=%ERRORLEVEL%"
if "%~1"=="" pause
exit /b %RC%
