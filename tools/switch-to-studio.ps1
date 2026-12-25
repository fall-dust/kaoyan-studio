# 一键将正式入口 8788 切换为新系统 kaoyan-studio（旧系统 jar 与旧 48 张无前缀表完全保留）
$ErrorActionPreference = "Stop"
$legacyScript = 'E:\0\考研\智能体工作空间\考研真题系统\tools\spring.ps1'
Write-Output "[1/2] 停止旧系统（按 kaoyan-backend.jar 精确匹配）..."
& $legacyScript stop
# 双保险：清理可能残留的监听 8788 的非新系统 Java 进程前，严格核对命令行必须含 kaoyan-backend.jar
Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -like '*kaoyan-backend.jar*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep -Seconds 2

Write-Output "[2/2] 在正式端口 8788 启动新系统 kaoyan-studio..."
& (Join-Path $PSScriptRoot 'start-backend.ps1') -Port 8788
$deadline = (Get-Date).AddSeconds(50)
while ((Get-Date) -lt $deadline) {
    try {
        $r = Invoke-WebRequest -Uri 'http://127.0.0.1:8788/login' -UseBasicParsing -TimeoutSec 2
        if ($r.StatusCode -eq 200) { Write-Output "新系统已在正式入口就绪：http://127.0.0.1:8788/"; exit 0 }
    } catch {}
    Start-Sleep -Seconds 1
}
throw "新系统在 8788 启动超时，请查看 runtime\logs\backend-8788.err.log；可运行 rollback-to-legacy.ps1 一键回滚"
