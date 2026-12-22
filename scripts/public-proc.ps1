# Shared helpers for scripts/start-public.ps1 and scripts/stop-public.ps1 (dot-source this file).
# Records the REAL process of each service (.run\<name>.json next to the cmd wrapper's .pid),
# checks liveness by pid + start time, and stops by process tree.
# Every function answers $null / $false instead of throwing. Spec: docs/superpowers/specs/
# 2026-10-23-graceful-shutdown-minimal-design.md section 5.
# Windows PowerShell 5.1 only. ASCII only on purpose: 5.1 misreads BOM-less UTF-8 scripts.

# Process-start timestamps as FILETIME ticks (long), or $null when the process is gone / not readable.
function Get-ProcStartTicks([int]$ProcessId) {
    try {
        $p = Get-Process -Id $ProcessId -ErrorAction SilentlyContinue
        if (-not $p) { return $null }
        return [long]$p.StartTime.ToFileTimeUtc()
    } catch {
        return $null
    }
}

# KEY=VALUE settings file ('#' comments). Variables already set in the environment win over the file.
function Import-PublicEnv([string]$EnvFile) {
    if (-not $EnvFile -or -not (Test-Path $EnvFile)) { return }
    foreach ($line in Get-Content $EnvFile) {
        if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*$') {
            $k = $Matches[1]; $v = $Matches[2].Trim('"').Trim("'")
            if (-not [Environment]::GetEnvironmentVariable($k, 'Process')) {
                [Environment]::SetEnvironmentVariable($k, $v, 'Process')
            }
        }
    }
}

# Before a run rewrites <RunDir>\<LogName>, moves the previous run's file (when it has content) to
# <RunDir>\logs\<base>-<yyyyMMdd-HHmmss-fff><ext>, stamped with its last write time (= when that run
# last wrote), and keeps only the newest $Keep archives of that log name. A restart thus keeps the
# previous output, and a readiness check never reads the previous run's lines.
# Answers the archive path, or $null when there was nothing to move or the move failed (file in use).
function Save-PreviousLog([string]$RunDir, [string]$LogName, [int]$Keep = 20) {
    try {
        $src = Join-Path $RunDir $LogName
        if (-not (Test-Path -LiteralPath $src -PathType Leaf)) { return $null }
        $item = Get-Item -LiteralPath $src
        if ($item.Length -eq 0) { return $null }
        $archiveDir = Join-Path $RunDir 'logs'
        New-Item -ItemType Directory -Force $archiveDir | Out-Null
        $base = [IO.Path]::GetFileNameWithoutExtension($LogName)
        $ext  = [IO.Path]::GetExtension($LogName)
        $dest = Join-Path $archiveDir ('{0}-{1}{2}' -f $base, $item.LastWriteTime.ToString('yyyyMMdd-HHmmss-fff'), $ext)
        if (Test-Path -LiteralPath $dest) { return $null }   # same log archived already within the same millisecond
        Move-Item -LiteralPath $src -Destination $dest -ErrorAction Stop
        # anchored on the stamp, so 'front' never prunes 'front-build' archives
        $own = '^' + [regex]::Escape($base) + '-\d{8}-\d{6}-\d{3}' + [regex]::Escape($ext) + '$'
        Get-ChildItem -LiteralPath $archiveDir -File -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -match $own } | Sort-Object Name -Descending |
            Select-Object -Skip $Keep | Remove-Item -Force -ErrorAction SilentlyContinue
        return $dest
    } catch {
        return $null
    }
}

