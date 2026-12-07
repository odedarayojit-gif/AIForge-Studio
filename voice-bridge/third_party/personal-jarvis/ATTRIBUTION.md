# Third-Party Attribution — Personal Jarvis

- **Upstream Repository**: https://github.com/tbckdev/PersonalJarvis
- **Pinned Branch / Version**: `main` (v2.0.0+)
- **Pinned Commit SHA**: `bfc177ad3c8f3a79b4433671cf5f8c0ec12e7406`
- **License**: Apache License 2.0 (see [LICENSE](./LICENSE) and [NOTICE](./NOTICE))
- **Selectively Adapted Components** (all pure Apache-2.0 files authored in `jarvis/`):
  1. `jarvis/missions/ownership.py` (`(pid, start_ms)` process-identity liveness verification against PID reuse) → adapted in `voice-bridge/reliability_engine.py` (`process_identity_alive`, `current_process_stamp`)
  2. `jarvis/vision/pruning.py` (bounded depth/role/viewport pruning & password-field suppression) → adapted in `voice-bridge/agent_desktop_driver.py` (`prune_accessibility_tree`)
  3. `jarvis/missions/isolation/job_object.py` (`JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE` subprocess-tree reaper pattern) → adapted via built-in `ctypes` in `voice-bridge/agent_desktop_driver.py` (`assign_process_kill_on_close`)
