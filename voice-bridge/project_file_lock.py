"""
AIForge Shared Cross-Process File Lock Manager (Python).

Provides cross-process, OS-level mutual exclusion between Java and Python writers
using native Windows file byte-range locking (offset 0, length 1) via Win32 LockFileEx.

Lock ordering hierarchy:
1. PostgreSQL file lease (worker heartbeat/owner validation)
2. PostgreSQL row lock (SELECT FOR UPDATE)
3. Local thread lock (in-process reentrancy)
4. OS sidecar lock (.aiforge-locks/<SHA256>.lock byte 0)
5. Fencing tuple revalidation (task_id + fencing_token match)
Release in exact reverse order (5 -> 4 -> 3 -> 2 -> 1).

Guarantees:
- 1:1 interoperability with Java NIO FileChannel.tryLock(0L, 1L, false).
- Byte offset 0, length 1 exclusive locking.
- Sidecar files opened with OPEN_ALWAYS and GENERIC_READ | GENERIC_WRITE, never truncated or deleted.
- Process-local thread synchronization to prevent intra-process race conditions.
- Configurable acquisition timeout (default 3.0 seconds).
- Deterministic alphabetical multi-file acquisition and reverse-order release.
- Shared lock identity (.aiforge-locks/<SHA256>.lock) with Unicode NFC and case folding parity.
"""

from __future__ import annotations

import atexit
import ctypes
import hashlib
import logging
import os
import re
import sys
import threading
import time
import unicodedata
from pathlib import Path
from typing import List, Optional

logger = logging.getLogger(__name__)

DEFAULT_TIMEOUT = 3.0
LOCK_DIR_NAME = ".aiforge-locks"

# In-process per-path thread synchronization map
_PROCESS_LOCK_MAP: dict[str, threading.RLock] = {}
_PROCESS_LOCK_MAP_GUARD = threading.Lock()

# Registry of active locks for process-exit cleanup
_ACTIVE_LOCKS: set["ProjectFileSidecarLock"] = set()
_ACTIVE_LOCKS_GUARD = threading.Lock()

# Win32 Constants and API Setup
IS_WINDOWS = sys.platform in ("win32", "cygwin")

if IS_WINDOWS:
    from ctypes import wintypes

    kernel32 = ctypes.windll.kernel32

    GENERIC_READ = 0x80000000
    GENERIC_WRITE = 0x40000000
    FILE_SHARE_READ = 0x00000001
    FILE_SHARE_WRITE = 0x00000002
    FILE_SHARE_DELETE = 0x00000004
    OPEN_ALWAYS = 4
    FILE_ATTRIBUTE_NORMAL = 0x80
    INVALID_HANDLE_VALUE = wintypes.HANDLE(-1).value

    LOCKFILE_FAIL_IMMEDIATELY = 0x00000001
    LOCKFILE_EXCLUSIVE_LOCK = 0x00000002

    ERROR_SHARING_VIOLATION = 32
    ERROR_LOCK_VIOLATION = 33

    class OVERLAPPED(ctypes.Structure):
        _fields_ = [
            ("Internal", ctypes.c_ulonglong),
            ("InternalHigh", ctypes.c_ulonglong),
            ("Offset", wintypes.DWORD),
            ("OffsetHigh", wintypes.DWORD),
            ("hEvent", wintypes.HANDLE),
        ]

    _CreateFileW = kernel32.CreateFileW
    _CreateFileW.argtypes = [
        wintypes.LPCWSTR,
        wintypes.DWORD,
        wintypes.DWORD,
        wintypes.LPVOID,
        wintypes.DWORD,
        wintypes.DWORD,
        wintypes.HANDLE,
    ]
    _CreateFileW.restype = wintypes.HANDLE

    _LockFileEx = kernel32.LockFileEx
    _LockFileEx.argtypes = [
        wintypes.HANDLE,
        wintypes.DWORD,
        wintypes.DWORD,
        wintypes.DWORD,
        wintypes.DWORD,
        ctypes.POINTER(OVERLAPPED),
    ]
    _LockFileEx.restype = wintypes.BOOL

    _UnlockFileEx = kernel32.UnlockFileEx
    _UnlockFileEx.argtypes = [
        wintypes.HANDLE,
        wintypes.DWORD,
        wintypes.DWORD,
        wintypes.DWORD,
        ctypes.POINTER(OVERLAPPED),
    ]
    _UnlockFileEx.restype = wintypes.BOOL

    _CloseHandle = kernel32.CloseHandle
    _CloseHandle.argtypes = [wintypes.HANDLE]
    _CloseHandle.restype = wintypes.BOOL


