#!/usr/bin/env bash
# SPDX-License-Identifier: MIT
# Stages the firmware builder pack (WebAssembly toolchain + prebuilt SDK pack)
# into Bundle/firmware-builder and verifies it against its own manifest.
#   scripts/stage-firmware-builder.sh /path/to/pack        # local directory
#   scripts/stage-firmware-builder.sh host:path/to/pack    # anything rsync accepts
set -euo pipefail
src=${1:?usage: stage-firmware-builder.sh <pack directory or rsync source>}
dest="$(cd "$(dirname "$0")/.." && pwd)/Bundle/firmware-builder"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
rsync -a "${src%/}/" "$tmp/"
python3 - "$tmp" <<'PY'
import hashlib, json, os, sys
root = sys.argv[1]
manifest = json.load(open(os.path.join(root, "manifest.json")))
files = set(manifest["files"])
is_llvm = bool({"llvm.wasm", "llvm.wasm.gz"} & files)
if is_llvm:
    required = []
    for base in ("llvm.wasm", "sdk.bin", "project.bin"):
        if base + ".gz" in files: required.append(base + ".gz")
        elif base in files: required.append(base)
        else: sys.exit(f"manifest.json is missing {base}[.gz]")
else:
    required = ["as.wasm", "ar.wasm", "ld.wasm", "sdk.bin", "project.bin"]
    if not ({"cc1.wasm", "cc1plus.wasm"} & files): sys.exit("manifest.json lists no compiler (cc1.wasm / cc1plus.wasm)")
required = sorted(set(required) | files)
for name in required:
    entry = manifest["files"].get(name)
    if entry is None: sys.exit(f"manifest.json does not list {name}")
    data = open(os.path.join(root, name), "rb").read()
    if len(data) != entry["bytes"] or hashlib.sha256(data).hexdigest() != entry["sha256"]:
        sys.exit(f"{name} does not match manifest.json")
print(f"pack ok: {manifest.get('project')} ({manifest.get('target')}), {sum(manifest['files'][n]['bytes'] for n in required)} bytes")
open(os.path.join(root, ".files"), "w").write("\n".join(required + ["manifest.json"]) + "\n")
PY
# Replace the previous pack completely so a C3 pack never inherits an S3 cc1.wasm (or the reverse).
find "$dest" -maxdepth 1 -type f \( -name '*.wasm' -o -name '*.wasm.gz' -o -name '*.bin' -o -name '*.bin.gz' -o -name manifest.json \) -delete
while read -r name; do cp "$tmp/$name" "$dest/$name"; done < "$tmp/.files"
echo "staged into $dest"
