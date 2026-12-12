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
    [string]$SdpDir = (Join-Path $env:USERPROFILE "qnx800"),
    [string]$VmDir = (Join-Path $env:USERPROFILE "qnx-vm"),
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

# ---- Drive Reports file: skip the backup when the newest laptop copy already has the same content.
$ReportsName = "starpulse_drive_reports.jsonl"
$ReportsPath = "/tmp/$ReportsName"
# Prints "SPHASH <md5|cksum> <bytes> <hash>". md5sum and cksum are both toybox commands on QNX 8.0;
# whichever is present is used. Prints nothing if neither works (the caller then backs the file up).
$QnxReportsHash = 'f=' + $ReportsPath + '; if [ -f "$f" ]; then s=$(wc -c < "$f" | tr -d '' ''); ' +
    'if h=$(md5sum "$f" 2>/dev/null); then set -- $h; echo "SPHASH md5 $s $1"; ' +
    'elif h=$(cksum "$f" 2>/dev/null); then set -- $h; echo "SPHASH cksum $s $1"; fi; fi'
$script:ReportsSkipNoted = $false

$PosixCksumSource = @"
public static class StarPulseCksum {
    static uint[] table;
    static uint[] Table() {
        if (table != null) return table;
        uint[] t = new uint[256];
        for (uint i = 0; i < 256; i++) {
            uint c = i << 24;
            for (int k = 0; k < 8; k++) c = ((c & 0x80000000u) != 0) ? ((c << 1) ^ 0x04C11DB7u) : (c << 1);
            t[i] = c;
        }
        table = t;
        return t;
    }
    // POSIX cksum (CRC-32, polynomial 0x04C11DB7, length appended, inverted), as printed by cksum.
    public static uint File(string path) {
        uint[] t = Table();
        uint crc = 0;
        ulong len = 0;
        byte[] buf = new byte[65536];
        using (System.IO.FileStream fs = System.IO.File.OpenRead(path)) {
            int n;
            while ((n = fs.Read(buf, 0, buf.Length)) > 0) {
                len += (ulong)n;
                for (int j = 0; j < n; j++) crc = (crc << 8) ^ t[((crc >> 24) ^ buf[j]) & 0xFF];
            }
        }
        while (len != 0) { crc = (crc << 8) ^ t[((crc >> 24) ^ (uint)(len & 0xFF)) & 0xFF]; len >>= 8; }
        return ~crc;
    }
}
"@

function Get-LocalFileHash([string]$Path, [string]$Algo) {
    try {
        if ($Algo -eq "md5") { return (Get-FileHash -Path $Path -Algorithm MD5).Hash.ToLowerInvariant() }
        if ($Algo -eq "cksum") {
            if (-not ("StarPulseCksum" -as [type])) { Add-Type -TypeDefinition $PosixCksumSource -Language CSharp }
            return [string][StarPulseCksum]::File($Path)
        }
    } catch { }
    return $null
}

function Get-NewestLocalReportsCopy {
    $root = Join-Path $env:USERPROFILE "starpulse-logs"
    if (-not (Test-Path $root)) { return $null }
    # Backup folders are named yyyyMMdd_HHmmss, so the highest name is the newest.
    foreach ($d in @(Get-ChildItem -Path $root -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending)) {
        $f = Join-Path $d.FullName $ReportsName
        if (Test-Path $f) { return (Get-Item $f) }
    }
    return $null
}

function Test-ReportsAlreadyBackedUp([int64]$RemoteSize) {
    # True only when the newest laptop copy has the same size and the same hash as the VM's file.
    # Any failure or timeout returns false, so the file is backed up (safe default).
    $copy = Get-NewestLocalReportsCopy
    if (-not $copy -or $copy.Length -ne $RemoteSize) { return $false }
    $r = Invoke-Qnx $QnxReportsHash
    if ($r.TimedOut -or $r.Code -ne 0) { return $false }
    foreach ($line in ($r.Out -split "`r?`n")) {
        if ($line -match '^\s*SPHASH\s+(md5|cksum)\s+(\d+)\s+([0-9A-Fa-f]+)\s*$') {
            $algo = $Matches[1]; $size = [int64]$Matches[2]; $hash = $Matches[3].ToLowerInvariant()
            if ($size -ne $RemoteSize -or $size -ne $copy.Length) { return $false }
            $localHash = Get-LocalFileHash $copy.FullName $algo
            return ($localHash -and $localHash -eq $hash)
        }
    }
    return $false
}

