#!/usr/bin/env bash
# Host test of the gamepad layer (--ratbox-input, native/ext/input.c): builds
# proot for the build machine (as usb-host-test.sh does), runs the host's own
# programs under it (-r /) against a fake control server that plays the app's
# part (android/README.md → Gamepads: gamepad.open hands over one end of a
# socket pair, events are written to it, the pad's description, state and
# effect files are in DIR/pads), and checks what a guest program sees:
#
#   - stat() of the nodes (character devices 13:64+N and 13:N, statx too),
#     the hand-over (O_NONBLOCK, FD_CLOEXEC), the errors, the request;
#   - every evdev and joydev ioctl the extension answers, against the files;
#   - events read as struct input_event / struct js_event, rumble effects
#     uploaded (EVIOCSFF) and played (write of EV_FF);
#   - libevdev (python3-libevdev) and SDL2 (ctypes, libSDL2-2.0.so.0): SDL's
#     fallback detection (SDL_JOYSTICK_DISABLE_UDEV=1: /dev/input with
#     inotify, the guest session's choice) with two pads, the game
#     controller mapping, buttons, axes, rumble and hot-plug; and SDL's
#     udev detection on the sysfs tree (libudev reading /sys/class/input).
#     Each is skipped if the host lacks it.
#
#   native/test/input-host-test.sh            # build + test
#   KEEP=1 native/test/input-host-test.sh     # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/input-host-test.sh   # reuse a host build
#   GAMEPAD_TREE=DIR native/test/input-host-test.sh         # also the app's own files
#
# GAMEPAD_TREE: the files the app's code writes (GamepadFilesTest with
# RATBOX_GAMEPAD_TREE_OUT=DIR: DIR/input/{dev,pads}, DIR/sysfs, DIR/frames):
# libevdev and SDL then read those instead of this script's fixtures.
#
# Needs: gcc, make, talloc (headers + lib), python3. See native/README.md →
# Gamepads.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-input-test.XXXXXX")
[ -n "${KEEP:-}" ] || trap 'rm -rf "$W"' EXIT