# <RunDir>\<Name>.json: wrapper (cmd) pid/start plus the app process pid/start/image.
# $AppPid $null (or the process is already gone) writes the three app fields as null.
function Write-ProcRecord([string]$RunDir, [string]$Name, [int]$WrapperPid, $AppPid) {
    try {
        $appId = $null; $appStart = $null; $appImage = $null
        if ($null -ne $AppPid) {
            $appStart = Get-ProcStartTicks ([int]$AppPid)
            if ($null -ne $appStart) {
                $appId = [int]$AppPid
                $cim = Get-CimInstance Win32_Process -Filter "ProcessId=$appId" -ErrorAction SilentlyContinue
                if ($cim) { $appImage = [string]$cim.Name }
            }
        }
        $rec = [ordered]@{
            name         = $Name
            wrapperPid   = $WrapperPid
            wrapperStart = (Get-ProcStartTicks $WrapperPid)
            appPid       = $appId
            appStart     = $appStart
            appImage     = $appImage
        }
        Set-Content -Path (Join-Path $RunDir "$Name.json") -Value ($rec | ConvertTo-Json) -Encoding ascii
    } catch {
        return $null
    }
}

function Read-ProcRecord([string]$RunDir, [string]$Name) {
    try {
        $file = Join-Path $RunDir "$Name.json"
        if (-not (Test-Path $file)) { return $null }
        $raw = Get-Content -Path $file -Raw -ErrorAction Stop
        if (-not $raw) { return $null }
        return ($raw | ConvertFrom-Json)
    } catch {
        return $null
    }
}

# True when ProcessId is a cmd.exe whose command line carries <RunDir>\<Name>.log
# (the redirect start-public gives every wrapper), so a reused pid is never mistaken for it.
function Test-WrapperPid([string]$RunDir, [string]$Name, [int]$ProcessId) {
    try {
        if ($ProcessId -le 0) { return $false }
        $cim = Get-CimInstance Win32_Process -Filter "ProcessId=$ProcessId" -ErrorAction SilentlyContinue
        if (-not $cim) { return $false }
        if ($cim.Name -ne 'cmd.exe') { return $false }
        if (-not $cim.CommandLine) { return $false }
        $log = Join-Path $RunDir "$Name.log"
        return ($cim.CommandLine.IndexOf($log, [StringComparison]::OrdinalIgnoreCase) -ge 0)
    } catch {
        return $false
    }
}

# Pid-file wrapper pid (first line) or $null.
function Read-WrapperPidFile([string]$RunDir, [string]$Name) {
    try {
        $pidFile = Join-Path $RunDir "$Name.pid"
        if (-not (Test-Path $pidFile)) { return $null }
        $line = Get-Content $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1
        $id = 0
        if ($line -and [int]::TryParse(([string]$line).Trim(), [ref]$id) -and $id -gt 0) { return $id }
        return $null
    } catch {
        return $null
    }
}

# Spec 5.3: json with appPid -> alive only when that pid exists with the same start time.
# The json only counts while it belongs to the current pid file (its wrapperPid equals the pid file's pid);
# a stale json left by an earlier run is ignored. Otherwise (legacy / appPid null / stale json)
# -> pid file's process must be our cmd wrapper.
function Test-ServiceAlive([string]$RunDir, [string]$Name) {
    try {
        $rec = Read-ProcRecord $RunDir $Name
        $wp = Read-WrapperPidFile $RunDir $Name
        # A bad json value (non-numeric pid/start) only voids the json branch: fall back to the pid file.
        $jsonAlive = $null
        try {
            if ($rec -and $null -ne $rec.appPid -and $null -ne $rec.appStart -and
                $null -ne $wp -and $null -ne $rec.wrapperPid -and ([int]$rec.wrapperPid) -eq $wp) {
                $ticks = Get-ProcStartTicks ([int]$rec.appPid)
                $jsonAlive = (($null -ne $ticks) -and ($ticks -eq [long]$rec.appStart))
            }
        } catch {
            $jsonAlive = $null
        }
        if ($null -ne $jsonAlive) { return $jsonAlive }
        if ($null -eq $wp) { return $false }
        return (Test-WrapperPid $RunDir $Name $wp)
    } catch {
        return $false
    }
}

