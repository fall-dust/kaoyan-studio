param(
    [int]$Port = 8788,
    [string]$WebRoot = "E:\0\考研\智能体工作空间\kaoyan-studio\frontend\dist"
)
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$env:JAVA_HOME = "E:\0\考研\智能体工作空间\考研真题系统\java\jdk-21"
$dbPwd = [Environment]::GetEnvironmentVariable('KAOYAN_DB_PASSWORD','User')
if (-not $dbPwd) { $dbPwd = $env:KAOYAN_DB_PASSWORD }
$env:KAOYAN_DB_PASSWORD = $dbPwd
$env:KAOYAN_STUDIO_PORT = "$Port"
$env:KAOYAN_STUDIO_DATA_DIR = "$root\runtime\data"
$env:KAOYAN_STUDIO_UPLOAD_DIR = "$root\runtime\data\uploads"
$env:KAOYAN_STUDIO_REPORT_DIR = "$root\runtime\报告"
$env:KAOYAN_STUDIO_REPORT_ENG_DIR = "$root\runtime\报告\考研英语"
if (Test-Path $WebRoot) { $env:KAOYAN_STUDIO_WEB_ROOT = $WebRoot }

# 只停本工程（kaoyan-studio-backend）的实例，绝不动旧系统 kaoyan-backend.jar
# 同一时刻只运行一个新系统实例，避免多端口并发写同一套 studio_ 表
Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like '*kaoyan-studio-backend*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep -Seconds 2

$pidFile = "$root\runtime\studio-$Port.pid"
New-Item -ItemType Directory -Force -Path "$root\runtime\tmp", "$root\runtime\logs" | Out-Null
$jar = "$root\backend\build\kaoyan-studio-backend-exec.jar"
$argLine = "-Djava.io.tmpdir=`"$root\runtime\tmp`" -Duser.dir=`"$root\runtime`" -jar `"$jar`" --server.port=$Port --server.tomcat.basedir=`"$root\runtime\tmp\tomcat-$Port`""
$proc = Start-Process -FilePath "$env:JAVA_HOME\bin\java.exe" `
    -ArgumentList $argLine `
    -WorkingDirectory "$root\runtime" -WindowStyle Hidden `
    -RedirectStandardOutput "$root\runtime\logs\backend-$Port.out.log" `
    -RedirectStandardError "$root\runtime\logs\backend-$Port.err.log" -PassThru
$proc.Id | Set-Content $pidFile
Write-Output "Started kaoyan-studio-backend PID=$($proc.Id) on port $Port"
