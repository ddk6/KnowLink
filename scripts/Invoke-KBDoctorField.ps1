# Dry run by default. Run exactly one paid arm per explicit invocation.
[CmdletBinding()]
param(
    [ValidateSet('pilot','holdout','test')][string]$Suite = 'pilot',
    [ValidateSet('AMPLE','CALLS','TRIAGE','ONE_PASS','ALL')][string]$Profile = 'AMPLE',
    [ValidateSet('Flash','FlashLow','Pro','ProLow')][string]$Arm = 'Flash',
    [switch]$Blind,
    [long]$MaxRequests,
    [long]$MaxTokens,
    [long]$MaxMicros,
    [decimal]$MaxCny,
    [switch]$AllowPaid
)
$ErrorActionPreference = 'Stop'
$Suite = $Suite.ToLowerInvariant()
$Profile = $Profile.ToUpperInvariant()
$cases = @{pilot=3; holdout=78; test=48}[$Suite]
# Two mandatory reads precede planning. ALL sums the four independent profiles.
$perCase = @{AMPLE=7; CALLS=3; TRIAGE=5; ONE_PASS=6; ALL=21}[$Profile]
$pro = $Arm -like 'Pro*'
$thinking = $Arm -like '*Low'
$model = if ($pro) { 'deepseek-v4-pro' } else { 'deepseek-flash' }
$policy = if ($Blind) { 'MODEL_BLIND' } else { 'MODEL' }
$inputLimit = 4096
$outputLimit = if ($thinking) { 2048 } else { 512 }
$tokensPerCall = $inputLimit + $outputLimit
# Peak uncached micro-CNY per token, as in DoctorV2Paid.
$microsPerCall = if ($pro) { $inputLimit*9 + $outputLimit*27 } else { $inputLimit*2 + $outputLimit*8 }
$worst = $cases * $perCase
if ($PSBoundParameters.ContainsKey('MaxCny')) {
    if ($PSBoundParameters.ContainsKey('MaxMicros')) { throw 'Choose MaxCny or MaxMicros, not both.' }
    $MaxMicros = [long][decimal]::Floor($MaxCny * 1000000)
} elseif (-not $PSBoundParameters.ContainsKey('MaxMicros')) {
    $MaxMicros = $worst * $microsPerCall
}
if (-not $PSBoundParameters.ContainsKey('MaxRequests')) { $MaxRequests = $worst }
if (-not $PSBoundParameters.ContainsKey('MaxTokens')) { $MaxTokens = $worst * $tokensPerCall }
if ($MaxRequests -lt 1 -or $MaxRequests -gt $worst -or
    $MaxTokens -lt 1 -or $MaxTokens -gt ($worst * $tokensPerCall) -or
    $MaxMicros -lt 1 -or $MaxMicros -gt ($worst * $microsPerCall)) {
    throw 'Limits must be positive and cannot exceed the selected run budget.'
}
$MaxTokens = [Math]::Min($MaxTokens, $MaxRequests * $tokensPerCall)
$MaxMicros = [Math]::Min($MaxMicros, $MaxRequests * $microsPerCall)
$canStart = $MaxTokens -ge $tokensPerCall -and $MaxMicros -ge $microsPerCall
[pscustomobject]@{
    Suite=$Suite; Cases=$cases; Profile=$Profile; Arm=$Arm; Blind=$Blind.IsPresent
    Policy=$policy; Model=$model; Thinking=$thinking; CallsPerCase=$perCase
    InputReserve=$inputLimit; OutputReserve=$outputLimit; MicrosPerCall=$microsPerCall
    MaxRequests=$MaxRequests; MaxTokens=$MaxTokens; MaxMicros=$MaxMicros
    EstimatedPeakCny=$MaxMicros/[decimal]1000000; CanStart=$canStart; Paid=$AllowPaid.IsPresent
}
if (-not $AllowPaid) { return }
if (-not $canStart) { throw 'Budget does not cover the first request. No credential requested.' }

$options = @('-Dtest=DoctorFieldIT','-Dkbdoctor.v2Paid=true',"-Dkbdoctor.field=$Suite",
    "-Dkbdoctor.profile=$Profile","-Dkbdoctor.arm=$policy","-Dkbdoctor.model=$model",
    "-Dkbdoctor.thinking=$($thinking.ToString().ToLowerInvariant())",
    "-Dkbdoctor.maxRequests=$MaxRequests","-Dkbdoctor.maxTokens=$MaxTokens","-Dkbdoctor.maxMicros=$MaxMicros")
$oldKey = $env:KBDOCTOR_EVAL_KEY
$oldLive = $env:KBDOCTOR_LIVE_EVAL
$oldPaid = $env:KBDOCTOR_V2_ALLOW_PAID
$secure = $null
Push-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
try {
    $secure = Read-Host 'DeepSeek API Key' -AsSecureString
    if (-not $secure -or $secure.Length -eq 0) { throw 'Missing credential.' }
    $env:KBDOCTOR_EVAL_KEY = [System.Net.NetworkCredential]::new('', $secure).Password
    $env:KBDOCTOR_LIVE_EVAL = '1'
    $env:KBDOCTOR_V2_ALLOW_PAID = '1'
    & mvn -o -B @options test
    if ($LASTEXITCODE -ne 0) { throw 'Stopped. Preserve partial output and check usage before retrying.' }
} finally {
    $env:KBDOCTOR_EVAL_KEY = $oldKey
    $env:KBDOCTOR_LIVE_EVAL = $oldLive
    $env:KBDOCTOR_V2_ALLOW_PAID = $oldPaid
    if ($secure) { $secure.Dispose() }
    Pop-Location
}
