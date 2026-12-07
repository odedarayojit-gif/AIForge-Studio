"""AIForge Studio Voice V2 - IntelliJ Guarded Code Edit Integration.

Orchestrates voice-initiated code edits against the authoritative backend
GuardedProjectFileWriterService and IntelliJ EditorSyncCoordinator:
1. Context Capture: Obtains live IntelliJ Document context (contentHash, modificationStamp, dirty state).
2. Fail-Closed Validation: Aborts if IntelliJ is unreachable, no file is open, editor is dirty, or target file mismatches.
3. Plan Generation: Calls backend POST /api/v1/code-agent/prepare-edit to generate diff without modifying files.
4. Diff Staging: Stages prepared edit for user review (in-memory, Desktop Companion, and ChatBox).
5. Explicit Confirmation: Requires explicit user voice or UI confirmation ("approve" / "apply") before writing.
6. Guarded Execution: On approval, executes write via backend apply-prepared-edit with expectedBaseHash fencing.
7. Atomic Sync: Relays sync to IntelliJ via Desktop Companion POST /intellij/sync.
8. Zero Direct Disk Writes: Python code NEVER performs direct filesystem writes to project source files.
"""
from __future__ import annotations

import difflib
import json
import logging
import os
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Optional

logger = logging.getLogger("aiforge.voice.intellij_edit")

DEFAULT_BACKEND_URL = os.getenv("AIFORGE_BACKEND_URL", "http://127.0.0.1:8081").rstrip("/")
DEFAULT_COMPANION_URL = os.getenv("AIFORGE_COMPANION_URL", "http://127.0.0.1:38476").rstrip("/")
DEFAULT_INTELLIJ_DIRECT_URL = "http://127.0.0.1:8765"

from dataclasses import asdict, dataclass

@dataclass
class StagedEditEntry:
    prepared_edit_id: str
    session_id: str
    user_id: str
    prep_user_turn: int
    project_id: Any
    project_name: Optional[str]
    relative_file_path: str
    file_name: Optional[str]
    original_content: str
    corrected_content: str
    expected_current_hash: str
    modification_stamp: Optional[int]
    request: str
    diff_summary: str
    created_at: float
    status: str = "pending_approval"  # "pending_approval", "applying", "applied", "cancelled"


_staged_edits_lock = threading.RLock()
# Mapping: prepared_edit_id -> StagedEditEntry
_staged_edits: dict[str, StagedEditEntry] = {}


def extract_user_id_from_jwt(jwt_token: Optional[str]) -> str:
    """Extract authenticated user identity (sub, email, or hash) from JWT."""
    if not jwt_token:
        return "anonymous"
    token_str = str(jwt_token).strip()
    if token_str.startswith("Bearer "):
        token_str = token_str[7:].strip()
    parts = token_str.split(".")
    if len(parts) >= 2:
        try:
            import base64
            payload_b64 = parts[1]
            padding = len(payload_b64) % 4
            if padding:
                payload_b64 += "=" * (4 - padding)
            payload_bytes = base64.urlsafe_b64decode(payload_b64)
            payload = json.loads(payload_bytes.decode("utf-8"))
            if isinstance(payload, dict):
                user_id = payload.get("sub") or payload.get("email") or payload.get("userId")
                if user_id:
                    return str(user_id).strip()
        except Exception:
            pass
    import hashlib
    return hashlib.sha256(token_str.encode("utf-8")).hexdigest()[:16]


def cleanup_expired_staged_edits(ttl_seconds: float = 300.0) -> int:
    """Purge expired staged edits from memory (thread-safe)."""
    now = time.time()
    with _staged_edits_lock:
        expired_keys = [
            k for k, v in _staged_edits.items()
            if (now - v.created_at) > ttl_seconds
        ]
        for k in expired_keys:
            del _staged_edits[k]
        return len(expired_keys)


def _entry_to_dict(entry: StagedEditEntry) -> dict[str, Any]:
    d = asdict(entry)
    d["projectId"] = entry.project_id
    d["projectName"] = entry.project_name
    d["relativeFilePath"] = entry.relative_file_path
    d["fileName"] = entry.file_name
    d["originalContent"] = entry.original_content
    d["correctedContent"] = entry.corrected_content
    d["expectedCurrentHash"] = entry.expected_current_hash
    d["modificationStamp"] = entry.modification_stamp
    d["diffSummary"] = entry.diff_summary
    d["preparedEditId"] = entry.prepared_edit_id
    d["sessionId"] = entry.session_id
    d["userId"] = entry.user_id
    d["user_turn"] = entry.prep_user_turn
    return d