function Get-QnxDriveLogsWithData {
    # Lists the drive logs on the VM and returns only those with data (size > 0).
    # The Drive Reports file is left out when the newest laptop backup already has the same content.
    # Returns @{ Ok = $false } if the VM did not answer in time.
    $r = Invoke-Qnx $QnxListLogs
    if ($r.TimedOut) {
        Warn "Checking the drive logs on the VM timed out after $SshTimeoutSec s; skipping the log backup."
        return @{ Ok = $false; Logs = @() }
    }
    $logs = @()
    foreach ($l in @(Get-TaggedSizes $r.Out "SPLOG" | Where-Object { $_.Size -gt 0 })) {
        if ((Get-Leaf $l.Path) -eq $ReportsName -and (Test-ReportsAlreadyBackedUp $l.Size)) {
            if (-not $script:ReportsSkipNoted) {
                Info "$ReportsName is unchanged since the last backup; not copying it again."
                $script:ReportsSkipNoted = $true
            }
            continue
        }
        $logs += $l
    }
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

# ---------------------------------------------------------------- progress + VM start helpers (step 4)
function Format-Elapsed([double]$sec) {
    $s = [int][math]::Floor($sec)
    return ("{0}:{1:00}" -f [int][math]::Floor($s / 60), ($s % 60))
}

function Done([string]$msg) { Write-Host "[StarPulse] $msg" -ForegroundColor Green }
function NextStep([string]$msg) { Write-Host "[StarPulse] $msg" -ForegroundColor Yellow }

$VmStatusFile = Join-Path $env:TEMP "starpulse_vm_status.txt"
$script:VmWindowProc = $null
$script:VmStartMode = "none"   # mkqnximage | vboxmanage | existing

function Get-QnxVmPattern {
    $leaf = Split-Path $VmDir -Leaf
    if ($leaf) { return ("qnx|" + [regex]::Escape($leaf)) }
    return "qnx"
}

function Get-QnxVmProcesses {
    # VirtualBox (headless or GUI) or QEMU processes that belong to the QNX VM.
    $pat = Get-QnxVmPattern
    try {
        return @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
                ($_.Name -like "VBoxHeadless*" -or $_.Name -like "VirtualBoxVM*" -or $_.Name -like "qemu-system*") -and
                $_.CommandLine -and ($_.CommandLine -match $pat)
            })
    } catch { return @() }
}

function Get-RunningQnxVboxVms {
    if (-not $vbox) { return @() }
    $pat = Get-QnxVmPattern
    $list = @()
    $r = Invoke-NativeTimed $vbox @("list", "runningvms") 20
    foreach ($line in ($r.Out -split "`r?`n")) {
        if ($line -match '^"(.+)" \{([0-9a-fA-F-]+)\}\s*$') {
            if (($vm -and $Matches[2] -eq $vm.Uuid) -or $Matches[1] -match $pat) { $list += @{ Name = $Matches[1]; Uuid = $Matches[2] } }
        }
    }
    return $list
}

function Test-QnxVmRunning {
    return ((@(Get-QnxVmProcesses).Count -gt 0) -or (@(Get-RunningQnxVboxVms).Count -gt 0))
}

function Get-VmWindowExitCode {
    # mkqnximage --run's exit code, written by StarPulseVm.cmd when it returns; $null while it runs.
    if (-not (Test-Path $VmStatusFile)) { return $null }
    $t = (Get-Content $VmStatusFile -ErrorAction SilentlyContinue | Select-Object -First 1)
    if ($t -match '^\s*exit\s+(-?\d+)') { return [int]$Matches[1] }
    return $null
}

