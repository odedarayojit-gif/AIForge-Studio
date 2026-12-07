"""Concurrency regression tests for BackendTaskStateStore and multi-worker isolation.

Requirements verified:
1. Worker A claims Task A, Worker B claims Task B concurrently.
2. Interleaved step updates, action records, and completions.
3. Every operation is stored against the correct task ID without cross-pollution.
4. Neither worker can update or finish the other's task (strict worker lease fencing).
5. Task-local ContextVars propagate to child asyncio tasks and thread pool workers.
6. Standard non-worker voice session behavior is preserved without interference.
"""

from __future__ import annotations

import contextvars
import email.message
import io
import json
import os
import sys
import threading
import unittest
import urllib.request
import urllib.response
from urllib.error import HTTPError
from urllib.parse import urlparse
from typing import Any

# Ensure voice-bridge directory is on sys.path for direct script execution
BASE_DIR = os.path.dirname(os.path.abspath(__file__))
if BASE_DIR not in sys.path:
    sys.path.insert(0, BASE_DIR)

import backend_task_state
from backend_task_state import (
    BackendTaskStateStore,
    get_current_task_id,
    get_current_worker_id,
    reset_worker_task_context,
    set_worker_task_context,
)


class MockResponse(io.BytesIO):
    def __init__(self, data: bytes, url: str, code: int = 200, msg: str = "OK"):
        super().__init__(data)
        self.code = code
        self.status = code
        self.msg = msg
        self.reason = msg
        self.url = url
        self.headers = email.message.EmailMessage()
        self.headers["Content-Type"] = "application/json"

    def info(self) -> email.message.EmailMessage:
        return self.headers

    def getcode(self) -> int:
        return self.code

    def geturl(self) -> str:
        return self.url


