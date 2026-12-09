#!/usr/bin/env python3
"""Writes index.json for this plugin repository: every folder with a plugin.json, its
details, and the SHA-256 of each file. Run it after changing a plugin, then commit."""
import hashlib, json, os, sys

root = os.path.dirname(os.path.abspath(__file__))
plugins = []
for name in sorted(os.listdir(root)):
    folder = os.path.join(root, name)
    manifest_path = os.path.join(folder, "plugin.json")
    if not os.path.isfile(manifest_path):
        continue
    with open(manifest_path, encoding="utf-8") as f:
        m = json.load(f)
    if m.get("id") != name:
        sys.exit(f"{name}/plugin.json: id must be {name!r}")
    files = []
    for dirpath, dirnames, filenames in os.walk(folder):
        dirnames[:] = sorted(d for d in dirnames if not d.startswith("."))
        for fn in sorted(filenames):
            if fn.startswith("."):
                continue
            full = os.path.join(dirpath, fn)
            with open(full, "rb") as f:
                digest = hashlib.sha256(f.read()).hexdigest()
            files.append({"path": os.path.relpath(full, folder).replace(os.sep, "/"), "sha256": digest})
    entry = {k: m[k] for k in ("id", "name", "version", "description", "author", "homepage") if m.get(k)}
    entry["path"] = name
    if m.get("icon"):
        entry["icon"] = f"{name}/{m['icon']}"
    entry["files"] = files
    plugins.append(entry)

with open(os.path.join(root, "index.json"), "w", encoding="utf-8") as f:
    json.dump({"name": "Agentic Termux plugins", "plugins": plugins}, f, indent=2, ensure_ascii=False)
    f.write("\n")
print(f"index.json: {len(plugins)} plugins")
