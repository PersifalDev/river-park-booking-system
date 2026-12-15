param([Parameter(Mandatory)][string]$ResultsRoot)
$ErrorActionPreference = 'Stop'

function Get-Metric($Summary, [string]$Name, [string]$Field) {
    $metric = $Summary.metrics.$Name
    if ($null -eq $metric) { return }
    if ($metric.PSObject.Properties['values']) { return $metric.values.$Field }
    $metric.$Field
}

function Get-Peak($Directory, $File, $Name = '', $Application = '') {
    $path = Join-Path $Directory "timeline-$File.json"
    if (-not (Test-Path -LiteralPath $path)) { return }
    $data = Get-Content -LiteralPath $path -Raw | ConvertFrom-Json
    $values = @(foreach ($series in $data.data.result) {
        if ($Name -and $series.metric.__name__ -ne $Name) { continue }
        if ($Application -and $series.metric.application -ne $Application -and $series.metric.name -ne $Application) { continue }
        foreach ($point in $series.values) {
            if ($point[1] -notin 'NaN','+Inf','-Inf') { [double]$point[1] }
        }
    })
    if ($values.Count) { ($values | Measure-Object -Maximum).Maximum }
}

function Get-CounterDelta($Directory, [string]$Selector) {
    $snapshots = @()
    foreach ($stage in 'before','after') {
        $file = Join-Path $Directory "$stage-booking-service.prom"
        if (-not (Test-Path -LiteralPath $file)) { return }
        $value = @(
            foreach ($line in Get-Content -LiteralPath $file) {
                if ($line -match $Selector) { [double]$Matches[1] }
            }
        )
        if (-not $value.Count) { return }
        $snapshots += ($value | Measure-Object -Sum).Sum
    }
    $snapshots[1] - $snapshots[0]
}

function Get-DockerPeak($Directory, [string]$Name, [string]$Field) {
    $file = Join-Path $Directory 'docker-stats.jsonl'
    if (-not (Test-Path -LiteralPath $file)) { return }
    $numbers = @(foreach ($line in Get-Content -LiteralPath $file) {
        try { $sample = ConvertFrom-Json $line -ErrorAction Stop } catch { continue }
        if ($sample.Name -ne $Name) { continue }
        if ($Field -eq 'CPU' -and $sample.CPUPerc -match '^([0-9.]+)%$') { [double]$Matches[1] / 100 }
        if ($Field -eq 'memory' -and $sample.MemUsage -match '^([0-9.]+)\s*(B|KiB|MiB|GiB)') {
            [double]$Matches[1] * @{B=1; KiB=1KB; MiB=1MB; GiB=1GB}[$Matches[2]]
        }
    })
    if ($numbers.Count) { ($numbers | Measure-Object -Maximum).Maximum }
}

