param(
    [int]$Port = 8788,
    [switch]$NoBrowser,
    [switch]$Restart
)

# 兼容 Windows PowerShell 5.1 与 PowerShell 7；桌面快捷方式默认隐藏窗口运行，失败通过弹窗提示
$ErrorActionPreference = 'Stop'
$studioRoot = Split-Path -Parent $PSScriptRoot
$oldRoot = 'E:\0\考研\智能体工作空间\考研真题系统'
$logDir = Join-Path $studioRoot 'runtime\logs'
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$launcherLog = Join-Path $logDir 'launcher.log'

function Write-Log([string]$msg) {
    $line = "[{0}] {1}" -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $msg
    Add-Content -LiteralPath $launcherLog -Value $line -Encoding UTF8 -ErrorAction SilentlyContinue
    Write-Host $line
}

function Show-Fatal([string]$msg) {
    Write-Log ("ERROR: " + $msg)
    try {
        # 用带 20 秒自动关闭的 Popup，避免隐藏窗口下模态 MessageBox 无人点击导致脚本永久挂起
        $wsh = New-Object -ComObject WScript.Shell
        [void]$wsh.Popup(($msg + "`n`n详细日志：`n" + $launcherLog), 20, "考研书斋启动失败", 48)
    } catch {
        Write-Host ("考研书斋启动失败：" + $msg)
    }
}

function Test-BackendReady {
    param([int]$P)
    try {
        $req = [System.Net.WebRequest]::Create("http://127.0.0.1:$P/api/auth/me")
        $req.Method = 'GET'
        $req.Timeout = 2500
        $resp = $req.GetResponse()
        $code = [int]$resp.StatusCode
        $resp.Close()
        return ($code -eq 200)
    } catch [System.Net.WebException] {
        $resp = $_.Exception.Response
        if ($null -ne $resp) {
            $code = [int]$resp.StatusCode
            $resp.Close()
            # 401/403 说明 HTTP 服务已活着且开启了鉴权，同样视为就绪
            return ($code -eq 401 -or $code -eq 403)
        }
        return $false
    } catch {
        return $false
    }
}

# 防止双击重复并发启动：若已有另一个启动器在跑，直接等它就绪后开页面
$mutexCreated = $false
$mutex = New-Object System.Threading.Mutex($false, "Local\KaoYanStudioLauncher-$Port", [ref]$mutexCreated)
$hasLock = $false
try { $hasLock = $mutex.WaitOne(0) } catch {}