function Start-QnxVmWindow {
    Remove-Item $VmStatusFile -Force -ErrorAction SilentlyContinue
    $wrapper = Join-Path $PSScriptRoot "StarPulseVm.cmd"
    # The paths go to the wrapper through environment variables, so no cmd quoting is involved.
    $env:SP_VM_ENV = $envBat
    $env:SP_VM_DIR = $VmDir
    $env:SP_VM_STATUS = $VmStatusFile
    # /k keeps the window open so mkqnximage's messages stay readable.
    $script:VmWindowProc = Start-Process cmd.exe -WorkingDirectory $VmDir -ArgumentList "/k title StarPulse QNX VM & `"$wrapper`"" -PassThru
    $script:VmStartMode = "mkqnximage"
}

function Start-QnxVm {
    if ($vm -and $vbox) {
        $type = "headless"
        if ($VmWindow) { $type = "gui" }
        $r = Invoke-NativeTimed $vbox @("startvm", $vm.Uuid, "--type", $type) 60
        if ($r.Code -eq 0) { $script:VmStartMode = "vboxmanage"; return }
        if ($r.Out -match "already locked|is already running|already being") {
            Info "VirtualBox says the VM is already running or locked by another session; waiting for it."
            $script:VmStartMode = "existing"
            return
        }
        Warn "VBoxManage could not start it; falling back to mkqnximage --run in a new window."
    }
    Start-QnxVmWindow
}

function Stop-QnxVm {
    # Clears a VM that did not boot: the old mkqnximage window, a half-started VirtualBox session,
    # and leftover VirtualBox/QEMU processes that belong to the QNX VM.
    if ($script:VmWindowProc) {
        try {
            if (-not $script:VmWindowProc.HasExited) { & taskkill.exe /PID $script:VmWindowProc.Id /T /F 2>&1 | Out-Null }
        } catch { }
        $script:VmWindowProc = $null
    }
    foreach ($v in @(Get-RunningQnxVboxVms)) {
        Info "Powering off VirtualBox VM '$($v.Name)' ..."
        Invoke-NativeTimed $vbox @("controlvm", $v.Uuid, "poweroff") 30 | Out-Null
    }
    foreach ($p in @(Get-QnxVmProcesses)) {
        Info "Stopping leftover VM process $($p.Name) (pid $($p.ProcessId)) ..."
        try { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue } catch { }
    }
    Start-Sleep -Seconds 3
}

function Wait-QnxVmSsh {
    # Waits for ssh on the VM. If the VM clearly did not start (mkqnximage ended with an error, its window
    # was closed, no VM process after 2 min, or no ssh after 4 min), it restarts the VM once and waits again.
    $maxAttempts = 2
    for ($attempt = 1; $attempt -le $maxAttempts; $attempt++) {
        $t0 = Get-Date
        $nextStatus = 15
        $reason = $null
        Info "Waiting for the QNX VM to answer ssh on ${QnxIp}:22 (usually 1-3 min) ..."
        while ($true) {
            if (Test-Tcp $QnxIp 22 1500) { return $true }
            $el = ((Get-Date) - $t0).TotalSeconds
            $code = $null
            if ($script:VmStartMode -eq "mkqnximage") { $code = Get-VmWindowExitCode }
            if ($null -ne $code -and $code -ne 0) { $reason = "mkqnximage --run ended with code $code"; break }
            if ($script:VmWindowProc -and $script:VmWindowProc.HasExited -and $el -ge 20 -and -not (Test-QnxVmRunning)) {
                $reason = "the VM window closed and no VM is running"; break
            }
            if ($el -ge 120 -and -not (Test-QnxVmRunning)) { $reason = "no VM process after 2 min"; break }
            if ($el -ge 240) { $reason = "no ssh answer after 4 min"; break }
            if ($el -ge $nextStatus) {
                Info ("VM booting... {0} (usually 1-3 min)" -f (Format-Elapsed $el))
                $nextStatus += 15
            }
            Start-Sleep -Seconds 2
        }
        if ($attempt -lt $maxAttempts) {
            Warn "The QNX VM did not start ($reason). Restarting it once ..."
            Stop-QnxVm
            Start-QnxVm
        } else {
            Warn "The QNX VM still did not start after a restart ($reason)."
            return $false
        }
    }
    return $false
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
    $t0 = Get-Date
    $nextStatus = 15
    for ($t = 0; $t -lt 30 -and -not $dishOk; $t++) {
        Start-Sleep -Seconds 3
        $dishOk = Test-Tcp $DishIp $DishPort 2000
        $el = ((Get-Date) - $t0).TotalSeconds
        if (-not $dishOk -and $el -ge $nextStatus) {
            Info ("Waiting for the dish... {0} of 1:30 (join the Starlink Wi-Fi)" -f (Format-Elapsed $el))
            $nextStatus += 15
        }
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
} elseif (Test-QnxVmRunning) {
    # Already running (for example from an earlier double-click): starting it again would fail with a
    # VirtualBox "already locked" error, so just wait for it.
    Say "4/8 The QNX VM is already running; waiting for it to answer."
    $script:VmStartMode = "existing"
} elseif ($vm) {
    $type = "headless"
    if ($VmWindow) { $type = "gui" }
    Say "4/8 Starting VM '$($vm.Name)' ($type) ..."
    Start-QnxVm
    $freshBoot = $true
} else {
    Say "4/8 No VirtualBox VM is registered by name or under $VmDir; starting it with mkqnximage --run in a new window (this is normal) ..."
    Start-QnxVmWindow
    $freshBoot = $true
}

# ---------------------------------------------------------------- 5. ssh + build + deploy
if (-not $sshUp) {
    if (-not (Wait-QnxVmSsh)) {
        NextStep "The QNX VM did not start. Look at the 'StarPulse QNX VM' window for the error, close it, then double-click the launcher again."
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
        $dep = Invoke-QnxScp $local "root@${QnxIp}:/tmp/starpulse/"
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

# ---- Drive Reports restore: merge older Drive Reports from the laptop backups back onto the VM.
# Sources, oldest first: every %USERPROFILE%\starpulse-logs\<yyyyMMdd_HHmmss>\starpulse_drive_reports.jsonl
# (folder names sort by time), then the VM's current /tmp/starpulse_drive_reports.jsonl last.
# Dedupe is the same as outage_monitor's reports_load: key = "id"; a later line with the same id replaces
# the earlier one and moves to the end; at most 50 kept. Reports that are on the VM now are never dropped.
$ReportsTmpPath = $ReportsPath + ".restore.tmp"
$MaxDriveReports = 50

function Get-ReportIdFromLine([string]$line) {
    # Returns the report id if the line passes outage_monitor's validate_report rules, otherwise $null.
    if ([string]::IsNullOrWhiteSpace($line)) { return $null }
    if ([System.Text.Encoding]::UTF8.GetByteCount($line) -gt 65536) { return $null }
    if ($line.Contains("`r")) { return $null }
    try { $o = ConvertFrom-Json -InputObject $line -ErrorAction Stop } catch { return $null }
    if ($null -eq $o -or -not ($o -is [System.Management.Automation.PSCustomObject])) { return $null }
    $names = @($o.PSObject.Properties | ForEach-Object { $_.Name })
    $id = $o.id
    if (-not ($id -is [string]) -or $id.Length -eq 0 -or $id.Length -gt 64) { return $null }
    foreach ($ch in $id.ToCharArray()) {
        if ([int]$ch -lt 0x20 -or $ch -eq '"' -or $ch -eq '\') { return $null }
    }
    if ($names -notcontains "start_ms" -or $names -notcontains "stop_ms") { return $null }
    $numTypes = @([int], [long], [double], [decimal], [int64], [single])
    $s = $o.start_ms; $e = $o.stop_ms
    if ($null -eq $s -or $null -eq $e) { return $null }
    if ($numTypes -notcontains $s.GetType() -or $numTypes -notcontains $e.GetType()) { return $null }
    if ([double]$s -lt 1e12 -or [double]$e -lt [double]$s) { return $null }
    foreach ($k in @("distance_mi", "connected_pct", "drop_count", "ping_p50_ms", "ping_p95_ms")) {
        if ($names -contains $k -and $null -ne $o.$k -and $numTypes -notcontains $o.$k.GetType()) { return $null }
    }
    if ($names -contains "connected_pct" -and $null -ne $o.connected_pct) {
        if ([double]$o.connected_pct -lt 0 -or [double]$o.connected_pct -gt 100) { return $null }
    }
    if (-not (Test-ReportGeoList $o "route" 400)) { return $null }
    if (-not (Test-ReportStringList $o "findings" 12 400)) { return $null }
    if (-not (Test-ReportStringList $o "next_drive" 12 600)) { return $null }
    if ($names -contains "worst" -and $null -ne $o.worst) {
        if (-not ($o.worst -is [System.Management.Automation.PSCustomObject])) { return $null }
        if (-not (Test-ReportGeoList $o.worst "points" 80)) { return $null }
    }
    if ($names -contains "drops" -and $null -ne $o.drops) {
        $d = $o.drops
        if ($d -is [System.Management.Automation.PSCustomObject] -or $d -is [string] -or $d -is [ValueType]) { return $null }
        if (@($d).Count -gt 60) { return $null }
    }
    if ($names -contains "where_next" -and $null -ne $o.where_next) {
        $w = $o.where_next
        if ($w -is [System.Management.Automation.PSCustomObject] -or $w -is [string] -or $w -is [ValueType]) { return $null }
        if (@($w).Count -gt 4) { return $null }
    }
    return $id
}

function Test-ReportGeoList($obj, [string]$name, [int]$max) {
    $names = @($obj.PSObject.Properties | ForEach-Object { $_.Name })
    if ($names -notcontains $name -or $null -eq $obj.$name) { return $true }
    $v = $obj.$name
    if ($v -is [string] -or $v -is [ValueType] -or $v -is [System.Management.Automation.PSCustomObject]) { return $false }
    $items = @($v)
    if ($items.Count -gt $max) { return $false }
    $numTypes = @([int], [long], [double], [decimal], [int64], [single])
    foreach ($p in $items) {
        if (-not ($p -is [System.Array]) -or $p.Count -ne 2) { return $false }
        if ($numTypes -notcontains $p[0].GetType() -or $numTypes -notcontains $p[1].GetType()) { return $false }
        if ([double]$p[0] -lt -90 -or [double]$p[0] -gt 90 -or [double]$p[1] -lt -180 -or [double]$p[1] -gt 180) { return $false }
    }
    return $true
}

function Test-ReportStringList($obj, [string]$name, [int]$max, [int]$maxLen) {
    $names = @($obj.PSObject.Properties | ForEach-Object { $_.Name })
    if ($names -notcontains $name -or $null -eq $obj.$name) { return $true }
    $v = $obj.$name
    if ($v -is [System.Management.Automation.PSCustomObject] -or $v -is [ValueType]) { return $false }
    $items = @($v)
    if ($items.Count -gt $max) { return $false }
    foreach ($s in $items) {
        if (-not ($s -is [string])) { return $false }
        if ([System.Text.Encoding]::UTF8.GetByteCount($s) -gt $maxLen) { return $false }
    }
    return $true
}

function Get-ValidReportLines([string]$path) {
    # Valid report lines of one JSON-lines file, in file order, as @{ Id; Line } objects.
    $out = @()
    if (-not (Test-Path -LiteralPath $path)) { return $out }
    try { $bytes = [System.IO.File]::ReadAllBytes($path) } catch { return $out }
    $text = [System.Text.Encoding]::UTF8.GetString($bytes)
    foreach ($line in ($text -split "`n")) {
        $l = $line.TrimEnd("`r")
        $id = Get-ReportIdFromLine $l
        if ($null -ne $id) { $out += [pscustomobject]@{ Id = $id; Line = $l } }
    }
    return $out
}

function Merge-ReportLines([object[]]$sources) {
    # $sources: list of line lists, oldest source first. Later lines win on equal id and move to the end.
    $order = New-Object System.Collections.ArrayList
    foreach ($src in $sources) {
        foreach ($item in @($src)) {
            if ($null -eq $item) { continue }
            for ($i = $order.Count - 1; $i -ge 0; $i--) {
                if ($order[$i].Id -ceq $item.Id) { $order.RemoveAt($i) }
            }
            [void]$order.Add($item)
        }
    }
    return $order
}

function Get-LocalReportsBackups {
    $root = Join-Path $env:USERPROFILE "starpulse-logs"
    $files = @()
    if (-not (Test-Path $root)) { return $files }
    foreach ($d in @(Get-ChildItem -Path $root -Directory -ErrorAction SilentlyContinue | Sort-Object Name)) {
        $f = Join-Path $d.FullName $ReportsName
        if ((Test-Path -LiteralPath $f) -and ((Get-Item -LiteralPath $f).Length -gt 0)) { $files += $f }
    }
    return $files
}

function Restore-QnxDriveReports {
    # Puts Drive Reports that are only in the laptop backups back onto the VM (step 5).
    # Prints one line only when something was restored. Never fails the launcher.
    $backups = @(Get-LocalReportsBackups)
    if ($backups.Count -eq 0) { return @{ Restored = 0; Changed = $false } }

    $tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("starpulse-reports-" + [guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Path $tmpDir -Force | Out-Null
    try {
        # VM's current file (may not exist).
        $vmCopy = Join-Path $tmpDir "vm_$ReportsName"
        $exists = Invoke-Qnx ('if [ -f ' + $ReportsPath + ' ]; then echo SPVM yes; else echo SPVM no; fi')
        if ($exists.TimedOut -or $exists.Code -ne 0) {
            Warn "Could not check the Drive Reports file on the VM; skipping the Drive Reports restore."
            return @{ Restored = 0; Changed = $false }
        }
        $vmHas = $exists.Out -match '(?m)^\s*SPVM yes\s*$'
        if ($vmHas) {
            $dl = Invoke-QnxScp @("root@${QnxIp}:$ReportsPath") $vmCopy
            if ($dl.TimedOut -or $dl.Code -ne 0 -or -not (Test-Path -LiteralPath $vmCopy)) {
                Warn "Could not copy the Drive Reports file from the VM; skipping the Drive Reports restore."
                return @{ Restored = 0; Changed = $false }
            }
        }

        $vmOnly = New-Object System.Collections.ArrayList
        [void]$vmOnly.Add(@(Get-ValidReportLines $vmCopy))
        $vmLines = [System.Collections.ArrayList]@(Merge-ReportLines $vmOnly | Where-Object { $null -ne $_ })
        while ($vmLines.Count -gt $MaxDriveReports) { $vmLines.RemoveAt(0) }
        $vmIds = @{}
        foreach ($x in $vmLines) { $vmIds[$x.Id] = $true }

        $sources = New-Object System.Collections.ArrayList
        foreach ($b in $backups) { [void]$sources.Add(@(Get-ValidReportLines $b)) }
        [void]$sources.Add(@($vmLines))
        $merged = [System.Collections.ArrayList]@(Merge-ReportLines $sources | Where-Object { $null -ne $_ })

        # Cap at 50: drop the oldest reports that are not on the VM now.
        $i = 0
        while ($merged.Count -gt $MaxDriveReports -and $i -lt $merged.Count) {
            if ($vmIds.ContainsKey($merged[$i].Id)) { $i++ } else { $merged.RemoveAt($i) }
        }
        while ($merged.Count -gt $MaxDriveReports) { $merged.RemoveAt(0) }

        $restored = @($merged | Where-Object { -not $vmIds.ContainsKey($_.Id) }).Count
        if ($restored -eq 0) { return @{ Restored = 0; Changed = $false } }

        $text = (@($merged | ForEach-Object { $_.Line }) -join "`n") + "`n"
        $localMerged = Join-Path $tmpDir "merged_$ReportsName"
        [System.IO.File]::WriteAllText($localMerged, $text, (New-Object System.Text.UTF8Encoding($false)))

        $up = Invoke-QnxScp @($localMerged) "root@${QnxIp}:$ReportsTmpPath"
        if ($up.TimedOut -or $up.Code -ne 0) {
            Invoke-Qnx "rm -f $ReportsTmpPath" | Out-Null
            Warn "Copying the restored Drive Reports to the VM failed; the VM's Drive Reports are unchanged."
            return @{ Restored = 0; Changed = $false }
        }
        # Atomic swap, only if the VM's file is still the one we read (a report posted meanwhile is kept).
        $guard = 'a=$(wc -c < ' + $ReportsTmpPath + ' 2>/dev/null | tr -d '' ''); '
        if ($vmHas) {
            $vmSize = (Get-Item -LiteralPath $vmCopy).Length
            $guard += 'b=$(wc -c < ' + $ReportsPath + ' 2>/dev/null | tr -d '' '' || echo 0); '
            $guard += 'if [ "$b" = "' + $vmSize + '" ]; then mv -f ' + $ReportsTmpPath + ' ' + $ReportsPath + ' && echo SPMERGE ok; else rm -f ' + $ReportsTmpPath + '; echo SPMERGE changed; fi'
        } else {
            $guard += 'if [ -f ' + $ReportsPath + ' ]; then rm -f ' + $ReportsTmpPath + '; echo SPMERGE changed; else mv -f ' + $ReportsTmpPath + ' ' + $ReportsPath + ' && echo SPMERGE ok; fi'
        }
        $mv = Invoke-Qnx $guard
        if ($mv.Out -notmatch '(?m)^\s*SPMERGE ok\s*$') {
            if ($mv.Out -match 'SPMERGE changed') { Warn "A Drive Report was saved on the VM during the restore; skipping it this time (it runs again next start)." }
            else { Warn "Could not put the restored Drive Reports in place on the VM; the VM's Drive Reports are unchanged." }
            return @{ Restored = 0; Changed = $false }
        }
        # Keep a laptop copy of the merged file too, so the reports backup sees it as unchanged next time.
        try {
            $keepDir = Join-Path (Join-Path $env:USERPROFILE "starpulse-logs") (Get-Date -Format "yyyyMMdd_HHmmss")
            New-Item -ItemType Directory -Path $keepDir -Force | Out-Null
            Copy-Item -LiteralPath $localMerged -Destination (Join-Path $keepDir $ReportsName) -Force
        } catch { }
        $word = if ($restored -eq 1) { "report" } else { "reports" }
        Info "Restored $restored older drive $word to the dashboard."
        return @{ Restored = $restored; Changed = $true }
    } finally {
        Remove-Item -LiteralPath $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# outage_monitor reads the Drive Reports file only when it starts, so after a restore it is restarted
# if the tunnel window is running (the tunnel window keeps the QNX services up). If the tunnel window is
# not running, step 6 opens it and starts outage_monitor, which then loads the restored reports.
$reportsRestore = Restore-QnxDriveReports
if ($reportsRestore.Changed -and @(Get-TunnelLoop).Count -gt 0) {
    $rr = Invoke-Qnx 'slay outage_monitor >/dev/null 2>&1; sleep 1; cd /tmp/starpulse && nohup ./outage_monitor </dev/null >/dev/null 2>&1 & sleep 1; pidin ar 2>/dev/null | grep -c "[o]utage_monitor"'
    if ($rr.Out -match '(?m)^\s*[1-9][0-9]*\s*$') { Info "Restarted outage_monitor on the VM so the dashboard loads the restored Drive Reports." }
    else { Info "Could not confirm outage_monitor restarted; the tunnel window starts it again if it stopped." }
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
$t0 = Get-Date
$deadline = $t0.AddSeconds(60)
$nextStatus = 15
while ((Get-Date) -lt $deadline) {
    try {
        $r = Invoke-RestMethod -Uri "http://127.0.0.1:9202/starlink" -TimeoutSec 3
        if ($r.connected -eq $true) { $live = $true; break }
    } catch { }
    Start-Sleep -Seconds 2
    $el = ((Get-Date) - $t0).TotalSeconds
    if ($el -ge $nextStatus -and (Get-Date) -lt $deadline) {
        Info ("Waiting for the dish to go LIVE... {0} of 1:00" -f (Format-Elapsed $el))
        $nextStatus += 15
    }
}
if ($live) { Say "    Dish is LIVE through QNX." }
else {
    Warn "Dish not live yet. Look at the tunnel window for 'starlink_rm: LIVE dish'."
    Info "A first 'read timeout' is normal; it usually goes LIVE a few seconds after the laptop joins Starlink Wi-Fi."
}
Start-Process "http://127.0.0.1:9202/"

$wifiIp = Get-WifiIp
Write-Host ""
Say "Started."
if ($wifiIp) { Info "Laptop Starlink Wi-Fi IP: $wifiIp" }
else { Warn "Could not find the laptop's Starlink Wi-Fi IP (is it on the Starlink Wi-Fi?)." }
Info "Phone: join the same Starlink Wi-Fi, open StarPulse, leave the host blank (it finds the laptop),"
Info "or type $wifiIp, then tap Start Live Streaming. Generate Report works even after you go offline."
Info "When you are done: StopStarPulse.bat  (closes the relay, the tunnel, the QNX services and the VM)."
Info "To leave the VM running: StopStarPulse.bat -KeepVm"
Write-Host ""
if ($live) {
    Done "READY - start driving"
} elseif (-not (Test-Tcp $DishIp $DishPort 2000)) {
    NextStep "Dish not found: join the Starlink Wi-Fi, then double-click the launcher again."
} else {
    NextStep "Dish found but not LIVE yet: wait for 'starlink_rm: LIVE dish' in the tunnel window, then start driving."
}
exit 0
