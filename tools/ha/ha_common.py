# -*- coding: utf-8 -*-
"""
切片 5 演练公共组件（仅 Python 标准库）：
- HttpClient：基于 http.client，支持多 Set-Cookie 合并、CSRF 自动维护、非 2xx 不抛异常、SSE 逐行读取。
- MysqlCli：mysql / mysqladmin / mysqldump / mysqlbinlog 封装，密码走 MYSQL_PWD 环境变量不落命令行。
- JavaAppProcess：Spring Boot 节点启动、就绪探活、强杀（模拟宕机）与 stdout/stderr 独立日志。
"""
from __future__ import annotations

import http.client
import json
import os
import subprocess
import time
from urllib.parse import urlsplit


class HttpClient:
    def __init__(self, base_url: str, timeout: float = 30.0):
        self.base_url = base_url.rstrip("/")
        self.u = urlsplit(self.base_url)
        self.timeout = timeout
        self.cookies: dict[str, str] = {}
        self.xsrf: str | None = None

    def _cookie_header(self) -> str:
        return "; ".join(f"{k}={v}" for k, v in self.cookies.items())

    def _absorb_cookies(self, headers):
        for k, v in headers:
            if k.lower() != "set-cookie":
                continue
            pair = v.split(";", 1)[0]
            name, _, val = pair.partition("=")
            if not name:
                continue
            if val == "" and ("Max-Age=0" in v or "Expires=Thu" in v):
                self.cookies.pop(name, None)
            else:
                self.cookies[name] = val
        if "XSRF-TOKEN" in self.cookies and self.cookies["XSRF-TOKEN"]:
            self.xsrf = self.cookies["XSRF-TOKEN"]

    def request(self, method: str, path: str, body=None, headers: dict | None = None,
                timeout: float | None = None) -> tuple[int, object, list[tuple[str, str]]]:
        conn = http.client.HTTPConnection(self.u.hostname, self.u.port or 80,
                                          timeout=timeout or self.timeout)
        hdrs = {
            "Accept": "application/json, text/event-stream",
            "Origin": self.base_url,
        }
        if self.cookies:
            hdrs["Cookie"] = self._cookie_header()
        if method.upper() not in ("GET", "HEAD", "OPTIONS") and self.xsrf:
            hdrs["X-XSRF-TOKEN"] = self.xsrf
        payload = None
        if body is not None:
            if isinstance(body, (dict, list)):
                payload = json.dumps(body, ensure_ascii=False).encode("utf-8")
                hdrs["Content-Type"] = "application/json; charset=utf-8"
            elif isinstance(body, str):
                payload = body.encode("utf-8")
            else:
                payload = body
        if headers:
            hdrs.update(headers)
        try:
            conn.request(method.upper(), path, body=payload, headers=hdrs)
            resp = conn.getresponse()
            raw = resp.read()
            rh = resp.getheaders()
            self._absorb_cookies(rh)
            text = raw.decode("utf-8", "replace")
            ctype = ""
            for k, v in rh:
                if k.lower() == "content-type":
                    ctype = v
                    break
            data = None
            if "application/json" in ctype or (text.strip().startswith("{") or text.strip().startswith("[")):
                try:
                    data = json.loads(text)
                except Exception:
                    data = text
            else:
                data = text
            return resp.status, data, rh
        finally:
            conn.close()

    def ensure_csrf(self):
        st, data, _ = self.request("GET", "/api/auth/csrf")
        if st == 200 and isinstance(data, dict) and isinstance(data.get("data"), dict):
            tok = data["data"].get("token")
            if tok:
                self.xsrf = str(tok)
                self.cookies["XSRF-TOKEN"] = str(tok)
        return self.xsrf

    def post(self, path: str, body=None, timeout: float | None = None):
        if self.xsrf is None:
            self.ensure_csrf()
        st, data, rh = self.request("POST", path, body, timeout=timeout)
        if st == 403 and isinstance(data, dict) and "csrf" in json.dumps(data).lower():
            self.ensure_csrf()
            st, data, rh = self.request("POST", path, body, timeout=timeout)
        return st, data, rh

    def get(self, path: str, timeout: float | None = None):
        return self.request("GET", path, timeout=timeout)

    def login(self, username: str, password: str) -> tuple[int, object]:
        self.ensure_csrf()
        st, data, _ = self.post("/api/auth/login", {"username": username, "password": password})
        if st == 200:
            self.ensure_csrf()
        return st, data

    def open_sse(self, path: str, timeout: float = 600.0):
        conn = http.client.HTTPConnection(self.u.hostname, self.u.port or 80, timeout=timeout)
        hdrs = {"Accept": "text/event-stream", "Origin": self.base_url}
        if self.cookies:
            hdrs["Cookie"] = self._cookie_header()
        conn.request("GET", path, headers=hdrs)
        resp = conn.getresponse()
        self._absorb_cookies(resp.getheaders())
        return SseConnection(conn, resp)


