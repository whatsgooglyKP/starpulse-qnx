<#
  StarPulse tunnel window (opened by StartStarPulse.ps1). Keep it open while driving.
  Forwards the Starlink dish (192.168.100.1:9200) into the QNX VM as 127.0.0.1:9200 and runs
  starlink_rm, vehicle_rm and outage_monitor on QNX in this ssh session. If the session drops,
  it reconnects and restarts them (outage_monitor appends to its capture, nothing is lost).
  Close this window (or run StopStarPulse.bat) to stop.
#>
param([string]$QnxIp = "192.168.56.101")

$Host.UI.RawUI.WindowTitle = "StarPulse tunnel + QNX services (keep open)"
$remote = "cd /tmp/starpulse || exit 1; slay starlink_rm >/dev/null 2>&1; slay vehicle_rm >/dev/null 2>&1; " +
    "slay outage_monitor >/dev/null 2>&1; sleep 1; ./starlink_rm --interval-ms 500 & ./vehicle_rm & ./outage_monitor & wait"
$fails = 0
while ($true) {
    Write-Host "[tunnel] connecting to root@$QnxIp (dish 192.168.100.1:9200 -> QNX 127.0.0.1:9200) ..." -ForegroundColor Cyan
    $started = Get-Date
    & ssh -c aes128-ctr -o MACs=hmac-sha2-256 -o ServerAliveInterval=15 -o ServerAliveCountMax=3 `
        -o ExitOnForwardFailure=yes -o BatchMode=yes -o StrictHostKeyChecking=accept-new `
        -t -R 9200:192.168.100.1:9200 "root@$QnxIp" $remote
    $code = $LASTEXITCODE
    if (((Get-Date) - $started).TotalSeconds -lt 30) { $fails++ } else { $fails = 0 }
    Write-Host "[tunnel] session ended (exit $code). Reconnecting in 5 s; close this window to stop." -ForegroundColor White
    if ($fails -ge 3) {
        Write-Host "[tunnel] It keeps dropping. Is the VM up (ping $QnxIp)? If ssh says 'remote port forwarding failed'," -ForegroundColor White
        Write-Host "         an old session still holds port 9200: run StopStarPulse.bat -PowerOffVm, then StartStarPulse.bat." -ForegroundColor White
    }
    Start-Sleep -Seconds 5
}
