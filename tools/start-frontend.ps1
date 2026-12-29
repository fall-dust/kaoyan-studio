param(
    [int]$Port = 5180,
    [int]$ApiPort = 8788,
    [switch]$Restart
)
$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $PSScriptRoot
$frontendRoot = Join-Path $projectRoot 'frontend'
$workspaceRoot = Split-Path -Parent $projectRoot
$dataRoot = Join-Path $workspaceRoot '运行数据\kaoyan-studio'
$logDir = Join-Path $dataRoot 'logs'
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$pidFile = Join-Path $dataRoot "frontend-$Port.pid"

function Get-FrontendProc {
    param([int]$P)
    $conn = Get-NetTCPConnection -State Listen -LocalPort $P -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $conn) { return $null }
    $proc = Get-CimInstance Win32_Process -Filter "ProcessId=$($conn.OwningProcess)" -ErrorAction SilentlyContinue
    if ($proc -and $proc.CommandLine -like '*vite*preview*') { return $proc }
    return $null
}

function Test-FrontendReady {
    param([int]$P)
    try {
        $r = Invoke-WebRequest -Uri "http://127.0.0.1:$P/" -UseBasicParsing -TimeoutSec 2
        return ($r.StatusCode -eq 200 -and $r.Content -match '<div id="app"')
    } catch { return $false }
}

$existing = Get-FrontendProc -P $Port
if ($existing) {
    if (-not $Restart -and (Test-FrontendReady -P $Port)) {
        Write-Output "Frontend already running PID=$($existing.ProcessId) on http://127.0.0.1:$Port"
        exit 0
    }
    Write-Output "停止已有前端静态服务 PID=$($existing.ProcessId)"
    Stop-Process -Id $existing.ProcessId -Force -ErrorAction SilentlyContinue
    Start-Sleep -Seconds 2
} elseif (Test-Path -LiteralPath $pidFile) {
    Remove-Item -LiteralPath $pidFile -Force -ErrorAction SilentlyContinue
}

$viteBin = Join-Path $frontendRoot 'node_modules\vite\bin\vite.js'
if (-not (Test-Path -LiteralPath $viteBin)) { throw "缺少 Vite：$viteBin（先在 frontend 目录执行 npm install）" }
if (-not (Test-Path -LiteralPath (Join-Path $frontendRoot 'dist\index.html'))) { throw "前端 dist 不存在（先在 frontend 目录执行 npm run build）" }
$nodeCmd = Get-Command node.exe -ErrorAction SilentlyContinue
if (-not $nodeCmd) { $nodeCmd = Get-Command node -ErrorAction SilentlyContinue }
if (-not $nodeCmd) { throw '未找到 node，可执行文件不在 PATH 中' }

$env:KAOYAN_API_TARGET = "http://127.0.0.1:$ApiPort"
$argsList = @("`"$viteBin`"", 'preview', '--host', '127.0.0.1', '--port', "$Port", '--strictPort')
$proc = Start-Process -FilePath $nodeCmd.Source -ArgumentList $argsList `
    -WorkingDirectory $frontendRoot -WindowStyle Hidden `
    -RedirectStandardOutput "$logDir\frontend-$Port.out.log" `
    -RedirectStandardError "$logDir\frontend-$Port.err.log" -PassThru
$proc.Id | Set-Content -LiteralPath $pidFile -Encoding ASCII

$ready = $false
for ($i = 0; $i -lt 25; $i++) {
    Start-Sleep -Milliseconds 800
    if (Test-FrontendReady -P $Port) { $ready = $true; break }
}
if (-not $ready) {
    $err = Join-Path $logDir "frontend-$Port.err.log"
    $tail = if (Test-Path -LiteralPath $err) { (Get-Content -LiteralPath $err -Tail 12 -ErrorAction SilentlyContinue) -join "`n" } else { '' }
    throw "前端静态服务启动超时（端口 $Port）。`n$tail"
}
Write-Output "Started frontend static server PID=$($proc.Id) on http://127.0.0.1:$Port (API -> http://127.0.0.1:$ApiPort)"
