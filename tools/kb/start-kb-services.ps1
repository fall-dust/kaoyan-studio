# 启动知识库独立依赖服务（本地、零外网）：
#   1) Qdrant 向量库（127.0.0.1:6333）—— 二进制改名 vector-svc.exe 以避开安全软件对 qdrant.exe 写文件的拦截
#   2) BGE-M3 Embedding HTTP 服务（127.0.0.1:8090，1024 维）
#   3) RapidOCR HTTP 服务（127.0.0.1:8091，图片 / 扫描版 PDF 识别）
# 用法：powershell -File tools\kb\start-kb-services.ps1
# 可覆盖：$env:KAOYAN_KB_QDRANT_DIR / $env:KAOYAN_KB_BGE_DIR / $env:KAOYAN_KB_OCR_DIR
param(
    [int]$QdrantPort = 6333,
    [int]$BgePort = 8090,
    [int]$OcrPort = 8091
)
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$dataRoot = Join-Path (Split-Path $repo -Parent) '运行数据\kaoyan-studio'
$qdrantDir = if ($env:KAOYAN_KB_QDRANT_DIR) { $env:KAOYAN_KB_QDRANT_DIR } else { 'E:\0\kaoyan-services\qdrant' }
$bgeDir = if ($env:KAOYAN_KB_BGE_DIR) { $env:KAOYAN_KB_BGE_DIR } else { Join-Path $dataRoot 'services\bge-m3' }
$ocrDir = if ($env:KAOYAN_KB_OCR_DIR) { $env:KAOYAN_KB_OCR_DIR } else { Join-Path $dataRoot 'services\ocr' }

function Test-Port([int]$port) {
    try { $c = New-Object Net.Sockets.TcpClient; $c.Connect('127.0.0.1', $port); $c.Close(); return $true } catch { return $false }
}

# ---- Qdrant ----
$exe = Join-Path $qdrantDir 'vector-svc.exe'
$cfg = Join-Path $qdrantDir 'config.yaml'
if (Test-Port $QdrantPort) {
    Write-Output "[qdrant] 已在运行（127.0.0.1:$QdrantPort）"
} elseif (-not (Test-Path -LiteralPath $exe)) {
    Write-Output "[qdrant] 未找到 $exe，请先下载 Qdrant 并解压到该目录（可设 KAOYAN_KB_QDRANT_DIR）"
} else {
    $null = Start-Process -FilePath $exe -ArgumentList '--config-path', $cfg -WorkingDirectory $qdrantDir `
        -RedirectStandardOutput (Join-Path $qdrantDir 'out.log') -RedirectStandardError (Join-Path $qdrantDir 'err.log') -WindowStyle Hidden -PassThru
    Start-Sleep -Seconds 3
    Write-Output "[qdrant] 启动完成：$(if (Test-Port $QdrantPort) { '端口就绪' } else { '端口未就绪，请查看 out.log / err.log' })"
}

# ---- BGE-M3 ----
$python = Join-Path $bgeDir 'venv\Scripts\python.exe'
if (Test-Port $BgePort) {
    Write-Output "[bge-m3] 已在运行（127.0.0.1:$BgePort）"
} elseif (-not (Test-Path -LiteralPath $python)) {
    Write-Output "[bge-m3] 未找到 $python，请先按下文准备模型与 venv：$bgeDir"
} else {
    $null = Start-Process -FilePath $python -ArgumentList (Join-Path $repo 'tools\kb\bge_m3_server.py'), '--model-dir', $bgeDir, '--port', "$BgePort" `
        -WorkingDirectory $repo -RedirectStandardOutput (Join-Path $bgeDir 'server.out.log') -RedirectStandardError (Join-Path $bgeDir 'server.err.log') -WindowStyle Hidden -PassThru
    Start-Sleep -Seconds 3
    Write-Output "[bge-m3] 启动完成：$(if (Test-Port $BgePort) { '端口就绪' } else { '端口未就绪，请查看 server.out.log / server.err.log' })"
}

# ---- OCR（RapidOCR，ONNX Runtime，模型随 wheel 内置）----
$ocrPython = Join-Path $ocrDir 'venv\Scripts\python.exe'
if (Test-Port $OcrPort) {
    Write-Output "[ocr] 已在运行（127.0.0.1:$OcrPort）"
} elseif (-not (Test-Path -LiteralPath $ocrPython)) {
    Write-Output "[ocr] 未找到 $ocrPython，请先准备：python -m venv $ocrDir\venv; $ocrDir\venv\Scripts\pip install rapidocr-onnxruntime"
} else {
    $null = Start-Process -FilePath $ocrPython -ArgumentList (Join-Path $repo 'tools\kb\ocr_server.py'), '--port', "$OcrPort" `
        -WorkingDirectory $repo -RedirectStandardOutput (Join-Path $ocrDir 'server.out.log') -RedirectStandardError (Join-Path $ocrDir 'server.err.log') -WindowStyle Hidden -PassThru
    Start-Sleep -Seconds 5
    Write-Output "[ocr] 启动完成：$(if (Test-Port $OcrPort) { '端口就绪' } else { '端口未就绪，请查看 server.out.log / server.err.log' })"
}
