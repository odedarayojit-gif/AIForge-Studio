"""Gemini Live Connection Probe (Foreground Diagnostics).

Stages:
1. GEMINI_API_KEY presence (never print value)
2. Backend JWT presence (independent check)
3. Model selection
4. Session configuration
5. Gemini Live connection handshake
6. Session initialization
7. First response
"""

import asyncio
import os
import sys
import time

# Ensure immediate output flushing
if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(line_buffering=True)
if hasattr(sys.stderr, "reconfigure"):
    sys.stderr.reconfigure(line_buffering=True)

# Add voice-bridge directory to module path
VOICE_BRIDGE_DIR = os.path.abspath(r"c:\Users\odeda\OneDrive\Desktop\AIForge Studio\voice-bridge")
if VOICE_BRIDGE_DIR not in sys.path:
    sys.path.insert(0, VOICE_BRIDGE_DIR)


def log_stage(stage_num: int, stage_name: str, status: str, details: str = "") -> None:
    timestamp = time.strftime("%Y-%m-%d %H:%M:%S")
    msg = f"[{timestamp}] [STAGE {stage_num}] {stage_name}: {status}"
    if details:
        msg += f" | {details}"
    print(msg, flush=True)


async def run_probe() -> None:
    overall_start = time.monotonic()
    last_successful_stage = 0
    actual_error = None

    print("=" * 60, flush=True)
    print("STARTING GEMINI LIVE CONNECTION PROBE", flush=True)
    print("=" * 60, flush=True)

    # -------------------------------------------------------------
    # STAGE 1: GEMINI_API_KEY presence (never print value)
    # -------------------------------------------------------------
    api_key = os.environ.get("GEMINI_API_KEY", "").strip()
    if api_key:
        last_successful_stage = 1
        log_stage(1, "GEMINI_API_KEY presence", "SUCCESS", f"PRESENT (length={len(api_key)})")
    else:
        log_stage(1, "GEMINI_API_KEY presence", "FAILED", "MISSING or empty")
        actual_error = "GEMINI_API_KEY environment variable is missing or empty"
        print(f"\nPROBE_FAILED | Last successful stage: {last_successful_stage} | Error: {actual_error}", flush=True)
        sys.exit(1)

    # -------------------------------------------------------------
    # STAGE 2: Backend JWT presence (independent check)
    # -------------------------------------------------------------
    jwt_token = os.environ.get("AIFORGE_JWT", "").strip()
    if not jwt_token:
        jwt_token = os.environ.get("JWT_TOKEN", "").strip()

    if jwt_token:
        log_stage(2, "Backend JWT presence", "INFO", f"PRESENT (length={len(jwt_token)})")
    else:
        log_stage(2, "Backend JWT presence", "INFO", "NOT_PRESENT (independent check, optional for direct Live audio)")
    last_successful_stage = 2

    # -------------------------------------------------------------
    # STAGE 3: Model selection
    # -------------------------------------------------------------
    try:
        import voice_bridge_v2
        from google import genai
        from google.genai import types

        model_name = getattr(voice_bridge_v2, "MODEL_NAME", "gemini-3.8-live")
        voice_name = getattr(voice_bridge_v2, "VOICE_NAME", "Aoede")
        last_successful_stage = 3
        log_stage(3, "Model selection", "SUCCESS", f"model={model_name}, voice={voice_name}")
    except Exception as exc:
        actual_error = f"Model selection import failed: {exc}"
        log_stage(3, "Model selection", "FAILED", actual_error)
        print(f"\nPROBE_FAILED | Last successful stage: {last_successful_stage} | Error: {actual_error}", flush=True)
        sys.exit(1)

    # -------------------------------------------------------------
    # STAGE 4: Session configuration
    # -------------------------------------------------------------
    try:
        config = voice_bridge_v2.build_session_config()
        declared_tools_count = len(voice_bridge_v2.STANDARD_SESSION_TOOL_DECLARATIONS)
        last_successful_stage = 4
        log_stage(4, "Session configuration", "SUCCESS", f"config_ready, tools={declared_tools_count}")
    except Exception as exc:
        actual_error = f"Session configuration build failed: {exc}"
        log_stage(4, "Session configuration", "FAILED", actual_error)
        print(f"\nPROBE_FAILED | Last successful stage: {last_successful_stage} | Error: {actual_error}", flush=True)
        sys.exit(1)

    # -------------------------------------------------------------
    # STAGE 5: Gemini Live connection handshake (Timeout: 20s)
    # -------------------------------------------------------------
    client = genai.Client(api_key=api_key)
    log_stage(5, "Gemini Live connection handshake", "INITIATING", f"target_model={model_name}, timeout=20s")

    connect_cm = None
    session = None

    try:
        # Separate context manager and session variables
        connect_cm = client.aio.live.connect(
            model=model_name,
            config=config,
        )

        session = await asyncio.wait_for(
            connect_cm.__aenter__(),
            timeout=20.0,
        )
    except asyncio.TimeoutError:
        actual_error = "Connection handshake timed out after 20.0s"
        log_stage(5, "Gemini Live connection handshake", "FAILED", actual_error)
        print(f"\nPROBE_FAILED | Last successful stage: {last_successful_stage} | Error: {actual_error}", flush=True)
        sys.exit(1)
    except asyncio.CancelledError:
        log_stage(5, "Gemini Live connection handshake", "CANCELLED", "Handshake cancelled")
        raise
    except Exception as exc:
        actual_error = f"Connection handshake failed ({type(exc).__name__}): {exc}"
        log_stage(5, "Gemini Live connection handshake", "FAILED", actual_error)
        print(f"\nPROBE_FAILED | Last successful stage: {last_successful_stage} | Error: {actual_error}", flush=True)
        sys.exit(1)

    last_successful_stage = 5
    log_stage(5, "Gemini Live connection handshake", "SUCCESS", "WebSocket connected")

    try:
        # ---------------------------------------------------------
        # STAGE 6: Session initialization
        # ---------------------------------------------------------
        log_stage(6, "Session initialization", "INITIATING", "Sending initial handshake turn")
        greeting_content = types.Content(
            role="user",
            parts=[
                types.Part(
                    text="Connection test probe. Respond with exactly the word 'CONNECTED'."
                )
            ],
        )
        await session.send_client_content(turns=greeting_content, turn_complete=True)
        last_successful_stage = 6
        log_stage(6, "Session initialization", "SUCCESS", "Client content sent, turn_complete=True")

        # ---------------------------------------------------------
        # STAGE 7: First response
        # ---------------------------------------------------------
        log_stage(7, "First response", "WAITING", "Awaiting initial server turn/response")

        async def read_first_response():
            async for message in session.receive():
                server_content = getattr(message, "server_content", None)
                if server_content:
                    model_turn = getattr(server_content, "model_turn", None)
                    if model_turn:
                        parts = getattr(model_turn, "parts", None) or []
                        for part in parts:
                            text = getattr(part, "text", None)
                            inline_data = getattr(part, "inline_data", None)
                            if text:
                                return f"text: {text.strip()}"
                            if inline_data:
                                return f"audio_bytes: {len(getattr(inline_data, 'data', b''))} bytes"
                    output_tx = getattr(server_content, "output_transcription", None)
                    if output_tx and getattr(output_tx, "text", None):
                        return f"transcript: {output_tx.text.strip()}"
                tool_call = getattr(message, "tool_call", None)
                if tool_call:
                    return f"tool_call: {getattr(tool_call, 'function_calls', None)}"
            return "session_closed_without_content"

        elapsed = time.monotonic() - overall_start
        remaining_timeout = max(1.0, 45.0 - elapsed)
        resp = await asyncio.wait_for(read_first_response(), timeout=min(remaining_timeout, 20.0))

        last_successful_stage = 7
        log_stage(7, "First response", "SUCCESS", f"Received response -> {resp}")

    except asyncio.TimeoutError:
        actual_error = "First response timed out waiting for server content"
        log_stage(7, "First response", "FAILED", actual_error)
    except asyncio.CancelledError:
        log_stage(7, "First response", "CANCELLED", "Receive cancelled")
        raise
    except Exception as exc:
        actual_error = f"Error during session receive ({type(exc).__name__}): {exc}"
        log_stage(7, "First response", "FAILED", actual_error)
    finally:
        # Cleanup: call __aexit__ on connect_cm, NEVER on session, bounded by remaining overall timeout
        if connect_cm is not None and session is not None:
            elapsed = time.monotonic() - overall_start
            teardown_timeout = max(0.5, 45.0 - elapsed)
            try:
                await asyncio.wait_for(
                    connect_cm.__aexit__(None, None, None),
                    timeout=teardown_timeout,
                )
                log_stage(0, "Session teardown", "CLEAN", "connect_cm closed cleanly")
            except asyncio.TimeoutError:
                log_stage(0, "Session teardown", "TIMEOUT", f"Teardown timed out after {teardown_timeout:.2f}s")
            except asyncio.CancelledError:
                log_stage(0, "Session teardown", "CANCELLED", "Teardown was cancelled")
                raise
            except Exception as teardown_exc:
                log_stage(0, "Session teardown", "WARNING", f"Teardown error: {teardown_exc}")

    overall_duration = time.monotonic() - overall_start
    print("=" * 60, flush=True)
    if actual_error is None and last_successful_stage == 7:
        print(f"PROBE_SUCCEEDED | All 7 stages passed in {overall_duration:.2f}s", flush=True)
    else:
        print(f"PROBE_FAILED | Last successful stage: {last_successful_stage} | Error: {actual_error} | Duration: {overall_duration:.2f}s", flush=True)
    print("=" * 60, flush=True)


if __name__ == "__main__":
    try:
        asyncio.run(asyncio.wait_for(run_probe(), timeout=45.0))
    except asyncio.TimeoutError:
        print("\nPROBE_FAILED | Overall probe execution timed out after 45.0s", flush=True)
        sys.exit(1)
    except asyncio.CancelledError:
        print("\nPROBE_CANCELLED | Probe execution was cancelled", flush=True)
        sys.exit(1)
    except KeyboardInterrupt:
        print("\nPROBE_INTERRUPTED", flush=True)
        sys.exit(1)
