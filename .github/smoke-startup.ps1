# Diagnostic only: starts the built FocusFlow.exe on a throwaway CI machine.
$ErrorActionPreference = 'Stop'
$env:JAVA_TOOL_OPTIONS = '-Dfocusflow.telemetry=off'
$exe = (Resolve-Path 'build\compose\binaries\main\app\FocusFlow\FocusFlow.exe').Path
$data = Join-Path $env:USERPROFILE '.focusflow'
$lock = Join-Path $data 'instance.lock'
$port = Join-Path $data 'instance.port'
$script:failed = 0

function Check($name, $ok, $detail = '') {
    Write-Host "SMOKE| $(if ($ok) { 'PASS' } else { 'FAIL' }) $name $detail"
    if (-not $ok) { $script:failed++ }
}
function Ids { @(Get-Process -Name FocusFlow -ErrorAction SilentlyContinue | ForEach-Object Id | Sort-Object) }
function WaitFor($seconds, $condition) {
    for ($i = 0; $i -lt $seconds; $i++) { if (& $condition) { return $true }; Start-Sleep 1 }
    return $false
}
function StopApp {
    Get-ScheduledTask -ErrorAction SilentlyContinue | Where-Object TaskName -like '*FocusFlow*' |
        Disable-ScheduledTask -ErrorAction SilentlyContinue | Out-Null
    Get-Process -Name FocusFlow -ErrorAction SilentlyContinue | Stop-Process -Force
    [void](WaitFor 30 { (Ids).Count -eq 0 })
}

Start-Process $exe
Check 'first launch takes the lock and creates the database' (WaitFor 90 { (Test-Path $port) -and (Test-Path (Join-Path $data 'focusflow.db')) })
Start-Sleep 20
$before = Ids
Check 'app is still running after 20 s' ($before.Count -ge 1) "processes=$($before.Count)"

$deleted = $true
try { Remove-Item $lock -Force } catch { $deleted = $false }
Check 'the lock file cannot be deleted while the app runs' ((-not $deleted) -and (Test-Path $lock))

$second = Start-Process $exe -PassThru
Check 'second launch exits by itself' ($second.WaitForExit(60000))
Start-Sleep 5
$after = Ids
Check 'still only the first copy' (($after -join ',') -eq ($before -join ',')) "before=$($before -join ',') after=$($after -join ',')"

StopApp
Set-ItemProperty $lock -Name IsReadOnly -Value $true
Remove-Item $port -Force -ErrorAction SilentlyContinue
Start-Process $exe
Check 'starts with a read-only lock file' (WaitFor 90 { Test-Path $port })
Check 'the read-only mark was removed' (-not (Get-Item $lock -Force).IsReadOnly)
StopApp

foreach ($name in 'crash.log', 'enforcement.log') {
    $file = Join-Path $data $name
    if (Test-Path $file) {
        Write-Host "SMOKE| ---- last lines of $name"
        Get-Content $file -Tail 25 | ForEach-Object { "SMOKE| $_" }
    }
}
$own = Get-ChildItem (Join-Path $env:LOCALAPPDATA 'FocusFlow\native') -Recurse -Directory -Filter tmp -ErrorAction SilentlyContinue
Check 'database engine used its own temp folder' ($null -ne $own)
if ($script:failed -gt 0) { Write-Host "::error::$($script:failed) smoke check(s) failed"; exit 1 }