if [ -z "${PROOT:-}" ]; then
    echo "==> building proot for the host in $W/build"
    mkdir -p "$W/build/proot"
    git -C "$NATIVE/proot" archive --format=tar HEAD | tar -x -C "$W/build/proot"
    for p in "$NATIVE"/patches/proot/*.patch; do patch -d "$W/build/proot" -p1 --batch --forward -s < "$p"; done
    cp -r "$NATIVE/ext" "$W/build/proot/src/ext"
    make -C "$W/build/proot/src" -j"$(nproc)" -s GIT=false HAS_LOADER_32BIT= \
        CFLAGS="-O2 -fno-jump-tables -fno-asynchronous-unwind-tables -fno-unwind-tables" \
        proot loader/loader > "$W/build.log" 2>&1 || { tail -30 "$W/build.log"; exit 1; }
    PROOT=$W/build/proot/src/proot
    export PROOT_LOADER=$W/build/proot/src/loader/loader
fi
export PROOT_TMP_DIR=$W/ptmp
mkdir -p "$PROOT_TMP_DIR" "$W/usb"

# --- fixtures: the app's files for two pads, its sysfs tree -------------------
cat > "$W/fixtures.py" <<'EOF'
import os, struct, sys
W = sys.argv[1]
inp, sysfs = os.path.join(W, "input"), os.path.join(W, "sysfs")
os.makedirs(os.path.join(inp, "dev")); os.makedirs(os.path.join(inp, "pads"))
STICK = (-32768, 32767, 16, 128, 0)
pads = {
    "p1": dict(name="Ratbox Test Pad", ids=(6, 0x45e, 0x28e, 1), keys=[304, 305, 307, 308, 310, 311, 314, 315, 316, 317, 318],
               abs={0: STICK, 1: STICK, 3: STICK, 4: STICK, 2: (0, 1023, 0, 0, 0), 5: (0, 1023, 0, 0, 0), 16: (-1, 1, 0, 0, 0), 17: (-1, 1, 0, 0, 0)},
               ff=True, n=0),
    "p2": dict(name="Second Pad", ids=(6, 0x54c, 0x9cc, 1), keys=[304, 305, 307, 308, 310, 311, 312, 313, 314, 315, 316, 317, 318],
               abs={0: STICK, 1: STICK}, ff=False, n=1),
}
def bitmap(codes):
    longs = [0] * (max(codes) // 64 + 1 if codes else 1)
    for c in codes: longs[c // 64] |= 1 << (c % 64)
    while len(longs) > 1 and longs[-1] == 0: longs.pop()
    return " ".join("%x" % l for l in reversed(longs))
for pid, p in pads.items():
    with open(os.path.join(inp, "pads", pid + ".desc"), "w") as f:
        f.write("name %s\nphys ratbox/gamepad/%d\nuniq \nid %x %x %x %x\n" % ((p["name"], p["n"]) + p["ids"]))
        f.write("key %s\n" % " ".join(map(str, p["keys"])))
        for c, a in sorted(p["abs"].items()): f.write("abs %d %d %d %d %d %d\n" % ((c,) + a))
        if p["ff"]: f.write("ff 80\neffects 16\n")
        f.write("jsaxes %s\njsbuttons %s\n" % (" ".join(map(str, sorted(p["abs"]))), " ".join(map(str, p["keys"]))))
    state = bytearray(360); state[0:4] = b"RBGS"
    if pid == "p1":
        state[8 + 305 // 8] |= 1 << (305 % 8)          # B held
        struct.pack_into("<i", state, 104 + 4 * 0, 1234)  # ABS_X
    open(os.path.join(inp, "pads", pid + ".state"), "wb").write(state)
    open(os.path.join(inp, "pads", pid + ".ff"), "wb").write(bytes(256))
    # sysfs, as the kernel shows a virtual input device
    d = os.path.join(sysfs, "devices/virtual/input/input%d" % p["n"]); os.makedirs(os.path.join(d, "id")); os.makedirs(os.path.join(d, "capabilities"))
    for k, v in zip(("bustype", "vendor", "product", "version"), p["ids"]): open(os.path.join(d, "id", k), "w").write("%04x\n" % v)
    ev = [0, 1, 3] + ([21] if p["ff"] else [])
    caps = {"ev": bitmap(ev), "key": bitmap(p["keys"]), "abs": bitmap(list(p["abs"])), "rel": "0", "msc": "0", "led": "0", "snd": "0", "sw": "0",
            "ff": bitmap([80]) if p["ff"] else "0"}
    for k, v in caps.items(): open(os.path.join(d, "capabilities", k), "w").write(v + "\n")
    for k, v in (("name", p["name"]), ("phys", "ratbox/gamepad/%d" % p["n"]), ("uniq", ""), ("properties", "0")):
        open(os.path.join(d, k), "w").write(v + "\n")
    props = "ID_INPUT=1\nID_INPUT_JOYSTICK=1\n"
    open(os.path.join(d, "uevent"), "w").write("PRODUCT=%x/%x/%x/%x\nNAME=\"%s\"\nPHYS=\"ratbox/gamepad/%d\"\nUNIQ=\"\"\nPROP=0\nEV=%s\nKEY=%s\nABS=%s\n%s" % (
        p["ids"] + (p["name"], p["n"], caps["ev"], caps["key"], caps["abs"], props)))
    os.symlink("../../../../class/input", os.path.join(d, "subsystem"))
    for node, minor in (("event%d" % p["n"], 64 + p["n"]), ("js%d" % p["n"], p["n"])):
        e = os.path.join(d, node); os.makedirs(e)
        open(os.path.join(e, "dev"), "w").write("13:%d\n" % minor)
        open(os.path.join(e, "uevent"), "w").write("MAJOR=13\nMINOR=%d\nDEVNAME=input/%s\n%s" % (minor, node, props))
        os.symlink("../../../../../class/input", os.path.join(e, "subsystem"))
        os.symlink("../../input%d" % p["n"], os.path.join(e, "device"))
        os.makedirs(os.path.join(sysfs, "class/input"), exist_ok=True)
        os.symlink("../../devices/virtual/input/input%d/%s" % (p["n"], node), os.path.join(sysfs, "class/input", node))
        os.makedirs(os.path.join(sysfs, "dev/char"), exist_ok=True)   # libudev's devnum lookup (SDL's product info)
        os.symlink("../../devices/virtual/input/input%d/%s" % (p["n"], node), os.path.join(sysfs, "dev/char", "13:%d" % minor))
        if node.startswith("event") or pid == "p1":
            open(os.path.join(inp, "dev", node), "w").close(); os.chmod(os.path.join(inp, "dev", node), 0o666)
    os.symlink("../../devices/virtual/input/input%d" % p["n"], os.path.join(sysfs, "class/input", "input%d" % p["n"]))
EOF
python3 "$W/fixtures.py" "$W"

# --- the fake app ----------------------------------------------------------
cat > "$W/server.py" <<'EOF'
import json, os, selectors, socket, struct, sys, time
path, trigger, log_path, inp = sys.argv[1:5]
frames = sys.argv[5] if len(sys.argv) > 5 else None   # GAMEPAD_TREE: what the app's code would send
log = open(log_path, "a", buffering=1)
NODES = {"event0": ("p1", False), "event1": ("p2", False), "js0": ("p1", True), "event2": ("p2", False)}
if frames:
    NODES = {}
    for line in open(os.path.join(frames, "nodes")):
        n, pad, kind = line.split(); NODES[n] = (pad, kind == "js")
    NODES["event2"] = NODES["event1"]
def tree_frame(cmd):
    pad = NODES["event0"][0]
    with open(os.path.join(inp, "pads", pad + ".state"), "r+b") as f: f.write(open(os.path.join(frames, "%s.%s.state" % (pad, cmd)), "rb").read())
    for c in clients:
        if c[1] == pad: c[0].sendall(open(os.path.join(frames, "%s.%s.%s" % (pad, cmd, "js" if c[2] else "evdev")), "rb").read())
clients = []   # [sock, pad, js]
sel = selectors.DefaultSelector()
srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); srv.bind(path); srv.listen(8)
trg = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM); trg.bind(trigger)
sel.register(srv, selectors.EVENT_READ, "srv"); sel.register(trg, selectors.EVENT_READ, "trg")
KEYS = {"p1": [304, 305, 307, 308, 310, 311, 314, 315, 316, 317, 318]}
AXES = {"p1": [0, 1, 2, 3, 4, 5, 16, 17]}
def ev(t, c, v):
    now = time.time(); return struct.pack("@llHHi", int(now), int(now % 1 * 1e6), t, c, v)
def jsev(v, t, n): return struct.pack("<IhBB", int(time.monotonic() * 1000) & 0xffffffff, v, t, n)
def state(pad, keys, axes):
    p = os.path.join(inp, "pads", pad + ".state"); b = bytearray(open(p, "rb").read())
    for k, v in keys.items():
        if v: b[8 + k // 8] |= 1 << (k % 8)
        else: b[8 + k // 8] &= ~(1 << (k % 8)) & 0xff
    for a, v in axes.items(): struct.pack_into("<i", b, 104 + 4 * a, v)
    with open(p, "r+b") as f: f.write(b)
def frame(pad, keys, axes):
    state(pad, keys, axes)
    data = b"".join(ev(1, k, v) for k, v in keys.items()) + b"".join(ev(3, a, v) for a, v in axes.items()) + ev(0, 0, 0)
    for c in clients:
        if c[1] != pad: continue
        if c[2]:
            out = b"".join(jsev(v, 1, KEYS[pad].index(k)) for k, v in keys.items()) + \
                  b"".join(jsev(max(-32767, min(32767, v if a not in (2, 5) else v * 64 - 32767)), 2, AXES[pad].index(a)) for a, v in axes.items())
            c[0].sendall(out)
        else:
            c[0].sendall(data)
def reply(c, r, fds=()):
    data = (json.dumps(r, separators=(",", ":")) + "\n").encode()
    if fds: socket.send_fds(c, [data[:1]], list(fds)); c.sendall(data[1:])
    else: c.sendall(data)
while True:
    for key, _ in sel.select():
        if key.data == "srv":
            c, _ = srv.accept(); f = c.makefile("rb")
            for line in f:
                m = json.loads(line); r = {"id": m["id"]}
                if m["method"] == "hello": reply(c, dict(r, result={"protocol": 1})); continue
                p = m["params"]; log.write("open %s %s\n" % (p["node"], p.get("program")))
                if p["node"] == "event8": reply(c, dict(r, error={"code": "unavailable", "message": "off", "data": {"cause": {"kind": "kill_switch"}}})); continue
                if p["node"] not in NODES: reply(c, dict(r, error={"code": "not_found", "message": "gone"})); continue
                pad, js = NODES[p["node"]]
                mine, theirs = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
                mine.setblocking(False)
                clients.append([mine, pad, js]); sel.register(mine, selectors.EVENT_READ, "client")
                if js and frames: mine.sendall(open(os.path.join(frames, pad + ".init.js"), "rb").read())
                elif js:   # joydev's init events
                    st = open(os.path.join(inp, "pads", pad + ".state"), "rb").read()
                    mine.sendall(b"".join(jsev(st[8 + k // 8] >> (k % 8) & 1, 0x81, i) for i, k in enumerate(KEYS[pad])) +
                                 b"".join(jsev(0, 0x82, i) for i in range(len(AXES[pad]))))
                reply(c, dict(r, result={"fd": 0, "pad": pad, "kind": "js" if js else "evdev"}), [theirs.fileno()]); theirs.close()
            c.close()
        elif key.data == "trg":
            cmd = trg.recv(100).decode()
            if frames: tree_frame(cmd)
            elif cmd == "press": frame("p1", {304: 1}, {0: 20000, 5: 1023})
            elif cmd == "release": frame("p1", {304: 0}, {0: 0, 5: 0})
            log.write("trigger %s\n" % cmd)
        else:
            s = key.fileobj
            try: data = s.recv(4096)
            except BlockingIOError: continue
            except OSError: data = b""
            if not data:
                sel.unregister(s); clients[:] = [c for c in clients if c[0] is not s]; s.close(); continue
            for i in range(len(data) // 24):
                _s, _u, t, code, v = struct.unpack_from("@llHHi", data, i * 24)
                if t == 0x15: log.write("ff %s %d %d\n" % (next(c[1] for c in clients if c[0] is s), code, v))
EOF
python3 "$W/server.py" "$W/control.sock" "$W/trigger.sock" "$W/server.log" "$W/input" & SERVER=$!
trap 'kill $SERVER 2>/dev/null; [ -n "${KEEP:-}" ] || rm -rf "$W"' EXIT
for _ in $(seq 50); do [ -S "$W/control.sock" ] && break; sleep 0.1; done

# --- what a guest program sees ------------------------------------------------
cat > "$W/guest.py" <<'EOF'
import ctypes, errno, fcntl, os, select, socket, stat, struct, sys
TRIGGER = sys.argv[1]
fails = 0
def check(name, ok, detail=""):
    global fails
    print(("PASS " if ok else "FAIL ") + name + ("" if ok else "  " + str(detail)))
    fails += 0 if ok else 1
def err(f):
    try: f(); return 0
    except OSError as e: return e.errno
def ioc(d, t, nr, size): return (d << 30) | (size << 16) | (ord(t) << 8) | nr
R, Wr = 2, 1
def ioctl_buf(fd, req, size):
    buf = ctypes.create_string_buffer(size)
    r = libc.ioctl(fd, ctypes.c_ulong(req), buf)
    return r, (ctypes.get_errno() if r < 0 else 0), buf.raw
libc = ctypes.CDLL(None, use_errno=True)
def bits(b): return {i * 8 + j for i, x in enumerate(b) for j in range(8) if x >> j & 1}
def trigger(cmd):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM); s.sendto(cmd.encode(), TRIGGER); s.close()

# nodes
st = os.stat("/dev/input/event0")
check("stat: evdev node is a character device 13:64, mode 0666",
      stat.S_ISCHR(st.st_mode) and os.major(st.st_rdev) == 13 and os.minor(st.st_rdev) == 64 and st.st_mode & 0o777 == 0o666, oct(st.st_mode))
check("stat: second pad 13:65", os.minor(os.stat("/dev/input/event1").st_rdev) == 65)
st = os.lstat("/dev/input/js0")
check("lstat: joydev node 13:0", stat.S_ISCHR(st.st_mode) and os.minor(st.st_rdev) == 0)
class Statx(ctypes.Structure):
    _fields_ = [("mask", ctypes.c_uint32), ("blksize", ctypes.c_uint32), ("attributes", ctypes.c_uint64), ("nlink", ctypes.c_uint32),
                ("uid", ctypes.c_uint32), ("gid", ctypes.c_uint32), ("mode", ctypes.c_uint16), ("pad", ctypes.c_uint16), ("ino", ctypes.c_uint64),
                ("rest", ctypes.c_uint8 * 88), ("rdev_major", ctypes.c_uint32), ("rdev_minor", ctypes.c_uint32), ("more", ctypes.c_uint8 * 120)]
sx = Statx()
r = libc.statx(-100, b"/dev/input/event1", 0, 0xfff, ctypes.byref(sx))
check("statx: character device 13:65", r == 0 and stat.S_ISCHR(sx.mode) and (sx.rdev_major, sx.rdev_minor) == (13, 65), (r, oct(sx.mode), sx.rdev_major, sx.rdev_minor))
check("stat of /dev/input itself is a directory", stat.S_ISDIR(os.stat("/dev/input").st_mode))
check("/dev/input lists the placeholders", sorted(os.listdir("/dev/input")) == ["event0", "event1", "js0"], os.listdir("/dev/input"))

# open
fd = os.open("/dev/input/event0", os.O_RDONLY | os.O_NONBLOCK)
check("open hands over a socket, O_NONBLOCK applied: read() is EAGAIN", err(lambda: os.read(fd, 24)) == errno.EAGAIN)
check("O_NONBLOCK in F_GETFL", fcntl.fcntl(fd, fcntl.F_GETFL) & os.O_NONBLOCK)
fd2 = libc.open(b"/dev/input/event0", os.O_RDWR)
check("no O_NONBLOCK, no FD_CLOEXEC unless asked", fd2 >= 0 and not fcntl.fcntl(fd2, fcntl.F_GETFL) & os.O_NONBLOCK
      and not fcntl.fcntl(fd2, fcntl.F_GETFD) & fcntl.FD_CLOEXEC, fd2)
check("the lowest free fd", fd2 == fd + 1, (fd, fd2))

# evdev ioctls
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x01, 4), 4)
check("EVIOCGVERSION", r == 0 and struct.unpack("i", b)[0] == 0x010001, (r, e))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x02, 8), 8)
check("EVIOCGID", r == 0 and struct.unpack("HHHH", b) == (6, 0x45e, 0x28e, 1), struct.unpack("HHHH", b))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x06, 256), 256)
check("EVIOCGNAME: the name, length with the NUL", r == 16 and b[:16] == b"Ratbox Test Pad\0", (r, b[:20]))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x06, 4), 4)
check("EVIOCGNAME(4): truncated to 4", r == 4 and b == b"Ratb", (r, b))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x07, 64), 64)
check("EVIOCGPHYS", b.split(b"\0")[0] == b"ratbox/gamepad/0", b[:20])
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x08, 64), 64)
check("EVIOCGUNIQ: empty", r == 1 and b[0] == 0, (r, e))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x09, 8), 8)
check("EVIOCGPROP: none", r == 8 and not any(b), (r, b))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x20, 8), 8)
check("EVIOCGBIT(0): SYN KEY ABS FF", r == 8 and bits(b) == {0, 1, 3, 21}, (r, bits(b)))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x21, 96), 96)
check("EVIOCGBIT(EV_KEY): the pad's buttons", r == 96 and bits(b) == {304, 305, 307, 308, 310, 311, 314, 315, 316, 317, 318}, (r, sorted(bits(b))))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x21, 512), 512)
check("EVIOCGBIT(EV_KEY) with a bigger buffer: 96 bytes", r == 96, r)
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x23, 8), 8)
check("EVIOCGBIT(EV_ABS)", bits(b) == {0, 1, 2, 3, 4, 5, 16, 17}, sorted(bits(b)))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x35, 16), 16)
check("EVIOCGBIT(EV_FF): FF_RUMBLE", r == 16 and bits(b) == {80}, (r, bits(b)))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x22, 8), 8)
check("EVIOCGBIT(EV_REL): none", r == 8 and not any(b))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x40, 24), 24)
check("EVIOCGABS(ABS_X): range and the state file's value", r == 0 and struct.unpack("6i", b) == (1234, -32768, 32767, 16, 128, 0), struct.unpack("6i", b))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x45, 24), 24)
check("EVIOCGABS(ABS_RZ): a trigger", struct.unpack("6i", b)[1:3] == (0, 1023), struct.unpack("6i", b))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x18, 96), 96)
check("EVIOCGKEY: B held (state file)", r == 96 and bits(b) == {305}, (r, bits(b)))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x19, 8), 8)
check("EVIOCGLED: none", r == 8 and not any(b))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x84, 4), 4)
check("EVIOCGEFFECTS: 16", r == 0 and struct.unpack("i", b)[0] == 16, (r, b))
check("EVIOCGRAB: accepted", libc.ioctl(fd, ctypes.c_ulong(ioc(Wr, "E", 0x90, 4)), 1) == 0)
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x0a, 8), 8)
check("EVIOCGMTSLOTS: EINVAL", r == -1 and e == errno.EINVAL, (r, e))
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x03, 8), 8)
check("EVIOCGREP: ENOSYS (no autorepeat)", r == -1 and e == errno.ENOSYS, (r, e))
r, e, b = ioctl_buf(fd, ioc(R, "j", 0x11, 1), 1)
check("a joydev ioctl on an evdev node: EINVAL", r == -1 and e == errno.EINVAL, (r, e))
r, e, b = ioctl_buf(fd, 0x5401, 64)  # TCGETS
check("another ioctl goes to the kernel (ENOTTY on the socket)", r == -1 and e == errno.ENOTTY, (r, e))
d = os.dup(fd)
r, e, b = ioctl_buf(d, ioc(R, "E", 0x06, 256), 256)
check("a dup()ed descriptor is answered too", r == 16, (r, e))
os.close(d)
pid = os.fork()
if pid == 0:
    r, e, b = ioctl_buf(fd, ioc(R, "E", 0x02, 8), 8)
    os._exit(0 if r == 0 else 1)
check("an inherited descriptor in a child is answered", os.waitpid(pid, 0)[1] == 0)

# rumble
class Effect(ctypes.Structure):
    _fields_ = [("type", ctypes.c_uint16), ("id", ctypes.c_int16), ("direction", ctypes.c_uint16), ("button", ctypes.c_uint16),
                ("interval", ctypes.c_uint16), ("length", ctypes.c_uint16), ("delay", ctypes.c_uint16), ("pad", ctypes.c_uint16),
                ("strong", ctypes.c_uint16), ("weak", ctypes.c_uint16), ("rest", ctypes.c_uint8 * 28)]
check("struct ff_effect is 48 bytes here", ctypes.sizeof(Effect) == 48)
eff = Effect(type=0x50, id=-1, length=300, strong=0xffff, weak=0x8000)
EVIOCSFF = ioc(Wr, "E", 0x80, 48)
r = libc.ioctl(fd2, ctypes.c_ulong(EVIOCSFF), ctypes.byref(eff))
check("EVIOCSFF: a new rumble effect gets id 0", r == 0 and eff.id == 0, (r, ctypes.get_errno(), eff.id))
eff2 = Effect(type=0x50, id=-1, length=100, strong=1, weak=2)
r = libc.ioctl(fd2, ctypes.c_ulong(EVIOCSFF), ctypes.byref(eff2))
check("EVIOCSFF: the next one id 1", r == 0 and eff2.id == 1, (r, eff2.id))
eff.strong = 0x4000
r = libc.ioctl(fd2, ctypes.c_ulong(EVIOCSFF), ctypes.byref(eff))
check("EVIOCSFF with id 0 updates it", r == 0 and eff.id == 0)
ff = open(sys.argv[2], "rb").read()
check("the effect is in <pad>.ff for the app", ff[0] == 1 and ff[1] == 0x50 and struct.unpack_from("<HHHH", ff, 2) == (0x4000, 0x8000, 300, 0), ff[:16].hex())
bad = Effect(type=0x51, id=-1)
r = libc.ioctl(fd2, ctypes.c_ulong(EVIOCSFF), ctypes.byref(bad))
check("EVIOCSFF of a periodic effect: EINVAL (rumble only)", r == -1 and ctypes.get_errno() == errno.EINVAL)
check("EVIOCRMFF frees id 1", libc.ioctl(fd2, ctypes.c_ulong(ioc(Wr, "E", 0x81, 4)), 1) == 0 and open(sys.argv[2], "rb").read()[16] == 0)
check("EVIOCRMFF of a free id: EINVAL", libc.ioctl(fd2, ctypes.c_ulong(ioc(Wr, "E", 0x81, 4)), 5) == -1)
os.write(fd2, struct.pack("@llHHi", 0, 0, 0x15, 0, 1))   # play effect 0

# events
trigger("press")
ready = select.select([fd], [], [], 3)[0]
data = os.read(fd, 24 * 16) if ready else b""
evs = [struct.unpack_from("@llHHi", data, i)[2:] for i in range(0, len(data) - len(data) % 24, 24)]
check("events arrive as struct input_event: A, ABS_X, ABS_RZ, SYN", evs == [(1, 304, 1), (3, 0, 20000), (3, 5, 1023), (0, 0, 0)], evs)
r, e, b = ioctl_buf(fd, ioc(R, "E", 0x18, 96), 96)
check("EVIOCGKEY follows the state: A and B held", bits(b) == {304, 305}, bits(b))
trigger("release")
select.select([fd], [], [], 3); os.read(fd, 24 * 16)

# joydev
j = os.open("/dev/input/js0", os.O_RDONLY | os.O_NONBLOCK)
r, e, b = ioctl_buf(j, ioc(R, "j", 0x01, 4), 4)
check("JSIOCGVERSION", r == 0 and struct.unpack("I", b)[0] == 0x020100, (r, e))
r, e, b = ioctl_buf(j, ioc(R, "j", 0x11, 1), 1)
check("JSIOCGAXES: 8", r == 0 and b[0] == 8, (r, b))
r, e, b = ioctl_buf(j, ioc(R, "j", 0x12, 1), 1)
check("JSIOCGBUTTONS: 11", r == 0 and b[0] == 11, (r, b))
r, e, b = ioctl_buf(j, ioc(R, "j", 0x13, 128), 128)
check("JSIOCGNAME", r == 16 and b[:15] == b"Ratbox Test Pad", (r, b[:16]))
r, e, b = ioctl_buf(j, ioc(R, "j", 0x32, 64), 64)
check("JSIOCGAXMAP", r == 64 and list(b[:8]) == [0, 1, 2, 3, 4, 5, 16, 17], (r, list(b[:8])))
r, e, b = ioctl_buf(j, ioc(R, "j", 0x34, 1024), 1024)
check("JSIOCGBTNMAP", r == 1024 and list(struct.unpack_from("11H", b)) == [304, 305, 307, 308, 310, 311, 314, 315, 316, 317, 318], (r, struct.unpack_from("11H", b)))
r, e, b = ioctl_buf(j, ioc(R, "j", 0x22, 36), 36 * 8)
c0 = struct.unpack_from("8ihH", b)
check("JSIOCGCORR: joydev's default correction", r == 0 and c0[9] == 1 and c0[:4] == (-128, 128, 16513, 16513), c0)
data = b""
for _ in range(20):
    if not select.select([j], [], [], 1)[0]: break
    data += os.read(j, 8 * 64)
    if len(data) >= 8 * 19: break
init = [struct.unpack_from("<IhBB", data, i)[1:] for i in range(0, len(data), 8)]
check("js: init events for 11 buttons (B held) and 8 axes", len(init) == 19 and init[1] == (1, 0x81, 1) and init[11] == (0, 0x82, 0), init[:3])
r, e, b = ioctl_buf(j, ioc(R, "E", 0x06, 64), 64)
check("an evdev ioctl on a joydev node: EINVAL", r == -1 and e == errno.EINVAL, (r, e))

# errors
check("no placeholder: ENOENT", err(lambda: os.open("/dev/input/event9", os.O_RDONLY)) == errno.ENOENT)
check("O_DIRECTORY: ENOTDIR", err(lambda: os.open("/dev/input/event0", os.O_RDONLY | os.O_DIRECTORY)) == errno.ENOTDIR)
check("O_PATH opens the placeholder", err(lambda: os.close(os.open("/dev/input/event0", os.O_PATH))) == 0)
os.close(fd); os.close(fd2); os.close(j)
sys.exit(1 if fails else 0)
EOF

# The app's command line (android/README.md → proot launch contract), --ratbox-onestop included.
ONESTOP=--ratbox-onestop
run() { "$PROOT" -0 --ratbox-ids --ratbox-dev $ONESTOP --ratbox-sys="$1" --ratbox-usb="$W/usb:$W/control.sock" --ratbox-input="$2:$W/control.sock" -r / "${@:3}"; }

status=0
echo "==> guest checks without --ratbox-onestop"
ONESTOP= run "$W/sysfs" "$W/input" python3 "$W/guest.py" "$W/trigger.sock" "$W/input/pads/p1.ff" || status=1
echo "==> guest checks with --ratbox-onestop (the app's)"
python3 -c 'import struct, sys
open(sys.argv[1], "wb").write(bytes(256))
b = bytearray(open(sys.argv[2], "rb").read()); struct.pack_into("<i", b, 104, 1234); open(sys.argv[2], "wb").write(b)' \
    "$W/input/pads/p1.ff" "$W/input/pads/p1.state"   # as the fixtures had them
run "$W/sysfs" "$W/input" python3 "$W/guest.py" "$W/trigger.sock" "$W/input/pads/p1.ff" || status=1
if grep -q "^open event0 python3" "$W/server.log"; then echo "PASS request names the node and program"
else echo "FAIL request names the node and program: $(head -1 "$W/server.log")"; status=1; fi
if grep -q "^ff p1 0 1" "$W/server.log"; then echo "PASS the EV_FF play write reaches the app"
else echo "FAIL EV_FF play: $(cat "$W/server.log")"; status=1; fi
# Missing pads: the app answers not_found / unavailable for placeholders it doesn't know.
: > "$W/input/dev/event7"; : > "$W/input/dev/event8"
out=$(run "$W/sysfs" "$W/input" python3 -c 'import os
for n in ("event7", "event8"):
    try: os.open("/dev/input/" + n, os.O_RDONLY); print(n, 0)
    except OSError as e: print(n, e.errno)' 2>&1)
if [ "$out" = "$(printf 'event7 19\nevent8 13')" ]; then echo "PASS errors: not_found -> ENODEV, unavailable (bridge off) -> EACCES"
else echo "FAIL errors: $out"; status=1; fi
rm -f "$W/input/dev/event7" "$W/input/dev/event8"

# --- libevdev and SDL2 --------------------------------------------------------
cat > "$W/evdev_check.py" <<'EOF'
import os, select, socket, sys
import libevdev
fails = 0
def check(name, ok, detail=""):
    global fails
    print(("PASS " if ok else "FAIL ") + name + ("" if ok else "  " + str(detail))); fails += 0 if ok else 1
f = open("/dev/input/event0", "rb"); os.set_blocking(f.fileno(), False)
d = libevdev.Device(f)
check("libevdev: name and ids", d.name == sys.argv[2] and d.id["vendor"] == int(sys.argv[3], 16), (d.name, d.id))
check("libevdev: BTN_SOUTH, ABS_RX, FF_RUMBLE", d.has(libevdev.EV_KEY.BTN_SOUTH) and d.has(libevdev.EV_ABS.ABS_RX) and d.has(libevdev.EV_FF.FF_RUMBLE))
check("libevdev: ABS_X range", d.absinfo[libevdev.EV_ABS.ABS_X].maximum == 32767 and d.absinfo[libevdev.EV_ABS.ABS_X].minimum == -32768,
      d.absinfo[libevdev.EV_ABS.ABS_X])
s = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM); s.sendto(b"press", sys.argv[1])
select.select([f], [], [], 3)
evs = [(e.type.value, e.code.value, e.value) for e in d.events()]
check("libevdev: the press as events", (1, 304, 1) in evs and (3, 0, int(sys.argv[4])) in evs, evs)
check("libevdev: its state follows", d.value[libevdev.EV_KEY.BTN_SOUTH] == 1 and d.absinfo[libevdev.EV_ABS.ABS_X].value == int(sys.argv[4]))
s.sendto(b"release", sys.argv[1]); select.select([f], [], [], 3); list(d.events())
sys.exit(1 if fails else 0)
EOF
if python3 -c "import libevdev" 2> /dev/null; then
    echo "==> libevdev (python3-libevdev)"
    run "$W/sysfs" "$W/input" python3 "$W/evdev_check.py" "$W/trigger.sock" "Ratbox Test Pad" 045e 20000 || status=1
else
    echo "SKIP libevdev: no python3-libevdev"
fi

cat > "$W/sdl.py" <<'EOF'
import ctypes, os, socket, sys, time
mode, trigger, extra = sys.argv[1], sys.argv[2], sys.argv[3]
if mode == "fallback": os.environ["SDL_JOYSTICK_DISABLE_UDEV"] = "1"
sdl = ctypes.CDLL("libSDL2-2.0.so.0")
for fn in ("SDL_JoystickNameForIndex", "SDL_GameControllerName", "SDL_GameControllerMapping", "SDL_GetError", "SDL_JoystickGetGUIDString"):
    getattr(sdl, fn).restype = ctypes.c_char_p
sdl.SDL_GameControllerOpen.restype = ctypes.c_void_p
V, I, U16, U32 = ctypes.c_void_p, ctypes.c_int, ctypes.c_uint16, ctypes.c_uint32
for fn, args in (("SDL_GameControllerName", [V]), ("SDL_GameControllerMapping", [V]), ("SDL_GameControllerGetButton", [V, I]),
                 ("SDL_GameControllerGetAxis", [V, I]), ("SDL_GameControllerHasRumble", [V]), ("SDL_GameControllerRumble", [V, U16, U16, U32])):
    getattr(sdl, fn).argtypes = args
fails = 0
def check(name, ok, detail=""):
    global fails
    print(("PASS " if ok else "FAIL ") + "SDL2 (%s): " % mode + name + ("" if ok else "  " + str(detail))); fails += 0 if ok else 1
def pump(secs, until):
    end = time.time() + secs
    while time.time() < end:
        sdl.SDL_PumpEvents(); sdl.SDL_GameControllerUpdate()
        if until(): return True
        time.sleep(0.02)
    return False
check("SDL_Init(GAMECONTROLLER)", sdl.SDL_Init(0x2000 | 0x200 | 0x4000) == 0, sdl.SDL_GetError())
n = sdl.SDL_NumJoysticks()
names = sorted(sdl.SDL_JoystickNameForIndex(i).decode() for i in range(n))
# SDL names pads it knows by vendor and product (045e:028e: "Xbox 360 Controller"), others by EVIOCGNAME.
check("both pads found, each once (st_rdev tells them apart)", n == 2 and (extra != "fixtures" or "Second Pad" in names), (n, names))
idx = next((i for i in range(n) if sdl.SDL_JoystickGetDeviceVendor(i) == 0x045e), 0)   # the pad the trigger presses
check("a game controller (the Linux gamepad layout maps automatically)", sdl.SDL_IsGameController(idx) == 1)
c = sdl.SDL_GameControllerOpen(idx)
check("SDL_GameControllerOpen", bool(c), sdl.SDL_GetError())
m = (sdl.SDL_GameControllerMapping(c) or b"").decode()
check("mapping: a:b0, leftx:a0, the triggers on a2/a5, the d-pad on the hat", all(x in m for x in ("a:b0", "leftx:a0", "lefttrigger:a2", "righttrigger:a5", "dpup:h0.1")), m)
s = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM); s.sendto(b"press", trigger)
check("A pressed, left stick right, right trigger down",
      pump(3, lambda: sdl.SDL_GameControllerGetButton(c, 0) == 1 and sdl.SDL_GameControllerGetAxis(c, 0) > 15000 and sdl.SDL_GameControllerGetAxis(c, 5) > 30000),
      (sdl.SDL_GameControllerGetButton(c, 0), sdl.SDL_GameControllerGetAxis(c, 0), sdl.SDL_GameControllerGetAxis(c, 5)))
s.sendto(b"release", trigger)
check("released", pump(3, lambda: sdl.SDL_GameControllerGetButton(c, 0) == 0 and abs(sdl.SDL_GameControllerGetAxis(c, 0)) < 1000))
check("B (held in the state file when opened) reads as held", sdl.SDL_GameControllerGetButton(c, 1) == 1)
check("rumble supported and played", sdl.SDL_GameControllerHasRumble(c) == 1 and sdl.SDL_GameControllerRumble(c, 0xffff, 0x8000, 200) == 0, sdl.SDL_GetError())
if mode == "fallback":
    open("/dev/input/event2", "w").close()   # hot-plug: a placeholder appears (inotify)
    check("hot-plug: a new node is found", pump(5, lambda: sdl.SDL_NumJoysticks() == 3), sdl.SDL_NumJoysticks())
    os.unlink("/dev/input/event2")
    check("hot-unplug: its node goes away", pump(5, lambda: sdl.SDL_NumJoysticks() == 2), sdl.SDL_NumJoysticks())
sys.exit(1 if fails else 0)
EOF
if python3 -c 'import ctypes; ctypes.CDLL("libSDL2-2.0.so.0")' 2> /dev/null; then
    echo "==> SDL2 ($(python3 -c 'import ctypes
class V(ctypes.Structure): _fields_ = [("a", ctypes.c_uint8), ("b", ctypes.c_uint8), ("c", ctypes.c_uint8)]
v = V(); ctypes.CDLL("libSDL2-2.0.so.0").SDL_GetVersion(ctypes.byref(v)); print("%d.%d.%d" % (v.a, v.b, v.c))'))"
    run "$W/sysfs" "$W/input" python3 "$W/sdl.py" fallback "$W/trigger.sock" fixtures || status=1
    run "$W/sysfs" "$W/input" python3 "$W/sdl.py" udev "$W/trigger.sock" fixtures || status=1
    if grep -q "^ff p1 0 1" "$W/server.log" && [ "$(grep -c '^ff p1' "$W/server.log")" -ge 2 ]; then echo "PASS SDL's rumble reached the app (EV_FF play)"
    else echo "FAIL SDL's rumble: $(grep '^ff' "$W/server.log")"; status=1; fi
else
    echo "SKIP SDL2: no libSDL2-2.0.so.0"
fi

# --- GAMEPAD_TREE: the files and frames the app's own code wrote ---------------
if [ -n "${GAMEPAD_TREE:-}" ]; then
    T=$GAMEPAD_TREE
    # shellcheck disable=SC1091
    . "$T/frames/meta.sh"
    python3 "$W/server.py" "$W/control2.sock" "$W/trigger2.sock" "$W/server2.log" "$T/input" "$T/frames" & SERVER2=$!
    trap 'kill $SERVER $SERVER2 2>/dev/null; [ -n "${KEEP:-}" ] || rm -rf "$W"' EXIT
    for _ in $(seq 50); do [ -S "$W/control2.sock" ] && break; sleep 0.1; done
    run2() { "$PROOT" -0 --ratbox-ids --ratbox-dev $ONESTOP --ratbox-sys="$T/sysfs" --ratbox-input="$T/input:$W/control2.sock" -r / "$@"; }
    echo "==> the app's tree ($T): /dev/input"
    out=$(run2 python3 -c 'import os, stat
for n in sorted(os.listdir("/dev/input")):
    s = os.stat("/dev/input/" + n); print(n, stat.S_ISCHR(s.st_mode), os.major(s.st_rdev), os.minor(s.st_rdev), oct(s.st_mode & 0o777))')
    if [ "$out" = "$(printf 'event0 True 13 64 0o666\nevent1 True 13 65 0o666\njs0 True 13 0 0o666\njs1 True 13 1 0o666')" ]; then echo "PASS tree: the placeholders as character devices"
    else echo "FAIL tree: placeholders: $out"; status=1; fi
    if python3 -c "import libevdev" 2> /dev/null; then
        echo "==> the app's tree: libevdev"
        run2 python3 "$W/evdev_check.py" "$W/trigger2.sock" "$NAME0" "$VENDOR0" "$X_PRESS" || status=1
    fi
    if python3 -c 'import ctypes; ctypes.CDLL("libSDL2-2.0.so.0")' 2> /dev/null; then
        echo "==> the app's tree: SDL2"
        run2 python3 "$W/sdl.py" fallback "$W/trigger2.sock" tree || status=1
        run2 python3 "$W/sdl.py" udev "$W/trigger2.sock" tree || status=1
        if [ "$(grep -cE '^ff g1 [0-9]+ 1$' "$W/server2.log")" -ge 2 ]; then echo "PASS tree: SDL's rumble reached the app"   # each SDL run its own effect id
        else echo "FAIL tree: SDL's rumble: $(grep '^ff' "$W/server2.log")"; status=1; fi
    fi
    echo "==> the app's tree: joydev (js0, the app's init events and press)"
    run2 python3 -c 'import os, select, socket, struct, sys
fd = os.open("/dev/input/js0", os.O_RDONLY)
init = os.read(fd, 4096)
evs = [struct.unpack_from("<IhBB", init, i) for i in range(0, len(init), 8)]
ok = len(evs) == 19 and evs[1][1:3] == (1, 0x81) and evs[11 + 5][1:3] == (-32767, 0x82)
print(("PASS" if ok else "FAIL") + " tree: js0 init events (11 buttons, B held; 8 axes, the right trigger at -32767)", "" if ok else evs)
s = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM); s.sendto(b"press", sys.argv[1])
select.select([fd], [], [], 3); d = os.read(fd, 4096)
evs = [struct.unpack_from("<IhBB", d, i)[1:] for i in range(0, len(d), 8)]
ok = (1, 1, 0) in evs and (20028, 2, 0) in evs and (32767, 2, 5) in evs
print(("PASS" if ok else "FAIL") + " tree: js0 press: button 0, axis 0 corrected as joydev does, the right trigger", "" if ok else evs)
s.sendto(b"release", sys.argv[1]); sys.exit(0 if ok else 1)' "$W/trigger2.sock" || status=1
fi

[ "$status" = 0 ] && echo "==> all passed" || echo "==> FAILURES"
exit $status