def get_staged_edit(
    prepared_edit_id: str,
    session_id: Optional[str] = None
) -> Optional[dict[str, Any]]:
    """Retrieve staged edit matching prepared_edit_id and optional session_id."""
    if not prepared_edit_id:
        return None
    with _staged_edits_lock:
        cleanup_expired_staged_edits()
        entry = _staged_edits.get(prepared_edit_id)
        if not entry:
            return None
        if session_id and entry.session_id != session_id:
            return None
        return _entry_to_dict(entry)


def set_active_staged_edit(edit_data: dict[str, Any]) -> None:
    """Store staged edit in memory with session and user isolation."""
    prepared_edit_id = str(edit_data.get("preparedEditId", "")).strip()
    if not prepared_edit_id:
        return
    session_id = str(edit_data.get("sessionId") or edit_data.get("session_id") or "default_session").strip()
    user_id = str(edit_data.get("userId") or edit_data.get("user_id") or "anonymous").strip()
    prep_turn = int(edit_data.get("prep_user_turn") or edit_data.get("user_turn") or 1)

    entry = StagedEditEntry(
        prepared_edit_id=prepared_edit_id,
        session_id=session_id,
        user_id=user_id,
        prep_user_turn=prep_turn,
        project_id=edit_data.get("projectId"),
        project_name=edit_data.get("projectName"),
        relative_file_path=edit_data.get("relativeFilePath", ""),
        file_name=edit_data.get("fileName"),
        original_content=edit_data.get("originalContent", ""),
        corrected_content=edit_data.get("correctedContent", ""),
        expected_current_hash=edit_data.get("expectedCurrentHash", ""),
        modification_stamp=edit_data.get("modificationStamp"),
        request=edit_data.get("request", ""),
        diff_summary=edit_data.get("diffSummary", ""),
        created_at=float(edit_data.get("created_at") or edit_data.get("timestamp") or time.time()),
        status=edit_data.get("status", "pending_approval")
    )
    with _staged_edits_lock:
        _staged_edits[prepared_edit_id] = entry


def clear_active_staged_edit(
    prepared_edit_id: Optional[str] = None,
    session_id: Optional[str] = None
) -> None:
    """Clear staged edit. If prepared_edit_id is provided, clears only that edit."""
    with _staged_edits_lock:
        if prepared_edit_id:
            entry = _staged_edits.get(prepared_edit_id)
            if entry:
                if not session_id or entry.session_id == session_id:
                    del _staged_edits[prepared_edit_id]
        else:
            if session_id:
                keys_to_del = [k for k, v in _staged_edits.items() if v.session_id == session_id]
                for k in keys_to_del:
                    del _staged_edits[k]
            else:
                _staged_edits.clear()


def get_active_staged_edit(
    prepared_edit_id: Optional[str] = None,
    session_id: Optional[str] = None
) -> Optional[dict[str, Any]]:
    """Retrieve staged edit (for tests and callers)."""
    with _staged_edits_lock:
        if prepared_edit_id:
            entry = _staged_edits.get(prepared_edit_id)
            if entry and (not session_id or entry.session_id == session_id):
                return _entry_to_dict(entry)
            return None
        if session_id:
            for entry in reversed(list(_staged_edits.values())):
                if entry.session_id == session_id and entry.status == "pending_approval":
                    return _entry_to_dict(entry)
            return None
        for entry in reversed(list(_staged_edits.values())):
            if entry.status == "pending_approval":
                return _entry_to_dict(entry)
        return None


def read_local_intellij_token() -> Optional[str]:
    """Read local IntelliJ connector token from ~/.aiforge/context-token.txt."""
    token_path = os.path.join(
        os.path.expanduser("~"),
        ".aiforge",
        "context-token.txt"
    )
    if not os.path.exists(token_path):
        return None
    try:
        with open(token_path, "r", encoding="utf-8") as f:
            token = f.read().strip()
            return token if token else None
    except Exception:
        return None


