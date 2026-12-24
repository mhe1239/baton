# Run worker.py on this PC's Tailscale IP, port 8090, and start it again if it exits.
#   start.ps1            run in this window (what the scheduled task calls)
#   start.ps1 -Install   register the "baton-worker" logon task
# Restart: Stop-ScheduledTask baton-worker; Start-ScheduledTask baton-worker
param([switch]$Install)

$TaskName = 'baton-worker'
$Port = 8090
$Python = Join-Path $PSScriptRoot '.venv\Scripts\python.exe'
$LogDir = Join-Path $PSScriptRoot 'logs'

if ($Install) {
    $user = "$env:USERDOMAIN\$env:USERNAME"
    $action = New-ScheduledTaskAction -Execute 'powershell.exe' -WorkingDirectory $PSScriptRoot `
        -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$PSCommandPath`""
    $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries `
        -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew
    Register-ScheduledTask -TaskName $TaskName -Action $action -Settings $settings -Force -ErrorAction Stop `
        -Trigger (New-ScheduledTaskTrigger -AtLogOn -User $user) `
        -Principal (New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Limited) | Out-Null
    Write-Output "Registered logon task '$TaskName'"
    exit 0
}

New-Item -ItemType Directory -Force $LogDir | Out-Null
Set-Location $PSScriptRoot

function Write-Log($Message) {
    $line = "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $Message"
    Write-Output $line
    Add-Content -Path (Join-Path $LogDir 'start.log') -Value $line -Encoding UTF8
}

# Stopping the task leaves its worker running on the port. The path keeps other checkouts' workers alive.
Get-CimInstance Win32_Process -Filter "Name='python.exe'" |
    Where-Object { "$($_.CommandLine)".Contains("$Python") -and $_.CommandLine -match 'uvicorn worker:app' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -Confirm:$false -ErrorAction SilentlyContinue }

while ($true) {
    # At logon Tailscale may still be connecting; uvicorn cannot bind before its IP exists.
    $ip = Get-NetIPAddress -AddressFamily IPv4 -InterfaceAlias 'Tailscale*' -AddressState Preferred -ErrorAction SilentlyContinue |
        Where-Object { $_.IPAddress -like '100.*' } | Select-Object -First 1 -ExpandProperty IPAddress
    if (-not $ip) { Start-Sleep 5; continue }

    # Keep the previous run's log: it holds the reason for a crash.
    if (Test-Path logs\worker.log) { Move-Item -Force logs\worker.log logs\worker.prev.log }
    Write-Log "starting on ${ip}:$Port"
    cmd /c "`"$Python`" -m uvicorn worker:app --host $ip --port $Port > logs\worker.log 2>&1"
    Write-Log "worker exited with code $LASTEXITCODE, restarting in 10 s"
    Start-Sleep 10
}
