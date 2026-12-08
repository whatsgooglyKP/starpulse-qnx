@echo off
rem Opened by StartStarPulse.ps1 in its own window. Boots the QNX VM with mkqnximage --run.
rem Usage: set SP_VM_ENV, SP_VM_DIR, SP_VM_STATUS, then run StarPulseVm.cmd
rem    or: StarPulseVm.cmd <qnxsdp-env.bat> <VM folder> <status file>
rem Each step is on its own line and uses "call", so a batch file (the SDP env script, or
rem mkqnximage if it is a .bat/.cmd wrapper) returns here instead of ending the script early.
rem When mkqnximage returns, its exit code goes to the status file so the launcher can see
rem that the VM did not boot and restart it once.
title StarPulse QNX VM
rem The launcher passes the three paths in SP_VM_ENV, SP_VM_DIR and SP_VM_STATUS (no command-line
rem quoting needed). Arguments on the command line still work if someone runs this by hand.
if defined SP_VM_ENV set "SP_ENV=%SP_VM_ENV%"
if defined SP_VM_DIR set "SP_VMDIR=%SP_VM_DIR%"
if defined SP_VM_STATUS set "SP_STATUS=%SP_VM_STATUS%"
if not "%~1"=="" set "SP_ENV=%~1"
if not "%~2"=="" set "SP_VMDIR=%~2"
if not "%~3"=="" set "SP_STATUS=%~3"
if exist "%SP_STATUS%" del /q "%SP_STATUS%" >nul 2>&1
if exist "%SP_ENV%" (
    call "%SP_ENV%"
) else (
    echo QNX SDP env script not found: %SP_ENV%
)
cd /d "%SP_VMDIR%"
if errorlevel 1 (
    echo Could not open the VM folder %SP_VMDIR%.
    >"%SP_STATUS%" echo exit 90
    goto :eof
)
echo Starting the QNX VM: mkqnximage --run  (in %CD%)
call mkqnximage --run
set "SP_RC=%ERRORLEVEL%"
>"%SP_STATUS%" echo exit %SP_RC%
echo.
echo mkqnximage --run ended (code %SP_RC%).
if not "%SP_RC%"=="0" echo The launcher will restart the VM once. You can leave this window open.