$rows = @(foreach ($file in Get-ChildItem -LiteralPath $ResultsRoot -Recurse -Filter 'run-manifest.json' | Sort-Object FullName) {
    $m = Get-Content -LiteralPath $file.FullName -Raw | ConvertFrom-Json
    $directory = $file.DirectoryName
    $outcomes = @(if (Test-Path -LiteralPath (Join-Path $directory 'k6.log')) {
        Get-Content -LiteralPath (Join-Path $directory 'k6.log') | ForEach-Object {
            if ($_ -match '^RESEARCH_OUTCOME (\{.*\})') { $Matches[1] | ConvertFrom-Json }
        }
    })
    $summaryPath = Join-Path $directory 'summary.json'
    $summary = if (Test-Path -LiteralPath $summaryPath) { Get-Content -LiteralPath $summaryPath -Raw | ConvertFrom-Json }
    $p95Http = if ((Get-Metric $summary booking_response_samples count) -gt 0) { Get-Metric $summary booking_response_latency_ms 'p(95)' }
    $p95Full = if ((Get-Metric $summary business_completion_samples count) -gt 0) { Get-Metric $summary business_completion_latency_ms 'p(95)' }
    $sent = if (Test-Path -LiteralPath (Join-Path $directory 'k6.log')) {
        @(Select-String -LiteralPath (Join-Path $directory 'k6.log') -Pattern '^RESEARCH_ATTEMPT ').Count
    }
    $completed = Get-Metric $summary completed_bookings count
    $drainSeconds = if ($m.drainedAt -and $m.loadFinishedAt) {
        [math]::Round(([datetimeoffset]$m.drainedAt - [datetimeoffset]$m.loadFinishedAt).TotalSeconds, 2)
    }
    [pscustomobject]@{
        run=$file.Directory.Parent.Parent.Name; runId=$m.runId; mode=$m.mode; type=$m.dispatcherThreadType
        workers=$m.dispatcherPoolSize; queue=$m.dispatcherQueueCapacity; batch=$m.pollerBatchSize
        seed=$m.seed; valid=$m.valid; targetRps=$m.targetRate
        duration=$m.duration; baseDate=$m.baseDate; sourceDigest=$m.passport.sourceDigest
        images=($m.passport.containers | Sort-Object service | ForEach-Object { $_.imageId }) -join ','
        quotas=($m.passport.containers | Sort-Object service | ForEach-Object { "$($_.nanoCpus)/$($_.memoryBytes)" }) -join ','
        workloadHash=$m.passport.workloadHash; pollIntervalMs=$m.pollIntervalMs
        externalConcurrency=$m.externalConcurrency; externalQueueCapacity=$m.externalQueueCapacity
        hikariPoolSize=$m.hikariPoolSize; retryFirstAttempt=$m.retryFirstAttempt
        taskRetryDelaySeconds=$m.taskRetryDelaySeconds; taskProcessingLeaseSeconds=$m.taskProcessingLeaseSeconds
        sent=$sent; actualRps=if ($null -ne $sent) { [math]::Round($sent / [int]$m.duration.TrimEnd('s'), 2) }
        http201=$m.acceptedObserved
        http4xx=if ($summary) { @($outcomes | Where-Object { $_.responseStatus -ge 400 -and $_.responseStatus -lt 500 }).Count }
        http5xx=if ($summary) { @($outcomes | Where-Object { $_.responseStatus -ge 500 }).Count }
        httpNoResponse=if ($summary) { @($outcomes | Where-Object { $null -eq $_.responseStatus -or $_.responseStatus -eq 0 }).Count }
        acceptedDb=$m.acceptedInDatabase; completed=$completed
        completedPct=if ($m.acceptedInDatabase -gt 0) { [math]::Round(100*$completed/$m.acceptedInDatabase,1) }
        completionTimeouts=Get-Metric $summary completion_timeouts_total count
        dropped=Get-Metric $summary dropped_iterations count
        httpP95ms=$p95Http; fullP95ms=$p95Full
        rejected=Get-CounterDelta $directory '^booking_task_dispatcher_rejected_tasks_total\{[^}]+\} ([0-9.]+)$'
        controlledRetries=Get-CounterDelta $directory '^booking_task_retry_decisions_total\{[^}]*cause="controlled_failure",outcome="scheduled"[^}]*\} ([0-9.]+)$'
        queuePeak=Get-Peak $directory 'dispatcher' 'booking_task_dispatcher_waiting_tasks'
        activePeak=Get-Peak $directory 'dispatcher' 'booking_task_dispatcher_active_tasks'
        queueWaitPeakSeconds=Get-Peak $directory 'dispatcher_queue_wait'
        taskAgePeakSeconds=Get-Peak $directory 'oldest_task_age' 'booking_task_oldest_pending_age_seconds'
        outboxPeak=Get-Peak $directory 'outbox_backlog' 'booking_outbox_backlog'
        bookingMemoryBytes=Get-DockerPeak $directory 'river-park-research-booking-service' 'memory'
        bookingCpu=Get-DockerPeak $directory 'river-park-research-booking-service' 'CPU'
        paymentConnectionsWaiting=Get-Peak $directory 'hikari_pending' '' 'payment-service'
        bookingConnectionsWaiting=Get-Peak $directory 'hikari_pending' '' 'booking-service'
        drainSeconds=$drainSeconds; k6ExitCode=$m.k6ExitCode; reason=$m.invalidReason
    }
})
if ($rows.Count) {
    $rows | Export-Csv -NoTypeInformation -LiteralPath (Join-Path $ResultsRoot 'dispatcher-results.csv')
    $keys = 'type','workers','queue','batch','seed','targetRps','duration','baseDate','images','quotas','workloadHash',
        'pollIntervalMs','externalConcurrency','externalQueueCapacity','hikariPoolSize','retryFirstAttempt',
        'taskRetryDelaySeconds','taskProcessingLeaseSeconds'
    $pairs = @(foreach ($group in $rows | Where-Object valid | Group-Object -Property $keys) {
        $sync = @($group.Group | Where-Object mode -EQ 'SYNC')
        $async = @($group.Group | Where-Object mode -EQ 'ASYNC')
        if ($sync.Count -ne 1 -or $async.Count -ne 1) { continue }
        [pscustomobject]@{
            type=$sync[0].type; workers=$sync[0].workers; queue=$sync[0].queue; batch=$sync[0].batch
            seed=$sync[0].seed; targetRps=$sync[0].targetRps
            syncActualRps=$sync[0].actualRps; asyncActualRps=$async[0].actualRps
            syncCompleted=$sync[0].completed; asyncCompleted=$async[0].completed
            completionPctDelta=if ($null -ne $sync[0].completedPct -and $null -ne $async[0].completedPct) {
                [math]::Round($async[0].completedPct - $sync[0].completedPct, 1)
            }
            fullP95DeltaMs=if ($null -ne $sync[0].fullP95ms -and $null -ne $async[0].fullP95ms) {
                [math]::Round($async[0].fullP95ms - $sync[0].fullP95ms, 2)
            }
        }
    })
    if ($pairs.Count) { $pairs | Export-Csv -NoTypeInformation -LiteralPath (Join-Path $ResultsRoot 'dispatcher-pairs.csv') }
}
