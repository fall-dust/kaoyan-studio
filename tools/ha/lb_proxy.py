# -*- coding: utf-8 -*-
"""
切片 5 演练用轻量反向代理 / 负载均衡器（Python 标准库，非 Nginx 替代品，仅用于本机双节点实测）。
用途：在本机无 Nginx 的环境下，用真实的 least-inflight 分发 + 主动健康检查 + 被动失败摘除来验证：
  - 多节点流量分发是否均衡；
  - 某 Spring Boot 节点被杀后，代理在健康检查周期内摘除该节点，后续请求全部落到存活节点；
  - SSE 流式响应按块实时透传（不整包缓冲），且后端 X-Studio-Node 与 X-LB-Backend 响应头可见；
  - 会话亲和：LB 首次把请求分配给某节点时签发路由 Cookie（默认 KS_LB_ROUTE=<host:port>；HttpOnly），
    后续请求按该 Cookie 回到同一节点；目标节点不健康时自动改派健康节点并重签 Cookie。
    这与「按应用会话 Cookie 值做一致性哈希」不同：应用会话 Cookie 是节点签发后再回传的随机值，
    哈希结果与签发节点无关，会让已登录会话落到未持有该会话的节点上得到 401。

用法：
  python tools/ha/lb_proxy.py --port 18800 --backends 127.0.0.1:18789,127.0.0.1:18790 --health-interval 1.0
状态：
  GET /__lb/status -> JSON（各后端 healthy/inflight/total_requests/failed_requests）
"""
import argparse
import http.client
import itertools
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HOP_BY_HOP = {"connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te",
              "trailer", "transfer-encoding", "upgrade", "content-length", "host", "server", "date"}


class Pool:
    def __init__(self, backend_addrs, health_interval):
        self.backends = {}
        for b in backend_addrs:
            host, port = b.rsplit(":", 1)
            self.backends[b] = {
                "host": host, "port": int(port), "healthy": True,
                "inflight": 0, "totalRequests": 0, "failedRequests": 0,
                "lastHealthyAt": time.time(), "lastCheckOk": True,
            }
        self.lock = threading.Lock()
        self.health_interval = health_interval
        self.rr = itertools.count()
        self.stop_event = threading.Event()

    def snapshot(self):
        with self.lock:
            return {
                "healthIntervalSec": self.health_interval,
                "backends": {k: dict(v) for k, v in self.backends.items()},
            }

    def pick(self, route_key=None):
        """会话亲和：优先按 LB 自己签发的路由 Cookie（值=后端 key，如 127.0.0.1:18789）选择节点；
        Cookie 缺失/无效/指向不健康节点时，在健康后端中按 least-inflight 选择一台，并标记需要重新签发路由 Cookie。

        重要：不能直接对应用会话 Cookie（KS_SESSION）做一致性哈希——会话 Cookie 由应用在某个节点上签发后再回传，
        其随机值与签发节点无关：登录首请求无 Cookie 被分到 A，携带新会话 Cookie 的后续请求哈希可能落到 B → 401。
        会话亲和必须由 LB 自己签发「节点粘性 Cookie」（等价于云 LB 的 stickiness cookie / Nginx ip_hash）。"""
        with self.lock:
            candidates = [(k, b) for k, b in self.backends.items() if b["healthy"]]
            if not candidates:
                return None
            issued = False
            chosen = None
            if route_key:
                chosen = next(((k, b) for k, b in candidates if k == route_key), None)
            if chosen is None:
                min_inflight = min(b["inflight"] for _, b in candidates)
                least = [(k, b) for k, b in candidates if b["inflight"] == min_inflight]
                idx = next(self.rr) % len(least)
                chosen = least[idx]
                issued = True
            key, info = chosen
            info["inflight"] += 1
            info["totalRequests"] += 1
            return key, info["host"], info["port"], issued

    def release(self, key, failed=False):
        with self.lock:
            b = self.backends.get(key)
            if b:
                b["inflight"] = max(0, b["inflight"] - 1)
                if failed:
                    b["failedRequests"] += 1

    def set_health(self, key, ok):
        with self.lock:
            b = self.backends.get(key)
            if not b:
                return
            b["lastCheckOk"] = ok
            if b["healthy"] != ok:
                b["healthy"] = ok
                if ok:
                    b["lastHealthyAt"] = time.time()

    def _health_loop(self):
        hconns = {}
        while not self.stop_event.wait(self.health_interval):
            for key, b in list(self.backends.items()):
                ok = False
                for attempt in range(2):
                    conn = hconns.get(key)
                    if conn is None:
                        conn = http.client.HTTPConnection(b["host"], b["port"])
                        hconns[key] = conn
                    try:
                        conn.request("GET", "/actuator/health")
                        r = conn.getresponse()
                        ok = (r.status == 200)
                        r.read()
                        if r.will_close:
                            conn.close()
                            hconns.pop(key, None)
                        break
                    except Exception:
                        ok = False
                        try:
                            conn.close()
                        except Exception:
                            pass
                        hconns.pop(key, None)
                self.set_health(key, ok)

    def start(self):
        t = threading.Thread(target=self._health_loop, name="lb-health-loop", daemon=True)
        t.start()


class ProxyHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self):
        super().setup()
        self._up_conn = None
        self._up_key = None

    def finish(self):
        self._close_up()
        super().finish()

    def _close_up(self):
        if self._up_conn is not None:
            try:
                self._up_conn.close()
            except Exception:
                pass
            self._up_conn = None
            self._up_key = None

    def _open_fresh(self, host, port):
        return http.client.HTTPConnection(host, port, timeout=120)

    def log_message(self, fmt, *args):
        pass

    def _send_json(self, status, obj):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        self.wfile.write(data)
        self.wfile.flush()

    def _do_upstream_once(self, host, port, key, body, hdrs, reuse):
        if reuse:
            conn = self._get_upstream(key, host, port)
        else:
            conn = self._open_fresh(host, port)
            self._close_up()
            self._up_conn = conn
            self._up_key = key
        conn.request(self.command, self.path, body=body, headers=hdrs)
        resp = conn.getresponse()
        return resp

    def _get_upstream(self, key, host, port):
        if self._up_conn is None or self._up_key != key:
            self._close_up()
            self._up_conn = self._open_fresh(host, port)
            self._up_key = key
        return self._up_conn

    def _handle(self):
        if self.path == "/__lb/status":
            self._send_json(200, POOL.snapshot())
            return

        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length > 0 else None
        key = None
        inflight_done = False
        headers_sent = False
        try:
            route_key = None
            if ROUTE_COOKIE:
                raw_cookie = self.headers.get("Cookie") or ""
                for part in raw_cookie.split(";"):
                    name, _, val = part.strip().partition("=")
                    if name == ROUTE_COOKIE and val:
                        route_key = val
                        break
            chosen = POOL.pick(route_key)
            if chosen is None:
                self._send_json(503, {"error": "no healthy upstream"})
                return
            key, host, port, route_issued = chosen
            hdrs = {k: v for k, v in self.headers.items() if k.lower() not in HOP_BY_HOP}
            hdrs["X-Forwarded-For"] = self.client_address[0]
            hdrs["X-Forwarded-Proto"] = "http"
            resp = None
            for attempt in range(2):
                try:
                    conn = self._get_upstream(key, host, port)
                    if attempt == 1:
                        # 第一次复用旧连接失败（后端可能已关闭空闲 keep-alive 连接），换全新连接重试一次
                        self._close_up()
                        self._up_conn = self._open_fresh(host, port)
                        self._up_key = key
                        conn = self._up_conn
                    conn.request(self.command, self.path, body=body, headers=hdrs)
                    resp = conn.getresponse()
                    break
                except (http.client.RemoteDisconnected, http.client.BadStatusLine, ConnectionResetError) as e:
                    self._close_up()
                    if attempt == 1:
                        raise
            content_length = resp.getheader('Content-Length')
            self.send_response(resp.status)
            for h, v in resp.getheaders():
                if h.lower() not in HOP_BY_HOP:
                    self.send_header(h, v)
            if route_issued and ROUTE_COOKIE:
                self.send_header("Set-Cookie", f"{ROUTE_COOKIE}={key}; Path=/; HttpOnly; SameSite=Lax")
            self.send_header("X-LB-Backend", key)
            if content_length is not None:
                self.send_header("Content-Length", content_length)
                self.end_headers()
                headers_sent = True
                remaining = int(content_length)
                while remaining > 0:
                    chunk = resp.read(min(65536, remaining))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    remaining -= len(chunk)
                self.wfile.flush()
                if resp.will_close:
                    self._close_up()
            else:
                self.send_header("Connection", "close")
                self.end_headers()
                self.close_connection = True
                headers_sent = True
                try:
                    while True:
                        chunk = resp.read1(4096)
                        if not chunk:
                            break
                        self.wfile.write(chunk)
                        self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                    pass
                finally:
                    self._close_up()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass
        except Exception:
            if key:
                POOL.set_health(key, False)
            if key and not headers_sent and not self.wfile.closed:
                try:
                    self._send_json(502, {"error": "upstream connection failed"})
                except Exception:
                    pass
        finally:
            if key:
                POOL.release(key, False)
            inflight_done = True

    do_GET = _handle
    do_POST = _handle
    do_PUT = _handle
    do_DELETE = _handle
    do_PATCH = _handle
    do_OPTIONS = _handle

POOL = None
ROUTE_COOKIE = "KS_LB_ROUTE"


def main():
    global POOL, ROUTE_COOKIE
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=18800)
    parser.add_argument("--backends", default="127.0.0.1:18789,127.0.0.1:18790")
    parser.add_argument("--health-interval", type=float, default=1.0)
    parser.add_argument("--route-cookie", default="KS_LB_ROUTE",
                        help="LB 自签发的节点亲和 Cookie 名；设为空字符串则纯 least-inflight 分发")
    args = parser.parse_args()
    ROUTE_COOKIE = args.route_cookie

    POOL = Pool([x.strip() for x in args.backends.split(",") if x.strip()], args.health_interval)
    POOL.start()
    server = ThreadingHTTPServer((args.host, args.port), ProxyHandler)
    server.daemon_threads = True
    print(f"[lb-proxy] listening on http://{args.host}:{args.port} -> {args.backends}", flush=True)
    try:
        server.serve_forever(poll_interval=0.2)
    except KeyboardInterrupt:
        pass
    finally:
        POOL.stop_event.set()
        server.server_close()


if __name__ == "__main__":
    main()
