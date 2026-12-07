"""Step 49E real-backend E2E integration harness.

Invoked by AutonomousEngineeringE2EPostgresIntegrationTest against an isolated
Spring Boot server + disposable Testcontainers PostgreSQL database.
Uses the real BackendTaskStateStore and AutonomousEngineeringOrchestrator
with NO mocked HTTP handlers.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import threading
from pathlib import Path
from types import SimpleNamespace

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
if BASE_DIR not in sys.path:
    sys.path.insert(0, BASE_DIR)

from autonomous_engineering_delegation import (
    AutonomousEngineeringOrchestrator,
    StaleWorkerLeaseError,
)
from backend_task_state import BackendTaskStateStore


def _run_scenario(args: argparse.Namespace) -> dict:
    token = os.environ.get("AIFORGE_JWT", "").strip()
    if not token:
        raise RuntimeError("AIFORGE_JWT environment variable is required")

    store = BackendTaskStateStore(base_url=args.base_url, token=token, timeout=15.0)
    orch = AutonomousEngineeringOrchestrator(task_store=store, workspace_root=Path(args.workspace))
    workspace = Path(args.workspace)
    scenario = args.scenario

    if scenario == "success_e2e":
        def _propose(_ctx, _diag, rnd):
            return [
                {
                    "relativeFilePath": "src/calc.py",
                    "newContent": "def add(a, b):\n    return a + b\n",
                    "reason": "Fix subtraction bug to addition",
                },
                {
                    "relativeFilePath": "src/helper.py",
                    "newContent": "def label():\n    return 'fixed'\n",
                    "reason": "Update helper companion file atomically",
                },
            ]

        res = orch.run_guarded_engineering_workflow(
            project_id=args.project_id,
            objective="Fix add(a, b) in src/calc.py and update src/helper.py",
            test_command="python -m unittest discover -s tests",
            target_files=["src/calc.py", "src/helper.py"],
            max_fix_iterations=1,
            task_id=args.task_id,
            worker_id=args.worker_id,
            proposal_fn=_propose,
            intellij_context_fn=lambda: {"ok": False, "status": "intellij_unavailable"},
        )
        return res

    if scenario == "stale_hash_reject":
        res = orch.run_guarded_engineering_workflow(
            project_id=args.project_id,
            objective="Attempt edit with stale SHA-256",
            test_command="python -m unittest discover -s tests",
            target_files=["src/calc.py"],
            max_fix_iterations=0,
            task_id=args.task_id,
            worker_id=args.worker_id,
            proposal_fn=lambda _c, _d, _r: [
                {
                    "relativeFilePath": "src/calc.py",
                    "newContent": "def add(a, b):\n    return a + b\n",
                    "expectedCurrentHash": "0" * 64,
                    "reason": "Stale hash test",
                }
            ],
            intellij_context_fn=lambda: {"ok": False, "status": "intellij_unavailable"},
        )
        return res

    if scenario == "stale_worker_lease":
        try:
            res = orch.run_guarded_engineering_workflow(
                project_id=args.project_id,
                objective="Attempt edit with non-owner worker",
                test_command="python -m unittest discover -s tests",
                target_files=["src/calc.py"],
                max_fix_iterations=0,
                task_id=args.task_id,
                worker_id=args.worker_id,
                proposal_fn=lambda _c, _d, _r: [],
                intellij_context_fn=lambda: {"ok": False, "status": "intellij_unavailable"},
            )
            return res
        except StaleWorkerLeaseError as exc:
            return {"ok": False, "status": "stale_worker_lease_rejected", "message": str(exc)}

    if scenario == "pending_approval_blocks":
        res = orch.run_guarded_engineering_workflow(
            project_id=args.project_id,
            objective="Guarded edit while approval is pending",
            test_command="python -m unittest discover -s tests",
            target_files=["src/calc.py"],
            max_fix_iterations=0,
            task_id=args.task_id,
            worker_id=args.worker_id,
            requires_approval=True,
            approval_granted=False,
            proposal_fn=lambda _c, _d, _r: [
                {
                    "relativeFilePath": "src/calc.py",
                    "newContent": "def add(a, b):\n    return a + b\n",
                }
            ],
            intellij_context_fn=lambda: {"ok": False, "status": "intellij_unavailable"},
        )
        return res

    if scenario == "build_failure_rollback":
        res = orch.run_guarded_engineering_workflow(
            project_id=args.project_id,
            objective="Apply bad edit that fails unit tests and must roll back",
            test_command="python -m unittest discover -s tests",
            target_files=["src/calc.py", "src/helper.py"],
            max_fix_iterations=0,
            task_id=args.task_id,
            worker_id=args.worker_id,
            proposal_fn=lambda _c, _d, _r: [
                {
                    "relativeFilePath": "src/calc.py",
                    "newContent": "def add(a, b):\n    return a * b\n",
                },
                {
                    "relativeFilePath": "src/helper.py",
                    "newContent": "def label():\n    return 'broken'\n",
                },
            ],
            intellij_context_fn=lambda: {"ok": False, "status": "intellij_unavailable"},
        )
        return res

    if scenario == "newer_user_edit_rollback_conflict":
        def _validate_with_user_edit(_cmd, **_kw):
            (workspace / "src" / "calc.py").write_text("def add(a, b):\n    return a + b + 100  # user edit\n", encoding="utf-8")
            return SimpleNamespace(returncode=1, stdout="Ran 1 test in 0.01s\nFAILED (failures=1)", stderr="AssertionError")

        res = orch.run_guarded_engineering_workflow(
            project_id=args.project_id,
            objective="Edit collides with newer user edit during validation",
            test_command="python -m unittest discover -s tests",
            target_files=["src/calc.py"],
            max_fix_iterations=0,
            task_id=args.task_id,
            worker_id=args.worker_id,
            proposal_fn=lambda _c, _d, _r: [
                {
                    "relativeFilePath": "src/calc.py",
                    "newContent": "def add(a, b):\n    return a * b\n",
                }
            ],
            intellij_context_fn=lambda: {"ok": False, "status": "intellij_unavailable"},
            validation_runner=_validate_with_user_edit,
        )
        return res

    if scenario == "environment_failure_stops_retries":
        proposal_calls = {"n": 0}

        def _prop(_c, _d, rnd):
            proposal_calls["n"] += 1
            return [{"relativeFilePath": "src/calc.py", "newContent": f"def add(a, b):\n    return a + b + {rnd}\n"}]

        res = orch.run_guarded_engineering_workflow(
            project_id=args.project_id,
            objective="Environment failure stops code retries",
            test_command="python -m unittest discover -s tests",
            target_files=["src/calc.py"],
            max_fix_iterations=3,
            task_id=args.task_id,
            worker_id=args.worker_id,
            proposal_fn=_prop,
            intellij_context_fn=lambda: {"ok": False, "status": "intellij_unavailable"},
            validation_runner=lambda _c, **_k: SimpleNamespace(returncode=1, stdout="", stderr="Address already in use: 8081"),
        )
        res["proposal_calls"] = proposal_calls["n"]
        return res

    if scenario == "auth_failure_waiting_user":
        res = orch.run_guarded_engineering_workflow(
            project_id=args.project_id,
            objective="Auth failure pauses for user",
            test_command="python -m unittest discover -s tests",
            target_files=["src/calc.py"],
            max_fix_iterations=2,
            task_id=args.task_id,
            worker_id=args.worker_id,
            proposal_fn=lambda _c, _d, _r: [{"relativeFilePath": "src/calc.py", "newContent": "def add(a, b):\n    return a + b\n"}],
            intellij_context_fn=lambda: {"ok": False, "status": "intellij_unavailable"},
            validation_runner=lambda _c, **_k: SimpleNamespace(returncode=1, stdout="", stderr="401 Unauthorized: token expired"),
        )
        return res

    if scenario == "correction_limit_enforced":
        proposal_calls = {"n": 0}

        def _prop(_c, _d, rnd):
            proposal_calls["n"] += 1
            return [{"relativeFilePath": "src/calc.py", "newContent": f"def add(a, b):\n    return a - b - {rnd + 1}\n"}]

        res = orch.run_guarded_engineering_workflow(
            project_id=args.project_id,
            objective="Enforce max_fix_iterations=1",
            test_command="python -m unittest discover -s tests",
            target_files=["src/calc.py"],
            max_fix_iterations=1,
            task_id=args.task_id,
            worker_id=args.worker_id,
            proposal_fn=_prop,
            intellij_context_fn=lambda: {"ok": False, "status": "intellij_unavailable"},
        )
        res["proposal_calls"] = proposal_calls["n"]
        return res

    if scenario == "worker_interruption_and_unresolved_action":
        cancel_event = threading.Event()

        def _prop_then_cancel(_c, _d, rnd):
            if rnd == 0:
                cancel_event.set()
            return [{"relativeFilePath": "src/calc.py", "newContent": "def add(a, b):\n    return a + b\n"}]

        res = orch.run_guarded_engineering_workflow(
            project_id=args.project_id,
            objective="Interrupt worker cleanly and preserve checkpoint",
            test_command="python -m unittest discover -s tests",
            target_files=["src/calc.py"],
            max_fix_iterations=1,
            task_id=args.task_id,
            worker_id=args.worker_id,
            proposal_fn=_prop_then_cancel,
            intellij_context_fn=lambda: {"ok": False, "status": "intellij_unavailable"},
            cancel_event=cancel_event,
        )
        return res

    raise ValueError(f"Unknown scenario: {scenario}")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--scenario", required=True)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--project-id", type=int, required=True)
    parser.add_argument("--task-id", required=True)
    parser.add_argument("--worker-id", required=True)
    parser.add_argument("--workspace", required=True)
    args = parser.parse_args()

    result = _run_scenario(args)
    print(json.dumps(result, default=str))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
