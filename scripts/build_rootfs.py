#!/usr/bin/env python3
"""Assemble the on-device rootfs (usr/) for one ABI from the built .deb files.

Pipeline: resolve runtime closure from `Depends` -> unpack every data.tar ->
keep only <prefix>/usr -> prune dev/doc/test files -> strip ELF -> tar.gz.

Usage:
  build_rootfs.py --abi arm64-v8a --debs build/debs --termux-arch aarch64 \
      --out app/src/main/assets/rootfs-arm64-v8a.tar.gz
"""
import argparse
import gzip
import io
import lzma
import os
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from resolve_closure import dep_names, parse, read_ar, read_control  # noqa: E402

PACKAGE = "com.codeclou.xampp"
PREFIX_REL = f"data/data/{PACKAGE}/files/usr"
ROOTS = ["apache2", "php", "php-apache", "mariadb", "phpmyadmin",
         "dash", "coreutils", "sed", "findutils", "inetutils", "grep"]
# Directory names (relative to usr/) removed from the final image.
PRUNE_DIRS = ["include", "share/man", "share/doc", "share/info", "share/aclocal",
              "share/pkgconfig", "lib/pkgconfig", "lib/cmake", "mysql-test",
              "share/mysql-test", "share/bash-completion", "share/locale",
              "share/zoneinfo-posix", "share/php/pear/tests"]
# Binaries of the MariaDB build we never use on a phone.
PRUNE_BINS = ["mariadb-test", "mariadb-test-embedded", "mysqltest", "mysqltest_embedded",
              "mariadb-embedded", "mariadb-backup", "mariabackup", "mbstream",
              "mariadb-slap", "mysqlslap", "mariadb-client-test", "mysql_client_test",
              "mariadb-client-test-embedded", "mysql_client_test_embedded",
              "mariadb-ldb", "mariadb-tzinfo-to-sql", "my_print_defaults_dbg",
              "aria_pack", "aria_ftdump", "aria_dump_log", "aria_chk", "aria_read_log",
              "innochecksum", "mariadb-hotcopy", "mysqlhotcopy", "mysql_embedded",
              "wsrep_sst_rsync", "wsrep_sst_mariabackup", "wsrep_sst_mysqldump"]


def find_strip():
    sdk = os.environ.get("ANDROID_HOME") or os.path.expanduser("~/Library/Android/sdk")
    cands = sorted(Path(sdk, "ndk").glob("*/toolchains/llvm/prebuilt/*/bin/llvm-strip"))
    return str(cands[-1]) if cands else shutil.which("llvm-strip")


def load_debs(dirs):
    pkgs = {}
    for d in dirs:
        for deb in sorted(Path(d).glob("*.deb")):
            f = parse(read_control(deb))
            pkgs[f["Package"]] = {"deb": deb, "deps": dep_names(f.get("Depends", "")),
                                  "version": f.get("Version", "?")}
    return pkgs


def closure(pkgs, roots):
    seen, stack, missing = {}, list(roots), set()
    while stack:
        n = stack.pop()
        if n in seen:
            continue
        if n not in pkgs:
            missing.add(n)
            continue
        seen[n] = pkgs[n]
        stack.extend(pkgs[n]["deps"])
    return seen, missing


def unpack(deb, dest):
    for name, data in read_ar(deb):
        if name.startswith("data.tar"):
            raw = lzma.decompress(data) if name.endswith(".xz") else (
                gzip.decompress(data) if name.endswith(".gz") else data)
            with tarfile.open(fileobj=io.BytesIO(raw)) as tf:
                tf.extractall(dest, filter="tar")
            return
    raise ValueError(f"{deb}: no data.tar")


def is_elf(path):
    try:
        with open(path, "rb") as f:
            return f.read(4) == b"\x7fELF"
    except OSError:
        return False


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--abi", required=True)
    ap.add_argument("--termux-arch", required=True, help="aarch64 or x86_64")
    ap.add_argument("--debs", required=True, type=Path, help="dir holding <arch>-<name>/ subdirs")
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--no-strip", action="store_true")
    args = ap.parse_args()

    dirs = sorted(args.debs.glob(f"{args.termux_arch}-*"))
    # phpmyadmin is architecture independent; reuse the copy built for aarch64.
    if args.termux_arch != "aarch64":
        dirs += sorted(args.debs.glob("aarch64-phpmyadmin"))
    pkgs = load_debs(dirs)
    seen, missing = closure(pkgs, ROOTS)
    if missing:
        print("missing packages (assumed provided by Android): " + ", ".join(sorted(missing)))
    print(f"{len(seen)} packages in closure")

    stage = Path(tempfile.mkdtemp(prefix="rootfs-"))
    try:
        for name, p in sorted(seen.items()):
            unpack(p["deb"], stage)
        usr = stage / PREFIX_REL
        if not usr.is_dir():
            sys.exit(f"{usr} not found after unpacking")

        for rel in PRUNE_DIRS:
            shutil.rmtree(usr / rel, ignore_errors=True)
        for a in usr.rglob("*.a"):
            a.unlink()
        for b in PRUNE_BINS:
            (usr / "bin" / b).unlink(missing_ok=True)

        strip = None if args.no_strip else find_strip()
        stripped = 0
        if strip:
            for f in usr.rglob("*"):
                if f.is_file() and not f.is_symlink() and is_elf(f):
                    mode = f.stat().st_mode
                    f.chmod(mode | stat.S_IWUSR)
                    r = subprocess.run([strip, "--strip-unneeded", str(f)],
                                       capture_output=True)
                    stripped += r.returncode == 0
            print(f"stripped {stripped} ELF files with {strip}")

        args.out.parent.mkdir(parents=True, exist_ok=True)
        with tarfile.open(args.out, "w:gz", compresslevel=9) as tf:
            tf.add(usr, arcname="usr")
        size_mb = args.out.stat().st_size / 1e6
        raw_mb = sum(f.stat().st_size for f in usr.rglob("*") if f.is_file() and not f.is_symlink()) / 1e6
        print(f"{args.out}: {size_mb:.1f} MB compressed, {raw_mb:.1f} MB unpacked")
    finally:
        shutil.rmtree(stage, ignore_errors=True)


if __name__ == "__main__":
    main()
