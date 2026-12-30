"""A synthetic job for tests/device/concurrency_test.py: python3 job.py MB SECONDS.

Allocates MB of random doubles (zram can't compress them), keeps touching them for SECONDS, and
appends "start <time>" / "end <time>" to /work/t so the test can see which jobs overlapped.
"""
import sys
import time

import numpy as np

mb, hold = int(sys.argv[1]), float(sys.argv[2])
with open("/work/t", "a") as f:
    f.write("start %.3f\n" % time.time())
a = np.random.default_rng().random(mb * 131072)
end = time.time() + hold
while time.time() < end:
    time.sleep(1)
    a[::4096] += 1
with open("/work/t", "a") as f:
    f.write("end %.3f\n" % time.time())
print("DONE %d MB" % mb)
