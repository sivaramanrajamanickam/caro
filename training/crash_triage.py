"""Turns crash reports from the app (Supabase table crash_reports) into GitHub issues.

Each report's stack trace is scrambled by R8; the build workflow publishes the matching decoder file
(mapping-<map id>.txt) to the 'crash-mappings' release. This script decodes the trace with R8's retrace,
groups identical crashes by a signature, and opens one issue per crash (label 'crash'), adding a comment
for every new occurrence. Run by .github/workflows/crash-triage.yml.
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

import nightly

REPO = os.environ.get("GITHUB_REPOSITORY", "sivaramanrajamanickam/caro")
TOKEN = os.environ.get("GITHUB_TOKEN", "")
R8_JAR = os.environ.get("R8_JAR", "r8.jar")
MAP_RE = re.compile(r"r8-map-id-([0-9a-f]{64})")


def gh(method: str, path: str, body: dict | None = None):
    req = urllib.request.Request(f"https://api.github.com/repos/{REPO}/{path}", method=method,
                                 data=json.dumps(body).encode() if body is not None else None,
                                 headers={"Authorization": f"Bearer {TOKEN}", "Accept": "application/vnd.github+json"})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read().decode() or "null")


def mapping_for(map_id: str, cache: dict) -> Path | None:
    if map_id in cache:
        return cache[map_id]
    path = Path(tempfile.gettempdir()) / f"mapping-{map_id}.txt"
    try:
        # Through the API with the job's token, so it also works while the repository is private.
        if "assets" not in cache:
            rel = json.loads(urllib.request.urlopen(urllib.request.Request(
                f"https://api.github.com/repos/{REPO}/releases/tags/crash-mappings",
                headers={"Authorization": f"Bearer {TOKEN}", "Accept": "application/vnd.github+json"}), timeout=30).read().decode())
            cache["assets"] = {a["name"]: a["url"] for a in rel.get("assets", [])}
        asset = cache["assets"].get(f"mapping-{map_id}.txt")
        if asset is None:
            raise FileNotFoundError("not published")
        req = urllib.request.Request(asset, headers={"Authorization": f"Bearer {TOKEN}", "Accept": "application/octet-stream"})
        with urllib.request.urlopen(req, timeout=60) as r:
            path.write_bytes(r.read())
    except Exception as e:
        print(f"no decoder file for map {map_id[:10]}: {e}")
        path = None
    cache[map_id] = path
    return path


def retrace(stack: str, mapping: Path | None) -> str:
    if mapping is None:
        return stack
    with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False) as f:
        f.write(stack)
    out = subprocess.run(["java", "-cp", R8_JAR, "com.android.tools.r8.retrace.Retrace", str(mapping), f.name],
                         capture_output=True, text=True, timeout=300)
    return out.stdout.strip() or stack


def signature(exception: str, decoded: str) -> str:
    frames = [l.strip() for l in decoded.splitlines() if l.strip().startswith("at ") and "app.caro" in l][:3]
    if not frames:
        frames = [l.strip() for l in decoded.splitlines() if l.strip().startswith("at ")][:3]
    frames = [re.sub(r"\(.*?\)", "", f) for f in frames]   # ignore line numbers so one bug = one issue across builds
    return hashlib.sha1((exception + "|" + "|".join(frames)).encode()).hexdigest()[:10]


def body_for(r: dict, decoded: str) -> str:
    crumbs = (r["breadcrumbs"] or "").strip()
    return (f"**{r['exception']}**: {r['message'] or ''}\n\n"
            f"- App {r['app_version']} (build {r['build']}, commit `{r['git_sha']}`), at {r['happened_at']}\n"
            f"- Phone: {r['device']}, Android {r['android']} (API {r['api']}), RAM {r['ram_total_mb']} MB, free {r['ram_free_mb']} MB, "
            f"low memory {r['low_memory']}, app heap {r['heap_used_mb']}/{r['heap_max_mb']} MB\n"
            f"- Thread `{r['thread']}`, network {r['network']}, screen {r['screen']}\n"
            f"- State: `{r['state']}`\n\n"
            f"<details open><summary>Decoded stack trace</summary>\n\n```\n{decoded[:12000]}\n```\n</details>\n\n"
            f"<details><summary>Last app events before the crash</summary>\n\n```\n{crumbs[:6000]}\n```\n</details>\n")


def main() -> int:
    url = nightly.clean_db_url(os.environ.get("SUPABASE_DB_URL", ""))
    if not url or not TOKEN:
        print("SUPABASE_DB_URL or GITHUB_TOKEN missing: nothing to do")
        return 0
    cache: dict = {}
    with nightly.connect(url) as conn:
        nightly.apply_schema(conn)
        cols = ["id", "app_version", "build", "git_sha", "happened_at", "device", "android", "api", "ram_total_mb", "ram_free_mb",
                "low_memory", "heap_used_mb", "heap_max_mb", "thread", "exception", "message", "stack", "network", "screen", "state", "breadcrumbs"]
        rows = [dict(zip(cols, row)) for row in conn.execute(
            f"select {', '.join(cols)} from crash_reports where triaged_at is null order by id limit 50").fetchall()]
        print(f"{len(rows)} new crash reports")
        try:
            gh("POST", "labels", {"name": "crash", "color": "d73a4a", "description": "Crash reported by the CARO app"})
        except Exception:
            pass  # already exists
        for r in rows:
            m = MAP_RE.search(r["stack"] or "")
            decoded = retrace(r["stack"] or "", mapping_for(m.group(1), cache) if m else None)
            sig = signature(r["exception"] or "", decoded)
            title_tag = f"[crash {sig}]"
            found = gh("GET", f"issues?labels=crash&state=all&per_page=100")
            issue = next((i for i in found if title_tag in i["title"]), None)
            if issue is None:
                first = next((l.strip() for l in decoded.splitlines() if "app.caro" in l), "")
                issue = gh("POST", "issues", {"title": f"{title_tag} {r['exception'].split('.')[-1]} {first[:80]}",
                                              "body": body_for(r, decoded), "labels": ["crash"]})
            else:
                if issue["state"] == "closed":
                    gh("PATCH", f"issues/{issue['number']}", {"state": "open"})   # it came back after a fix
                gh("POST", f"issues/{issue['number']}/comments", {"body": "Happened again.\n\n" + body_for(r, decoded)})
            conn.execute("update crash_reports set decoded_stack = %s, signature = %s, issue_number = %s, triaged_at = now() where id = %s",
                         (decoded[:20000], sig, issue["number"], r["id"]))
            conn.commit()
            print(f"crash {r['id']} -> issue #{issue['number']} ({sig})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