def is_case_insensitive_filesystem() -> bool:
    return sys.platform in ("win32", "cygwin", "darwin")


def canonicalize_path(raw_path: str, case_insensitive: Optional[bool] = None) -> str:
    """
    Canonicalizes a project-relative file path with separators normalized to '/',
    trimmed whitespace, traversal prevention, Unicode NFC normalization, and platform case folding.
    """
    if not raw_path or not raw_path.strip():
        raise ValueError("Path must not be blank")

    if case_insensitive is None:
        case_insensitive = is_case_insensitive_filesystem()

    trimmed = raw_path.strip()

    # Reject absolute or rooted paths BEFORE removing or normalizing leading separators
    if trimmed.startswith("/") or trimmed.startswith("\\"):
        raise ValueError(f"Absolute or rooted paths are strictly prohibited: {raw_path}")

    # Reject Windows drive-letter paths (e.g. C:\..., C:/..., c:...)
    if len(trimmed) >= 2 and trimmed[0].isalpha() and trimmed[1] == ":":
        raise ValueError(f"Drive-letter absolute or relative paths are strictly prohibited: {raw_path}")

    normalized = trimmed.replace("\\", "/")

    if ".." in normalized:
        raise ValueError(f"Path traversal ('..') is strictly prohibited: {raw_path}")

    # Strip leading "./" only - never strip "/"
    while normalized.startswith("./"):
        normalized = normalized[2:].strip()

    # Guard against absolute/rooted or drive paths disguised behind leading "./" (e.g. ".//etc/passwd", ".\\C:\...")
    if normalized.startswith("/"):
        raise ValueError(f"Absolute or rooted paths are strictly prohibited: {raw_path}")
    if len(normalized) >= 2 and normalized[0].isalpha() and normalized[1] == ":":
        raise ValueError(f"Drive-letter absolute or relative paths are strictly prohibited: {raw_path}")

    while normalized.endswith("/.") or normalized.endswith("/"):
        if normalized.endswith("/."):
            normalized = normalized[:-2].strip()
        else:
            normalized = normalized[:-1].strip()

    normalized = re.sub(r"/+", "/", normalized)

    while "/./" in normalized:
        normalized = normalized.replace("/./", "/")

    if ":" in normalized or not normalized or normalized == ".":
        raise ValueError(f"Invalid canonical file path: {raw_path}")

    normalized = unicodedata.normalize("NFC", normalized)

    return normalized.lower() if case_insensitive else normalized


def compute_lock_file_hash(canonical_relative_path: str, case_insensitive: Optional[bool] = None) -> str:
    """
    Computes the SHA-256 hash of the canonical relative path for the lock filename.
    """
    canonical = canonicalize_path(canonical_relative_path, case_insensitive)
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def resolve_lock_file_path(project_root: str | Path, raw_relative_path: str) -> Path:
    """
    Resolves the permanent lock sidecar file path inside the project root:
    <projectRoot>/.aiforge-locks/<SHA256>.lock
    Validates that the lock directory does not escape the project root.
    """
    if not project_root:
        raise ValueError("Project root must not be null or empty")

    root_path = Path(project_root).resolve()
    if not root_path.exists():
        raise ValueError(f"Project root does not exist: {project_root}")

    lock_dir = (root_path / LOCK_DIR_NAME).resolve()
    lock_dir.mkdir(parents=True, exist_ok=True)
    real_lock_dir = lock_dir.resolve()

    try:
        real_lock_dir.relative_to(root_path)
    except ValueError:
        raise PermissionError(f"Lock directory escapes project root via reparse point / symlink: {lock_dir}")

    file_hash = compute_lock_file_hash(raw_relative_path)
    lock_file = real_lock_dir / f"{file_hash}.lock"

    if lock_file.is_symlink():
        raise PermissionError(f"Lock file cannot be a symbolic link: {lock_file}")

    return lock_file


def _get_process_lock(lock_key: str) -> threading.RLock:
    with _PROCESS_LOCK_MAP_GUARD:
        if lock_key not in _PROCESS_LOCK_MAP:
            _PROCESS_LOCK_MAP[lock_key] = threading.RLock()
        return _PROCESS_LOCK_MAP[lock_key]


