param(
  [Parameter(Position = 0)]
  [ValidateSet('build', 'start', 'stop', 'restart', 'status')]
  [string]$Action = 'start',
  [int]$Port = 8789
)

$ErrorActionPreference = 'Stop'
$studioRoot = Split-Path -Parent $PSScriptRoot
$oldRoot = 'E:\0\考研\智能体工作空间\考研真题系统'
$backend = Join-Path $studioRoot 'backend'
$java = Join-Path $oldRoot 'java\jdk-21\bin\java.exe'
$mvn = Join-Path $oldRoot 'maven\bin\mvn.cmd'
$repo = (Join-Path $oldRoot 'backend\.m2repo') -replace '\\', '/'
$jar = Join-Path $backend 'target\kaoyan-studio-backend.jar'

function Get-StudioProc {
  Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -like '*kaoyan-studio-backend.jar*' }
}

function Build-Jar {
  $env:JAVA_HOME = Join-Path $oldRoot 'java\jdk-21'
  $env:MAVEN_OPTS = "-Daether.syncContext.named.factory=noop -Dmaven.repo.local=$repo -Dfile.encoding=UTF-8"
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
  if (-not (Test-Path $jar)) { Build-Jar }
  $pwdVal = $env:KAOYAN_DB_PASSWORD
  if (-not $pwdVal) { $pwdVal = [Environment]::GetEnvironmentVariable('KAOYAN_DB_PASSWORD', 'User') }
  if (-not $pwdVal) { $pwdVal = [Environment]::GetEnvironmentVariable('KAOYAN_DB_PASSWORD', 'Machine') }
  $env:KAOYAN_DB_PASSWORD = $pwdVal
  $env:KAOYAN_STUDIO_PORT = [string]$Port
  New-Item -ItemType Directory -Force (Join-Path $backend 'tmp') | Out-Null
  Push-Location $backend
  Start-Process -FilePath $java -ArgumentList "-jar `"$jar`"" -WorkingDirectory $backend -WindowStyle Hidden `
    -RedirectStandardOutput (Join-Path $backend 'tmp\studio-out.log') `
    -RedirectStandardError (Join-Path $backend 'tmp\studio-err.log')
  Pop-Location
  Write-Output "Started on port $Port"
}
