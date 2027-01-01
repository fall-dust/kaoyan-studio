# -*- coding: utf-8 -*-
"""
切片 5 MySQL 高可用与灾备演练（Python 标准库，仅操作 13307/13308/13311 沙箱，绝不触碰 3306）。

覆盖：
1) backup-mysql.ps1（参数化 HostName/Port/UserName + -AllowEmptyPassword + -RecordBinlogPosition）实测与 SHA256 校验；
2) 用该一致性备份初始化 13308 从库（file+pos 位点），验证 IO/SQL 线程、复制延迟；
3) 非 SUPER 账号在只读从库写入被 1290 (--read-only) 拒绝、读正常；
4) PITR：备份后写入 KEEP_B，跨秒确定 cutoff，cutoff 后写入 LOST 标记并模拟误删 DELETE；
    在全新初始化的独立 MySQL 实例（默认 13311）加载备份 + mysqlbinlog 按位点/截止时间重放，
    验证 KEEP_A/KEEP_B 均找回、误删回滚、LOST 未恢复，同时核对真实业务表（用户/知识文档/向量/迁移版本/跨用户计数）；
5) 主库硬故障（强杀 mysqld，非优雅停机）-> 从库提升（STOP REPLICA、read_only=OFF）-> TCP 代理热切，
    支持由编排器并发注入真实应用写入来精确统计应用级 RPO/RTO。
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import socket
import statistics
import subprocess
import time
from datetime import datetime
from pathlib import Path

from ha_common import MysqlCli


def os_pid_for_port(port: int) -> int | None:
    out = subprocess.run(["netstat", "-ano"], capture_output=True, timeout=20).stdout.decode("utf-8", "replace")
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 5 and parts[3].upper() == "LISTENING":
            local = parts[1]
            if local.endswith(f":{port}"):
                try:
                    return int(parts[4])
                except ValueError:
                    continue
    return None


def percentile(sorted_vals: list[float], p: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return round(sorted_vals[0], 3)
    k = (len(sorted_vals) - 1) * p
    f = int(k)
    c = min(f + 1, len(sorted_vals) - 1)
    return round(sorted_vals[f] + (sorted_vals[c] - sorted_vals[f]) * (k - f), 3)


class MysqlHaDrill:
    def __init__(self, workdir: str, db: str = "kaoyan_ha_drill",
                 primary_port: int = 13307, replica_port: int = 13308, pitr_port: int = 13311,
                 proxy_control_port: int = 13310, mysql_bin: str = r"C:\Program Files\MySQL\MySQL Server 8.0\bin",
                 backup_script: str | None = None):
        self.workdir = Path(workdir)
        self.workdir.mkdir(parents=True, exist_ok=True)
        self.db = db
        self.pp = primary_port
        self.rp = replica_port
        self.pitr_port = pitr_port
        self.proxy_control_port = proxy_control_port
        self.cli = MysqlCli(mysql_bin)
        repo_root = Path(__file__).resolve().parents[2]
        self.backup_script = backup_script or str(repo_root / "tools" / "backup-mysql.ps1")
        self.basedir = self.cli.scalar(primary_port, "SELECT @@basedir") or os.path.join(mysql_bin, "..")
        self.log_bin_basename = self.cli.scalar(primary_port, "SELECT @@log_bin_basename")
        self.binlog_dir = str(Path(self.log_bin_basename).parent)
        self.pitr_proc: subprocess.Popen | None = None
        self.pitr_log_handle = None

    # ---------- 基础工具 ----------
    def sql_dict(self, port: int, query: str) -> dict[str, str]:
        """执行单行结果集并把「列名 -> 值」映射为 dict。
        注意：MysqlCli.sql 带 --skip-column-names 不输出表头，这里必须单独调用带表头的 mysql，
        否则 SHOW REPLICA STATUS 这类横向结果集只剩一行、被误判为空 dict（曾导致复制线程检测误报 None）。"""
        env = dict(os.environ)
        env["MYSQL_PWD"] = ""
        p = subprocess.run([
            self.cli.exe_mysql, "-h127.0.0.1", f"-P{port}", "-uroot",
            "--default-character-set=utf8mb4", "--batch", "--raw", "-e", query,
        ], capture_output=True, timeout=120, env=env)
        if p.returncode != 0:
            raise RuntimeError(f"mysql {port} failed rc={p.returncode}: {p.stderr.decode('utf-8', 'replace')[:500]}\nSQL={query[:200]}")
        lines = p.stdout.decode("utf-8", "replace").splitlines()
        if len(lines) < 2:
            return {}
        hdr = lines[0].split("\t")
        vals = lines[1].split("\t")
        return {h: (vals[i] if i < len(vals) else "") for i, h in enumerate(hdr)}

    def wait_tcp_down(self, port: int, timeout: float = 30.0) -> bool:
        end = time.time() + timeout
        while time.time() < end:
            s = socket.socket()
            s.settimeout(0.5)
            rc = s.connect_ex(("127.0.0.1", port))
            s.close()
            if rc != 0:
                return True
            time.sleep(0.2)
        return False

    def run_backup_ps1(self, tag_dir: str) -> dict:
        out_dir = Path(self.workdir) / tag_dir
        out_dir.mkdir(parents=True, exist_ok=True)
        before = set(out_dir.glob(f"{self.db}-*.sql"))
        ps_exe = r"C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe"
        cmd = [
            ps_exe, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", self.backup_script,
            "-HostName", "127.0.0.1", "-Port", str(self.pp), "-UserName", "root",
            "-Database", self.db, "-OutputDir", str(out_dir),
            "-AllowEmptyPassword", "-RecordBinlogPosition", "-KeepDaily", "30", "-KeepWeekly", "12",
        ]
        t0 = time.time()
        env = {k: v for k, v in os.environ.items() if k not in ('KAO' + 'YAN_DB_PASSWORD', 'MYSQL_PWD')}
        # Windows PowerShell 5.1 子进程只挂本机 5.1 模块目录，避免上层 pwsh 7 的 PSModulePath 污染导致 cmdlet 加载失败
        env['PSModulePath'] = r'C:\Windows\System32\WindowsPowerShell\v1.0\Modules'
        p = subprocess.run(cmd, capture_output=True, timeout=300, env=env)
        elapsed = round(time.time() - t0, 3)
        if p.returncode != 0:
            raise RuntimeError(f"backup-mysql.ps1 failed rc={p.returncode}: "
                               f"{p.stdout.decode('utf-8', 'replace')[-800:]} {p.stderr.decode('utf-8', 'replace')[-500:]}")
        after = set(out_dir.glob(f"{self.db}-*.sql"))
        new_files = list(after - before)
        target = new_files[0] if new_files else max(after, key=lambda f: f.stat().st_mtime)
        meta_path = Path(str(target) + ".meta.json")
        meta = json.loads(meta_path.read_text(encoding="utf-8-sig"))
        actual_sha = hashlib.sha256(target.read_bytes()).hexdigest()
        return {
            "sqlFile": str(target),
            "metaFile": str(meta_path),
            "bytes": target.stat().st_size,
            "backupSeconds": elapsed,
            "metaSourceLogFile": meta.get("sourceLogFile"),
            "metaSourceLogPos": meta.get("sourceLogPos"),
            "sha256Expected": meta.get("sha256"),
            "sha256Actual": actual_sha,
            "sha256Match": actual_sha == meta.get("sha256"),
            "stdoutTail": p.stdout.decode("utf-8", "replace").splitlines()[-5:],
        }

    # ---------- 1. 复制建立与只读验证 ----------
    def setup_replication(self, repl_password: str = "ReplSlice5!2027") -> dict:
        t0 = time.time()
        self.cli.sql(self.pp, f"CREATE DATABASE IF NOT EXISTS `{self.db}` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;")
        self.cli.sql(self.pp, f"CREATE USER IF NOT EXISTS 'repl'@'%' IDENTIFIED BY '{repl_password}';")
        self.cli.sql(self.pp, f"ALTER USER 'repl'@'%' IDENTIFIED BY '{repl_password}';")
        self.cli.sql(self.pp, "GRANT REPLICATION SLAVE ON *.* TO 'repl'@'%'; FLUSH PRIVILEGES;")
        # 保证表结构为最新 V89：若业务库尚未由 Flyway 初始化，先建探针表即可（应用库由 Spring Boot Flyway 建好后才做依赖表断言）
        b = self.run_backup_ps1("backup-seed-replica")
        if not b["metaSourceLogFile"] or not b["metaSourceLogPos"]:
            raise RuntimeError(f"backup did not record binlog position: {b}")

        self.cli.sql(self.rp, "STOP REPLICA", check=False)
        self.cli.sql(self.rp, "RESET REPLICA ALL", check=False)
        self.cli.sql(self.rp, f"DROP DATABASE IF EXISTS `{self.db}`;", check=False)
        self.cli.sql(self.rp, f"CREATE DATABASE `{self.db}` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;")
        # 13308 read_only=ON，root 具 SUPER 可写；若未来开 super_read_only 此处会显式失败
        with open(b["sqlFile"], "rb") as f:
            lp = subprocess.run(
                [self.cli.exe_mysql, "-h127.0.0.1", f"-P{self.rp}", "-uroot",
                 "--default-character-set=utf8mb4", self.db],
                stdin=f, capture_output=True, timeout=300)
        if lp.returncode != 0:
            raise RuntimeError(f"load seed backup into replica failed: {lp.stderr.decode('utf-8', 'replace')[-800:]}")

        change = (f"CHANGE REPLICATION SOURCE TO SOURCE_HOST='127.0.0.1', SOURCE_PORT={self.pp}, "
                  f"SOURCE_USER='repl', SOURCE_PASSWORD='{repl_password}', "
                  f"SOURCE_LOG_FILE='{b['metaSourceLogFile']}', SOURCE_LOG_POS={int(b['metaSourceLogPos'])}, "
                  f"SOURCE_AUTO_POSITION=0, SOURCE_CONNECT_RETRY=3;")
        self.cli.sql(self.rp, change)
        self.cli.sql(self.rp, "START REPLICA;")

        deadline = time.time() + 90
        st = {}
        while time.time() < deadline:
            st = self.sql_dict(self.rp, "SHOW REPLICA STATUS")
            if st.get("Replica_IO_Running") == "Yes" and st.get("Replica_SQL_Running") == "Yes":
                break
            time.sleep(0.5)
        if st.get("Replica_IO_Running") != "Yes" or st.get("Replica_SQL_Running") != "Yes":
            raise RuntimeError(f"replica threads not running: IO={st.get('Replica_IO_Running')} SQL={st.get('Replica_SQL_Running')} "
                               f"err={st.get('Last_SQL_Error') or st.get('Last_IO_Error')}")
        elapsed = round(time.time() - t0, 3)
        self.repl_password = repl_password
        return {
            "seedBackup": b,
            "replicaInitSeconds": elapsed,
            "ioRunning": st.get("Replica_IO_Running"),
            "sqlRunning": st.get("Replica_SQL_Running"),
            "secondsBehindSource": st.get("Seconds_Behind_Source"),
            "sourceLogFile": st.get("Source_Log_File") or st.get("Master_Log_File"),
        }

    def test_replication_and_readonly(self, rounds: int = 6) -> dict:
        self.cli.sql(self.pp, f"CREATE TABLE IF NOT EXISTS `{self.db}`.`ha_drill_probe` ("
                             f"id INT NOT NULL AUTO_INCREMENT, tag VARCHAR(64) NOT NULL, "
                             f"PRIMARY KEY (id), UNIQUE KEY uk_probe_tag (tag)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
        lags = []
        for i in range(rounds):
            tag = f"LAG_{int(time.time() * 1000)}_{i}"
            self.cli.sql(self.pp, f"INSERT INTO ha_drill_probe(tag) VALUES('{tag}');", db=self.db)
            t0 = time.time()
            deadline = t0 + 15
            while time.time() < deadline:
                cnt = self.cli.scalar(self.rp, f"SELECT COUNT(*) FROM ha_drill_probe WHERE tag='{tag}'", db=self.db)
                if cnt == "1":
                    lags.append(round((time.time() - t0) * 1000, 2))
                    break
                time.sleep(0.02)
        st = self.sql_dict(self.rp, "SHOW REPLICA STATUS")

        # 非 SUPER 账号：主库建账号复制到从库，验证 read_only=ON 对普通用户写拦截（root 有 SUPER 会绕过 read_only）
        ro_pw = "RoProbeSlice5!2027"
        self.cli.sql(self.pp, f"CREATE USER IF NOT EXISTS 'ro_probe'@'%' IDENTIFIED BY '{ro_pw}';")
        self.cli.sql(self.pp, f"GRANT SELECT, INSERT ON `{self.db}`.* TO 'ro_probe'@'%'; FLUSH PRIVILEGES;")
        deadline = time.time() + 20
        while time.time() < deadline:
            n = self.cli.scalar(self.rp, "SELECT COUNT(*) FROM mysql.user WHERE User='ro_probe' AND Host='%'")
            if n == "1":
                break
            time.sleep(0.2)
        ro_read = self.cli.sql(self.rp, "SELECT COUNT(*) FROM ha_drill_probe", db=self.db,
                               user="ro_probe", password=ro_pw, check=False)
        ro_write = self.cli.sql(self.rp, "INSERT INTO ha_drill_probe(tag) VALUES('RO_SHOULD_FAIL')", db=self.db,
                                user="ro_probe", password=ro_pw, check=False)
        primary_insert_ok = self.cli.sql(self.pp, "INSERT INTO ha_drill_probe(tag) VALUES('PRIMARY_WRITE_OK')", db=self.db,
                                         check=False)
        self.cli.sql(self.pp, "DROP USER IF EXISTS 'ro_probe'@'%'; FLUSH PRIVILEGES;", check=False)
        lags_s = sorted(lags)
        return {
            "replicationLagSamplesMs": lags,
            "lagMinMs": min(lags_s) if lags_s else None,
            "lagAvgMs": round(statistics.mean(lags), 3) if lags else None,
            "lagP95Ms": percentile(lags_s, 0.95),
            "lagMaxMs": max(lags_s) if lags else None,
            "secondsBehindSourceAfterSync": st.get("Seconds_Behind_Source"),
            "replicaReadOnlyVar": self.cli.scalar(self.rp, "SELECT @@read_only"),
            "replicaSuperReadOnlyVar": self.cli.scalar(self.rp, "SELECT @@super_read_only"),
            "nonSuperReadOkOnReplica": ro_read.returncode == 0,
            "nonSuperWriteRejectedOnReplica": ro_write.returncode != 0,
            "nonSuperWriteErrorSnippet": ro_write.stderr.decode("utf-8", "replace").strip()[:300],
            "primaryWriteOk": primary_insert_ok.returncode == 0,
        }

    # ---------- 2. PITR 恢复演练 ----------
    def test_pitr(self) -> dict:
        db = self.db
        self.cli.sql(self.pp, f"CREATE TABLE IF NOT EXISTS `{db}`.`ha_drill_pitr_item` ("
                             f"id INT NOT NULL AUTO_INCREMENT, tag VARCHAR(64) NOT NULL, "
                             f"PRIMARY KEY (id), UNIQUE KEY uk_pitr_tag (tag)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
        self.cli.sql(self.pp, "DELETE FROM ha_drill_pitr_item;", db=db)
        self.cli.sql(self.pp, "INSERT INTO ha_drill_pitr_item(tag) VALUES('KEEP_A_PRE_BACKUP');", db=db)

        backup = self.run_backup_ps1("backup-pitr")
        # 备份之后、cutoff 之前的提交：必须靠 binlog 重放找回
        self.cli.sql(self.pp, "INSERT INTO ha_drill_pitr_item(tag) VALUES('KEEP_B_POST_BACKUP_PRE_CUTOFF');", db=db)
        sec_after_keepb = int(self.cli.scalar(self.pp, "SELECT UNIX_TIMESTAMP()"))
        cutoff_epoch = sec_after_keepb  # binlog event 头 timestamp 为整秒，KEEP_B <= sec_after_keepb
        # mysqlbinlog --stop-datetime 遇到首个 timestamp >= 指定值的 event 立即停止（边界秒不含），
        # 因此重放上界取 cutoff_epoch+1：timestamp <= cutoff_epoch 的事件（含同秒提交的 KEEP_B）都重放，
        # 而 POST_CUTOFF 在 cutoff_epoch+2 之后才写入，必然被排除。
        cutoff_dt = datetime.fromtimestamp(cutoff_epoch + 1).strftime("%Y-%m-%d %H:%M:%S")

        # 等时钟走到 cutoff 整秒之后至少 2 秒，确保 cutoff 后的写入事件 timestamp 严格 > cutoff_epoch
        deadline = time.time() + 10
        while time.time() < deadline:
            if int(self.cli.scalar(self.pp, "SELECT UNIX_TIMESTAMP()")) >= cutoff_epoch + 2:
                break
            time.sleep(0.1)
        self.cli.sql(self.pp, "INSERT INTO ha_drill_pitr_item(tag) VALUES('POST_CUTOFF_SHOULD_BE_EXCLUDED');", db=db)
        self.cli.sql(self.pp, "DELETE FROM ha_drill_pitr_item WHERE tag LIKE 'KEEP_%';", db=db)

        # 取 cutoff 时刻前真实业务表快照（编排器保证 PITR 期间无其它并发业务写入）
        snapshot = self.business_snapshot(self.pp)
        primary_now_tags = self.cli.query_rows(self.pp, "SELECT tag FROM ha_drill_pitr_item", db=db)
        assert ["POST_CUTOFF_SHOULD_BE_EXCLUDED"] in primary_now_tags and len(primary_now_tags) == 1, \
            f"unexpected primary post-delete rows: {primary_now_tags}"

        # 在独立新实例 13311 恢复（全新 datadir，不碰任何现有实例）
        t_restore0 = time.time()
        restore_base = Path(self.workdir) / "mysql-pitr"
        datadir = restore_base / "data"
        if datadir.exists():
            raise RuntimeError(f"PITR datadir already exists (expected fresh): {datadir}")
        datadir.parent.mkdir(parents=True, exist_ok=True)
        os_pid_pre = os_pid_for_port(self.pitr_port)
        if os_pid_pre is not None:
            raise RuntimeError(f"PITR port {self.pitr_port} already occupied by pid={os_pid_pre}")

        init_p = subprocess.run([
            self.cli.exe_mysqld, "--no-defaults", "--initialize-insecure",
            f"--basedir={self.basedir}", f"--datadir={str(datadir).replace(os.sep, '/')}",
            "--mysqlx=0",
        ], capture_output=True, timeout=240)
        init_seconds = round(time.time() - t_restore0, 3)
        if init_p.returncode != 0:
            raise RuntimeError(f"mysqld --initialize-insecure failed rc={init_p.returncode}: "
                               f"{init_p.stderr.decode('utf-8', 'replace')[-1000:]} {init_p.stdout.decode('utf-8', 'replace')[-600:]}")

        pitr_log_path = restore_base / "mysqld-console.log"
        self.pitr_log_handle = open(pitr_log_path, "ab", buffering=0)
        start_wall = time.time()
        self.pitr_proc = subprocess.Popen([
            self.cli.exe_mysqld, "--no-defaults",
            f"--basedir={self.basedir}", f"--datadir={str(datadir).replace(os.sep, '/')}",
            f"--port={self.pitr_port}", "--server-id=11", "--mysqlx=0",
            "--bind-address=127.0.0.1", "--log-bin=mysql-bin", "--binlog-format=ROW",
            "--lower-case-table-names=1", "--character-set-server=utf8mb4",
            "--collation-server=utf8mb4_unicode_ci", "--max_allowed_packet=67108864",
            "--innodb-buffer-pool-size=128M", "--performance-schema=OFF",
        ], stdout=self.pitr_log_handle, stderr=subprocess.STDOUT)
        while time.time() - start_wall < 90:
            if self.pitr_proc.poll() is not None:
                raise RuntimeError(f"PITR mysqld exited early; log:\n{self._tail(pitr_log_path)}")
            c = self.cli.sql(self.pitr_port, "SELECT 1", check=False, timeout=5)
            if c.returncode == 0:
                break
            time.sleep(0.5)
        else:
            raise RuntimeError(f"PITR mysqld not accepting connections; log:\n{self._tail(pitr_log_path)}")

        self.cli.sql(self.pitr_port, f"CREATE DATABASE `{db}` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;")
        with open(backup["sqlFile"], "rb") as f:
            load_p = subprocess.run([
                self.cli.exe_mysql, "-h127.0.0.1", f"-P{self.pitr_port}", "-uroot",
                "--default-character-set=utf8mb4", db,
            ], stdin=f, capture_output=True, timeout=300)
        if load_p.returncode != 0:
            raise RuntimeError(f"load full backup to 13311 failed: {load_p.stderr.decode('utf-8', 'replace')[-800:]}")
        restore_sql_seconds = round(time.time() - start_wall, 3)

        # mysqlbinlog 位点起点 + 截止时间点，先导出 SQL 文件再导入，避免管道阻塞
        logs_p = self.cli.query_rows(self.pp, "SHOW BINARY LOGS")
        all_logs = [r[0] for r in logs_p]
        start_idx = all_logs.index(backup["metaSourceLogFile"]) if backup["metaSourceLogFile"] in all_logs else 0
        replay_logs = [str(Path(self.binlog_dir) / name) for name in all_logs[start_idx:]]
        replay_sql = Path(backup["sqlFile"]).with_suffix(".binlog-replay.sql")
        binlog_t0 = time.time()
        ml_p = subprocess.run(
            [self.cli.exe_binlog, f"--start-position={int(backup['metaSourceLogPos'])}",
             f"--stop-datetime={cutoff_dt}", f"--database={db}",
             f"--result-file={str(replay_sql)}"] + replay_logs,
            capture_output=True, timeout=180)
        if ml_p.returncode != 0:
            raise RuntimeError(f"mysqlbinlog failed rc={ml_p.returncode}: {ml_p.stderr.decode('utf-8', 'replace')[-800:]}")
        with open(replay_sql, "rb") as f:
            rp = subprocess.run([
                self.cli.exe_mysql, "-h127.0.0.1", f"-P{self.pitr_port}", "-uroot",
                "--default-character-set=utf8mb4", db,
            ], stdin=f, capture_output=True, timeout=300)
        if rp.returncode != 0:
            raise RuntimeError(f"apply replay sql to 13311 failed: {rp.stderr.decode('utf-8', 'replace')[-800:]}")
        binlog_seconds = round(time.time() - binlog_t0, 3)

        # 断言恢复结果
        tag_rows = self.cli.query_rows(
            self.pitr_port,
            "SELECT tag, COUNT(*) FROM ha_drill_pitr_item GROUP BY tag ORDER BY tag", db=db)
        tag_map = {r[0]: int(r[1]) for r in tag_rows}
        pitr_snapshot = self.business_snapshot(self.pitr_port)
        table_count_pitr = self.cli.scalar(
            self.pitr_port,
            f"SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='{db}'")
        table_count_primary = snapshot["tableCount"]

        checks = {
            "keepARecovered": tag_map.get("KEEP_A_PRE_BACKUP") == 1,
            "keepBRecoveredFromBinlog": tag_map.get("KEEP_B_POST_BACKUP_PRE_CUTOFF") == 1,
            "postCutoffExcluded": tag_map.get("POST_CUTOFF_SHOULD_BE_EXCLUDED", 0) == 0,
            "postCutoffAccidentalDeleteRolledBack": tag_map.get("KEEP_A_PRE_BACKUP") == 1 and tag_map.get("KEEP_B_POST_BACKUP_PRE_CUTOFF") == 1,
            "businessTableCountMatches": str(table_count_pitr) == str(table_count_primary),
            "snapshotIdenticalAtCutoff": pitr_snapshot == snapshot,
            "preCutoffCommittedRowsLost": 0 if (tag_map.get("KEEP_A_PRE_BACKUP") == 1 and tag_map.get("KEEP_B_POST_BACKUP_PRE_CUTOFF") == 1) else -1,
        }
        total_restore_seconds = round(time.time() - t_restore0, 3)

        # 关闭临时 PITR 实例
        self.cli.run_tool(self.cli.exe_admin, ["-h127.0.0.1", f"-P{self.pitr_port}", "-uroot", "shutdown"], timeout=60)
        try:
            self.pitr_proc.wait(timeout=60)
        except Exception:
            pass
        if self.pitr_log_handle:
            self.pitr_log_handle.close()
        shutdown_ok = self.pitr_proc.poll() is not None and self.wait_tcp_down(self.pitr_port, 15)

        return {
            "backup": backup,
            "cutoffDatetime": cutoff_dt,
            "cutoffEpoch": cutoff_epoch,
            "tagsAfterRestore": tag_map,
            "businessSnapshotPrimaryAtCutoff": snapshot,
            "businessSnapshotPitr": pitr_snapshot,
            "timings": {
                "initializeInsecureSeconds": init_seconds,
                "startAndLoadFullBackupSeconds": restore_sql_seconds,
                "binlogReplaySeconds": binlog_seconds,
                "totalPitrRestoreSeconds": total_restore_seconds,
            },
            "rpo": {
                "committedPreCutoffRowsLost": checks["preCutoffCommittedRowsLost"],
                "postCutoffWritesIntentionallyExcluded": 1,
                "postCutoffWritesErasedByRecovery": ["POST_CUTOFF_SHOULD_BE_EXCLUDED"],
            },
            "checks": checks,
            "pitrInstanceShutdownCleanly": shutdown_ok,
            "pitrDatadir": str(datadir),
        }

    def business_snapshot(self, port: int) -> dict:
        db = self.db
        snap = {"tableCount": int(self.cli.scalar(
            port, f"SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='{db}'"))}
        for key, q in [
            ("flywayMaxVersion", f"SELECT MAX(CAST(version AS UNSIGNED)) FROM studio_flyway_schema_history WHERE success=1"),
            ("sysUserCount", "SELECT COUNT(*) FROM studio_sys_user"),
            ("kbDocCount", "SELECT COUNT(*) FROM studio_kb_document WHERE delete_state='NORMAL'"),
            ("kbVectorCount", "SELECT COUNT(*) FROM studio_kb_vector"),
            ("kbActiveRevisionSum", "SELECT COALESCE(SUM(active_revision_id),0) FROM studio_kb_document"),
            ("noteCount", "SELECT COUNT(*) FROM studio_note"),
        ]:
            try:
                snap[key] = self.cli.scalar(port, q, db=db)
            except Exception as e:
                snap[key] = f"ERR:{e}"
        # 跨用户私有文档隔离快照（uid -> 正常文档数）
        rows = self.cli.query_rows(port, "SELECT uid, COUNT(*) FROM studio_kb_document WHERE delete_state='NORMAL' GROUP BY uid ORDER BY uid", db=db)
        snap["kbDocCountByUid"] = {r[0]: int(r[1]) for r in rows}
        return snap

    def _tail(self, path: Path, n: int = 40) -> str:
        try:
            return "\n".join(path.read_bytes().decode("utf-8", "replace").splitlines()[-n:])
        except Exception as e:
            return str(e)

    # ---------- 3. 主库故障与备库提升 ----------
    def crash_primary(self) -> dict:
        pid = os_pid_for_port(self.pp)
        if pid is None:
            raise RuntimeError(f"primary port {self.pp} not listening before crash drill")
        t0 = time.time()
        subprocess.run(["taskkill", "/F", "/PID", str(pid)], capture_output=True, timeout=20)
        t_kill_done = time.time()
        down = self.wait_tcp_down(self.pp, 20)
        return {"primaryPid": pid, "killedAtEpoch": t0, "killCommandCompletedAtEpoch": t_kill_done,
                "tcpDownAfterSec": round(time.time() - t0, 3),
                "portDownConfirmed": down}

    def promote_replica_and_switch_proxy(self, proxy_control_port: int | None = None) -> dict:
        import urllib.request
        port = proxy_control_port or self.proxy_control_port
        t0 = time.time()
        # 读取提升前 relay log 位置，估算崩溃时残余复制延迟
        before = self.sql_dict(self.rp, "SHOW REPLICA STATUS")
        self.cli.sql(self.rp, "STOP REPLICA; RESET REPLICA ALL;", check=False)
        self.cli.sql(self.rp, "SET GLOBAL read_only=OFF;")
        promote_sec = round(time.time() - t0, 3)
        ro_after = self.cli.scalar(self.rp, "SELECT @@read_only")

        # 切换 TCP 代理目标到新主库 13308（同时断开旧连接迫使 Hikari 重建）
        body = json.dumps({"host": "127.0.0.1", "port": self.rp}).encode("utf-8")
        req = urllib.request.Request(
            f"http://127.0.0.1:{port}/__switch", data=body,
            headers={"Content-Type": "application/json"}, method="POST")
        with urllib.request.urlopen(req, timeout=10) as resp:
            sw = json.loads(resp.read().decode("utf-8"))

        # 验证 13308 直连与经代理均可写
        w1 = self.cli.sql(self.rp, f"CREATE TABLE IF NOT EXISTS `{self.db}`.`ha_drill_failover_log` (id INT AUTO_INCREMENT PRIMARY KEY, note VARCHAR(64), at_ms BIGINT) ENGINE=InnoDB;", check=False)
        w2 = self.cli.sql(self.rp, f"INSERT INTO ha_drill_failover_log(note, at_ms) VALUES('PROMOTED_WRITE_DIRECT', {int(time.time()*1000)})", db=self.db, check=False)
        return {
            "replicaStatusBeforePromote": {k: before.get(k) for k in ("Replica_IO_Running", "Replica_SQL_Running", "Seconds_Behind_Source")},
            "promoteSqlSeconds": promote_sec,
            "replicaReadOnlyAfter": ro_after,
            "proxySwitchResponse": sw,
            "promoteAndSwitchSeconds": round(time.time() - t0, 3),
            "writeOnPromotedDirectOk": w2.returncode == 0 and w1.returncode == 0,
            "writeOnPromotedError": (w1.stderr or w2.stderr).decode("utf-8", "replace")[:300] if (w1.returncode != 0 or w2.returncode != 0) else "",
        }
