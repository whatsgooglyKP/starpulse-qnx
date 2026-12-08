<#
.SYNOPSIS
  One-click StarPulse QNX bring-up on the Windows laptop.

.DESCRIPTION
  Double-click StartStarPulse.bat (it runs this script). In order it:
    1. loads the QNX SDP environment (qnxsdp-env.bat)
    2. checks the laptop can reach the Starlink dish (192.168.100.1:9200)
    3. makes sure the Wi-Fi is a Private network and UDP 9201 / TCP 9202 / UDP 9203
       are allowed in Windows Firewall (one UAC prompt, only if something is missing)
    4. starts the QNX VM if it is not running (VBoxManage headless if a matching VM is registered, else mkqnximage --run in a new window - that path is normal)
    5. waits for ssh on the VM, builds if needed and deploys the binaries
       (/tmp is wiped on every VM boot, so a fresh boot always gets a deploy)
    6. opens the tunnel window: ssh -R 9200 to the dish + starlink_rm, vehicle_rm,
       outage_monitor on QNX, reconnecting by itself if it drops
    7. opens the laptop relay window (scripts\laptop_relay.py, incl. phone auto-discovery)
    8. waits for the dish to show up, opens http://127.0.0.1:9202/ and prints the
       laptop's Starlink Wi-Fi IP
  Run it as your normal user (not "Run as administrator").

.EXAMPLE
  StartStarPulse.bat
  StartStarPulse.bat -VmWindow -ForceDeploy
#>
[CmdletBinding()]
param(
    [string]$SdpDir = "C:\Users\pinar\qnx800",
    [string]$VmDir = "C:\Users\pinar\qnx-vm",
    [string]$RepoDir = "",
    [string]$QnxIp = "192.168.56.101",
    [string]$VmName = "",
    [switch]$VmWindow,
    [switch]$ForceDeploy,
    [switch]$FirewallOnly
)

$ErrorActionPreference = "Continue"
$DishIp = "192.168.100.1"
$DishPort = 9200
$Bins = @("starlink_rm", "vehicle_rm", "outage_monitor")
$RuleSpecs = @(
    @{ Name = "StarPulse vehicle UDP 9201"; Protocol = "UDP"; Port = 9201 },
    @{ Name = "StarPulse bridge HTTP 9202"; Protocol = "TCP"; Port = 9202 },
    @{ Name = "StarPulse discovery UDP 9203"; Protocol = "UDP"; Port = 9203 }
)

function Say([string]$msg) { Write-Host "[StarPulse] $msg" -ForegroundColor Cyan }
function Info([string]$msg) { Write-Host "            $msg" -ForegroundColor White }
function Warn([string]$msg) { Write-Host "[StarPulse] !! $msg" -ForegroundColor White -BackgroundColor DarkBlue }

function Get-WifiProfiles {
    Get-NetConnectionProfile -ErrorAction SilentlyContinue |
        Where-Object { $_.InterfaceAlias -like "Wi-Fi*" -or $_.InterfaceAlias -like "WLAN*" -or $_.InterfaceAlias -like "Wireless*" }
}

function Get-MissingRules {
    $missing = @()
    foreach ($r in $RuleSpecs) {
        $existing = Get-NetFirewallRule -DisplayName $r.Name -ErrorAction SilentlyContinue
        if (-not $existing) { $missing += $r }
    }
    return $missing
}