class InMemoryBackendTransport(urllib.request.HTTPHandler):
    """In-memory HTTP transport simulating Spring Boot AgentTaskController & AgentTaskService.

    Operates without opening TCP sockets so it runs cleanly inside standard sandbox mode.
    """

    tasks: dict[str, dict[str, Any]] = {}
    actions: dict[str, list[dict[str, Any]]] = {}
    lock = threading.Lock()

    @classmethod
    def reset_state(cls) -> None:
        with cls.lock:
            cls.tasks.clear()
            cls.actions.clear()

    def http_open(self, req: urllib.request.Request) -> MockResponse:
        method = req.get_method()
        url = req.get_full_url()
        parsed = urlparse(url)
        path = parsed.path
        body = {}
        if req.data:
            body = json.loads(req.data.decode("utf-8"))

        with self.lock:
            if method == "GET":
                if path == "/api/v1/agent-tasks/state":
                    active_tasks = [
                        t for t in self.tasks.values()
                        if t.get("status") in {"queued", "running", "waiting_user"}
                    ]
                    active_task = active_tasks[0] if active_tasks else None
                    data = {
                        "ok": True,
                        "active_task": active_task,
                        "active_tasks": active_tasks,
                        "recent_history": list(self.tasks.values()),
                    }
                    return self._make_response(req, 200, data)

                if path.startswith("/api/v1/agent-tasks/"):
                    task_id = path.split("/")[-1]
                    task = self.tasks.get(task_id)
                    if task:
                        return self._make_response(req, 200, {"ok": True, "task": task})
                    resp = MockResponse(
                        json.dumps({"ok": False, "status": "task_not_found"}).encode("utf-8"),
                        url,
                        code=404,
                        msg="Not Found",
                    )
                    raise HTTPError(url, 404, "Not Found", resp.headers, resp)

            elif method == "POST":
                # 1. Start task (voice session)
                if path == "/api/v1/agent-tasks":
                    goal = body.get("goal", "Default goal")
                    task_id = f"task-{len(self.tasks) + 1:03d}"
                    task = {
                        "task_id": task_id,
                        "goal": goal,
                        "status": "queued",
                        "workerId": None,
                        "currentStep": 0,
                        "currentStepDescription": "",
                    }
                    self.tasks[task_id] = task
                    self.actions[task_id] = []
                    return self._make_response(req, 200, {"ok": True, "status": "queued", "task": task})

                # 2. Worker claim
                if path == "/api/v1/agent-tasks/worker/claim":
                    worker_id = body.get("workerId")
                    claimable = [
                        t for t in self.tasks.values()
                        if t.get("status") in {"queued", "running"}
                        and (t.get("workerId") is None or t.get("workerId") == worker_id)
                    ]
                    if not claimable:
                        return self._make_response(req, 200, {"ok": True, "status": "no_task"})

                    task = claimable[0]
                    task["workerId"] = worker_id
                    task["status"] = "running"
                    return self._make_response(req, 200, {
                        "ok": True,
                        "status": "claimed",
                        "task": task,
                        "lease_expires_at": "2099-01-01T00:00:00Z",
                    })

                # 3. Worker release
                if path.endswith("/worker/release"):
                    parts = path.split("/")
                    task_id = parts[-3]
                    worker_id = body.get("workerId")
                    task = self.tasks.get(task_id)
                    if not task:
                        return self._make_response(req, 200, {"ok": False, "status": "task_not_found"})
                    if task.get("workerId") != worker_id:
                        return self._make_response(req, 200, {"ok": False, "status": "lease_not_owned"})
                    task["workerId"] = None
                    task["status"] = "queued"
                    return self._make_response(req, 200, {"ok": True, "status": "released"})

                # 4. Worker actions
                if path.endswith("/worker/actions"):
                    parts = path.split("/")
                    task_id = parts[-3]
                    worker_id = body.get("workerId")
                    task = self.tasks.get(task_id)
                    if not task:
                        return self._make_response(req, 200, {"ok": False, "status": "task_not_found"})
                    if task.get("workerId") != worker_id:
                        return self._make_response(req, 200, {"ok": False, "status": "lease_not_owned"})
                    action_rec = {
                        "tool": body.get("tool"),
                        "action": body.get("action"),
                        "result": body.get("result"),
                    }
                    self.actions.setdefault(task_id, []).append(action_rec)
                    return self._make_response(req, 200, {"ok": True, "status": "action_recorded"})

                # 5. Worker finish
                if path.endswith("/worker/finish"):
                    parts = path.split("/")
                    task_id = parts[-3]
                    worker_id = body.get("workerId")
                    task = self.tasks.get(task_id)
                    if not task:
                        return self._make_response(req, 200, {"ok": False, "status": "task_not_found"})
                    if task.get("workerId") != worker_id:
                        return self._make_response(req, 200, {"ok": False, "status": "lease_not_owned"})
                    final_status = body.get("status", "completed")
                    task["status"] = final_status
                    task["workerId"] = None
                    return self._make_response(req, 200, {"ok": True, "status": final_status})

                # 6. Legacy voice actions
                if path.endswith("/actions"):
                    parts = path.split("/")
                    task_id = parts[-2]
                    task = self.tasks.get(task_id)
                    if not task:
                        return self._make_response(req, 200, {"ok": False, "status": "task_not_found"})
                    if task.get("workerId") is not None:
                        # Enforce backend fencing: legacy /actions fails if worker owns task
                        return self._make_response(req, 200, {"ok": False, "status": "worker_owns_task"})
                    action_rec = {
                        "tool": body.get("tool"),
                        "action": body.get("action"),
                        "result": body.get("result"),
                    }
                    self.actions.setdefault(task_id, []).append(action_rec)
                    return self._make_response(req, 200, {"ok": True, "status": "action_recorded"})

                # 7. Legacy voice finish
                if path.endswith("/finish"):
                    parts = path.split("/")
                    task_id = parts[-2]
                    task = self.tasks.get(task_id)
                    if not task:
                        return self._make_response(req, 200, {"ok": False, "status": "task_not_found"})
                    final_status = body.get("status", "completed")
                    task["status"] = final_status
                    return self._make_response(req, 200, {"ok": True, "status": final_status})

            elif method == "PATCH":
                # 1. Worker step
                if path.endswith("/worker/step"):
                    parts = path.split("/")
                    task_id = parts[-3]
                    worker_id = body.get("workerId")
                    task = self.tasks.get(task_id)
                    if not task:
                        return self._make_response(req, 200, {"ok": False, "status": "task_not_found"})
                    if task.get("workerId") != worker_id:
                        return self._make_response(req, 200, {"ok": False, "status": "lease_not_owned"})
                    step = body.get("step", 1)
                    if step < task.get("currentStep", 0):
                        return self._make_response(req, 200, {"ok": False, "status": "step_regression"})
                    task["currentStep"] = step
                    task["currentStepDescription"] = body.get("description", "")
                    return self._make_response(req, 200, {"ok": True, "status": "step_updated", "current_step": step})

                # 2. Worker status
                if path.endswith("/worker/status"):
                    parts = path.split("/")
                    task_id = parts[-3]
                    worker_id = body.get("workerId")
                    task = self.tasks.get(task_id)
                    if not task:
                        return self._make_response(req, 200, {"ok": False, "status": "task_not_found"})
                    if task.get("workerId") != worker_id:
                        return self._make_response(req, 200, {"ok": False, "status": "lease_not_owned"})
                    task["status"] = body.get("status")
                    return self._make_response(req, 200, {"ok": True, "status": body.get("status")})

                # 3. Legacy voice step
                if path.endswith("/step"):
                    parts = path.split("/")
                    task_id = parts[-2]
                    task = self.tasks.get(task_id)
                    if not task:
                        return self._make_response(req, 200, {"ok": False, "status": "task_not_found"})
                    if task.get("workerId") is not None:
                        # Enforce backend fencing: legacy /step fails if worker owns task
                        return self._make_response(req, 200, {"ok": False, "status": "worker_owns_task"})
                    task["currentStepDescription"] = body.get("description", "")
                    return self._make_response(req, 200, {"ok": True, "status": "step_updated"})

                # 4. Legacy voice status
                if path.endswith("/status"):
                    parts = path.split("/")
                    task_id = parts[-2]
                    task = self.tasks.get(task_id)
                    if not task:
                        return self._make_response(req, 200, {"ok": False, "status": "task_not_found"})
                    task["status"] = body.get("status")
                    return self._make_response(req, 200, {"ok": True, "status": body.get("status")})

        resp = MockResponse(
            json.dumps({"ok": False, "status": "not_found"}).encode("utf-8"),
            url,
            code=404,
            msg="Not Found",
        )
        raise HTTPError(url, 404, "Not Found", resp.headers, resp)

    def _make_response(self, req: urllib.request.Request, code: int, data: dict[str, Any]) -> MockResponse:
        raw = json.dumps(data).encode("utf-8")
        return MockResponse(raw, req.get_full_url(), code=code)


