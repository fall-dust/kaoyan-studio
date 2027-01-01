# -*- coding: utf-8 -*-
"""
切片 5 演练用 OpenAI 兼容假模型服务（仅 Python 标准库，零外部网络调用）。

接口：
  POST /v1/chat/completions 或 /chat/completions
    - stream=false：非流式 JSON，content 为笔记草稿 JSON（提示词含 contentMd/title 时）或确定性文本。
    - stream=true ：SSE text/event-stream，输出 choices[0].delta.content 分片，最后 data: [DONE]。
      提示词含 __SLOW__ 时进入慢速长流模式（默认 240 个 token，每 70ms 一个），便于演练跨实例停止与杀进程接管。
  GET  /__stats ：请求数、token 计数、当前/峰值并发流、客户端提前断开次数（客户端断开即后端取消传播的证据）。
  POST /__reset ：重置累计计数（保留当前活跃流计数）。

启动：
  python tools/ha/fake_model_server.py --port 19099 --token-delay-ms 10 --slow-token-delay-ms 70
"""
import argparse
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Stats:
    def __init__(self):
        self.lock = threading.Lock()
        self.started_at = time.time()
        self.reset_counts()

    def reset_counts(self):
        with self.lock:
            self.requests = 0
            self.stream_requests = 0
            self.non_stream_requests = 0
            self.tokens_streamed = 0
            self.prompt_chars = 0
            self.max_active_streams = 0
            self.client_aborts = 0
            self.completed_streams = 0

    def snapshot(self):
        with self.lock:
            return {
                "uptimeSec": round(time.time() - self.started_at, 3),
                "requests": self.requests,
                "streamRequests": self.stream_requests,
                "nonStreamRequests": self.non_stream_requests,
                "tokensStreamed": self.tokens_streamed,
                "promptChars": self.prompt_chars,
                "maxActiveStreams": self.max_active_streams,
                "clientAborts": self.client_aborts,
                "completedStreams": self.completed_streams,
            }


STATS = Stats()
ARGS = None
CONFIG_LOCK = threading.Lock()
CONFIG = {"nonStreamDelayMs": 0.0}


