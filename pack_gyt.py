#!/usr/bin/env python3
"""把 classes.dex + manifest.json + assets 打成可安装的 .gyt（zip）。"""
import argparse
import hashlib
import json
import os
import zipfile


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--dex", required=True)
    parser.add_argument("--manifest", required=True)
    parser.add_argument("--assets", default="")
    parser.add_argument("--out", required=True)
    args = parser.parse_args()

    with open(args.dex, "rb") as f:
        dex_bytes = f.read()
    with open(args.manifest, encoding="utf-8") as f:
        manifest = json.load(f)
    manifest["sha256"] = hashlib.sha256(dex_bytes).hexdigest()

    out_dir = os.path.dirname(os.path.abspath(args.out))
    os.makedirs(out_dir, exist_ok=True)
    with zipfile.ZipFile(args.out, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("manifest.json", json.dumps(manifest, ensure_ascii=False, indent=2))
        zf.writestr("classes.dex", dex_bytes)
        if args.assets and os.path.isdir(args.assets):
            for root, _, files in os.walk(args.assets):
                for name in files:
                    path = os.path.join(root, name)
                    rel = os.path.relpath(path, args.assets).replace("\\", "/")
                    zf.write(path, "assets/" + rel)

    print(f"gyt: {args.out} ({os.path.getsize(args.out)} bytes)")
    print(f"sha256(classes.dex): {manifest['sha256']}")


if __name__ == "__main__":
    main()
