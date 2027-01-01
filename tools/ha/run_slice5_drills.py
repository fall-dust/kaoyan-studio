# -*- coding: utf-8 -*-
"""
切片 5 多节点与生产验收总编排演练（仅 Python 标准库 + 本机沙箱 MySQL 13307/13308）。

安全边界（硬编码护栏）：
- 只允许连接 13307 / 13308 / 13311 沙箱 MySQL，脚本主动校验端口不在禁用列表（3306 等）；
- Spring Boot 仅绑定 127.0.0.1:18789 / 18790，MySQL 经 13309 TCP 代理访问主库，LB 在 18800；
- 假模型在 127.0.0.1:19099，不产生任何外部付费 API 调用；
- 所有数据、日志、上传、报告目录全部隔离在 --workdir（默认 E:/0/ks-ha-slice5/drills/run-...）。

用法：
  python tools/ha/run_slice5_drills.py [--workdir E:/0/ks-ha-slice5/drills/run-xxx]
输出：
  <workdir>/slice5-drill-report.json（每完成一个阶段立即落盘）
"""
from __future__ import annotations

import argparse
import json
import os
import shutil
import socket
import statistics
import subprocess
import sys
import threading
import time
import traceback
import urllib.request
import uuid
from datetime import datetime
from pathlib import Path

from ha_common import HttpClient, JavaAppProcess
from mysql_ha_drill import MysqlHaDrill, percentile, os_pid_for_port

FORBIDDEN_DB_PORTS = {3306}


def assert_safe_port(port: int):
    if port in FORBIDDEN_DB_PORTS or port < 10000:
        raise RuntimeError(f"refuse non-sandbox DB port {port}")


class DrillBook:
    def __init__(self, out_file: Path):
        self.out_file = out_file
        self.data = {
            "startedAt": datetime.now().isoformat(timespec="seconds"),
            "finishedAt": None,
            "environment": {},
            "phases": {},
            "checks": [],
            "knownLimitations": [],
            "notMeasured": [
                "Qdrant 三节点集群副本自动切换（本机无 Docker 且无运行中的 Qdrant；默认向量后端 local-mysql 已在共享 MySQL 实测）",
                "跨物理机/跨可用区故障域隔离与真实网络分区（全部组件在同一台 Windows 主机回环地址模拟）",
                "外部共享存储 NFS/SMB 多机挂载（本机多节点共用同一目录模拟共享存储）",
                "Windows 服务级优雅停机（SIGTERM）下的连接排空时长（Windows TerminateProcess/taskkill 为硬杀）",
                "HikariCP 连接池瞬时 in-use 峰值（未暴露 metrics 端点，避免为压测扩大暴露面）",
                "外部商业大模型 API 的真实 token 计费成本（演练全程使用本地假模型，外部支出实测为 0）",
            ],
        }
        self._lock = threading.Lock()

    def check(self, name: str, passed: bool, detail=None):
        item = {"name": name, "passed": bool(passed), "detail": detail}
        with self._lock:
            self.data["checks"].append(item)
        print(f"[CHECK] {'PASS' if passed else 'FAIL'} {name}" + (f" -> {str(detail)[:300]}" if detail is not None else ""), flush=True)
        self.save()
        return bool(passed)

    def phase(self, name: str, value):
        with self._lock:
            self.data["phases"][name] = value
        self.save()

    def limitation(self, key: str, detail):
        with self._lock:
            self.data["knownLimitations"].append({"key": key, "measuredDetail": detail})
        self.save()

    def save(self):
        with self._lock:
            self.data["finishedAt"] = datetime.now().isoformat(timespec="seconds")
            tmp = Path(str(self.out_file) + ".tmp")
            tmp.write_text(json.dumps(self.data, ensure_ascii=False, indent=2, default=str), encoding="utf-8")
            os.replace(tmp, self.out_file)


def http_json(url: str, method: str = "GET", body=None, timeout: float = 10.0):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"}, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.status, json.loads(resp.read().decode("utf-8"))


def me_authenticated(data) -> bool:
    return isinstance(data, dict) and data.get("data") is not None


def wait_http_ok(url: str, timeout: float = 20.0) -> bool:
    end = time.time() + timeout
    while time.time() < end:
        try:
            st, _ = http_json(url, timeout=3.0)
            if st == 200:
                return True
        except Exception:
            pass
        time.sleep(0.3)
    return False


