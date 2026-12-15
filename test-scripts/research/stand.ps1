$script:ResearchRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$script:ResearchComposeArgs = @('compose', '--env-file', (Join-Path $script:ResearchRoot 'infra\.env.research.example'),
    '-f', (Join-Path $script:ResearchRoot 'infra\docker-compose.yaml'),
    '-f', (Join-Path $script:ResearchRoot 'infra\docker-compose.research.yaml'), '-p', 'river-park-research')
$script:ResearchServices = @('user-service', 'catalog-service', 'booking-service', 'payment-service',
    'notification-service', 'prometheus', 'grafana')
$script:ResearchDatasetServices = @('user-service', 'catalog-service', 'booking-service', 'payment-service', 'notification-service',
    'kafka', 'booking-postgres', 'catalog-postgres', 'payment-postgres', 'notification-postgres', 'user-postgres',
    'catalog-service-redis', 'notification-service-redis', 'prometheus', 'kafka-exporter', 'cadvisor')
$script:ResearchUrls = @{ 'user-service' = 'http://127.0.0.1:18083'; 'catalog-service' = 'http://127.0.0.1:18085';
    'booking-service' = 'http://127.0.0.1:18084'; 'payment-service' = 'http://127.0.0.1:18087';
    'notification-service' = 'http://127.0.0.1:18088' }
$script:ResearchMetricsUrls = $script:ResearchUrls.Clone()
$script:ResearchMetricsUrls['booking-service'] = 'http://127.0.0.1:19084'

function Invoke-ResearchCompose([string[]]$Arguments) {
    $previousPreference=$ErrorActionPreference
    try {
        $ErrorActionPreference='Continue'
        & docker @script:ResearchComposeArgs @Arguments
        if ($LASTEXITCODE -ne 0) { throw "Research Compose failed: $($Arguments -join ' ')" }
    } finally { $ErrorActionPreference=$previousPreference }
}

function Wait-ResearchHealth {
    foreach ($service in $script:ResearchUrls.Keys) {
        $deadline = [DateTime]::UtcNow.AddSeconds(240)
        $ready = $false
        while ([DateTime]::UtcNow -lt $deadline) {
            try {
                $health = Invoke-RestMethod -Uri ($script:ResearchMetricsUrls[$service] + '/actuator/health') -TimeoutSec 5
                if ($health.status -eq 'UP') { $ready = $true; break }
            } catch { }
            Start-Sleep -Seconds 2
        }
        if (-not $ready) { throw "Service did not become healthy: $service" }
    }
}

function Reset-ResearchDataset {
    Invoke-ResearchCompose -Arguments (@('stop') + $script:ResearchDatasetServices)
    Invoke-ResearchCompose -Arguments (@('rm', '--force') + $script:ResearchDatasetServices)
}

function Invoke-ResearchK6([string]$Executable, [string]$LogFile) {
    $previousPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        & $Executable run --log-format raw (Join-Path $PSScriptRoot 'flow.js') 2>&1 |
            Tee-Object -FilePath $LogFile | Out-Host
        return $LASTEXITCODE
    } finally { $ErrorActionPreference = $previousPreference }
}

function Get-ResearchContainer([string]$Service) {
    $id = (Invoke-ResearchCompose -Arguments @('ps', '--all', '--quiet', $Service) | Out-String).Trim()
    if (-not $id) { throw "Research container not found: $Service" }
    $info = (& docker inspect $id | Out-String | ConvertFrom-Json)[0]
    if ($LASTEXITCODE -ne 0 -or $info.Config.Labels.'com.docker.compose.project' -ne 'river-park-research') {
        throw 'Container is outside the research project'
    }
    return $info
}

function Invoke-ResearchSql([string]$Service, [string]$Sql) {
    $info = Get-ResearchContainer $Service
    $containerEnv = @{}
    foreach ($entry in $info.Config.Env) {
        $parts = $entry.Split('=', 2); $containerEnv[$parts[0]] = $parts[1]
    }
    & docker exec $info.Id psql -X -A -t -v ON_ERROR_STOP=1 -U $containerEnv.POSTGRES_USER -d $containerEnv.POSTGRES_DB -c $Sql
    if ($LASTEXITCODE -ne 0) { throw "SQL verification failed in $Service" }
}

function Get-RequiredGauge([string]$Text, [string]$Name, [string]$Status) {
    $escaped = [regex]::Escape($Name)
    $lines = @($Text -split '\r?\n' | Where-Object { $_ -match "^$escaped\{" -and $_ -match ('status="' + $Status + '"') })
    if ($lines.Count -ne 1) { throw "Missing or ambiguous metric: $Name status=$Status" }
    $value = [double]::Parse(($lines[0] -split '\s+')[-1], [Globalization.CultureInfo]::InvariantCulture)
    if ([double]::IsNaN($value) -or [double]::IsInfinity($value) -or $value -lt 0) { throw 'Invalid gauge value' }
    return $value
}

