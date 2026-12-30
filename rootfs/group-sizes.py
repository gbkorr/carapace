#!/usr/bin/env python3
"""Sizes of package groups in a built image (rootfs/README.md → Package groups: how the table was made).

    rootfs/group-sizes.py IMAGE.tar.xz GROUPS.txt [--xz]

GROUPS.txt: one group per line, `name: pkg pkg …`, in order. Each group's packages are its own
plus their dependency closure, minus what earlier groups already brought (so the order matters:
put the base first). A line starting with `=name:` is measured on its own on top of the groups
before it and doesn't count as installed for later lines (to compare alternatives).

Per group: packages, installed bytes (regular files + symlinks owned by those packages, from
dpkg's .list files; Python bytecode counts for the package that owns the .py), and with --xz the
size of the group's files as their own .tar.xz (xz -6; slightly more than the group adds to the
whole image, since xz finds less to share). Files no package owns are reported as "unowned".
Reads the image as a stream with tarfile (twice with --xz); needs only the Python standard library and xz.
"""
import collections
import io
import os
import re
import subprocess
import sys
import tarfile
import tempfile


def parse_status(text):
    pkgs = {}
    for block in text.split("\n\n"):
        f = {}
        key = None
        for line in block.splitlines():
            if line[:1] in (" ", "\t") and key:
                f[key] += "\n" + line
            elif ":" in line:
                key, _, v = line.partition(":")
                f[key] = v.strip()
        if f.get("Package") and "installed" in f.get("Status", "").split()[-1:]:
            pkgs[f["Package"]] = f
    return pkgs


def dep_names(field):
    out = []
    for alt in filter(None, (s.strip() for s in field.split(","))):
        out.append([re.sub(r"[\s(:].*", "", a.strip()) for a in alt.split("|")])
    return out


def closure(names, pkgs, provides):
    seen, todo = set(), list(names)
    while todo:
        n = todo.pop()
        n = n if n in pkgs else next(iter(provides.get(n, [])), None)
        if n is None or n in seen:
            continue
        seen.add(n)
        f = pkgs[n]
        for alts in dep_names(f.get("Depends", "")) + dep_names(f.get("Pre-Depends", "")):
            pick = next((a for a in alts if a in pkgs or a in provides), None)
            if pick:
                todo.append(pick)
    return seen


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    want_xz = "--xz" in sys.argv
    image, groups_file = args
    groups = []
    for line in open(groups_file):
        line = line.split("#")[0].strip()
        if line:
            name, _, rest = line.partition(":")
            groups.append((name.strip(), rest.split()))

    tf = tarfile.open(image, "r|*")
    members = []
    status = None
    lists = {}
    for m in tf:
        p = m.name.lstrip(".")
        if p == "/var/lib/dpkg/status":
            status = tf.extractfile(m).read().decode()
        elif p.startswith("/var/lib/dpkg/info/") and p.endswith(".list"):
            lists[os.path.basename(p)[:-5].split(":")[0]] = tf.extractfile(m).read().decode().splitlines()
        if m.isfile() or m.issym():
            members.append((p, m.size if m.isfile() else 0))
    pkgs = parse_status(status)
    provides = collections.defaultdict(set)
    for n, f in pkgs.items():
        for alts in dep_names(f.get("Provides", "")):
            provides[alts[0]].add(n)
    owner = {}
    for n in sorted(lists):
        for p in lists[n]:
            owner.setdefault(p, n)

    def owner_of(p):
        if p in owner:
            return owner[p]
        m = re.match(r"(.*)/__pycache__/([^/.]+)\..*\.pyc$", p)
        return owner.get(f"{m.group(1)}/{m.group(2)}.py") if m else None

    by_pkg = collections.defaultdict(list)
    for p, size in members:
        by_pkg[owner_of(p) or "(unowned)"].append((p, size))

    have = set()
    rows = []
    for name, names in groups:
        alone = name.startswith("=")
        missing = [n for n in names if n not in pkgs and n not in provides]
        got = closure(names, pkgs, provides) - have
        if not alone:
            have |= got
        files = [f for n in got for f in by_pkg.get(n, [])]
        rows.append((name, got, files, missing))
    rows.append(("(unowned)", {"(unowned)"}, by_pkg.get("(unowned)", []), []))

    xz_sizes = {}
    if want_xz:
        tmp = tempfile.mkdtemp(prefix="group-sizes-")
        wanted = {}
        for i, (name, _, files, _) in enumerate(rows):
            for p, _ in files:
                wanted.setdefault(p, []).append(i)
        outs = [tarfile.open(os.path.join(tmp, f"{i}.tar"), "w") for i in range(len(rows))]
        tf = tarfile.open(image, "r|*")
        for m in tf:
            p = m.name.lstrip(".")
            for i in wanted.get(p, []):
                outs[i].addfile(m, tf.extractfile(m) if m.isfile() else None)
        for o in outs:
            o.close()
        procs = [subprocess.Popen(["xz", "-6", "-T1", "-k", "-f", os.path.join(tmp, f"{i}.tar")]) for i in range(len(rows))]
        for i, pr in enumerate(procs):
            pr.wait()
            xz_sizes[i] = os.path.getsize(os.path.join(tmp, f"{i}.tar.xz"))
        subprocess.run(["rm", "-rf", tmp])

    mib = lambda b: f"{b / 1048576:7.1f}"
    total = sum(s for _, s in members)
    print(f"{'group':<14} {'pkgs':>5} {'MiB':>7} {'xz MiB':>7}  packages (largest first)")
    for i, (name, got, files, missing) in enumerate(rows):
        size = sum(s for _, s in files)
        per = sorted(((sum(s for _, s in by_pkg.get(n, [])), n) for n in got), reverse=True)
        top = ", ".join(f"{n} {s / 1048576:.0f}" for s, n in per[:8])
        xz = mib(xz_sizes[i]) if i in xz_sizes else "      -"
        print(f"{name:<14} {len(got):>5} {mib(size)} {xz}  {top}" + (f"  MISSING: {missing}" if missing else ""))
    print(f"{'whole image':<14} {len(pkgs):>5} {mib(total)}")


if __name__ == "__main__":
    main()
