#!/usr/bin/env python3
"""Builds the static Cloudflare Pages output directory (`dist/`) with:
1. Website UI (`website/index.html`, `website/assets/`, `website/_headers`)
2. Latest GitHub Release metadata (`api/releases/latest.json`) + mirrored APKs (`downloads/*.apk`)
3. Upstream `Gathin23/cleanyourtv` device slimming lists (`api/slimming/index.json` + `examples/*`)
"""
import json
import os
import shutil
import subprocess
import sys
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DIST = os.path.join(ROOT, "dist")
SITE_SRC = os.path.join(ROOT, "website")
PAGES_ORIGIN = "https://acplus-tv.pages.dev"
RELEASE_REPO = "alienwaregf/AC-Plus-TV"
SLIMMING_REPO = "Gathin23/cleanyourtv"
GH_TOKEN = os.environ.get("GITHUB_TOKEN", "").strip()


def gh_headers():
    h = {"User-Agent": "ACPlus-Cloudflare-Sync", "Accept": "application/vnd.github+json"}
    if GH_TOKEN:
        h["Authorization"] = f"Bearer {GH_TOKEN}"
    return h


def http_get_bytes(url: str) -> bytes:
    req = urllib.request.Request(url, headers=gh_headers())
    with urllib.request.urlopen(req, timeout=60) as r:
        return r.read()


def main():
    if os.path.exists(DIST):
        shutil.rmtree(DIST)
    os.makedirs(DIST, exist_ok=True)

    # 1. Copy static website files (excluding functions/, which wrangler reads from project root or --functions)
    for item in os.listdir(SITE_SRC):
        if item == "functions":
            continue
        src = os.path.join(SITE_SRC, item)
        dst = os.path.join(DIST, item)
        if os.path.isdir(src):
            shutil.copytree(src, dst)
        else:
            shutil.copy2(src, dst)

    # 2. Fetch latest GitHub Release & download APKs into dist/downloads/
    os.makedirs(os.path.join(DIST, "api", "releases"), exist_ok=True)
    os.makedirs(os.path.join(DIST, "downloads"), exist_ok=True)
    rel = json.loads(http_get_bytes(f"https://api.github.com/repos/{RELEASE_REPO}/releases/latest").decode("utf-8"))
    assets_out = []
    for a in rel.get("assets", []):
        name = a.get("name", "")
        dl_url = a.get("browser_download_url", "")
        if not name.endswith(".apk") or not dl_url:
            continue
        print(f"Downloading release asset: {name} ...")
        apk_bytes = http_get_bytes(dl_url)
        dst_apk = os.path.join(DIST, "downloads", name)
        with open(dst_apk, "wb") as f:
            f.write(apk_bytes)
        print(f"  saved {name}: {len(apk_bytes) / 1024 / 1024:.2f} MiB")
        assets_out.append({
            "name": name,
            "size": len(apk_bytes),
            "browser_download_url": f"{PAGES_ORIGIN}/downloads/{name}",
        })

    latest_json = {
        "tag_name": rel.get("tag_name", ""),
        "name": rel.get("name", ""),
        "published_at": rel.get("published_at", ""),
        "body": rel.get("body", ""),
        "assets": assets_out,
    }
    with open(os.path.join(DIST, "api", "releases", "latest.json"), "w", encoding="utf-8") as f:
        json.dump(latest_json, f, ensure_ascii=False, indent=2)
    print(f"Wrote api/releases/latest.json ({latest_json['tag_name']})")

    # 3. Sync Gathin23/cleanyourtv examples/ via shallow git clone
    tmp_slim = os.path.join(ROOT, ".tmp_cleanyourtv")
    if os.path.exists(tmp_slim):
        shutil.rmtree(tmp_slim)
    subprocess.run(
        ["git", "clone", "--depth=1", f"https://github.com/{SLIMMING_REPO}.git", tmp_slim],
        check=True,
    )
    ex_src = os.path.join(tmp_slim, "examples")
    ex_dst = os.path.join(DIST, "api", "slimming", "examples")
    os.makedirs(ex_dst, exist_ok=True)
    index_list = []
    for name in sorted(os.listdir(ex_src)):
        p = os.path.join(ex_src, name)
        if not os.path.isdir(p):
            continue
        index_list.append({"type": "dir", "name": name})
        dst_dir = os.path.join(ex_dst, name)
        os.makedirs(dst_dir, exist_ok=True)
        for fn in ("tv.json", "debloat.txt"):
            fp = os.path.join(p, fn)
            if os.path.isfile(fp):
                shutil.copy2(fp, os.path.join(dst_dir, fn))
    with open(os.path.join(DIST, "api", "slimming", "index.json"), "w", encoding="utf-8") as f:
        json.dump(index_list, f, ensure_ascii=False, indent=2)
    shutil.rmtree(tmp_slim)
    print(f"Synced {len(index_list)} slimming device folders")

    # 3.5. Copy built-in default Top Shelf wallpapers into dist/topshelf/
    topshelf_map = {
        "CatTV-默认版.png": "cattv.png",
        "PandaTv-默认版.png": "pandatv.png",
        "MarcoMovie-默认版.png": "marcomovie.png",
        "MyDouyin-默认版.png": "mydouyin.png",
        "应用市场-默认版.png": "store.png",
        "天气-默认版.png": "weather.png",
    }
    ts_src = os.path.join(ROOT, "TopShelf")
    ts_dst = os.path.join(DIST, "topshelf")
    os.makedirs(ts_dst, exist_ok=True)
    ts_count = 0
    for src_name, dst_name in topshelf_map.items():
        fp = os.path.join(ts_src, src_name)
        if os.path.isfile(fp):
            shutil.copy2(fp, os.path.join(ts_dst, dst_name))
            ts_count += 1
    print(f"Copied {ts_count} default Top Shelf wallpapers to dist/topshelf/")

    # 4. Verify all files are under Cloudflare Pages 25 MiB limit
    for root, _, files in os.walk(DIST):
        for fn in files:
            p = os.path.join(root, fn)
            sz = os.path.getsize(p)
            if sz > 25 * 1024 * 1024:
                print(f"ERROR: {p} exceeds 25 MiB ({sz} bytes)", file=sys.stderr)
                sys.exit(1)
    print("Cloudflare Pages bundle ready in dist/")


if __name__ == "__main__":
    main()