function Get-ResearchSummaryNumber($Summary, [string]$Name, [string]$Field) {
    $metric = $Summary.metrics.PSObject.Properties[$Name]
    if (-not $metric) { throw "Missing summary metric: $Name" }
    $values = if ($metric.Value.PSObject.Properties['values']) { $metric.Value.values } else { $metric.Value }
    $property = $values.PSObject.Properties[$Field]
    if (-not $property -or $null -eq $property.Value) { throw "Missing summary value: $Name/$Field" }
    $value = [double]$property.Value
    if ([double]::IsNaN($value) -or [double]::IsInfinity($value)) { throw 'Invalid summary value' }
    return $value
}

function Get-RequiredScalarGauge([string]$Text, [string]$Name) {
    $escaped = [regex]::Escape($Name)
    $lines = @($Text -split '\r?\n' | Where-Object { $_ -match "^$escaped(?:\{[^}]*\})?\s+" })
    if ($lines.Count -ne 1) { throw "Missing or ambiguous scalar metric: $Name" }
    $value = [double]::Parse(($lines[0] -split '\s+')[-1], [Globalization.CultureInfo]::InvariantCulture)
    if ([double]::IsNaN($value) -or [double]::IsInfinity($value) -or $value -lt 0) { throw 'Invalid scalar gauge value' }
    return $value
}

function Wait-ResearchDrain([int]$TimeoutSeconds = 180, [ValidateRange(1,3)][int]$StableSamples = 3) {
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    $stable = 0
    $lastObservationError = 'No queue observation before the deadline'
    $lastQueueCounts = $null
    while ([DateTime]::UtcNow -lt $deadline) {
        try {
            $booking = (Invoke-WebRequest -UseBasicParsing -Uri ($script:ResearchMetricsUrls['booking-service'] + '/actuator/prometheus') -TimeoutSec 5).Content
            $payment = (Invoke-WebRequest -UseBasicParsing -Uri 'http://127.0.0.1:18087/actuator/prometheus' -TimeoutSec 5).Content
            if ($booking -match '(?m)^booking_backlog_snapshot_age_seconds') {
                $age = Get-RequiredScalarGauge $booking 'booking_backlog_snapshot_age_seconds'
                $refreshed = Get-RequiredScalarGauge $booking 'booking_backlog_refresh_success'
                if ($age -gt 15 -or $refreshed -ne 1) { throw 'Booking backlog snapshot is stale or its refresh failed' }
            }
            $pending = 0.0
            foreach ($status in @('new', 'in_progress', 'failed_retryable')) {
                $pending += Get-RequiredGauge $booking 'async_booking_task_backlog' $status
            }
            foreach ($status in @('new', 'processing')) {
                $pending += Get-RequiredGauge $booking 'booking_outbox_backlog' $status
                $pending += Get-RequiredGauge $payment 'payment_outbox_backlog' $status
            }
            $topicFilter = 'topic=~"bookings-topic|payments-topic|notifications-topic"'
            $exporterUp = 'and on(instance) (up{job="kafka-exporter"} == 1)'
            $query = [Uri]::EscapeDataString("sum(kafka_consumergroup_lag{$topicFilter} $exporterUp)")
            $lag = Invoke-RestMethod -Uri "http://127.0.0.1:19090/api/v1/query?query=$query" -TimeoutSec 5
            if ($lag.status -ne 'success') { throw 'Kafka consumer lag query failed' }
            if ($lag.data.result.Count -eq 0) {
                # A fresh SYNC dataset may have no committed consumer offsets.
                $query = [Uri]::EscapeDataString("kafka_topic_partition_current_offset{$topicFilter} $exporterUp")
                $offsets = Invoke-RestMethod -Uri "http://127.0.0.1:19090/api/v1/query?query=$query" -TimeoutSec 5
                $partitions = @($offsets.data.result)
                $topics = @($partitions | ForEach-Object { $_.metric.topic } | Sort-Object -Unique)
                if ($offsets.status -ne 'success' -or $topics.Count -ne 3 -or
                    @($partitions | Where-Object { $_.value[1] -ne '0' }).Count -gt 0) {
                    throw 'Kafka consumer lag is unavailable and empty topics could not be verified'
                }
                $lagValue = 0
            } else {
                $lagValue = [double]::Parse($lag.data.result[0].value[1], [Globalization.CultureInfo]::InvariantCulture)
                if ([double]::IsNaN($lagValue) -or [double]::IsInfinity($lagValue) -or $lagValue -lt 0) { throw 'Invalid consumer lag' }
            }
            $lastQueueCounts = [pscustomobject]@{ pending = $pending; lag = $lagValue }
            if ($pending -eq 0 -and $lagValue -eq 0) {
                # A cached zero can precede newly enqueued work. Confirm current database state before declaring drain.
                $bookingPending = (Invoke-ResearchSql 'booking-postgres' "SELECT (SELECT count(*) FROM async_booking_task WHERE task_status IN (1,2,4)) + (SELECT count(*) FROM booking_outbox WHERE status IN ('NEW','PROCESSING'));" | Out-String).Trim()
                $paymentPending = (Invoke-ResearchSql 'payment-postgres' "SELECT count(*) FROM payment_outbox WHERE status IN ('NEW','PROCESSING');" | Out-String).Trim()
                if ($bookingPending -ne '0' -or $paymentPending -ne '0') { throw "Database queues are not empty: booking=$bookingPending payment=$paymentPending" }
                $stable++
                if ($stable -ge $StableSamples) { return }
            } else {
                $stable = 0
            }
        } catch {
            $stable = 0
            $lastQueueCounts = $null
            $lastObservationError = $_.Exception.Message
        }
        Start-Sleep -Seconds 5
    }
    if ($null -eq $lastQueueCounts) {
        throw "Research queue drain could not be observed: $lastObservationError"
    }
    if ($stable -gt 0) {
        throw "Research queues reached zero with $stable of $StableSamples required stable samples"
    }
    throw "Research queues did not drain: pending=$($lastQueueCounts.pending) lag=$($lastQueueCounts.lag)"
}

