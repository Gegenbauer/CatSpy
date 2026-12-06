"""Generate large simulated logs in adb logcat -v threadtime format for CatSpy stress tests.

The format follows the Sample in standard_logcat_file_log_metadata.json:
  MM-DD HH:MM:SS.mmm  PID  TID L Tag: message
"""
import random
import sys
from datetime import datetime, timedelta

LEVELS = ["V", "D", "I", "I", "I", "W", "E", "F"]  # weighted so that I is the most common
TAGS = [
    "ActivityTaskManager", "PackageManagerService", "WindowManager", "InputDispatcher",
    "SystemServer", "ConnectivityService", "AudioFlinger", "SurfaceFlinger", "Binder",
    "art", "Dalvik/Heap", "NotificationService", "PowerManagerService", "WifiService",
    "OkHttp", "Retrofit", "MyApplication", "MainActivity", "NetworkMonitor", "BatteryService",
]
MESSAGES = [
    "START u0 {{act=android.intent.action.MAIN cmp=com.example/.MainActivity}} from uid {uid}",
    "Compat change id reported: {n}; UID {uid}; state: DISABLED",
    "Failed to connect to /{ip} (port {port}): connect failed: ECONNREFUSED",
    "GC freed {n} objects, {kb}KB free, heap size {heap}MB",
    " scheduling policy: {n}, nice value: {n}",
    "onResume() called, lifecycle state=RESUMED session={n}",
    "Received broadcast android.intent.action.{action} from {pkg}",
    "Wakefulness=Asleep mWakefulnessChanging=false mHoldingDisplaySuspendBlocker=false",
    "requestLayout() on ViewRootImpl, view={pkg}/MainActivity",
    "slow operation took {n}ms, threshold=100ms, thread=main",
    "Successfully loaded {n} items from cache, duration={n}ms",
    "Animation frame skipped: jank detected, frameTime={n}ms",
    "BINDER transaction failed: code={n}, parcel size={kb}KB",
    "Sensor event: type=1 accuracy=3 timestamp={n}",
    "Database query finished: SELECT * FROM logs WHERE level='I' rows={n}",
]
ACTIONS = ["BOOT_COMPLETED", "PACKAGE_ADDED", "CONNECTIVITY_CHANGE", "SCREEN_ON", "TIME_TICK"]
PKGS = ["com.example.app", "com.google.android.gms", "android", "com.android.systemui"]


def main():
    count = int(sys.argv[1]) if len(sys.argv) > 1 else 3_000_000
    out_path = sys.argv[2] if len(sys.argv) > 2 else r"E:\code\CatSpy\testdata\large_logcat_3m.log"
    seed = int(sys.argv[3]) if len(sys.argv) > 3 else 42
    rnd = random.Random(seed)

    start = datetime(2026, 12, 6, 9, 0, 0)
    # About 1 ms per line, with monotonically increasing timestamps
    with open(out_path, "w", encoding="utf-8", newline="\n") as f:
        for i in range(count):
            ts = start + timedelta(milliseconds=i)
            pid = 1000 + (i % 1500)
            tid = pid + (i % 400)
            level = rnd.choice(LEVELS)
            tag = rnd.choice(TAGS)
            tmpl = rnd.choice(MESSAGES)
            msg = tmpl.format(
                uid=10000 + rnd.randint(0, 500),
                n=rnd.randint(1, 999999),
                ip=f"10.{rnd.randint(0, 255)}.{rnd.randint(0, 255)}.{rnd.randint(1, 254)}",
                port=rnd.choice([80, 443, 8080, 3000]),
                kb=rnd.randint(1, 4096),
                heap=rnd.randint(64, 512),
                action=rnd.choice(ACTIONS),
                pkg=rnd.choice(PKGS),
            )
            f.write(f"{ts.strftime('%m-%d %H:%M:%S')}.{ts.microsecond // 1000:03d}  "
                    f"{pid:5d}  {tid:5d} {level} {tag}: {msg}\n")

            if (i + 1) % 500_000 == 0:
                print(f"  generated {i + 1:,} lines", flush=True)

    import os
    mb = os.path.getsize(out_path) / 1024 / 1024
    print(f"DONE: {count:,} lines, {mb:.1f} MB -> {out_path}")


if __name__ == "__main__":
    main()
