#!/usr/bin/env python3
"""考研书斋 本地 OCR 服务（切片 19，方案 9.7）。

独立进程（默认 127.0.0.1:8091），引擎 RapidOCR（ONNX Runtime，中英文，CPU，模型随 wheel 内置）。
- POST /ocr     {"imageBase64": "<png/jpg base64>"} → {"text": "...", "lines": [{"text","score","box"}], "engine": "rapidocr-onnxruntime", "elapsedMs": n}
  box 为四点多边形 [[x,y],...]（像素坐标），供后端恢复段落/表格/公式版面结构。
- POST /ocr     {"imageBase64": "...", "mode": "single"} 单行文本识别（更快，用于无明显排版的截图）
- GET  /health  → {"status":"ok","engine":"rapidocr-onnxruntime"}

只监听本机回环地址；图片内容不落盘、不外发。启动方式见 tools/kb/start-kb-services.ps1。
"""
import argparse
import base64
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from rapidocr_onnxruntime import RapidOCR

ENGINE = "rapidocr-onnxruntime"
_OCR = None
_OCR_LOCK = threading.Lock()


def get_engine():
    global _OCR
    if _OCR is None:
        _OCR = RapidOCR()
    return _OCR


def run_ocr(image_bytes: bytes):
    # ONNX Runtime 会话与 RapidOCR 实例不做并发共享：串行化请求，避免多文档同时解析时相互踩踏
    with _OCR_LOCK:
        result, _elapse = get_engine()(image_bytes)
    lines = []
    if result:
        for item in result:
            # item = [box, text, score]；box = [[x,y],[x,y],[x,y],[x,y]]
            if len(item) >= 3 and item[1]:
                box = []
                try:
                    for pt in item[0]:
                        box.append([round(float(pt[0]), 1), round(float(pt[1]), 1)])
                except Exception:  # noqa: BLE001
                    box = []
                lines.append({"text": str(item[1]).strip(), "score": round(float(item[2]), 4), "box": box})
    lines.sort(key=lambda x: (x["text"] == "",))  # 保持引擎原始阅读顺序，只过滤空串
    lines = [l for l in lines if l["text"]]
    return lines


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # 静默访问日志，避免刷屏
        return

    def _send(self, status: int, payload: dict):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/health":
            self._send(200, {"status": "ok", "engine": ENGINE})
        else:
            self._send(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/ocr":
            self._send(404, {"error": "not found"})
            return
        try:
            length = int(self.headers.get("Content-Length") or 0)
            raw = self.rfile.read(length) if length > 0 else b"{}"
            body = json.loads(raw.decode("utf-8"))
            b64 = body.get("imageBase64") or ""
            if not b64:
                self._send(400, {"error": "imageBase64 不能为空"})
                return
            image_bytes = base64.b64decode(b64)
            if not image_bytes:
                self._send(400, {"error": "图片内容为空"})
                return
            started = time.time()
            lines = run_ocr(image_bytes)
            text = "\n".join(l["text"] for l in lines)
            self._send(200, {
                "text": text,
                "lines": lines,
                "engine": ENGINE,
                "elapsedMs": int((time.time() - started) * 1000),
            })
        except Exception as e:  # noqa: BLE001
            self._send(500, {"error": f"{type(e).__name__}: {e}"})


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8091)
    args = parser.parse_args()
    get_engine()  # 预热，避免首个真实请求等模型加载
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"ocr server listening on http://{args.host}:{args.port} engine={ENGINE}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