function New-ResearchUsers([int]$Count = 8) {
    $users = @()
    for ($index = 0; $index -lt $Count; $index++) {
        $login = 'research_' + ([Guid]::NewGuid().ToString('N').Substring(0, 20))
        $password = [Guid]::NewGuid().ToString('N')
        $body = @{ login = $login; key = $password; personalDataConsentAccepted = $true; privacyPolicyAccepted = $true } | ConvertTo-Json
        $user = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:18083/users' -ContentType 'application/json' -Body $body
        $credentials = @{ login = $login; password = $password } | ConvertTo-Json
        $jwt = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:18083/users/auth' -ContentType 'application/json' -Body $credentials
        if (-not $jwt.accessToken) { throw 'Research authentication did not return an access token' }
        $users += [pscustomobject]@{ id = $user.id; token = $jwt.accessToken }
    }
    return $users
}

function Save-ResearchBookingContainerStats([string]$Directory) {
    $probe = @'
for metric in pids.current pids.max pids.peak pids.events cpu.stat memory.events; do
    if [ -r "/sys/fs/cgroup/$metric" ]; then
        while IFS= read -r line; do
            printf '%s %s\n' "$metric" "$line"
        done < "/sys/fs/cgroup/$metric"
    fi
done
'@
    $lines = & docker exec river-park-research-booking-service sh -c $probe
    if ($LASTEXITCODE -ne 0) { throw 'Could not read booking container cgroup counters' }

    $stats = [ordered]@{}
    foreach ($line in $lines) {
        if ($line -match '^([a-z.]+) ([a-z_]+) ([0-9]+)$') {
            $metric, $key, $value = $Matches[1], $Matches[2], $Matches[3]
            if (-not $stats.Contains($metric)) { $stats[$metric] = [ordered]@{} }
            $stats[$metric][$key] = [long]$value
        } elseif ($line -match '^([a-z.]+) ([0-9]+|max)$') {
            $stats[$Matches[1]] = if ($Matches[2] -eq 'max') { 'max' } else { [long]$Matches[2] }
        }
    }
    if (-not $stats.Contains('pids.events')) { throw 'Booking cgroup v2 PID counters are unavailable' }
    [ordered]@{ capturedAt = [DateTime]::UtcNow.ToString('o'); counters = $stats } |
        ConvertTo-Json -Depth 4 | Set-Content -Encoding UTF8 -LiteralPath (Join-Path $Directory 'booking-cgroup.json')
}

function Save-ResearchMetrics([string]$Directory, [string]$Stage) {
    foreach ($service in @('booking-service', 'payment-service', 'notification-service')) {
        (Invoke-WebRequest -UseBasicParsing -Uri ($script:ResearchMetricsUrls[$service] + '/actuator/prometheus') -TimeoutSec 10).Content |
            Set-Content -Encoding UTF8 (Join-Path $Directory "$Stage-$service.prom")
    }
}