class TestWorkerTaskConcurrency(unittest.TestCase):
    base_url: str = "http://mock-backend:8081"

    @classmethod
    def setUpClass(cls) -> None:
        cls.transport = InMemoryBackendTransport()
        opener = urllib.request.build_opener(cls.transport)
        urllib.request.install_opener(opener)

    def setUp(self) -> None:
        InMemoryBackendTransport.reset_state()

    def test_multi_worker_interleaved_concurrency(self) -> None:
        """Worker A claims Task A and Worker B claims Task B.

        Interleave their step updates, action records and completion.
        Prove operations are stored against the correct task ID and neither
        worker mutates the singleton _active_task_id.
        """
        # Pre-seed Task A and Task B in backend
        InMemoryBackendTransport.tasks["task-A"] = {
            "task_id": "task-A",
            "goal": "Build frontend components",
            "status": "queued",
            "workerId": None,
            "currentStep": 0,
            "currentStepDescription": "",
        }
        InMemoryBackendTransport.actions["task-A"] = []

        InMemoryBackendTransport.tasks["task-B"] = {
            "task_id": "task-B",
            "goal": "Run data aggregation pipeline",
            "status": "queued",
            "workerId": None,
            "currentStep": 0,
            "currentStepDescription": "",
        }
        InMemoryBackendTransport.actions["task-B"] = []

        store = BackendTaskStateStore(base_url=self.base_url, token="valid-jwt")
        self.assertIsNone(store._active_task_id)

        # 1. Worker A claims Task A
        claim_a = store.claim_next_task("worker-A", lease_seconds=60, workspace_session_id="ws-conc-a")
        self.assertTrue(claim_a.get("ok"))
        self.assertEqual(claim_a.get("task", {}).get("task_id"), "task-A")

        # Invariant: claim_next_task must NOT set store._active_task_id
        self.assertIsNone(store._active_task_id, "Worker A claim must not mutate _active_task_id")

        # 2. Worker B claims Task B
        claim_b = store.claim_next_task("worker-B", lease_seconds=60, workspace_session_id="ws-conc-b")
        self.assertTrue(claim_b.get("ok"))
        self.assertEqual(claim_b.get("task", {}).get("task_id"), "task-B")

        # Invariant: claim_next_task must NOT set store._active_task_id
        self.assertIsNone(store._active_task_id, "Worker B claim must not mutate _active_task_id")

        # 3. Interleaved execution:
        # Worker A step 1
        res_a1 = store.worker_set_step("task-A", "worker-A", 1, "Initialize React project")
        self.assertTrue(res_a1.get("ok"))

        # Worker B step 1
        res_b1 = store.worker_set_step("task-B", "worker-B", 1, "Initialize Pandas dataframe")
        self.assertTrue(res_b1.get("ok"))

        # Worker A record action
        act_a1 = store.worker_record_action(
            "task-A", "worker-A", "shell", "npm install", {"exit_code": 0}
        )
        self.assertTrue(act_a1.get("ok"))

        # Worker B record action
        act_b1 = store.worker_record_action(
            "task-B", "worker-B", "python", "df = pd.read_csv()", {"rows": 1000}
        )
        self.assertTrue(act_b1.get("ok"))

        # Worker A step 2
        res_a2 = store.worker_set_step("task-A", "worker-A", 2, "Compile TypeScript")
        self.assertTrue(res_a2.get("ok"))

        # Worker B step 2
        res_b2 = store.worker_set_step("task-B", "worker-B", 2, "Export parquet summary")
        self.assertTrue(res_b2.get("ok"))

        # Worker A finish
        fin_a = store.worker_finish_task("task-A", "worker-A", "completed")
        self.assertTrue(fin_a.get("ok"))

        # Worker B finish
        fin_b = store.worker_finish_task("task-B", "worker-B", "completed")
        self.assertTrue(fin_b.get("ok"))

        # Invariant: Worker finishes must NOT mutate _active_task_id
        self.assertIsNone(store._active_task_id)

        # 4. Prove operations are stored against the exact respective task ID
        task_a_state = InMemoryBackendTransport.tasks["task-A"]
        task_b_state = InMemoryBackendTransport.tasks["task-B"]
        actions_a = InMemoryBackendTransport.actions["task-A"]
        actions_b = InMemoryBackendTransport.actions["task-B"]

        self.assertEqual(task_a_state["currentStep"], 2)
        self.assertEqual(task_a_state["currentStepDescription"], "Compile TypeScript")
        self.assertEqual(task_a_state["status"], "completed")
        self.assertEqual(len(actions_a), 1)
        self.assertEqual(actions_a[0]["tool"], "shell")
        self.assertEqual(actions_a[0]["action"], "npm install")

        self.assertEqual(task_b_state["currentStep"], 2)
        self.assertEqual(task_b_state["currentStepDescription"], "Export parquet summary")
        self.assertEqual(task_b_state["status"], "completed")
        self.assertEqual(len(actions_b), 1)
        self.assertEqual(actions_b[0]["tool"], "python")
        self.assertEqual(actions_b[0]["action"], "df = pd.read_csv()")

    def test_cross_worker_fencing_rejection(self) -> None:
        """Prove neither worker can update, record actions on, or finish the other's task."""
        InMemoryBackendTransport.tasks["task-A"] = {
            "task_id": "task-A",
            "goal": "Task A Goal",
            "status": "running",
            "workerId": "worker-A",
            "currentStep": 1,
            "currentStepDescription": "Step 1",
        }
        InMemoryBackendTransport.actions["task-A"] = []

        InMemoryBackendTransport.tasks["task-B"] = {
            "task_id": "task-B",
            "goal": "Task B Goal",
            "status": "running",
            "workerId": "worker-B",
            "currentStep": 1,
            "currentStepDescription": "Step 1",
        }
        InMemoryBackendTransport.actions["task-B"] = []

        store = BackendTaskStateStore(base_url=self.base_url, token="valid-jwt")

        # Worker A attempts to update step on Task B
        bad_step = store.worker_set_step("task-B", "worker-A", 2, "Illegal step update")
        self.assertFalse(bad_step.get("ok"))
        self.assertEqual(bad_step.get("status"), "lease_not_owned")
        self.assertEqual(InMemoryBackendTransport.tasks["task-B"]["currentStep"], 1)

        # Worker A attempts to record action on Task B
        bad_action = store.worker_record_action(
            "task-B", "worker-A", "malicious_tool", "exploit", {"payload": True}
        )
        self.assertFalse(bad_action.get("ok"))
        self.assertEqual(bad_action.get("status"), "lease_not_owned")
        self.assertEqual(len(InMemoryBackendTransport.actions["task-B"]), 0)

        # Worker A attempts to finish Task B
        bad_finish = store.worker_finish_task("task-B", "worker-A", "failed")
        self.assertFalse(bad_finish.get("ok"))
        self.assertEqual(bad_finish.get("status"), "lease_not_owned")
        self.assertEqual(InMemoryBackendTransport.tasks["task-B"]["status"], "running")

        # Worker B attempts to update step on Task A
        bad_step_b = store.worker_set_step("task-A", "worker-B", 2, "Illegal step update")
        self.assertFalse(bad_step_b.get("ok"))
        self.assertEqual(bad_step_b.get("status"), "lease_not_owned")
        self.assertEqual(InMemoryBackendTransport.tasks["task-A"]["currentStep"], 1)

        # Worker B attempts to finish Task A
        bad_finish_b = store.worker_finish_task("task-A", "worker-B", "completed")
        self.assertFalse(bad_finish_b.get("ok"))
        self.assertEqual(bad_finish_b.get("status"), "lease_not_owned")
        self.assertEqual(InMemoryBackendTransport.tasks["task-A"]["status"], "running")

    def test_task_local_contextvars_propagation(self) -> None:
        """Prove ContextVars isolate concurrent tasks and propagate to child execution contexts."""
        InMemoryBackendTransport.tasks["task-fiber-A"] = {
            "task_id": "task-fiber-A",
            "goal": "Fiber A",
            "status": "running",
            "workerId": "worker-fiber-A",
            "currentStep": 0,
            "currentStepDescription": "",
        }
        InMemoryBackendTransport.actions["task-fiber-A"] = []

        InMemoryBackendTransport.tasks["task-fiber-B"] = {
            "task_id": "task-fiber-B",
            "goal": "Fiber B",
            "status": "running",
            "workerId": "worker-fiber-B",
            "currentStep": 0,
            "currentStepDescription": "",
        }
        InMemoryBackendTransport.actions["task-fiber-B"] = []

        store = BackendTaskStateStore(base_url=self.base_url, token="valid-jwt")

        errors: list[Exception] = []

        def worker_fiber(task_id: str, worker_id: str, action_name: str) -> None:
            token_task, token_worker = set_worker_task_context(task_id, worker_id)
            try:
                # 1. Assert immediate task context
                self.assertEqual(get_current_task_id(), task_id)
                self.assertEqual(get_current_worker_id(), worker_id)

                # 2. In-context child execution (sub-routine)
                def child_routine() -> None:
                    self.assertEqual(get_current_task_id(), task_id)
                    self.assertEqual(get_current_worker_id(), worker_id)
                    # Calling record_action without explicit task_id / worker_id
                    # must resolve through ContextVar and route to worker_record_action
                    res = store.record_action("subtool", action_name, {"status": "ok"})
                    self.assertTrue(res.get("ok"))

                child_ctx = contextvars.copy_context()
                child_ctx.run(child_routine)

                # 3. In-thread child execution inheriting ContextVar
                def thread_worker() -> None:
                    self.assertEqual(get_current_task_id(), task_id)
                    self.assertEqual(get_current_worker_id(), worker_id)
                    res = store.set_current_step(f"Thread update from {worker_id}", step=1)
                    self.assertTrue(res.get("ok"))

                sub_ctx = contextvars.copy_context()
                sub_thread = threading.Thread(target=sub_ctx.run, args=(thread_worker,))
                sub_thread.start()
                sub_thread.join()

            except Exception as e:
                errors.append(e)
            finally:
                reset_worker_task_context(token_task, token_worker)

        # Run both workers concurrently in parallel threads with independent contexts
        thread_a = threading.Thread(
            target=worker_fiber,
            args=("task-fiber-A", "worker-fiber-A", "action-A"),
        )
        thread_b = threading.Thread(
            target=worker_fiber,
            args=("task-fiber-B", "worker-fiber-B", "action-B"),
        )

        thread_a.start()
        thread_b.start()
        thread_a.join()
        thread_b.join()

        self.assertEqual(len(errors), 0, f"Errors in concurrent worker fibers: {errors}")

        # Verify exact isolation in backend
        actions_a = InMemoryBackendTransport.actions["task-fiber-A"]
        actions_b = InMemoryBackendTransport.actions["task-fiber-B"]
        self.assertEqual(len(actions_a), 1)
        self.assertEqual(actions_a[0]["action"], "action-A")
        self.assertEqual(
            InMemoryBackendTransport.tasks["task-fiber-A"]["currentStepDescription"],
            "Thread update from worker-fiber-A",
        )

        self.assertEqual(len(actions_b), 1)
        self.assertEqual(actions_b[0]["action"], "action-B")
        self.assertEqual(
            InMemoryBackendTransport.tasks["task-fiber-B"]["currentStepDescription"],
            "Thread update from worker-fiber-B",
        )

        # After fibers complete, context is reset
        self.assertIsNone(get_current_task_id())
        self.assertIsNone(get_current_worker_id())
        self.assertIsNone(store._active_task_id)

    def test_standard_voice_session_non_regression(self) -> None:
        """Prove standard voice session functions normally and is immune to concurrent workers."""
        store = BackendTaskStateStore(base_url=self.base_url, token="valid-jwt")

        # 0. Seed a claimable autonomous task in the backend queue
        InMemoryBackendTransport.tasks["worker-task-99"] = {
            "task_id": "worker-task-99",
            "goal": "Autonomous goal",
            "status": "queued",
            "workerId": None,
            "currentStep": 0,
            "currentStepDescription": "",
        }
        InMemoryBackendTransport.actions["worker-task-99"] = []

        # 1. Standard voice session starts task
        start_res = store.start_task("Voice User Task")
        self.assertTrue(start_res.get("ok"))
        voice_task_id = start_res["task"]["task_id"]
        self.assertEqual(store._active_task_id, voice_task_id)

        # 2. Standard voice session updates step and records action
        step_res = store.set_current_step("Voice step 1")
        self.assertTrue(step_res.get("ok"))

        act_res = store.record_action("voice_tool", "voice_action", {"confirmed": True})
        self.assertTrue(act_res.get("ok"))

        # 3. Concurrent Worker A claims and executes the worker task
        claim_res = store.claim_next_task("worker-99", 60, workspace_session_id="ws-conc-99")
        self.assertTrue(claim_res.get("ok"))
        self.assertEqual(claim_res.get("task", {}).get("task_id"), "worker-task-99")

        # CRUCIAL INVARIANT: Worker claim must NOT overwrite standard session active task ID!
        self.assertEqual(
            store._active_task_id,
            voice_task_id,
            "Standard voice session _active_task_id was clobbered by concurrent worker claim!",
        )

        # Worker updates its own step and finishes
        store.worker_set_step("worker-task-99", "worker-99", 1, "Worker Step")
        store.worker_finish_task("worker-task-99", "worker-99", "completed")

        # CRUCIAL INVARIANT: Worker finish must NOT clear standard session active task ID!
        self.assertEqual(
            store._active_task_id,
            voice_task_id,
            "Standard voice session _active_task_id was cleared by concurrent worker finish!",
        )

        # 4. Standard voice session completes its own task
        fin_res = store.finish_task("completed")
        self.assertTrue(fin_res.get("ok"))
        self.assertIsNone(store._active_task_id, "Standard session finish must clear _active_task_id")

        # Confirm voice task completed and worker task completed independently
        self.assertEqual(InMemoryBackendTransport.tasks[voice_task_id]["status"], "completed")
        self.assertEqual(InMemoryBackendTransport.tasks["worker-task-99"]["status"], "completed")

    def test_three_slot_worker_main_concurrency_and_failure_isolation(self) -> None:
        """Three worker slots claim 3 distinct tasks concurrently, isolate slot errors, and claim a 4th after completion."""
        import asyncio
        import importlib
        import asyncio
        import threading
        from unittest import mock
        import voice_bridge_v2 as voice

        with mock.patch.dict(os.environ, {"AIFORGE_JWT": "test-jwt", "GEMINI_API_KEY": "test-key"}), \
             mock.patch.object(voice, "TASK_STATE", mock.MagicMock(spec=BackendTaskStateStore)):
            worker = importlib.import_module("autonomous_task_worker")

        with mock.patch.dict(os.environ, {"AIFORGE_MAX_CONCURRENT_WORKERS": ""}):
            self.assertEqual(worker.configured_worker_count(), 3)
        with mock.patch.dict(os.environ, {"AIFORGE_MAX_CONCURRENT_WORKERS": "99"}):
            self.assertEqual(worker.configured_worker_count(), worker.MAX_ALLOWED_CONCURRENT_WORKERS)
        with mock.patch.dict(os.environ, {"AIFORGE_MAX_CONCURRENT_WORKERS": "0"}):
            self.assertEqual(worker.configured_worker_count(), 1)

        queue = ["t-1", "t-2", "t-3", "t-4"]
        claim_lock = threading.Lock()
        claimed_by: dict[str, list[str]] = {}
        completed_tasks: list[str] = []
        active_workers: set[str] = set()
        max_concurrent_observed = 0

        class _SlotStore:
            def claim_next_task(self, worker_id: str, lease_seconds: int = 60):
                with claim_lock:
                    if not queue:
                        return {"ok": True, "status": "no_task"}
                    tid = queue.pop(0)
                    claimed_by.setdefault(tid, []).append(worker_id)
                    return {"ok": True, "status": "claimed", "task": {"task_id": tid, "goal": f"Goal {tid}"}}

        async def _fake_execute(_client, worker_id: str, task: dict):
            nonlocal max_concurrent_observed
            tid = task["task_id"]
            with claim_lock:
                active_workers.add(worker_id)
                max_concurrent_observed = max(max_concurrent_observed, len(active_workers))
            await asyncio.sleep(0.03)
            with claim_lock:
                active_workers.discard(worker_id)
            if tid == "t-1":
                raise RuntimeError("Simulated slot crash on t-1")
            with claim_lock:
                completed_tasks.append(tid)
                if len(completed_tasks) >= 3:
                    worker.shutdown_event.set()

        fake_genai = mock.MagicMock()
        fake_genai.Client.return_value = object()
        worker.shutdown_event.clear()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_MAX_CONCURRENT_WORKERS": "3", "GEMINI_API_KEY": "test-key"}), \
                 mock.patch.object(voice, "TASK_STATE", _SlotStore()), \
                 mock.patch.object(voice, "genai", fake_genai), \
                 mock.patch.object(worker, "POLL_INTERVAL_SECONDS", 0.01), \
                 mock.patch.object(worker, "MAX_RETRY_DELAY_SECONDS", 0.02), \
                 mock.patch.object(worker, "execute_claimed_task", side_effect=_fake_execute):
                asyncio.run(asyncio.wait_for(worker.worker_main(), timeout=5.0))
        finally:
            worker.shutdown_event.clear()

        self.assertEqual(set(claimed_by.keys()), {"t-1", "t-2", "t-3", "t-4"})
        for tid, owners in claimed_by.items():
            self.assertEqual(len(owners), 1, f"{tid} claimed by multiple slots: {owners}")
        self.assertEqual(max_concurrent_observed, 3)
        self.assertEqual(set(completed_tasks), {"t-2", "t-3", "t-4"})

    def test_step49f_worker_engineering_dispatch_routing_lease_loss_and_cancellation(self):
        import asyncio
        import importlib
        import threading
        from unittest import mock
        import voice_bridge_v2 as voice
        from autonomous_engineering_delegation import StaleWorkerLeaseError

        with mock.patch.dict(
            os.environ,
            {"AIFORGE_JWT": "test-jwt", "GEMINI_API_KEY": "test-key", "AIFORGE_WORKER_MODE": "1"},
        ), mock.patch.object(voice, "TASK_STATE", mock.MagicMock(spec=BackendTaskStateStore)):
            worker = importlib.import_module("autonomous_task_worker")

        # 1. Non-engineering tasks retain normal routing
        self.assertFalse(worker.is_guarded_engineering_task({"task_id": "t-chat", "task_type": "research"}, {}))
        self.assertTrue(worker.is_guarded_engineering_task({"task_id": "t-eng", "task_type": "guarded_engineering"}, {}))
        self.assertTrue(worker.is_guarded_engineering_task({"task_id": "t-eng2"}, {"engineering_spec": {"test_command": "pytest"}}))

        # 2. Task cancellation before dispatch prevents orchestrator execution
        ctx = voice.WorkerRuntimeContext(task_id="t-cancel", worker_id="w-1", goal="Fix bug")
        fake_orch = mock.MagicMock()
        cancel_ev = threading.Event()
        cancel_ev.set()
        res_cancel = asyncio.run(
            worker.execute_guarded_engineering_task(
                ctx,
                "w-1",
                {"task_id": "t-cancel", "project_id": 1, "task_type": "guarded_engineering"},
                {},
                orchestrator_factory=lambda **_k: fake_orch,
                cancel_event=cancel_ev,
            )
        )
        self.assertEqual(res_cancel["status"], "task_cancelled")
        fake_orch.run_guarded_engineering_workflow.assert_not_called()

        # 3. Lease loss during context collection / pre-batch sets context.lease_lost
        ctx2 = voice.WorkerRuntimeContext(task_id="t-lease", worker_id="w-2", goal="Fix bug")
        fake_orch2 = mock.MagicMock()
        fake_orch2.run_guarded_engineering_workflow.side_effect = StaleWorkerLeaseError("lease_not_owned")
        res_lease = asyncio.run(
            worker.execute_guarded_engineering_task(
                ctx2,
                "w-2",
                {"task_id": "t-lease", "project_id": 1, "task_type": "guarded_engineering", "engineering_policy": {"project_id": 1, "allowed_paths": ["src/a.py"]}},
                {},
                orchestrator_factory=lambda **_k: fake_orch2,
                cancel_event=threading.Event(),
            )
        )
        self.assertEqual(res_lease["status"], "stale_worker_lease_rejected")
        self.assertTrue(ctx2.lease_lost.is_set())

        # 4. Unresolved rollback marks task failed (never completed) and sets task_finished
        ctx3 = voice.WorkerRuntimeContext(task_id="t-unres", worker_id="w-3", goal="Fix bug")
        task_row = {"task_id": "t-unres", "project_id": 1, "task_type": "guarded_engineering", "status": "running", "engineering_policy": {"project_id": 1, "allowed_paths": ["src/a.py"]}}
        fake_orch3 = mock.MagicMock()
        fake_orch3.run_guarded_engineering_workflow.return_value = {"ok": False, "status": "rollback_unresolved"}
        res_unres = asyncio.run(
            worker.execute_guarded_engineering_task(
                ctx3,
                "w-3",
                task_row,
                {},
                orchestrator_factory=lambda **_k: fake_orch3,
                cancel_event=threading.Event(),
            )
        )
        self.assertEqual(res_unres["status"], "rollback_unresolved")
        self.assertTrue(ctx3.task_finished.is_set())
        self.assertEqual(task_row["status"], "failed")

    def test_worker_import_fails_closed_without_jwt_key_or_backend_store_in_clean_subprocess(self) -> None:
        """Fresh subprocess imports prove AIFORGE_JWT, GEMINI_API_KEY, and BackendTaskStateStore are mandatory."""
        import subprocess

        base_env = {
            k: v
            for k, v in os.environ.items()
            if k not in {"AIFORGE_JWT", "GEMINI_API_KEY", "AIFORGE_WORKER_MODE"}
        }
        base_env["PYTHONPATH"] = BASE_DIR

        # 1. Missing AIFORGE_JWT fails closed (never falls back to local JSON)
        no_jwt = subprocess.run(
            [sys.executable, "-c", "import autonomous_task_worker"],
            cwd=BASE_DIR,
            env={**base_env, "GEMINI_API_KEY": "test-key-only"},
            capture_output=True,
            text=True,
            timeout=30,
        )
        self.assertNotEqual(no_jwt.returncode, 0)
        self.assertIn("AIFORGE_JWT is required", no_jwt.stderr)

        # 2. Missing GEMINI_API_KEY fails closed
        no_key = subprocess.run(
            [sys.executable, "-c", "import autonomous_task_worker"],
            cwd=BASE_DIR,
            env={**base_env, "AIFORGE_JWT": "test-jwt-only"},
            capture_output=True,
            text=True,
            timeout=30,
        )
        self.assertNotEqual(no_key.returncode, 0)
        self.assertIn("GEMINI_API_KEY is required", no_key.stderr)

        # 3. Non-BackendTaskStateStore fails closed
        bad_store = subprocess.run(
            [
                sys.executable,
                "-c",
                "import voice_bridge_v2 as v; v.TASK_STATE = object(); import autonomous_task_worker",
            ],
            cwd=BASE_DIR,
            env={**base_env, "AIFORGE_JWT": "test-jwt-only", "GEMINI_API_KEY": "test-key-only"},
            capture_output=True,
            text=True,
            timeout=30,
        )
        self.assertNotEqual(bad_store.returncode, 0)
        self.assertIn("BackendTaskStateStore is required", bad_store.stderr)


if __name__ == "__main__":
    unittest.main()
