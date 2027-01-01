#!/usr/bin/env python3
"""生产库升级预演：只读导出生产库 -> 独立沙箱导入 -> 应用待执行迁移 -> 与初始化快照逐表逐列对账。

用途：在执行「重启后端由 Flyway 落 V(n)」之前，先证明**存量真实数据不会阻塞迁移**，
并证明升级后的库与 `db/init/01-schema.sql`（空库快照）结构完全一致。

安全边界：
- 生产库只走 `mysqldump --single-transaction --quick`（一致性只读快照），不写生产库、不停生产实例；
- 迁移与对账全部发生在**全新 datadir 的临时 mysqld**（默认 13307），结束即 shutdown 并删除沙箱；
- 生产密码取环境变量 `KAOYAN_DB_PASSWORD`（不落命令行、不落盘）。

用法（仓库根目录）：
    python tools/db/rehearse-upgrade.py
    python tools/db/rehearse-upgrade.py --keep-sandbox --out D:/tmp/rehearsal.json

退出码：0 = 迁移成功且结构与快照零差异；1 = 失败或存在差异（差异明细写入 --out JSON）。
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
DEFAULT_MIG = REPO / "backend/src/main/resources/db/migration"
DEFAULT_SNAPSHOT = REPO / "backend/src/main/resources/db/init/01-schema.sql"
DEFAULT_MYSQL_HOME = Path(os.environ.get("MYSQL_HOME", r"C:\Program Files\MySQL\MySQL Server 8.0"))
BIZ_FILTER = "table_name <> 'studio_flyway_schema_history'"


class Harness:
    def __init__(self, home: Path, port: int, workdir: Path) -> None:
        self.exe_mysqld = home / "bin" / "mysqld.exe"
        self.exe_mysql = home / "bin" / "mysql.exe"
        self.exe_dump = home / "bin" / "mysqldump.exe"
        self.basedir = home
        self.port = port
        self.workdir = workdir
        self.proc: subprocess.Popen[bytes] | None = None

    def sql(self, db: str | None, statement: str) -> list[list[str]]:
        args = [str(self.exe_mysql), "--host=127.0.0.1", f"--port={self.port}", "--user=root",
                "--default-character-set=utf8mb4", "--skip-column-names", "--batch", f"--execute={statement}"]
        if db:
            args.append(db)
        p = subprocess.run(args, capture_output=True, timeout=900)
        if p.returncode != 0:
            raise RuntimeError(f"mysql failed: {statement[:120]} :: {p.stderr.decode('utf-8', 'replace')[-800:]}")
        return [line.split("\t") for line in p.stdout.decode("utf-8", "replace").splitlines() if line.strip()]

    def scalar(self, db: str | None, statement: str) -> str:
        rows = self.sql(db, statement)
        return rows[0][0] if rows else ""

    def run_file(self, db: str, path: Path) -> float:
        t = time.time()
        with open(path, "rb") as fh:
            p = subprocess.run([str(self.exe_mysql), "--host=127.0.0.1", f"--port={self.port}", "--user=root",
                                "--default-character-set=utf8mb4", db], stdin=fh, capture_output=True, timeout=1800)
        if p.returncode != 0:
            raise RuntimeError(f"{path.name} 应用到 {db} 失败：{p.stderr.decode('utf-8', 'replace')[-1500:]}")
        return round(time.time() - t, 3)

    def start(self) -> float:
        data = self.workdir / "data"
        if data.exists():
            raise RuntimeError(f"datadir 已存在（期望全新）：{data}")
        data.mkdir(parents=True, exist_ok=True)
        t0 = time.time()
        init = subprocess.run([str(self.exe_mysqld), "--no-defaults", "--initialize-insecure",
                               f"--basedir={str(self.basedir).replace(os.sep, '/')}",
                               f"--datadir={str(data).replace(os.sep, '/')}", "--mysqlx=0"],
                              capture_output=True, timeout=600)
        if init.returncode != 0:
            raise RuntimeError("mysqld --initialize-insecure 失败：" + init.stderr.decode("utf-8", "replace")[-1000:])
        self.log = open(self.workdir / "mysqld-console.log", "ab", buffering=0)
        self.proc = subprocess.Popen([
            str(self.exe_mysqld), "--no-defaults",
            f"--basedir={str(self.basedir).replace(os.sep, '/')}", f"--datadir={str(data).replace(os.sep, '/')}",
            f"--port={self.port}", "--server-id=41", "--mysqlx=0", "--bind-address=127.0.0.1",
            "--lower-case-table-names=1", "--character-set-server=utf8mb4",
            "--collation-server=utf8mb4_unicode_ci", "--max_allowed_packet=67108864",
            "--innodb-buffer-pool-size=256M", "--performance-schema=OFF",
        ], stdout=self.log, stderr=subprocess.STDOUT)
        while time.time() - t0 < 180:
            if self.proc.poll() is not None:
                raise RuntimeError("沙箱 mysqld 提前退出，见 mysqld-console.log")
            if subprocess.run([str(self.exe_mysql), "--host=127.0.0.1", f"--port={self.port}", "--user=root",
                               "--execute=SELECT 1"], capture_output=True).returncode == 0:
                return round(time.time() - t0, 3)
            time.sleep(0.5)
        raise RuntimeError("沙箱 mysqld 未在 180s 内就绪")

    def stop(self) -> None:
        subprocess.run([str(self.exe_mysql), "--host=127.0.0.1", f"--port={self.port}", "--user=root",
                        "--execute=SHUTDOWN"], capture_output=True)
        if self.proc is not None:
            for _ in range(120):
                if self.proc.poll() is not None:
                    break
                time.sleep(0.5)
        # 关掉 mysqld 控制台日志句柄，否则沙箱目录无法删除（Windows 会报「被另一个进程占用」）
        try:
            self.log.close()  # type: ignore[attr-defined]
        except Exception:  # noqa: BLE001
            pass


def structure(h: Harness, db: str) -> dict[str, dict[str, list[str]]]:
    cols = h.sql(db, "SELECT table_name, ordinal_position, column_name, column_type, is_nullable, "
                     "COALESCE(column_default,'~NULL~'), extra, COALESCE(collation_name,'~') "
                     f"FROM information_schema.columns WHERE table_schema='{db}' AND {BIZ_FILTER} "
                     "ORDER BY table_name, ordinal_position")
    idx = h.sql(db, "SELECT table_name, index_name, seq_in_index, column_name, non_unique "
                    f"FROM information_schema.statistics WHERE table_schema='{db}' AND {BIZ_FILTER} "
                    "ORDER BY table_name, index_name, seq_in_index")
    fks = h.sql(db, "SELECT table_name, constraint_name, referenced_table_name, delete_rule, update_rule "
                    f"FROM information_schema.referential_constraints WHERE constraint_schema='{db}' "
                    "ORDER BY table_name, constraint_name")
    checks = h.sql(db, "SELECT tc.table_name, cc.constraint_name, cc.check_clause "
                       "FROM information_schema.check_constraints cc "
                       "JOIN information_schema.table_constraints tc "
                       "  ON tc.constraint_schema = cc.constraint_schema AND tc.constraint_name = cc.constraint_name "
                       f"WHERE cc.constraint_schema='{db}' ORDER BY tc.table_name, cc.constraint_name")
    out: dict[str, dict[str, list[str]]] = {}
    bucket = lambda t: out.setdefault(t, {"cols": [], "idx": [], "fks": [], "checks": []})  # noqa: E731
    for t, pos, c, ctype, nullable, default, extra, coll in cols:
        bucket(t)["cols"].append(f"{pos}|{c}|{ctype}|{nullable}|{default}|{extra}|{coll}")
    for t, i, seq, c, nq in idx:
        bucket(t)["idx"].append(f"{i}|{seq}|{c}|{nq}")
    for t, cname, ref, dr, ur in fks:
        bucket(t)["fks"].append(f"{cname}|{ref}|{dr}|{ur}")
    for t, cname, clause in checks:
        bucket(t)["checks"].append(f"{cname}|{clause}")
    return out


def counts(h: Harness, db: str) -> dict[str, int]:
    s = lambda sql: int(h.scalar(db, sql))  # noqa: E731
    return {
        "tables_total": s(f"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='{db}'"),
        "tables_business": s(f"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='{db}' AND {BIZ_FILTER}"),
        "columns": s(f"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='{db}' AND {BIZ_FILTER}"),
        "index_items": s(f"SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='{db}' AND {BIZ_FILTER}"),
        "indexes": s(f"SELECT COUNT(DISTINCT table_name, index_name) FROM information_schema.statistics "
                     f"WHERE table_schema='{db}' AND {BIZ_FILTER}"),
        "foreign_keys": s(f"SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema='{db}'"),
        "checks": s(f"SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema='{db}' AND constraint_type='CHECK'"),
    }


def pending_migrations(mig_dir: Path, from_version: int) -> list[Path]:
    items: list[tuple[int, Path]] = []
    for p in mig_dir.glob("V*__*.sql"):
        m = re.match(r"V(\d+)__", p.name)
        if m and int(m.group(1)) > from_version:
            items.append((int(m.group(1)), p))
    return [p for _, p in sorted(items)]


def main() -> int:
    ap = argparse.ArgumentParser(description="生产库升级预演（只读 dump + 沙箱迁移 + 快照对账）")
    ap.add_argument("--prod-host", default="127.0.0.1")
    ap.add_argument("--prod-port", type=int, default=3306)
    ap.add_argument("--prod-user", default="kaoyan")
    ap.add_argument("--prod-db", default="kaoyan")
    ap.add_argument("--sandbox-port", type=int, default=13307)
    ap.add_argument("--mysql-home", default=str(DEFAULT_MYSQL_HOME))
    ap.add_argument("--migration-dir", default=str(DEFAULT_MIG))
    ap.add_argument("--snapshot", default=str(DEFAULT_SNAPSHOT))
    ap.add_argument("--out", default="")
    ap.add_argument("--keep-sandbox", action="store_true")
    ap.add_argument("--workdir", default="")
    args = ap.parse_args()

    snapshot = Path(args.snapshot)
    if not snapshot.is_file():
        raise SystemExit(f"快照不存在：{snapshot}")
    password = os.environ.get("KAOYAN_DB_PASSWORD", "")
    if not password:
        raise SystemExit("缺少环境变量 KAOYAN_DB_PASSWORD（生产库只读账号密码）")

    workdir = Path(args.workdir) if args.workdir else Path(tempfile.mkdtemp(prefix="ks-upg-rehearsal-"))
    if args.workdir:
        workdir.mkdir(parents=True, exist_ok=True)
    h = Harness(Path(args.mysql_home), args.sandbox_port, workdir)
    report: dict[str, object] = {"workdir": str(workdir), "snapshot": str(snapshot)}

    try:
        # 1) 生产库只读 dump
        dump_path = workdir / "prod.sql"
        t0 = time.time()
        with open(dump_path, "wb") as fh:
            p = subprocess.run([
                str(h.exe_dump), f"--host={args.prod_host}", f"--port={args.prod_port}", f"--user={args.prod_user}",
                "--default-character-set=utf8mb4", "--single-transaction", "--quick",
                "--no-tablespaces", "--skip-triggers", "--set-gtid-purged=OFF", args.prod_db,
            ], stdout=fh, stderr=subprocess.PIPE, env=dict(os.environ, MYSQL_PWD=password), timeout=3600)
        if p.returncode != 0:
            raise RuntimeError("生产库 dump 失败：" + p.stderr.decode("utf-8", "replace")[-1200:])
        report["dump_seconds"] = round(time.time() - t0, 3)
        report["dump_bytes"] = dump_path.stat().st_size

        # 2) 沙箱实例 + 导入生产快照
        report["sandbox_start_seconds"] = h.start()
        h.sql(None, f"DROP DATABASE IF EXISTS `{args.prod_db}`; "
                    f"CREATE DATABASE `{args.prod_db}` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;")
        report["load_seconds"] = h.run_file(args.prod_db, dump_path)
        report["state_before"] = counts(h, args.prod_db)
        max_version = int(h.scalar(args.prod_db, "SELECT COALESCE(MAX(CAST(version AS UNSIGNED)),0) "
                                               "FROM studio_flyway_schema_history WHERE success=1") or 0)
        report["flyway_max_before"] = max_version
        report["history_rows_before"] = int(h.scalar(args.prod_db, "SELECT COUNT(*) FROM studio_flyway_schema_history"))

        # 3) 依次应用待执行迁移
        pending = pending_migrations(Path(args.migration_dir), max_version)
        if not pending:
            raise RuntimeError("没有待执行迁移（生产库已是最新）")
        report["pending_migrations"] = [p.name for p in pending]
        report["migration_seconds"] = {p.name: h.run_file(args.prod_db, p) for p in pending}
        report["state_after"] = counts(h, args.prod_db)

        # 4) 快照库 + 逐表逐列逐索引对账
        snap_db = "kaoyan_snapshot"
        h.sql(None, f"DROP DATABASE IF EXISTS `{snap_db}`; "
                    f"CREATE DATABASE `{snap_db}` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;")
        report["snapshot_import_seconds"] = h.run_file(snap_db, snapshot)
        report["state_snapshot"] = counts(h, snap_db)

        upg = structure(h, args.prod_db)
        snap = structure(h, snap_db)
        report["tables_only_in_upgraded"] = sorted(set(upg) - set(snap))
        report["tables_only_in_snapshot"] = sorted(set(snap) - set(upg))
        diffs: dict[str, dict[str, list[str]]] = {}
        for t in sorted(set(upg) & set(snap)):
            d = {}
            for key in ("cols", "idx", "fks", "checks"):
                extra = [x for x in upg[t][key] if x not in snap[t][key]]
                missing = [x for x in snap[t][key] if x not in upg[t][key]]
                if extra or missing:
                    d[key] = {"only_in_upgraded": extra, "only_in_snapshot": missing}
            if d:
                diffs[t] = d
        report["structure_diff_tables"] = len(diffs)
        report["structure_diffs"] = diffs
        report["ok"] = (not diffs and not report["tables_only_in_upgraded"] and not report["tables_only_in_snapshot"])

        summary = {k: v for k, v in report.items() if k != "structure_diffs"}
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        if diffs:
            print("结构差异：", json.dumps(diffs, ensure_ascii=False)[:6000])
        if args.out:
            Path(args.out).write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        return 0 if report["ok"] else 1
    finally:
        try:
            h.stop()
        except Exception:  # noqa: BLE001
            pass
        if not args.keep_sandbox:
            for attempt in range(4):
                shutil.rmtree(workdir, ignore_errors=True)
                if not workdir.exists():
                    break
                time.sleep(1.5 * (attempt + 1))


if __name__ == "__main__":
    sys.exit(main())