function Assert-ResearchMonitoring([string]$DispatcherThreadType, [int]$DispatcherConcurrency, [int]$DispatcherQueue) {
    $text=(Invoke-WebRequest -UseBasicParsing -Uri ($script:ResearchMetricsUrls['booking-service'] + '/actuator/prometheus') -TimeoutSec 10).Content
    $buckets=@($text -split '\r?\n' | Where-Object {$_ -match '^http_server_requests_seconds_bucket\{' -and $_ -match 'method="POST"' -and $_ -match 'uri="/booking"'})
    if ($buckets.Count -eq 0) { throw 'POST /booking histogram buckets are missing after warmup' }
    if ($text -notmatch '(?m)^booking_created_to_hold_seconds_count') { throw 'Business HOLD timer is unavailable' }
    $targets=Invoke-RestMethod -Uri 'http://127.0.0.1:19090/api/v1/targets' -TimeoutSec 10
    if ($targets.status -ne 'success') { throw 'Prometheus target inventory is unavailable' }
    foreach ($service in $script:ResearchUrls.Keys) {
        $target=@($targets.data.activeTargets | Where-Object {$_.labels.instance -like "$service`:*"})
        if ($target.Count -ne 1 -or $target[0].health -ne 'up') { throw "Prometheus is not scraping $service" }
    }
    foreach ($metric in @(
        'booking_task_dispatcher_waiting_tasks{application="booking-service"}',
        'booking_task_dispatcher_queue_capacity{application="booking-service"}',
        'booking_task_dispatcher_rejected_tasks_total{application="booking-service"}',
        'sum(booking_task_dispatcher_submission_rejections_total{application="booking-service"})',
        'sum(booking_task_retry_decisions_total{application="booking-service"})',
        'booking_task_poller_duration_seconds_count{application="booking-service"}',
        'booking_external_http_waiting_tasks{application="booking-service"}',
        'booking_external_http_max_admitted_tasks{application="booking-service"}'
    )) {
        $query = [Uri]::EscapeDataString($metric)
        $series = Invoke-RestMethod -Uri "http://127.0.0.1:19090/api/v1/query?query=$query" -TimeoutSec 10
        if ($series.status -ne 'success' -or @($series.data.result).Count -ne 1) {
            throw "Prometheus is not collecting executor metric: $metric"
        }
    }
    if ($DispatcherThreadType) {
        $expected = @{booking_task_dispatcher_max_concurrency=$DispatcherConcurrency; booking_task_dispatcher_queue_capacity=$DispatcherQueue}
        foreach ($metric in $expected.Keys) {
            $selector = '{0}{{application="booking-service",thread_type="{1}"}}' -f $metric,$DispatcherThreadType
            $query = [Uri]::EscapeDataString($selector)
            $series = Invoke-RestMethod -Uri "http://127.0.0.1:19090/api/v1/query?query=$query" -TimeoutSec 10
            if ($series.status -ne 'success' -or @($series.data.result).Count -ne 1 -or [double]$series.data.result[0].value[1] -ne $expected[$metric]) {
                throw "Prometheus does not confirm dispatcher setting: $selector = $($expected[$metric])"
            }
        }
    }
    $grafanaHealth = Invoke-RestMethod -Uri 'http://127.0.0.1:13000/api/health' -TimeoutSec 10
    if ($grafanaHealth.database -ne 'ok') { throw 'Grafana is not ready' }

    $grafanaEnvironment = @{}
    foreach ($entry in (Get-ResearchContainer 'grafana').Config.Env) {
        if ($entry -match '^GF_SECURITY_ADMIN_(USER|PASSWORD)=') {
            $parts = $entry.Split('=', 2)
            $grafanaEnvironment[$parts[0]] = $parts[1]
        }
    }
    $grafanaUser = $grafanaEnvironment['GF_SECURITY_ADMIN_USER']
    $grafanaPassword = $grafanaEnvironment['GF_SECURITY_ADMIN_PASSWORD']
    if (-not $grafanaUser -or -not $grafanaPassword) { throw 'Grafana admin credentials are unavailable' }
    $credentials = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($grafanaUser + ':' + $grafanaPassword))
    $headers = @{ Authorization = "Basic $credentials" }
    try {
        $datasource = Invoke-RestMethod -Uri 'http://127.0.0.1:13000/api/datasources/uid/prometheus' -Headers $headers -TimeoutSec 10
    } catch {
        if ([int]$_.Exception.Response.StatusCode -ne 401) { throw }
        # Grafana stores password changes in its persistent database, outside Compose.
        Write-Warning 'Grafana is healthy, but its bootstrap credentials are no longer accepted. Verify the provisioned dashboards in the browser.'
        return
    }
    if ($datasource.uid -ne 'prometheus' -or $datasource.type -ne 'prometheus') {
        throw 'Grafana Prometheus datasource was not provisioned'
    }
    foreach ($uid in @('river-park-booking-load', 'river-park-research')) {
        $dashboard = Invoke-RestMethod -Uri "http://127.0.0.1:13000/api/dashboards/uid/$uid" -Headers $headers -TimeoutSec 10
        if ($dashboard.dashboard.uid -ne $uid) { throw "Grafana did not provision dashboard: $uid" }
    }
}

