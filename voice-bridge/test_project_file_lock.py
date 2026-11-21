"""
Unit and Integration tests for AIForge Shared Cross-Process File Lock (Python).

Tests Cases A through I:
- Case A: Python holds sidecar lock; Java/other process fails to acquire until Python releases.
- Case B: Other process holds sidecar lock; Python process fails to acquire until released.
- Case C: After release, subsequent process acquires successfully without orphaned lock state.
- Case D: Local threads serialize cleanly without collision.
- Case E: Two independent Python processes serialize.
- Case F: Lock acquisition timeout works when lock is held.
- Case G: Process termination/crash automatically releases the OS lock (Windows kernel cleanup).
- Case H: Lock sidecar .lock file remains present on disk after release/exception/termination (never deleted).
- Case I: Path normalization and SHA-256 hash parity matching Java implementation.
"""

import os
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

# Add voice-bridge directory to sys.path
sys.path.insert(0, str(Path(__file__).resolve().parent))

from project_file_lock import (
    DEFAULT_TIMEOUT,
    LOCK_DIR_NAME,
    MultiProjectFileSidecarLock,
    ProjectFileSidecarLock,
    canonicalize_path,
    compute_lock_file_hash,
    resolve_lock_file_path,
)


class TestProjectFileSidecarLock(unittest.TestCase):

    def setUp(self):
        self.temp_dir = tempfile.TemporaryDirectory()
        self.project_root = Path(self.temp_dir.name).resolve()

    def tearDown(self):
        self.temp_dir.cleanup()

    # Case I: Path normalization and SHA-256 hash parity matching Java
    def test_case_i_path_normalization_and_hash_parity(self):
        canonical_target = "src/main/app.java"
        expected_hash = "61e5e759b7b84122d8ea608fbe1c5eed8a3d4793db8ba5666356374d79bcbba3"

        test_cases = [
            "src/main/App.java",
            "SRC/MAIN/APP.JAVA",
            r".\src\main\App.java",
            "src//main///App.java",
            "./src/./main/App.java",
            "src/main/App.java/",
        ]

        for path in test_cases:
            canonical = canonicalize_path(path, case_insensitive=True)
            self.assertEqual(canonical, canonical_target, f"Failed canonicalization for {path}")
            h = compute_lock_file_hash(path, case_insensitive=True)
            self.assertEqual(h, expected_hash, f"Failed hash parity for {path}")

        # Unicode NFC test
        cafe_nfc = "src/main/caf\u00e9.txt"
        cafe_nfd = "src/main/cafe\u0301.txt"
        expected_cafe_hash = "9bbd7e01d417c3e85e4e54cafea2cc445bbff546d4c08a4c332b871248dab598"

        self.assertEqual(canonicalize_path(cafe_nfc, case_insensitive=True), "src/main/caf\u00e9.txt")
        self.assertEqual(canonicalize_path(cafe_nfd, case_insensitive=True), "src/main/caf\u00e9.txt")
        self.assertEqual(compute_lock_file_hash(cafe_nfc, case_insensitive=True), expected_cafe_hash)
        self.assertEqual(compute_lock_file_hash(cafe_nfd, case_insensitive=True), expected_cafe_hash)

        # Path traversal rejection
        with self.assertRaises(ValueError):
            canonicalize_path("../outside.txt")
        with self.assertRaises(ValueError):
            canonicalize_path("src/../../outside.txt")
        with self.assertRaises(ValueError):
            canonicalize_path("")
        with self.assertRaises(ValueError):
            canonicalize_path("   ")

        # Absolute, rooted, UNC, drive-letter, and device namespace path rejections
        prohibited_paths = [
            # POSIX absolute
            "/etc/passwd",
            "/var/log/syslog",
            # Windows root-relative
            r"\Windows\win.ini",
            r"\boot.ini",
            # UNC
            r"\\server\share\file.txt",
            r"\\127.0.0.1\c$\secret.txt",
            # Forward-slash UNC/rooted
            "//server/share/file.txt",
            "//localhost/share/file.txt",
            # Windows drive absolute
            r"C:\Windows\win.ini",
            "C:/Windows/win.ini",
            r"D:\projects\file.txt",
            "d:/projects/file.txt",
            # Windows device namespaces
            r"\\?\C:\Windows\win.ini",
            r"\\?\UNC\server\share\file.txt",
            r"\\.\COM1",
            r"\\.\pipe\test",
            "//?/C:/Windows/win.ini",
            "//./COM1",
            # Disguised absolute / rooted paths behind ./
            ".//etc/passwd",
            r".\\Windows\win.ini",
            r".\C:\Windows\win.ini",
            "./C:/Windows/win.ini",
            # Empty / root directory dot
            ".",
            "./",
            r".\\",
        ]

        for path in prohibited_paths:
            with self.assertRaises(ValueError, msg=f"Expected rejection for path (case-insensitive): {path}"):
                canonicalize_path(path, case_insensitive=True)
            with self.assertRaises(ValueError, msg=f"Expected rejection for path (case-sensitive): {path}"):
                canonicalize_path(path, case_insensitive=False)
            with self.assertRaises(ValueError, msg=f"Expected compute_lock_file_hash rejection for path: {path}"):
                compute_lock_file_hash(path)

    # Case D: Local threads serialize cleanly
    def test_case_d_threads_serialize(self):
        file_path = "src/main/Service.java"
        execution_order = []

        def worker(worker_id: int):
            lock = ProjectFileSidecarLock(self.project_root, file_path, timeout=5.0)
            with lock:
                execution_order.append(f"{worker_id}_start")
                time.sleep(0.05)
                execution_order.append(f"{worker_id}_end")

        t1 = threading.Thread(target=worker, args=(1,))
        t2 = threading.Thread(target=worker, args=(2,))

        t1.start()
        t2.start()
        t1.join()
        t2.join()

        self.assertEqual(len(execution_order), 4)
        # Verify non-interleaving
        self.assertTrue(
            execution_order == ["1_start", "1_end", "2_start", "2_end"]
            or execution_order == ["2_start", "2_end", "1_start", "1_end"],
            f"Threads did not serialize properly: {execution_order}",
        )

    # Case E: Two independent processes serialize
    def test_case_e_processes_serialize(self):
        file_path = "shared/resource.txt"
        log_file = self.project_root / "order.log"

        worker_script = f"""
import sys, time
from pathlib import Path
sys.path.insert(0, {repr(str(Path(__file__).resolve().parent))})
from project_file_lock import ProjectFileSidecarLock

worker_id = sys.argv[1]
root = Path({repr(str(self.project_root))})
log_path = Path({repr(str(log_file))})

lock = ProjectFileSidecarLock(root, {repr(file_path)}, timeout=5.0)
with lock:
    with open(log_path, "a") as f:
        f.write(f"{{worker_id}}_start\\n")
    time.sleep(0.1)
    with open(log_path, "a") as f:
        f.write(f"{{worker_id}}_end\\n")
"""

        p1 = subprocess.Popen([sys.executable, "-c", worker_script, "P1"])
        time.sleep(0.02)
        p2 = subprocess.Popen([sys.executable, "-c", worker_script, "P2"])

        p1.wait()
        p2.wait()

        self.assertEqual(p1.returncode, 0)
        self.assertEqual(p2.returncode, 0)

        lines = log_file.read_text(encoding="utf-8").strip().splitlines()
        self.assertEqual(len(lines), 4)
        self.assertTrue(
            lines == ["P1_start", "P1_end", "P2_start", "P2_end"]
            or lines == ["P2_start", "P2_end", "P1_start", "P1_end"],
            f"Processes did not serialize: {lines}",
        )

    # Case F: Lock acquisition timeout works when lock is held
    def test_case_f_acquisition_timeout(self):
        file_path = "src/main/Data.java"
        lock1 = ProjectFileSidecarLock(self.project_root, file_path, timeout=1.0)
        lock1.acquire()

        try:
            # Another thread trying to acquire with short timeout
            timed_out = [False]

            def try_acquire():
                lock2 = ProjectFileSidecarLock(self.project_root, file_path, timeout=0.15)
                try:
                    lock2.acquire()
                    lock2.release()
                except TimeoutError:
                    timed_out[0] = True

            t = threading.Thread(target=try_acquire)
            start_t = time.monotonic()
            t.start()
            t.join()
            elapsed = time.monotonic() - start_t

            self.assertTrue(timed_out[0], "Expected TimeoutError when lock was held")
            self.assertGreaterEqual(elapsed, 0.10, "Timeout elapsed too quickly")
            self.assertLess(elapsed, 1.0, "Timeout took too long")
        finally:
            lock1.release()

    # Case G: Process crash / kill automatically releases OS lock (Windows kernel cleanup)
    def test_case_g_process_termination_releases_os_lock(self):
        file_path = "src/main/Crashed.java"
        sync_file = self.project_root / "locked.flag"

        holder_script = f"""
import sys, time
from pathlib import Path
sys.path.insert(0, {repr(str(Path(__file__).resolve().parent))})
from project_file_lock import ProjectFileSidecarLock

root = Path({repr(str(self.project_root))})
sync = Path({repr(str(sync_file))})
lock = ProjectFileSidecarLock(root, {repr(file_path)}, timeout=5.0)
lock.acquire()
sync.write_text("LOCKED")
# Sleep indefinitely until killed
while True:
    time.sleep(0.5)
"""

        p = subprocess.Popen([sys.executable, "-c", holder_script])
        try:
            # Wait until process acquired lock
            for _ in range(50):
                if sync_file.exists():
                    break
                time.sleep(0.05)
            self.assertTrue(sync_file.exists(), "Child process failed to signal lock acquisition")

            # Main process attempts to acquire with 0.1s timeout -> should fail
            lock_main = ProjectFileSidecarLock(self.project_root, file_path, timeout=0.1)
            with self.assertRaises(TimeoutError):
                lock_main.acquire()

            # Now kill child process abruptly (simulating crash)
            p.terminate()
            p.wait(timeout=3.0)

            # Windows kernel must have released the file lock automatically
            lock_main_after = ProjectFileSidecarLock(self.project_root, file_path, timeout=1.0)
            lock_main_after.acquire()
            self.assertTrue(lock_main_after.is_valid())
            lock_main_after.release()

        finally:
            if p.poll() is None:
                p.kill()
                p.wait()

    # Case H: Lock sidecar .lock file remains present on disk after release and termination
    def test_case_h_sidecar_file_persists(self):
        file_path = "src/main/Persistent.java"
        lock_file_path = resolve_lock_file_path(self.project_root, file_path)

        # Before acquisition, lock file does not exist (or directory created)
        lock = ProjectFileSidecarLock(self.project_root, file_path, timeout=2.0)
        with lock:
            self.assertTrue(lock_file_path.exists())

        # After release, lock file MUST still exist (permanent infrastructure artifact)
        self.assertTrue(lock_file_path.exists(), "Sidecar lock file was deleted on release")

        # Second acquisition succeeds
        with ProjectFileSidecarLock(self.project_root, file_path, timeout=2.0):
            self.assertTrue(lock_file_path.exists())

        self.assertTrue(lock_file_path.exists(), "Sidecar lock file was deleted on second release")

    # Multi-file lock: alphabetical sorting, atomic acquire, and reverse release
    def test_multi_file_lock_ordering_and_rollback(self):
        paths = ["zebra.txt", "alpha.txt", "middle.txt"]

        with MultiProjectFileSidecarLock(self.project_root, paths, timeout=3.0) as multi:
            self.assertEqual(len(multi.acquired_locks), 3)
            acquired_canonical = [
                canonicalize_path(l.raw_relative_path, case_insensitive=True)
                for l in multi.acquired_locks
            ]
            self.assertEqual(acquired_canonical, ["alpha.txt", "middle.txt", "zebra.txt"])

        # Rollback test: lock one file from another thread/process, then multi-lock should fail and release all
        conflict_lock = ProjectFileSidecarLock(self.project_root, "middle.txt", timeout=2.0)
        conflict_lock.acquire()

        try:
            multi_fail = MultiProjectFileSidecarLock(self.project_root, paths, timeout=0.15)
            with self.assertRaises(TimeoutError):
                multi_fail.acquire()

            # Verify that alpha.txt was rolled back and is not held
            alpha_test = ProjectFileSidecarLock(self.project_root, "alpha.txt", timeout=0.1)
            alpha_test.acquire()
            alpha_test.release()
        finally:
            conflict_lock.release()


if __name__ == "__main__":
    unittest.main()
