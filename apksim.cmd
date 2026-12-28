@echo off
setlocal
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0apksim.ps1" %*
exit /b %ERRORLEVEL%