def build_non_stream_content(prompt_text: str, seq: int) -> str:
    if "contentmd" in prompt_text.lower() or ("title" in prompt_text.lower() and "json" in prompt_text.lower()):
        return json.dumps({
            "title": f"HA演练笔记-{seq % 10000}",
            "contentMd": "# HA 演练确定性笔记\n\n正文锚点：矩阵特征值与特征向量。用于多实例幂等与落库去重验证。",
        }, ensure_ascii=False)
    return "假模型确定性回复：矩阵特征值与特征向量求解步骤已给出，本回复不含外部厂商模型调用。"


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # 静默访问日志，避免压测刷屏
        pass

    def _send_json(self, status: int, obj):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        self.wfile.write(data)
        self.wfile.flush()

    def do_GET(self):
        if self.path == "/__stats":
            snap = STATS.snapshot()
            with CONFIG_LOCK:
                snap.update(CONFIG)
            self._send_json(200, snap)
        elif self.path == "/healthz":
            self._send_json(200, {"ok": True})
        else:
            self._send_json(404, {"error": "not found"})

    def do_POST(self):
        if self.path == "/__config":
            length = int(self.headers.get("Content-Length") or 0)
            body = json.loads(self.rfile.read(length).decode("utf-8") or "{}")
            with CONFIG_LOCK:
                if "nonStreamDelayMs" in body:
                    CONFIG["nonStreamDelayMs"] = max(0.0, float(body["nonStreamDelayMs"]))
                snap = dict(CONFIG)
            self._send_json(200, snap)
            return
        if self.path == "/__reset":
            STATS.reset_counts()
            self._send_json(200, {"ok": True})
            return
        if self.path not in ("/v1/chat/completions", "/chat/completions"):
            self._send_json(404, {"error": "not found"})
            return

        length = int(self.headers.get("Content-Length") or 0)
        try:
            body = json.loads(self.rfile.read(length).decode("utf-8") or "{}")
        except Exception as e:
            self._send_json(400, {"error": f"bad json: {e}"})
            return

        msgs = body.get("messages") or []
        prompt_text = "\n".join(str(m.get("content", "")) for m in msgs if isinstance(m, dict))
        model = str(body.get("model") or "fake-ha-model")
        stream = bool(body.get("stream"))
        created = int(time.time())

        with STATS.lock:
            STATS.requests += 1
            STATS.prompt_chars += len(prompt_text)
            if stream:
                STATS.stream_requests += 1
            else:
                STATS.non_stream_requests += 1

        if not stream:
            with CONFIG_LOCK:
                ns_delay = CONFIG["nonStreamDelayMs"]
            if ns_delay > 0:
                time.sleep(ns_delay / 1000.0)
            content = build_non_stream_content(prompt_text, int(time.time() * 1000))
            payload = {
                "id": f"chatcmpl-fake-{created}-{STATS.requests}",
                "object": "chat.completion",
                "created": created,
                "model": model,
                "choices": [{
                    "index": 0,
                    "message": {"role": "assistant", "content": content},
                    "finish_reason": "stop",
                }],
            }
            self._send_json(200, payload)
            return

        slow = "__SLOW__" in prompt_text
        total_tokens = ARGS.slow_tokens if slow else ARGS.default_tokens
        delay_ms = ARGS.slow_token_delay_ms if slow else ARGS.token_delay_ms
        delay_sec = max(0.0, delay_ms / 1000.0)

        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("X-Accel-Buffering", "no")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True

        with STATS.lock:
            STATS.active_streams = getattr(STATS, "active_streams", 0) + 1
            STATS.max_active_streams = max(STATS.max_active_streams, STATS.active_streams)

        try:
            first = {"id": f"chatcmpl-s-{created}", "object": "chat.completion.chunk", "created": created,
                     "model": model, "choices": [{"index": 0, "delta": {"role": "assistant"}, "finish_reason": None}]}
            self.wfile.write(("data: " + json.dumps(first) + "\n\n").encode("utf-8"))
            self.wfile.flush()
            for i in range(total_tokens):
                if delay_sec > 0:
                    time.sleep(delay_sec)
                chunk = {
                    "id": f"chatcmpl-s-{created}",
                    "object": "chat.completion.chunk",
                    "created": created,
                    "model": model,
                    "choices": [{"index": 0, "delta": {"content": f"片段{i} "}, "finish_reason": None}],
                }
                self.wfile.write(("data: " + json.dumps(chunk, ensure_ascii=False) + "\n\n").encode("utf-8"))
                self.wfile.flush()
                with STATS.lock:
                    STATS.tokens_streamed += 1
            tail = {"id": f"chatcmpl-s-{created}", "object": "chat.completion.chunk", "created": created,
                    "model": model, "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]}
            self.wfile.write(("data: " + json.dumps(tail) + "\n\ndata: [DONE]\n\n").encode("utf-8"))
            self.wfile.flush()
            with STATS.lock:
                STATS.completed_streams += 1
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            with STATS.lock:
                STATS.client_aborts += 1
        finally:
            with STATS.lock:
                STATS.active_streams = max(0, getattr(STATS, "active_streams", 1) - 1)
            try:
                self.close_connection = True
            except Exception:
                pass


def main():
    global ARGS
    parser = argparse.ArgumentParser(description="OpenAI-compatible fake model server for HA drills")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=19099)
    parser.add_argument("--token-delay-ms", type=float, default=5.0)
    parser.add_argument("--slow-token-delay-ms", type=float, default=70.0)
    parser.add_argument("--default-tokens", type=int, default=30)
    parser.add_argument("--slow-tokens", type=int, default=240)
    ARGS = parser.parse_args()

    server = ThreadingHTTPServer((ARGS.host, ARGS.port), Handler)
    server.daemon_threads = True
    print(f"[fake-model] listening on http://{ARGS.host}:{ARGS.port} "
          f"(default={ARGS.default_tokens}t*{ARGS.token_delay_ms}ms, slow={ARGS.slow_tokens}t*{ARGS.slow_token_delay_ms}ms)", flush=True)
    try:
        server.serve_forever(poll_interval=0.2)
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