# ---------------------------------------------------------------- elevated pass (UAC)
if ($FirewallOnly) {
    foreach ($r in $RuleSpecs) {
        if (-not (Get-NetFirewallRule -DisplayName $r.Name -ErrorAction SilentlyContinue)) {
            New-NetFirewallRule -DisplayName $r.Name -Direction Inbound -Action Allow `
                -Protocol $r.Protocol -LocalPort $r.Port -Profile Any | Out-Null
            Write-Host "Added firewall rule: $($r.Name)"
        }
    }
    foreach ($p in @(Get-WifiProfiles | Where-Object { $_.NetworkCategory -eq "Public" })) {
        Set-NetConnectionProfile -InterfaceIndex $p.InterfaceIndex -NetworkCategory Private
        Write-Host "Set $($p.InterfaceAlias) ($($p.Name)) to Private"
    }
    exit 0
}

function Test-Tcp([string]$HostName, [int]$Port, [int]$TimeoutMs = 1500) {
    $c = New-Object System.Net.Sockets.TcpClient
    try {
        $iar = $c.BeginConnect($HostName, $Port, $null, $null)
        if (-not $iar.AsyncWaitHandle.WaitOne($TimeoutMs, $false)) { return $false }
        $c.EndConnect($iar)
        return $true
    } catch {
        return $false
    } finally {
        $c.Close()
    }
}

function Get-WifiIp {
    try {
        $r = Find-NetRoute -RemoteIPAddress $DishIp -ErrorAction Stop |
            Where-Object { $_.IPAddress } | Select-Object -First 1
        if ($r) { return $r.IPAddress }
    } catch { }
    try {
        $a = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction Stop |
            Where-Object { $_.InterfaceAlias -like "Wi-Fi*" -or $_.InterfaceAlias -like "WLAN*" } |
            Select-Object -First 1
        if ($a) { return $a.IPAddress }
    } catch { }
    return $null
}

# ConnectTimeout caps the TCP connect; ServerAlive* drops a session that stops answering
# (about 5 s x 2). Neither helps when the VM answers but a remote command (e.g. sync) hangs,
# so Invoke-NativeTimed also kills the ssh/scp process after a hard time limit.
$SshOpts = @("-c", "aes128-ctr", "-o", "MACs=hmac-sha2-256", "-o", "BatchMode=yes",
    "-o", "ConnectTimeout=5", "-o", "ServerAliveInterval=5", "-o", "ServerAliveCountMax=2",
    "-o", "StrictHostKeyChecking=accept-new")
$SshTimeoutSec = 20        # default hard limit for one ssh command
$SshSyncTimeoutSec = 60    # "sync; df" can be slow on the QNX6 power-safe filesystem
$ScpTimeoutSec = 120       # copying binaries or drive logs can legitimately take a while
$TimeoutExitCode = 124     # same convention as GNU timeout

# Quote one argument the way CommandLineToArgvW / the C runtime parse it.
function ConvertTo-NativeArg([string]$a) {
    if ([string]::IsNullOrEmpty($a)) { return '""' }
    if ($a -notmatch '[\s"]') { return $a }
    $sb = New-Object System.Text.StringBuilder
    [void]$sb.Append('"')
    $bs = 0
    foreach ($ch in $a.ToCharArray()) {
        if ($ch -eq '\') { $bs++; continue }
        if ($ch -eq '"') { [void]$sb.Append('\' * (2 * $bs + 1)); [void]$sb.Append('"'); $bs = 0; continue }
        if ($bs -gt 0) { [void]$sb.Append('\' * $bs); $bs = 0 }
        [void]$sb.Append($ch)
    }
    if ($bs -gt 0) { [void]$sb.Append('\' * (2 * $bs)) }
    [void]$sb.Append('"')
    return $sb.ToString()
}

function Stop-NativeTree([System.Diagnostics.Process]$p) {
    try {
        if ($env:OS -eq "Windows_NT") {
            & taskkill.exe /PID $p.Id /T /F 2>&1 | Out-Null
        }
    } catch { }
    try { if (-not $p.HasExited) { $p.Kill() } } catch { }
}

# Runs ssh/scp/... with a hard time limit and captures stdout+stderr (like "2>&1 | Out-String").
# Returns @{ Code; Out; TimedOut }. On timeout the process tree is killed and Code is 124.
function Invoke-NativeTimed([string]$Exe, [string[]]$Arguments, [int]$TimeoutSec = 20) {
    $exePath = $Exe
    $cmd = Get-Command $Exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($cmd) { $exePath = $cmd.Source }
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $exePath
    $psi.Arguments = (@($Arguments | ForEach-Object { ConvertTo-NativeArg $_ }) -join ' ')
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.RedirectStandardInput = $true
    $psi.CreateNoWindow = $true
    $p = New-Object System.Diagnostics.Process
    $p.StartInfo = $psi
    try {
        [void]$p.Start()
    } catch {
        return @{ Code = 127; Out = "Could not start ${Exe}: $($_.Exception.Message)"; TimedOut = $false }
    }
    try { $p.StandardInput.Close() } catch { }
    $outTask = $p.StandardOutput.ReadToEndAsync()
    $errTask = $p.StandardError.ReadToEndAsync()
    $timedOut = $false
    if (-not $p.WaitForExit($TimeoutSec * 1000)) {
        $timedOut = $true
        Stop-NativeTree $p
        [void]$p.WaitForExit(5000)
    } else {
        $p.WaitForExit()   # let the redirected output finish flushing
    }
    $out = ""
    $err = ""
    try { if ($outTask.Wait(5000)) { $out = $outTask.Result } } catch { }
    try { if ($errTask.Wait(5000)) { $err = $errTask.Result } } catch { }
    $text = $out
    if ($err) {
        if ($text -and -not $text.EndsWith("`n")) { $text += "`n" }
        $text += $err
    }
    if ($text -and -not $text.EndsWith("`n")) { $text += "`n" }   # Out-String always ends with a newline
    $code = $TimeoutExitCode
    if (-not $timedOut) {
        try { $code = $p.ExitCode } catch { $code = 1 }
    }
    try { $p.Dispose() } catch { }
    return @{ Code = $code; Out = $text; TimedOut = $timedOut }
}

function Invoke-Qnx([string]$Command, [int]$TimeoutSec = $SshTimeoutSec) {
    $args1 = @($SshOpts) + @("root@$QnxIp", $Command)
    $r = Invoke-NativeTimed "ssh" $args1 $TimeoutSec
    if (-not $r.TimedOut -and $r.Out -match "REMOTE HOST IDENTIFICATION HAS CHANGED") {
        # The VM image was rebuilt and got a new host key. It is our own host-only VM, so refresh it.
        Warn "The QNX VM has a new ssh host key; replacing the old one for $QnxIp in known_hosts."
        $r = Invoke-NativeTimed "ssh-keygen" @("-R", $QnxIp) 15
        $r = Invoke-NativeTimed "ssh" $args1 $TimeoutSec
    }
    return @{ Code = $r.Code; Out = $r.Out; TimedOut = [bool]$r.TimedOut }
}

function Invoke-QnxScp([string[]]$Sources, [string]$Destination, [int]$TimeoutSec = $ScpTimeoutSec) {
    $args1 = @($ScpOpts) + @($Sources) + @($Destination)
    return Invoke-NativeTimed "scp" $args1 $TimeoutSec
}

# ---------------------------------------------------------------- VM disk housekeeping (step 5)
# The VM's /data partition is only 63 MB and /tmp is a symlink to /data/var/tmp, so it survives reboots.
# On Dec 7 2026 a 33 MB io-sock core dump in /data/var/dumper plus a 25 MB drive capture filled it, and
# the step 5 scp failed with "write remote ... Failure". These helpers free that space safely.

# Remote size listing: one "SPLOG <bytes> <path>" / "SPDUMP <bytes> <path>" line per file.
$QnxListLogs = 'for f in /tmp/starpulse_*.jsonl /tmp/starpulse_drive_capture.jsonl.prev; do if [ -f "$f" ]; then echo "SPLOG $(wc -c < "$f" | tr -d '' '') $f"; fi; done'
$QnxSlay = 'slay starlink_rm >/dev/null 2>&1; slay vehicle_rm >/dev/null 2>&1; slay outage_monitor >/dev/null 2>&1; sleep 1'
$ScpOpts = @("-c", "aes128-ctr", "-o", "MACs=hmac-sha2-256", "-o", "BatchMode=yes",
    "-o", "ConnectTimeout=5", "-o", "ServerAliveInterval=5", "-o", "ServerAliveCountMax=2")

function Format-Size([int64]$bytes) {
    if ($bytes -ge 1048576) { return ("{0:N1} MB" -f ($bytes / 1048576)) }
    if ($bytes -ge 1024) { return ("{0:N0} KB" -f ($bytes / 1024)) }
    return "$bytes B"
}

function Get-Leaf([string]$path) {
    # Remote paths use '/', which Split-Path -Leaf does not split on in Windows PowerShell 5.1.
    return $path.Substring($path.LastIndexOf('/') + 1)
}

function Get-TaggedSizes([string]$text, [string]$tag) {
    $list = @()
    foreach ($line in ($text -split "`r?`n")) {
        if ($line -match ("^\s*" + $tag + "\s+(\d+)\s+(\S+)\s*$")) {
            $list += [pscustomobject]@{ Size = [int64]$Matches[1]; Path = $Matches[2] }
        }
    }
    return $list
}

function Get-QnxDataFree {
    # QNX6 power-safe fs: freed space only shows in df after sync.
    $r = Invoke-Qnx "sync; df -k /data" $SshSyncTimeoutSec
    $freeKb = $null
    $line0 = ""
    foreach ($line in ($r.Out -split "`r?`n")) {
        $parts = @($line.Trim() -split '\s+')
        if ($parts.Count -ge 6 -and ($parts[-1] -eq "/data" -or $parts[-1] -eq "/data/")) {
            if ($parts[3] -match '^\d+$') { $freeKb = [int64]$parts[3]; $line0 = $line.Trim() }
        }
    }
    return @{ FreeKb = $freeKb; Line = $line0; TimedOut = [bool]$r.TimedOut }
}

function Show-QnxDataFree([string]$prefix = "") {
    $d = Get-QnxDataFree
    if ($null -eq $d.FreeKb) {
        if ($d.TimedOut) { Warn "${prefix}Checking free space on the VM's /data timed out after $SshSyncTimeoutSec s; continuing." }
        else { Warn "${prefix}Could not read free space on the VM's /data." }
        return
    }
    $mb = [math]::Round($d.FreeKb / 1024, 1)
    Info "${prefix}VM /data free: $mb MB   ($($d.Line))"
    if ($d.FreeKb -lt 30720) {
        Warn "${prefix}Less than 30 MB free on the VM's /data. The next deploy may fail with scp 'write remote ... Failure'."
    }
}

function Get-TunnelLoop {
    # The tunnel window (StarPulseTunnel.ps1) restarts the QNX services whenever its ssh session ends.
    try {
        return @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
                $_.CommandLine -and (
                    $_.CommandLine -like "*StarPulseTunnel.ps1*" -or
                    ($_.Name -eq "ssh.exe" -and $_.CommandLine -like "*9200:${DishIp}:9200*"))
            })
    } catch { return @() }
}

function Get-QnxDriveLogsWithData {
    # Lists the drive logs on the VM and returns only those with data (size > 0).
    # Returns @{ Ok = $false } if the VM did not answer in time.
    $r = Invoke-Qnx $QnxListLogs
    if ($r.TimedOut) {
        Warn "Checking the drive logs on the VM timed out after $SshTimeoutSec s; skipping the log backup."
        return @{ Ok = $false; Logs = @() }
    }
    $logs = @(Get-TaggedSizes $r.Out "SPLOG" | Where-Object { $_.Size -gt 0 })
    return @{ Ok = $true; Logs = $logs }
}

function Save-QnxDriveLogs {
    # Caller has already stopped the QNX services, so the log files are closed.
    # Lists the logs again so the sizes are from after the services were stopped.
    # Only drive logs with data (size > 0) are backed up.
    $listed = Get-QnxDriveLogsWithData
    if (-not $listed.Ok) { return }
    $logs = @($listed.Logs)
    if ($logs.Count -eq 0) { Info "No new drive logs on the VM; skipping backup."; return }

    $backupDir = Join-Path (Join-Path $env:USERPROFILE "starpulse-logs") (Get-Date -Format "yyyyMMdd_HHmmss")
    New-Item -ItemType Directory -Path $backupDir -Force | Out-Null
    Info "Saving $($logs.Count) drive log(s) from the VM to $backupDir ..."
    # Copy only the files that have data (named one by one, so empty 0 B files are not copied).
    $sources = @($logs | ForEach-Object { "root@${QnxIp}:$($_.Path)" })
    $scpRes = Invoke-QnxScp $sources ($backupDir + [System.IO.Path]::DirectorySeparatorChar)
    $scpCode = $scpRes.Code
    if ($scpRes.TimedOut) { Warn "Copying drive logs from the VM timed out after $ScpTimeoutSec s." }

    # Re-read remote sizes after the copy; a file is only deleted if the laptop copy has exactly that size.
    $after = @{}
    $afterRes = Invoke-Qnx $QnxListLogs
    if ($afterRes.TimedOut) { Warn "Re-checking drive log sizes on the VM timed out; leaving the logs on the VM." }
    foreach ($r in @(Get-TaggedSizes $afterRes.Out "SPLOG")) { $after[$r.Path] = $r.Size }
    # Only these are deleted after a verified backup. starpulse_drive_reports.jsonl is backed up but kept
    # on the VM: outage_monitor reloads the Drive Reports from it at startup (shown on the dashboard).
    $deletable = @("starpulse_drive_capture.jsonl", "starpulse_drive_capture.jsonl.prev", "starpulse_blackbox.jsonl")
    $toDelete = @()
    foreach ($l in $logs) {
        $local = Join-Path $backupDir (Get-Leaf $l.Path)
        $name = Get-Leaf $l.Path
        if ((Test-Path $local) -and $after.ContainsKey($l.Path) -and ((Get-Item $local).Length -eq $after[$l.Path]) -and ($l.Size -eq $after[$l.Path])) {
            if ($deletable -contains $name) {
                Info "  saved $name ($(Format-Size $l.Size)), size matches."
                $toDelete += $l.Path
            } elseif ($name -eq "starpulse_drive_reports.jsonl") {
                Info "  saved $name ($(Format-Size $l.Size)), size matches; kept on the VM for the dashboard Drive Reports."
            } else {
                Info "  saved $name ($(Format-Size $l.Size)), size matches; kept on the VM."
            }
        } elseif ($afterRes.TimedOut) {
            Warn "  could not confirm the size of $name on the VM; leaving it on the VM."
        } else {
            Warn "  $name was not copied completely (scp exit $scpCode); leaving it on the VM."
        }
    }
    if ($toDelete.Count -gt 0) {
        $rm = Invoke-Qnx ("rm -f " + ($toDelete -join " "))
        if ($rm.TimedOut) { Warn "Removing backed-up logs from the VM timed out; they may still be on the VM." }
        else { Info "Removed $($toDelete.Count) backed-up log(s) from the VM." }
    }
}

function Clear-QnxCrashDumps {
    $r = Invoke-Qnx 'for f in /data/var/dumper/*.core; do if [ -f "$f" ]; then echo "SPDUMP $(wc -c < "$f" | tr -d '' '') $f"; rm -f "$f"; fi; done'
    if ($r.TimedOut) { Warn "Checking crash dumps in /data/var/dumper timed out after $SshTimeoutSec s; continuing."; return }
    $dumps = @(Get-TaggedSizes $r.Out "SPDUMP")
    if ($dumps.Count -eq 0) { Info "No crash dumps in /data/var/dumper."; return }
    foreach ($d in $dumps) {
        Info "Crash dump removed: $(Get-Leaf $d.Path) ($(Format-Size $d.Size))"
    }
}

function Clear-QnxStaleTmp {
    # Old Dec 3 copies in the /tmp root only. Never touches /tmp/starpulse/ or keep_files.
    $cmd = 'cd /tmp || exit 0; for n in jitter_bench outage_monitor starlink_rm vehicle_rm rt_path_bench outage_monitor.log starlink_rm.log vehicle_rm.log; do if [ -e "$n" ] && [ ! -d "$n" ]; then echo "SPSTALE $n"; rm -f "$n"; fi; done'
    $names = @()
    $r = Invoke-Qnx $cmd
    if ($r.TimedOut) { Warn "Removing stale copies in /tmp timed out after $SshTimeoutSec s; continuing." }
    foreach ($line in ($r.Out -split "`r?`n")) {
        if ($line -match '^\s*SPSTALE\s+(\S+)\s*$') { $names += $Matches[1] }
    }
    if ($names.Count -gt 0) { Info "Removed stale copies in /tmp (not /tmp/starpulse): $($names -join ', ')" }
}

if (-not $RepoDir) {
    $RepoDir = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
}
$Host.UI.RawUI.WindowTitle = "StarPulse QNX launcher"
Say "StarPulse QNX launcher  (repo: $RepoDir)"

# ---------------------------------------------------------------- 1. QNX SDP environment
$envBat = Join-Path $SdpDir "qnxsdp-env.bat"
if (Test-Path $envBat) {
    $lines = cmd.exe /c "call `"$envBat`" >nul 2>&1 && set"
    foreach ($l in $lines) {
        $i = $l.IndexOf("=")
        if ($i -gt 0) { [Environment]::SetEnvironmentVariable($l.Substring(0, $i), $l.Substring($i + 1), "Process") }
    }
    Say "1/8 Loaded QNX SDP environment from $envBat"
} else {
    Warn "1/8 $envBat not found. Pass -SdpDir <folder>. Continuing (deploy works if bin\ is already built)."
}
if (-not (Get-Command ssh -ErrorAction SilentlyContinue)) {
    Warn "ssh.exe not found. Install Windows 'OpenSSH Client' (Settings > System > Optional features) and rerun."
    exit 1
}

# ---------------------------------------------------------------- 2. Starlink Wi-Fi / dish
Say "2/8 Checking the Starlink dish at ${DishIp}:${DishPort} ..."
$dishOk = Test-Tcp $DishIp $DishPort 3000
if (-not $dishOk) {
    Warn "The laptop cannot reach the dish."
    Info "Join the Starlink Wi-Fi on this laptop (the dish only answers once the laptop is on it),"
    Info "and check the Starlink app says Online. Waiting up to 90 s; the launcher continues either way."
    for ($t = 0; $t -lt 30 -and -not $dishOk; $t++) {
        Start-Sleep -Seconds 3
        $dishOk = Test-Tcp $DishIp $DishPort 2000
    }
}
if ($dishOk) { Say "    Dish answers on ${DishIp}:${DishPort}." }
else { Warn "    Still no dish. The QNX poller keeps retrying; join the Starlink Wi-Fi and it will go LIVE." }

# ---------------------------------------------------------------- 3. firewall + Private network
$missing = @(Get-MissingRules)
$public = @(Get-WifiProfiles | Where-Object { $_.NetworkCategory -eq "Public" })
if ($missing.Count -gt 0 -or $public.Count -gt 0) {
    Say "3/8 Allowing UDP 9201, TCP 9202, UDP 9203 and marking the Wi-Fi Private (one Windows admin prompt) ..."
    try {
        Start-Process -FilePath "powershell.exe" -Verb RunAs -Wait -ArgumentList @(
            "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "`"$PSCommandPath`"", "-FirewallOnly") | Out-Null
    } catch {
        Warn "The admin prompt was declined. The phone may not reach the laptop until the rules exist."
    }
    if (@(Get-MissingRules).Count -gt 0) { Warn "    Some firewall rules are still missing (see docs/CODELAB.md, Firewall)." }
} else {
    Say "3/8 Firewall rules present and the Wi-Fi is a Private network."
}

# ---------------------------------------------------------------- 4. QNX VM
$vbox = $null
foreach ($cand in @($env:VBOX_MSI_INSTALL_PATH, $env:VBOX_INSTALL_PATH, "C:\Program Files\Oracle\VirtualBox")) {
    if ($cand) {
        $exe = Join-Path $cand "VBoxManage.exe"
        if (Test-Path $exe) { $vbox = $exe; break }
    }
}
if (-not $vbox) {
    $c = Get-Command VBoxManage.exe -ErrorAction SilentlyContinue
    if ($c) { $vbox = $c.Source }
}

function Get-Vms([string]$which) {
    $list = @()
    foreach ($line in (& $vbox list $which 2>$null)) {
        if ($line -match '^"(.+)" \{([0-9a-fA-F-]+)\}$') { $list += @{ Name = $Matches[1]; Uuid = $Matches[2] } }
    }
    return $list
}

$vm = $null
if ($vbox) {
    $all = @(Get-Vms "vms")
    if ($VmName) { $vm = $all | Where-Object { $_.Name -eq $VmName } | Select-Object -First 1 }
    if (-not $vm) {
        # The VM whose files live in the mkqnximage folder is the one we want.
        foreach ($v in $all) {
            $cfg = (& $vbox showvminfo $v.Uuid --machinereadable 2>$null | Select-String '^CfgFile=') -replace '^CfgFile="?(.*?)"?$', '$1'
            if ($cfg -and $cfg.ToString().ToLower().StartsWith($VmDir.ToLower())) { $vm = $v; break }
        }
    }
    if (-not $vm) { $vm = $all | Where-Object { $_.Name -eq (Split-Path $VmDir -Leaf) } | Select-Object -First 1 }
    if (-not $vm) {
        $qnx = @($all | Where-Object { $_.Name -match "qnx" })
        if ($qnx.Count -eq 1) { $vm = $qnx[0] }
    }
}

$sshUp = Test-Tcp $QnxIp 22 1500
$freshBoot = $false
if ($sshUp) {
    Say "4/8 QNX VM already answering on ${QnxIp}."
} elseif ($vm) {
    $running = @(Get-Vms "runningvms" | Where-Object { $_.Uuid -eq $vm.Uuid })
    if ($running.Count -gt 0) {
        Say "4/8 VM '$($vm.Name)' is running; waiting for it to answer."
    } else {
        $type = "headless"
        if ($VmWindow) { $type = "gui" }
        Say "4/8 Starting VM '$($vm.Name)' ($type) ..."
        & $vbox startvm $vm.Uuid --type $type
        if ($LASTEXITCODE -ne 0) {
            Warn "VBoxManage could not start it; falling back to mkqnximage --run in a new window."
            Start-Process cmd.exe -WorkingDirectory $VmDir -ArgumentList "/k title StarPulse QNX VM & call `"$envBat`" & cd /d `"$VmDir`" & mkqnximage --run"
        }
        $freshBoot = $true
    }
} else {
    Say "4/8 No VirtualBox VM is registered by name or under $VmDir; starting it with mkqnximage --run in a new window (this is normal) ..."
    Start-Process cmd.exe -WorkingDirectory $VmDir -ArgumentList "/k title StarPulse QNX VM & call `"$envBat`" & cd /d `"$VmDir`" & mkqnximage --run"
    $freshBoot = $true
}

# ---------------------------------------------------------------- 5. ssh + build + deploy
if (-not $sshUp) {
    Info "Waiting for ssh on ${QnxIp}:22 (up to 4 min) ..."
    $deadline = (Get-Date).AddMinutes(4)
    while (-not (Test-Tcp $QnxIp 22 1500) -and (Get-Date) -lt $deadline) { Start-Sleep -Seconds 2 }
    if (-not (Test-Tcp $QnxIp 22 1500)) {
        Warn "The VM never answered on ${QnxIp}:22. Check the VirtualBox window / host-only adapter, then rerun."
        exit 2
    }
    Start-Sleep -Seconds 3
}
$probe = Invoke-Qnx "echo STARPULSE_OK"
if ($probe.Out -notmatch "STARPULSE_OK") {
    Warn "ssh root@$QnxIp did not log in without a password:"
    if ($probe.TimedOut) { Info "ssh did not finish within $SshTimeoutSec s and was stopped." }
    Info ($probe.Out.Trim())
    Info "Run once in cmd:  ssh -c aes128-ctr -o MACs=hmac-sha2-256 root@$QnxIp   (accept the key), then rerun."
    exit 3
}
Say "5/8 ssh root@$QnxIp works."

Push-Location $RepoDir
try {
    if (Get-Command make -ErrorAction SilentlyContinue) {
        Info "make (rebuilds only what changed) ..."
        & make all
        if ($LASTEXITCODE -ne 0) { Warn "make failed; deploying the binaries already in bin\ if present." }
    } else {
        Warn "make not on PATH (SDP env not loaded?); using the binaries already in bin\."
    }
    $stamp = Join-Path $RepoDir "bin\.starpulse_deployed"
    $have = (Invoke-Qnx "ls /tmp/starpulse/starlink_rm /tmp/starpulse/vehicle_rm /tmp/starpulse/outage_monitor >/dev/null 2>&1 && echo HAVE_BINS").Out -match "HAVE_BINS"
    $newer = -not (Test-Path $stamp)
    if (-not $newer) {
        $st = (Get-Item $stamp).LastWriteTime
        foreach ($b in $Bins) {
            $f = Join-Path $RepoDir "bin\$b"
            if ((Test-Path $f) -and ((Get-Item $f).LastWriteTime -gt $st)) { $newer = $true }
        }
    }
    $needDeploy = [bool]($ForceDeploy -or $freshBoot -or -not $have -or $newer)
    $local = @()
    foreach ($b in ($Bins + @("jitter_bench", "rt_path_bench"))) {
        $f = Join-Path $RepoDir "bin\$b"
        if (Test-Path $f) { $local += $f }
    }
    if ($needDeploy -and $local.Count -lt $Bins.Count) {
        Warn "bin\ is missing binaries (need starlink_rm, vehicle_rm, outage_monitor). Run make with the SDP env."
        exit 4
    }

    # VM disk housekeeping. Drive logs are only rotated when the QNX services will be (re)started:
    # by a deploy (which slays them) or by step 6 opening the tunnel window. If the tunnel window is
    # already running and no deploy is needed, the services and their open logs are left alone.
    $tunnelLoop = @(Get-TunnelLoop)
    if ($needDeploy -or $tunnelLoop.Count -eq 0) {
        # Look before stopping anything: the services are only stopped for the backup if a log has data.
        # (A deploy stops them again below; step 6's tunnel window stops and restarts them when it opens.)
        $driveLogs = Get-QnxDriveLogsWithData
        if ($driveLogs.Ok) {
            if (@($driveLogs.Logs).Count -gt 0) {
                $slay = Invoke-Qnx $QnxSlay
                if ($slay.TimedOut) { Warn "Stopping the QNX services before the log backup timed out; continuing." }
                Save-QnxDriveLogs
            } else {
                Info "No new drive logs on the VM; skipping backup."
            }
        }
    } else {
        Info "Tunnel window is running and no deploy is needed; leaving the drive logs on the VM."
    }
    Clear-QnxCrashDumps
    Clear-QnxStaleTmp
    Show-QnxDataFree

    if ($needDeploy) {
        Say "    Deploying to /tmp/starpulse on QNX ..."
        Invoke-Qnx "slay starlink_rm >/dev/null 2>&1; slay vehicle_rm >/dev/null 2>&1; slay outage_monitor >/dev/null 2>&1; mkdir -p /tmp/starpulse" | Out-Null
        $dep = Invoke-QnxScp @local "root@${QnxIp}:/tmp/starpulse/"
        if ($dep.Out.Trim()) { Write-Host $dep.Out.TrimEnd() }
        if ($dep.Code -ne 0) {
            if ($dep.TimedOut) { Warn "scp timed out after $ScpTimeoutSec s and was stopped." }
            else { Warn "scp failed; see the message above." }
            Show-QnxDataFree "After failed deploy: "
            Warn "If /data is nearly full, the VM disk is probably full (crash dumps or drive logs)."
            exit 5
        }
        $chmod = Invoke-Qnx "chmod +x /tmp/starpulse/*"
        if ($chmod.TimedOut) { Warn "Setting execute permission on the QNX binaries timed out; check the tunnel window." }
        Set-Content -Path $stamp -Value (Get-Date -Format o)
        Say "    Deployed."
    } else {
        Say "    Binaries on QNX are current; no deploy needed."
    }
} finally {
    Pop-Location
}

# ---------------------------------------------------------------- 6. tunnel + QNX services
$tunnelRunning = @(Get-CimInstance Win32_Process -Filter "Name='ssh.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like "*9200:${DishIp}:9200*" })
if ($tunnelRunning.Count -gt 0) {
    Say "6/8 Tunnel window already running; leaving it."
} else {
    Say "6/8 Opening the tunnel window (dish -> QNX, starts starlink_rm, vehicle_rm, outage_monitor) ..."
    Start-Process powershell.exe -ArgumentList "-NoProfile -ExecutionPolicy Bypass -File `"$PSScriptRoot\StarPulseTunnel.ps1`" -QnxIp $QnxIp"
}

# ---------------------------------------------------------------- 7. laptop relay
if (Test-Tcp "127.0.0.1" 9202 800) {
    Say "7/8 Relay already listening on :9202; leaving it."
} else {
    $py = $null
    if (Get-Command py -ErrorAction SilentlyContinue) { $py = "py -3" }
    elseif (Get-Command python -ErrorAction SilentlyContinue) { $py = "python" }
    if (-not $py) {
        Warn "Python 3 not found. Install it from python.org (tick 'Add to PATH') and rerun."
        exit 6
    }
    Say "7/8 Opening the relay window (UDP 9201, TCP 9202, discovery UDP 9203) ..."
    Start-Process cmd.exe -WorkingDirectory $RepoDir -ArgumentList "/k title StarPulse relay & cd /d `"$RepoDir`" & $py scripts\laptop_relay.py --qnx-ip $QnxIp"
}

# ---------------------------------------------------------------- 8. wait for the dish, open the HUD
Say "8/8 Waiting for /dev/starlink to go LIVE (up to 60 s) ..."
$live = $false
$deadline = (Get-Date).AddSeconds(60)
while ((Get-Date) -lt $deadline) {
    try {
        $r = Invoke-RestMethod -Uri "http://127.0.0.1:9202/starlink" -TimeoutSec 3
        if ($r.connected -eq $true) { $live = $true; break }
    } catch { }
    Start-Sleep -Seconds 2
}
if ($live) { Say "    Dish is LIVE through QNX." }
else {
    Warn "Dish not live yet. Look at the tunnel window for 'starlink_rm: LIVE dish'."
    Info "A first 'read timeout' is normal; it usually goes LIVE a few seconds after the laptop joins Starlink Wi-Fi."
}
Start-Process "http://127.0.0.1:9202/"

$wifiIp = Get-WifiIp
Write-Host ""
Say "Ready."
if ($wifiIp) { Info "Laptop Starlink Wi-Fi IP: $wifiIp" }
else { Warn "Could not find the laptop's Starlink Wi-Fi IP (is it on the Starlink Wi-Fi?)." }
Info "Phone: join the same Starlink Wi-Fi, open StarPulse, leave the host blank (it finds the laptop),"
Info "or type $wifiIp, then tap Start Live Streaming. Generate Report works even after you go offline."
Info "When you are done: StopStarPulse.bat  (closes the relay, the tunnel, the QNX services and the VM)."
Info "To leave the VM running: StopStarPulse.bat -KeepVm"
exit 0
