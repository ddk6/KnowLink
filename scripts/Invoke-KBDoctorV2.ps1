# Dry-run by default. Each opt-in runs exactly one model, suite and profile combination.
[CmdletBinding()]
param(
    [ValidateSet('pilot','dev','test','regression','challenge','repairs')][string]$Suite='pilot',
    [ValidateSet('AMPLE','CALLS','COST','ALL')][string]$Profile='AMPLE',
    [ValidateSet('V1','Flash','FlashLow','Pro','ProLow')][string]$Arm='Flash',
    [switch]$AllowPaid
)
$ErrorActionPreference = 'Stop'
$Suite = $Suite.ToLowerInvariant()
$Profile = $Profile.ToUpperInvariant()
if ($Suite -eq 'repairs' -and ($Profile -ne 'AMPLE' -or $Arm -eq 'V1')) {
    throw 'V2 repair lab requires AMPLE. Run historical V1 separately.'
}
$size = @{pilot=3; dev=48; test=48; regression=72; challenge=16; repairs=6}[$Suite]
$v1 = $Arm -eq 'V1'
$pro = $Arm -like 'Pro*'
$thinking = $Arm -like '*Low'
$model = if ($pro) {'deepseek-v4-pro'} else {'deepseek-flash'}
$policy = if ($v1) {'V1'} else {'MODEL'}
$test = if ($Suite -eq 'repairs') {'DoctorLabIT'} else {'DoctorV2BenchmarkIT'}
# V1 is capped at six distinct reads. V2 permits two extra attempts and one final decision.
# COST leaves at most five points after the mandatory first two checks.
$limits = if ($v1) {@{AMPLE=5; CALLS=2; COST=3; ALL=10}} else {@{AMPLE=7; CALLS=3; COST=3; ALL=13}}
$requests = $size * $limits[$Profile]
$outputLimit = if ($v1) {320} elseif ($thinking) {2048} else {512}
$tokens = $requests * (4096 + $outputLimit)
$microPerCall = if ($pro) {4096*9 + $outputLimit*27} else {4096*2 + $outputLimit*8}
$micros = $requests * $microPerCall
[pscustomobject]@{ Suite=$Suite; Profile=$Profile; Arm=$Arm; Model=$model; Thinking=$thinking;
    MaxRequests=$requests; MaxTokens=$tokens; EstimatedPeakCny=$micros/1000000; Paid=$AllowPaid.IsPresent }
if (-not $AllowPaid) { return }

$oldKey = $env:KBDOCTOR_EVAL_KEY
$oldLive = $env:KBDOCTOR_LIVE_EVAL
$oldFlag = $env:KBDOCTOR_V2_ALLOW_PAID
$secure = $null
Push-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
try {
    if ($Suite -eq 'repairs') {
        $mode = if ($thinking) {'enabled'} else {'disabled'}
        if (Test-Path -LiteralPath "target/kbdoctor-v2-repairs-MODEL-$model-$mode.json") {
            throw 'Archive the previous lab output before a new run.'
        }
    }
    $secure = Read-Host 'DeepSeek API Key' -AsSecureString
    if (!$secure -or $secure.Length -eq 0) { throw 'Missing credential' }
    $env:KBDOCTOR_EVAL_KEY = [System.Net.NetworkCredential]::new('', $secure).Password
    $env:KBDOCTOR_LIVE_EVAL = '1'
    $env:KBDOCTOR_V2_ALLOW_PAID = '1'
    $options = @("-Dtest=$test",'-Dkbdoctor.v2Paid=true',"-Dkbdoctor.model=$model",
        "-Dkbdoctor.thinking=$($thinking.ToString().ToLowerInvariant())",
        "-Dkbdoctor.maxRequests=$requests","-Dkbdoctor.maxTokens=$tokens","-Dkbdoctor.maxMicros=$micros")
    if ($Suite -eq 'repairs') { $options += '-Dkbdoctor.labStrategy=MODEL' }
    else { $options += @("-Dkbdoctor.suite=$Suite","-Dkbdoctor.arm=$policy","-Dkbdoctor.profile=$Profile") }
    & mvn -o -B @options test
    if ($LASTEXITCODE -ne 0) { throw 'Stopped. Preserve partial output and reconcile usage before any retry.' }
} finally {
    $env:KBDOCTOR_EVAL_KEY = $oldKey
    $env:KBDOCTOR_LIVE_EVAL = $oldLive
    $env:KBDOCTOR_V2_ALLOW_PAID = $oldFlag
    if ($secure) { $secure.Dispose() }
    Pop-Location
}