# Pure. The newest java.exe that is a direct child of the worker's cmd wrapper and runs the worker
# profile from $JarPath (start-public runs: cmd /c "java ... -jar <jar> --spring.profiles.active=worker").
# Other JVMs (worktree test runs, a previous worker still running an older jar) never match.
function Select-WorkerJvm($Processes, [int]$WrapperPid, [string]$JarPath) {
    if (-not $JarPath) { return $null }
    $best = $null
    foreach ($p in @($Processes)) {
        if (-not $p) { continue }
        if ($p.Name -ne 'java.exe') { continue }
        if ($null -eq $p.ParentProcessId -or ([int]$p.ParentProcessId) -ne $WrapperPid) { continue }
        $cl = [string]$p.CommandLine
        if (-not $cl) { continue }
        if ($cl.IndexOf($JarPath, [StringComparison]::OrdinalIgnoreCase) -lt 0) { continue }
        if ($cl.IndexOf('--spring.profiles.active=worker', [StringComparison]::OrdinalIgnoreCase) -lt 0) { continue }
        if ($null -eq $best) { $best = $p; continue }
        $pc = if ($p.CreationDate) { [datetime]$p.CreationDate } else { [datetime]::MinValue }
        $bc = if ($best.CreationDate) { [datetime]$best.CreationDate } else { [datetime]::MinValue }
        if ($pc -gt $bc) { $best = $p }
    }
    if ($null -eq $best) { return $null }
    return [int]$best.ProcessId
}

# ---- jar run files (spec docs/superpowers/specs/2026-11-28-live-run-jar-design.md) ----------------

# Pure. Name of the jar copy that start-public runs: <prefix>-<sha7>.jar for a clean tree (reused while
# it exists), <prefix>-<sha7>-<tag>-<yyyyMMddHHmmss>.jar otherwise: tag 'dirty' = the tree has uncommitted
# changes (always rebuilt), 'rebuild' = forced rebuild of a commit whose copy may still be running
# (a running jar is never overwritten).
function Get-JarName([string]$Prefix, [string]$Sha, [string]$Tag, [datetime]$Now) {
    $short = $Sha
    if ($short.Length -gt 7) { $short = $short.Substring(0, 7) }
    if ($Tag) { return "$Prefix-$short-$Tag-$($Now.ToString('yyyyMMddHHmmss')).jar" }
    return "$Prefix-$short.jar"
}

# Pure. The boot jar a bootJar run just produced: the only *.jar (not *-plain.jar) written at/after
# $NotBefore. Zero or several candidates -> $null (the caller fails the service instead of guessing).
function Select-BootJar($Files, [datetime]$NotBefore) {
    $hits = @()
    foreach ($f in @($Files)) {
        if (-not $f) { continue }
        $n = [string]$f.Name
        if (-not $n.EndsWith('.jar', [StringComparison]::OrdinalIgnoreCase)) { continue }
        if ($n.EndsWith('-plain.jar', [StringComparison]::OrdinalIgnoreCase)) { continue }
        if (([datetime]$f.LastWriteTime) -lt $NotBefore) { continue }
        $hits += $f
    }
    if ($hits.Count -ne 1) { return $null }
    return [string]$hits[0].FullName
}

# Pure. Full paths of <prefix>-*<extension> copies to delete: everything except the $Keep newest
# (LastWriteTime) and the ones in $InUse (paths a running process has as its image / on its command line).
# Only names that END with the extension count, so '<name>.exe.part' leftovers are never touched.
function Select-FilesToPrune($Files, [string]$Prefix, [string]$Extension, [int]$Keep, [string[]]$InUse) {
    $mine = @(@($Files) | Where-Object {
            $_ -and ([string]$_.Name).StartsWith("$Prefix-", [StringComparison]::OrdinalIgnoreCase) -and
            ([string]$_.Name).EndsWith($Extension, [StringComparison]::OrdinalIgnoreCase)
        } | Sort-Object { [datetime]$_.LastWriteTime } -Descending)
    $out = @()
    for ($i = $Keep; $i -lt $mine.Count; $i++) {
        $path = [string]$mine[$i].FullName
        $used = $false
        foreach ($u in @($InUse)) { if ($u -and [string]::Equals($u, $path, [StringComparison]::OrdinalIgnoreCase)) { $used = $true } }
        if (-not $used) { $out += $path }
    }
    return $out
}

