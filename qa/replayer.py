"""Semantic flow replayer and automated spatial UI inspector for PicoCU.

Strictly supports the ``pico-qa`` flow JSON v1 contract (as well as compatible
camelCase aliases):

Top-level flow fields:
  - ``schema_version`` (or ``version``): int/str ``1`` / ``"1.0"``
  - ``name`` (str)
  - ``description`` (optional str)
  - ``package`` (optional str)
  - ``defaults`` (optional ``{timeout_ms, density, min_touch_dp, display_id}``)
  - ``steps`` (non-empty list)

Selector fields are evaluated by the device as logical AND (all specified fields
must match the same node).

Supported actions:
  - ``launch``: ``{package, activity?, clear_task?}`` -> ``POST /v1/launch``
  - ``click``: ``{selector, timeout_ms?, optional?, display_id?}``
  - ``type``: ``{selector?, text, clear?, submit?, timeout_ms?}``
  - ``scroll``: ``{selector?, direction: "forward"|"backward", timeout_ms?, display_id?}``
  - ``gesture``: ``{kind: "tap"|"double_tap"|"long_press"|"swipe"|"pinch", x?, y?, rel_x?, rel_y?, x2?, y2?, rel_x2?, rel_y2?, duration_ms?, display_id?}``
  - ``global``: ``{name: "back"|"home"|"recents"|"notifications"|"quick_settings"}``
  - ``wait``: ``{selector, gone?: false, timeout_ms?}``
  - ``wait_stable``: ``{stable_ms?: 400, timeout_ms?: 5000, poll_ms?: 100, window_id?, pkg?, all?, include_tree?, format?}``
  - ``sleep``: ``{ms}``
  - ``assert_exists``: ``{selector, timeout_ms?}``
  - ``assert_gone``: ``{selector, timeout_ms?}``
  - ``snapshot``: ``{name, audit?: true, mode?: "auto"|"window"|"display", pkg?, display_id?}``

Each step supports optional ``id`` and ``optional`` (when ``optional: true``,
failure is recorded as ``skipped`` with warning and never aborts the run).
"""

from __future__ import annotations

import base64
import datetime
import hashlib
import re
import time
import uuid
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from qa.auditor import AuditConfig, LayoutAuditor
from qa.client import PicoClient, PicoQAError, sanitize_url


ALLOWED_IMAGE_MIMES = frozenset({"image/png", "image/jpeg", "image/webp"})
INTERNAL_RESOLVE_MAX_NODES = 1200
_ASCII_SAFE_SLUG_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
_PASSWORD_HINT_RE = re.compile(r"(?i)(pass(word|wd|code)?|pwd|secret|token|otp|pin|cvv)")

KNOWN_GLOBAL_ACTIONS = {
    "back",
    "home",
    "recents",
    "notifications",
    "quick_settings",
    "take_screenshot",
    "dismiss_notification_shade",
}


def validate_flow(flow: Any) -> Dict[str, Any]:
    """Validate flow JSON schema version and non-empty steps list."""
    if not isinstance(flow, dict):
        raise PicoQAError("Flow definition must be a JSON object")

    has_schema_ver = "schema_version" in flow and flow["schema_version"] is not None
    has_ver = "version" in flow and flow["version"] is not None
    if not has_schema_ver and not has_ver:
        raise PicoQAError("Flow JSON requires 'schema_version' (or 'version') set to 1")

    raw_ver = flow["schema_version"] if has_schema_ver else flow["version"]
    if isinstance(raw_ver, bool):
        raise PicoQAError(f"Invalid flow version: {raw_ver!r}")
    if isinstance(raw_ver, int):
        valid_ver = raw_ver == 1
    elif isinstance(raw_ver, str):
        valid_ver = raw_ver.strip() in ("1", "1.0")
    else:
        valid_ver = False

    if not valid_ver:
        raise PicoQAError(f"Unsupported flow version: {raw_ver!r} (expected 1 or '1.0')")

    steps = flow.get("steps")
    if not isinstance(steps, list) or len(steps) == 0:
        raise PicoQAError("Flow JSON must contain a non-empty 'steps' list")

    for idx, st in enumerate(steps, start=1):
        if not isinstance(st, dict):
            raise PicoQAError(f"Flow step #{idx} must be a JSON object")
        act = st.get("action")
        if not isinstance(act, str) or not act.strip():
            raise PicoQAError(f"Flow step #{idx} is missing a non-empty 'action' string")

    return flow


def normalize_selector(raw: Optional[Dict[str, Any]]) -> Optional[Dict[str, Any]]:
    """Build a PicoCU ``NodeQuery`` dict from a v1 selector (excluding rel_x/rel_y).

    Recognizes v1 keys (``id``, ``desc``, ``text``, ``contains``, ``ref``, ``pkg``)
    and camelCase/legacy aliases (``viewId``, ``resourceId``, ``contentDesc``,
    ``contentDescription``, ``textContains``, ``descContains``, ``className``,
    ``index``, ``windowId``, ``snapshotId``).
    """
    if not isinstance(raw, dict):
        return None
    query: Dict[str, Any] = {}
    alias_map = (
        ("id", "viewId"),
        ("viewId", "viewId"),
        ("resourceId", "viewId"),
        ("desc", "desc"),
        ("contentDesc", "desc"),
        ("contentDescription", "desc"),
        ("text", "text"),
        ("contains", "textContains"),
        ("textContains", "textContains"),
        ("descContains", "descContains"),
        ("ref", "ref"),
        ("snapshotId", "snapshotId"),
        ("snapshot_id", "snapshotId"),
        ("pkg", "pkg"),
        ("packageName", "pkg"),
        ("windowId", "windowId"),
        ("window", "windowId"),
        ("className", "className"),
        ("cls", "className"),
        ("index", "index"),
    )
    for src_key, dst_key in alias_map:
        val = raw.get(src_key)
        if val is not None and val != "":
            if dst_key not in query:
                query[dst_key] = val

    # If selector only contains 'pkg'/'windowId' and relative coords, treat it as relative-only
    semantic_keys = ("viewId", "desc", "text", "textContains", "descContains", "ref", "className")
    has_semantic = any(k in query for k in semantic_keys)
    has_rel = ("rel_x" in raw and "rel_y" in raw) or ("rx" in raw and "ry" in raw)
    if has_rel and not has_semantic:
        return None

    return query or None


def extract_relative_coords(
    step: Dict[str, Any],
    selector: Optional[Dict[str, Any]] = None,
) -> Optional[Dict[str, Any]]:
    """Extract window-relative coordinates from ``selector.rel_x/rel_y`` or ``step.fallbackRelative``."""
    if isinstance(selector, dict):
        rx = selector.get("rel_x") if selector.get("rel_x") is not None else selector.get("rx")
        ry = selector.get("rel_y") if selector.get("rel_y") is not None else selector.get("ry")
        if rx is not None and ry is not None:
            return {
                "rel_x": float(rx),
                "rel_y": float(ry),
                "pkg": selector.get("pkg") or selector.get("packageName"),
                "windowId": selector.get("windowId") if selector.get("windowId") is not None else selector.get("window"),
            }

    fb = step.get("fallbackRelative")
    if isinstance(fb, dict):
        rx = fb.get("rel_x") if fb.get("rel_x") is not None else fb.get("rx")
        ry = fb.get("rel_y") if fb.get("rel_y") is not None else fb.get("ry")
        if rx is not None and ry is not None:
            return {
                "rel_x": float(rx),
                "rel_y": float(ry),
                "pkg": fb.get("pkg"),
                "windowId": fb.get("windowId"),
            }
    return None


def slugify_scene(name: str) -> str:
    """Create a filesystem-safe, collision-resistant scene slug.

    - Pure safe ASCII identifiers (e.g. ``home_screen``, ``01_recommend``) are preserved verbatim.
    - Non-ASCII (including pure Chinese like ``首页``) or names containing stripped punctuation
      retain safe Unicode alphanumeric / ``_`` / ``-`` characters and append an 8-hex-char
      stable SHA-256 suffix to prevent collisions.
    """
    raw = (name or "").strip()
    if not raw:
        digest = hashlib.sha256(b"scene").hexdigest()[:8]
        return f"scene_{digest}"

    if _ASCII_SAFE_SLUG_RE.fullmatch(raw):
        return raw

    digest = hashlib.sha256(raw.encode("utf-8")).hexdigest()[:8]
    # Keep Unicode letters/digits plus '_' and '-'; collapse all other chars into '_'
    safe_chars: List[str] = []
    for ch in raw:
        if ch.isalnum() or ch in ("_", "-"):
            safe_chars.append(ch)
        else:
            safe_chars.append("_")
    cleaned = re.sub(r"_+", "_", "".join(safe_chars)).strip("_-")
    if len(cleaned) > 48:
        cleaned = cleaned[:48].rstrip("_-")
    prefix = cleaned or "scene"
    return f"{prefix}_{digest}"