function Get-ResearchPassport([string]$Directory) {
    $services = $script:ResearchDatasetServices + 'grafana'
    $ids = @(Invoke-ResearchCompose -Arguments (@('ps', '--all', '--quiet') + $services))
    if ($ids.Count -ne $services.Count) { throw 'Cannot capture the complete research container inventory' }
    $inventory = & docker inspect @ids | Out-String | ConvertFrom-Json
    if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect research containers' }
    $containerByService = @{}
    foreach ($info in $inventory) {
        $labels = $info.Config.Labels
        $service = $labels.'com.docker.compose.service'
        if ($labels.'com.docker.compose.project' -ne 'river-park-research' -or
            $service -notin $services -or $containerByService.ContainsKey($service)) {
            throw 'Unexpected or duplicate container in the research inventory'
        }
        $containerByService[$service] = $info
    }
    $imageIds = @($inventory | Select-Object -ExpandProperty Image -Unique)
    $images = & docker image inspect @imageIds | Out-String | ConvertFrom-Json
    if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect research images' }
    $imageById = @{}
    foreach ($image in $images) { $imageById[$image.Id] = $image }
    $containers = @()
    foreach ($service in $services) {
        $info = $containerByService[$service]
        $imageInfo = $imageById[$info.Image]
        if (-not $imageInfo) { throw "Missing research image for $service" }
        $settings = @($info.Config.Env | Where-Object { $_ -match '^(WORK_MODE|JAVA_TOOL_OPTIONS|BOOKING_EXTERNAL_HTTP_|BOOKING_TASK_|BOOKING_DB_MAX_POOL_SIZE|BOOKING_DB_MIN_IDLE|TASK_EXEC_POOL_|BOOKING_OUTBOX_|PAYMENT_OUTBOX_|BOOKING_RATE_LIMIT_ENABLED|CATALOG_RATE_LIMIT_ENABLED|SERVER_TOMCAT_THREADS_MAX|MANAGEMENT_SERVER_PORT)' })
        $containers += [ordered]@{ service = $service; image = $info.Config.Image; imageId = $info.Image;
            digests = $imageInfo.RepoDigests; nanoCpus = $info.HostConfig.NanoCpus;
            memoryBytes = $info.HostConfig.Memory; memorySwapBytes = $info.HostConfig.MemorySwap;
            pidsLimit = $info.HostConfig.PidsLimit; settings = $settings }
    }
    $dockerInfo = (& docker info --format '{{json .}}' | Out-String | ConvertFrom-Json)
    $previousPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $java = (Invoke-ResearchCompose -Arguments @('exec', '-T', 'booking-service', 'java', '-version') 2>&1 | Out-String).Trim()
    } finally { $ErrorActionPreference = $previousPreference }
    $tracked = & git -c "safe.directory=$($script:ResearchRoot.Replace('\','/'))" -C $script:ResearchRoot ls-files -co --exclude-standard
    $hashes = @($tracked | Sort-Object -Unique | Where-Object { $_ -match '\.(java|xml|yaml|yml|js|mjs|ps1|sql|md)$|(^|/)Dockerfile$|\.env\.research\.example$' } | ForEach-Object {
        $_ + ':' + (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $script:ResearchRoot $_)).Hash
    })
    $hashFile = Join-Path $Directory 'source-hashes.txt'
    $hashes | Set-Content -Encoding UTF8 -LiteralPath $hashFile
    $digest = (Get-FileHash -Algorithm SHA256 -LiteralPath $hashFile).Hash
    return [ordered]@{ dockerVersion = $dockerInfo.ServerVersion; dockerCpus = $dockerInfo.NCPU;
        dockerMemoryBytes = $dockerInfo.MemTotal; dockerKernel = $dockerInfo.KernelVersion;
        dockerArchitecture = $dockerInfo.Architecture; javaVersion = $java; sourceDigest = $digest;
        workloadHash = (Get-FileHash (Join-Path $PSScriptRoot 'workload.js')).Hash;
        gitRevision = (& git -c "safe.directory=$($script:ResearchRoot.Replace('\','/'))" -C $script:ResearchRoot rev-parse HEAD | Out-String).Trim();
        gitDirty = [bool](& git -c "safe.directory=$($script:ResearchRoot.Replace('\','/'))" -C $script:ResearchRoot status --porcelain);
        containers = $containers }
}

