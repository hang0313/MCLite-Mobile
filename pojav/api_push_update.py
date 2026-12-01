# -*- coding: utf-8 -*-
"""在 git push 被网络阻断时，用 GitHub Git Data API 提交源码。"""
import base64
import json
import os
import subprocess
import urllib.request
from pathlib import Path

TOKEN = os.environ["GH_TOKEN"]
OWNER = "hang0313"
REPO = "MCLite"
ROOT = Path(r"D:\启动器")
API = f"https://api.github.com/repos/{OWNER}/{REPO}"
HEADERS = {
    "Authorization": f"Bearer {TOKEN}",
    "User-Agent": "MCLite",
    "Accept": "application/vnd.github+json",
    "Content-Type": "application/json; charset=utf-8",
}


def req(method, url, data=None):
    body = None if data is None else json.dumps(data, ensure_ascii=False).encode("utf-8")
    r = urllib.request.Request(url, data=body, method=method, headers=HEADERS)
    with urllib.request.urlopen(r, timeout=60) as resp:
        return json.load(resp)


# 本地最后一次提交涉及的文件
git = r"C:\Users\Administrator\AppData\Local\github-copilot-git-2.56.0-1\cmd\git.exe"
changed = subprocess.check_output([git, "-c", "core.quotepath=false", "-C", str(ROOT),
                                   "show", "--pretty=", "--name-only", "HEAD"],
                                  text=True, encoding="utf-8").splitlines()
changed = [p for p in changed if p.strip()]
print("files", len(changed))

ref = req("GET", f"{API}/git/ref/heads/main")
parent_sha = ref["object"]["sha"]
parent = req("GET", f"{API}/git/commits/{parent_sha}")
print("parent", parent_sha[:10])

blobs = []
for rel in changed:
    path = ROOT / rel
    content = path.read_bytes()
    blob = req("POST", f"{API}/git/blobs", {
        "content": base64.b64encode(content).decode("ascii"),
        "encoding": "base64",
    })
    blobs.append({"path": rel.replace("\\", "/"), "mode": "100644", "type": "blob", "sha": blob["sha"]})
    print("blob", rel, len(content))

tree = req("POST", f"{API}/git/trees", {
    "base_tree": parent["tree"]["sha"],
    "tree": blobs,
})
commit = req("POST", f"{API}/git/commits", {
    "message": "feat: 自动检查 GitHub Release 版本并弹更新提示\n\n由 GitHub Git Data API 提交（git push 网络受限）。",
    "tree": tree["sha"],
    "parents": [parent_sha],
})
req("PATCH", f"{API}/git/refs/heads/main", {"sha": commit["sha"], "force": False})
print("COMMIT", commit["sha"])
print("URL", commit["html_url"])
