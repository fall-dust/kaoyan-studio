# 一键回滚到旧考研真题系统（旧 jar + 旧无前缀 48 表 + 官方启动脚本 spring.ps1 完整原样）
# 会同时停止新系统后端 8788 与独立前端静态服务 5180；旧系统自带页面与 API，统一走 8788。
$ErrorActionPreference = "Stop"
$workspaceRoot = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$dataRoot = Join-Path $workspaceRoot '运行数据\kaoyan-studio'
$legacyScript = Join-Path $workspaceRoot '考研真题系统\tools\spring.ps1'

Write-Output "[1/3] 停止新系统 kaoyan-studio 后端（只停命令行含 kaoyan-studio-backend 的进程）..."
Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -like '*kaoyan-studio-backend*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }

Write-Output "[2/3] 停止新系统独立前端静态服务（5180）..."
$fePidFile = Join-Path $dataRoot 'frontend-5180.pid'
if (Test-Path -LiteralPath $fePidFile) {
    $oldPid = (Get-Content -LiteralPath $fePidFile -Raw -ErrorAction SilentlyContinue)
    if ($oldPid -and $oldPid.Trim() -match '^\d+$') {
        $feProc = Get-CimInstance Win32_Process -Filter ("ProcessId=" + $oldPid.Trim()) -ErrorAction SilentlyContinue
        if ($feProc -and $feProc.CommandLine -like '*vite*preview*') { Stop-Process -Id $feProc.ProcessId -Force -ErrorAction SilentlyContinue }
    }
    Remove-Item -LiteralPath $fePidFile -Force -ErrorAction SilentlyContinue
}
$feConn = Get-NetTCPConnection -State Listen -LocalPort 5180 -ErrorAction SilentlyContinue | Select-Object -First 1
if ($feConn) {
    $feProc = Get-CimInstance Win32_Process -Filter ("ProcessId=" + $feConn.OwningProcess) -ErrorAction SilentlyContinue
    if ($feProc -and $feProc.CommandLine -like '*vite*preview*') { Stop-Process -Id $feProc.ProcessId -Force -ErrorAction SilentlyContinue }
}
Start-Sleep -Seconds 2

Write-Output "[3/3] 调用旧系统官方脚本 spring.ps1 在 8788 启动旧后端（含旧前端页面）..."
& $legacyScript start -Port 8788