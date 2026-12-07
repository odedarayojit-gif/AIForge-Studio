from __future__ import annotations

import asyncio
import ctypes
import io
import os
import unittest
import warnings
from unittest.mock import MagicMock, patch

import agent_desktop_driver
import desktop_control
import voice_bridge_v2
import window_compat


class TestRuntimeLifecycleHardening(unittest.TestCase):
    def test_worker_mode_without_jwt_fails_closed(self) -> None:
        with patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1", "AIFORGE_JWT": ""}, clear=False):
            with self.assertRaises(RuntimeError):
                voice_bridge_v2._init_task_state_store()

    def test_worker_mode_with_jwt_uses_backend_state_store(self) -> None:
        fake_store = MagicMock()
        with patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1", "AIFORGE_JWT": "valid-jwt-token"}, clear=False):
            with patch.object(voice_bridge_v2, "BackendTaskStateStore", return_value=fake_store):
                store = voice_bridge_v2._init_task_state_store()
        self.assertIs(store, fake_store)
        fake_store.start_stdin_token_listener.assert_called_once()

    def test_non_worker_without_jwt_preserves_local_json(self) -> None:
        fake_local = MagicMock()
        with patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "0", "AIFORGE_JWT": ""}, clear=False):
            with patch.object(voice_bridge_v2, "TaskStateStore", return_value=fake_local):
                store = voice_bridge_v2._init_task_state_store()
        self.assertIs(store, fake_local)

    def test_pygetwindow_ctypes_argument_error_falls_back_safely_and_never_crashes(self) -> None:
        failing_gw = MagicMock()
        failing_gw.getActiveWindow.side_effect = ctypes.ArgumentError("expected LP_RECT instance instead of pointer to RECT")
        failing_gw.getAllWindows.side_effect = ctypes.ArgumentError("expected LP_RECT instance instead of pointer to RECT")

        proxy = window_compat.Win32WindowProxy(_hWnd=12345, title="SafeWin", left=10, top=20, width=800, height=600)
        with patch.object(window_compat, "_win32_make_proxy", return_value=proxy):
            active = window_compat.get_active_window_safe(failing_gw)
        self.assertIs(active, proxy)

        # Verify _active_window_info survives ctypes.ArgumentError on window.left/top/width/height
        bad_rect_win = MagicMock()
        bad_rect_win._hWnd = 12345
        bad_rect_win.title = "BadRectWin"
        type(bad_rect_win).left = property(lambda _s: (_ for _ in ()).throw(ctypes.ArgumentError("bad LP_RECT")))
        failing_gw.getActiveWindow.side_effect = None
        failing_gw.getActiveWindow.return_value = bad_rect_win

        with patch.object(window_compat, "_win32_rect_for_hwnd", return_value=(1, 2, 300, 400)):
            info = desktop_control._active_window_info(
                pygetwindow_module=failing_gw,
                pid_resolver=lambda _h: 999,
                image_resolver=lambda _p: "notepad.exe",
                package_resolver=lambda _p: None,
            )
        self.assertTrue(info["ok"])
        self.assertEqual(info["hwnd"], 12345)
        self.assertEqual(info["left"], 1)
        self.assertEqual(info["top"], 2)
        self.assertEqual(info["width"], 300)
        self.assertEqual(info["height"], 400)

    def test_subprocess_transport_close_closes_all_pipes_without_resource_warning(self) -> None:
        transport = agent_desktop_driver._PersistentMCPTransport(agent_desktop_driver.Path("agent-desktop.exe"))
        fake_proc = MagicMock()
        fake_proc.stdin = io.StringIO("in")
        fake_proc.stdout = io.StringIO("out")
        fake_proc.stderr = io.StringIO("err")
        transport._proc = fake_proc
        transport._initialized = True

        with warnings.catch_warnings(record=True) as caught:
            warnings.simplefilter("always", ResourceWarning)
            transport.close()

        self.assertTrue(fake_proc.stdin.closed)
        self.assertTrue(fake_proc.stdout.closed)
        self.assertTrue(fake_proc.stderr.closed)
        self.assertEqual([w for w in caught if issubclass(w.category, ResourceWarning)], [])

    def test_schedule_coro_task_closes_coroutine_when_no_running_loop(self) -> None:
        async def _dummy() -> None:
            return None

        coro = _dummy()
        with warnings.catch_warnings(record=True) as caught:
            warnings.simplefilter("always", RuntimeWarning)
            with self.assertRaises(RuntimeError):
                voice_bridge_v2._schedule_coro_task(coro)
            del coro
        unawaited = [w for w in caught if "never awaited" in str(w.message)]
        self.assertEqual(unawaited, [])

        # Also succeeds cleanly when an event loop IS running
        async def _run() -> None:
            task = voice_bridge_v2._schedule_coro_task(_dummy())
            await task

        asyncio.run(_run())


if __name__ == "__main__":
    unittest.main()
