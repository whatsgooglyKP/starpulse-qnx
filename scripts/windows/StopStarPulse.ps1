<#
.SYNOPSIS
  Stops what StartStarPulse started: the relay, the tunnel, the QNX services, and the QNX VM.

.DESCRIPTION
  Double-click StopStarPulse.bat (or run this script). In order it:
    1. closes the laptop relay and the tunnel window (so the tunnel cannot restart the services)
    2. stops starlink_rm, vehicle_rm and outage_monitor on QNX
    3. shuts the QNX VM down (default): a clean guest halt over ssh, then closes any leftover
       VirtualBox / QEMU / mkqnximage window on the laptop
  Pass -KeepVm to leave the VM running (StartStarPulse will reuse it).
  Every step is best-effort: a failure is printed and the script continues, then exits 0.

.EXAMPLE
  StopStarPulse.bat
  StopStarPulse.bat -KeepVm
#>
[CmdletBinding()]
param(
    [string]$QnxIp = "192.168.56.101",
    [string]$VmDir = (Join-Path $env:USERPROFILE "qnx-vm"),
    [string]$VmName = "",
    [switch]$KeepVm,
    # Legacy: the VM now powers off by default. Kept so an old "StopStarPulse.bat -PowerOffVm" still runs.
    [switch]$PowerOffVm
)

$ErrorActionPreference = "Continue"
$Host.UI.RawUI.WindowTitle = "StarPulse QNX stop"
function Say([string]$msg) { Write-Host "[StarPulse] $msg" -ForegroundColor Cyan }
function Info([string]$msg) { Write-Host "            $msg" -ForegroundColor White }

function Test-Tcp([string]$HostName, [int]$Port, [int]$TimeoutMs = 1500) {
    $c = New-Object System.Net.Sockets.TcpClient
    try {
        $iar = $c.BeginConnect($HostName, $Port, $null, $null)
        if (-not $iar.AsyncWaitHandle.WaitOne($TimeoutMs, $false)) { return $false }
        $c.EndConnect($iar)
        return $true
    } catch { return $false } finally { $c.Close() }
}

function Wait-TcpDown([string]$HostName, [int]$Port, [int]$Seconds) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    do {
        if (-not (Test-Tcp $HostName $Port 800)) { return $true }
        Start-Sleep -Milliseconds 500
    } while ((Get-Date) -lt $deadline)
    return $false
}

$SshOpts = @("-c", "aes128-ctr", "-o", "MACs=hmac-sha2-256", "-o", "BatchMode=yes",
    "-o", "ConnectTimeout=5", "-o", "StrictHostKeyChecking=accept-new")

function Get-VBoxManage {
    foreach ($cand in @($env:VBOX_MSI_INSTALL_PATH, $env:VBOX_INSTALL_PATH, "C:\Program Files\Oracle\VirtualBox")) {
        if ($cand) {
            $exe = Join-Path $cand "VBoxManage.exe"
            if (Test-Path $exe) { return $exe }
        }
    }
    $c = Get-Command VBoxManage.exe -ErrorAction SilentlyContinue
    if ($c) { return $c.Source }
    return $null
}

function Get-RunningQnxVms([string]$vbox) {
    $found = @()
    $folder = Split-Path $VmDir -Leaf
    foreach ($line in (& $vbox list runningvms 2>$null)) {
        if ($line -notmatch '^"(.+)" \{([0-9a-fA-F-]+)\}$') { continue }
        $name = $Matches[1]; $uuid = $Matches[2]
        $hit = $false
        if ($VmName -and $name -eq $VmName) { $hit = $true }
        if (-not $hit -and $name -eq $folder) { $hit = $true }
        if (-not $hit -and $name -match "qnx") { $hit = $true }
        if (-not $hit) {
            $cfg = (& $vbox showvminfo $uuid --machinereadable 2>$null | Select-String '^CfgFile=') -replace '^CfgFile="?(.*?)"?$', '$1'
            if ($cfg -and $cfg.ToString().ToLower().StartsWith($VmDir.ToLower())) { $hit = $true }
        }
        if ($hit) { $found += @{ Name = $name; Uuid = $uuid } }
    }
    return $found
}

# ---------------------------------------------------------------- 1. Laptop side first, so the tunnel cannot restart the services.
$procs = @()
try {
    $procs = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
            $_.ProcessId -ne $PID -and $_.CommandLine -and (
                $_.CommandLine -like "*laptop_relay.py*" -or
                $_.CommandLine -like "*StarPulseTunnel.ps1*" -or
                ($_.Name -eq "ssh.exe" -and $_.CommandLine -like "*9200:192.168.100.1:9200*"))
        })
} catch { }
foreach ($p in $procs) {
    try { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue } catch { }
}
if ($procs.Count -gt 0) { Say "Closed the laptop relay and the tunnel window ($($procs.Count) process(es))." }
else { Say "No relay or tunnel process was running." }

