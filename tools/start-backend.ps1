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

# 后端只提供 API 与上传/报告文件，不再托管前端静态页面（前端由 start-frontend.ps1 独立提供）
# 只停本工程（kaoyan-studio-backend）的实例
# 同一时刻只运行一个新系统实例，避免多端口并发写同一套 studio_ 表
Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like '*kaoyan-studio-backend*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Start-Sleep -Seconds 2

$pidFile = "$dataRoot\studio-$Port.pid"
New-Item -ItemType Directory -Force -Path "$dataRoot\tmp", "$dataRoot\logs", "$dataRoot\data\uploads", "$dataRoot\报告" | Out-Null
$jar = "$projectRoot\backend\build\kaoyan-studio-backend-exec.jar"
if (-not (Test-Path -LiteralPath $jar)) { throw "后端 jar 不存在：$jar（先打包后端）" }
$argLine = "-Djava.io.tmpdir=`"$dataRoot\tmp`" -Duser.dir=`"$dataRoot`" -jar `"$jar`" --server.port=$Port --server.tomcat.basedir=`"$dataRoot\tmp\tomcat-$Port`""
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
# 启动命令写入 .cmd 文件交给 cmd 执行：批处理内的 > 重定向稳定生效。
# 之前把整条命令连同重定向塞进 cmd /c 的多层引号里，在含空格的路径下会偶发重定向未绑定，
# 表现为 out.log 被创建但 0 字节；改用脚本文件后不再依赖引号解析。
$launchCmd = "$dataRoot\tmp\start-backend-$Port.cmd"
$launchBody = "@echo off`r`n`"$javaExe`" $argLine > `"$outLogFile`" 2> `"$errLogFile`"`r`n"
Set-Content -LiteralPath $launchCmd -Value $launchBody -Encoding Default -NoNewline
$proc = Start-Process -FilePath $env:ComSpec `
    -ArgumentList @('/d', '/c', "`"$launchCmd`"") `
    -WorkingDirectory "$dataRoot" -WindowStyle Hidden -PassThru
$proc.Id | Set-Content $pidFile
Write-Output "Started backend API PID=$($proc.Id) on http://127.0.0.1:$Port (data: $dataRoot)"
