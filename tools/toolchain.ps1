# 共享工具链解析：本机 JDK 21 与 Maven，不再依赖旧项目目录
function Resolve-KaoyanJavaHome {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $candidates += 'D:\0\jdks\jdk-21.0.12.1'
    foreach ($c in $candidates) {
        if ($c -and (Test-Path -LiteralPath (Join-Path $c 'bin\java.exe'))) { return $c.TrimEnd('\') }
    }
    throw '未找到 JDK 21：请设置 JAVA_HOME，或确认 D:\0\jdks\jdk-21.0.12.1\bin\java.exe 存在'
}

function Resolve-KaoyanMaven {
    $candidates = @()
    if ($env:MAVEN_HOME) { $candidates += (Join-Path $env:MAVEN_HOME 'bin\mvn.cmd') }
    if ($env:M2_HOME) { $candidates += (Join-Path $env:M2_HOME 'bin\mvn.cmd') }
    $candidates += 'D:\0\Maven\apache-maven-3.10.2\bin\mvn.cmd'
    $cmd = Get-Command mvn.cmd -ErrorAction SilentlyContinue
    if ($cmd -and $cmd.Source) { $candidates += $cmd.Source }
    foreach ($c in $candidates) {
        if ($c -and (Test-Path -LiteralPath $c)) { return $c }
    }
    throw '未找到 Maven：请设置 MAVEN_HOME，或确认 D:\0\Maven\apache-maven-3.10.2\bin\mvn.cmd 存在'
}