class SseConnection:
    """逐行读取 SSE；headers/status 立即可取，read_until 阻塞直到满足条件或超时/EOF。"""

    def __init__(self, conn, resp):
        self.conn = conn
        self.resp = resp
        self.status = resp.status
        self.headers = dict((k.lower(), v) for k, v in resp.getheaders())
        self.chunks: list[str] = []
        self.events: list[dict] = []
        self.raw_lines: list[str] = []
        self.finished = False
        self.error: str | None = None
        self.cur_event: str = ""
        self.cur_data: list[str] = []

    def _flush_event(self):
        terminal = False
        if self.cur_data:
            text = "\n".join(self.cur_data)
            self.chunks.append(text)
            try:
                parsed = json.loads(text)
            except Exception:
                parsed = text
            ev_name = self.cur_event or "message"
            self.events.append({"event": ev_name, "data": parsed, "raw": text})
            if ev_name in ("done", "error"):
                terminal = True
        self.cur_event = ""
        self.cur_data = []
        if terminal:
            self.finished = True

    def read_next_event(self, timeout: float) -> bool:
        """读到一个完整事件块或 EOF 返回 True/False；socket 超时返回 None。"""
        try:
            if self.conn.sock is not None:
                self.conn.sock.settimeout(timeout)
        except Exception:
            pass
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                line_b = self.resp.readline()
            except Exception as e:
                self.error = f"{type(e).__name__}: {e}"
                self.finished = True
                return False
            if not line_b:
                self._flush_event()
                self.finished = True
                return False
            line = line_b.decode("utf-8", "replace").rstrip("\r\n")
            self.raw_lines.append(line)
            if line == "":
                had = bool(self.cur_data)
                self._flush_event()
                if had:
                    return True
            elif line.startswith("event:"):
                self.cur_event = line[6:].strip()
            elif line.startswith("data:"):
                self.cur_data.append(line[5:].lstrip())
            # 以 done 事件或 [DONE] 判流完成，供调用方统计
            if self.cur_data and self.cur_data[-1].strip() == "[DONE]":
                self._flush_event()
                self.finished = True
                return False
        return None

    def pump(self, seconds: float) -> int:
        """持续读取 seconds 秒，返回新增事件数。"""
        before = len(self.events)
        end = time.monotonic() + seconds
        while time.monotonic() < end and not self.finished:
            self.read_next_event(min(0.5, max(0.05, end - time.monotonic())))
        return len(self.events) - before

    def close(self):
        try:
            self.conn.close()
        except Exception:
            pass


class MysqlCli:
    def __init__(self, mysql_bin: str = r"C:\Program Files\MySQL\MySQL Server 8.0\bin", default_db: str | None = None):
        self.default_db = default_db
        self.bin = mysql_bin
        self.exe_mysql = os.path.join(mysql_bin, "mysql.exe")
        self.exe_admin = os.path.join(mysql_bin, "mysqladmin.exe")
        self.exe_dump = os.path.join(mysql_bin, "mysqldump.exe")
        self.exe_binlog = os.path.join(mysql_bin, "mysqlbinlog.exe")
        self.exe_mysqld = os.path.join(mysql_bin, "mysqld.exe")

    def run_tool(self, exe: str, args: list[str], input_bytes: bytes | None = None,
                 timeout: int = 300) -> subprocess.CompletedProcess:
        env = dict(os.environ)
        env["MYSQL_PWD"] = ""
        return subprocess.run([exe] + args, input=input_bytes, capture_output=True,
                              timeout=timeout, env=env)

    def sql(self, port: int, query: str, db: str | None = None, user: str = "root",
            password: str = "", check: bool = True, timeout: int = 120) -> subprocess.CompletedProcess:
        args = ["-h127.0.0.1", f"-P{port}", f"-u{user}", "--default-character-set=utf8mb4",
                "--batch", "--raw", "--skip-column-names", "-e", query]
        if db:
            args.append(db)
        env = dict(os.environ)
        env["MYSQL_PWD"] = password or ""
        p = subprocess.run([self.exe_mysql] + args, capture_output=True, timeout=timeout, env=env)
        if check and p.returncode != 0:
            raise RuntimeError(f"mysql {port} failed rc={p.returncode}: {p.stderr.decode('utf-8', 'replace')[:500]}\nSQL={query[:200]}")
        return p

    def query_rows(self, port: int, query: str, db: str | None = None) -> list[list[str]]:
        p = None
        for attempt in range(3):
            try:
                p = self.sql(port, query, db)
                break
            except RuntimeError as e:
                msg = str(e)
                transient = any(tok in msg for tok in ("ERROR 2003", "10048", "10054", "10053", "Lost connection", "Server has gone away"))
                is_read = query.lstrip().upper().startswith(("SELECT", "SHOW"))
                if not transient or not is_read or attempt == 2:
                    raise
                time.sleep(0.3)
        out = p.stdout.decode("utf-8", "replace").strip("\n")
        if not out:
            return []
        return [line.split("\t") for line in out.splitlines()]

    def scalar(self, port: int, query: str, db: str | None = None) -> str:
        rows = self.query_rows(port, query, db)
        if not rows or not rows[0]:
            return ""
        return rows[0][0]


