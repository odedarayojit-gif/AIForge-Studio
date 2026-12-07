# Third-Party Attribution — Microsoft UFO (UFO² & UFO³)

- **Upstream Repository**: https://github.com/microsoft/UFO
- **Pinned Branch**: `main`
- **Pinned Commit SHA**: `eae3c0a8d168c47cb10df0652e293e092eda1078` (`2026-10-14`, Merge pull request #360)
- **License**: MIT License (see [LICENSE](./LICENSE))
- **Upstream Scope Inspected**:
  - **UFO² Windows Automator**: `ufo/automator/ui_control/inspector.py`, `controller.py`, `control_filter.py`, `grounding/omniparser.py`, `ufo/automator/action_execution.py`, `ufo/automator/app_apis/{basic,factory,excel,word,powerpoint,shell,web}/`, `ufo/agents/processors/strategies/app_agent_processing_strategy.py`, `ufo/experience/{experience_parser,summarizer}.py`.
  - **UFO³ Multi-Device Constellation / AIP**: `galaxy/constellation/{task_constellation,orchestrator/orchestrator,orchestrator/constellation_manager}.py`, `aip/resilience/{reconnection,heartbeat_manager}.py`.
- **Nested Dependency Audit**:
  - Windows / COM / UIA core dependencies in upstream `requirements.txt`: `pywin32` (PSF-2.0), `comtypes` (MIT), `pywinauto` (BSD-3-Clause), `psutil` (BSD-3-Clause), `Pillow` (MIT-CMU), `pyautogui` (BSD-3-Clause), `uiautomation` (Apache-2.0).
  - Heavy upstream ML/agent packages intentionally **not** required or added to AIForge runtime: `langchain`, `langchain_community`, `langchain_huggingface`, `faiss-cpu`, `sentence-transformers`, `fastmcp`, `openai`, `anthropic`.
- **AIForge Selective Integration Files**:
  - `voice-bridge/microsoft_ufo_adapter.py`: Optional `MicrosoftUFOAdapter` (native WinCOM Office/Shell adapters, visual/UIA IoU-merged fallback grounding, privacy-scrubbed execution-trace knowledge store, safe speculative batch validator) and `CapabilityRouter` (exclusive single-driver-per-HWND coordination).
  - `voice-bridge/autonomous_engineering_delegation.py`: Integrated `CapabilityRouter` and optional `MicrosoftUFOAdapter` into `UniversalUIController`.