# Pure. Jar flavour of Select-FilesToPrune.
function Select-JarsToPrune($Files, [string]$Prefix, [int]$Keep, [string[]]$InUse) {
    return (Select-FilesToPrune $Files $Prefix '.jar' $Keep $InUse)
}

# Pure. Jar paths of $JarDir that appear on running java.exe command lines (kept by the pruning).
function Select-JarsInUse($Processes, [string]$JarDir) {
    $out = @()
    foreach ($p in @($Processes)) {
        if (-not $p -or $p.Name -ne 'java.exe') { continue }
        $cl = [string]$p.CommandLine
        if (-not $cl) { continue }
        foreach ($m in [regex]::Matches($cl, '[^\s"]+\.jar', 'IgnoreCase')) {
            $path = $m.Value
            if ([System.IO.Path]::GetDirectoryName($path) -and
                [string]::Equals([System.IO.Path]::GetDirectoryName($path).TrimEnd('\'), $JarDir.TrimEnd('\'), [StringComparison]::OrdinalIgnoreCase)) {
                $out += $path
            }
        }
    }
    return $out
}

# ---- native exe run files (worker-rs; spec 2026-11-28-rust-worker-skeleton-design.md section 10) ----

# Pure. Name of the exe copy start-public runs: <prefix>-<sha7>.exe for a clean tree, otherwise
# <prefix>-<sha7>-<tag>-<yyyyMMddHHmmss>.exe (same rules as Get-JarName).
function Get-ExeName([string]$Prefix, [string]$Sha, [string]$Tag, [datetime]$Now) {
    $short = $Sha
    if ($short.Length -gt 7) { $short = $short.Substring(0, 7) }
    if ($Tag) { return "$Prefix-$short-$Tag-$($Now.ToString('yyyyMMddHHmmss')).exe" }
    return "$Prefix-$short.exe"
}

# Pure. The newest direct child of the cmd wrapper whose image is $ExePath (ExecutablePath, or the
# command line when the image path is not readable). Other children (conhost.exe) and other copies
# of the exe never match. $null when none.
function Select-NativeApp($Processes, [int]$WrapperPid, [string]$ExePath) {
    if (-not $ExePath) { return $null }
    $best = $null
    foreach ($p in @($Processes)) {
        if (-not $p) { continue }
        if ($null -eq $p.ParentProcessId -or ([int]$p.ParentProcessId) -ne $WrapperPid) { continue }
        $where = [string]$p.ExecutablePath
        if (-not $where) { $where = [string]$p.CommandLine }
        if (-not $where) { continue }
        if ($where.IndexOf($ExePath, [StringComparison]::OrdinalIgnoreCase) -lt 0) { continue }
        if ($null -eq $best) { $best = $p; continue }
        $pc = if ($p.CreationDate) { [datetime]$p.CreationDate } else { [datetime]::MinValue }
        $bc = if ($best.CreationDate) { [datetime]$best.CreationDate } else { [datetime]::MinValue }
        if ($pc -gt $bc) { $best = $p }
    }
    if ($null -eq $best) { return $null }
    return [int]$best.ProcessId
}

# Pure. Image paths of the processes that run directly from $BinDir (kept by the pruning).
function Select-ExesInUse($Processes, [string]$BinDir) {
    $out = @()
    if (-not $BinDir) { return $out }
    foreach ($p in @($Processes)) {
        if (-not $p) { continue }
        $path = [string]$p.ExecutablePath
        if (-not $path) { continue }
        $dir = [System.IO.Path]::GetDirectoryName($path)
        if ($dir -and [string]::Equals($dir.TrimEnd('\'), $BinDir.TrimEnd('\'), [StringComparison]::OrdinalIgnoreCase)) {
            $out += $path
        }
    }
    return $out
}

# Pure. The WORKER_ID start-public gives a worker: $Value, or $Default when it is unset or empty.
function Get-EffectiveWorkerId([string]$Value, [string]$Default) {
    if ([string]::IsNullOrEmpty($Value)) { return $Default }
    return $Value
}

# Pure. The id both workers would use, or $null when they differ. Effective ids: WORKER_RS_ID
# (default win-rs-worker-1) for worker-rs and WORKER_ID (default win-worker-1) for the Java
# worker, compared trimmed and case-insensitively. Equal ids would let worker-rs's startup
# notice requeue the Java worker's tasks and share its dead-letter and MCP files.
function Find-WorkerIdCollision([string]$RsId, [string]$JavaId) {
    try {
        $rs = (Get-EffectiveWorkerId $RsId 'win-rs-worker-1').Trim()
        $java = (Get-EffectiveWorkerId $JavaId 'win-worker-1').Trim()
        if ([string]::Equals($rs, $java, [StringComparison]::OrdinalIgnoreCase)) { return $rs }
    } catch { }
    return $null
}

# Pure (reads two file names). True when stop-public should skip $Name without a line: only for
# the opt-in native services (worker-rs, usage-rs), only when it was not asked for by name (-Only),
# and only when neither .run\<name>.pid nor .run\<name>.json exists - so a stack that never enabled
# them prints nothing new.
function Test-QuietSkip([string]$RunDir, [string]$Name, [bool]$Explicit) {
    try {
        if (@('worker-rs', 'usage-rs') -notcontains $Name -or $Explicit) { return $false }
        if (Test-Path -LiteralPath (Join-Path $RunDir "$Name.pid")) { return $false }
        if (Test-Path -LiteralPath (Join-Path $RunDir "$Name.json")) { return $false }
        return $true
    } catch { return $false }
}

# Pure. Why start-public must not start usage-rs, or $null. usage-rs has no compiled default DB
# password (unlike the API, which falls back to application.yml), so a missing or blank
# SPRING_DATASOURCE_PASSWORD stops it here with a message that names the variable, never a value.
function Get-UsageRsBlocker([string]$DbPassword) {
    if ([string]::IsNullOrWhiteSpace($DbPassword)) {
        return 'SPRING_DATASOURCE_PASSWORD is not set - usage-rs has no default DB password (set it in public.env)'
    }
    return $null
}

# ---- periodic job owners (spec 2026-12-22-rust-worker-periodic-jobs-design.md sections 6.2 / 6.3) ----
# Arrays come out unrolled from a function: wrap calls in @(...).

# Pure. The five jobs in their fixed order: WORKER_RS_JOBS name -> the switches that turn the job off
# (the *_ENABLED flag both workers honour, and for the daily jobs the cron variable where '-' means off).
function Get-WorkerJobTable {
    return [ordered]@{
        RECONCILE          = @{ Flag = 'DEPLOY_RECONCILE_ENABLED'; Cron = $null }
        DOCKER_GC          = @{ Flag = 'DEPLOY_GC_ENABLED'; Cron = $null }
        USAGE              = @{ Flag = 'USAGE_COLLECT_ENABLED'; Cron = $null }
        WORKTREE_CLEANUP   = @{ Flag = 'WORKTREE_CLEANUP_ENABLED'; Cron = 'WORKTREE_CLEANUP_CRON' }
        REPO_CACHE_CLEANUP = @{ Flag = 'REPO_CACHE_CLEANUP_ENABLED'; Cron = 'REPO_CACHE_CLEANUP_CRON' }
    }
}

# Pure. Every variable that can switch a job off (the caller reads them for Get-UnownedJobs).
function Get-JobSwitchNames {
    foreach ($entry in (Get-WorkerJobTable).Values) {
        $entry.Flag
        if ($entry.Cron) { $entry.Cron }
    }
}

# Pure. Which jobs worker-rs gets from WORKER_RS_JOBS (names trimmed, any case, like the Rust worker;
# fixed order) and which names are unknown. Unless WORKER_RS_ENABLED is 'true' - the same test that
# gates the worker-rs start - Jobs is empty.
function Resolve-WorkerJobs([string]$List, [string]$RsEnabled) {
    $table = Get-WorkerJobTable
    $named = @{}
    $unknown = @()
    foreach ($part in ([string]$List -split ',')) {
        $name = $part.Trim()
        if (-not $name) { continue }
        if (@($table.Keys) -contains $name) { $named[$name.ToUpperInvariant()] = $true }
        else { $unknown += $name }
    }
    $jobs = @()
    if ($RsEnabled -eq 'true') { $jobs = @($table.Keys | Where-Object { $named.ContainsKey($_) }) }
    return @{ Jobs = [string[]]$jobs; Unknown = [string[]]$unknown }
}

# Pure. Extra environment of the Java worker: the jobs given to worker-rs are switched off.
function Get-JavaJobEnv([string[]]$Jobs) {
    $table = Get-WorkerJobTable
    $vars = @{}
    foreach ($job in @($Jobs)) {
        if ($job) { $vars[$table[$job].Flag] = 'false' }
    }
    return $vars
}

# Pure. $Jobs without those the operator switched off himself ($Flags: variable name -> value).
# The off values are the ones both workers take as false; empty means on.
function Select-EnabledJobs([string[]]$Jobs, [hashtable]$Flags) {
    $table = Get-WorkerJobTable
    foreach ($job in @($Jobs)) {
        if (-not $job) { continue }
        $entry = $table[$job]
        if (@('false', 'off', 'no', '0') -contains ([string]$Flags[$entry.Flag]).Trim()) { continue }
        if ($entry.Cron -and ([string]$Flags[$entry.Cron]).Trim() -eq '-') { continue }
        $job
    }
}

# Pure. WORKER_JAVA_ENABLED: only 'false' (trimmed, any case) keeps the Java worker from starting.
function Test-JavaWorkerOff([string]$Value) {
    return (([string]$Value).Trim() -eq 'false')
}

# Pure. Jobs nobody on this PC runs: only possible while the Java worker is switched off.
# $Jobs = what worker-rs gets; jobs the operator switched off do not count.
function Get-UnownedJobs([string[]]$Jobs, [string]$JavaEnabled, [hashtable]$Flags) {
    if (-not (Test-JavaWorkerOff $JavaEnabled)) { return }
    $rest = @((Get-WorkerJobTable).Keys | Where-Object { @($Jobs) -notcontains $_ })
    Select-EnabledJobs $rest $Flags
}

# <RunDir>\<Name>.jobs: the job list the service was last started with. $true when written. On failure
# the old record is removed if possible (a wrong one would mislead later runs) and $false is answered.
# Never throws.
function Write-JobsRecord([string]$RunDir, [string]$Name, [string[]]$Jobs) {
    $file = $null
    try {
        $file = Join-Path $RunDir "$Name.jobs"
        Set-Content -LiteralPath $file -Value (@($Jobs) -join ',') -Encoding ascii -ErrorAction Stop
        return $true
    } catch {
        try { Remove-Item -LiteralPath $file -Force -ErrorAction Stop } catch { }
        return $false
    }
}

# The recorded list; no (or unreadable) record reads as an empty list. Wrap calls in @(...).
function Read-JobsRecord([string]$RunDir, [string]$Name) {
    try {
        $line = Get-Content -LiteralPath (Join-Path $RunDir "$Name.jobs") -ErrorAction Stop | Select-Object -First 1
        ([string]$line) -split ',' | ForEach-Object { $_.Trim() } | Where-Object { $_ }
    } catch { }
}

# True when the recorded list differs from $Jobs. A service started before this record existed only
# counts as stale once a list is set.
function Test-JobsRecordStale([string]$RunDir, [string]$Name, [string[]]$Jobs) {
    return ((@(Read-JobsRecord $RunDir $Name) -join ',') -ne (@($Jobs) -join ','))
}

# Pure. The listed jobs worker-rs can be counted on for: all of $Jobs when it is about to be started,
# but while it is running only those it was started with ($Recorded), since this run does not restart it.
function Get-OwnedRsJobs([string[]]$Jobs, [bool]$RsRunning, [string[]]$Recorded) {
    foreach ($job in @($Jobs)) {
        if ($job -and (-not $RsRunning -or @($Recorded) -contains $job)) { $job }
    }
}

# Spec 5.2: the process that really does the work, or $null.
# $Root: the app's folder; for 'worker' it is the jar path, for 'worker-rs' / 'usage-rs' the exe path that start-public ran.
function Find-AppPid([string]$Name, [int]$WrapperPid, [string]$Root) {
    try {
        switch ($Name) {
            { $_ -in @('api', 'auth', 'front') } {
                $port = @{ api = 8090; auth = 9000; front = 3001 }[$Name]
                $owner = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue |
                    Select-Object -ExpandProperty OwningProcess -Unique | Select-Object -First 1
                if ($owner) { return [int]$owner }
                return $null
            }
            'worker' {
                $kids = Get-CimInstance Win32_Process -Filter "ParentProcessId=$WrapperPid" -ErrorAction SilentlyContinue
                return (Select-WorkerJvm $kids $WrapperPid $Root)
            }
            { $_ -in @('worker-rs', 'usage-rs') } {
                $kids = Get-CimInstance Win32_Process -Filter "ParentProcessId=$WrapperPid" -ErrorAction SilentlyContinue
                return (Select-NativeApp $kids $WrapperPid $Root)
            }
            'interview' {
                $node = Get-CimInstance Win32_Process -Filter "ParentProcessId=$WrapperPid" -ErrorAction SilentlyContinue |
                    Where-Object { $_.Name -eq 'node.exe' } | Sort-Object CreationDate -Descending | Select-Object -First 1
                if ($node) { return [int]$node.ProcessId }
                return $null
            }
            default { return $null }
        }
    } catch {
        return $null
    }
}

# The only place that runs taskkill (tests replace this function to simulate a failing kill).
# taskkill writes to stderr when the target is already gone or access is denied; under the
# caller's $ErrorActionPreference = 'Stop' that would throw, so it is relaxed here.
function Invoke-TaskKill([int]$ProcessId) {
    $ErrorActionPreference = 'Continue'
    try { & taskkill.exe /PID $ProcessId /T /F *> $null } catch { }
}

# Kills the process tree and answers $true only when the target is no longer running
# (waits up to ~3s for it to disappear). Never throws; refuses pid <= 4 and our own pid.
function Stop-ProcTree([int]$ProcessId) {
    try {
        if ($ProcessId -le 4 -or $ProcessId -eq $PID) { return $false }
        if (-not (Get-Process -Id $ProcessId -ErrorAction SilentlyContinue)) { return $true }
        Invoke-TaskKill $ProcessId
        $deadline = (Get-Date).AddSeconds(3)
        while ((Get-Date) -lt $deadline) {
            if (-not (Get-Process -Id $ProcessId -ErrorAction SilentlyContinue)) { return $true }
            Start-Sleep -Milliseconds 100
        }
        return (-not (Get-Process -Id $ProcessId -ErrorAction SilentlyContinue))
    } catch {
        return $false
    }
}

# Spec 5.4 steps 1-3. Returns the output lines:
#   "[stop] name (wrapper X, app Y)"  what matched was killed (only the parts that matched are shown)
#   "[gone] name"                     nothing of ours was running
#   "[fail] name (... still running)" a kill did not take; pid file and json are KEPT so a rerun can retry
#  1) json with appPid whose start time matches -> kill the app tree
#  2) pid-file wrapper that is our cmd (Test-WrapperPid) -> kill the wrapper tree; otherwise leave it
#  3) remove the pid file and json (only when nothing we meant to kill is still alive)
# Steps 1 and 2 are independent: a failure in one never skips the other or the reporting.
# Java services: start-public runs java -jar directly, so the JVM is the wrapper's child (cmd -> java).
# Killing the JVM (step 1) makes the wrapper exit by itself; killing the wrapper tree (step 2) reaches
# the JVM too. (Before 2026-11-28 they ran under gradlew bootRun --no-daemon: cmd -> gradle client ->
# single-use daemon -> java; killing either end still stopped the whole chain.)
function Stop-ServiceRecord([string]$RunDir, [string]$Name) {
    $rec = $null; $wrapperId = $null; $appId = $null
    $wrapperMatched = $false; $appMatched = $false
    $appStopped = $true; $wrapperStopped = $true

    # Decide what is ours before killing anything (the wrapper exits by itself once its child dies).
    try {
        $rec = Read-ProcRecord $RunDir $Name
        $wrapperId = Read-WrapperPidFile $RunDir $Name
        # A bad json value only means "app not matched"; the wrapper step below still runs.
        try {
            if ($rec -and $null -ne $rec.appPid -and $null -ne $rec.appStart) {
                $ticks = Get-ProcStartTicks ([int]$rec.appPid)
                if (($null -ne $ticks) -and ($ticks -eq [long]$rec.appStart)) { $appMatched = $true; $appId = [int]$rec.appPid }
            }
        } catch { $appMatched = $false; $appId = $null }
        if ($null -ne $wrapperId -and (Test-WrapperPid $RunDir $Name $wrapperId)) { $wrapperMatched = $true }
    } catch { }

    if ($appMatched) {
        try { $appStopped = [bool](Stop-ProcTree $appId) } catch { $appStopped = $false }
    }
    if ($wrapperMatched) {
        try {
            if (Get-Process -Id $wrapperId -ErrorAction SilentlyContinue) {
                # still running: confirm it is still our wrapper (not a reused pid) before killing
                if (Test-WrapperPid $RunDir $Name $wrapperId) { $wrapperStopped = [bool](Stop-ProcTree $wrapperId) }
            }
        } catch { $wrapperStopped = $false }
    }

    $parts = @()
    if ($wrapperMatched) { $parts += "wrapper $wrapperId" }
    if ($appMatched) { $parts += "app $appId" }
    if ($appStopped -and $wrapperStopped) {
        Remove-Item (Join-Path $RunDir "$Name.pid") -Force -ErrorAction SilentlyContinue
        Remove-Item (Join-Path $RunDir "$Name.json") -Force -ErrorAction SilentlyContinue
        if ($parts.Count -gt 0) { return @("[stop] $Name ($($parts -join ', '))") }
        return @("[gone] $Name")
    }
    $left = @()
    if (-not $wrapperStopped) { $left += "wrapper $wrapperId" }
    if (-not $appStopped) { $left += "app $appId" }
    return @("[fail] $Name ($($left -join ', ') still running; kept $Name.pid/.json)")
}

# Pure. claude.exe processes running the stack's claude CLI whose parent is gone, or started
# after them (pid reuse). Listed only, never killed (spec 5.5).
function Select-OrphanClaude($Processes, [string]$ClaudeExe) {
    $all = @($Processes)
    $byId = @{}
    foreach ($p in $all) { if ($p) { $byId[[int]$p.ProcessId] = $p } }
    $result = @()
    foreach ($p in $all) {
        if (-not $p) { continue }
        if ($p.Name -ne 'claude.exe') { continue }
        if (-not $p.ExecutablePath -or -not [string]::Equals([string]$p.ExecutablePath, $ClaudeExe, [StringComparison]::OrdinalIgnoreCase)) { continue }
        $parent = $byId[[int]$p.ParentProcessId]
        if ($null -eq $parent -or ([datetime]$parent.CreationDate) -gt ([datetime]$p.CreationDate)) { $result += $p }
    }
    return $result
}
