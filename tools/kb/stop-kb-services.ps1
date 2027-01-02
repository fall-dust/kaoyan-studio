# 停止由 tools\kb\start-kb-services.ps1 启动的 Qdrant（vector-svc）与 BGE-M3 独立服务
$ErrorActionPreference = 'Continue'
foreach ($name in @('vector-svc', 'bge_m3_server', 'ocr_server')) {
    $procs = Get-CimInstance Win32_Process -Filter "Name='vector-svc.exe' OR Name='python.exe'" | Where-Object { $_.CommandLine -like "*$name*" }
    if (-not $procs) { Write-Output "[$name] 无运行进程"; continue }
    foreach ($p in $procs) {
        Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
        Write-Output "[$name] 已停止 PID $($p.ProcessId)"
    }
}
