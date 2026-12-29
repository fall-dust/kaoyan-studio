param(
  [Parameter(Position = 0)]
  [ValidateSet('build', 'start', 'stop', 'restart', 'status')]
  [string]$Action = 'start',
  [int]$Port = 8788
)

# 开发/运维便捷入口：统一复用 start-backend.ps1 与工作区级运行数据目录
$ErrorActionPreference = 'Stop'
$studioRoot = Split-Path -Parent $PSScriptRoot
$workspaceRoot = Split-Path -Parent $studioRoot
$oldRoot = Join-Path $workspaceRoot '考研真题系统'
$backend = Join-Path $studioRoot 'backend'
$dataRoot = Join-Path $workspaceRoot '运行数据\kaoyan-studio'
$java = Join-Path $oldRoot 'java\jdk-21\bin\java.exe'
$mvn = Join-Path $oldRoot 'maven\bin\mvn.cmd'
$repo = (Join-Path $dataRoot 'm2-repo') -replace '\\', '/'
$jar = Join-Path $backend 'build\kaoyan-studio-backend-exec.jar'

function Get-StudioProc {
  Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -like '*kaoyan-studio-backend*' }
}

function Build-Jar {
  $env:JAVA_HOME = Join-Path $oldRoot 'java\jdk-21'
  $buildTmp = Join-Path $dataRoot 'tmp\build-tmp'
  New-Item -ItemType Directory -Force -Path $buildTmp | Out-Null
  $env:TEMP = $buildTmp; $env:TMP = $buildTmp
  $buildTmpSlash = $buildTmp -replace '\\', '/'
  $env:MAVEN_OPTS = "-Daether.syncContext.named.factory=noop -Dmaven.repo.local=$repo -Djava.io.tmpdir=$buildTmpSlash -Dfile.encoding=UTF-8"
  Push-Location $backend
  try {
    & $mvn -q -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw "Maven package failed: $LASTEXITCODE" }
  } finally {
    Pop-Location
  }
}

if ($Action -eq 'build') { Build-Jar; exit 0 }

if ($Action -eq 'status') {
  $p = Get-StudioProc
  if ($p) { Write-Output "RUNNING pid=$($p.ProcessId -join ',') port=$Port" } else { Write-Output "STOPPED" }
  exit 0
}

if ($Action -eq 'stop' -or $Action -eq 'restart') {
  $p = Get-StudioProc
  if ($p) {
    $p | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
    Start-Sleep -Seconds 2
  }
  if ($Action -eq 'stop') { exit 0 }
}

if ($Action -eq 'start' -or $Action -eq 'restart') {
  if (-not (Test-Path -LiteralPath $jar)) { Build-Jar }
  & (Join-Path $PSScriptRoot 'start-backend.ps1') -Port $Port
  Write-Output "Backend API started on port $Port; run start-frontend.ps1 for the web UI (default 5180)"
}