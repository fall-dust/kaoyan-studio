param(
    [int]$Port = 8788
)
$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $PSScriptRoot
$workspaceRoot = Split-Path -Parent $projectRoot
$dataRoot = Join-Path $workspaceRoot '运行数据\kaoyan-studio'
. (Join-Path $PSScriptRoot 'toolchain.ps1')
$javaHome = Resolve-KaoyanJavaHome
$env:JAVA_HOME = $javaHome
$dbPwd = [Environment]::GetEnvironmentVariable('KAOYAN_DB_PASSWORD','User')
if (-not $dbPwd) { $dbPwd = $env:KAOYAN_DB_PASSWORD }
$env:KAOYAN_DB_PASSWORD = $dbPwd
$env:KAOYAN_STUDIO_PORT = "$Port"
$env:KAOYAN_STUDIO_DATA_DIR = "$dataRoot\data"
$env:KAOYAN_STUDIO_UPLOAD_DIR = "$dataRoot\data\uploads"
$env:KAOYAN_STUDIO_REPORT_DIR = "$dataRoot\报告"
$env:KAOYAN_STUDIO_REPORT_ENG_DIR = "$dataRoot\报告\考研英语"
# 知识库真实检索链路（切片 16）：本地 BGE-M3 Embedding 服务 + 本地 Qdrant。
# 独立服务由 tools/kb/start-kb-services.ps1 启动；服务不可用时检索自动降级为 DEGRADED_LEXICAL（关键词），不阻断对话。
if (-not $env:KAOYAN_KB_EMBEDDING_PROVIDER) { $env:KAOYAN_KB_EMBEDDING_PROVIDER = 'bge-m3' }
if (-not $env:KAOYAN_KB_EMBEDDING_URL) { $env:KAOYAN_KB_EMBEDDING_URL = 'http://127.0.0.1:8090' }
if (-not $env:KAOYAN_KB_QDRANT_URL) { $env:KAOYAN_KB_QDRANT_URL = 'http://127.0.0.1:6333' }
if (-not $env:KAOYAN_KB_OCR_URL) { $env:KAOYAN_KB_OCR_URL = 'http://127.0.0.1:8091' }

# 后端只提供 API 与上传/报告文件，不再托管前端静态页面（前端由 start-frontend.ps1 独立提供）
# 只停本工程（kaoyan-studio-backend）的实例
# 同一时刻只运行一个新系统实例，避免多端口并发写同一套 studio_ 表
Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like '*kaoyan-studio-backend*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep -Seconds 3

$pidFile = "$dataRoot\studio-$Port.pid"
New-Item -ItemType Directory -Force -Path "$dataRoot\tmp", "$dataRoot\logs", "$dataRoot\data\uploads", "$dataRoot\报告" | Out-Null
$jar = "$projectRoot\backend\build\kaoyan-studio-backend-exec.jar"
if (-not (Test-Path -LiteralPath $jar)) { throw "后端 jar 不存在：$jar（先打包后端）" }
# EnableDynamicAgentLoading：本机安全软件会向 JVM 动态注入 agent，显式允许可避免
# "Dynamic loading of agents will be disallowed" 等无害告警持续刷进 err 日志
$argLine = "-XX:+EnableDynamicAgentLoading -Djava.io.tmpdir=`"$dataRoot\tmp`" -Duser.dir=`"$dataRoot`" -jar `"$jar`" --server.port=$Port --server.tomcat.basedir=`"$dataRoot\tmp\tomcat-$Port`""
# Logback 文件日志直接写盘（主通道），控制台重定向仅作兜底
$env:KAOYAN_LOG_FILE = "$dataRoot\logs\backend-$Port.log"
$javaExe = Join-Path $javaHome 'bin\java.exe'
$outLogFile = "$dataRoot\logs\backend-$Port.out.log"
$errLogFile = "$dataRoot\logs\backend-$Port.err.log"
# 兜底日志（out/err）单次运行不轮转，超过 20MB 就留一份旧档，避免长期运行无界增长
foreach ($lf in @($outLogFile, $errLogFile)) {
    if ((Test-Path -LiteralPath $lf) -and (Get-Item -LiteralPath $lf).Length -gt 20MB) {
        Move-Item -LiteralPath $lf -Destination "$lf.1" -Force
    }
}
# 主日志由 Logback 通过 KAOYAN_LOG_FILE 直接写滚动文件，与控制台无关；
# 这里用 PowerShell 原生重定向接住控制台兜底输出（启动 banner / JVM 级崩溃）。
# 不要改回 cmd /d /c 拼命令或批处理文件：在含空格与中文的路径下，cmd 会 strip 外层引号后按空格拆词，
# 命令静默不执行（现象：out/err 被创建但 0 字节、java 根本没起来），2026-12-30 已踩过。
$proc = Start-Process -FilePath $javaExe `
    -ArgumentList $argLine `
    -RedirectStandardOutput $outLogFile `
    -RedirectStandardError $errLogFile `
    -WorkingDirectory "$dataRoot" -WindowStyle Hidden -PassThru
$proc.Id | Set-Content $pidFile
Write-Output "Started backend API PID=$($proc.Id) on http://127.0.0.1:$Port (data: $dataRoot)"