def fetch_intellij_context(
    companion_url: str = DEFAULT_COMPANION_URL,
    direct_url: str = DEFAULT_INTELLIJ_DIRECT_URL,
    timeout: float = 4.0
) -> dict[str, Any]:
    """Obtain active IntelliJ context from Desktop Companion relay or direct IntelliJ plugin.

    Fails closed if IntelliJ is unreachable or no file is active.
    """
    # 1. Try Desktop Companion relay first
    try:
        req = urllib.request.Request(
            f"{companion_url}/intellij/context",
            headers={"Accept": "application/json"},
            method="GET"
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status == 200:
                data = json.loads(resp.read().decode("utf-8"))
                if isinstance(data, dict) and data.get("ok"):
                    return data
                if isinstance(data, dict) and data.get("error"):
                    return {"ok": False, "status": "no_active_file", "error": data.get("error")}
    except Exception as comp_err:
        logger.debug("Desktop Companion context relay failed: %s; trying direct plugin.", comp_err)

    # 2. Fallback to direct IntelliJ plugin
    token = read_local_intellij_token()
    if not token:
        return {
            "ok": False,
            "status": "intellij_unavailable",
            "error": "IntelliJ connector token not available. Ensure IntelliJ is running with AIForge plugin."
        }

    try:
        req = urllib.request.Request(
            f"{direct_url}/context",
            headers={
                "Authorization": f"Bearer {token}",
                "Accept": "application/json"
            },
            method="GET"
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            if isinstance(data, dict):
                return data
            return {"ok": False, "status": "malformed_response", "error": "Invalid response from IntelliJ."}
    except urllib.error.HTTPError as http_err:
        if http_err.code == 404:
            return {"ok": False, "status": "no_active_file", "error": "No active editor file found in IntelliJ."}
        return {"ok": False, "status": "intellij_unavailable", "error": f"IntelliJ returned HTTP {http_err.code}."}
    except Exception as exc:
        return {"ok": False, "status": "intellij_unavailable", "error": f"Failed to connect to IntelliJ: {exc}"}


def resolve_project_for_context(
    context: dict[str, Any],
    backend_url: str = DEFAULT_BACKEND_URL,
    jwt_token: Optional[str] = None,
    timeout: float = 5.0
) -> dict[str, Any]:
    """Resolve backend projectId for the IntelliJ project identity and verify user ownership."""
    if not jwt_token:
        jwt_token = os.environ.get("AIFORGE_JWT", "")

    if not jwt_token:
        return {
            "ok": False,
            "status": "unauthorized",
            "error": "Authentication token (JWT) is missing."
        }

    project_root = context.get("projectRoot", "")
    project_name = context.get("projectName", "")

    # Try resolving via backend resolve-by-path endpoint if available
    if project_root:
        try:
            encoded_path = urllib.parse.quote(project_root)
            req = urllib.request.Request(
                f"{backend_url}/api/v1/projects/resolve-by-path?path={encoded_path}",
                headers={
                    "Authorization": f"Bearer {jwt_token}",
                    "Accept": "application/json"
                },
                method="GET"
            )
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                if resp.status == 200:
                    proj = json.loads(resp.read().decode("utf-8"))
                    if isinstance(proj, dict) and proj.get("id"):
                        return {"ok": True, "projectId": proj["id"], "projectName": proj.get("name")}
        except Exception:
            pass

    # Fallback: List user's registered projects
    try:
        req = urllib.request.Request(
            f"{backend_url}/api/v1/projects",
            headers={
                "Authorization": f"Bearer {jwt_token}",
                "Accept": "application/json"
            },
            method="GET"
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            projects = json.loads(resp.read().decode("utf-8"))
            if not isinstance(projects, list):
                return {"ok": False, "status": "project_not_found", "error": "Backend returned invalid project list."}

            normalized_root = os.path.normcase(os.path.normpath(project_root)) if project_root else ""

            # Check exact or normalized path match
            for p in projects:
                p_path = p.get("projectPath")
                if p_path and os.path.normcase(os.path.normpath(p_path)) == normalized_root:
                    return {"ok": True, "projectId": p["id"], "projectName": p.get("name")}

            # Check project name match
            if project_name:
                for p in projects:
                    if str(p.get("name", "")).strip().lower() == project_name.strip().lower():
                        return {"ok": True, "projectId": p["id"], "projectName": p.get("name")}

            return {
                "ok": False,
                "status": "project_not_found",
                "error": f"IntelliJ project '{project_name}' ({project_root}) is not registered in AIForge Studio."
            }

    except Exception as exc:
        return {
            "ok": False,
            "status": "project_resolution_failed",
            "error": f"Failed to resolve project from backend: {exc}"
        }


def generate_diff_summary(original: str, corrected: str, max_lines: int = 10) -> str:
    """Generate a concise textual diff summary suitable for voice feedback and logging."""
    orig_lines = (original or "").splitlines()
    corr_lines = (corrected or "").splitlines()
    diff = list(difflib.unified_diff(orig_lines, corr_lines, lineterm=""))
    added = sum(1 for line in diff if line.startswith("+") and not line.startswith("+++"))
    removed = sum(1 for line in diff if line.startswith("-") and not line.startswith("---"))
    summary = f"{added} lines added, {removed} lines removed."
    return summary


def notify_companion_stage_edit(
    staged_payload: dict[str, Any],
    companion_url: str = DEFAULT_COMPANION_URL
) -> None:
    """Notify Desktop Companion of staged edit so active ChatBox frontend displays diff preview."""
    try:
        req = urllib.request.Request(
            f"{companion_url}/prepared-edit/stage",
            data=json.dumps(staged_payload).encode("utf-8"),
            headers={
                "Content-Type": "application/json",
                "Accept": "application/json"
            },
            method="POST"
        )
        with urllib.request.urlopen(req, timeout=2.0) as resp:
            pass
    except Exception as exc:
        logger.debug("Failed to notify Desktop Companion of staged edit: %s", exc)


def notify_companion_clear_edit(
    prepared_edit_id: Optional[str] = None,
    companion_url: str = DEFAULT_COMPANION_URL,
    session_id: Optional[str] = None
) -> None:
    """Notify Desktop Companion to clear staged edit."""
    try:
        body: dict[str, Any] = {}
        if prepared_edit_id:
            body["preparedEditId"] = prepared_edit_id
        if session_id:
            body["sessionId"] = session_id
        req = urllib.request.Request(
            f"{companion_url}/prepared-edit/clear",
            data=json.dumps(body).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST"
        )
        with urllib.request.urlopen(req, timeout=2.0) as resp:
            pass
    except Exception as exc:
        logger.debug("Failed to notify Desktop Companion to clear edit: %s", exc)


def prepare_intellij_code_edit(
    request: str,
    target_file: Optional[str] = None,
    backend_url: str = DEFAULT_BACKEND_URL,
    companion_url: str = DEFAULT_COMPANION_URL,
    direct_url: str = DEFAULT_INTELLIJ_DIRECT_URL,
    jwt_token: Optional[str] = None,
    timeout: float = 15.0,
    session_id: Optional[str] = None,
    user_turn: Optional[int] = None,
) -> dict[str, Any]:
    """Prepare an IntelliJ code edit proposal without modifying any files.

    Performs complete fail-closed validation:
    - Verifies IntelliJ is reachable.
    - Verifies an active editor file is open.
    - Verifies the editor does NOT have unsaved dirty modifications.
    - If target_file is requested, verifies it matches the active file.
    - Resolves authenticated project ownership.
    - Calls backend POST /api/v1/code-agent/prepare-edit to generate diff.
    - Stages edit proposal for explicit user review and confirmation.
    """
    request_str = str(request or "").strip()
    if not request_str:
        return {
            "ok": False,
            "status": "invalid_request",
            "message": "Please specify what change you would like to make to the code."
        }

    # 1. Obtain live IntelliJ context
    context = fetch_intellij_context(companion_url=companion_url, direct_url=direct_url)
    if not context.get("ok"):
        status = context.get("status", "intellij_unavailable")
        if status == "no_active_file":
            return {
                "ok": False,
                "status": "no_active_file",
                "message": "No active file is currently open in IntelliJ. Please open the file you want to edit."
            }
        return {
            "ok": False,
            "status": "intellij_unavailable",
            "message": "IntelliJ IDEA is not reachable. Please ensure IntelliJ is running with the AIForge connector plugin."
        }

    rel_file = context.get("relativeFilePath") or context.get("filePath")
    if not rel_file:
        return {
            "ok": False,
            "status": "no_active_file",
            "message": "No active file found in IntelliJ editor."
        }

    # 2. Reject if editor has unsaved dirty changes
    if context.get("isModified") is True:
        return {
            "ok": False,
            "status": "editor_dirty",
            "file": rel_file,
            "message": (
                f"Cannot prepare AI edit: The active file in IntelliJ ('{rel_file}') has unsaved modifications. "
                "Please save or revert your changes in IntelliJ before generating an edit."
            )
        }

    # 3. File identity check if target_file was specified
    if target_file and str(target_file).strip():
        req_base = os.path.basename(str(target_file).strip()).lower()
        active_base = os.path.basename(rel_file).lower()
        if req_base != active_base and str(target_file).strip().lower() not in rel_file.lower():
            return {
                "ok": False,
                "status": "file_mismatch",
                "active_file": rel_file,
                "requested_file": target_file,
                "message": (
                    f"The active file in IntelliJ is '{rel_file}', but you asked for '{target_file}'. "
                    f"Please switch to '{target_file}' in IntelliJ or specify '{active_base}'."
                )
            }

    # 4. Resolve authenticated project ID
    if not jwt_token:
        jwt_token = os.environ.get("AIFORGE_JWT", "")

    proj_res = resolve_project_for_context(context, backend_url=backend_url, jwt_token=jwt_token)
    if not proj_res.get("ok"):
        return {
            "ok": False,
            "status": proj_res.get("status", "project_not_found"),
            "message": (
                f"Cannot edit code: IntelliJ project '{context.get('projectName')}' is not registered "
                "or not accessible in your AIForge Studio account."
            )
        }

    project_id = proj_res["projectId"]
    content_hash = context.get("contentHash")
    mod_stamp = context.get("modificationStamp")

    # 5. Call backend prepare-edit endpoint
    prepare_payload = {
        "projectId": project_id,
        "relativeFilePath": rel_file,
        "request": request_str,
        "expectedCurrentHash": content_hash
    }

    try:
        req = urllib.request.Request(
            f"{backend_url}/api/v1/code-agent/prepare-edit",
            data=json.dumps(prepare_payload).encode("utf-8"),
            headers={
                "Authorization": f"Bearer {jwt_token}",
                "Content-Type": "application/json",
                "Accept": "application/json"
            },
            method="POST"
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status != 200:
                return {
                    "ok": False,
                    "status": "prepare_failed",
                    "message": f"Backend prepare-edit failed with HTTP {resp.status}."
                }
            plan = json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as http_err:
        err_msg = ""
        try:
            err_data = json.loads(http_err.read().decode("utf-8"))
            err_msg = err_data.get("message") or err_data.get("error") or ""
        except Exception:
            pass
        if http_err.code == 409:
            return {
                "ok": False,
                "status": "hash_conflict",
                "message": "File content on disk changed during preparation. Please retry with the latest file content."
            }
        return {
            "ok": False,
            "status": "prepare_failed",
            "message": f"Code Agent could not prepare edit: {err_msg or http_err.reason}"
        }
    except Exception as exc:
        return {
            "ok": False,
            "status": "prepare_failed",
            "message": f"Could not connect to Code Agent service: {exc}"
        }

    prepared_edit_id = plan.get("preparedEditId")
    if not prepared_edit_id:
        return {
            "ok": False,
            "status": "invalid_plan",
            "message": "Backend did not return a valid prepared edit ID."
        }

    orig_content = plan.get("originalContent", "")
    corr_content = plan.get("correctedContent", "")
    diff_summary = generate_diff_summary(orig_content, corr_content)

    # 6. Stage the prepared edit locally with session and user isolation
    user_id = extract_user_id_from_jwt(jwt_token)
    staged_session_id = str(session_id or "default_session").strip()
    staged_user_turn = int(user_turn if user_turn is not None else 1)

    staged_data = {
        "projectId": project_id,
        "projectName": context.get("projectName"),
        "relativeFilePath": rel_file,
        "fileName": context.get("fileName"),
        "originalContent": orig_content,
        "correctedContent": corr_content,
        "preparedEditId": prepared_edit_id,
        "expectedCurrentHash": content_hash,
        "modificationStamp": mod_stamp,
        "request": request_str,
        "diffSummary": diff_summary,
        "sessionId": staged_session_id,
        "userId": user_id,
        "prep_user_turn": staged_user_turn,
        "timestamp": time.time(),
        "status": "pending_approval"
    }

    set_active_staged_edit(staged_data)
    notify_companion_stage_edit(staged_data, companion_url=companion_url)

    file_display = context.get("fileName") or rel_file
    voice_feedback = (
        f"I prepared an edit for {file_display}: {diff_summary}. "
        "Please review the changes and tell me if you would like to apply them."
    )

    return {
        "ok": True,
        "status": "edit_prepared",
        "prepared_edit_id": prepared_edit_id,
        "file": rel_file,
        "diff_summary": diff_summary,
        "message": voice_feedback
    }


def apply_staged_intellij_edit(
    action: str,
    prepared_edit_id: Optional[str] = None,
    backend_url: str = DEFAULT_BACKEND_URL,
    companion_url: str = DEFAULT_COMPANION_URL,
    direct_url: str = DEFAULT_INTELLIJ_DIRECT_URL,
    jwt_token: Optional[str] = None,
    timeout: float = 15.0,
    session_id: Optional[str] = None,
    user_turn: Optional[int] = None,
) -> dict[str, Any]:
    """Apply or cancel the staged IntelliJ code edit upon explicit user confirmation.

    Security & Safety Guarantees:
    - prepared_edit_id is MANDATORY and nonblank; no fallback to singleton/active slot.
    - Scoped by session_id and authenticated user; cross-session approval is rejected.
    - User-turn state machine: approval must originate from a distinct subsequent user turn.
    - One-time consumption: concurrent calls on the same edit fail closed.
    - User cancellation immediately clears this staged edit; ZERO files modified.
    - On approval ("apply"), calls authoritative backend apply-prepared-edit.
    - Bound to exact snapshot expectedCurrentHash.
    - On backend write success, invokes Desktop Companion relay POST /intellij/sync.
    - If synchronization fails, NEVER retries backend write; reports sync failure.
    - ZERO direct filesystem writes from Python.
    """
    normalized_action = str(action or "").strip().lower()

    if normalized_action not in ("cancel", "reject", "abort", "no", "dismiss") and normalized_action not in ("apply", "confirm", "yes", "proceed", "save"):
        return {
            "ok": False,
            "status": "unclear_action",
            "message": f"Action '{action}' is unrecognized. Say 'apply' to proceed or 'cancel' to discard."
        }

    clean_edit_id = str(prepared_edit_id or "").strip()
    if not clean_edit_id:
        return {
            "ok": False,
            "status": "missing_edit_id",
            "message": "prepared_edit_id is mandatory and cannot be empty."
        }

    effective_session = str(session_id or "default_session").strip()
    current_user_id = extract_user_id_from_jwt(jwt_token)

    with _staged_edits_lock:
        cleanup_expired_staged_edits()
        staged_entry = _staged_edits.get(clean_edit_id)
        if not staged_entry:
            return {
                "ok": False,
                "status": "no_staged_edit",
                "message": f"Prepared edit '{clean_edit_id}' was not found, has expired, or was already consumed."
            }

        # Cross-session isolation check
        if staged_entry.session_id != effective_session:
            return {
                "ok": False,
                "status": "session_mismatch",
                "message": f"Prepared edit '{clean_edit_id}' does not belong to session '{effective_session}'."
            }

        # User identity isolation check
        if current_user_id and staged_entry.user_id and staged_entry.user_id != "anonymous" and current_user_id != "anonymous":
            if staged_entry.user_id != current_user_id:
                return {
                    "ok": False,
                    "status": "user_mismatch",
                    "message": "Prepared edit does not belong to the current authenticated user."
                }

        # User-turn separation check (Distinct subsequent turn required)
        if user_turn is not None and user_turn <= staged_entry.prep_user_turn:
            return {
                "ok": False,
                "status": "same_turn_approval_rejected",
                "message": "Approval rejected: cannot confirm in the same user turn as preparation. A separate subsequent user turn is required."
            }

        # One-time consumption check
        if staged_entry.status != "pending_approval":
            return {
                "ok": False,
                "status": "already_consumed",
                "message": f"Prepared edit '{clean_edit_id}' has already been {staged_entry.status}."
            }

        # If cancel:
        if normalized_action in ("cancel", "reject", "abort", "no", "dismiss"):
            staged_entry.status = "cancelled"
            del _staged_edits[clean_edit_id]
            notify_companion_clear_edit(clean_edit_id, companion_url=companion_url, session_id=effective_session)
            return {
                "ok": True,
                "status": "edit_cancelled",
                "message": f"The prepared code edit '{clean_edit_id}' was cancelled. No files were modified."
            }

        # Transition to applying atomically (fences out concurrent confirmation)
        staged_entry.status = "applying"
        project_id = staged_entry.project_id
        staged_rel_file = staged_entry.relative_file_path
        expected_hash = staged_entry.expected_current_hash
        mod_stamp = staged_entry.modification_stamp
        user_req = staged_entry.request
        file_display = staged_entry.file_name or staged_rel_file

    if not jwt_token:
        jwt_token = os.environ.get("AIFORGE_JWT", "")

    # 1. Authoritative Backend Guarded Write
    apply_payload = {
        "projectId": project_id,
        "preparedEditId": clean_edit_id,
        "request": user_req,
        "expectedCurrentHash": expected_hash
    }

    try:
        req = urllib.request.Request(
            f"{backend_url}/api/v1/code-agent/apply-prepared-edit",
            data=json.dumps(apply_payload).encode("utf-8"),
            headers={
                "Authorization": f"Bearer {jwt_token}",
                "Content-Type": "application/json",
                "Accept": "application/json"
            },
            method="POST"
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status != 200:
                with _staged_edits_lock:
                    if clean_edit_id in _staged_edits:
                        del _staged_edits[clean_edit_id]
                notify_companion_clear_edit(clean_edit_id, companion_url=companion_url, session_id=effective_session)
                return {
                    "ok": False,
                    "status": "backend_write_failed",
                    "message": f"Backend returned HTTP {resp.status} during file write."
                }
            apply_result = json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as http_err:
        with _staged_edits_lock:
            if clean_edit_id in _staged_edits:
                del _staged_edits[clean_edit_id]
        notify_companion_clear_edit(clean_edit_id, companion_url=companion_url, session_id=effective_session)
        err_msg = ""
        try:
            err_data = json.loads(http_err.read().decode("utf-8"))
            err_msg = err_data.get("message") or err_data.get("error") or ""
        except Exception:
            pass
        return {
            "ok": False,
            "status": "backend_write_failed",
            "message": f"Backend write failed: {err_msg or http_err.reason}"
        }
    except Exception as exc:
        with _staged_edits_lock:
            if clean_edit_id in _staged_edits:
                del _staged_edits[clean_edit_id]
        notify_companion_clear_edit(clean_edit_id, companion_url=companion_url, session_id=effective_session)
        return {
            "ok": False,
            "status": "backend_write_failed",
            "message": f"Could not connect to backend to apply edit: {exc}"
        }

    applied_content_hash = apply_result.get("appliedContentHash")
    if not applied_content_hash:
        with _staged_edits_lock:
            if clean_edit_id in _staged_edits:
                del _staged_edits[clean_edit_id]
        notify_companion_clear_edit(clean_edit_id, companion_url=companion_url, session_id=effective_session)
        return {
            "ok": False,
            "status": "backend_write_failed",
            "message": "Backend write succeeded but did not return appliedContentHash."
        }

    # 2. Synchronize IntelliJ Editor
    sync_payload = {
        "relativeFilePath": staged_rel_file,
        "appliedContentHash": applied_content_hash,
        "expectedBaseHash": expected_hash,
        "expectedModificationStamp": mod_stamp
    }

    sync_succeeded = False
    sync_error_msg = ""

    # Attempt sync via Desktop Companion relay
    try:
        sync_req = urllib.request.Request(
            f"{companion_url}/intellij/sync",
            data=json.dumps(sync_payload).encode("utf-8"),
            headers={
                "Content-Type": "application/json",
                "Accept": "application/json"
            },
            method="POST"
        )
        with urllib.request.urlopen(sync_req, timeout=5.0) as sync_resp:
            sync_data = json.loads(sync_resp.read().decode("utf-8"))
            if sync_data.get("ok") and sync_data.get("synchronized"):
                sync_succeeded = True
            else:
                sync_error_msg = sync_data.get("error") or "Synchronization rejected by IntelliJ."
    except Exception as sync_exc:
        sync_error_msg = str(sync_exc)

    # If Companion relay was unavailable, try direct plugin sync
    if not sync_succeeded and "refused" in sync_error_msg.lower():
        token = read_local_intellij_token()
        if token:
            try:
                direct_sync_req = urllib.request.Request(
                    f"{direct_url}/edit",
                    data=json.dumps(sync_payload).encode("utf-8"),
                    headers={
                        "Authorization": f"Bearer {token}",
                        "Content-Type": "application/json",
                        "Accept": "application/json"
                    },
                    method="POST"
                )
                with urllib.request.urlopen(direct_sync_req, timeout=5.0) as direct_resp:
                    direct_data = json.loads(direct_resp.read().decode("utf-8"))
                    if direct_data.get("ok") and direct_data.get("synchronized"):
                        sync_succeeded = True
                        sync_error_msg = ""
            except Exception:
                pass

    # Clear staged edit regardless of sync outcome to prevent double-apply
    with _staged_edits_lock:
        if clean_edit_id in _staged_edits:
            staged_entry = _staged_edits[clean_edit_id]
            staged_entry.status = "applied"
            del _staged_edits[clean_edit_id]
    notify_companion_clear_edit(clean_edit_id, companion_url=companion_url, session_id=effective_session)

    file_display = file_display or staged_rel_file

    if not sync_succeeded:
        # Changes are durable on disk in backend; report sync failure; DO NOT retry backend write
        return {
            "ok": False,
            "status": "sync_failed",
            "file": staged_rel_file,
            "appliedContentHash": applied_content_hash,
            "backupId": apply_result.get("backupId"),
            "message": (
                f"Changes to {file_display} were saved to disk, but IntelliJ could not reload the document: "
                f"{sync_error_msg}. Please reload or reopen the file in IntelliJ."
            )
        }

    return {
        "ok": True,
        "status": "edit_applied_and_synchronized",
        "file": staged_rel_file,
        "appliedContentHash": applied_content_hash,
        "backupId": apply_result.get("backupId"),
        "message": f"Changes to {file_display} were successfully applied and synchronized in IntelliJ."
    }


def open_intellij_file(
    file_path: str,
    *,
    line_number: Optional[int] = None,
    expected_project_root: Optional[str] = None,
    companion_url: Optional[str] = None,
    direct_url: Optional[str] = None,
    timeout: float = 3.0,
) -> dict[str, Any]:
    """Open an already-discovered file in IntelliJ (read-only navigation, never edits)."""
    clean_path = str(file_path or "").strip()
    if not clean_path:
        return {"ok": False, "status": "invalid_path", "message": "file_path is required."}

    ctx = fetch_intellij_context(companion_url=companion_url, direct_url=direct_url, timeout=min(timeout, 2.0))
    if not isinstance(ctx, dict) or not ctx.get("ok"):
        return {
            "ok": False,
            "status": "ide_disconnected",
            "message": "IntelliJ bridge is disconnected; file search results remain available without IDE navigation.",
        }

    if expected_project_root:
        active_root = str(ctx.get("projectRoot") or ctx.get("project_root") or "").strip()
        if active_root:
            norm_expected = os.path.normcase(os.path.realpath(expected_project_root))
            norm_active = os.path.normcase(os.path.realpath(active_root))
            if norm_expected != norm_active:
                return {
                    "ok": False,
                    "status": "stale_project_context",
                    "message": "Active IntelliJ project root does not match the authorized AIForge project.",
                }

    payload: dict[str, Any] = {"filePath": clean_path}
    if line_number is not None and int(line_number) > 0:
        payload["line"] = int(line_number)

    base_direct = str(direct_url or os.environ.get("AIFORGE_INTELLIJ_DIRECT_URL") or DEFAULT_INTELLIJ_DIRECT_URL).strip().rstrip("/")
    token = read_local_intellij_token()
    headers = {"Content-Type": "application/json", "Accept": "application/json"}
    if token:
        headers["X-AIForge-Token"] = token

    req = urllib.request.Request(
        f"{base_direct}/open",
        data=json.dumps(payload).encode("utf-8"),
        headers=headers,
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            parsed = json.loads(raw) if raw else {}
            if isinstance(parsed, dict) and parsed.get("ok", True):
                return {
                    "ok": True,
                    "status": "opened_in_intellij",
                    "filePath": clean_path,
                    "line": payload.get("line"),
                    "openedDocument": parsed.get("filePath") or parsed.get("activeFile") or clean_path,
                }
            return {
                "ok": False,
                "status": str((parsed or {}).get("status") or "ide_open_failed"),
                "message": str((parsed or {}).get("error") or (parsed or {}).get("message") or "IntelliJ rejected open request."),
            }
    except Exception as exc:
        return {
            "ok": False,
            "status": "ide_disconnected",
            "message": f"Could not open file in IntelliJ: {type(exc).__name__}",
        }
