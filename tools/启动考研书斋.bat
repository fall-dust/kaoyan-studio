@echo off
setlocal
set "LAUNCHER=E:\0\考研\智能体工作空间\kaoyan-studio\tools\启动考研书斋.ps1"
if not exist "%LAUNCHER%" (
    echo [ERROR] Launcher not found: %LAUNCHER%
    pause
    exit /b 1
)
start "" /min powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "%LAUNCHER%" %*
exit /b 0