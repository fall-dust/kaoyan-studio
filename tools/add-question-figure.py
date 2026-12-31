#!/usr/bin/env python3
"""通过正式 API 为指定题目追加一张题图。用法：python add_question_figure.py <id> <image> <caption> [alt]"""
from __future__ import annotations

import json
import mimetypes
import os
import sys
import urllib.error
import urllib.request
import uuid
from http.cookiejar import CookieJar
from pathlib import Path

BASE = os.environ.get("BASE_URL", "http://127.0.0.1:8788").rstrip("/")


class Client:
    def __init__(self):
        self.jar = CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        self.token = ""

    def request(self, method, path, *, body=None, raw=None, content_type=None):
        headers = {"Accept": "application/json"}
        data = None
        if raw is not None:
            data = raw
            headers["Content-Type"] = content_type
        elif body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        if method != "GET" and self.token:
            headers["X-XSRF-TOKEN"] = self.token
        req = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
        try:
            with self.opener.open(req, timeout=90) as resp:
                text = resp.read().decode("utf-8")
                status = resp.status
        except urllib.error.HTTPError as exc:
            raise RuntimeError(f"{method} {path} HTTP {exc.code}: {exc.read().decode('utf-8', 'replace')[:1200]}") from exc
        payload = json.loads(text) if text else {}
        if payload.get("code") not in (0, None):
            raise RuntimeError(f"{method} {path} code={payload.get('code')} message={payload.get('message')}")
        return status, payload.get("data", payload)

    def login(self):
        _, csrf = self.request("GET", "/api/auth/csrf")
        self.token = csrf.get("token")
        _, user = self.request("POST", "/api/auth/login", body={
            "username": os.environ.get("FIG_GATE_USERNAME", "owner"),
            "password": os.environ["KAOYAN_OWNER_PASSWORD"],
        })
        if not user:
            raise RuntimeError("login failed")

    def upload(self, path: Path):
        mime = mimetypes.guess_type(path.name)[0] or "image/png"
        boundary = "----KaoyanUpload" + uuid.uuid4().hex
        file_bytes = path.read_bytes()
        parts = [
            f"--{boundary}\r\nContent-Disposition: form-data; name=\"subDir\"\r\n\r\nquestion\r\n".encode(),
            f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{path.name}\"\r\nContent-Type: {mime}\r\n\r\n".encode(),
            file_bytes,
            f"\r\n--{boundary}--\r\n".encode(),
        ]
        _, data = self.request("POST", "/api/files/upload", raw=b"".join(parts),
                               content_type=f"multipart/form-data; boundary={boundary}")
        return data["url"]


def main():
    question_id = int(sys.argv[1])
    image_source = sys.argv[2]
    caption = sys.argv[3]
    alt = sys.argv[4] if len(sys.argv) > 4 else caption

    c = Client()
    c.login()
    if image_source.startswith(("http://", "https://", "/uploads/")):
        url = image_source
    else:
        image_path = Path(image_source)
        if not image_path.exists():
            raise FileNotFoundError(image_path)
        url = c.upload(image_path)
    _, detail = c.request("GET", f"/api/questions/{question_id}/detail")
    figures = [dict(f) for f in (detail.get("figures") or []) if isinstance(f, dict)]
    if not any(str(f.get("url") or "") == url for f in figures):
        figures.append({"url": url, "alt": alt, "caption": caption})
    meta = dict(detail.get("meta") or {})
    meta["hasFig"] = True
    body = {k: detail.get(k) for k in [
        "qid", "qType", "section", "part", "subNo", "chapterName", "bookName",
        "subjectCode", "maxScore", "stemMd", "opts", "answerMd", "analysisMd",
        "modules", "sourceNote",
    ]}
    body.update({"figures": figures, "meta": meta})
    c.request("PUT", f"/api/questions/{question_id}", body=body)
    _, verified = c.request("GET", f"/api/questions/{question_id}/detail")
    urls = [f.get("url") for f in (verified.get("figures") or [])]
    if url not in urls:
        raise RuntimeError(f"verify failed: {urls}")
    print(json.dumps({"id": question_id, "qid": verified.get("qid"), "url": url,
                      "qrev": verified.get("qrev"), "figures": urls}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
