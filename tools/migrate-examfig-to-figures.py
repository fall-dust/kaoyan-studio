#!/usr/bin/env python3
"""把遗留 meta.examfig 题图通过正式题目 API 收敛到 figures 数组。

只读数据库用于发现候选；所有写入都走 /api/questions/{id}，data URI 先经 /api/files/upload 落盘。
"""
from __future__ import annotations

import argparse
import base64
import json
import mimetypes
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from http.cookiejar import CookieJar
from pathlib import Path

import pymysql

BASE_URL = os.environ.get("BASE_URL", "http://127.0.0.1:8788").rstrip("/")
DB_CONFIG = {
    "host": os.environ.get("KAOYAN_DB_HOST", "127.0.0.1"),
    "port": int(os.environ.get("KAOYAN_DB_PORT", "3306")),
    "user": os.environ.get("KAOYAN_DB_USER", "kaoyan"),
    "password": os.environ.get("KAOYAN_DB_PASSWORD", ""),
    "database": os.environ.get("KAOYAN_DB_NAME", "kaoyan"),
    "charset": "utf8mb4",
    "cursorclass": pymysql.cursors.DictCursor,
}
REPORT_DIR = Path(__file__).resolve().parents[2] / "运行数据" / "kaoyan-studio" / "tmp" / "audit"


class ApiClient:
    def __init__(self) -> None:
        self.cookie_jar = CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookie_jar))
        self.csrf_token = ""

    def _request(self, method: str, path: str, *, body=None, headers=None, raw=None, content_type=None):
        url = BASE_URL + path
        req_headers = {"Accept": "application/json"}
        if headers:
            req_headers.update(headers)
        data = None
        if raw is not None:
            data = raw
            if content_type:
                req_headers["Content-Type"] = content_type
        elif body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            req_headers["Content-Type"] = "application/json; charset=utf-8"
        if method.upper() != "GET" and self.csrf_token:
            req_headers["X-XSRF-TOKEN"] = self.csrf_token
        req = urllib.request.Request(url, data=data, headers=req_headers, method=method.upper())
        try:
            with self.opener.open(req, timeout=60) as resp:
                raw_text = resp.read().decode("utf-8")
                status = resp.status
        except urllib.error.HTTPError as exc:
            raw_text = exc.read().decode("utf-8", errors="replace")
            raise RuntimeError(f"{method} {path} -> HTTP {exc.code}: {raw_text[:1000]}") from exc
        try:
            payload = json.loads(raw_text) if raw_text else {}
        except json.JSONDecodeError as exc:
            raise RuntimeError(f"{method} {path} returned non-JSON: {raw_text[:500]}") from exc
        if isinstance(payload, dict) and payload.get("code") not in (0, None):
            raise RuntimeError(f"{method} {path} -> code={payload.get('code')} message={payload.get('message')}")
        return status, payload.get("data", payload)

    def login(self) -> None:
        _, csrf = self._request("GET", "/api/auth/csrf")
        self.csrf_token = csrf.get("token") if isinstance(csrf, dict) else ""
        password = os.environ.get("KAOYAN_OWNER_PASSWORD", "")
        username = os.environ.get("FIG_GATE_USERNAME", "owner")
        if not password:
            raise RuntimeError("缺少 KAOYAN_OWNER_PASSWORD")
        _, user = self._request("POST", "/api/auth/login", body={"username": username, "password": password})
        if not user:
            raise RuntimeError("登录返回为空")

    def get_detail(self, question_id: int):
        _, data = self._request("GET", f"/api/questions/{question_id}/detail")
        return data

    def put_question(self, question_id: int, body: dict):
        _, data = self._request("PUT", f"/api/questions/{question_id}", body=body)
        return data

    def get_bytes(self, url: str) -> bytes:
        req = urllib.request.Request(BASE_URL + url, method="GET")
        with self.opener.open(req, timeout=60) as resp:
            if resp.status != 200:
                raise RuntimeError(f"GET {url} -> {resp.status}")
            return resp.read()

    def upload_data_uri(self, data_uri: str, question_id: int) -> str:
        match = re.fullmatch(r"data:([^;,]+)?(;base64)?,(.*)", data_uri, flags=re.S)
        if not match:
            raise RuntimeError("非法 data URI")
        mime = match.group(1) or "image/jpeg"
        is_base64 = bool(match.group(2))
        payload = match.group(3)
        raw = base64.b64decode(payload) if is_base64 else urllib.parse.unquote_to_bytes(payload)
        ext = mimetypes.guess_extension(mime) or ".jpg"
        if ext == ".jpe":
            ext = ".jpg"
        filename = f"examfig-{question_id}{ext}"
        boundary = "----KaoyanFigBoundary" + uuid.uuid4().hex
        parts = []
        parts.append(
            f"--{boundary}\r\nContent-Disposition: form-data; name=\"subDir\"\r\n\r\nquestion\r\n".encode("utf-8")
        )
        parts.append(
            (
                f"--{boundary}\r\n"
                f"Content-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\n"
                f"Content-Type: {mime}\r\n\r\n"
            ).encode("utf-8")
        )
        parts.append(raw)
        parts.append(f"\r\n--{boundary}--\r\n".encode("utf-8"))
        body = b"".join(parts)
        _, result = self._request(
            "POST",
            "/api/files/upload",
            raw=body,
            content_type=f"multipart/form-data; boundary={boundary}",
        )
        url = (result or {}).get("url")
        if not url:
            raise RuntimeError(f"上传未返回 url: {result}")
        return url


