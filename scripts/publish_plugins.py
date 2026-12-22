#!/usr/bin/env python3
"""
Validates and packages all 4 AuroraCore plugin channels (sources, metadata, reverse-search,
tag-translations) with SHA-256 integrity hashes and dual-active repository URLs
(GitHub Raw plugin branch + bananarey.us/plugins/ mirror).

Usage:
  python3 scripts/publish_plugins.py --write-bundled-index   # refreshes plugins/sources/index.json
  python3 scripts/publish_plugins.py --check                 # validates manifests + SHA-256 + dist layout
  python3 scripts/publish_plugins.py --build                 # writes dist/plugins/{channel}/...
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PLUGINS_DIR = ROOT / "plugins"
DIST_DIR = ROOT / "dist" / "plugins"
CONTRACT = json.loads((PLUGINS_DIR / "contract.json").read_text(encoding="utf-8"))
SEMVER_RE = re.compile(r"^(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)$")


def sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def inspect_js_manifest(js_path: Path) -> dict:
    script = f"""
const fs = require('node:fs');
const vm = require('node:vm');
const sb = {{
  URL, URLSearchParams, Date, Math, JSON, Object, Array, String, Number, Boolean,
  RegExp, Map, Set, Error, Promise, parseInt, parseFloat, isNaN, isFinite,
  encodeURIComponent, decodeURIComponent,
  auroraHostCall: () => JSON.stringify({{ok: false, code: 'BLOCKED'}}),
}};
vm.createContext(sb);
vm.runInContext(fs.readFileSync({json.dumps(str(PLUGINS_DIR / 'runtime' / 'aurora_runtime.js'))}, 'utf8'), sb);
vm.runInContext(fs.readFileSync({json.dumps(str(js_path))}, 'utf8'), sb);
console.log(JSON.stringify(vm.runInContext('Aurora.manifest()', sb)));
"""
    proc = subprocess.run(["node", "-e", script], capture_output=True, text=True, check=True)
    return json.loads(proc.stdout.strip())


def build_channel_entries(channel: str) -> tuple[list[dict], list[Path]]:
    ch_dir = PLUGINS_DIR / channel
    entries: list[dict] = []
    files: list[Path] = []
    if not ch_dir.exists():
        return entries, files

    gh_base = CONTRACT["repositories"]["githubBase"].rstrip("/")
    gh_prefix = CONTRACT["repositories"]["githubBranchPrefix"]
    mirror_base = CONTRACT["repositories"]["mirrorBase"].rstrip("/")

    if channel == "tag-translations":
        for p in sorted(ch_dir.glob("*.json")):
            if p.name == "index.json":
                continue
            rows = json.loads(p.read_text(encoding="utf-8"))
            if not isinstance(rows, list):
                raise ValueError(f"{p} must be a JSON array")
            digest = sha256_file(p)
            entries.append({
                "key": p.stem,
                "name": p.stem,
                "file": p.name,
                "entryCount": len(rows),
                "sha256": digest,
                "url": f"{gh_base}/{gh_prefix}{channel}/{p.name}",
                "mirrorUrl": f"{mirror_base}/{channel}/{p.name}",
            })
            files.append(p)
        return entries, files

    for p in sorted(ch_dir.glob("*.js")):
        manifest = inspect_js_manifest(p)
        key = manifest["key"]
        ver = manifest["version"]
        min_app = manifest["minAppVersion"]
        if not SEMVER_RE.match(ver) or not SEMVER_RE.match(min_app):
            raise ValueError(f"Invalid semver in {p}: version={ver}, minAppVersion={min_app}")
        digest = sha256_file(p)
        entries.append({
            "key": key,
            "name": manifest["name"],
            "version": ver,
            "apiVersion": CONTRACT["pluginProtocol"]["apiVersion"],
            "minAppVersion": min_app,
            "maxAppVersion": manifest.get("maxAppVersion"),
            "file": p.name,
            "url": f"{gh_base}/{gh_prefix}{channel}/{p.name}",
            "mirrorUrl": f"{mirror_base}/{channel}/{p.name}",
            "sha256": digest,
            "type": manifest["type"],
            "category": manifest["category"],
            "description": manifest.get("description", ""),
            "metadataOnly": bool(manifest.get("metadataOnly", False)),
            "reverseSearchOnly": bool(manifest.get("reverseSearchOnly", False)),
        })
        files.append(p)
    return entries, files


def write_bundled_index() -> None:
    for channel in ("sources", "metadata", "reverse-search", "tag-translations"):
        entries, _ = build_channel_entries(channel)
        payload_key = "dictionaries" if channel == "tag-translations" else "sources"
        label = "Netgrey 官方源（内置种子）" if channel == "sources" else f"Netgrey {channel}（内置种子）"
        index = {
            "name": label,
            "apiVersion": CONTRACT["pluginProtocol"]["apiVersion"],
            "channel": channel,
            payload_key: entries,
        }
        out = PLUGINS_DIR / channel / "index.json"
        out.write_text(json.dumps(index, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(f"[OK] Wrote {out.relative_to(ROOT)} ({len(entries)} bundled item(s))")


def build_dist(check_only: bool) -> None:
    seen_keys: set[str] = set()
    if not check_only:
        if DIST_DIR.exists():
            shutil.rmtree(DIST_DIR)
        DIST_DIR.mkdir(parents=True, exist_ok=True)

    for channel in CONTRACT["channels"]:
        entries, files = build_channel_entries(channel)
        if channel != "tag-translations":
            for e in entries:
                if e["key"] in seen_keys:
                    raise ValueError(f"Duplicate plugin key across channels: {e['key']}")
                seen_keys.add(e["key"])
        if channel == "sources":
            idx_path = PLUGINS_DIR / "sources" / "index.json"
            if not idx_path.exists():
                raise ValueError("Missing plugins/sources/index.json; run with --write-bundled-index")
            bundled = json.loads(idx_path.read_text(encoding="utf-8"))
            by_key = {s["key"]: s for s in bundled.get("sources", [])}
            for e in entries:
                b = by_key.get(e["key"])
                if not b or b.get("sha256") != e["sha256"] or b.get("version") != e["version"]:
                    raise ValueError(f"plugins/sources/index.json mismatch for {e['key']}")
        print(f"[OK] Channel {channel}: {len(entries)} item(s)")
        if not check_only:
            out_dir = DIST_DIR / channel
            out_dir.mkdir(parents=True, exist_ok=True)
            for f in files:
                shutil.copy2(f, out_dir / f.name)
            payload_key = "dictionaries" if channel == "tag-translations" else "sources"
            index = {
                "name": f"Netgrey {channel}",
                "apiVersion": CONTRACT["pluginProtocol"]["apiVersion"],
                "channel": channel,
                payload_key: entries,
            }
            (out_dir / "index.json").write_text(
                json.dumps(index, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
            )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--write-bundled-index", action="store_true")
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--build", action="store_true")
    args = parser.parse_args()
    if args.write_bundled_index:
        write_bundled_index()
    if args.check:
        build_dist(check_only=True)
    if args.build:
        build_dist(check_only=False)
    if not (args.write_bundled_index or args.check or args.build):
        build_dist(check_only=True)


if __name__ == "__main__":
    main()