def _slugify(name: str) -> str:
    return slugify_scene(name)


def _select_window_for_relative(
    windows_resp: Dict[str, Any],
    pkg: Optional[str] = None,
    window_id: Optional[int] = None,
) -> Optional[Dict[str, Any]]:
    """Select target window for relative coordinates.

    When ``window_id`` or ``pkg`` is explicitly requested and not found, returns ``None``
    instead of silently falling back to an unrelated active window.
    """
    wins = windows_resp.get("windows") if isinstance(windows_resp, dict) else None
    if not isinstance(wins, list) or not wins:
        return None

    if window_id is not None:
        for w in wins:
            if isinstance(w, dict) and w.get("id") == window_id:
                if pkg and w.get("packageName") != pkg:
                    return None
                return w
        return None

    if pkg:
        for w in wins:
            if isinstance(w, dict) and w.get("packageName") == pkg and w.get("hasRoot", True):
                return w
        for w in wins:
            if isinstance(w, dict) and w.get("packageName") == pkg:
                return w
        return None

    active_id = windows_resp.get("activeWindowId")
    if active_id is not None:
        for w in wins:
            if isinstance(w, dict) and w.get("id") == active_id:
                return w

    for w in wins:
        if isinstance(w, dict) and w.get("active"):
            return w
    return wins[0] if isinstance(wins[0], dict) else None


def _resolve_relative_xy(
    win: Dict[str, Any],
    rx: float,
    ry: float,
) -> Tuple[float, float, Dict[str, int]]:
    space = win.get("coordinateSpace")
    if space is not None and space != "screen":
        raise PicoQAError(
            f"Target window {win.get('id')} uses {space} coordinates; use a selector with windowId instead of relative coordinates"
        )
    bounds = win.get("bounds") if isinstance(win.get("bounds"), dict) else {}
    left = int(bounds.get("left", 0))
    top = int(bounds.get("top", 0))
    right = int(bounds.get("right", 0))
    bottom = int(bounds.get("bottom", 0))
    width = max(0, right - left)
    height = max(0, bottom - top)
    if width <= 0 or height <= 0:
        raise PicoQAError(f"Target window {win.get('id')} has invalid bounds for relative coordinate resolution")
    clamped_rx = max(0.0, min(1.0, float(rx)))
    clamped_ry = max(0.0, min(1.0, float(ry)))
    x = round(left + clamped_rx * width, 1)
    y = round(top + clamped_ry * height, 1)
    if space is not None:
        # The device treats right and bottom as exclusive for window-bound gestures.
        x, y = min(x, right - 1), min(y, bottom - 1)
    return x, y, {"left": left, "top": top, "right": right, "bottom": bottom}


def _bind_window(payload: Dict[str, Any], win: Optional[Dict[str, Any]]) -> None:
    """Let 0.6.5+ devices recheck the window, and route the gesture to that window's display."""
    if win is not None and win.get("coordinateSpace") is not None:
        payload["windowId"] = win.get("id")
        payload.setdefault("displayId", win.get("displayId", 0))


def _detect_magic_image_mime(data: bytes) -> Optional[str]:
    if not data:
        return None
    if len(data) >= 8 and data[:8] == b"\x89PNG\r\n\x1a\n":
        return "image/png"
    if len(data) >= 3 and data[:3] == b"\xff\xd8\xff":
        return "image/jpeg"
    if len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp"
    return None


def _infer_mime_from_headers_or_bytes(headers: Dict[str, str], data: bytes) -> str:
    """Strictly validate screenshot magic bytes against PNG/JPEG/WebP allowlist."""
    magic_mime = _detect_magic_image_mime(data)
    if magic_mime not in ALLOWED_IMAGE_MIMES:
        ct = (headers.get("content-type") or "").split(";", 1)[0].strip().lower()
        raise PicoQAError(
            f"Rejected screenshot with unsupported or invalid image payload (content-type={ct or 'unknown'})"
        )
    return magic_mime


def _get_timeout_ms(step: Dict[str, Any], default_ms: int) -> int:
    val = step.get("timeout_ms")
    if val is None:
        val = step.get("timeoutMs")
    return int(val) if val is not None else int(default_ms)


def _get_poll_ms(step: Dict[str, Any], default_ms: int = 150) -> int:
    val = step.get("poll_ms")
    if val is None:
        val = step.get("pollMs")
    return int(val) if val is not None else int(default_ms)


def _get_duration_ms(step: Dict[str, Any], default_ms: int) -> int:
    for k in ("duration_ms", "durationMs", "ms"):
        if step.get(k) is not None:
            return int(step[k])
    return int(default_ms)


def _get_display_id(step: Dict[str, Any], default_display_id: Optional[int] = None) -> Optional[int]:
    val = step.get("displayId")
    if val is None:
        val = step.get("display_id")
    if val is not None:
        return int(val)
    return default_display_id


def _normalize_ref(ref: str) -> str:
    s = str(ref).strip()
    return s if s.startswith("@") else f"@{s}"


def _node_matches_query(node: Dict[str, Any], win: Dict[str, Any], query: Dict[str, Any]) -> bool:
    """Match a UI tree node against a NodeQuery using AND semantics (aligned with UiTreeExtractor.matchesQuery)."""
    if query.get("ref"):
        if _normalize_ref(str(node.get("ref") or "")) != _normalize_ref(str(query["ref"])):
            return False
    if query.get("windowId") is not None:
        node_wid = node.get("windowId") if node.get("windowId") is not None else win.get("id")
        if node_wid != query["windowId"]:
            return False
    if query.get("pkg"):
        node_pkg = node.get("packageName") or win.get("packageName")
        if node_pkg != query["pkg"]:
            return False
    if query.get("text"):
        if node.get("text") != query["text"]:
            return False
    if query.get("textContains"):
        nt = node.get("text")
        if not isinstance(nt, str) or str(query["textContains"]).lower() not in nt.lower():
            return False
    if query.get("desc"):
        if node.get("contentDescription") != query["desc"]:
            return False
    if query.get("descContains"):
        nd = node.get("contentDescription")
        if not isinstance(nd, str) or str(query["descContains"]).lower() not in nd.lower():
            return False
    if query.get("viewId"):
        vid = node.get("viewId")
        if not isinstance(vid, str) or not vid.endswith(str(query["viewId"])):
            return False
    if query.get("className"):
        cls = query["className"]
        if node.get("className") != cls and node.get("shortClass") != cls:
            return False
    return True


def _find_node_in_tree(
    tree_resp: Dict[str, Any],
    query: Dict[str, Any],
) -> Optional[Tuple[str, int, Dict[str, Any], Dict[str, Any]]]:
    """Locate ``(ref, snapshotId, node_dict, window_dict)`` in a ``/v1/tree?format=json`` response."""
    if not isinstance(tree_resp, dict):
        return None
    raw_sid = tree_resp.get("snapshotId")
    if isinstance(raw_sid, bool) or not isinstance(raw_sid, int) or raw_sid <= 0:
        return None

    matches: List[Tuple[int, str, Dict[str, Any], Dict[str, Any]]] = []
    for wt in tree_resp.get("windows") or []:
        if not isinstance(wt, dict):
            continue
        win = wt.get("window") if isinstance(wt.get("window"), dict) else {}
        root = wt.get("root")
        if not isinstance(root, dict):
            continue

        def walk(n: Dict[str, Any]) -> None:
            if _node_matches_query(n, win, query):
                ref_str = str(n.get("ref") or "").strip()
                if ref_str:
                    norm_ref = _normalize_ref(ref_str)
                    try:
                        ref_num = int(norm_ref.lstrip("@"))
                    except ValueError:
                        ref_num = 10**9
                    matches.append((ref_num, norm_ref, n, win))
            for child in n.get("children") or []:
                if isinstance(child, dict):
                    walk(child)

        walk(root)

    if not matches:
        return None
    matches.sort(key=lambda item: item[0])
    req_idx = int(query.get("index", 0) or 0)
    clamped = max(0, min(req_idx, len(matches) - 1))
    _, ref, node, win = matches[clamped]
    return ref, int(raw_sid), node, win