def load_candidates(only: set[int] | None, limit: int | None):
    if not DB_CONFIG["password"]:
        raise RuntimeError("缺少 KAOYAN_DB_PASSWORD")
    conn = pymysql.connect(**DB_CONFIG)
    try:
        with conn.cursor() as cur:
            sql = """
                SELECT id, qid,
                       JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.examfig')) AS examfig,
                       JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.examfigCap')) AS caption
                FROM studio_question
                WHERE JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.examfig')) IS NOT NULL
                  AND JSON_UNQUOTE(JSON_EXTRACT(meta_json, '$.examfig')) <> ''
                ORDER BY id
            """
            cur.execute(sql)
            rows = cur.fetchall()
    finally:
        conn.close()
    if only:
        rows = [r for r in rows if int(r["id"]) in only]
    if limit:
        rows = rows[:limit]
    return rows


def fallback_caption(qid: str, subject_code: str | None) -> str:
    match = re.match(r"(\d{4})-(\d+)$", qid or "")
    if match and subject_code == "408":
        return f"{match.group(1)}年408真题第{match.group(2)}题题图（原卷）"
    return f"{qid} 题图（原卷）"


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--only", default="", help="逗号分隔的题目 id")
    parser.add_argument("--limit", type=int, default=None)
    args = parser.parse_args()
    only = {int(x) for x in args.only.split(",") if x.strip()} if args.only else None

    REPORT_DIR.mkdir(parents=True, exist_ok=True)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    report_path = REPORT_DIR / f"examfig-migration-{stamp}.json"
    backup_path = REPORT_DIR / f"examfig-before-{stamp}.jsonl"

    candidates = load_candidates(only, args.limit)
    client = ApiClient()
    client.login()

    report = {
        "startedAt": time.strftime("%Y-%m-%dT%H:%M:%S"),
        "dryRun": args.dry_run,
        "total": len(candidates),
        "updated": 0,
        "wouldUpdate": 0,
        "skippedExisting": 0,
        "skippedExternalUrl": 0,
        "errors": 0,
        "items": [],
    }
    with backup_path.open("w", encoding="utf-8") as backup:
        for idx, row in enumerate(candidates, 1):
            qid = row["qid"]
            qid_id = int(row["id"])
            item = {"id": qid_id, "qid": qid, "status": "pending"}
            try:
                detail = client.get_detail(qid_id)
                backup.write(json.dumps(detail, ensure_ascii=False) + "\n")
                backup.flush()

                meta = dict(detail.get("meta") or {})
                legacy = meta.get("examfig") or row.get("examfig") or ""
                db_caption = meta.get("examfigCap") or row.get("caption") or ""
                figures = [dict(f) for f in (detail.get("figures") or []) if isinstance(f, dict)]
                original_legacy = legacy
                canonical = legacy
                uploaded = False

                if legacy.startswith("data:image/"):
                    if args.dry_run:
                        canonical = f"[data-uri {len(legacy)} chars -> would upload]"
                    else:
                        canonical = client.upload_data_uri(legacy, qid_id)
                        uploaded = True
                        meta["examfig"] = canonical
                elif legacy.startswith("/uploads/"):
                    if not args.dry_run:
                        blob = client.get_bytes(legacy)
                        if not blob:
                            raise RuntimeError("题图文件为空")
                elif legacy.startswith("http://") or legacy.startswith("https://"):
                    item["status"] = "skipped_external_url"
                    item["url"] = legacy
                    report["items"].append(item)
                    report["skippedExternalUrl"] += 1
                    print(f"[{idx}/{len(candidates)}] SKIP {qid_id} {qid}: external URL")
                    continue
                else:
                    raise RuntimeError(f"不支持的 examfig 形式: {legacy[:80]}")

                caption = str(db_caption or "").strip() or fallback_caption(qid, detail.get("subjectCode"))
                already = any(
                    str(f.get("url") or f.get("src") or "") in {legacy, canonical}
                    for f in figures
                )
                if not already:
                    figures.append({"url": canonical, "alt": caption, "caption": caption})

                meta["hasFig"] = True
                needs_update = (
                    not already
                    or meta.get("examfig") != canonical
                    or meta.get("hasFig") is not True
                )
                if not needs_update:
                    item.update({
                        "status": "skipped_existing",
                        "url": canonical,
                        "caption": caption,
                        "figureCount": len(figures),
                        "qrevBefore": detail.get("qrev"),
                    })
                    print(f"[{idx}/{len(candidates)}] SKIP {qid_id} {qid}: already migrated")
                    report["items"].append(item)
                    report["skippedExisting"] += 1
                    continue
                body = {
                    "qid": detail.get("qid"),
                    "qType": detail.get("qType"),
                    "section": detail.get("section"),
                    "part": detail.get("part"),
                    "subNo": detail.get("subNo"),
                    "chapterName": detail.get("chapterName"),
                    "bookName": detail.get("bookName"),
                    "subjectCode": detail.get("subjectCode"),
                    "maxScore": detail.get("maxScore"),
                    "stemMd": detail.get("stemMd"),
                    "opts": detail.get("opts") or [],
                    "answerMd": detail.get("answerMd"),
                    "analysisMd": detail.get("analysisMd"),
                    "figures": figures,
                    "modules": detail.get("modules") or {},
                    "meta": meta,
                    "sourceNote": detail.get("sourceNote"),
                }

                item.update({
                    "status": "would_update" if args.dry_run else "updated",
                    "url": canonical,
                    "caption": caption,
                    "figureCount": len(figures),
                    "uploaded": uploaded,
                    "qrevBefore": detail.get("qrev"),
                })
                if not args.dry_run:
                    saved = client.put_question(qid_id, body)
                    verified = client.get_detail(qid_id)
                    urls = [str(f.get("url") or "") for f in (verified.get("figures") or [])]
                    if canonical not in urls:
                        raise RuntimeError(f"回读失败：figures={urls}")
                    item["qrevAfter"] = verified.get("qrev")
                    item["verifiedFigureCount"] = len(verified.get("figures") or [])
                print(f"[{idx}/{len(candidates)}] {item['status']} {qid_id} {qid}: {caption}")
            except Exception as exc:
                item["status"] = "error"
                item["error"] = str(exc)
                print(f"[{idx}/{len(candidates)}] ERROR {qid_id} {qid}: {exc}", file=sys.stderr)
            report["items"].append(item)
            report["updated"] = sum(1 for x in report["items"] if x["status"] == "updated")
            report["wouldUpdate"] = sum(1 for x in report["items"] if x["status"] == "would_update")
            report["errors"] = sum(1 for x in report["items"] if x["status"] == "error")
            report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")

    report["updated"] = sum(1 for x in report["items"] if x["status"] == "updated")
    report["wouldUpdate"] = sum(1 for x in report["items"] if x["status"] == "would_update")
    report["skippedExisting"] = sum(1 for x in report["items"] if x["status"] == "skipped_existing")
    report["skippedExternalUrl"] = sum(1 for x in report["items"] if x["status"] == "skipped_external_url")
    report["errors"] = sum(1 for x in report["items"] if x["status"] == "error")
    report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")

    print(f"报告: {report_path}")
    print(f"备份: {backup_path}")
    print(json.dumps({k: report[k] for k in ("total", "updated", "wouldUpdate", "skippedExisting", "skippedExternalUrl", "errors")}, ensure_ascii=False))
    return 1 if report["errors"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
