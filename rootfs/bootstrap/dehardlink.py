"""Copy a tar, turning hard-link members into regular files with the target's content (the
app's extractor does the same: Android refuses link() to apps). Usage: dehardlink.py IN OUT"""
import sys
import tarfile

src, dst = sys.argv[1], sys.argv[2]
with tarfile.open(src) as tin, tarfile.open(dst, "w", format=tarfile.GNU_FORMAT) as tout:
    n = 0
    for m in tin:
        if m.islnk():
            target = tin.getmember(m.linkname)
            m2 = tarfile.TarInfo(m.name)
            for k in ("mode", "uid", "gid", "uname", "gname", "mtime"):
                setattr(m2, k, getattr(target, k))
            m2.size = target.size
            tout.addfile(m2, tin.extractfile(target))
            n += 1
        elif m.isreg():
            tout.addfile(m, tin.extractfile(m))
        else:
            tout.addfile(m)
print(f"dehardlink: {n} hard links copied", file=sys.stderr)
