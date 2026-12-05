@echo off
rem StarPulse QNX one-click launcher. Double-click me (as your normal user).
rem All the work is in StartStarPulse.ps1 next to this file. Options pass through, e.g.
rem   StartStarPulse.bat -VmWindow -ForceDeploy
setlocal
title StarPulse QNX launcher
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0StartStarPulse.ps1" %*
set "RC=%ERRORLEVEL%"
echo.
if not "%RC%"=="0" echo StartStarPulse stopped early (code %RC%). Read the message above.
pause
exit /b %RC%
