param(
    [string]$OutputDir = '',
    [string]$Database = 'kaoyan',
    [string]$MysqlBinDir = 'C:\Program Files\MySQL\MySQL Server 8.0\bin',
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

$mutex = New-Object System.Threading.Mutex($false, 'Global\KaoyanMySQLBackup')
$locked = $false
$exitCode = 0
$partFile = $null

try {
    try { $locked = $mutex.WaitOne(0) } catch [System.Threading.AbandonedMutexException] { $locked = $true }
    if (-not $locked) {
        Write-BackupLog 'SKIP another backup is running'
        $exitCode = 2
    } else {
        $password = [Environment]::GetEnvironmentVariable('KAOYAN_DB_PASSWORD', 'Process')
        if ([string]::IsNullOrWhiteSpace($password)) { $password = [Environment]::GetEnvironmentVariable('KAOYAN_DB_PASSWORD', 'User') }
        if ([string]::IsNullOrWhiteSpace($password)) { $password = [Environment]::GetEnvironmentVariable('KAOYAN_DB_PASSWORD', 'Machine') }
        if ([string]::IsNullOrWhiteSpace($password)) { throw 'KAOYAN_DB_PASSWORD is not configured' }
        $env:MYSQL_PWD = $password

        $stamp = Get-Date -Format 'yyyy-MM-dd-HHmmss'
        $targetFile = Join-Path $OutputDir ("{0}-{1}.sql" -f $Database, $stamp)
        $partFile = "$targetFile.part"
        $dumpExe = Join-Path $MysqlBinDir 'mysqldump.exe'

        $dumpArgs = @(
            '--host=127.0.0.1', '--port=3306', '--user=kaoyan',
            '--single-transaction', '--quick', '--skip-lock-tables', '--no-tablespaces',
            '--routines', '--events', '--triggers', '--set-gtid-purged=OFF', '--hex-blob',
            '--default-character-set=utf8mb4', "--result-file=$partFile", $Database
        )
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
                Write-BackupLog ("PRUNE {0}" -f $f.Name)
            }
        }
        $saved = Get-Item -LiteralPath $targetFile
        Write-BackupLog ("OK file={0} bytes={1}" -f $targetFile, $saved.Length)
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