function Save-ResearchCompletionEvidence([string]$RunId, [string]$Directory) {
    if ($RunId -notmatch '^[a-f0-9]{32}$') { throw 'Invalid run identifier for completion evidence' }
    $prefix = "research-$RunId-"
    $bookingQuery = "SELECT COALESCE(json_agg(json_build_object('id',b.id,'key',k.idempotency_key,'status',b.status,'at',b.updated_at)), '[]'::json) FROM booking b JOIN booking_idempotency_key k ON k.booking_id=b.id WHERE k.idempotency_key LIKE '$prefix%';"
    $paymentQuery = "SELECT COALESCE(json_agg(json_build_object('id',booking_id,'status',status,'at',created_at)), '[]'::json) FROM payments;"
    $notificationQuery = "SELECT COALESCE(json_agg(json_build_object('id',booking_id,'type',type,'at',created_at)), '[]'::json) FROM notifications WHERE type='PAYMENT_PENDING' AND booking_id IS NOT NULL;"
    $snapshot = [ordered]@{
        runId = $RunId
        bookings = @(Invoke-ResearchSql 'booking-postgres' $bookingQuery | ConvertFrom-Json)
        payments = @(Invoke-ResearchSql 'payment-postgres' $paymentQuery | ConvertFrom-Json)
        notifications = @(Invoke-ResearchSql 'notification-postgres' $notificationQuery | ConvertFrom-Json)
        capturedAt = [DateTime]::UtcNow.ToString('o')
    }
    $snapshot | ConvertTo-Json -Depth 8 | Set-Content -Encoding UTF8 -LiteralPath (
        Join-Path $Directory 'business-completion-db.json')
}

function Repair-ResearchBookings([string]$RunId, [object[]]$Users, [string]$Directory, [int]$DrainStableSamples = 3) {
    if ($RunId -notmatch '^[a-zA-Z0-9-]+$') { throw 'Invalid run identifier' }
    $prefix = "research-$RunId-"
    $sql = "SELECT COALESCE(json_agg(json_build_object('id',b.id,'userId',b.user_id,'status',b.status,'key',k.idempotency_key)), '[]'::json) FROM booking b JOIN booking_idempotency_key k ON k.booking_id=b.id WHERE k.idempotency_key LIKE '$prefix%';"
    $bookings = @(Invoke-ResearchSql 'booking-postgres' $sql | Out-String | ConvertFrom-Json)
    ConvertTo-Json -InputObject @($bookings) -Depth 5 | Set-Content -Encoding UTF8 (Join-Path $Directory 'accepted-registry.json')
    foreach ($booking in $bookings) {
        if ($booking.status -in @(1, 2, 3)) {
            $owner = @($Users | Where-Object { $_.id -eq $booking.userId })
            if ($owner.Count -ne 1) { throw 'Cannot reconcile booking owner' }
            Invoke-RestMethod -Method Patch -Uri "http://127.0.0.1:18084/booking/$($booking.id)/cancel" -Headers @{ Authorization = 'Bearer ' + $owner[0].token } | Out-Null
        }
    }
    Wait-ResearchDrain -StableSamples $DrainStableSamples
    $remaining = (Invoke-ResearchSql 'booking-postgres' "SELECT count(*) FROM booking b JOIN booking_idempotency_key k ON k.booking_id=b.id WHERE k.idempotency_key LIKE '$prefix%' AND b.status IN (1,2,3);" | Out-String).Trim()
    if ($remaining -ne '0') { throw 'Active research bookings remain after cleanup' }
    $invalid = (Invoke-ResearchSql 'booking-postgres' 'SELECT count(*) FROM booking_inventory WHERE held_units < 0 OR confirmed_units < 0 OR held_units + confirmed_units > total_units;' | Out-String).Trim()
    if ($invalid -ne '0') { throw 'Inventory invariant was violated' }
    $leaked = (Invoke-ResearchSql 'booking-postgres' 'SELECT count(*) FROM booking_inventory WHERE held_units <> 0 OR confirmed_units <> 0;' | Out-String).Trim()
    if ($leaked -ne '0') { throw 'Inventory was not fully released in the isolated dataset' }
    return $bookings.Count
}

function Save-ResearchLogs([string]$Directory, [string]$Since) {
    $previousPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        foreach ($service in @('booking-service','catalog-service','payment-service','notification-service','kafka')) {
            $info = Get-ResearchContainer $service
            $logPath = Join-Path $Directory "$service.log"
            [IO.File]::WriteAllText($logPath, '')
            & docker logs --since $Since --timestamps $info.Id 2>&1 |
                Add-Content -Encoding UTF8 -LiteralPath $logPath
            if ($LASTEXITCODE -ne 0) { throw "Cannot preserve logs for $service" }
        }
    } finally { $ErrorActionPreference = $previousPreference }
}