class JavaAppProcess:
    def __init__(self, java_exe: str, jar_path: str, name: str, port: int, node_id: str,
                 workdir: str, extra_app_args: list[str] | None = None,
                 extra_env: dict | None = None):
        self.java_exe = java_exe
        self.jar_path = jar_path
        self.name = name
        self.port = port
        self.node_id = node_id
        self.workdir = workdir
        self.extra_app_args = list(extra_app_args or [])
        self.extra_env = dict(extra_env or {})
        self.proc: subprocess.Popen | None = None
        self.stdout_handle = None
        self.log_path = os.path.join(workdir, f"{name}.stdout.log")

    def start(self, extra_app_args: list[str] | None = None, replace_extra: bool = False):
        os.makedirs(self.workdir, exist_ok=True)
        env = dict(os.environ)
        env.pop("SERVER__PORT", None)
        env["KAOYAN_STUDIO_PORT"] = str(self.port)
        env["KAOYAN_NODE_ID"] = self.node_id
        env["KAOYAN_LOG_FILE"] = os.path.join(self.workdir, f"{self.name}.app.log")
        env.setdefault("JAVA_HOME", r"D:\0\jdks\jdk-21.0.12.1")
        env["TEMP"] = os.path.join(self.workdir, "tmp")
        env["TMP"] = env["TEMP"]
        os.makedirs(env["TEMP"], exist_ok=True)
        env.update(self.extra_env)
        app_args = list(self.extra_app_args if replace_extra else [])
        app_args += list(extra_app_args or self.extra_app_args)
        # 同名 --key=value 去重保留最后一个（避免 Spring 多值逗号拼接导致布尔转换失败）
        last_pos = {}
        for i, a in enumerate(app_args):
            key = a.split("=", 1)[0] if a.startswith("--") else f"__pos{i}"
            last_pos[key] = i
        app_args = [a for i, a in enumerate(app_args) if last_pos[a.split("=", 1)[0] if a.startswith("--") else f"__pos{i}"] == i]
        env.pop("JAVA_TOOL_OPTIONS", None)
        env.pop("MAVEN_OPTS", None)
        cmd = [
            self.java_exe, "-Xms256m", "-Xmx1280m",
            f"-Djava.io.tmpdir={env['TEMP']}",
            "-Dfile.encoding=UTF-8",
            "-jar", self.jar_path,
            f"--server.port={self.port}",
            f"--kaoyan.node.id={self.node_id}",
            f"--logging.file.name={env['KAOYAN_LOG_FILE']}",
        ] + app_args
        self.stdout_handle = open(self.log_path, "ab", buffering=0)
        self.proc = subprocess.Popen(cmd, cwd=self.workdir, env=env,
                                     stdout=self.stdout_handle, stderr=subprocess.STDOUT)
        return self.proc.pid

    def is_running(self) -> bool:
        return self.proc is not None and self.proc.poll() is None

    def wait_ready(self, timeout: float = 120.0) -> float:
        t0 = time.monotonic()
        last_err = ""
        while time.monotonic() - t0 < timeout:
            if not self.is_running():
                raise RuntimeError(f"{self.name} exited early rc={self.proc.returncode}; see {self.log_path}\n{self.tail_log(40)}")
            try:
                c = HttpClient(f"http://127.0.0.1:{self.port}", timeout=3)
                st, data, _ = c.get("/api/health", timeout=3)
                if st == 200 and isinstance(data, dict):
                    d = data.get("data") or data
                    if isinstance(d, dict) and d.get("status") == "UP":
                        return round(time.monotonic() - t0, 3)
            except Exception as e:
                last_err = str(e)
            time.sleep(0.5)
        raise RuntimeError(f"{self.name} not ready within {timeout}s ({last_err})\n{self.tail_log(40)}")

    def tail_log(self, lines: int = 30) -> str:
        try:
            with open(self.log_path, "rb") as f:
                txt = f.read().decode("utf-8", "replace")
            return "\n".join(txt.splitlines()[-lines:])
        except Exception as e:
            return f"<cannot read log: {e}>"

    def kill_hard(self) -> float:
        """模拟进程宕机：Windows TerminateProcess / taskkill /F（非优雅停机）。"""
        t0 = time.time()
        if self.proc is not None:
            subprocess.run(["taskkill", "/F", "/PID", str(self.proc.pid), "/T"],
                           capture_output=True, timeout=30)
            try:
                self.proc.wait(timeout=15)
            except Exception:
                pass
        if self.stdout_handle:
            try:
                self.stdout_handle.close()
            except Exception:
                pass
        return t0

    def graceful_kill_pid(self, pid: int) -> float:
        t0 = time.time()
        subprocess.run(["taskkill", "/F", "/PID", str(pid), "/T"], capture_output=True, timeout=30)
        return t0
