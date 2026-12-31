# Runs exactly one opt-in paid phase, never the application or the default test suite.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('smoke','formal','repairs')][string]$Phase,
    [string]$KeyFile,
    [switch]$AllowPaid
)
$ErrorActionPreference = 'Stop'
if (-not $AllowPaid) { throw 'Paid evaluation is disabled. Review docs/kbdoctor-deepseek.md before opting in.' }
if ($KeyFile -and $env:OS -ne 'Windows_NT') { throw 'The encrypted key file requires Windows and the original account.' }

$previousKey = $env:KBDOCTOR_EVAL_KEY
$previousFlag = $env:KBDOCTOR_LIVE_EVAL
$secure = $null
$phaseName = $Phase.ToLowerInvariant()
$test = if ($phaseName -eq 'repairs') { 'DoctorLabIT' } else { 'DoctorComparisonIT' }
$locationPushed = $false
try {
    $secure = if ($KeyFile) {
        Get-Content -LiteralPath $KeyFile -Encoding ascii | ConvertTo-SecureString
    } else {
        Read-Host 'DeepSeek API Key' -AsSecureString
    }
    if (-not $secure -or $secure.Length -eq 0) { throw 'Missing credential.' }
    Push-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
    $locationPushed = $true
    $env:KBDOCTOR_EVAL_KEY = [System.Net.NetworkCredential]::new('', $secure).Password
    $env:KBDOCTOR_LIVE_EVAL = '1'
    & mvn -B "-Dtest=$test" "-Dkbdoctor.paid=$phaseName" test
    if ($LASTEXITCODE -ne 0) { throw 'Evaluation failed. Preserve partial output and check usage before any retry.' }
    $report = Get-Content -LiteralPath "target/kbdoctor-$phaseName.json" -Encoding UTF8 -Raw | ConvertFrom-Json
    $report.cost
    if (-not $report.complete) { throw 'Incomplete evaluation.' }
} finally {
    $env:KBDOCTOR_EVAL_KEY = $previousKey
    $env:KBDOCTOR_LIVE_EVAL = $previousFlag
    if ($secure) { $secure.Dispose() }
    if ($locationPushed) { Pop-Location }
}
