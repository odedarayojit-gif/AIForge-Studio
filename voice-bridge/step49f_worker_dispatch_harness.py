"""Step 49F real Worker-slot -> Backend -> Testcontainers PostgreSQL E2E harness.

Runs the real autonomous_task_worker.worker_slot() and execute_claimed_task()
against an isolated Spring Boot server + disposable PostgreSQL database.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
from pathlib import Path
from unittest import mock

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
VENV_PKGS = os.path.join(BASE_DIR, ".venv", "Lib", "site-packages")
for _p in (BASE_DIR, VENV_PKGS):
    if os.path.isdir(_p) and _p not in sys.path:
        sys.path.insert(0, _p)


async def _run(args: argparse.Namespace) -> dict:
    os.environ["AIFORGE_BACKEND_URL"] = args.base_url
    os.environ["GEMINI_API_KEY"] = os.environ.get("GEMINI_API_KEY") or "step49f-test-key"

    import autonomous_task_worker as worker
    from backend_task_state import BackendTaskStateStore

    token = os.environ.get("AIFORGE_JWT", "").strip()
    if not token:
        raise RuntimeError("AIFORGE_JWT is required")

    store = BackendTaskStateStore(base_url=args.base_url, token=token, timeout=15.0)
    worker.voice.TASK_STATE = store
    worker.shutdown_event.clear()

    scenario = args.scenario
    observed: dict = {"scenario": scenario, "claimed_task_id": None, "worker_id": None, "result": None}

    if scenario == "success_worker_dispatch":
        worker.ENGINEERING_PROPOSAL_FN = lambda _c, _d, _r: [
            {"relativeFilePath": "src/calc.py", "newContent": "def add(a, b):\n    return a + b\n"},
            {"relativeFilePath": "src/helper.py", "newContent": "def label():\n    return 'worker-fixed'\n"},
        ]
    elif scenario == "stale_hash_worker_dispatch":
        worker.ENGINEERING_PROPOSAL_FN = lambda _c, _d, _r: [
            {"relativeFilePath": "src/calc.py", "newContent": "def add(a, b):\n    return a + b\n", "expectedCurrentHash": "0" * 64}
        ]
    elif scenario == "validation_failure_rollback_worker_dispatch":
        worker.ENGINEERING_PROPOSAL_FN = lambda _c, _d, _r: [
            {"relativeFilePath": "src/calc.py", "newContent": "def add(a, b):\n    return a * b\n"},
            {"relativeFilePath": "src/helper.py", "newContent": "def label():\n    return 'broken'\n"},
        ]
    elif scenario == "pending_approval_worker_dispatch":
        worker.ENGINEERING_PROPOSAL_FN = lambda _c, _d, _r: [
            {"relativeFilePath": "src/calc.py", "newContent": "def add(a, b):\n    return a + b\n"}
        ]
    elif scenario == "cancelled_before_dispatch":
        worker.ENGINEERING_PROPOSAL_FN = lambda _c, _d, _r: [
            {"relativeFilePath": "src/calc.py", "newContent": "def add(a, b):\n    return a + b\n"}
        ]
    else:
        raise ValueError(f"Unknown scenario: {scenario}")

    orig_execute = worker.execute_claimed_task

    async def _wrapped_execute(client, worker_id: str, task: dict) -> None:
        observed["claimed_task_id"] = task.get("task_id")
        observed["worker_id"] = worker_id
        if scenario == "cancelled_before_dispatch":
            worker.shutdown_event.set()
        try:
            await orig_execute(client, worker_id, task)
            observed["final_task_status"] = task.get("status")
        except Exception as exc:
            observed["error"] = repr(exc)
        finally:
            worker.shutdown_event.set()

    fake_genai = mock.MagicMock()
    fake_genai.Client.return_value = object()

    with mock.patch.object(worker.voice, "genai", fake_genai), \
         mock.patch.object(worker, "execute_claimed_task", side_effect=_wrapped_execute):
        await asyncio.wait_for(worker.worker_slot(1), timeout=35.0)

    return observed


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--scenario", required=True)
    parser.add_argument("--base-url", required=True)
    args = parser.parse_args()
    out = asyncio.run(_run(args))
    print(json.dumps(out, default=str))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
