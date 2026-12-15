param(
    [ValidateSet('pilot','full')][string]$Series = 'pilot',
    [ValidateRange(1,1000)][int]$TargetRate = 1,
    [ValidateRange(1,600)][int]$DurationSeconds = 8,
    [ValidateRange(1,108)][int]$StartAt = 1,
    [ValidateRange(1,108)][int]$StopAfter = 108,
    [ValidateRange(1,100)][int]$DispatcherLimit = 16,
    [string]$PilotDatasetId = '',
    [string]$ResultsRoot = '',
    [switch]$PlanOnly, [switch]$SkipBuild, [switch]$RecycleFullDataset
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'stand.ps1')

$settings = @()
if ($Series -eq 'pilot') {
    $settings = @(
        @(16,30,30), @(8,30,30), @(32,30,30),
        @(16,50,30), @(16,100,30), @(16,30,10), @(16,30,100)
    ) | ForEach-Object { [pscustomobject]@{ type='platform'; workers=$_[0]; queue=$_[1]; batch=$_[2] } }
} else {
    foreach ($type in @('platform','virtual')) {
        foreach ($queue in 30,50,100) {
            foreach ($batch in 10,30,100) {
                $settings += [pscustomobject]@{ type=$type; workers=$DispatcherLimit; queue=$queue; batch=$batch }
            }
        }
    }
}
$repeats = if ($Series -eq 'pilot') { 1 } else { 3 }
$random = [Random]::new(7451)
$plan = @(foreach ($repeat in 1..$repeats) {
    # Shuffle settings reproducibly and alternate the order within each SYNC/ASYNC pair.
    $order = if ($Series -eq 'pilot') { $settings } else { $settings | Sort-Object { $random.Next() } }
    $index = 0
    foreach ($s in $order) {
        $modes = if (($index + $repeat) % 2 -eq 1) { 'SYNC','ASYNC' } else { 'ASYNC','SYNC' }
        foreach ($mode in $modes) {
            [pscustomobject]@{ repeat=$repeat; mode=$mode; dispatcher=$s.type; workers=$s.workers; queue=$s.queue; batch=$s.batch }
        }
        $index++
    }
})
if ($PlanOnly) { $plan; return }
if ($Series -eq 'full' -and (-not $PSBoundParameters.ContainsKey('TargetRate') -or
    -not $PSBoundParameters.ContainsKey('DurationSeconds'))) {
    throw 'Specify the target rate and duration for the full series using the pilot measurements.'
}
if ($StartAt -gt $plan.Count -or $StartAt -gt $StopAfter) { throw 'Selected range is outside the matrix' }
if (-not $ResultsRoot) {
    $ResultsRoot = Join-Path $PSScriptRoot ('results\dispatcher-' + $Series + '-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
}
if (Test-Path -LiteralPath (Join-Path $ResultsRoot 'plan.csv')) { throw 'Choose a new matrix results directory' }
New-Item -ItemType Directory -Path $ResultsRoot -Force | Out-Null
$plan | Export-Csv -LiteralPath (Join-Path $ResultsRoot 'plan.csv') -NoTypeInformation
if (-not $SkipBuild) { Invoke-ResearchCompose -Arguments @('build','booking-service') }
if ($Series -eq 'pilot' -and -not $PilotDatasetId) { Reset-ResearchDataset }
$baseDate = [DateTime]::UtcNow.AddDays(30).ToString('yyyy-MM-dd')
$pilotDataset = if ($Series -eq 'pilot') {
    if ($PilotDatasetId) { $PilotDatasetId } else { 'dispatcher-pilot-' + [Guid]::NewGuid().ToString('N') }
} else { '' }
$powershell = (Get-Process -Id $PID).Path
$runScript = Join-Path $PSScriptRoot 'run.ps1'
function Remove-CompletedMatrixDataset([string]$RunDirectory) {
    $manifestPath = Join-Path $RunDirectory 'repeat-1'
    $file = Get-ChildItem -LiteralPath $manifestPath -Recurse -File -Filter 'run-manifest.json' | Select-Object -First 1
    if (-not $file) { throw 'Cannot identify the verified run dataset' }
    $result = Get-Content -LiteralPath $file.FullName -Raw | ConvertFrom-Json
    if (-not $result.valid -or $result.datasetId -cne $result.runId -or $result.runId -cnotmatch '^[a-f0-9]{32}$') {
        throw 'Only a verified full-series dataset can be recycled'
    }
    $services = @('booking-service','user-service','catalog-service','payment-service','notification-service',
        'user-postgres','catalog-postgres','booking-postgres','payment-postgres','notification-postgres',
        'catalog-service-redis','notification-service-redis','kafka','kafka-exporter')
    $env:RESEARCH_DATASET_ID = $result.runId
    try {
        Invoke-ResearchCompose -Arguments (@('stop') + $services)
        Invoke-ResearchCompose -Arguments (@('rm','--force','-v') + $services)
        foreach ($suffix in 'user_postgres','catalog_postgres','booking_postgres','payment_postgres','notification_postgres','catalog_redis','notification_redis') {
            $name = "river-park-research-$($result.runId)-infra_${suffix}_data"
            & docker volume rm $name | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "Cannot recycle matrix volume $name" }
        }
    } finally {
        Remove-Item Env:RESEARCH_DATASET_ID -ErrorAction SilentlyContinue
    }
}
$index = 0
foreach ($item in $plan) {
    $index++
    if ($index -lt $StartAt) { continue }
    if ($index -gt $StopAfter) { break }
    $name = '{0:D3}-{1}-{2}-{3}-{4}-{5}-r{6}' -f $index,$item.mode,$item.dispatcher,$item.workers,$item.queue,$item.batch,$item.repeat
    $runDirectory = Join-Path $ResultsRoot $name
    New-Item -ItemType Directory -Path $runDirectory -Force | Out-Null
    Write-Host "[$index/$($plan.Count)] $name"
    $datasetArguments = if ($pilotDataset) { @('-ReusableDatasetId', $pilotDataset) } else { @() }
    $stableSamples = if ($pilotDataset) { 1 } else { 3 }
    & $powershell -NoProfile -File $runScript -Comparison single -ReferenceWorkMode $item.mode `
        -DispatcherThreadType $item.dispatcher -DispatcherPoolSize $item.workers -DispatcherQueueCapacity $item.queue `
        -PollerBatchSize $item.batch -TaskRetryDelaySeconds 3 -TaskProcessingLeaseSeconds 120 -RetryFirstAttempt `
        -Repeats 1 -SeedOffset ($item.repeat - 1) -BaseDate $baseDate -TargetRate $TargetRate -Duration "${DurationSeconds}s" -ReserveArrivalVus `
        -WarmupIterations 1 -CompletionTimeoutMs 65000 -PollIntervalMs 1000 -DrainStableSamples $stableSamples `
        -CooldownSeconds 0 -ResultsRoot $runDirectory -SkipBuild @datasetArguments 2>&1 |
        Tee-Object -FilePath (Join-Path $runDirectory 'runner.log') | Out-Host
    $exitCode = $LASTEXITCODE
    [pscustomobject]@{ run=$name; exitCode=$exitCode } |
        Export-Csv -LiteralPath (Join-Path $ResultsRoot 'execution.csv') -NoTypeInformation -Append
    & (Join-Path $PSScriptRoot 'dispatcher-results.ps1') -ResultsRoot $ResultsRoot
    if ($exitCode -notin 0,99) { throw "Run $name could not be verified. See runner.log." }
    if ($Series -eq 'full' -and $RecycleFullDataset) { Remove-CompletedMatrixDataset $runDirectory }
}
& (Join-Path $PSScriptRoot 'summarize.ps1') -ResultsRoot $ResultsRoot