class ProjectFileSidecarLock:
    """
    Cross-process OS sidecar lock handle.
    Locks byte offset 0, length 1 of <projectRoot>/.aiforge-locks/<hash>.lock.
    """

    def __init__(
        self,
        project_root: str | Path,
        raw_relative_path: str,
        timeout: float = DEFAULT_TIMEOUT,
    ):
        self.project_root = Path(project_root)
        self.raw_relative_path = raw_relative_path
        self.timeout = max(0.0, float(timeout))
        self.lock_file_path = resolve_lock_file_path(self.project_root, self.raw_relative_path)

        lock_key = str(self.lock_file_path.resolve())
        if is_case_insensitive_filesystem():
            lock_key = lock_key.lower()
        self.lock_key = lock_key
        self._local_lock = _get_process_lock(self.lock_key)

        self._handle = None
        self._is_locked = False
        self._local_acquired = False
        self._overlapped = None

    def acquire(self) -> "ProjectFileSidecarLock":
        deadline = time.monotonic() + self.timeout

        # 1. Acquire in-process thread lock
        remaining = max(0.001, deadline - time.monotonic())
        acquired_thread_lock = self._local_lock.acquire(timeout=remaining)
        if not acquired_thread_lock:
            raise TimeoutError(f"Timed out waiting for in-process thread lock on {self.lock_file_path}")

        self._local_acquired = True

        try:
            if not IS_WINDOWS:
                import fcntl
                f = open(self.lock_file_path, "a+b")
                self._handle = f
                while time.monotonic() < deadline:
                    try:
                        fcntl.flock(f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
                        self._is_locked = True
                        with _ACTIVE_LOCKS_GUARD:
                            _ACTIVE_LOCKS.add(self)
                        return self
                    except (BlockingIOError, OSError):
                        time.sleep(min(0.025, max(0.001, deadline - time.monotonic())))
                raise TimeoutError(f"Timed out waiting for OS lock on {self.lock_file_path}")

            # 2. Windows native kernel32 LockFileEx
            path_str = str(self.lock_file_path)
            handle = _CreateFileW(
                path_str,
                GENERIC_READ | GENERIC_WRITE,
                FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                None,
                OPEN_ALWAYS,
                FILE_ATTRIBUTE_NORMAL,
                None,
            )

            if handle == INVALID_HANDLE_VALUE or handle is None or handle == 0:
                err = kernel32.GetLastError()
                raise OSError(f"CreateFileW failed for {path_str} with error code {err}")

            self._handle = handle
            ov = OVERLAPPED()
            ov.Offset = 0
            ov.OffsetHigh = 0
            self._overlapped = ov

            while time.monotonic() < deadline:
                success = _LockFileEx(
                    handle,
                    LOCKFILE_EXCLUSIVE_LOCK | LOCKFILE_FAIL_IMMEDIATELY,
                    0,
                    1,
                    0,
                    ctypes.byref(ov),
                )
                if success:
                    self._is_locked = True
                    with _ACTIVE_LOCKS_GUARD:
                        _ACTIVE_LOCKS.add(self)
                    return self

                err = kernel32.GetLastError()
                if err not in (ERROR_LOCK_VIOLATION, ERROR_SHARING_VIOLATION):
                    raise OSError(f"LockFileEx failed with unexpected Win32 error {err}")

                remaining_sec = deadline - time.monotonic()
                if remaining_sec <= 0:
                    break
                time.sleep(min(0.025, max(0.001, remaining_sec)))

            raise TimeoutError(f"Timed out after {self.timeout:.3f}s acquiring OS sidecar lock on {self.lock_file_path}")

        except Exception:
            self._cleanup_handles()
            if self._local_acquired:
                self._local_lock.release()
                self._local_acquired = False
            raise

    def release(self) -> None:
        with _ACTIVE_LOCKS_GUARD:
            _ACTIVE_LOCKS.discard(self)

        self._cleanup_handles()

        if self._local_acquired:
            self._local_acquired = False
            self._local_lock.release()

    def _cleanup_handles(self) -> None:
        if self._is_locked:
            self._is_locked = False
            if IS_WINDOWS and self._handle and self._handle != INVALID_HANDLE_VALUE and self._overlapped:
                try:
                    _UnlockFileEx(self._handle, 0, 1, 0, ctypes.byref(self._overlapped))
                except Exception as e:
                    logger.debug(f"Error unlocking file: {e}")
            elif not IS_WINDOWS and self._handle:
                try:
                    import fcntl
                    fcntl.flock(self._handle.fileno(), fcntl.LOCK_UN)
                except Exception as e:
                    logger.debug(f"Error unlocking non-windows file: {e}")

        if self._handle:
            h = self._handle
            self._handle = None
            if IS_WINDOWS and h != INVALID_HANDLE_VALUE:
                try:
                    _CloseHandle(h)
                except Exception as e:
                    logger.debug(f"Error closing Win32 handle: {e}")
            elif not IS_WINDOWS:
                try:
                    h.close()
                except Exception as e:
                    logger.debug(f"Error closing file handle: {e}")

    def is_valid(self) -> bool:
        return self._is_locked and self._handle is not None and self._handle != INVALID_HANDLE_VALUE

    def __enter__(self) -> "ProjectFileSidecarLock":
        return self.acquire()

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        self.release()


class MultiProjectFileSidecarLock:
    """
    Deterministic multi-file sidecar lock manager.
    Sorts canonical relative paths alphabetically to prevent deadlocks,
    acquires each in order, and rolls back all already-acquired locks in reverse order on failure.
    """

    def __init__(
        self,
        project_root: str | Path,
        raw_relative_paths: List[str],
        timeout: float = DEFAULT_TIMEOUT,
    ):
        self.project_root = Path(project_root)
        self.raw_relative_paths = raw_relative_paths
        self.timeout = max(0.0, float(timeout))
        self.acquired_locks: List[ProjectFileSidecarLock] = []

    def acquire(self) -> "MultiProjectFileSidecarLock":
        if not self.raw_relative_paths:
            return self

        # Deduplicate and sort canonical paths alphabetically
        case_ins = is_case_insensitive_filesystem()
        unique_canonical_paths = sorted(
            list({canonicalize_path(p, case_ins) for p in self.raw_relative_paths})
        )

        deadline = time.monotonic() + self.timeout

        try:
            for canonical_path in unique_canonical_paths:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError("Timed out before acquiring all multi-file locks in batch")

                lock = ProjectFileSidecarLock(self.project_root, canonical_path, timeout=remaining)
                lock.acquire()
                self.acquired_locks.append(lock)

            return self
        except Exception:
            self.release()
            raise

    def release(self) -> None:
        # Reverse order release
        rollback_list = list(reversed(self.acquired_locks))
        self.acquired_locks.clear()

        first_error = None
        for lock in rollback_list:
            try:
                lock.release()
            except Exception as e:
                if first_error is None:
                    first_error = e

        if first_error is not None:
            raise first_error

    def __enter__(self) -> "MultiProjectFileSidecarLock":
        return self.acquire()

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        self.release()


@atexit.register
def _cleanup_all_active_locks():
    """Safety cleanup for any orphaned handles upon unexpected process termination."""
    with _ACTIVE_LOCKS_GUARD:
        active = list(_ACTIVE_LOCKS)
    for lock in active:
        try:
            lock.release()
        except Exception:
            pass


if __name__ == "__main__":
    if len(sys.argv) < 4:
        print("Usage: python project_file_lock.py <hold|try-acquire> <projectRoot> <relativeFilePath> <millis> [readyFile]", file=sys.stderr)
        sys.exit(1)

    cmd = sys.argv[1].lower()
    p_root = Path(sys.argv[2])
    rel_path = sys.argv[3]
    dur_millis = float(sys.argv[4])
    ready_file = sys.argv[5] if len(sys.argv) > 5 else None

    if cmd == "hold":
        sidecar = ProjectFileSidecarLock(p_root, rel_path, timeout=5.0)
        sidecar.acquire()
        if ready_file:
            Path(ready_file).write_text("LOCKED", encoding="utf-8")
        print("LOCKED", flush=True)
        time.sleep(dur_millis / 1000.0)
        sidecar.release()
        if ready_file:
            Path(ready_file + ".released").write_text("RELEASED", encoding="utf-8")
        print("RELEASED", flush=True)
        sys.exit(0)
    elif cmd == "try-acquire":
        sidecar = ProjectFileSidecarLock(p_root, rel_path, timeout=dur_millis / 1000.0)
        try:
            sidecar.acquire()
            sidecar.release()
            print("ACQUIRED", flush=True)
            sys.exit(0)
        except TimeoutError:
            print("TIMEOUT", flush=True)
            sys.exit(2)
    else:
        print(f"Unknown command: {cmd}", file=sys.stderr)
        sys.exit(1)