try {
    # 1. 注入环境变量（绝不打印明文）
    if (-not $env:KAOYAN_DB_PASSWORD) { $env:KAOYAN_DB_PASSWORD = [Environment]::GetEnvironmentVariable('KAOYAN_DB_PASSWORD', 'User') }
    if (-not $env:KAOYAN_DB_PASSWORD) { $env:KAOYAN_DB_PASSWORD = [Environment]::GetEnvironmentVariable('KAOYAN_DB_PASSWORD', 'Machine') }
    if (-not $env:KAOYAN_OWNER_PASSWORD) { $env:KAOYAN_OWNER_PASSWORD = [Environment]::GetEnvironmentVariable('KAOYAN_OWNER_PASSWORD', 'User') }
    if (-not $env:KAOYAN_DB_PASSWORD) { throw "未找到 KAOYAN_DB_PASSWORD 环境变量（进程/用户/机器级均无），无法连接数据库。" }

    # 2. 确保 MySQL 在跑
    $mysqlSvc = Get-Service -Name 'MySQL80' -ErrorAction SilentlyContinue
    if ($mysqlSvc -and $mysqlSvc.Status -ne 'Running') {
        Write-Log "MySQL80 服务未运行（$($mysqlSvc.Status)），尝试启动…"
        try {
            Start-Service -Name 'MySQL80' -ErrorAction Stop
            for ($i = 0; $i -lt 30; $i++) {
                Start-Sleep -Seconds 1
                $mysqlSvc.Refresh()
                if ($mysqlSvc.Status -eq 'Running') { break }
            }
        } catch {
            throw "MySQL80 服务启动失败（可能需要管理员权限）：$($_.Exception.Message)"
        }
    }
    if ($mysqlSvc -and $mysqlSvc.Status -ne 'Running') { throw "MySQL80 服务当前状态为 $($mysqlSvc.Status)，未能启动。" }

    # 3. 已健康运行且未要求强制重启时，直接复用（秒开）
    if (-not $Restart -and (Test-BackendReady -P $Port)) {
        Write-Log "后端 $Port 已在健康运行，直接打开页面（不重复启动）。"
        if (-not $NoBrowser) { Start-Process "http://127.0.0.1:$Port/" }
        exit 0
    }

    # 4. 启动后端（调用工程内标准脚本，仅重启 kaoyan-studio-backend 进程，不动旧系统）
    $jar = Join-Path $studioRoot 'backend\build\kaoyan-studio-backend-exec.jar'
    if (-not (Test-Path -LiteralPath $jar)) {
        Write-Log "后端 jar 不存在，尝试 Maven 打包…"
        $env:JAVA_HOME = Join-Path $oldRoot 'java\jdk-21'
        $repo = ((Join-Path $oldRoot 'backend\.m2repo') -replace '\\', '/')
        $env:MAVEN_OPTS = "-Daether.syncContext.named.factory=noop -Dmaven.repo.local=$repo -Dfile.encoding=UTF-8"
        $mvn = Join-Path $oldRoot 'maven\bin\mvn.cmd'
        Push-Location (Join-Path $studioRoot 'backend')
        try { & $mvn -q -DskipTests package; if ($LASTEXITCODE -ne 0) { throw "Maven 打包失败（exit $LASTEXITCODE）" } }
        finally { Pop-Location }
    }
    if (-not (Test-Path -LiteralPath $jar)) { throw "打包后仍未找到后端 jar：$jar" }

    Write-Log "调用 start-backend.ps1 启动后端端口 $Port…"
    $startScript = Join-Path $PSScriptRoot 'start-backend.ps1'
    # 用子进程执行 start-backend.ps1，避免脚本内部 exit/参数差异影响主流程，同时保证环境变量完整传递
    $psExe = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
    & $psExe -NoProfile -ExecutionPolicy Bypass -File $startScript -Port $Port
    if ($LASTEXITCODE -ne 0) {
        throw "start-backend.ps1 启动进程失败（退出码 $LASTEXITCODE），请查看 $logDir\backend-$Port.err.log"
    }

    # 5. 轮询等待就绪（最多 60 秒）
    $ready = $false
    for ($i = 0; $i -lt 60; $i++) {
        Start-Sleep -Milliseconds 1000
        if (Test-BackendReady -P $Port) { $ready = $true; Write-Log "后端就绪（耗时约 $($i + 1) 秒）。"; break }
    }
    if (-not $ready) {
        $errLog = Join-Path $logDir "backend-$Port.err.log"
        $outLog = Join-Path $logDir "backend-$Port.out.log"
        $tail = ''
        if (Test-Path -LiteralPath $outLog) { $tail = (Get-Content -LiteralPath $outLog -Tail 8 -ErrorAction SilentlyContinue) -join "`n" }
        throw "等待 60 秒后后端仍未就绪。`n`n最近日志：`n$tail`n`n（完整日志见 $errLog / $outLog）"
    }

    # 6. 打开浏览器
    if (-not $NoBrowser) {
        Start-Process "http://127.0.0.1:$Port/"
        Write-Log "已在默认浏览器打开 http://127.0.0.1:$Port/"
    }
    exit 0
} catch {
    Show-Fatal $_.Exception.Message
    exit 1
} finally {
    if ($hasLock) { try { $mutex.ReleaseMutex() } catch {} }
    $mutex.Dispose()
}