function Export-ResearchTimeline([string]$Directory, [string]$StartedAt, [string]$FinishedAt) {
    $queries = [ordered]@{
        task_backlog = 'async_booking_task_backlog'
        outbox_backlog = 'booking_outbox_backlog or on(__name__,instance,status) payment_outbox_backlog'
        oldest_task_age = 'booking_task_oldest_pending_age_seconds or on(__name__,instance) booking_outbox_oldest_pending_age_seconds'
        kafka_lag = 'kafka_consumergroup_lag{topic=~"bookings-topic|payments-topic|notifications-topic"}'
        http_p95 = 'histogram_quantile(0.95,sum by (le,application)(rate(http_server_requests_seconds_bucket{uri="/booking",method="POST"}[30s])))'
        http_p99 = 'histogram_quantile(0.99,sum by (le,application)(rate(http_server_requests_seconds_bucket{uri="/booking",method="POST"}[30s])))'
        booking_post_rate = 'sum by (status) (rate(http_server_requests_seconds_count{application="booking-service",uri="/booking",method="POST"}[30s]))'
        executor = 'booking_external_http_active_tasks or on(__name__,instance,thread_type) booking_external_http_waiting_tasks'
        dispatcher = '{__name__=~"booking_task_dispatcher_(active_tasks|waiting_tasks|max_concurrency|queue_capacity)"}'
        dispatcher_queue_wait = 'rate(booking_task_dispatcher_queue_wait_seconds_sum[30s]) / (rate(booking_task_dispatcher_queue_wait_seconds_count[30s]) > 0)'
        dispatcher_execution_time = 'rate(booking_task_dispatcher_execution_seconds_sum[30s]) / (rate(booking_task_dispatcher_execution_seconds_count[30s]) > 0)'
        dispatcher_execution_rate = 'rate(booking_task_dispatcher_execution_seconds_count[30s])'
        dispatcher_rejections = 'booking_task_dispatcher_submission_rejections_total'
        task_retries = 'booking_task_retry_decisions_total'
        poller = 'booking_task_poller_last_batch_size or on(__name__,instance) booking_task_poller_tasks_total or on(__name__,instance) booking_task_poller_duration_seconds_sum or on(__name__,instance) booking_task_poller_duration_seconds_count'
        heap = 'jvm_memory_used_bytes{area="heap"}'
        cpu = 'process_cpu_usage'
        hikari_pending = 'hikaricp_connections_pending'
        hikari_timeouts = 'hikaricp_connections_timeout_total'
        hikari_connections = '{__name__=~"hikaricp_connections_(active|idle|max|min)"}'
        backlog_snapshot = '{__name__=~"booking_backlog_(snapshot_age_seconds|refresh_success|refresh_failures_total)"}'
        redis_lock_failures = 'booking_lock_redis_failures_total'
        scrape_health = 'up{job="spring-services"}'
        scrape_duration = 'scrape_duration_seconds{job="spring-services"}'
        container_cpu = 'sum by (name) (rate(container_cpu_usage_seconds_total{name=~"river-park-research-.+"}[30s]))'
        container_cpu_throttling = 'sum by (name) (rate(container_cpu_cfs_throttled_periods_total{name=~"river-park-research-.+"}[30s])) / (sum by (name) (rate(container_cpu_cfs_periods_total{name=~"river-park-research-.+"}[30s])) > 0)'
        container_memory = 'max by (name) (container_memory_working_set_bytes{name=~"river-park-research-.+"})'
    }
    foreach ($name in $queries.Keys) {
        $query = [Uri]::EscapeDataString($queries[$name])
        $start = [Uri]::EscapeDataString($StartedAt); $end = [Uri]::EscapeDataString($FinishedAt)
        $result = Invoke-RestMethod -Uri "http://127.0.0.1:19090/api/v1/query_range?query=$query&start=$start&end=$end&step=5s" -TimeoutSec 20
        if ($result.status -ne 'success') { throw "Cannot export Prometheus query: $name" }
        $result | ConvertTo-Json -Depth 20 | Set-Content -Encoding UTF8 -LiteralPath (Join-Path $Directory "timeline-$name.json")
    }
}

function Start-ResearchResourceSampling([string]$Directory) {
    $path = Join-Path $Directory 'docker-stats.jsonl'
    return Start-Job -ArgumentList $path -ScriptBlock {
        param($Path)
        while ($true) {
            $stamp = [DateTime]::UtcNow.ToString('o')
            & docker stats --no-stream --format '{{json .}}' 2>$null | ForEach-Object {
                $sample = $_ | ConvertFrom-Json
                if ($sample.Name -like 'river-park-research-*') {
                    $sample | Add-Member -NotePropertyName timestamp -NotePropertyValue $stamp
                    $sample | ConvertTo-Json -Compress | Add-Content -LiteralPath $Path -Encoding UTF8
                }
            }
            Start-Sleep -Seconds 3
        }
    }
}