# ---------------------------------------------------------------- 2. QNX services (best effort).
$sshUp = Test-Tcp $QnxIp 22 1500
if ($sshUp) {
    try {
        & ssh @SshOpts "root@$QnxIp" "slay starlink_rm >/dev/null 2>&1; slay vehicle_rm >/dev/null 2>&1; slay outage_monitor >/dev/null 2>&1; echo stopped" 2>&1 | Out-Null
    } catch { }
    Say "Stopped starlink_rm, vehicle_rm and outage_monitor on QNX."
} else {
    Say "The QNX VM is not answering on ${QnxIp}:22; skipping the service stop."
}

# ---------------------------------------------------------------- 3. QNX VM (default: shut it down).
if ($PowerOffVm -and $KeepVm) {
    Say "-PowerOffVm is no longer needed (the VM now shuts down by default); -KeepVm wins."
} elseif ($PowerOffVm) {
    Info "-PowerOffVm is no longer needed: a plain StopStarPulse.bat already shuts the VM down."
}
if ($KeepVm) {
    Say "Leaving the QNX VM running (StartStarPulse will reuse it)."
    Info "A plain double-click of StopStarPulse.bat shuts the VM down too. You passed -KeepVm."
    exit 0
}

Say "Shutting down the QNX VM."
# QNX 8.0 Utilities Reference: bare `shutdown` reboots (-S reboot is the default).
# `shutdown -b` and `shutdown -S system` halt and do not reboot.
# https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.utilities/topic/s/shutdown.html
if (Test-Tcp $QnxIp 22 1500) {
    Say "Asking QNX to halt over ssh (shutdown -b -S system; this is a halt, not a reboot) ..."
    try {
        # The ssh session drops as the guest goes down, so don't wait on it.
        Start-Process -FilePath "ssh" -ArgumentList ($SshOpts + @("root@$QnxIp", "shutdown -b -S system")) -WindowStyle Hidden | Out-Null
    } catch { }
    if (Wait-TcpDown $QnxIp 22 20) {
        Say "The VM is no longer answering on port 22."
    } else {
        Say "The VM is still answering on port 22 after 20 s; I'll close it from this laptop next."
    }
} else {
    Say "The VM was already not answering on port 22; I'll close any leftover window on this laptop."
}

# 3b. VirtualBox: ACPI power-button, then a hard poweroff if it is still running.
$vbox = Get-VBoxManage
if ($vbox) {
    $vms = @()
    try { $vms = @(Get-RunningQnxVms $vbox) } catch { }
    if ($vms.Count -eq 0) {
        Say "No matching VirtualBox VM is running (by name, 'qnx', or files under $VmDir)."
    } else {
        foreach ($v in $vms) {
            Say "Asking VirtualBox to power off '$($v.Name)' (ACPI power button) ..."
            try { & $vbox controlvm $v.Uuid acpipowerbutton 2>&1 | Out-Null } catch { }
        }
        Start-Sleep -Seconds 5
        foreach ($v in $vms) {
            $still = $false
            try {
                foreach ($line in (& $vbox list runningvms 2>$null)) {
                    if ($line -match '\{([0-9a-fA-F-]+)\}' -and $Matches[1] -eq $v.Uuid) { $still = $true }
                }
            } catch { }
            if ($still) {
                Say "VM '$($v.Name)' is still running; turning it off now."
                try { & $vbox controlvm $v.Uuid poweroff 2>&1 | Out-Null } catch { }
            } else {
                Say "VirtualBox VM '$($v.Name)' has powered off."
            }
        }
    }
} else {
    Say "VBoxManage is not on this PC; skipping the VirtualBox step (normal if the VM was started with mkqnximage / QEMU)."
}

# 3c. QEMU and the cmd window StartStarPulse opened for `mkqnximage --run`.
$vmDirLower = $VmDir.ToLower()
$hostProcs = @()
try {
    $hostProcs = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
            $_.ProcessId -ne $PID -and $_.ParentProcessId -ne $PID -and (
                $_.Name -like "qemu-system*.exe" -or
                ($_.CommandLine -and (
                    $_.CommandLine -like "*mkqnximage*" -or
                    ($_.CommandLine.ToLower().Contains($vmDirLower) -and
                     ($_.Name -eq "cmd.exe" -or $_.Name -eq "powershell.exe") -and
                     ($_.CommandLine -like "*mkqnximage*" -or $_.CommandLine -like "*StarPulse QNX VM*" -or $_.CommandLine -like "*qnxsdp-env*"))
                    ))
            )
        })
} catch { }
if ($hostProcs.Count -gt 0) {
    foreach ($p in $hostProcs) {
        try { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue } catch { }
    }
    Say "Closed $($hostProcs.Count) leftover VM process(es) on this laptop (QEMU and/or the mkqnximage window)."
} else {
    Say "No leftover QEMU or mkqnximage window was running."
}

Say "Done. The relay, the tunnel, the QNX services and the VM are stopped."
Info "Next drive: double-click StartStarPulse.bat (it will start the VM again)."
exit 0
