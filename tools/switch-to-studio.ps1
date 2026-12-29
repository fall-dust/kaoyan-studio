# 一键将正式入口切换为新系统 kaoyan-studio：后端 8788 只提供 API，前端独立静态服务 5180
#（旧系统 jar 与旧 48 张无前缀表完全保留，可随时 rollback-to-legacy.ps1 回滚）
$ErrorActionPreference = "Stop"
$workspaceRoot = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$dataRoot = Join-Path $workspaceRoot '运行数据\kaoyan-studio'
$logDir = Join-Path $dataRoot 'logs'
$legacyScript = Join-Path $workspaceRoot '考研真题系统\tools\spring.ps1'
$frontendPort = 5180

Write-Output "[1/3] 停止旧系统（按 kaoyan-backend.jar 精确匹配）..."
& $legacyScript stop
Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -like '*kaoyan-backend.jar*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep -Seconds 2

Write-Output "[2/3] 启动新系统后端 API（端口 8788，只提供 API）..."
& (Join-Path $PSScriptRoot 'start-backend.ps1') -Port 8788
$deadline = (Get-Date).AddSeconds(50)
$backendReady = $false
while ((Get-Date) -lt $deadline) {
    try {
        $r = Invoke-WebRequest -Uri 'http://127.0.0.1:8788/api/auth/csrf' -UseBasicParsing -TimeoutSec 2
        if ($r.StatusCode -eq 200) { $backendReady = $true; break }
    } catch {}
    Start-Sleep -Seconds 1
}
if (-not $backendReady) { throw "新系统后端在 8788 启动超时，请查看 $logDir\backend-8788.err.log；可运行 rollback-to-legacy.ps1 一键回滚" }

Write-Output "[3/3] 启动新系统独立前端静态服务（端口 $frontendPort，API 代理到 8788）..."
& (Join-Path $PSScriptRoot 'start-frontend.ps1') -Port $frontendPort -ApiPort 8788 -Restart
$deadline = (Get-Date).AddSeconds(30)
while ((Get-Date) -lt $deadline) {
    try {
        $r = Invoke-WebRequest -Uri "http://127.0.0.1:$frontendPort/" -UseBasicParsing -TimeoutSec 2
        if ($r.StatusCode -eq 200) { Write-Output "新系统已就绪：前端入口 http://127.0.0.1:$frontendPort/（后端 API http://127.0.0.1:8788/）"; exit 0 }
    } catch {}
    Start-Sleep -Milliseconds 500
}
throw "新系统前端在 $frontendPort 启动超时，请查看 $logDir\frontend-$frontendPort.err.log；可运行 rollback-to-legacy.ps1 一键回滚"