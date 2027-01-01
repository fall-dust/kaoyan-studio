param(
    [string]$OutputDir = '',
    [string]$Database = 'kaoyan',
    [string]$MysqlBinDir = 'C:\Program Files\MySQL\MySQL Server 8.0\bin',
    [string]$HostName = '127.0.0.1',
    [int]$Port = 3306,
    [string]$UserName = 'kaoyan',
    [switch]$AllowEmptyPassword,
    [switch]$RecordBinlogPosition,
    [int]$KeepDaily = 14,
    [int]$KeepWeekly = 8
)

$ErrorActionPreference = 'Stop'
if ([string]::IsNullOrWhiteSpace($OutputDir)) {
    $workspaceRoot = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
    $OutputDir = Join-Path $workspaceRoot '数据备份\自动备份'
}
New-Item -ItemType Directory -Path $OutputDir -Force | Out-Null
$logFile = Join-Path $OutputDir 'backup.log'

function Write-BackupLog([string]$Message) {
    $line = (Get-Date -Format 'yyyy-MM-dd HH:mm:ss') + ' ' + $Message
    Add-Content -LiteralPath $logFile -Value $line -Encoding UTF8
    Write-Output $line
}

$mutexName = ('Global\KaoyanMySQLBackup-{0}-{1}' -f $Port, $Database)
$mutex = New-Object System.Threading.Mutex($false, $mutexName)
$locked = $false
$exitCode = 0
$partFile = $null

