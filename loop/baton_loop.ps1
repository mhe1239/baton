# Runs the tasks below one at a time, one headless claude process at a time.
# Each task needs <name>_prompt.md in .superpowers\loop (git-ignored; start from prompt_template.md). Results and logs go there too.
# Usage: powershell -ExecutionPolicy Bypass -File loop\baton_loop.ps1 [-DryRun]
param([switch]$DryRun)

$repo = Split-Path $PSScriptRoot
$dir = "$repo\.superpowers\loop"
$tasks = @(
    @{ Name = 'example'; Cwd = $repo }  # optional: Needs = '<task that must be DONE first>'
)
$maxRuns = 3   # per task; a context handoff uses one run
$maxWaits = 24 # 30 min each: rides out a 5-hour usage limit twice
$waits = 0
$runs = @{}

function Get-Status($n) {
    $f = "$dir\${n}_result.md"
    if (Test-Path $f) { $m = Select-String -Path $f -Pattern '^STATUS: (DONE|BLOCKED)' | Select-Object -Last 1; if ($m) { $m.Matches[0].Groups[1].Value } }
}
# Why a task cannot start yet; nothing when it can.
function Get-Blocker($n) {
    if (-not (Test-Path "$dir\${n}_prompt.md")) { return "needs ${n}_prompt.md" }
    $need = ($tasks | Where-Object { $_.Name -eq $n }).Needs
    if ($need -and (Get-Status $need) -ne 'DONE') { return "needs $need DONE" }
}

if (-not $DryRun) {
    $null = New-Item -ItemType Directory -Force $dir
    # Written here because the hook needs an absolute path, which differs per PC.
    $cmd = 'python "' + "$PSScriptRoot\ctx_hook.py".Replace('\', '/') + '"'
    $settings = @{ hooks = @{ PostToolUse = @(@{ matcher = '*'; hooks = @(@{ type = 'command'; command = $cmd; timeout = 20 }) }) } }
    [IO.File]::WriteAllText("$dir\hook_settings.json", ($settings | ConvertTo-Json -Depth 6))
    # Keep the PC awake while this process lives. The screen may still turn off.
    $k = Add-Type -Name Power -Namespace Win -PassThru -MemberDefinition '[DllImport("kernel32.dll")] public static extern uint SetThreadExecutionState(uint f);'
    $null = $k::SetThreadExecutionState([uint32]'0x80000001')
    [Console]::OutputEncoding = [Text.Encoding]::UTF8  # claude writes UTF-8; Korean garbles otherwise
}

# Tells the user on Telegram why the loop stopped, so a night run needs no checking by hand.
# Reads BOT_TOKEN and ALLOWED_USER_ID from the Telegram bot's .env.bot ($env:BATON_TG_ENV overrides); skipped if the file is missing.
function Send-Telegram($text) {
    $f = if ($env:BATON_TG_ENV) { $env:BATON_TG_ENV } else { "$(Split-Path $repo)\knu-academic-chatbot\.env.bot" }
    if (-not (Test-Path $f)) { Write-Host "no $f, Telegram skipped"; return }
    $kv = @{}
    Get-Content $f | ForEach-Object { if ($_ -match '^\s*(\w+)\s*=\s*[''"]?(.*?)[''"]?\s*$') { $kv[$Matches[1]] = $Matches[2] } }
    try { $null = Invoke-RestMethod -Method Post "https://api.telegram.org/bot$($kv.BOT_TOKEN)/sendMessage" -Body @{ chat_id = $kv.ALLOWED_USER_ID; text = $text } }
    catch { Write-Host "Telegram failed: $($_.Exception.Message)" }  # the message has no URL, so the token is not printed
}

$last = ''
$reason = 'interrupted'  # kept when Ctrl+C or an error ends the loop
$code = 0
try {
    while ($true) {
        $open = @($tasks | Where-Object { -not (Get-Status $_.Name) -and [int]$runs[$_.Name] -lt $maxRuns })
        if (-not $open) { $reason = 'all tasks ended'; break }
        $next = $null; $why = @()
        foreach ($t in $open) {
            $b = Get-Blocker $t.Name
            if ($b) { $why += "$($t.Name): $b" } elseif (-not $next) { $next = $t }
        }
        $line = $why -join ' | '
        if ($line -ne $last) { Write-Host "$(Get-Date -Format HH:mm) waiting  $line"; $last = $line }
        if ($DryRun) { if ($next) { Write-Host "would run $($next.Name)" }; break }
        if (-not $next) { $reason = "no task can start ($line)"; Write-Host 'no task can start, stopping'; break }  # tasks run one at a time, so an unmet need stays unmet

        $n = $next.Name
        $runs[$n] = [int]$runs[$n] + 1
        Write-Host "=== $n (run $($runs[$n])) $(Get-Date -Format HH:mm)"
        Set-Location $next.Cwd
        claude -p "Read $dir\${n}_prompt.md and follow it." --model opus --permission-mode auto --permission-prompts none --settings "$dir\hook_settings.json" | Tee-Object -FilePath "$dir\run.log" -Append
        # Usage limit or CLI error: wait and retry the same run; the handoff file carries the progress.
        if ($LASTEXITCODE -ne 0 -and -not (Get-Status $n)) {
            if (++$waits -gt $maxWaits) { $reason = "claude still failing after $maxWaits waits"; Write-Host $reason; $code = 1; break }
            Write-Host "claude failed, retrying in 30 min ($waits/$maxWaits)"
            $runs[$n]--
            Start-Sleep -Seconds 1800
        } else { $waits = 0 }
    }
} finally {
    if (-not $DryRun) {
        $sum = foreach ($t in $tasks) { $s = Get-Status $t.Name; if (-not $s) { $s = 'UNFINISHED' }; "$s $($t.Name)" }
        $sum | Write-Host
        Send-Telegram ("baton loop stopped on $env:COMPUTERNAME $(Get-Date -Format 'MM-dd HH:mm'): $reason`n" + ($sum -join "`n"))
    }
}
exit $code
