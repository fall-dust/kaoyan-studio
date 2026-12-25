# 一键回滚到旧考研真题系统（旧 jar + 旧无前缀 48 表 + 官方启动脚本 spring.ps1 完整原样）
$ErrorActionPreference = "Stop"
$legacyScript = 'E:\0\考研\智能体工作空间\考研真题系统\tools\spring.ps1'

Write-Output "[1/2] 停止新系统 kaoyan-studio（只停命令行含 kaoyan-studio-backend 的进程）..."
Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -like '*kaoyan-studio-backend*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
Start-Sleep -Seconds 2

Write-Output "[2/2] 调用旧系统官方脚本 spring.ps1 在 8788 启动旧后端..."
& $legacyScript start -Port 8788