def _is_password_step_or_node(
    step: Dict[str, Any],
    query: Optional[Dict[str, Any]] = None,
    matched_node: Optional[Dict[str, Any]] = None,
) -> bool:
    if bool(step.get("password", False)) or bool(step.get("sensitive", False)) or bool(step.get("mask", False)):
        return True
    if isinstance(matched_node, dict) and bool(matched_node.get("password", False)):
        return True
    fields_to_check: List[str] = [
        str(step.get("id") or ""),
        str(step.get("name") or ""),
        str(step.get("description") or ""),
    ]
    if isinstance(query, dict):
        for k in ("viewId", "desc", "descContains", "text", "textContains"):
            if query.get(k):
                fields_to_check.append(str(query[k]))
    if isinstance(matched_node, dict):
        for k in ("viewId", "contentDescription", "hint"):
            if matched_node.get(k):
                fields_to_check.append(str(matched_node[k]))
    return any(_PASSWORD_HINT_RE.search(val) for val in fields_to_check if val)


def _infer_display_dimensions(
    windows_resp: Dict[str, Any],
    display_id: int,
) -> Tuple[int, int]:
    """Infer display width/height from the union of window bounds on ``display_id``."""
    max_r = 0
    max_b = 0
    wins = windows_resp.get("windows") if isinstance(windows_resp, dict) else None
    if isinstance(wins, list):
        for w in wins:
            if not isinstance(w, dict):
                continue
            if int(w.get("displayId", 0)) != int(display_id):
                continue
            b = w.get("bounds") if isinstance(w.get("bounds"), dict) else {}
            max_r = max(max_r, int(b.get("right", 0)))
            max_b = max(max_b, int(b.get("bottom", 0)))
    return max_r, max_b