try {
    try { $locked = $mutex.WaitOne(0) } catch [System.Threading.AbandonedMutexException] { $locked = $true }
    if (-not $locked) {
        Write-BackupLog 'SKIP another backup is running'
        $exitCode = 2
    } else {
        $password = [Environment]::GetEnvironmentVariable('KAOYAN_DB_' + 'PASSWORD', 'Process')
        # -AllowEmptyPassword means sandbox target: never fall back to User/Machine persisted password
        if (-not $AllowEmptyPassword) {
            if ($null -eq $password -or $password -eq '') { $password = [Environment]::GetEnvironmentVariable('KAOYAN_DB_' + 'PASSWORD', 'User') }
            if ($null -eq $password -or $password -eq '') { $password = [Environment]::GetEnvironmentVariable('KAOYAN_DB_' + 'PASSWORD', 'Machine') }
        }
        if ([string]::IsNullOrWhiteSpace($password) -and -not $AllowEmptyPassword) { throw 'KAOYAN_DB_PASSWORD is not configured (or pass -AllowEmptyPassword for a passwordless sandbox)' }
        if (-not [string]::IsNullOrWhiteSpace($password)) { $env:MYSQL_PWD = $password }
        else { Remove-Item Env:\MYSQL_PWD -ErrorAction SilentlyContinue }

        $stamp = Get-Date -Format 'yyyy-MM-dd-HHmmss'
        $targetFile = Join-Path $OutputDir ("{0}-{1}.sql" -f $Database, $stamp)
        $partFile = "$targetFile.part"
        $dumpExe = Join-Path $MysqlBinDir 'mysqldump.exe'

        $dumpArgs = @(
            "--host=$HostName", "--port=$Port", "--user=$UserName",
            '--single-transaction', '--quick', '--skip-lock-tables', '--no-tablespaces',
            '--routines', '--events', '--triggers', '--set-gtid-purged=OFF', '--hex-blob',
            '--default-character-set=utf8mb4'
        )
        # --source-data=2 把一致性位点写入 CHANGE REPLICATION SOURCE 注释行，供 PITR 位点起点定位
        if ($RecordBinlogPosition) { $dumpArgs += '--source-data=2' }
        $dumpArgs += "--result-file=$partFile"
        $dumpArgs += $Database
        Write-BackupLog ("START database={0} target={1}" -f $Database, $targetFile)
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $dumpExe
        $psi.Arguments = ($dumpArgs -join ' ')
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        $psi.RedirectStandardError = $true
        $psi.RedirectStandardOutput = $true
        $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8
        $proc = [System.Diagnostics.Process]::Start($psi)
        $errTask = $proc.StandardError.ReadToEndAsync()
        $outTask = $proc.StandardOutput.ReadToEndAsync()
        $proc.WaitForExit()
        $exitCodeDump = $proc.ExitCode
        $errText = $errTask.Result
        $outText = $outTask.Result
        if ($exitCodeDump -ne 0) {
            throw ("mysqldump exit={0}: {1} {2}" -f $exitCodeDump, $errText, $outText)
        }

        $footer = Get-Content -LiteralPath $partFile -Tail 20 -ErrorAction Stop | Out-String
        $item = Get-Item -LiteralPath $partFile
        if ($item.Length -lt 1024 -or $footer -notmatch 'Dump completed on') {
            throw "dump completeness check failed, size=$($item.Length)"
        }
        Move-Item -LiteralPath $partFile -Destination $targetFile -Force
        $partFile = $null

        $savedNow = Get-Item -LiteralPath $targetFile
        # 用 .NET SHA256 直接算哈希：Windows PowerShell 5.1 在 PSModulePath 被其它宿主（如 pwsh 7）污染时
        # 自动加载 Microsoft.PowerShell.Utility 的 Get-FileHash 可能失败，.NET 调用无此依赖。
        $sha = [System.Security.Cryptography.SHA256]::Create()
        try {
            $fs = [System.IO.File]::OpenRead($targetFile)
            try { $hash = ([System.BitConverter]::ToString($sha.ComputeHash($fs)) -replace '-', '').ToLowerInvariant() }
            finally { $fs.Dispose() }
        } finally { $sha.Dispose() }
        $logFileName = ''
        $logPos = $null
        $headText = Get-Content -LiteralPath $targetFile -TotalCount 120 -ErrorAction SilentlyContinue | Out-String
        if ($headText -match "(SOURCE|MASTER)_LOG_FILE='([^']+)'") { $logFileName = $Matches[2] }
        if ($headText -match '(SOURCE|MASTER)_LOG_POS=(\d+)') { $logPos = [long]$Matches[2] }
        $meta = [ordered]@{
            database = $Database
            hostName = $HostName
            port = $Port
            userName = $UserName
            createdAt = (Get-Date).ToString('o')
            file = $targetFile
            bytes = $savedNow.Length
            sha256 = $hash
            sourceLogFile = $logFileName
            sourceLogPos = $logPos
        }
        $metaFile = "$targetFile.meta.json"
        ($meta | ConvertTo-Json) | Set-Content -LiteralPath $metaFile -Encoding UTF8

        $files = @(Get-ChildItem -LiteralPath $OutputDir -Filter ("{0}-*.sql" -f $Database) | Sort-Object LastWriteTime -Descending)
        $keep = @{}
        $dailyLimit = [Math]::Min($KeepDaily, $files.Count)
        for ($i = 0; $i -lt $dailyLimit; $i++) { $keep[$files[$i].FullName] = $true }
        $weeklyCount = 0
        for ($i = $dailyLimit; $i -lt $files.Count -and $weeklyCount -lt $KeepWeekly; $i++) {
            if ($files[$i].LastWriteTime.DayOfWeek -eq [System.DayOfWeek]::Monday) {
                $keep[$files[$i].FullName] = $true
                $weeklyCount++
            }
        }
        foreach ($f in $files) {
            if (-not $keep.ContainsKey($f.FullName)) {
                Remove-Item -LiteralPath $f.FullName -Force
                Remove-Item -LiteralPath ($f.FullName + '.meta.json') -Force -ErrorAction SilentlyContinue
                Write-BackupLog ("PRUNE {0}" -f $f.Name)
            }
        }
        $saved = Get-Item -LiteralPath $targetFile
        Write-BackupLog ("OK file={0} bytes={1} sha256={2} binlog={3}:{4}" -f $targetFile, $saved.Length, $hash, $logFileName, $logPos)
        $exitCode = 0
    }
} catch {
    Write-BackupLog ("ERROR " + $_.Exception.Message)
    $exitCode = 1
} finally {
    if ($partFile -and (Test-Path -LiteralPath $partFile)) { Remove-Item -LiteralPath $partFile -Force -ErrorAction SilentlyContinue }
    Remove-Item Env:\MYSQL_PWD -ErrorAction SilentlyContinue
    if ($locked) { $mutex.ReleaseMutex() }
    $mutex.Dispose()
}
exit $exitCode
