<#
.SYNOPSIS
  Stops what StartStarPulse started: the QNX services, the tunnel window and the relay window.
  The QNX VM is left running (StartStarPulse reuses it) unless you pass -PowerOffVm.
.EXAMPLE
  StopStarPulse.bat
  StopStarPulse.bat -PowerOffVm
#>
[CmdletBinding()]
param(
    [string]$QnxIp = "192.168.56.101",
    [string]$VmDir = "C:\Users\pinar\qnx-vm",
    [string]$VmName = "",
    [switch]$PowerOffVm
)
$ErrorActionPreference = "Continue"
function Say([string]$msg) { Write-Host "[StarPulse] $msg" -ForegroundColor Cyan }

function Test-Tcp([string]$HostName, [int]$Port, [int]$TimeoutMs = 1500) {
    $c = New-Object System.Net.Sockets.TcpClient
    try {
        $iar = $c.BeginConnect($HostName, $Port, $null, $null)
        if (-not $iar.AsyncWaitHandle.WaitOne($TimeoutMs, $false)) { return $false }
        $c.EndConnect($iar)
        return $true
    } catch { return $false } finally { $c.Close() }
}

# 1. Laptop side first, so the tunnel window cannot restart the services.
$procs = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
        $_.ProcessId -ne $PID -and $_.CommandLine -and (
            $_.CommandLine -like "*laptop_relay.py*" -or
            $_.CommandLine -like "*StarPulseTunnel.ps1*" -or
            ($_.Name -eq "ssh.exe" -and $_.CommandLine -like "*9200:192.168.100.1:9200*"))
    })
foreach ($p in $procs) {
    Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
}
Say "Closed $($procs.Count) StarPulse process(es) (relay, tunnel)."

# 2. QNX side (best effort).
if (Test-Tcp $QnxIp 22 1500) {
    & ssh -c aes128-ctr -o MACs=hmac-sha2-256 -o BatchMode=yes -o ConnectTimeout=5 "root@$QnxIp" `
        "slay starlink_rm >/dev/null 2>&1; slay vehicle_rm >/dev/null 2>&1; slay outage_monitor >/dev/null 2>&1; echo stopped" 2>&1 | Out-Null
    Say "Stopped starlink_rm, vehicle_rm, outage_monitor on QNX."
}

# 3. Optional VM power-off.
if ($PowerOffVm) {
    $vbox = $null
    foreach ($cand in @($env:VBOX_MSI_INSTALL_PATH, $env:VBOX_INSTALL_PATH, "C:\Program Files\Oracle\VirtualBox")) {
        if ($cand -and (Test-Path (Join-Path $cand "VBoxManage.exe"))) { $vbox = Join-Path $cand "VBoxManage.exe"; break }
    }
    $target = $null
    if ($vbox) {
        foreach ($line in (& $vbox list runningvms 2>$null)) {
            if ($line -match '^"(.+)" \{([0-9a-fA-F-]+)\}$') {
                $name = $Matches[1]; $uuid = $Matches[2]
                if (($VmName -and $name -eq $VmName) -or (-not $VmName -and ($name -eq (Split-Path $VmDir -Leaf) -or $name -match "qnx"))) {
                    $target = $uuid; break
                }
            }
        }
    }
    if ($target) {
        & $vbox controlvm $target acpipowerbutton
        Say "Asked the QNX VM to power off."
    } else {
        Say "No running QNX VM found to power off (close its VirtualBox window if one is open)."
    }
} else {
    Say "QNX VM left running (StartStarPulse.bat reuses it). Use StopStarPulse.bat -PowerOffVm to shut it down."
}
exit 0