class FlowReplayer:
    """Replays semantic QA flows against a PicoCU HTTP bridge and audits snapshots."""

    def __init__(
        self,
        client: PicoClient,
        audit_config: Optional[AuditConfig] = None,
        artifacts_dir: Optional[str] = None,
        fail_fast: bool = False,
        override_density: bool = False,
        override_min_touch_dp: bool = False,
        redact_inputs: bool = True,
        redact_host: bool = True,
    ) -> None:
        self.client = client
        self.audit_config = audit_config or AuditConfig()
        self.auditor = LayoutAuditor(self.audit_config)
        self.artifacts_dir = Path(artifacts_dir) if artifacts_dir else None
        self.fail_fast = bool(fail_fast)
        self._override_density = bool(override_density)
        self._override_min_touch_dp = bool(override_min_touch_dp)
        self.redact_inputs = bool(redact_inputs)
        self.redact_host = bool(redact_host)

    def run_flow(self, flow: Dict[str, Any]) -> Dict[str, Any]:
        """Execute all steps in ``flow`` and return a complete ``run_report`` dict."""
        from qa.reporter import parse_image_info  # local import avoids circular dep

        validate_flow(flow)

        started_wall = datetime.datetime.now(datetime.timezone.utc)
        t0 = time.monotonic()
        run_id = f"run-{started_wall.strftime('%Y%m%d-%H%M%S')}-{uuid.uuid4().hex[:6]}"
        flow_name = str(flow.get("name") or "picocu-qa-flow")
        flow_desc = flow.get("description")
        flow_pkg = flow.get("package") or None
        raw_steps = flow.get("steps") or []

        defaults = flow.get("defaults") if isinstance(flow.get("defaults"), dict) else {}
        raw_default_timeout = defaults.get("timeout_ms")
        if raw_default_timeout is None:
            raw_default_timeout = defaults.get("timeoutMs")
        default_timeout_ms = int(raw_default_timeout) if raw_default_timeout is not None else 5000

        raw_default_display = defaults.get("displayId")
        if raw_default_display is None:
            raw_default_display = defaults.get("display_id")
        default_display_id = int(raw_default_display) if raw_default_display is not None else None

        # Merge flow defaults into effective AuditConfig (unless explicitly overridden by CLI)
        try:
            effective_cfg = AuditConfig(
                density=(
                    self.audit_config.density
                    if self._override_density
                    else float(defaults.get("density", self.audit_config.density))
                ),
                min_touch_dp=(
                    self.audit_config.min_touch_dp
                    if self._override_min_touch_dp
                    else float(defaults.get("min_touch_dp", defaults.get("minTouchDp", self.audit_config.min_touch_dp)))
                ),
                clip_tolerance_px=self.audit_config.clip_tolerance_px,
                overlap_ratio_threshold=self.audit_config.overlap_ratio_threshold,
                include_invisible=self.audit_config.include_invisible,
                pkg_filter=self.audit_config.pkg_filter,
                overlap_exempt_classes=self.audit_config.overlap_exempt_classes,
                overlap_exempt_ids=self.audit_config.overlap_exempt_ids,
                exempt_scrim_overlays=self.audit_config.exempt_scrim_overlays,
                scrim_window_coverage_threshold=self.audit_config.scrim_window_coverage_threshold,
            )
        except ValueError as exc:
            raise PicoQAError(str(exc)) from None
        run_auditor = LayoutAuditor(effective_cfg)

        if self.artifacts_dir:
            self.artifacts_dir.mkdir(parents=True, exist_ok=True)

        step_results: List[Dict[str, Any]] = []
        scenes: List[Dict[str, Any]] = []
        used_slugs: Dict[str, int] = {}
        aborted = False

        for idx, raw_step in enumerate(raw_steps, start=1):
            if not isinstance(raw_step, dict):
                continue
            step_id = str(raw_step.get("id") or f"step-{idx}")
            action = str(raw_step.get("action") or "").strip().lower()
            is_optional = bool(raw_step.get("optional", False))

            if action == "global":
                gname = raw_step.get("name") or raw_step.get("globalAction") or ""
                step_name = str(raw_step.get("description") or f"global:{gname}")
            else:
                step_name = str(raw_step.get("description") or raw_step.get("name") or f"{action} #{idx}")

            if aborted:
                step_results.append(
                    {
                        "id": step_id,
                        "name": step_name,
                        "action": action,
                        "status": "skipped",
                        "durationMs": 0,
                        "detail": "Skipped after prior critical failure",
                    }
                )
                continue

            st_t0 = time.monotonic()
            try:
                res = self._execute_step(
                    step=raw_step,
                    step_id=step_id,
                    step_name=step_name,
                    action=action,
                    flow_pkg=flow_pkg,
                    default_timeout_ms=default_timeout_ms,
                    default_display_id=default_display_id,
                    auditor=run_auditor,
                    parse_image_info=parse_image_info,
                    used_slugs=used_slugs,
                )
            except Exception as exc:
                res = {
                    "id": step_id,
                    "name": step_name,
                    "action": action,
                    "status": "failed",
                    "error": self.client._redact(str(exc)),
                }

            res["durationMs"] = int(round((time.monotonic() - st_t0) * 1000))

            if is_optional:
                res["optional"] = True
                if res.get("status") == "failed":
                    err_msg = res.pop("error", "Optional step failed")
                    res["status"] = "skipped"
                    res["warning"] = err_msg
                    res["detail"] = f"Optional step failed (skipped): {err_msg}"

            step_results.append(res)

            if action == "snapshot" and res.get("sceneRecord"):
                scenes.append(res.pop("sceneRecord"))

            if res.get("status") == "failed" and (self.fail_fast or bool(raw_step.get("critical", False))):
                aborted = True

        finished_wall = datetime.datetime.now(datetime.timezone.utc)
        total_ms = int(round((time.monotonic() - t0) * 1000))

        summary = self._build_summary(step_results, scenes)
        return {
            "schemaVersion": "1.0",
            "schema_version": 1,
            "runId": run_id,
            "flowName": flow_name,
            "description": flow_desc,
            "package": flow_pkg,
            "startedAt": started_wall.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "finishedAt": finished_wall.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "durationMs": total_ms,
            "targetUrl": sanitize_url(self.client.base_url, mask_host=self.redact_host),
            "authUsed": self.client.has_auth,
            "config": effective_cfg.to_dict(),
            "defaults": defaults,
            "summary": summary,
            "steps": step_results,
            "scenes": scenes,
        }

    def run_single_audit(
        self,
        scene_name: str = "current-screen",
        pkg: Optional[str] = None,
        window_id: Optional[int] = None,
        all_windows: bool = False,
        screenshot_mode: str = "auto",
        screenshot_format: str = "png",
        max_width: Optional[int] = None,
        display_id: Optional[int] = None,
    ) -> Dict[str, Any]:
        """Run a one-shot snapshot + layout audit packaged as a standard ``run_report``."""
        step: Dict[str, Any] = {
            "id": "step-1",
            "action": "snapshot",
            "name": scene_name,
            "audit": True,
            "mode": screenshot_mode,
            "screenshotFormat": screenshot_format,
            "allWindows": all_windows,
        }
        if pkg:
            step["pkg"] = pkg
        if window_id is not None:
            step["windowId"] = window_id
        if max_width is not None:
            step["maxWidth"] = max_width
        if display_id is not None:
            step["displayId"] = display_id
        flow: Dict[str, Any] = {
            "schema_version": 1,
            "name": f"audit:{scene_name}",
            "steps": [step],
        }
        if pkg:
            flow["package"] = pkg
        return self.run_flow(flow)

    def _allocate_unique_slug(self, scene_name: str, used_slugs: Dict[str, int]) -> Tuple[str, bool]:
        base_slug = slugify_scene(scene_name)
        count = used_slugs.get(base_slug, 0)
        if count == 0:
            used_slugs[base_slug] = 1
            return base_slug, False
        n = count + 1
        while f"{base_slug}_{n}" in used_slugs:
            n += 1
        used_slugs[base_slug] = n
        deduped = f"{base_slug}_{n}"
        used_slugs[deduped] = 1
        return deduped, True

    def _sanitize_wait_response(
        self,
        resp: Any,
        *,
        step: Optional[Dict[str, Any]] = None,
        query: Optional[Dict[str, Any]] = None,
    ) -> Any:
        """Redact wait-matched node text according to ``self.redact_inputs`` (password nodes force-redacted)."""
        if not isinstance(resp, dict):
            return resp
        raw_node = resp.get("node")
        if not isinstance(raw_node, dict):
            return resp

        redacted_texts: List[Tuple[str, str]] = []

        def _sanitize_node(node_obj: Dict[str, Any]) -> Dict[str, Any]:
            is_pwd = _is_password_step_or_node(step or {}, query=query, matched_node=node_obj)
            should_redact = is_pwd or self.redact_inputs
            out_node = dict(node_obj)
            if should_redact and isinstance(out_node.get("text"), str) and out_node["text"] != "":
                orig = out_node["text"]
                replacement = "[REDACTED_PASSWORD]" if is_pwd else "[REDACTED]"
                out_node["text"] = replacement
                out_node["textRedacted"] = True
                out_node["textLength"] = len(orig)
                redacted_texts.append((orig, replacement))
            raw_children = out_node.get("children")
            if isinstance(raw_children, list) and raw_children:
                out_node["children"] = [
                    _sanitize_node(c) if isinstance(c, dict) else c for c in raw_children
                ]
            return out_node

        safe_resp = dict(resp)
        safe_resp["node"] = _sanitize_node(raw_node)
        if redacted_texts:
            for k in ("detail", "error"):
                if isinstance(safe_resp.get(k), str):
                    txt = safe_resp[k]
                    for orig, repl in redacted_texts:
                        if len(orig) >= 2 and orig in txt:
                            txt = txt.replace(orig, repl)
                    safe_resp[k] = txt
        return safe_resp

    def _resolve_type_target(
        self,
        query: Dict[str, Any],
        timeout_ms: int,
        poll_ms: int,
    ) -> Tuple[Optional[Dict[str, Any]], Optional[Dict[str, Any]], Dict[str, Any], Optional[str]]:
        """Wait for selector and resolve exact ``ref`` + ``snapshotId`` (aligned with device v0.3.0).

        Never falls back to the focused input when a selector was specified.
        Returns ``(resolved_query, matched_node, wait_response, error_message)``.
        """
        w_status, w_resp = self.client.wait(
            query=query,
            gone=False,
            timeout_ms=max(0, int(timeout_ms)),
            poll_ms=poll_ms,
        )
        if w_status >= 400 or not w_resp.get("matched"):
            err = str(
                w_resp.get("detail")
                or w_resp.get("error")
                or f"Target input matching {query} not found (HTTP {w_status}); refusing to fall back to focused field"
            )
            return None, None, w_resp, err

        # Case 1: caller already supplied ref + snapshotId and wait confirmed it
        if query.get("ref") and query.get("snapshotId") is not None:
            resolved = {
                "ref": _normalize_ref(str(query["ref"])),
                "snapshotId": int(query["snapshotId"]),
            }
            if query.get("windowId") is not None:
                resolved["windowId"] = query["windowId"]
            if query.get("pkg"):
                resolved["pkg"] = query["pkg"]
            node = w_resp.get("node") if isinstance(w_resp.get("node"), dict) else None
            return resolved, node, w_resp, None

        # Case 2: wait response directly provided node.ref + snapshotId
        wait_node = w_resp.get("node") if isinstance(w_resp.get("node"), dict) else None
        wait_sid = w_resp.get("snapshotId")
        if (
            wait_node
            and wait_node.get("ref")
            and isinstance(wait_sid, int)
            and not isinstance(wait_sid, bool)
            and wait_sid > 0
        ):
            resolved = {
                "ref": _normalize_ref(str(wait_node["ref"])),
                "snapshotId": int(wait_sid),
            }
            if wait_node.get("windowId") is not None:
                resolved["windowId"] = wait_node["windowId"]
            elif query.get("windowId") is not None:
                resolved["windowId"] = query["windowId"]
            if wait_node.get("packageName"):
                resolved["pkg"] = wait_node["packageName"]
            elif query.get("pkg"):
                resolved["pkg"] = query["pkg"]
            return resolved, wait_node, w_resp, None

        # Case 3: fetch fresh /v1/tree to commit snapshotId on device and resolve matching node ref
        tree_resp = self.client.tree(
            window_id=query.get("windowId"),
            pkg=query.get("pkg"),
            all_windows=(query.get("windowId") is None and query.get("pkg") is None),
            max_nodes=INTERNAL_RESOLVE_MAX_NODES,
        )
        found = _find_node_in_tree(tree_resp, query)
        if found is None:
            return (
                None,
                None,
                w_resp,
                f"Target input matching {query} disappeared before snapshot resolution; refusing to fall back to focused field",
            )

        matched_ref, snapshot_id, matched_node, matched_win = found
        resolved = {
            "ref": matched_ref,
            "snapshotId": snapshot_id,
        }
        wid = matched_node.get("windowId") if matched_node.get("windowId") is not None else matched_win.get("id")
        if wid is not None:
            resolved["windowId"] = wid
        pkg_val = matched_node.get("packageName") or matched_win.get("packageName") or query.get("pkg")
        if pkg_val:
            resolved["pkg"] = pkg_val
        return resolved, matched_node, w_resp, None

    def _execute_step(
        self,
        step: Dict[str, Any],
        step_id: str,
        step_name: str,
        action: str,
        flow_pkg: Optional[str],
        default_timeout_ms: int,
        default_display_id: Optional[int],
        auditor: LayoutAuditor,
        parse_image_info: Any,
        used_slugs: Dict[str, int],
    ) -> Dict[str, Any]:
        base: Dict[str, Any] = {
            "id": step_id,
            "name": step_name,
            "action": action,
        }
        step_display_id = _get_display_id(step, default_display_id)

        if action == "launch":
            pkg = str(step.get("package") or step.get("pkg") or flow_pkg or "").strip()
            activity = str(step.get("activity") or "").strip()
            explicit_target = str(step.get("target") or step.get("component") or "").strip()
            if explicit_target:
                if "/" in explicit_target:
                    t_pkg, t_act = explicit_target.split("/", 1)
                    if not pkg:
                        pkg = t_pkg.strip()
                    if not activity:
                        activity = t_act.strip()
                elif not pkg:
                    pkg = explicit_target
            if not pkg:
                raise PicoQAError("launch step requires 'package' (or 'target'/'component')")

            clear_task = bool(step.get("clear_task", step.get("clearTask", False)))
            status, resp = self.client.launch(
                package=pkg,
                activity=activity or None,
                clear_task=clear_task,
            )
            ok = status < 400 and bool(resp.get("ok", False))
            base["request"] = {
                "package": pkg,
                "activity": activity or None,
                "clearTask": clear_task,
            }
            base["response"] = resp
            base["status"] = "passed" if ok else "failed"
            if not ok:
                base["error"] = str(resp.get("detail") or resp.get("error") or f"HTTP {status}")
            elif step.get("waitForPkg") or step.get("wait_for_pkg") or step.get("waitTimeoutMs"):
                w_timeout = _get_timeout_ms(step, int(step.get("waitTimeoutMs") or default_timeout_ms))
                w_status, w_resp = self.client.wait(
                    query={"pkg": pkg},
                    gone=False,
                    timeout_ms=w_timeout,
                    poll_ms=_get_poll_ms(step),
                )
                base["waitResponse"] = self._sanitize_wait_response(w_resp, step=step, query={"pkg": pkg})
                if w_status >= 400 or not w_resp.get("matched"):
                    base["status"] = "failed"
                    base["error"] = f"App '{pkg}' did not appear after launch"
            return base

        if action == "click":
            raw_sel = step.get("selector") or step.get("query")
            query = normalize_selector(raw_sel)
            rel_coords = extract_relative_coords(step, raw_sel)
            is_long = bool(step.get("long_click", step.get("longClick", False)))
            allow_tap_fallback = bool(step.get("fallbackTap", True))
            effective_timeout = _get_timeout_ms(step, default_timeout_ms)

            if query:
                payload: Dict[str, Any] = {
                    "type": "long_click_node" if is_long else "click_node",
                    "query": query,
                    "fallbackTap": False if query.get("ref") else allow_tap_fallback,
                }
                if step_display_id is not None:
                    payload["displayId"] = step_display_id

                wait_ok = True
                if effective_timeout > 0:
                    w_status, w_resp = self.client.wait(
                        query=query,
                        gone=False,
                        timeout_ms=effective_timeout,
                        poll_ms=_get_poll_ms(step),
                    )
                    base["waitResponse"] = self._sanitize_wait_response(w_resp, step=step, query=query)
                    wait_ok = w_status < 400 and bool(w_resp.get("matched", False))

                if wait_ok:
                    status, resp = self.client.action(payload)
                    ok = status < 400 and bool(resp.get("ok", False))
                    base["request"] = payload
                    base["response"] = resp
                    if ok:
                        base["status"] = "passed"
                        return base
                    semantic_err = str(resp.get("detail") or resp.get("error") or f"HTTP {status}")
                else:
                    base["request"] = payload
                    semantic_err = str(
                        (base.get("waitResponse") or {}).get("detail")
                        or (base.get("waitResponse") or {}).get("error")
                        or f"Wait timed out for click selector {query}"
                    )

                if not rel_coords:
                    base["status"] = "failed"
                    base["error"] = semantic_err
                    return base
                base["semanticError"] = semantic_err

            if rel_coords:
                wins = self.client.windows()
                target_pkg = rel_coords.get("pkg") or (query.get("pkg") if query else None) or flow_pkg
                target_wid = (
                    rel_coords.get("windowId")
                    if rel_coords.get("windowId") is not None
                    else (query.get("windowId") if query else None)
                )
                win = _select_window_for_relative(wins, pkg=target_pkg, window_id=target_wid)
                if not win:
                    base["status"] = "failed"
                    base["error"] = (
                        f"Target window not found for relative click "
                        f"(pkg={target_pkg!r}, windowId={target_wid!r}); refusing to fall back to active window"
                    )
                    return base
                x, y, win_bounds = _resolve_relative_xy(win, rel_coords["rel_x"], rel_coords["rel_y"])
                tap_payload: Dict[str, Any] = {
                    "type": "long_press" if is_long else "tap",
                    "x": x,
                    "y": y,
                    "durationMs": _get_duration_ms(step, 650 if is_long else 50),
                }
                if step_display_id is not None:
                    tap_payload["displayId"] = step_display_id
                _bind_window(tap_payload, win)
                status, resp = self.client.action(tap_payload)
                ok = status < 400 and bool(resp.get("ok", False))
                base["request"] = tap_payload
                base["response"] = resp
                base["usedRelativeFallback"] = True
                base["resolvedWindow"] = {"id": win.get("id"), "bounds": win_bounds}
                base["status"] = "passed" if ok else "failed"
                if not ok:
                    base["error"] = str(resp.get("detail") or resp.get("error") or f"HTTP {status}")
                return base

            raise PicoQAError("click step requires 'selector' (semantic fields or rel_x/rel_y)")

        if action == "type":
            if "text" not in step:
                raise PicoQAError("type step requires 'text'")
            raw_text = str(step["text"])
            raw_sel = step.get("selector") or step.get("query")
            query = normalize_selector(raw_sel)
            clear_first = bool(step.get("clear", False))
            effective_timeout = _get_timeout_ms(step, default_timeout_ms)

            matched_node: Optional[Dict[str, Any]] = None
            resolved_query: Optional[Dict[str, Any]] = None
            if query:
                resolved_query, matched_node, w_resp, resolve_err = self._resolve_type_target(
                    query=query,
                    timeout_ms=effective_timeout,
                    poll_ms=_get_poll_ms(step),
                )
                base["waitResponse"] = self._sanitize_wait_response(w_resp, step=step, query=query)
                if resolve_err or not resolved_query:
                    base["status"] = "failed"
                    base["error"] = resolve_err or "Failed to resolve target input node"
                    return base

            payload: Dict[str, Any] = {
                "type": "set_text",
                "text": raw_text,
                "submit": bool(step.get("submit", False)),
            }
            if clear_first:
                payload["clear"] = True
            if resolved_query:
                payload["query"] = resolved_query

            status, resp = self.client.action(payload)
            ok = status < 400 and bool(resp.get("ok", False))

            is_pwd = _is_password_step_or_node(step, query=query, matched_node=matched_node)
            should_redact = is_pwd or self.redact_inputs
            req_record = dict(payload)
            if should_redact:
                req_record["text"] = "[REDACTED_PASSWORD]" if is_pwd else "[REDACTED]"
                req_record["textLength"] = len(raw_text)
                req_record["redacted"] = True
            base["request"] = req_record
            safe_resp = dict(resp) if isinstance(resp, dict) else resp
            if should_redact and isinstance(safe_resp, dict) and raw_text and len(raw_text) >= 2:
                for k in ("detail", "error"):
                    if isinstance(safe_resp.get(k), str) and raw_text in safe_resp[k]:
                        safe_resp[k] = safe_resp[k].replace(raw_text, "[REDACTED]")
            base["response"] = safe_resp
            base["status"] = "passed" if ok else "failed"
            if not ok:
                err_txt = str((safe_resp or {}).get("detail") or (safe_resp or {}).get("error") or f"HTTP {status}")
                if should_redact and raw_text and raw_text in err_txt:
                    err_txt = err_txt.replace(raw_text, "[REDACTED]")
                base["error"] = err_txt
            return base

        if action == "scroll":
            direction = str(step.get("direction") or step.get("dir") or "forward").lower()
            if direction not in ("forward", "backward"):
                raise PicoQAError(f"scroll step direction must be 'forward' or 'backward', got '{direction}'")
            raw_sel = step.get("selector") or step.get("query")
            query = normalize_selector(raw_sel)
            effective_timeout = _get_timeout_ms(step, default_timeout_ms)

            if query:
                if effective_timeout > 0:
                    w_status, w_resp = self.client.wait(
                        query=query,
                        gone=False,
                        timeout_ms=effective_timeout,
                        poll_ms=_get_poll_ms(step),
                    )
                    base["waitResponse"] = self._sanitize_wait_response(w_resp, step=step, query=query)
                    if w_status >= 400 or not w_resp.get("matched"):
                        base["status"] = "failed"
                        base["error"] = str(
                            w_resp.get("detail")
                            or w_resp.get("error")
                            or f"Scroll target matching {query} not found (HTTP {w_status})"
                        )
                        return base

                payload = {
                    "type": "scroll_backward" if direction == "backward" else "scroll_forward",
                    "query": query,
                }
                if step_display_id is not None:
                    payload["displayId"] = step_display_id
                status, resp = self.client.action(payload)
                ok = status < 400 and bool(resp.get("ok", False))
                base["request"] = payload
                base["response"] = resp
                base["status"] = "passed" if ok else "failed"
                if not ok:
                    base["error"] = str(resp.get("detail") or resp.get("error") or f"HTTP {status}")
                return base

            wins = self.client.windows()
            rel = extract_relative_coords(step, raw_sel) or {}
            target_pkg = rel.get("pkg") or step.get("pkg") or flow_pkg
            target_wid = rel.get("windowId") if rel.get("windowId") is not None else (
                step.get("windowId") if step.get("windowId") is not None else step.get("window_id")
            )
            win = _select_window_for_relative(wins, pkg=target_pkg, window_id=target_wid)
            if not win:
                raise PicoQAError(
                    f"scroll step without selector failed: target window not found "
                    f"(pkg={target_pkg!r}, windowId={target_wid!r})"
                )
            rx = float(rel.get("rel_x", 0.5))
            ry1, ry2 = (0.75, 0.25) if direction == "forward" else (0.25, 0.75)
            x1, y1, _ = _resolve_relative_xy(win, rx, ry1)
            x2, y2, _ = _resolve_relative_xy(win, rx, ry2)
            payload = {
                "type": "swipe",
                "x1": x1,
                "y1": y1,
                "x2": x2,
                "y2": y2,
                "durationMs": _get_duration_ms(step, 300),
            }
            if step_display_id is not None:
                payload["displayId"] = step_display_id
            _bind_window(payload, win)
            status, resp = self.client.action(payload)
            ok = status < 400 and bool(resp.get("ok", False))
            base["request"] = payload
            base["response"] = resp
            base["usedRelativeFallback"] = True
            base["status"] = "passed" if ok else "failed"
            if not ok:
                base["error"] = str(resp.get("detail") or resp.get("error") or f"HTTP {status}")
            return base

        if action == "gesture":
            gtype = str(step.get("kind") or step.get("gestureType") or step.get("type") or "tap").lower()
            payload = self._build_gesture_payload(gtype, step, flow_pkg, default_display_id=default_display_id)
            status, resp = self.client.action(payload)
            ok = status < 400 and bool(resp.get("ok", False))
            base["request"] = payload
            base["response"] = resp
            base["status"] = "passed" if ok else "failed"
            if not ok:
                base["error"] = str(resp.get("detail") or resp.get("error") or f"HTTP {status}")
            return base

        if action == "global":
            gname = str(
                step.get("name")
                or step.get("globalAction")
                or step.get("global_action")
                or step.get("value")
                or ""
            ).strip().lower()
            if not gname:
                raise PicoQAError("global step requires 'name' (e.g. back, home, recents, notifications, quick_settings)")
            payload = {"type": "global", "globalAction": gname}
            status, resp = self.client.action(payload)
            ok = status < 400 and bool(resp.get("ok", False))
            base["request"] = payload
            base["response"] = resp
            base["status"] = "passed" if ok else "failed"
            if not ok:
                base["error"] = str(resp.get("detail") or resp.get("error") or f"HTTP {status}")
            return base

        if action == "sleep":
            delay_ms = _get_duration_ms(step, 500)
            time.sleep(max(0.0, delay_ms / 1000.0))
            base["request"] = {"ms": delay_ms}
            base["status"] = "passed"
            return base

        if action == "wait":
            query = normalize_selector(step.get("selector") or step.get("query"))
            if query:
                timeout_ms = _get_timeout_ms(step, default_timeout_ms)
                poll_ms = _get_poll_ms(step)
                gone = bool(step.get("gone", False))
                status, resp = self.client.wait(query=query, gone=gone, timeout_ms=timeout_ms, poll_ms=poll_ms)
                ok = status < 400 and bool(resp.get("matched", False))
                base["request"] = {"query": query, "gone": gone, "timeoutMs": timeout_ms, "pollMs": poll_ms}
                base["response"] = self._sanitize_wait_response(resp, step=step, query=query)
                base["status"] = "passed" if ok else "failed"
                if not ok:
                    base["error"] = str(resp.get("detail") or resp.get("error") or f"Wait timed out (HTTP {status})")
                return base

            delay_ms = _get_duration_ms(step, 500)
            time.sleep(max(0.0, delay_ms / 1000.0))
            base["request"] = {"ms": delay_ms}
            base["status"] = "passed"
            return base

        if action == "wait_stable":
            raw_stable = step.get("stable_ms")
            if raw_stable is None:
                raw_stable = step.get("stableMs")
            stable_ms = int(raw_stable) if raw_stable is not None else 400
            timeout_ms = _get_timeout_ms(step, default_timeout_ms)
            poll_ms = _get_poll_ms(step, default_ms=100)
            window_id = step.get("windowId") if step.get("windowId") is not None else step.get("window_id")
            pkg = step.get("pkg") or step.get("package") or None
            all_windows = bool(step.get("all", step.get("allWindows", step.get("all_windows", False))))
            include_tree = bool(step.get("include_tree", step.get("includeTree", False)))
            fmt = str(step.get("format") or "compact")
            status, resp = self.client.wait_stable(
                stable_ms=stable_ms,
                timeout_ms=timeout_ms,
                poll_ms=poll_ms,
                window_id=int(window_id) if window_id is not None else None,
                pkg=pkg,
                all_windows=all_windows,
                include_tree=include_tree,
                fmt=fmt,
            )
            ok = status < 400 and bool(resp.get("ok", False)) and bool(resp.get("stable", False))
            base["request"] = {
                "stableMs": stable_ms,
                "timeoutMs": timeout_ms,
                "pollMs": poll_ms,
                "windowId": int(window_id) if window_id is not None else None,
                "pkg": pkg,
                "all": all_windows,
                "includeTree": include_tree,
                "format": fmt,
            }
            safe_resp = dict(resp) if isinstance(resp, dict) else resp
            if self.redact_inputs and isinstance(safe_resp, dict) and "compactTree" in safe_resp and safe_resp["compactTree"]:
                safe_resp["compactTreeLength"] = len(str(safe_resp["compactTree"]))
                safe_resp["compactTree"] = "[REDACTED_TREE]"
            base["response"] = safe_resp
            base["status"] = "passed" if ok else "failed"
            if not ok:
                base["error"] = str(resp.get("detail") or resp.get("error") or f"wait_stable timed out (HTTP {status})")
            return base

        if action in ("assert_exists", "assert_gone"):
            query = normalize_selector(step.get("selector") or step.get("query"))
            if not query:
                raise PicoQAError(f"{action} step requires 'selector'")
            gone = action == "assert_gone"
            timeout_ms = _get_timeout_ms(step, default_timeout_ms)
            poll_ms = _get_poll_ms(step)
            status, resp = self.client.wait(query=query, gone=gone, timeout_ms=timeout_ms, poll_ms=poll_ms)
            ok = status < 400 and bool(resp.get("matched", False))
            base["request"] = {"query": query, "gone": gone, "timeoutMs": timeout_ms}
            base["response"] = self._sanitize_wait_response(resp, step=step, query=query)
            base["status"] = "passed" if ok else "failed"
            if not ok:
                expect_desc = "disappear" if gone else "exist"
                base["error"] = (
                    f"Assertion failed: expected node matching {query} to {expect_desc} "
                    f"({resp.get('detail') or resp.get('error') or f'HTTP {status}'})"
                )
            return base

        if action == "snapshot":
            return self._execute_snapshot(
                step,
                base,
                flow_pkg,
                auditor,
                parse_image_info,
                used_slugs=used_slugs,
                default_display_id=default_display_id,
            )

        raise PicoQAError(f"Unsupported flow step action: '{action}'")

    def _build_gesture_payload(
        self,
        gtype: str,
        step: Dict[str, Any],
        flow_pkg: Optional[str],
        *,
        default_display_id: Optional[int] = None,
    ) -> Dict[str, Any]:
        payload: Dict[str, Any] = {"type": gtype}
        if step.get("duration_ms") is not None or step.get("durationMs") is not None:
            payload["durationMs"] = _get_duration_ms(step, 300)
        disp = _get_display_id(step, default_display_id)
        if disp is not None:
            payload["displayId"] = disp

        rel_keys = ("rel_x", "rel_y", "rel_x1", "rel_y1", "rel_x2", "rel_y2", "rx", "ry", "rx1", "ry1", "rx2", "ry2", "rcx", "rcy")
        has_rel = any(step.get(k) is not None for k in rel_keys)
        win: Optional[Dict[str, Any]] = None
        if has_rel:
            wins = self.client.windows()
            target_pkg = step.get("pkg") or flow_pkg
            target_wid = step.get("windowId") if step.get("windowId") is not None else step.get("window_id")
            win = _select_window_for_relative(
                wins,
                pkg=target_pkg,
                window_id=target_wid,
            )
            if not win:
                raise PicoQAError(
                    f"Target window not found for relative gesture "
                    f"(pkg={target_pkg!r}, windowId={target_wid!r}); refusing to fall back to active window"
                )

        _bind_window(payload, win)
        if gtype in ("tap", "double_tap", "long_press"):
            rx = step.get("rel_x") if step.get("rel_x") is not None else step.get("rx")
            ry = step.get("rel_y") if step.get("rel_y") is not None else step.get("ry")
            if rx is not None and ry is not None and win is not None:
                x, y, _ = _resolve_relative_xy(win, float(rx), float(ry))
                payload["x"], payload["y"] = x, y
            else:
                payload["x"] = float(step["x"])
                payload["y"] = float(step["y"])
        elif gtype in ("swipe", "drag"):
            rx1 = step.get("rel_x1") if step.get("rel_x1") is not None else (step.get("rel_x") if step.get("rel_x") is not None else step.get("rx1"))
            ry1 = step.get("rel_y1") if step.get("rel_y1") is not None else (step.get("rel_y") if step.get("rel_y") is not None else step.get("ry1"))
            rx2 = step.get("rel_x2") if step.get("rel_x2") is not None else step.get("rx2")
            ry2 = step.get("rel_y2") if step.get("rel_y2") is not None else step.get("ry2")
            if rx1 is not None and ry1 is not None and rx2 is not None and ry2 is not None and win is not None:
                x1, y1, _ = _resolve_relative_xy(win, float(rx1), float(ry1))
                x2, y2, _ = _resolve_relative_xy(win, float(rx2), float(ry2))
                payload.update({"x1": x1, "y1": y1, "x2": x2, "y2": y2})
            else:
                x1 = step.get("x1") if step.get("x1") is not None else step["x"]
                y1 = step.get("y1") if step.get("y1") is not None else step["y"]
                payload.update(
                    {
                        "x1": float(x1),
                        "y1": float(y1),
                        "x2": float(step["x2"]),
                        "y2": float(step["y2"]),
                    }
                )
        elif gtype == "pinch":
            rcx = step.get("rel_x") if step.get("rel_x") is not None else step.get("rcx")
            rcy = step.get("rel_y") if step.get("rel_y") is not None else step.get("rcy")
            if rcx is not None and rcy is not None and win is not None:
                cx, cy, _ = _resolve_relative_xy(win, float(rcx), float(rcy))
                payload["cx"], payload["cy"] = cx, cy
            else:
                cx = step.get("cx") if step.get("cx") is not None else step["x"]
                cy = step.get("cy") if step.get("cy") is not None else step["y"]
                payload["cx"] = float(cx)
                payload["cy"] = float(cy)
            sr = step.get("start_radius") if step.get("start_radius") is not None else step.get("startRadius")
            er = step.get("end_radius") if step.get("end_radius") is not None else step.get("endRadius")
            if sr is not None:
                payload["startRadius"] = float(sr)
            if er is not None:
                payload["endRadius"] = float(er)
        else:
            raise PicoQAError(f"Unsupported gesture kind: '{gtype}'")

        return payload

    def _execute_snapshot(
        self,
        step: Dict[str, Any],
        base: Dict[str, Any],
        flow_pkg: Optional[str],
        auditor: LayoutAuditor,
        parse_image_info: Any,
        *,
        used_slugs: Dict[str, int],
        default_display_id: Optional[int] = None,
    ) -> Dict[str, Any]:
        scene_name = str(step.get("name") or step.get("scene") or base["id"])
        scene_slug, slug_deduped = self._allocate_unique_slug(scene_name, used_slugs)
        pkg = step.get("pkg") or auditor.config.pkg_filter or flow_pkg
        window_id = step.get("windowId") if step.get("windowId") is not None else step.get("window_id")
        all_windows = bool(step.get("allWindows", step.get("all_windows", False)))
        run_audit = bool(step.get("audit", True))
        shot_mode = str(step.get("mode") or step.get("screenshotMode") or "auto")
        shot_fmt = str(step.get("screenshotFormat") or step.get("format") or "png")
        max_width = step.get("maxWidth") if step.get("maxWidth") is not None else step.get("max_width")
        disp_id = _get_display_id(step, default_display_id)
        effective_display_id = disp_id if disp_id is not None else 0

        windows_resp = self.client.windows()
        tree_resp = self.client.tree(
            window_id=window_id,
            pkg=pkg,
            all_windows=all_windows,
        )

        screenshot_bytes: Optional[bytes] = None
        screenshot_headers: Dict[str, str] = {}
        screenshot_error: Optional[str] = None
        try:
            screenshot_bytes, screenshot_headers = self.client.screenshot(
                mode=shot_mode,
                window_id=window_id,
                pkg=pkg,
                display_id=effective_display_id,
                fmt=shot_fmt,
                max_width=max_width,
            )
        except Exception as exc:
            screenshot_error = self.client._redact(str(exc))
            if not bool(step.get("allowScreenshotError", False)):
                raise

        if run_audit:
            audit_res = auditor.audit(windows=windows_resp, tree=tree_resp, pkg_filter=pkg)
            audit_dict = audit_res.to_dict()
            p1_count = audit_res.p1_count
            empty_tree = audit_res.empty_tree
            truncated = audit_res.truncated
        else:
            empty_wins = []
            for wt in (tree_resp.get("windows") or []):
                if isinstance(wt, dict) and isinstance(wt.get("window"), dict):
                    w = wt["window"]
                    empty_wins.append(
                        {
                            "id": w.get("id", -1),
                            "title": w.get("title"),
                            "packageName": w.get("packageName") or "",
                            "bounds": w.get("bounds") or {"left": 0, "top": 0, "right": 0, "bottom": 0},
                            "active": bool(w.get("active", False)),
                            "focused": bool(w.get("focused", False)),
                        }
                    )
            truncated = bool(tree_resp.get("truncated", False))
            node_cnt = int(tree_resp.get("totalNodes", 0))
            empty_tree = False
            audit_dict = {
                "config": auditor.config.to_dict(),
                "skipped": True,
                "truncated": truncated,
                "auditErrors": [],
                "auditWarnings": ["UI tree snapshot was truncated (truncated=true)"] if truncated else [],
                "summary": {
                    "status": "WARN" if truncated else "PASS",
                    "total": 0,
                    "p1": 0,
                    "p2": 0,
                    "byRule": {},
                    "windowCount": len(empty_wins),
                    "nodeCount": node_cnt,
                    "emptyTree": False,
                    "truncated": truncated,
                    "errors": [],
                    "warnings": ["UI tree snapshot was truncated (truncated=true)"] if truncated else [],
                },
                "windows": empty_wins,
                "findings": [],
            }
            p1_count = 0

        img_meta: Dict[str, Any] = {}
        screenshot_b64: Optional[str] = None
        screenshot_file: Optional[str] = None
        mime_type = "image/png"
        pkg_mismatch_error: Optional[str] = None
        shot_fallback_warn: Optional[str] = None

        if screenshot_bytes is not None:
            mime_type = _infer_mime_from_headers_or_bytes(screenshot_headers, screenshot_bytes)
            info = parse_image_info(screenshot_bytes)
            hdr_w = screenshot_headers.get("x-picocu-width")
            hdr_h = screenshot_headers.get("x-picocu-height")
            img_w = info.get("width") or (int(hdr_w) if hdr_w and hdr_w.isdigit() else 0)
            img_h = info.get("height") or (int(hdr_h) if hdr_h and hdr_h.isdigit() else 0)
            sha256 = hashlib.sha256(screenshot_bytes).hexdigest()
            screenshot_b64 = base64.b64encode(screenshot_bytes).decode("ascii")

            if self.artifacts_dir:
                ext = "jpg" if "jpeg" in mime_type else ("webp" if "webp" in mime_type else "png")
                fname = f"{scene_slug}.{ext}"
                fpath = self.artifacts_dir / fname
                fpath.write_bytes(screenshot_bytes)
                screenshot_file = str(fpath)

            raw_shot_wid = screenshot_headers.get("x-picocu-windowid")
            shot_wid = (
                int(raw_shot_wid)
                if (raw_shot_wid or "").lstrip("-").isdigit()
                else window_id
            )
            shot_pkg: Optional[str] = None
            if shot_wid is not None:
                for w in (windows_resp.get("windows") or []):
                    if isinstance(w, dict) and w.get("id") == shot_wid:
                        shot_pkg = w.get("packageName")
                        break
                if shot_pkg is None:
                    for wt in (tree_resp.get("windows") or []):
                        if isinstance(wt, dict) and isinstance(wt.get("window"), dict):
                            w = wt["window"]
                            if w.get("id") == shot_wid:
                                shot_pkg = w.get("packageName")
                                break

            if pkg and shot_pkg and shot_pkg != pkg:
                pkg_mismatch_error = (
                    f"Screenshot window #{shot_wid} belongs to package '{shot_pkg}', expected '{pkg}'"
                )

            actual_mode = (screenshot_headers.get("x-picocu-mode") or shot_mode or "").strip()
            fallback_note = screenshot_headers.get("x-picocu-fallback")
            if (
                pkg
                and not pkg_mismatch_error
                and shot_wid is None
                and (actual_mode.lower() == "display" or bool(fallback_note))
            ):
                fb_detail = f" (fallback={fallback_note})" if fallback_note else ""
                shot_fallback_warn = (
                    f"Screenshot fell back to display mode without windowId while targeting package '{pkg}'"
                    f"{fb_detail}; package ownership could not be verified"
                )

            disp_w, disp_h = _infer_display_dimensions(windows_resp, effective_display_id)
            img_meta = {
                "width": img_w,
                "height": img_h,
                "bytes": len(screenshot_bytes),
                "sha256": sha256,
                "mimeType": mime_type,
                "mode": actual_mode or shot_mode,
                "displayId": effective_display_id,
                "windowId": shot_wid,
                "packageName": shot_pkg,
                "requestedMaxWidth": int(max_width) if max_width is not None else None,
                "displayWidth": disp_w if disp_w > 0 else None,
                "displayHeight": disp_h if disp_h > 0 else None,
            }
            if fallback_note:
                img_meta["fallback"] = fallback_note

        if pkg_mismatch_error:
            audit_dict.setdefault("auditErrors", []).append(pkg_mismatch_error)
            audit_dict.setdefault("summary", {}).setdefault("errors", []).append(pkg_mismatch_error)
            audit_dict["summary"]["status"] = "FAIL"

        if shot_fallback_warn:
            audit_dict.setdefault("auditWarnings", []).append(shot_fallback_warn)
            audit_dict.setdefault("summary", {}).setdefault("warnings", []).append(shot_fallback_warn)
            if audit_dict.get("summary", {}).get("status") == "PASS":
                audit_dict["summary"]["status"] = "WARN"

        if slug_deduped:
            warn = f"Duplicate scene name '{scene_name}' deduplicated to slug '{scene_slug}'"
            audit_dict.setdefault("auditWarnings", []).append(warn)
            audit_dict.setdefault("summary", {}).setdefault("warnings", []).append(warn)
            if audit_dict.get("summary", {}).get("status") == "PASS":
                audit_dict["summary"]["status"] = "WARN"

        fail_on_p1 = bool(step.get("fail_on_p1", step.get("failOnP1", False)))
        failure_reasons: List[str] = []
        if run_audit and empty_tree:
            failure_reasons.append(
                f"Empty UI tree audit (windows={audit_dict['summary']['windowCount']}, "
                f"nodes={audit_dict['summary']['nodeCount']})"
            )
        if pkg_mismatch_error:
            failure_reasons.append(pkg_mismatch_error)
        if fail_on_p1 and p1_count > 0:
            failure_reasons.append(f"Layout audit failed with {p1_count} P1 finding(s) (fail_on_p1=true)")

        passed = len(failure_reasons) == 0

        scene_record: Dict[str, Any] = {
            "scene": scene_name,
            "slug": scene_slug,
            "duplicateSlugResolved": slug_deduped,
            "stepId": base["id"],
            "stepName": base["name"],
            "capturedAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "windows": audit_dict["windows"],
            "screenshotMeta": img_meta,
            "screenshotBase64": screenshot_b64,
            "screenshotFile": screenshot_file,
            "screenshotError": screenshot_error,
            "audit": audit_dict,
        }

        base["scene"] = scene_name
        base["slug"] = scene_slug
        base["screenshotMeta"] = img_meta
        base["auditSummary"] = audit_dict["summary"]
        base["status"] = "passed" if passed else "failed"
        if not passed:
            base["error"] = "; ".join(failure_reasons)
        else:
            step_warnings: List[str] = []
            if truncated:
                step_warnings.append("UI tree snapshot was truncated (truncated=true)")
            if shot_fallback_warn:
                step_warnings.append(shot_fallback_warn)
            if step_warnings:
                base["warning"] = "; ".join(step_warnings)
        base["sceneRecord"] = scene_record
        return base

    @staticmethod
    def _build_summary(step_results: List[Dict[str, Any]], scenes: List[Dict[str, Any]]) -> Dict[str, Any]:
        passed = sum(1 for s in step_results if s.get("status") == "passed")
        failed = sum(1 for s in step_results if s.get("status") == "failed")
        skipped = sum(1 for s in step_results if s.get("status") == "skipped")
        optional_skipped = sum(
            1 for s in step_results if s.get("status") == "skipped" and s.get("optional")
        )

        total_findings = 0
        p1_total = 0
        p2_total = 0
        truncated_scenes = 0
        empty_audit_scenes = 0
        scene_errors = 0
        scene_warnings = 0
        by_rule: Dict[str, int] = {}

        for sc in scenes:
            aud = sc.get("audit") or {}
            aud_sum = aud.get("summary") or {}
            total_findings += int(aud_sum.get("total", 0))
            p1_total += int(aud_sum.get("p1", 0))
            p2_total += int(aud_sum.get("p2", 0))
            if aud_sum.get("truncated") or aud.get("truncated"):
                truncated_scenes += 1
            if aud_sum.get("emptyTree"):
                empty_audit_scenes += 1
            if aud_sum.get("errors") or aud.get("auditErrors"):
                scene_errors += len(aud_sum.get("errors") or aud.get("auditErrors") or [])
            if aud_sum.get("warnings") or aud.get("auditWarnings"):
                scene_warnings += len(aud_sum.get("warnings") or aud.get("auditWarnings") or [])
            for k, v in (aud_sum.get("byRule") or {}).items():
                by_rule[k] = by_rule.get(k, 0) + int(v)

        overall = "PASS"
        if failed > 0 or p1_total > 0 or empty_audit_scenes > 0 or scene_errors > 0:
            overall = "FAIL"
        elif p2_total > 0 or optional_skipped > 0 or truncated_scenes > 0 or scene_warnings > 0:
            overall = "WARN"

        return {
            "overallStatus": overall,
            "totalSteps": len(step_results),
            "passedSteps": passed,
            "failedSteps": failed,
            "skippedSteps": skipped,
            "optionalSkippedSteps": optional_skipped,
            "sceneCount": len(scenes),
            "truncatedScenes": truncated_scenes,
            "emptyAuditScenes": empty_audit_scenes,
            "totalFindings": total_findings,
            "p1Findings": p1_total,
            "p2Findings": p2_total,
            "findingsByRule": by_rule,
        }
