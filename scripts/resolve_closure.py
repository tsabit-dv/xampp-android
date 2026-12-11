#!/usr/bin/env python3
"""Compute the runtime dependency closure of the stack from built .deb files.

Reads every .deb under the given directories (one arch each), parses the
control file, follows `Depends` from the root packages and prints the
resulting package list with unpacked sizes.

Usage: resolve_closure.py <debs-dir> [<debs-dir> ...] --roots apache2 php mariadb phpmyadmin
"""
import argparse
import io
import lzma
import re
import sys
import tarfile
from pathlib import Path


def read_ar(path):
    """Yield (name, bytes) for each member of an ar archive (GNU/BSD names)."""
    with open(path, "rb") as f:
        if f.read(8) != b"!<arch>\n":
            raise ValueError(f"{path}: not an ar archive")
        while True:
            hdr = f.read(60)
            if len(hdr) < 60:
                return
            name = hdr[:16].decode().strip().rstrip("/")
            size = int(hdr[48:58].decode().strip())
            data = f.read(size)
            if size % 2:
                f.read(1)
            yield name, data


def read_control(path):
    for name, data in read_ar(path):
        if name.startswith("control.tar"):
            raw = lzma.decompress(data) if name.endswith(".xz") else data
            with tarfile.open(fileobj=io.BytesIO(raw)) as tf:
                for m in tf.getmembers():
                    if m.name.lstrip("./") == "control":
                        return tf.extractfile(m).read().decode()
    raise ValueError(f"{path}: no control file")


def parse(control):
    fields, key = {}, None
    for line in control.splitlines():
        if line[:1] in (" ", "\t") and key:
            fields[key] += " " + line.strip()
        elif ":" in line:
            key, _, val = line.partition(":")
            fields[key] = val.strip()
    return fields


def dep_names(depends):
    out = []
    for part in depends.split(","):
        # take the first alternative, drop version constraints
        first = part.split("|")[0].strip()
        name = re.split(r"[\s(]", first, maxsplit=1)[0]
        if name:
            out.append(name)
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("dirs", nargs="+", type=Path)
    ap.add_argument("--roots", nargs="+", required=True)
    args = ap.parse_args()

    pkgs = {}
    for d in args.dirs:
        for deb in sorted(d.glob("*.deb")):
            f = parse(read_control(deb))
            pkgs[f["Package"]] = {
                "deb": deb,
                "version": f.get("Version", "?"),
                "size": int(f.get("Installed-Size", "0")),
                "deps": dep_names(f.get("Depends", "")),
            }

    seen, missing, stack = {}, set(), list(args.roots)
    while stack:
        name = stack.pop()
        if name in seen:
            continue
        if name not in pkgs:
            missing.add(name)
            continue
        seen[name] = pkgs[name]
        stack.extend(pkgs[name]["deps"])

    total = 0
    for name in sorted(seen):
        p = seen[name]
        total += p["size"]
        print(f"{name}\t{p['version']}\t{p['size']} kB\t{p['deb'].name}")
    print(f"# {len(seen)} packages, {total / 1024:.1f} MB installed", file=sys.stderr)
    if missing:
        print("# not built here (provided elsewhere?): " + ", ".join(sorted(missing)), file=sys.stderr)


if __name__ == "__main__":
    main()
