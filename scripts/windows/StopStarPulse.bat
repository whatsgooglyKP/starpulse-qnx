@echo off
rem Stops the StarPulse relay, tunnel and QNX services. Add -PowerOffVm to shut the VM down too.
setlocal
title StarPulse QNX stop
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0StopStarPulse.ps1" %*
set "RC=%ERRORLEVEL%"
echo.
pause
exit /b %RC%