class Slice5Runner:
    def __init__(self, args):
        self.args = args
        self.workdir = Path(args.workdir)
        self.workdir.mkdir(parents=True, exist_ok=True)
        self.book = DrillBook(self.workdir / "slice5-drill-report.json")
        self.cli_dir = args.mysql_bin
        self.mha = MysqlHaDrill(str(self.workdir / "mysql"), db=args.db,
                                primary_port=13307, replica_port=13308, pitr_port=13311,
                                proxy_control_port=13310, mysql_bin=self.cli_dir)
        assert_safe_port(13307)
        assert_safe_port(13308)
        assert_safe_port(13311)

        self.java_exe = args.java_exe
        self.jar = args.jar
        self.shared_data = self.workdir / "shared-data"
        self.children: list[subprocess.Popen] = []
        self.nodes: dict[str, JavaAppProcess] = {}
        self.clients: dict[tuple[str, str], HttpClient] = {}
        self.uids: dict[str, str] = {}
        self.alice_qids: list[int] = []
        self.node_a_port = 18789
        self.node_b_port = 18790
        self.lb_port = 18800
        self.fake_port = 19099

    # ---------- 进程管理 ----------
    def spawn_tool(self, script_name: str, extra: list[str], log_name: str) -> subprocess.Popen:
        script = str(Path(__file__).resolve().parent / script_name)
        lf = open(self.workdir / log_name, "ab", buffering=0)
        p = subprocess.Popen([sys.executable, "-B", script] + extra,
                             cwd=str(self.workdir), stdout=lf, stderr=subprocess.STDOUT)
        self.children.append(p)
        return p

    def node_env_args(self, node_id: str):
        db_url = (f"jdbc:mysql://127.0.0.1:13309/{self.args.db}"
                  "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
                  "&rewriteBatchedStatements=true&connectTimeout=5000&socketTimeout=20000")
        app_args = [
            f"--spring.datasource.url={db_url}",
            "--spring.datasource.username=root",
            "--spring.datasource.password=",
            "--spring.datasource.hikari.maximum-pool-size=16",
            "--spring.datasource.hikari.minimum-idle=2",
            "--kaoyan.kb.worker.enabled=true",
            "--kaoyan.kb.worker.interval-ms=3000",
            "--kaoyan.kb.worker.initial-delay-ms=10000",
            "--kaoyan.ai.run.worker.enabled=true",
            "--kaoyan.ai.run.worker.interval-ms=2500",
            "--kaoyan.ai.run.worker.initial-delay-ms=10000",
            "--kaoyan.ai.chat.stream-lease-seconds=8",
            "--kaoyan.ai.chat.stream-poll-ms=200",
            "--kaoyan.tutor.lease-seconds=20",
            "--kaoyan.kb.vector.enabled=true",
            f"--kaoyan.data-dir={self.shared_data}",
            f"--kaoyan.upload-dir={self.shared_data / 'uploads'}",
            f"--kaoyan.report-dir={self.shared_data / 'reports'}",
            f"--kaoyan.report-eng-dir={self.shared_data / 'reports-en'}",
        ]
        env = {
            "KAOYAN_STUDIO_DATA_DIR": str(self.shared_data),
            "KAOYAN_STUDIO_UPLOAD_DIR": str(self.shared_data / "uploads"),
            "KAOYAN_STUDIO_REPORT_DIR": str(self.shared_data / "reports"),
            "KAOYAN_STUDIO_REPORT_ENG_DIR": str(self.shared_data / "reports-en"),
            "KAOYAN_AI_SECRET": "HaSlice5DrillSecret0123456789abcdef",
            "KAOYAN_OWNER_PASSWORD": "HaOwnerDrill2027!",
        }
        return app_args, env

    def start_node(self, key: str, port: int, node_id: str, extra_args: list[str] | None = None) -> JavaAppProcess:
        common, env = self.node_env_args(node_id)
        extra_args = list(extra_args or [])
        if extra_args:
            # 后出现的 --key=value 在 Spring Boot SimpleCommandLinePropertySource 中取最后一个生效（Spring 取最后一个）
            common = common + extra_args
        np = JavaAppProcess(self.java_exe, self.jar, key, port, node_id,
                            str(self.workdir / key), extra_app_args=common, extra_env=env)
        existing_pid = os_pid_for_port(port)
        if existing_pid is not None:
            assert port > 10000
            subprocess.run(["taskkill", "/F", "/PID", str(existing_pid), "/T"], capture_output=True, timeout=10)
            tw = time.time()
            while time.time() - tw < 10 and os_pid_for_port(port) is not None:
                time.sleep(0.2)
        np.start()
        np.wait_ready(timeout=150)
        self.nodes[key] = np
        return np

    def stop_all_spawned(self):
        for np in list(self.nodes.values()):
            try:
                if np.is_running():
                    np.kill_hard()
            except Exception:
                pass
        for p in reversed(self.children):
            try:
                if p.poll() is None:
                    subprocess.run(["taskkill", "/F", "/PID", str(p.pid), "/T"], capture_output=True, timeout=10)
            except Exception:
                pass
        for pt in (self.node_a_port, self.node_b_port, self.lb_port, self.fake_port, 13309, 13310):
            try:
                pid = os_pid_for_port(pt)
                if pid is not None and pt > 10000:
                    subprocess.run(["taskkill", "/F", "/PID", str(pid), "/T"], capture_output=True, timeout=10)
            except Exception:
                pass

    # ---------- 用户与模型准备 ----------
    def setup_users_and_provider(self):
        pwd = "HaDrillPass2027!"
        for uname in ("ha_alice", "ha_bob", "ha_kick"):
            c = HttpClient(f"http://127.0.0.1:{self.node_a_port}")
            st, data, _ = c.post("/api/auth/register", {
                "username": uname, "displayName": uname, "password": pwd, "confirmPassword": pwd,
            })
            print(f"[register] {uname} status={st}", flush=True)
            row = self.mha.cli.query_rows(13307, f"SELECT id FROM studio_sys_user WHERE username='{uname}'", db=self.args.db)
            if not row:
                raise RuntimeError(f"register failed for {uname}: {st} {data}")
            uid = row[0][0]
            self.uids[uname] = uid
            # 先探测角色关联表真实列名，确保 LEARNER 角色（角色 id=3）已授予
            cols = [r[0] for r in self.mha.cli.query_rows(
                13307, f"SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='{self.args.db}' AND TABLE_NAME='studio_sys_user_role'")]
            uid_col = "user_id" if "user_id" in cols else ("uid" if "uid" in cols else cols[0])
            cnt = int(self.mha.cli.scalar(13307, f"SELECT COUNT(*) FROM studio_sys_user_role WHERE `{uid_col}`='{uid}' AND role_id=3", db=self.args.db) or "0")
            if cnt == 0:
                self.mha.cli.sql(13307, f"INSERT IGNORE INTO studio_sys_user_role(`{uid_col}`, role_id) VALUES('{uid}', 3)", db=self.args.db)
            for node_key, port in (("a", self.node_a_port), ("b", self.node_b_port)):
                cl = HttpClient(f"http://127.0.0.1:{port}")
                st_l, data_l = cl.login(uname, pwd)
                if st_l != 200:
                    raise RuntimeError(f"login failed {uname} on {node_key}: {st_l} {data_l}")
                self.clients[(uname, node_key)] = cl

        # 假模型 provider 对 Alice / Bob 各自激活（密钥密文经共享 KAOYAN_AI_SECRET 可跨节点解密）
        for uname in ("ha_alice", "ha_bob"):
            cl = self.clients[(uname, "a")]
            st, data, _ = cl.post("/api/ai/providers", {
                "name": f"ha-fake-{uname}", "baseUrl": f"http://127.0.0.1:{self.fake_port}/v1",
                "model": "fake-ha-model", "apiKeyInput": "sk-ha-local-drill-key", "enabled": True,
            })
            pid = ((data or {}).get("data") or {}).get("id") if isinstance(data, dict) else None
            if st != 200 or not pid:
                raise RuntimeError(f"create provider failed for {uname}: {st} {data}")
            st2, data2, _ = cl.post(f"/api/ai/providers/{pid}/activate")
            if st2 != 200:
                raise RuntimeError(f"activate provider failed for {uname}: {st2} {data2}")

        # Alice 名下插入 3 道测试题供 note draft 关联（SQL 直插沙箱库）
        uid_a = self.uids["ha_alice"]
        qids = []
        for i in range(3):
            qid = f"HA-S5-Q-{uuid.uuid4().hex[:10]}"
            self.mha.cli.sql(13307,
                             f"INSERT INTO studio_question(qid, q_type, chapter_name, stem_md, max_score, scope_type, uid, created_by) "
                             f"VALUES('{qid}', 'choice', 'HA章节', 'HA matrix eigenvalue question body {i}', 2, 'USER', '{uid_a}', '{uid_a}')", db=self.args.db)
            qids.append(int(self.mha.cli.scalar(13307, f"SELECT id FROM studio_question WHERE qid='{qid}'", db=self.args.db)))
        self.alice_qids = qids

        # 确认 Flyway 已到 V89
        fv = self.mha.cli.scalar(13307, "SELECT MAX(CAST(version AS UNSIGNED)) FROM studio_flyway_schema_history WHERE success=1", db=self.args.db)
        self.book.check("flyway_migrated_to_V89", fv == "89", {"maxSuccessVersion": fv})
        # 模型密钥跨实例解密验证：在 B 节点创建 Alice 会话并查看配置可用性（直接调流式前置由 SSE 阶段验证）

    def client(self, user: str, where: str) -> HttpClient:
        return self.clients[(user, where)]

    # ---------- 阶段 1：跨节点 SSE ----------
    def phase_sse(self) -> dict:
        out = {}
        alice_a = self.client("ha_alice", "a")
        alice_b = self.client("ha_alice", "b")
        stream_lease_sec = 8

        # 1) 跨节点并发互斥 + 跨节点停止部分落库
        st, d, _ = alice_a.post("/api/ai/chat/sessions", {"title": "HA-SSE-cross-node-1"})
        sid1 = (d.get("data") or {}).get("id")
        alice_a.post(f"/api/ai/chat/sessions/{sid1}/messages", {"content": "__SLOW__ 请详细讲解矩阵特征值求法"})
        s1 = alice_a.open_sse(f"/api/ai/chat/stream?sessionId={sid1}&useKnowledge=false", timeout=30)
        out["stream1Status"] = s1.status
        out["stream1Node"] = s1.headers.get("x-studio-node")
        pump_err = []
        def pump1():
            try:
                while not s1.finished:
                    r = s1.read_next_event(5.0)
                    if r is None and s1.finished:
                        break
            except Exception as e:
                pump_err.append(str(e))
        th = threading.Thread(target=pump1, daemon=True)
        th.start()

        # 等租约落库生效
        owner_set = False
        for _ in range(40):
            row = self.mha.cli.query_rows(13307, f"SELECT COALESCE(stream_owner,'') FROM studio_ai_chat_session WHERE id={sid1}", db=self.args.db)
            if row and row[0][0]:
                owner_set = True
                break
            time.sleep(0.05)
        s_dup = alice_b.open_sse(f"/api/ai/chat/stream?sessionId={sid1}&useKnowledge=false", timeout=10)
        dup_body = s_dup.resp.read().decode("utf-8", "replace") if s_dup.status != 200 else ""
        s_dup.close()

        # 在 B 节点停止 A 节点的流
        t_stop0 = time.time()
        st_stop, _data_stop, _ = alice_b.post(f"/api/ai/chat/sessions/{sid1}/stop")
        t_stop1 = time.time()
        th.join(timeout=15)
        end_lat = time.time() - t_stop1
        s1.close()

        time.sleep(0.5)
        msg_rows = self.mha.cli.query_rows(
            13307, f"SELECT LENGTH(content), content FROM studio_ai_chat_message WHERE session_id={sid1} AND role='assistant'", db=self.args.db)
        stream_owner_after = self.mha.cli.scalar(13307, f"SELECT COALESCE(stream_owner,'NULL') FROM studio_ai_chat_session WHERE id={sid1}", db=self.args.db)
        partial_ok = len(msg_rows) == 1 and int(msg_rows[0][0]) > 0
        out.update({
            "streamOwnerAcquiredInDb": owner_set,
            "duplicateStreamOnNodeBStatus": s_dup.status,
            "duplicateStreamBody": dup_body[:200],
            "stopHttpStatusOnNodeB": st_stop,
            "stopToStreamEndSeconds": round(end_lat, 3),
            "assistantRowCount": len(msg_rows),
            "assistantLengths": [int(r[0]) for r in msg_rows],
            "pumpError": pump_err,
            "streamOwnerAfterEnd": stream_owner_after,
        })
        self.book.check("sse_stream_acquired_on_A_and_blocked_duplicate_on_B", owner_set and out["stream1Status"] == 200 and s_dup.status == 409, out)
        self.book.check("sse_cross_node_stop_terminates_stream_and_saves_partial_once",
                        st_stop == 200 and end_lat < 8.0 and partial_ok and stream_owner_after in ("", "NULL"), out)

        # 2) 硬杀流持有节点 A，租约过期后存活节点 B 可重新接管该会话生成
        st, d, _ = alice_a.post("/api/ai/chat/sessions", {"title": "HA-SSE-crash-takeover"})
        sid2 = (d.get("data") or {}).get("id")
        alice_a.post(f"/api/ai/chat/sessions/{sid2}/messages", {"content": "__SLOW__ crash takeover stream test"})
        s2 = alice_a.open_sse(f"/api/ai/chat/stream?sessionId={sid2}&useKnowledge=false", timeout=25)
        for _ in range(60):
            row = self.mha.cli.query_rows(13307, f"SELECT COALESCE(stream_owner,'') FROM studio_ai_chat_session WHERE id={sid2}", db=self.args.db)
            if row and row[0][0]:
                break
            time.sleep(0.05)
        t_kill = time.time()
        self.nodes["node-a"].kill_hard()
        # 轮询直到 B 能真正建立新流（租约过期后 DB CAS 放行）
        takeover_ok = False
        takeover_status = None
        new_stream_done = False
        t_b_ready = None
        while time.time() - t_kill < stream_lease_sec + 15:
            s_new = alice_b.open_sse(f"/api/ai/chat/stream?sessionId={sid2}&useKnowledge=false", timeout=20)
            takeover_status = s_new.status
            if s_new.status == 200:
                t_b_ready = time.time() - t_kill
                # 等 B 的新流完成
                deadline = time.time() + 25
                while time.time() < deadline and not s_new.finished:
                    s_new.read_next_event(5.0)
                new_stream_done = s_new.finished or len(s_new.chunks) > 0
                s_new.close()
                takeover_ok = True
                break
            s_new.close()
            time.sleep(0.4)
        s2.close()
        time.sleep(0.3)
        asst_cnt_sid2 = int(self.mha.cli.scalar(13307, f"SELECT COUNT(*) FROM studio_ai_chat_message WHERE session_id={sid2} AND role='assistant'", db=self.args.db) or "0")
        out["crashTakeover"] = {
            "streamHolderNode": s2.headers.get("x-studio-node"),
            "killedNode": "ha-node-a",
            "leaseSecondsConfigured": stream_lease_sec,
            "timeFromKillToNodeBStreamOpenSec": round(t_b_ready, 3) if t_b_ready is not None else None,
            "lastAcquireHttpStatus": takeover_status,
            "nodeBNewStreamCompleted": new_stream_done,
            "assistantMessagesAfter": asst_cnt_sid2,
            "note": "Windows taskkill /F 硬杀 A，无机会执行 finally 释放租约，B 必须等待 DB 租约自然到期后 CAS 接管",
        }
        self.book.check("sse_holder_crash_recovers_via_lease_expiry_on_surviving_node",
                        takeover_ok and new_stream_done and (t_b_ready or 0) <= stream_lease_sec + 5, out["crashTakeover"])

        # 重启 A 节点恢复双节点拓扑
        self.start_node("node-a", self.node_a_port, "ha-node-a")
        out["nodeARestartReadySec"] = "ready"
        self.book.save()
        return out

    # ---------- 阶段 2：LB 会话亲和、探活与本地会话失效边界 ----------
    def phase_lb_and_session_boundary(self) -> dict:
        self.ensure_spring_nodes_alive()
        out = {}
        lb_url = f"http://127.0.0.1:{self.lb_port}"
        pwd = "HaDrillPass2027!"
        lb_client = HttpClient(lb_url)
        st_l, _ = lb_client.login("ha_alice", pwd)
        nodes_seen = []
        statuses = []
        for _ in range(12):
            st, _d, rh = lb_client.get("/api/auth/me")
            statuses.append(st)
            hdr = {k.lower(): v for k, v in rh}
            nodes_seen.append(hdr.get("x-studio-node"))
        distinct_nodes = sorted(set(nodes_seen))

        # 负对照：A 直连登录拿会话 Cookie，该 Cookie 在 A 上 data 非空，直接拿给 B 应 data 为 null（HttpSession 单机内存）
        alice_a = HttpClient(f"http://127.0.0.1:{self.node_a_port}")
        alice_a.login("ha_alice", pwd)
        a_session = alice_a.cookies.get("KS_SESSION")
        st_self, d_self, rh_self = alice_a.get("/api/auth/me")
        hdr_self = {k.lower(): v for k, v in rh_self}
        bare_b = HttpClient(f"http://127.0.0.1:{self.node_b_port}")
        bare_b.cookies = {"KS_SESSION": a_session} if a_session else {}
        st_cross, d_cross, rh_cross = bare_b.get("/api/auth/me")
        hdr_cross = {k.lower(): v for k, v in rh_cross}
        cross_data = d_cross.get("data") if isinstance(d_cross, dict) else d_cross
        self_data = d_self.get("data") if isinstance(d_self, dict) else d_self
        out["httpSessionLocalOnlyNegativeControl"] = {
            "sessionIssuedByNode": hdr_self.get("x-studio-node"),
            "presentedDirectlyToNode": hdr_cross.get("x-studio-node"),
            "selfNodeAuthDataPresent": self_data is not None,
            "otherNodeDirectStatus": st_cross,
            "otherNodeAuthData": cross_data,
            "note": "GET /api/auth/me 未认证返回 HTTP 200 + data:null，因此以 data 是否非空判定认证态",
        }
        self.book.check("lb_cookie_affinity_keeps_authenticated_requests_on_session_owner_node",
                        st_l == 200 and all(s == 200 for s in statuses) and len(distinct_nodes) == 1, {
                            "loginStatus": st_l, "meStatuses": statuses, "servedNodes": nodes_seen})

        probe_nodes = []
        probe_sts = []
        for _ in range(40):
            st, _d, rh = HttpClient(lb_url).get("/api/health")
            probe_sts.append(st)
            hdr = {k.lower(): v for k, v in rh}
            probe_nodes.append(hdr.get("x-studio-node"))
        out["actuatorProbeStatus"] = HttpClient(f"http://127.0.0.1:{self.node_a_port}").get("/actuator/health/readiness")[0]
        out["lbHealthDistribution"] = {"statuses": repr(set(probe_sts)), "byNode": {n: probe_nodes.count(n) for n in set(probe_nodes)}}
        self.book.check("lb_spreads_non_session_traffic_across_both_nodes_and_readiness_probe_open",
                        all(s == 200 for s in probe_sts) and len(set(probe_nodes)) == 2 and out["actuatorProbeStatus"] == 200, out["lbHealthDistribution"])

        # 节点 B 硬杀，LB 摘除后 /api/health 持续 200 的收敛时间
        self.nodes["node-b"].kill_hard()
        t0 = time.time()
        samples = []
        errors_detail = []
        lb_snaps = []
        last_fail_ts = None
        saw_fail = False
        recovery_sec = None
        while time.time() - t0 < 15:
            err_s = None
            try:
                st, _d, _rh = HttpClient(lb_url, timeout=5).get("/api/health", timeout=5)
            except Exception as pe:
                st = -1
                err_s = f"{type(pe).__name__}: {pe}"
            ts = round(time.time() - t0, 3)
            samples.append((ts, st))
            if st != 200:
                saw_fail = True
                last_fail_ts = ts
                if len(errors_detail) < 10:
                    item = {"ts": round(ts, 3), "status": st, "error": err_s}
                    try:
                        _c, snap = http_json(f"{lb_url}/__lb/status", timeout=2)
                        item["lbBackendsHealth"] = {k: v.get("healthy") for k, v in (snap.get("backends") or {}).items()}
                    except Exception as e2:
                        item["lbStatusErr"] = str(e2)
                    errors_detail.append(item)
            elif saw_fail and last_fail_ts is not None and (ts - last_fail_ts) >= 1.5 and recovery_sec is None:
                after = [s for t, s in samples if t > last_fail_ts]
                if after and all(s == 200 for s in after):
                    recovery_sec = round(last_fail_ts, 3)
                    break
            time.sleep(0.15)
        out["lbNodeBFailover"] = {
            "lbHealthCheckIntervalSec": 1.0,
            "probeSamples": samples[:80],
            "totalProbeSamples": len(samples),
            "non200Samples": [[t, code] for t, code in samples if code != 200][:30],
            "non200Count": sum(1 for _t, code in samples if code != 200),
            "sampleErrors": errors_detail,
            "convergedLastFailureSecFromKillCompleted": recovery_sec,
            "lastStatus": samples[-1][1] if samples else None,
        }
        self.book.check("lb_removes_crashed_node_and_routes_all_traffic_to_survivor",
                        recovery_sec is not None and out["lbNodeBFailover"]["lastStatus"] == 200, out["lbNodeBFailover"])
        self.start_node("node-b", self.node_b_port, "ha-node-b")
        self.refresh_clients()

        # 本地会话注册表跨实例失效边界
        kick_a = HttpClient(f"http://127.0.0.1:{self.node_a_port}")
        kick_b = HttpClient(f"http://127.0.0.1:{self.node_b_port}")
        st_ka, _ = kick_a.login("ha_kick", pwd)
        st_kb, _ = kick_b.login("ha_kick", pwd)
        st_pw = kick_a.post("/api/auth/password", {"oldPassword": pwd, "newPassword": pwd + "New"})[0]
        time.sleep(0.5)
        st_ma, d_ma, _ = kick_a.get("/api/auth/me")
        st_mb, d_mb, _ = kick_b.get("/api/auth/me")
        me_a_authed = me_authenticated(d_ma) and st_ma == 200
        me_b_authed = me_authenticated(d_mb) and st_mb == 200
        kick_detail = {
            "loginOnNodeA": st_ka, "loginOnNodeB": st_kb,
            "changePasswordOnNodeAStatus": st_pw,
            "afterPasswordChangeSessionAStillAuthed": me_a_authed,
            "afterPasswordChangeSessionBStillAuthed": me_b_authed,
            "interpretation": "HttpSession 与 SessionRegistryImpl 均在单机内存；在 A 改密只注销 A 上已建立会话，B 上已签发会话仍有效，直到 B 会话过期或本地失效。跨实例即时吊销需接入 Spring Session(Redis/DB) 或网关会话版本校验。",
        }
        out["crossNodeSessionRevocation"] = kick_detail
        self.book.check("password_change_kicks_session_on_local_node_A", st_pw == 200 and not me_a_authed, kick_detail)
        self.book.limitation("cross_node_session_revocation_local_only_measured", kick_detail)
        # 恢复 ha_kick 密码保持环境整洁
        new_client = HttpClient(f"http://127.0.0.1:{self.node_a_port}")
        if new_client.login("ha_kick", pwd + "New")[0] == 200:
            new_client.post("/api/auth/password", {"oldPassword": pwd + "New", "newPassword": pwd})
        self.book.check("direct_node_B_cookie_from_other_node_not_authenticated_negative_control",
                        (self_data is not None and st_self == 200)
                        and ((st_cross == 200 and cross_data is None) or st_cross == 401),
                        out["httpSessionLocalOnlyNegativeControl"])
        return out

    # ---------- 阶段 3：AI Run 多实例幂等、跨节点确认、schema 门禁、Worker 崩溃恢复 ----------
    def phase_ai_runs(self) -> dict:
        self.ensure_spring_nodes_alive()
        out = {}
        alice_a = self.client("ha_alice", "a")
        alice_b = self.client("ha_alice", "b")
        base_ctx = {"questionIds": self.alice_qids[:2], "query": "矩阵特征值与特征向量 HA 演练"}

        # 1) 10 个并发运行（交错提交到 A/B）+ Worker 恢复器并发扫描 + 跨节点 confirm
        run_meta = []
        idem_first = None
        for i in range(10):
            cl = alice_a if i % 2 == 0 else alice_b
            key = f"ha-ai-run-{uuid.uuid4().hex[:12]}"
            if i == 0:
                idem_first = key
            st, d, _ = cl.post("/api/ai/v2/runs", {
                "kind": "copilot_note_draft", "title": f"HA笔记草稿{i}", "context": base_ctx, "idempotencyKey": key,
            })
            rid = ((d.get("data") or {}).get("runId")) if isinstance(d, dict) else None
            run_meta.append({"idx": i, "submittedTo": "a" if i % 2 == 0 else "b", "status": st, "runId": rid, "idem": key, "resp": d if st >= 400 else None})

        t0 = time.time()
        deadline = t0 + 150
        states = {}
        while time.time() < deadline:
            states = {}
            for m in run_meta:
                if not m["runId"]:
                    continue
                # 交替从不同节点查询，验证共享状态
                qc = alice_a if m["idx"] % 3 != 0 else alice_b
                try:
                    _st, dd, _ = qc.get(f"/api/ai/v2/runs/{m['runId']}", timeout=5)
                except Exception as ge:
                    dd = {"error": f"{type(ge).__name__}: {ge}"}
                rd = (dd or {}).get("data") or {} if isinstance(dd, dict) else {}
                states[m["runId"]] = rd
            pending = [r for r, v in states.items() if v.get("state") != "WAITING_CONFIRM"]
            if not pending and len(states) == len(run_meta):
                break
            time.sleep(1.0)
        print(f"[phase_ai_runs] read phase done in {round(time.time()-t0,1)}s states={list(v.get('state') for v in states.values())}", flush=True)
        ready_sec = round(time.time() - t0, 3)
        read_states = [v.get("state") for v in states.values()]
        draft_steps = [s for v in states.values() for s in (v.get("steps") or []) if s.get("key") == "draft"]
        ledger_counts = {}
        if all(m["runId"] for m in run_meta):
            id_list = ",".join(str(m["runId"]) for m in run_meta)
            rows = self.mha.cli.query_rows(13307, f"SELECT run_id, COUNT(*) FROM studio_ai_model_call_ledger WHERE run_id IN ({id_list}) AND step_id='draft' GROUP BY run_id", db=self.args.db)
            ledger_counts = {r[0]: int(r[1]) for r in rows}

        # 幂等重复提交同一 idempotencyKey
        dup_st, dup_d, _ = alice_b.post("/api/ai/v2/runs", {
            "kind": "copilot_note_draft", "title": "dup", "context": base_ctx, "idempotencyKey": idem_first,
        })
        first_rid = run_meta[0]["runId"]
        same_run_rows = self.mha.cli.scalar(13307, f"SELECT COUNT(*) FROM studio_ai_run WHERE idempotency_key='{idem_first}'", db=self.args.db)

        # 跨节点确认（提交在 A 的放 B 确认，反之亦然），并故意在 confirm 前释放/竞争时序靠数据库 CAS 串行
        confirm_results = []
        t_c0 = time.time()
        for m in run_meta:
            rid = m["runId"]
            target_c = alice_b if m["submittedTo"] == "a" else alice_a
            save_step = next((s for s in (states.get(rid, {}).get("steps") or []) if s.get("key") == "save"), None)
            body = {"argsHash": save_step.get("argsHash")} if save_step and save_step.get("argsHash") else {}
            st_c, d_c, _ = target_c.post(f"/api/ai/v2/runs/{rid}/confirm", body)
            confirm_results.append({"runId": rid, "status": st_c, "state": ((d_c or {}).get("data") or {}).get("state") if isinstance(d_c, dict) else None})

        print(f"[phase_ai_runs] confirm loop done statuses={[c['status'] for c in confirm_results]}", flush=True)
        # 等待全部终态 SUCCESS 与 resultRef
        t_w = time.time()
        final_states = {}
        while time.time() - t_w < 150:
            final_states = {}
            for m in run_meta:
                if not m["runId"]:
                    continue
                try:
                                    _st, dd, _ = alice_a.get(f"/api/ai/v2/runs/{m['runId']}", timeout=5)
                except Exception:
                                    dd = {}
                if not m['runId']:
                    continue
                final_states[m["runId"]] = (dd or {}).get("data") or {}
            if all(v.get("state") == "SUCCESS" for v in final_states.values()) and len(final_states) == len(run_meta):
                break
            time.sleep(1.0)

        print(f"[phase_ai_runs] final wait done states={[v.get('state') for v in final_states.values()]}", flush=True)
        result_refs = [v.get("resultRef") for v in final_states.values()]
        note_ids = []
        for rr in result_refs:
            if isinstance(rr, str) and rr.startswith("note:"):
                note_ids.append(rr.split(":", 1)[1])
        db_notes_ok = 0
        if note_ids:
            db_notes_ok = int(self.mha.cli.scalar(13307, f"SELECT COUNT(*) FROM studio_note WHERE id IN ({','.join(note_ids)}) AND uid='{self.uids['ha_alice']}'", db=self.args.db) or "0")

        out["batch"] = {
            "createStatuses": [m["status"] for m in run_meta],
            "allReachWaitingConfirm": all(s == "WAITING_CONFIRM" for s in read_states),
            "readPhaseWallSeconds": ready_sec,
            "readStates": read_states,
            "draftStepAttempts": [s.get("attempts") for s in draft_steps],
            "modelDraftLedgerCountByRun": ledger_counts,
            "duplicateIdempotencySubmitStatus": dup_st,
            "duplicateIdempotencyRowCountInDb": same_run_rows,
            "duplicateSubmitReturnedRunId": ((dup_d.get("data") or {}).get("runId")) if isinstance(dup_d, dict) else None,
            "firstRunId": first_rid,
            "crossNodeConfirmStatuses": confirm_results,
            "finalStates": [v.get("state") for v in final_states.values()],
            "finalResultRefs": result_refs,
            "distinctResultRefs": len(set(r for r in result_refs if r)),
            "notesFoundInDbForAlice": db_notes_ok,
            "confirmToSuccessWallSeconds": round(time.time() - t_c0, 3),
        }
        self.book.check("ai_run_multi_node_create_confirm_idempotent_and_exactly_once_note",
                        all(m["status"] == 202 and m["runId"] for m in run_meta)
                        and all(s == "WAITING_CONFIRM" for s in read_states)
                        and all(c["status"] == 200 for c in confirm_results)
                        and all(v.get("state") == "SUCCESS" for v in final_states.values())
                        and len(set(r for r in result_refs if r)) == 10
                        and db_notes_ok == 10
                        and same_run_rows == "1"
                        and all(v == 1 for v in ledger_counts.values()) and len(ledger_counts) == 10,
                        out["batch"])

        # 2) schema_version 门禁：克隆一行 schema_version=999 的 DRAFT，观察两个 Worker 都不认领
        cols_rows = self.mha.cli.query_rows(
            13307, f"SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='{self.args.db}' AND TABLE_NAME='studio_ai_run' AND EXTRA NOT LIKE '%auto_increment%' ORDER BY ORDINAL_POSITION")
        cols = [r[0] for r in cols_rows]
        sel_exprs = []
        for c in cols:
            if c == "idempotency_key":
                sel_exprs.append("CONCAT('ha-schema999-', UUID())")
            elif c == "schema_version":
                sel_exprs.append("999")
            elif c == "state":
                sel_exprs.append("'DRAFT'")
            elif c == "lease_until":
                sel_exprs.append("NULL")
            elif c == "lease_owner" or c == "worker_id":
                sel_exprs.append("NULL")
            else:
                sel_exprs.append(f"`{c}`")
        if first_rid is not None:
                    self.mha.cli.sql(13307, f"INSERT INTO studio_ai_run({','.join('`'+c+'`' for c in cols)}) SELECT {','.join(sel_exprs)} FROM studio_ai_run WHERE id={first_rid}", db=self.args.db)
        sid999 = self.mha.cli.scalar(13307, "SELECT id FROM studio_ai_run WHERE schema_version=999 ORDER BY id DESC LIMIT 1", db=self.args.db) if first_rid is not None else None
        time.sleep(7.0)
        st999 = self.mha.cli.scalar(13307, f"SELECT state FROM studio_ai_run WHERE id={sid999}", db=self.args.db) if sid999 else None
        step999 = self.mha.cli.scalar(13307, f"SELECT COUNT(*) FROM studio_ai_run_step WHERE run_id={sid999}", db=self.args.db) if sid999 else "-1"
        out["schemaVersionFence"] = {"insertedRunId": sid999, "stateAfter7s": st999, "stepsCreated": int(step999 or 0)}
        self.book.check("ai_run_worker_never_claims_unknown_schema_version_999",
                        st999 == "DRAFT" and int(step999 or 0) == 0, out["schemaVersionFence"])

        # 3) AI Run Worker 节点崩溃恢复（60s 租约 TTL + Worker 轮询）
        http_json(f"http://127.0.0.1:{self.fake_port}/__config", "POST", {"nonStreamDelayMs": 12000})
        st, d, _ = alice_a.post("/api/ai/v2/runs", {
            "kind": "copilot_note_draft", "title": "HA-crash-recovery-run",
            "context": {**base_ctx, "allowUnknownRetry": True},
            "idempotencyKey": f"ha-crash-{uuid.uuid4().hex[:10]}",
        })
        crash_rid = ((d.get("data") or {}).get("runId")) if isinstance(d, dict) else None
        # 等 RUNNING 且租约被某 worker 持有，同时确认是 A 进程内执行（A 上刚提交）
        claim_wid = None
        t_wait = time.time()
        while time.time() - t_wait < 15:
            row = self.mha.cli.query_rows(13307, f"SELECT COALESCE(worker_id,''), state FROM studio_ai_run WHERE id={crash_rid}", db=self.args.db)
            if row and row[0][0]:
                claim_wid = row[0][0]
                break
            time.sleep(0.1)
        # 等 1s 让步骤进入模型调用，再硬杀 A
        time.sleep(1.0)
        t_kill = time.time()
        self.nodes["node-a"].kill_hard()
        http_json(f"http://127.0.0.1:{self.fake_port}/__config", "POST", {"nonStreamDelayMs": 0})
        # B 的 AiRunWorker 在 lease_until 到期后 reclaimExpired 接管
        reclaimed_wid = None
        state_after_crash = None
        deadline = t_kill + 130
        while time.time() < deadline:
            row = self.mha.cli.query_rows(13307, f"SELECT COALESCE(worker_id,''), state FROM studio_ai_run WHERE id={crash_rid}", db=self.args.db)
            if row:
                wid, st_now = row[0][0], row[0][1]
                if st_now == "WAITING_CONFIRM":
                    state_after_crash = st_now
                    reclaimed_wid = wid
                    break
            time.sleep(0.5)
        rto_sec = round(time.time() - t_kill, 3)
        confirm_ok = False
        final_ref = None
        if state_after_crash == "WAITING_CONFIRM":
            _s, dd, _ = alice_b.get(f"/api/ai/v2/runs/{crash_rid}")
            rd = (dd or {}).get("data") or {}
            save_step = next((s for s in (rd.get("steps") or []) if s.get("key") == "save"), None)
            st_c, d_c, _ = alice_b.post(f"/api/ai/v2/runs/{crash_rid}/confirm",
                                        {"argsHash": save_step.get("argsHash")} if save_step and save_step.get("argsHash") else {})
            end_c = time.time() + 60
            while time.time() < end_c:
                _s2, dd2, _ = alice_b.get(f"/api/ai/v2/runs/{crash_rid}")
                rd2 = (dd2 or {}).get("data") or {}
                if rd2.get("state") == "SUCCESS":
                    confirm_ok = True
                    final_ref = rd2.get("resultRef")
                    break
                if rd2.get("state") in ("FAILED", "CANCELLED"):
                    break
                time.sleep(1.0)
        note_dup_count = None
        if final_ref and final_ref.startswith("note:"):
            nid = final_ref.split(":", 1)[1]
            note_dup_count = int(self.mha.cli.scalar(13307, f"SELECT COUNT(*) FROM studio_note WHERE id={nid} AND uid='{self.uids['ha_alice']}'", db=self.args.db) or "0")
        out["workerCrashRecovery"] = {
            "runId": crash_rid,
            "workerIdBeforeKill": claim_wid,
            "workerIdAfterReclaim": reclaimed_wid,
            "workerIdChanged": bool(claim_wid and reclaimed_wid and claim_wid != reclaimed_wid),
            "leaseTtlSeconds": 60,
            "rtoKillToWaitingConfirmSeconds": rto_sec,
            "stateAfterReclaim": state_after_crash,
            "crossNodeConfirmAfterCrashOk": confirm_ok,
            "resultRef": final_ref,
            "noteRowsForResultRef": note_dup_count,
        }
        self.book.check("ai_run_worker_crash_recovered_by_other_node_and_confirmed_once",
                        claim_wid is not None and state_after_crash == "WAITING_CONFIRM" and confirm_ok and note_dup_count == 1,
                        out["workerCrashRecovery"])
        self.start_node("node-a", self.node_a_port, "ha-node-a")
        self.refresh_clients()
        return out

    # ---------- 阶段 4：KB 跨节点索引、可见性、降级与隔离 ----------
    def phase_kb(self) -> dict:
        out = {}
        alice_a = self.client("ha_alice", "a")
        alice_b = self.client("ha_alice", "b")
        bob_b = self.client("ha_bob", "b")
        anchor = "XY784512 MATRIX FEATURE ANCHOR"
        content_md = (f"# 矩阵特征值与特征向量\n\n本段包含唯一检索锚点 {anchor}，用于跨实例向量索引与降级检索演练。"
                      "特征值定义 Ax = lambda x，通过 det(A - lambda I)=0 求特征多项式根，再代入线性方程组求基础解系。"
                      "特征向量必须非零，相似对角化要求有 n 个线性无关特征向量，实对称矩阵正交相似对角化。\n\n") * 6
        st, d, _ = alice_a.post("/api/kb/docs", {"title": "HA-KB-cross-node-doc", "contentMd": content_md})
        doc_id = ((d.get("data") or {}).get("id")) if isinstance(d, dict) else None
        if not doc_id:
            doc_id = self.mha.cli.scalar(13307, "SELECT MAX(id) FROM studio_kb_document WHERE title='HA-KB-cross-node-doc'", db=self.args.db)
        out["createDocStatus"] = st
        out["docId"] = int(doc_id) if doc_id else None
        # V1 新建文档只落原文，V2 检索依赖激活版本与向量索引，显式走 V2 sync-jobs 提交索引任务
        try:
            st_sync, d_sync, _ = alice_a.post("/api/kb/v2/sync-jobs", {"docId": int(doc_id), "kind": "UPSERT"}, timeout=40)
        except Exception as sync_err:
            st_sync, d_sync = -1, {"error": f"{type(sync_err).__name__}: {sync_err}"}
        out["syncJobsHttpStatus"] = st_sync
        out["syncJobData"] = (d_sync or {}).get("data") if isinstance(d_sync, dict) else d_sync

        indexed = False
        t0 = time.time()
        job_rows = []
        while time.time() - t0 < 45 and doc_id:
            vcnt = int(self.mha.cli.scalar(13307, f"SELECT COUNT(*) FROM studio_kb_vector WHERE doc_id={int(doc_id)}", db=self.args.db) or "0")
            active_rev = self.mha.cli.scalar(13307, f"SELECT COALESCE(active_revision_id,'') FROM studio_kb_document WHERE id={int(doc_id)}", db=self.args.db)
            job_rows = self.mha.cli.query_rows(13307, f"SELECT state, attempts FROM studio_kb_index_job WHERE doc_id={int(doc_id)} ORDER BY id", db=self.args.db)
            if vcnt > 0 and active_rev:
                indexed = True
                break
            time.sleep(0.5)
        index_sec = round(time.time() - t0, 3)
        out["indexVisibleAfterSec"] = index_sec
        out["indexJobs"] = job_rows

        time.sleep(0.5)
        st_s, d_s, _ = alice_b.post("/api/kb/v2/search", {"q": "XY784512 特征向量", "limit": 8})
        search_b = (d_s or {}).get("data") or {}
        # 契约字段：HybridRetriever.Result.toMap() 返回 items（前端 KbV2SearchResult.items 同口径）
        hits_b = search_b.get("items") or []
        hit_doc_ids = [h.get("docId") for h in hits_b if isinstance(h, dict)]
        bob_hits = ((bob_b.post("/api/kb/v2/search", {"q": "XY784512 特征向量", "limit": 8})[1] or {}).get("data") or {}).get("items") or []
        bob_hit_doc_ids = [h.get("docId") for h in bob_hits if isinstance(h, dict)]
        out["normalSearchOnB"] = {"httpStatus": st_s, "status": search_b.get("status"), "vectorGateway": search_b.get("vectorGateway"), "docIds": hit_doc_ids}
        out["normalSearchOnB"]["indexed"] = indexed
        out["normalSearchOnB"]["indexJobs"] = job_rows
        out["normalSearchOnB"]["sampleHitKeys"] = [sorted(h.keys())[:10] for h in hits_b[:2] if isinstance(h, dict)]

        out["crossUserSearchOnB"] = {"hitsCount": len(bob_hits), "containsAliceDoc": int(doc_id) in bob_hit_doc_ids if doc_id else None}
        self.book.check("kb_vector_indexed_by_worker_and_searchable_cross_node", indexed and int(doc_id) in hit_doc_ids, out["normalSearchOnB"])
        self.book.check("kb_private_doc_invisible_to_other_user_normal_mode", out["crossUserSearchOnB"]["containsAliceDoc"] is False, out["crossUserSearchOnB"])

        # 节点 B 以向量关闭模式重启，演练 DEGRADED_LEXICAL 下检索仍可用且跨用户隔离不破坏
        self.nodes["node-b"].kill_hard()
        self.start_node("node-b", self.node_b_port, "ha-node-b", extra_args=["--kaoyan.kb.vector.enabled=false"])
        alice_b2 = HttpClient(f"http://127.0.0.1:{self.node_b_port}")
        alice_b2.login("ha_alice", "HaDrillPass2027!")
        bob_b2 = HttpClient(f"http://127.0.0.1:{self.node_b_port}")
        bob_b2.login("ha_bob", "HaDrillPass2027!")
        st_dg, d_dg, _ = alice_b2.post("/api/kb/v2/search", {"q": "XY784512 特征向量", "limit": 8})
        dg_data = (d_dg or {}).get("data") or {}
        dg_hits = dg_data.get("items") or []
        dg_ids = [h.get("docId") for h in dg_hits if isinstance(h, dict)]
        bob_dg_hits = ((bob_b2.post("/api/kb/v2/search", {"q": "XY784512 特征向量", "limit": 8})[1] or {}).get("data") or {}).get("items") or []
        bob_dg_ids = [h.get("docId") for h in bob_dg_hits if isinstance(h, dict)]
        out["degradedOnB"] = {
            "httpStatus": st_dg, "status": dg_data.get("status"), "vectorGateway": dg_data.get("vectorGateway"),
            "degradation": dg_data.get("degradation"), "docIds": dg_ids, "containsAliceDoc": int(doc_id) in dg_ids if doc_id else False,
            "bobHitsCount": len(bob_dg_hits), "bobContainsAliceDoc": int(doc_id) in bob_dg_ids if doc_id else False,
        }
        self.book.check("vector_disabled_node_returns_DEGRADED_LEXICAL_with_hits_and_keeps_user_isolation",
                        dg_data.get("status") == "DEGRADED_LEXICAL" and out["degradedOnB"]["containsAliceDoc"] and not out["degradedOnB"]["bobContainsAliceDoc"],
                        out["degradedOnB"])
        # 恢复 B 节点向量正常模式
        self.nodes["node-b"].kill_hard()
        self.start_node("node-b", self.node_b_port, "ha-node-b")
        return out

    # ---------- 阶段 5：MySQL 复制 / 只读 / PITR ----------
    def phase_mysql_replication_pitr(self) -> dict:
        out = {}
        out["replicationSetup"] = self.mha.setup_replication()
        self.book.check("mysql_backup_ps1_parameterized_and_binlog_pos_recorded",
                        out["replicationSetup"]["seedBackup"]["sha256Match"] and bool(out["replicationSetup"]["seedBackup"]["metaSourceLogFile"]),
                        out["replicationSetup"]["seedBackup"])
        self.book.check("mysql_replication_running_from_seed_backup",
                        out["replicationSetup"]["ioRunning"] == "Yes" and out["replicationSetup"]["sqlRunning"] == "Yes",
                        {k: out["replicationSetup"][k] for k in ("replicaInitSeconds", "ioRunning", "sqlRunning")})

        ro = self.mha.test_replication_and_readonly()
        out["replicationAndReadOnly"] = ro
        self.book.check("mysql_replication_propagates_writes_and_non_super_write_blocked_on_readonly_replica",
                        len(ro["replicationLagSamplesMs"]) == 6 and ro["nonSuperReadOkOnReplica"]
                        and ro["nonSuperWriteRejectedOnReplica"] and ro["primaryWriteOk"], ro)

        pitr = self.mha.test_pitr()
        out["pitr"] = pitr
        # preCutoffCommittedRowsLost 成功值是整数 0（失败 -1），不能直接 all(values)（0 为假值）
        pitr_assert_ok = all(v is True for k, v in pitr["checks"].items() if k != "preCutoffCommittedRowsLost") \
            and pitr["checks"].get("preCutoffCommittedRowsLost") == 0
        self.book.check("mysql_pitr_recovers_backup_and_pre_cutoff_binlog_rolls_back_post_cutoff_mistake",
                        pitr_assert_ok and pitr["pitrInstanceShutdownCleanly"], {
                            "checks": pitr["checks"], "tagsAfterRestore": pitr["tagsAfterRestore"],
                            "timings": pitr["timings"], "rpo": pitr["rpo"]})
        self.book.phase("mysql_ha", out)
        return out

    # ---------- 阶段 6：性能、SSE 容量、成本实测 ----------
    def run_http_bench(self, url: str, method: str, path: str, body, duration: float, concurrency: int, cookies_pool: list[dict] | None = None):
        import http.client
        from urllib.parse import urlsplit
        u = urlsplit(url)
        stop_at = time.time() + duration
        lats = []
        statuses = []
        nodes = {}
        lock = threading.Lock()

        def worker(wid):
            cookie = cookies_pool[wid % len(cookies_pool)] if cookies_pool else {}
            conn = http.client.HTTPConnection(u.hostname, u.port, timeout=20)
            local_lat = []
            local_st = []
            local_nodes = {}
            try:
                while time.time() < stop_at:
                    payload = json.dumps(body).encode("utf-8") if body is not None else None
                    hdrs = {}
                    if payload:
                        hdrs["Content-Type"] = "application/json; charset=utf-8"
                    if cookie:
                        hdrs["Cookie"] = "; ".join(f"{k}={v}" for k, v in cookie.items())
                    t0 = time.perf_counter()
                    try:
                        conn.request(method, path, body=payload, headers=hdrs)
                        r = conn.getresponse()
                        _ = r.read()
                        ms = (time.perf_counter() - t0) * 1000.0
                        node_h = r.getheader("X-Studio-Node") or "unknown"
                        local_lat.append(ms)
                        local_st.append(r.status)
                        local_nodes[node_h] = local_nodes.get(node_h, 0) + 1
                    except Exception:
                        local_lat.append((time.perf_counter() - t0) * 1000.0)
                        local_st.append(-1)
                        try:
                            conn.close()
                        except Exception:
                            pass
                        conn = http.client.HTTPConnection(u.hostname, u.port, timeout=20)
            finally:
                try:
                    conn.close()
                except Exception:
                    pass
            with lock:
                lats.extend(local_lat)
                statuses.extend(local_st)
                for k, v in local_nodes.items():
                    nodes[k] = nodes.get(k, 0) + v

        ths = [threading.Thread(target=worker, args=(i,), daemon=True) for i in range(concurrency)]
        t0 = time.time()
        for t in ths:
            t.start()
        for t in ths:
            t.join(timeout=duration + 25)
        real_dur = time.time() - t0
        ls = sorted(lats)
        total = len(statuses)
        ok = sum(1 for s in statuses if 200 <= s < 300)
        return {
            "url": url, "path": path, "concurrency": concurrency, "configuredDurationSec": duration,
            "measuredWindowSec": round(real_dur, 3), "totalRequests": total, "successRequests": ok,
            "errorRatePct": round(100.0 * (total - ok) / total, 3) if total else 100.0,
            "rps": round(total / real_dur, 2) if real_dur > 0 else 0.0,
            "successRps": round(ok / real_dur, 2) if real_dur > 0 else 0.0,
            "p50Ms": percentile(ls, 0.50), "p95Ms": percentile(ls, 0.95), "p99Ms": percentile(ls, 0.99),
            "maxMs": round(max(ls), 2) if ls else 0.0,
            "byNodeHeader": nodes,
            "note": "Python 线程发压机与被测 Spring Boot 同机共享 CPU，结果为本机回环相对参考值而非生产硬件容量上限。",
        }

    def phase_performance_capacity(self) -> dict:
        out = {}
        # 预热少量请求
        for _ in range(10):
            HttpClient(f"http://127.0.0.1:{self.node_a_port}").get("/api/health")

        out["httpHealthSingleNode"] = self.run_http_bench(
            f"http://127.0.0.1:{self.node_a_port}", "GET", "/api/health", None, 8.0, 16)
        out["httpHealthDualViaLb"] = self.run_http_bench(
            f"http://127.0.0.1:{self.lb_port}", "GET", "/api/health", None, 8.0, 16)

        # KB 检索：单节点 vs 多会话经 LB（收集 8 个已登录 Cookie 会话观察分布）
        alice_a = self.client("ha_alice", "a")
        ck_single = [dict(alice_a.cookies)]
        cookie_pool = []
        for i in range(8):
            uname = "ha_alice" if i % 2 == 0 else "ha_bob"
            cl = HttpClient(f"http://127.0.0.1:{self.lb_port}")
            cl.login(uname, "HaDrillPass2027!")
            cookie_pool.append(dict(cl.cookies))
        # 确保 XSRF 非必需（/search 是 POST 会走 CSRF 校验！CookieCsrfTokenRepository 要求 X-XSRF-TOKEN 头）
        # 因此用 GET /api/ai/chat/sessions（带鉴权只读接口）或 GET /api/kb/docs 测多会话吞吐更干净，再单独测 POST 检索带 token。
        out["httpAuthSessionsSingleNode"] = self.run_http_bench(
            f"http://127.0.0.1:{self.node_a_port}", "GET", "/api/ai/chat/sessions", None, 8.0, 12,
            cookies_pool=[dict(alice_a.cookies)])
        out["httpAuthSessionsMultiSessionViaLb"] = self.run_http_bench(
            f"http://127.0.0.1:{self.lb_port}", "GET", "/api/ai/chat/sessions", None, 8.0, 12,
            cookies_pool=cookie_pool)

        # SSE 并发容量与数据库压力：24 条慢流并发跨 LB
        mysql_bin = self.mha.cli
        idle_q0 = int(mysql_bin.query_rows(13307, "SHOW GLOBAL STATUS LIKE 'Questions'")[0][1])
        time.sleep(5.0)
        idle_q1 = int(mysql_bin.query_rows(13307, "SHOW GLOBAL STATUS LIKE 'Questions'")[0][1])
        idle_qps = round((idle_q1 - idle_q0) / 5.0, 2)

        # 8 个经 LB 登录的会话 Cookie（保证 KS_SESSION 在 LB 亲和哈希指向的节点内存里真实存在）
        lb_pool = []
        for i in range(8):
            cl = HttpClient(f"http://127.0.0.1:{self.lb_port}")
            st_l, d_l = cl.login("ha_alice" if i % 2 == 0 else "ha_bob", "HaDrillPass2027!")
            if st_l != 200:
                raise RuntimeError(f"LB login failed for SSE pool {i}: {st_l} {d_l}")
            lb_pool.append(cl)

        sse_sessions = []
        for i in range(24):
            cl = self.client("ha_alice" if i % 2 == 0 else "ha_bob", "a")
            _st, d, _ = cl.post("/api/ai/chat/sessions", {"title": f"HA-SSE-CAP-{i}"})
            sid = ((d.get("data") or {}).get("id"))
            cl.post(f"/api/ai/chat/sessions/{sid}/messages", {"content": f"__SLOW__ capacity stream {i}"})
            sse_sessions.append((cl, sid))

        http_json(f"http://127.0.0.1:{self.fake_port}/__reset", "POST", {})
        conn_objs = []
        meta_conn = []
        for i, (cl, sid) in enumerate(sse_sessions):
            uname = "ha_alice" if i % 2 == 0 else "ha_bob"
            lb_c = lb_pool[i % len(lb_pool)]
            s = lb_c.open_sse(f"/api/ai/chat/stream?sessionId={sid}&useKnowledge=false", timeout=60)
            conn_objs.append((uname, sid, s))
            meta_conn.append({"user": uname, "sid": sid, "status": s.status, "node": s.headers.get("x-studio-node")})
            time.sleep(0.02)

        db_samples = []
        sse_t0 = time.time()
        sample_lock = threading.Lock()
        sampling_stop = threading.Event()

        def sampler():
            while not sampling_stop.is_set():
                try:
                    q = int(mysql_bin.query_rows(13307, "SHOW GLOBAL STATUS LIKE 'Questions'")[0][1])
                    # threads_connected 是 SHOW STATUS 指标，不是系统变量：SELECT @@threads_connected 会报 1193 导致采样线程整轮失败
                    tc = int(mysql_bin.query_rows(13307, "SHOW GLOBAL STATUS LIKE 'Threads_connected'")[0][1])
                    with sample_lock:
                        db_samples.append((round(time.time() - sse_t0, 3), q, tc))
                except Exception:
                    pass
                sampling_stop.wait(0.5)

        st_thread = threading.Thread(target=sampler, daemon=True)
        st_thread.start()

        # 用 24 个轻量线程并行 pump SSE 避免单线程顺序阻塞读导致尾部饿死
        pump_threads = []
        sse_done_counts = [0] * len(conn_objs)
        sse_err_lists = [None] * len(conn_objs)
        sse_durations = [None] * len(conn_objs)

        def pump_one(idx, s):
            t_start = time.time()
            deadline = t_start + 60
            try:
                while time.time() < deadline and not s.finished:
                    s.read_next_event(5.0)
                sse_durations[idx] = round(time.time() - t_start, 3)
                sse_done_counts[idx] = 1 if any(ev["event"] == "done" for ev in s.events) else 0
            except Exception as e:
                sse_err_lists[idx] = str(e)
            finally:
                s.close()

        for idx, (_u, _sid, s) in enumerate(conn_objs):
            th = threading.Thread(target=pump_one, args=(idx, s), daemon=True)
            th.start()
            pump_threads.append(th)
        for th in pump_threads:
            th.join(timeout=65)
        time.sleep(0.5)
        sse_window = round(time.time() - sse_t0, 3)
        sampling_stop.set()
        st_thread.join(timeout=5)
        fake_stats = http_json(f"http://127.0.0.1:{self.fake_port}/__stats")[1]

        max_qps = 0.0
        peak_threads = 0
        for j in range(1, len(db_samples)):
            dt = db_samples[j][0] - db_samples[j - 1][0]
            if dt > 0.1:
                max_qps = max(max_qps, (db_samples[j][1] - db_samples[j - 1][1]) / dt)
            peak_threads = max(peak_threads, db_samples[j][2])

        after_cnt = int(self.mha.cli.scalar(
            13307, f"SELECT COUNT(*) FROM studio_ai_chat_message WHERE role='assistant' AND session_id IN ({','.join(str(sid) for _, sid in sse_sessions)})", db=self.args.db) or "0")
        sse_sessions = [(u, sid) for (u, sid) in sse_sessions]

        by_node_sse = {}
        for m in meta_conn:
            by_node_sse[m["node"]] = by_node_sse.get(m["node"], 0) + 1
        dur_sorted = sorted(d for d in sse_durations if d is not None)
        out["sseCapacity"] = {
            "concurrentStreams": 24,
            "streamHttpStatuses": {str(s): sum(1 for m in meta_conn if m["status"] == s) for s in set(m["status"] for m in meta_conn)},
            "streamDistributionByBackendNode": by_node_sse,
            "streamsWithDoneEvent": sum(sse_done_counts),
            "assistantMessagesPersistedTotal": after_cnt,
            "expectedAssistantMessages": 24,
            "streamDurationP50Sec": percentile(dur_sorted, 0.5),
            "streamDurationP95Sec": percentile(dur_sorted, 0.95),
            "streamDurationMaxSec": max(dur_sorted) if dur_sorted else None,
            "windowSeconds": sse_window,
            "mysqlIdleQpsBaseline": idle_qps,
            "mysqlQpsDuringSseFromGlobalStatusDelta": round(max(0, (db_samples[-1][1] - db_samples[0][1]) / (db_samples[-1][0] - db_samples[0][0])), 2) if len(db_samples) > 2 and (db_samples[-1][0] - db_samples[0][0]) > 0 else None,
            "mysqlPeakQps5xxSamples": round(max_qps, 2),
            "mysqlPeakThreadsConnected": peak_threads,
            "hikariMaxPoolPerNodeConfigured": 16,
            "hikariInUsePeak": "NOT_MEASURED",
            "fakeModelStats": fake_stats,
            "errors": [e for e in sse_err_lists if e],
        }
        self.book.check("sse_24_concurrent_streams_via_lb_deliver_done_and_persist_24_replies",
                        sum(sse_done_counts) == 24 and after_cnt == 24 and not out["sseCapacity"]["errors"], out["sseCapacity"])

        # 账本成本聚合
        ledger_rows = self.mha.cli.query_rows(
            13307, "SELECT outcome, COUNT(*), COALESCE(ROUND(SUM(latency_ms),0),0) FROM studio_ai_model_call_ledger GROUP BY outcome", db=self.args.db)
        out["modelCallLedgerByOutcome"] = [{"outcome": r[0], "count": int(r[1]), "sumLatencyMs": int(r[2])} for r in ledger_rows]
        out["cost"] = {
            "externalVendorApiCalls": 0,
            "externalApiSpendCny": 0.0,
            "allModelCallsTargeted": f"http://127.0.0.1:{self.fake_port}/v1 (local fake model)",
            "productionTokenUnitPriceCost": "NOT_MEASURED",
        }
        self.book.phase("performanceAndCapacity", out)
        self.book.save()
        return out

    # ---------- 阶段 7：MySQL 主库崩溃 -> 提升备库 -> 应用流量经代理热切（实测应用级 RPO/RTO） ----------
    def phase_mysql_failover_live_app(self) -> dict:
        out = {}
        # 确认主备复制在跑且追平
        st_rep = self.mha.sql_dict(13308, "SHOW REPLICA STATUS")
        out["replicaBeforeFailover"] = {k: st_rep.get(k) for k in ("Replica_IO_Running", "Replica_SQL_Running", "Seconds_Behind_Source")}

        # 确保代理当前指向主库 13307
        cur_proxy = json.loads(urllib.request.urlopen("http://127.0.0.1:13310/__state", timeout=5).read().decode("utf-8")) if False else None
        # 连续真实应用写入负载：每 80ms 在节点 A 上创建一个会话（JDBC 走 13309 代理）
        records = []
        rec_lock = threading.Lock()
        stop_gen = threading.Event()

        def writer():
            cl = HttpClient(f"http://127.0.0.1:{self.node_a_port}", timeout=8)
            cl.login("ha_alice", "HaDrillPass2027!")
            seq = 0
            while not stop_gen.is_set():
                seq += 1
                t_start = time.time()
                title = f"FAILOVER_RPO_{seq:05d}_{uuid.uuid4().hex[:6]}"
                try:
                    st, d, _ = cl.post("/api/ai/chat/sessions", {"title": title}, timeout=8)
                    sid = ((d.get("data") or {}).get("id")) if isinstance(d, dict) else None
                    with rec_lock:
                        records.append({"seq": seq, "status": st, "sid": sid, "title": title,
                                        "startEpoch": t_start, "endEpoch": time.time()})
                except Exception as e:
                    with rec_lock:
                        records.append({"seq": seq, "status": -1, "sid": None, "error": str(e)[:120],
                                        "startEpoch": t_start, "endEpoch": time.time()})
                time.sleep(0.08)

        # 预热 1.5s 并确认复制健康后写探针已同步到从库
        self.mha.cli.sql(13307, f"CREATE TABLE IF NOT EXISTS `{self.args.db}`.`ha_failover_barrier` (tag VARCHAR(64) PRIMARY KEY) ENGINE=InnoDB;", db=self.args.db)
        self.mha.cli.sql(13307, "INSERT IGNORE INTO ha_failover_barrier(tag) VALUES('SYNC_BEFORE_FAILOVER')", db=self.args.db)
        deadline = time.time() + 20
        while time.time() < deadline:
            if self.mha.cli.scalar(13308, "SELECT COUNT(*) FROM ha_failover_barrier WHERE tag='SYNC_BEFORE_FAILOVER'", db=self.args.db) == "1":
                break
            time.sleep(0.1)

        ths = [threading.Thread(target=writer, daemon=True) for _ in range(2)]
        for t in ths:
            t.start()
        time.sleep(2.0)

        # 记录崩溃前代理活动连接快照
        crash_info = self.mha.crash_primary()
        promote_info = self.mha.promote_replica_and_switch_proxy()
        # 再压测 12s 验证新主上持续写入稳定
        time.sleep(12.0)
        stop_gen.set()
        for t in ths:
            t.join(timeout=15)

        # 验证经代理的新写入落到提升后的 13308
        self.mha.cli.sql(13309, f"INSERT INTO ha_drill_failover_log(note, at_ms) VALUES('VIA_PROXY_AFTER_SWITCH', {int(time.time()*1000)})", db=self.args.db, check=False)
        w_proxy_ok = self.mha.cli.scalar(13308, "SELECT COUNT(*) FROM ha_drill_failover_log WHERE note='VIA_PROXY_AFTER_SWITCH'", db=self.args.db) == "1"
        w_proxy_still_13308 = self.mha.cli.scalar(13309, "SELECT @@port") == str(13308)

        # 分析写中断窗口（相邻成功写之间的最大间隔）与应用级 RPO
        oks = sorted([r for r in records if r["status"] == 200 and r["sid"]], key=lambda r: r["endEpoch"])
        errs = [r for r in records if r["status"] != 200 or not r["sid"]]
        max_gap = 0.0
        max_gap_at = None
        for i in range(1, len(oks)):
            gap = oks[i]["endEpoch"] - oks[i - 1]["endEpoch"]
            if gap > max_gap:
                max_gap = gap
                max_gap_at = oks[i - 1]["endEpoch"]

        # 崩溃发生时刻：taskkill 完成前已收到 200 响应的会话中，有多少在提升后的新主 13308 上缺失
        ack_before_crash = [r for r in oks if r["endEpoch"] <= crash_info.get("killCommandCompletedAtEpoch", crash_info["killedAtEpoch"])]
        missing_ids = []
        if ack_before_crash:
            # 分批查询新主上存在的 id
            present_ids = set()
            sids = [int(r["sid"]) for r in ack_before_crash]
            for k in range(0, len(sids), 200):
                chunk = ",".join(str(x) for x in sids[k:k + 200])
                rows = self.mha.cli.query_rows(13308, f"SELECT id FROM studio_ai_chat_session WHERE id IN ({chunk})", db=self.args.db)
                present_ids.update(int(x[0]) for x in rows)
            missing_ids = [int(r["sid"]) for r in ack_before_crash if int(r["sid"]) not in present_ids]

        total_window = (max(r["endEpoch"] for r in records) - min(r["startEpoch"] for r in records)) if records else 1.0
        write_availability_pct = round(100.0 * len(oks) / len(records), 2) if records else 0.0

        # 应用健康检查：两个 Spring Boot 节点在新主库上均可读可写（alice 走节点 A、bob 走节点 B，避免同用户空会话复用导致同 id）
        app_checks = {}
        for key, port, uname in (("a", self.node_a_port, "ha_alice"), ("b", self.node_b_port, "ha_bob")):
            cl = HttpClient(f"http://127.0.0.1:{port}")
            cl.login(uname, "HaDrillPass2027!")
            st_c, d_c, _ = cl.post("/api/ai/chat/sessions", {"title": f"POST_FAILOVER_CHECK_{key}"})
            app_checks[key] = {"user": uname, "createSessionStatus": st_c, "sessionId": ((d_c or {}).get("data") or {}).get("id") if isinstance(d_c, dict) else None}

        out.update({
            "crash": crash_info,
            "promote": promote_info,
            "totalWriteWindowSec": round(total_window, 3),
            "totalWriteAttempts": len(records),
            "successfulWrites": len(oks),
            "failedWrites": len(errs),
            "sampleErrors": errs[:6],
            "writeAvailabilityDuringFailoverPct": write_availability_pct,
            "maxInterSuccessWriteGapSec": round(max_gap, 3),
            "noteOnRtoMetric": "maxInterSuccessWriteGapSec 包含应用写失败重试、Hikari 剔除死连接并重建到 13308 的真实时间，作为应用写可用恢复时间 RTO 上界观测值",
            "acknowledgedBeforeCrashWritesCount": len(ack_before_crash),
            "acknowledgedBeforeCrashMissingOnPromotedReplicaCount": len(missing_ids),
            "missingSessionIdsSample": missing_ids[:20],
            "rpoSecondsEstimateFromReplicaStatusBeforePromote": st_rep.get("Seconds_Behind_Source"),
            "proxyWriteConfirmedOnNewPrimary": w_proxy_ok and w_proxy_still_13308,
            "postFailoverAppWriteChecksOnBothNodes": app_checks,
        })
        self.book.check("mysql_failover_promotes_replica_switches_proxy_and_both_spring_boot_nodes_write_new_primary",
                        promote_info["writeOnPromotedDirectOk"]
                        and str(promote_info["replicaReadOnlyAfter"]).upper() in ("OFF", "0")
                        and w_proxy_ok and w_proxy_still_13308
                        and all(v["createSessionStatus"] == 200 for v in app_checks.values())
                        and len(set(v["sessionId"] for v in app_checks.values())) == len(app_checks),
                        {k: out[k] for k in ("promote", "maxInterSuccessWriteGapSec", "proxyWriteConfirmedOnNewPrimary", "postFailoverAppWriteChecksOnBothNodes")})
        self.book.phase("mysqlFailoverLiveApp", out)
        # 关闭提升后的 13308，便于最终统一清理沙箱
        self.mha.cli.run_tool(self.mha.cli.exe_admin, ["-h127.0.0.1", "-P13308", "-uroot", "shutdown"], timeout=60)
        self.mha.wait_tcp_down(13308, 20)
        out["replicaShutdownAfterDrill"] = self.mha.cli.query_rows(13308, "SELECT 1", db=self.args.db) == [] if False else "shutdown issued"
        self.book.save()
        return out

    def ensure_sandbox_13307_restored(self) -> dict:
        """主库故障切换阶段会硬杀 13307；演练收尾把沙箱 13307 按原参数重新拉起，供后续单测与开发使用。"""
        if os_pid_for_port(13307) is not None:
            return {"alreadyRunning": True, "ok": True, "port": self.mha.cli.scalar(13307, "SELECT @@port")}
        mysqld_bin = str(Path(self.args.mysql_bin) / "mysqld.exe")
        datadir = "E:/0/ks-ha-slice5/mysql-primary/data"
        log_f = open(str(self.workdir / "mysqld-13307-restore.log"), "ab")
        cmd = [mysqld_bin, "--no-defaults",
               "--basedir=C:/Program Files/MySQL/MySQL Server 8.0",
               f"--datadir={datadir}", "--port=13307", "--server-id=1",
               "--log-bin=mysql-bin", "--mysqlx=0", "--bind-address=127.0.0.1", "--console"]
        proc = subprocess.Popen(cmd, stdout=log_f, stderr=subprocess.STDOUT,
                                creationflags=getattr(subprocess, 'DETACHED_PROCESS', 8) | getattr(subprocess, 'CREATE_NEW_PROCESS_GROUP', 512),
                                close_fds=True)
        deadline = time.time() + 60
        ok = False
        while time.time() < deadline:
            try:
                if self.mha.cli.scalar(13307, "SELECT @@port") == "13307":
                    ok = True
                    break
            except Exception:
                pass
            time.sleep(1.0)
        return {"alreadyRunning": False, "startedPid": proc.pid, "ok": ok}

    def refresh_clients(self):
        """节点重启后 JVM 内存 HttpSession 已清空，重新登录刷新各直连客户端 Cookie。"""
        pwd = "HaDrillPass2027!"
        for (uname, node_key), old_cl in list(self.clients.items()):
            port = self.node_a_port if node_key == "a" else self.node_b_port
            cl = HttpClient(f"http://127.0.0.1:{port}")
            try:
                st, _ = cl.login(uname, pwd)
                if st == 200:
                    self.clients[(uname, node_key)] = cl
            except Exception as e:
                print(f"[refresh_clients] {uname}@{node_key} relogin failed: {type(e).__name__}: {e}", flush=True)

    def ensure_spring_nodes_alive(self):
        """单阶段异常后的拓扑自愈：检查 18789/18790 直连 /api/health，掉线节点用标准配置重新拉起并等待就绪；
        若代理当前目标库已不可达（例如复制阶段意外未切换），仅在 13307 可达时把代理切回 13307。"""
        if os_pid_for_port(13307) is not None:
            try:
                cur = http_json("http://127.0.0.1:13310/__", timeout=3)[1]
                if int(cur.get("port", 13307)) != 13307:
                    http_json("http://127.0.0.1:13310/__switch", "POST", {"host": "127.0.0.1", "port": 13307})
            except Exception:
                pass
        for key, port, nid in (("node-a", self.node_a_port, "ha-node-a"), ("node-b", self.node_b_port, "ha-node-b")):
            alive = False
            try:
                st, d, _ = HttpClient(f"http://127.0.0.1:{port}", timeout=3).get("/api/health", timeout=3)
                alive = (st == 200)
            except Exception:
                alive = False
            if not alive:
                self.start_node(key, port, nid)
            elif key not in self.nodes or not self.nodes[key].is_running():
                # 进程活着但对象引用不在字典里（理论上不会发生），补齐健康检查
                pass
        # 确保 LB 后端池都恢复健康
        end = time.time() + 15
        while time.time() < end:
            try:
                snap = http_json(f"http://127.0.0.1:{self.lb_port}/__lb/status", timeout=3)[1]
                if all(b.get("healthy") for b in (snap.get("backends") or {}).values()):
                    break
            except Exception:
                pass
            time.sleep(0.5)
        # 节点若发生过重启，直连客户端旧 Cookie 会话已失效，重登刷新
        self.refresh_clients()

    # ---------- 主入口 ----------
    def run(self) -> int:
        errors = {}
        try:
            # 环境基线核对
            ports = {13307: self.mha.cli.scalar(13307, "SELECT @@port"), 13308: self.mha.cli.scalar(13308, "SELECT @@port")}
            self.book.data["environment"] = {
                "mysqlPorts": ports, "javaExe": self.java_exe, "jar": self.jar, "dbName": self.args.db,
                "hostname": socket.gethostname(), "workdir": str(self.workdir),
                "topology": "2 Spring Boot nodes (18789, 18790) behind lb_proxy (18800), JDBC via tcp_proxy (13309->13307 then switch->13308), fake model (19099), MySQL replicas (13307 primary, 13308 replica), PITR isolated instance (13311)",
            }
            self.book.save()

            # 清理沙箱业务库重来（仅沙箱库名）
            self.mha.cli.sql(13308, f"DROP DATABASE IF EXISTS `{self.args.db}`", check=False)
            self.mha.cli.sql(13307, f"DROP DATABASE IF EXISTS `{self.args.db}`", check=False)
            self.mha.cli.sql(13307, f"CREATE DATABASE `{self.args.db}` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci")
            # README 约定：V1 依赖历史遗留表，全新空库必须导入 01-schema.sql（V89 快照 + BASELINE 89）与 02-seed.sql，
            # 后续 Flyway 从 V89 基线起只执行未来迁移，绝不从 V1 重放。
            repo_root = Path(__file__).resolve().parents[2]
            init_dir = repo_root / "backend/src/main/resources/db/init"
            for sql_name in ("01-schema.sql", "02-seed.sql"):
                with open(init_dir / sql_name, "rb") as f:
                    imp = subprocess.run([
                        self.mha.cli.exe_mysql, "-h127.0.0.1", "-P13307", "-uroot",
                        "--default-character-set=utf8mb4", self.args.db,
                    ], stdin=f, capture_output=True, timeout=300)
                if imp.returncode != 0:
                    raise RuntimeError(f"import {sql_name} failed: {imp.stderr.decode('utf-8', 'replace')[-800:]}")
            bcnt = self.mha.cli.scalar(13307, "SELECT COUNT(*) FROM studio_flyway_schema_history WHERE version='89' AND success=1", db=self.args.db)
            if bcnt != "1":
                raise RuntimeError(f"expected BASELINE 89 in schema snapshot, got {bcnt}")

            # 启动基础设施进程
            self.spawn_tool("tcp_proxy.py", ["--listen-port", "13309", "--control-port", "13310", "--target-port", "13307"], "tcp-proxy.log")
            self.spawn_tool("fake_model_server.py", ["--port", str(self.fake_port), "--token-delay-ms", "8", "--slow-token-delay-ms", "45",
                                                    "--default-tokens", "20", "--slow-tokens", "160"], "fake-model.log")
            time.sleep(1.0)
            self.start_node("node-a", self.node_a_port, "ha-node-a")
            self.start_node("node-b", self.node_b_port, "ha-node-b")
            self.spawn_tool("lb_proxy.py", ["--port", str(self.lb_port), "--backends",
                                           f"127.0.0.1:{self.node_a_port},127.0.0.1:{self.node_b_port}",
                                           "--health-interval", "1.0", "--route-cookie", "KS_LB_ROUTE"], "lb-proxy.log")
            self.book.check("dual_spring_boot_nodes_started_on_sandbox_db_and_lb_up",
                            wait_http_ok(f"http://127.0.0.1:{self.lb_port}/api/health", 20), {
                                "nodeA": "http://127.0.0.1:18789", "nodeB": "http://127.0.0.1:18790", "lb": f"http://127.0.0.1:{self.lb_port}"})

            self.setup_users_and_provider()
            phase_plan = [
                ("phase_sse", self.phase_sse),
                ("phase_lb_and_session_boundary", self.phase_lb_and_session_boundary),
                ("phase_ai_runs", self.phase_ai_runs),
                ("phase_kb", self.phase_kb),
                ("phase_mysql_replication_pitr", self.phase_mysql_replication_pitr),
                ("phase_performance_capacity", self.phase_performance_capacity),
                ("phase_mysql_failover_live_app", self.phase_mysql_failover_live_app),
            ]
            for pname, pfn in phase_plan:
                # MySQL 主备/PITR 之后 13307 可能已不在（failover 段杀主），后续阶段依次已编排好不依赖回滚
                try:
                    print(f"=== PHASE START {pname} ===", flush=True)
                    phase_ret = pfn()
                    self.book.phase(pname, phase_ret)
                    print(f"=== PHASE DONE {pname} ===", flush=True)
                except Exception as pe:
                    self.book.data.setdefault("phaseErrors", {})[pname] = f"{type(pe).__name__}: {pe}\n{traceback.format_exc()}"
                    self.book.save()
                    print(f"=== PHASE ERROR {pname}: {pe} (continuing with recovery) ===", flush=True)
                # 除最后一个 kill-primary 阶段外，自动确保两个 Spring Boot 节点存活
                if pname != "phase_mysql_failover_live_app":
                    try:
                        self.ensure_spring_nodes_alive()
                    except Exception as re:
                        self.book.data.setdefault("recoveryErrors", {})[pname] = f"{type(re).__name__}: {re}"
                        self.book.save()
        except Exception as e:
            tb = traceback.format_exc()
            errors["fatal"] = f"{type(e).__name__}: {e}\n{tb}"
            print("[FATAL] drill aborted with exception:\n" + tb, flush=True)
        finally:
            self.stop_all_spawned()
            try:
                restored = self.ensure_sandbox_13307_restored()
                self.book.data["sandbox13307RestoredAfterDrill"] = restored
            except Exception as rerr:
                self.book.data.setdefault("recoveryErrors", {})["restore13307"] = f"{type(rerr).__name__}: {rerr}"
            self.book.data["fatalErrors"] = errors
            self.book.save()

        checks = self.book.data["checks"]
        passed = sum(1 for c in checks if c["passed"])
        failed = len(checks) - passed
        summary = {"totalChecks": len(checks), "passed": passed, "failed": failed, "fatalErrors": len(errors),
                   "reportPath": str(self.book.out_file)}
        print("[SUMMARY] " + json.dumps(summary, ensure_ascii=False), flush=True)
        return 0 if failed == 0 and not errors and not self.book.data.get("phaseErrors") else 1


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--workdir", default="")
    parser.add_argument("--db", default="kaoyan_ha_drill")
    parser.add_argument("--jar", default=r"E:\0\考研\智能体工作空间\kaoyan-studio\backend\build\kaoyan-studio-backend-exec.jar")
    parser.add_argument("--java-exe", default=r"D:\0\jdks\jdk-21.0.12.1\bin\java.exe")
    parser.add_argument("--mysql-bin", default=r"C:\Program Files\MySQL\MySQL Server 8.0\bin")
    args = parser.parse_args()
    if not args.workdir:
        args.workdir = f"E:/0/ks-ha-slice5/drills/run-{datetime.now().strftime('%Y%m%d-%H%M%S')}"
    os.chdir(str(Path(__file__).resolve().parent))
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    runner = Slice5Runner(args)
    sys.exit(runner.run())


if __name__ == "__main__":
    main()