function Start-ResearchFault([string]$Service, [int]$AfterSeconds, [int]$DurationSeconds) {
    $info = Get-ResearchContainer $Service
    return Start-Job -ArgumentList $info.Id,$Service,$AfterSeconds,$DurationSeconds -ScriptBlock {
        param($containerId,$service,$after,$duration)
        $result = [ordered]@{service=$service; requestedAfterSeconds=$after; requestedDurationSeconds=$duration; error=$null}
        $stopped = $false
        try {
            Start-Sleep -Seconds $after
            $info = (& docker inspect $containerId | Out-String | ConvertFrom-Json)[0]
            if ($LASTEXITCODE -ne 0 -or $info.Config.Labels.'com.docker.compose.project' -ne 'river-park-research') {
                throw 'Fault target is outside the research project'
            }
            $result.stopRequestedAt = [DateTime]::UtcNow.ToString('o')
            & docker stop -t 2 $containerId | Out-Null
            if ($LASTEXITCODE -ne 0) { throw 'Cannot stop fault target' }
            $stopped = $true; $result.stoppedAt = [DateTime]::UtcNow.ToString('o')
            Start-Sleep -Seconds $duration
        } catch { $result.error = $_.Exception.Message }
        finally {
            if ($stopped) {
                $result.startRequestedAt = [DateTime]::UtcNow.ToString('o')
                & docker start $containerId | Out-Null
                if ($LASTEXITCODE -ne 0) { $result.error = 'Cannot restore fault target' }
                else { $result.startedAt = [DateTime]::UtcNow.ToString('o') }
            }
        }
        return [pscustomobject]$result
    }
}

function Complete-ResearchFault($Job, [string]$Directory, [int]$TimeoutSeconds) {
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    while ($Job.State -in @('Running','NotStarted') -and [DateTime]::UtcNow -lt $deadline) { Start-Sleep -Seconds 1 }
    if ($Job.State -ne 'Completed') { throw "Fault job did not complete: $($Job.State)" }
    $result = @(Receive-Job -Job $Job -ErrorAction Stop)
    if ($result.Count -ne 1) { throw 'Fault job returned an invalid result' }
    $fault = $result[0]
    try {
        if ($fault.error) { throw $fault.error }
        Wait-ResearchHealth
        $fault['healthVerifiedAt'] = [DateTime]::UtcNow.ToString('o')
        return $fault
    } finally {
        $fault | ConvertTo-Json -Depth 8 | Set-Content -Encoding UTF8 -LiteralPath (Join-Path $Directory 'fault.json')
    }
}

function Write-ResearchRunMarkdown($Manifest, [string]$Directory) {
    $status = if ($Manifest.valid) { 'Измерение сохранено; успешность операции оценивается по метрикам ниже.' } else { 'Невалидный прогон: ' + $Manifest.invalidReason }
    $lines = @('# Результат прогона', '', $status, '',
        "- ID: ``$($Manifest.runId)``; повтор: $($Manifest.repeat); режим: $($Manifest.mode); потоки: $($Manifest.threadType).",
        "- Нагрузка: $($Manifest.targetRate) заявок/с, длительность $($Manifest.duration); seed $($Manifest.seed); базовая дата $($Manifest.baseDate).",
        "- Диспетчер: $($Manifest.dispatcherThreadType), до $($Manifest.dispatcherPoolSize) активных задач. Очередь $($Manifest.dispatcherQueueCapacity), пакет поллера $($Manifest.pollerBatchSize).",
        "- k6 exit code: $($Manifest.k6ExitCode). Нарушение порогов не удаляет прогон из результатов.",
        "- Принято в БД: $($Manifest.acceptedInDatabase); получено подтверждений 201: $($Manifest.acceptedObserved); принято без подтверждения клиенту: $($Manifest.acceptedWithoutConfirmation).",
        "- Начало нагрузки (UTC): $($Manifest.startedAt); завершение: $($Manifest.loadFinishedAt).", '')
    if ($Manifest.faultService -ne 'none') { $lines += "Отказ: $($Manifest.faultService). Фактические интервалы — в fault.json." }
    $lines += @('', 'Артефакты:', '', '- run-manifest.json — параметры, паспорт и статус.',
        '- summary.json, k6.log — метрики и каждая попытка с исходом.',
        '- accepted-registry.json — принятые бронирования, включая потерянные HTTP-ответы.',
        '- before-*.prom, after-*.prom, timeline-*.json — снимки и временные ряды.',
        '- *-service.log, kafka.log — логи контейнеров за прогон.', '',
        'HTTP-ответ и завершение бизнес-процесса измеряются отдельно. Отсутствующая задержка не равна нулю. Итоговая сводка находится в RESULTS.md в корне серии.')
    $lines | Set-Content -Encoding UTF8 -LiteralPath (Join-Path $Directory 'RESULTS.md')
}
