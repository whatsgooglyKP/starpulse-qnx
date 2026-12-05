@echo off
rem Stops the StarPulse relay, tunnel, QNX services, and the QNX VM.
rem To leave the VM running:  StopStarPulse.bat -KeepVm
setlocal
title StarPulse QNX stop
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0StopStarPulse.ps1" %*
set "RC=%ERRORLEVEL%"
echo.
pause
exit /b %RC%
