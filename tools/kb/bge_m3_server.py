# -*- coding: utf-8 -*-
"""
BGE-M3 本地向量化独立服务（方案 §9.1 / §12.2：Embedding 独立服务、本地部署、敏感文本不外发）。

实现：ONNX Runtime 加载 bge-m3（Xenova 量化版，hidden=1024），CLS 池化 + L2 归一化，
只提供 dense 向量（稀疏/多向量不参与当前 RRF 混合检索）。

接口（只监听 127.0.0.1）：
  GET  /health → {"status":"ok","model":"bge-m3","dim":1024}
  POST /embed  {"texts":["a","b"], "maxLength":512} → {"vectors":[[...]],"dim":1024,"model":"bge-m3"}
  错误：400 参数错误；503 模型未加载。

启动：
  python tools/kb/bge_m3_server.py --model-dir <目录含 model_quantized.onnx 与 tokenizer.json> --port 8090
"""
import argparse
import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer

MODEL_NAME = "bge-m3"
MAX_BATCH = 32
MAX_TEXTS = 64
DEFAULT_MAX_LENGTH = 512

STATE = {"ready": False, "error": "模型尚未加载", "model": None, "tokenizer": None, "dim": 1024}
LOCK = threading.Lock()


def load_model(model_dir: str, max_length_default: int):
    model_path = os.path.join(model_dir, "model_quantized.onnx")
    tok_path = os.path.join(model_dir, "tokenizer.json")
    if not os.path.exists(model_path) or not os.path.exists(tok_path):
        raise RuntimeError("缺少 model_quantized.onnx 或 tokenizer.json：" + model_dir)
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = max(1, min(16, (os.cpu_count() or 4)))
    opts.inter_op_num_threads = 1
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    sess = ort.InferenceSession(model_path, sess_options=opts, providers=["CPUExecutionProvider"])
    tokenizer = Tokenizer.from_file(tok_path)
    tokenizer.enable_truncation(max_length=max_length_default)
    tokenizer.enable_padding(pad_id=1, pad_token="<pad>")
    dim = int(sess.get_outputs()[0].shape[-1] or 1024)
    STATE.update({"ready": True, "error": None, "model": sess, "tokenizer": tokenizer,
                  "dim": dim, "inputNames": [i.name for i in sess.get_inputs()],
                  "outputNames": [o.name for o in sess.get_outputs()]})
    STATE["maxLength"] = max_length_default


def embed_texts(texts, max_length=DEFAULT_MAX_LENGTH):
    if not STATE["ready"]:
        raise RuntimeError(STATE["error"] or "模型未就绪")
    sess = STATE["model"]
    tok = STATE["tokenizer"]
    input_names = STATE.get("inputNames") or [i.name for i in sess.get_inputs()]
    out = []
    with LOCK:
        tok.enable_truncation(max_length=max_length)
        for i in range(0, len(texts), MAX_BATCH):
            batch = [t if t is not None else "" for t in texts[i:i + MAX_BATCH]]
            encs = tok.encode_batch(batch)
            ids = np.array([e.ids for e in encs], dtype=np.int64)
            mask = np.array([e.attention_mask for e in encs], dtype=np.int64)
            feeds = {"input_ids": ids, "attention_mask": mask}
            if "token_type_ids" in input_names:
                feeds["token_type_ids"] = np.zeros_like(ids)
            feeds = {k: v for k, v in feeds.items() if k in input_names}
            result = sess.run(None, feeds)
            # 输出 0：last_hidden_state (batch, seq, hidden)。bge-m3 dense 约定取 [CLS] 位置。
            hidden = result[0]
            cls = hidden[:, 0, :].astype(np.float32)
            norms = np.linalg.norm(cls, axis=1, keepdims=True)
            norms[norms == 0] = 1.0
            vecs = cls / norms
            out.extend([float(x) for x in v] for v in vecs)
    return out


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _send_json(self, status: int, obj):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path.startswith("/health"):
            if STATE["ready"]:
                self._send_json(200, {"status": "ok", "model": MODEL_NAME, "dim": STATE["dim"]})
            else:
                self._send_json(503, {"status": "unavailable", "error": STATE["error"]})
            return
        self._send_json(404, {"error": "not found"})

    def do_POST(self):
        if not self.path.startswith("/embed"):
            self._send_json(404, {"error": "not found"})
            return
        try:
            length = int(self.headers.get("Content-Length") or 0)
            body = json.loads(self.rfile.read(length).decode("utf-8") or "{}")
        except Exception:
            self._send_json(400, {"error": "invalid json"})
            return
        if not STATE["ready"]:
            self._send_json(503, {"error": STATE["error"] or "模型未就绪"})
            return
        texts = body.get("texts")
        if not isinstance(texts, list) or not texts or len(texts) > MAX_TEXTS:
            self._send_json(400, {"error": "texts 必须是 1~%d 条字符串数组" % MAX_TEXTS})
            return
        max_length = int(body.get("maxLength") or DEFAULT_MAX_LENGTH)
        max_length = max(16, min(2048, max_length))
        started = time.time()
        try:
            vectors = embed_texts(["" if t is None else str(t) for t in texts], max_length)
        except Exception as exc:  # noqa: BLE001
            self._send_json(500, {"error": "embedding 失败: %s" % exc})
            return
        self._send_json(200, {"vectors": vectors, "dim": STATE["dim"], "model": MODEL_NAME,
                              "elapsedMs": int((time.time() - started) * 1000)})


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model-dir", default=os.environ.get("BGE_M3_DIR", ""))
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8090)
    parser.add_argument("--max-length", type=int, default=DEFAULT_MAX_LENGTH)
    args = parser.parse_args()
    try:
        load_model(args.model_dir, args.max_length)
    except Exception as exc:  # noqa: BLE001
        STATE["ready"] = False
        STATE["error"] = str(exc)
        print("[bge-m3] 模型加载失败:", exc, flush=True)
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print("[bge-m3] listening on %s:%d ready=%s dim=%s" % (args.host, args.port, STATE["ready"], STATE["dim"]), flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
