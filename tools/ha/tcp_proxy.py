# -*- coding: utf-8 -*-
"""
切片 5 数据库故障切换演练用 TCP 转发代理（Python 标准库）。
作用：让运行中的 Spring Boot（Hikari 连接池）无需重启即可切换 MySQL 目标。
  正常态：应用 JDBC URL 指向 127.0.0.1:<listenPort>，代理转发到主库 13307；
  主库故障提升备库后：调用 POST /__switch {"host":"127.0.0.1","port":13308}，代理：
    1) 原子更新目标地址与 generation；
    2) 主动断开当前全部已建立的代理连接（模拟网络中断/旧主连接失效）；
    3) 后续新建连全部连向提升后的备库 13308。
控制端口独立于 TCP 转发端口，避免与 MySQL 协议混淆。

启动：
  python tools/ha/tcp_proxy.py --listen-port 13309 --control-port 13310 --target-port 13307
"""
import argparse
import json
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

STATE = None


class RelayState:
    def __init__(self, target_host, target_port):
        self.lock = threading.Lock()
        self.target_host = target_host
        self.target_port = target_port
        self.generation = 1
        self.pairs = set()
        self.accepted_total = 0
        self.switches = []

    def snapshot(self):
        with self.lock:
            return {
                "host": self.target_host,
                "port": self.target_port,
                "generation": self.generation,
                "activeConns": len(self.pairs),
                "acceptedTotal": self.accepted_total,
                "switches": list(self.switches),
            }

    def switch(self, host, port):
        with self.lock:
            self.target_host = host
            self.target_port = port
            self.generation += 1
            self.switches.append({"toHost": host, "toPort": port, "at": time.time(), "generation": self.generation})
            pairs = list(self.pairs)
            self.pairs.clear()
        # 在锁外关闭 socket，避免阻塞新接入
        for cs, us in pairs:
            for s in (cs, us):
                try:
                    s.shutdown(socket.SHUT_RDWR)
                except Exception:
                    pass
                try:
                    s.close()
                except Exception:
                    pass
        return self.snapshot()


class ControlHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _reply(self, code, obj):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        self.wfile.write(data)
        self.wfile.flush()

    def do_GET(self):
        if self.path.startswith("/__"):
            self._reply(200, STATE.snapshot())
        else:
            self._reply(404, {"error": "not found"})

    def do_POST(self):
        if self.path.startswith("/__switch"):
            length = int(self.headers.get("Content-Length") or 0)
            body = json.loads(self.rfile.read(length).decode("utf-8") or "{}")
            snap = STATE.switch(str(body.get("host", "127.0.0.1")), int(body["port"]))
            self._reply(200, snap)
        else:
            self._reply(404, {"error": "not found"})


def pipe(src, dst, on_done):
    try:
        while True:
            data = src.recv(65536)
            if not data:
                break
            dst.sendall(data)
    except Exception:
        pass
    finally:
        on_done()


def handle_client(cs, addr):
    with STATE.lock:
        th, tp = STATE.target_host, STATE.target_port
        STATE.accepted_total += 1
    us = None
    try:
        us = socket.create_connection((th, tp), timeout=5)
    except Exception:
        try:
            cs.close()
        except Exception:
            pass
        return

    entry = (cs, us)
    with STATE.lock:
        STATE.pairs.add(entry)

    done_lock = threading.Lock()
    finished = [False]

    def cleanup():
        with done_lock:
            if finished[0]:
                return
            finished[0] = True
        with STATE.lock:
            STATE.pairs.discard(entry)
        for s in (cs, us):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except Exception:
                pass
            try:
                s.close()
            except Exception:
                pass

    t = threading.Thread(target=pipe, args=(cs, us, cleanup), daemon=True)
    t.start()
    pipe(us, cs, cleanup)


def accept_loop(host, port):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((host, port))
    srv.listen(512)
    print(f"[tcp-proxy] MySQL relay listening on {host}:{port}", flush=True)
    try:
        while True:
            cs, addr = srv.accept()
            t = threading.Thread(target=handle_client, args=(cs, addr), daemon=True)
            t.start()
    finally:
        srv.close()


def main():
    global STATE
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--listen-port", type=int, default=13309)
    parser.add_argument("--control-port", type=int, default=13310)
    parser.add_argument("--target-host", default="127.0.0.1")
    parser.add_argument("--target-port", type=int, default=13307)
    args = parser.parse_args()

    STATE = RelayState(args.target_host, args.target_port)
    ctrl = ThreadingHTTPServer((args.host, args.control_port), ControlHandler)
    ctrl.daemon_threads = True
    threading.Thread(target=ctrl.serve_forever, kwargs={"poll_interval": 0.2}, daemon=True).start()
    accept_loop(args.host, args.listen_port)


if __name__ == "__main__":
    main()
