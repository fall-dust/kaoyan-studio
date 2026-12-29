# 一键切换到新系统 kaoyan-studio：停残留旧后端（若还在）、重启后端 8788 API 与前端独立静态服务 5180
# 日常启动优先使用 启动考研书斋.ps1；本脚本用于强制重启并校验两端就绪
$ErrorActionPreference = "Stop"
$workspaceRoot = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$dataRoot = Join-Path $workspaceRoot '运行数据\kaoyan-studio'
$logDir = Join-Path $dataRoot 'logs'
$frontendPort = 5180

Write-Output "[1/2] 清理残留旧后端进程（按 kaoyan-backend.jar 精确匹配，存在才停）..."
Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like '*kaoyan-backend.jar*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }

Write-Output "[2/2] 启动 kaoyan-studio（后端 API 8788 + 前端静态服务 $frontendPort）..."
& (Join-Path $PSScriptRoot '启动考研书斋.ps1') -Restart -NoBrowser

$r = Invoke-WebRequest -Uri "http://127.0.0.1:$frontendPort/" -UseBasicParsing -TimeoutSec 5
if ($r.StatusCode -ne 200) { throw "前端未就绪：$frontendPort，请查看 $logDir\frontend-$frontendPort.err.log" }
Write-Output "新系统已就绪：前端入口 http://127.0.0.1:$frontendPort/（后端 API http://127.0.0.1:8788/）"