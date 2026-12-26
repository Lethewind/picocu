"""Semantic action recorder for PicoCU Spatial QA Suite.

Consumes ``/v1/events`` (TYPE_VIEW_CLICKED, TYPE_VIEW_TEXT_CHANGED,
TYPE_VIEW_SCROLLED, TYPE_WINDOW_STATE_CHANGED, etc.) paired with ``/v1/tree``
snapshots and normalizes interactions into the ``pico-qa`` JSON flow v1 contract:

- Top-level fields: ``schema_version`` (1), ``name``, ``description``, ``package``,
  ``defaults`` (``{timeout_ms, density, min_touch_dp}``), ``steps``.
- ``selector`` priority: ``id`` (resourceId) > ``desc`` (contentDesc) > ``text``
  > ``contains`` > ``ref`` > relative window coordinates ``rel_x``/``rel_y``.
- Only emits ``rel_x``/``rel_y`` (0.0~1.0 relative to window bounds) when no
  semantic identifier exists, enabling resilient cross-size spatial replay.
- Adapts device-side ``EventDto.direction`` (``up``/``down``/``left``/``right``/``unknown``)
  to v1 scroll directions (``forward``/``backward``).
- Redacts typed text and host IPs by default (password fields are ALWAYS force-redacted).
"""

from __future__ import annotations

import datetime
import re
import time
from typing import Any, Dict, List, Optional, Sequence, Tuple

from qa.client import PicoClient, sanitize_url


SUPPORTED_EVENT_TYPES = {
    "TYPE_VIEW_CLICKED",
    "TYPE_VIEW_LONG_CLICKED",
    "TYPE_VIEW_TEXT_CHANGED",
    "TYPE_VIEW_SCROLLED",
    "TYPE_WINDOW_STATE_CHANGED",
}

TEXT_MERGE_WINDOW_MS = 2500
SCROLL_MERGE_WINDOW_MS = 1500
_PASSWORD_HINT_RE = re.compile(r"(?i)(pass(word|wd|code)?|pwd|secret|token|otp|pin|cvv)")


def _non_empty(val: Optional[str]) -> bool:
    return isinstance(val, str) and bool(val.strip())


def _normalize_scroll_direction(raw_direction: Any) -> str:
    """Adapt device EventDto.direction (up/down/left/right/unknown) to v1 forward/backward."""
    val = str(raw_direction or "").strip().lower()
    if val in ("backward", "up", "left"):
        return "backward"
    if val in ("forward", "down", "right"):
        return "forward"
    return "forward"


def _is_password_event(
    event: Dict[str, Any],
    node: Optional[Dict[str, Any]],
    selector: Optional[Dict[str, Any]],
) -> bool:
    if bool(event.get("isPassword", False)) or bool(event.get("password", False)):
        return True
    if isinstance(node, dict) and bool(node.get("password", False)):
        return True
    candidates: List[str] = []
    if isinstance(selector, dict):
        for k in ("id", "desc", "text", "contains"):
            if selector.get(k):
                candidates.append(str(selector[k]))
    if isinstance(node, dict):
        for k in ("viewId", "contentDescription", "hint"):
            if node.get(k):
                candidates.append(str(node[k]))
    for k in ("viewId", "resourceId", "contentDescription", "desc"):
        if event.get(k):
            candidates.append(str(event[k]))
    return any(_PASSWORD_HINT_RE.search(c) for c in candidates if c)


def _flatten_window_tree(tree: Optional[Dict[str, Any]]) -> List[Tuple[Dict[str, Any], Dict[str, Any]]]:
    """Return list of ``(window_dict, node_dict)`` pairs from a TreeSnapshotResponse."""
    out: List[Tuple[Dict[str, Any], Dict[str, Any]]] = []
    if not isinstance(tree, dict):
        return out
    for wt in tree.get("windows") or []:
        if not isinstance(wt, dict):
            continue
        win = wt.get("window") if isinstance(wt.get("window"), dict) else {}
        root = wt.get("root")
        if not isinstance(root, dict):
            continue

        def walk(node: Dict[str, Any]) -> None:
            out.append((win, node))
            for child in node.get("children") or []:
                if isinstance(child, dict):
                    walk(child)

        walk(root)
    return out


def _collect_subtree_text(node: Dict[str, Any]) -> str:
    parts: List[str] = []

    def walk(n: Dict[str, Any]) -> None:
        t = n.get("text")
        if _non_empty(t):
            parts.append(str(t).strip())
        d = n.get("contentDescription")
        if _non_empty(d) and str(d).strip() not in parts:
            parts.append(str(d).strip())
        for c in n.get("children") or []:
            if isinstance(c, dict):
                walk(c)

    walk(node)
    return " ".join(parts).strip()


def _parse_bounds(raw: Optional[Dict[str, Any]]) -> Dict[str, int]:
    if not isinstance(raw, dict):
        return {"left": 0, "top": 0, "right": 0, "bottom": 0}
    return {
        "left": int(raw.get("left", 0)),
        "top": int(raw.get("top", 0)),
        "right": int(raw.get("right", 0)),
        "bottom": int(raw.get("bottom", 0)),
    }


def _compute_relative_selector(
    node_bounds: Dict[str, int],
    win_bounds: Dict[str, int],
    pkg: Optional[str] = None,
) -> Optional[Dict[str, Any]]:
    win_w = win_bounds["right"] - win_bounds["left"]
    win_h = win_bounds["bottom"] - win_bounds["top"]
    if win_w <= 0 or win_h <= 0:
        return None
    node_w = node_bounds["right"] - node_bounds["left"]
    node_h = node_bounds["bottom"] - node_bounds["top"]
    cx = node_bounds["left"] + (node_w / 2.0)
    cy = node_bounds["top"] + (node_h / 2.0)
    rx = max(0.0, min(1.0, (cx - win_bounds["left"]) / float(win_w)))
    ry = max(0.0, min(1.0, (cy - win_bounds["top"]) / float(win_h)))
    rel: Dict[str, Any] = {
        "rel_x": round(rx, 4),
        "rel_y": round(ry, 4),
    }
    if _non_empty(pkg):
        rel["pkg"] = str(pkg).strip()
    return rel


def _matches_v1_selector(node: Dict[str, Any], sel: Dict[str, Any]) -> bool:
    if sel.get("pkg") and node.get("packageName") != sel["pkg"]:
        return False
    if sel.get("id"):
        vid = node.get("viewId") or ""
        if not vid or not str(vid).endswith(str(sel["id"])):
            return False
    if sel.get("desc") and node.get("contentDescription") != sel["desc"]:
        return False
    if sel.get("text") and node.get("text") != sel["text"]:
        return False
    if sel.get("contains"):
        nt = node.get("text") or ""
        if str(sel["contains"]).lower() not in nt.lower():
            return False
    if sel.get("className"):
        cls = sel["className"]
        if node.get("className") != cls and node.get("shortClass") != cls:
            return False
    return True


def _build_selector(
    node: Optional[Dict[str, Any]],
    window: Optional[Dict[str, Any]],
    window_nodes: Sequence[Dict[str, Any]],
    event: Dict[str, Any],
    *,
    for_text_input: bool = False,
) -> Optional[Dict[str, Any]]:
    """Build a pico-qa v1 ``selector`` dict.

    Priority: ``id`` (resourceId) > ``desc`` (contentDesc) > ``text`` > ``rel_x``/``rel_y``.
    Emits ``rel_x``/``rel_y`` only when no semantic attributes are available.
    When ``for_text_input=True``, plaintext ``text`` is strictly forbidden in selectors
    (falls back to ``className`` or returns ``None`` for focused-input replay).
    """
    pkg = (
        (node.get("packageName") if node else None)
        or (window.get("packageName") if window else None)
        or event.get("packageName")
    )
    view_id = (
        (node.get("viewId") if node else None)
        or event.get("viewId")
        or event.get("resourceId")
        or event.get("id")
    )
    desc = (
        (node.get("contentDescription") if node else None)
        or event.get("contentDescription")
        or event.get("contentDesc")
        or event.get("desc")
    )
    text = None if for_text_input else ((node.get("text") if node else None) or event.get("text"))
    class_name = (node.get("className") if node else None) or event.get("className")

    sel: Dict[str, Any] = {}
    if _non_empty(view_id):
        sel["id"] = str(view_id).strip()
    elif _non_empty(desc):
        sel["desc"] = str(desc).strip()
    elif not for_text_input and _non_empty(text):
        sel["text"] = str(text).strip()
    elif for_text_input:
        if _non_empty(class_name):
            sel["className"] = str(class_name).strip()
        else:
            return None
    else:
        if node and window:
            nb = _parse_bounds(node.get("bounds"))
            wb = _parse_bounds(window.get("bounds"))
            rel = _compute_relative_selector(nb, wb, pkg=pkg)
            if rel is not None:
                return rel
        if isinstance(event.get("bounds"), dict) and window:
            nb = _parse_bounds(event.get("bounds"))
            wb = _parse_bounds(window.get("bounds"))
            rel = _compute_relative_selector(nb, wb, pkg=pkg)
            if rel is not None:
                return rel
        if _non_empty(class_name):
            if _non_empty(pkg):
                sel["pkg"] = str(pkg).strip()
            sel["className"] = str(class_name).strip()
            return sel
        return None

    if _non_empty(pkg):
        sel["pkg"] = str(pkg).strip()

    if node is not None and window_nodes:
        matches = [n for n in window_nodes if _matches_v1_selector(n, sel)]
        if len(matches) > 1:
            if "desc" not in sel and _non_empty(desc):
                sel["desc"] = str(desc).strip()
                matches = [n for n in window_nodes if _matches_v1_selector(n, sel)]
            if len(matches) > 1 and not for_text_input and "text" not in sel and _non_empty(text):
                sel["text"] = str(text).strip()
                matches = [n for n in window_nodes if _matches_v1_selector(n, sel)]
            if len(matches) > 1 and "className" not in sel and _non_empty(class_name):
                sel["className"] = str(class_name).strip()
                matches = [n for n in window_nodes if _matches_v1_selector(n, sel)]
            if len(matches) > 1:
                node_ref = node.get("ref")
                for idx, cand in enumerate(matches):
                    if (node_ref and cand.get("ref") == node_ref) or cand is node:
                        if idx > 0:
                            sel["index"] = idx
                        break

    return sel


def _pick_snapshot_for_event(
    event_ts: int,
    snapshots: Sequence[Dict[str, Any]],
) -> Optional[Dict[str, Any]]:
    """Select the closest tree snapshot for an event (preferring snapshot at or before event)."""
    if not snapshots:
        return None
    before: List[Tuple[int, Dict[str, Any]]] = []
    after: List[Tuple[int, Dict[str, Any]]] = []
    for snap in snapshots:
        if not isinstance(snap, dict):
            continue
        ts = int(snap.get("timestampMs", 0))
        if ts <= event_ts:
            before.append((event_ts - ts, snap))
        else:
            after.append((ts - event_ts, snap))
    if before:
        before.sort(key=lambda pair: pair[0])
        return before[0][1]
    if after:
        after.sort(key=lambda pair: pair[0])
        return after[0][1]
    return snapshots[0]


def _match_event_to_node(
    event: Dict[str, Any],
    snapshot: Optional[Dict[str, Any]],
) -> Tuple[Optional[Dict[str, Any]], Optional[Dict[str, Any]], List[Dict[str, Any]]]:
    """Match an AccessibilityEvent DTO against a TreeSnapshotResponse."""
    if not snapshot:
        return None, None, []

    pairs = _flatten_window_tree(snapshot)
    if not pairs:
        return None, None, []

    ev_type = str(event.get("eventType") or "")
    ev_wid = event.get("windowId", -1)
    ev_pkg = event.get("packageName")
    ev_cls = event.get("className") or ""
    ev_short_cls = ev_cls.rsplit(".", 1)[-1] if "." in ev_cls else ev_cls
    ev_text = (event.get("text") or "").strip()
    ev_ref = event.get("ref")
    ev_vid = event.get("viewId") or event.get("resourceId") or event.get("id")
    ev_desc = event.get("contentDescription") or event.get("contentDesc") or event.get("desc")

    scoped = [
        (w, n)
        for (w, n) in pairs
        if (ev_wid is not None and int(ev_wid) >= 0 and int(w.get("id", -2)) == int(ev_wid))
        or (_non_empty(ev_pkg) and (n.get("packageName") == ev_pkg or w.get("packageName") == ev_pkg))
    ]
    candidates = scoped if scoped else pairs

    best_score = -1
    best_pair: Optional[Tuple[Dict[str, Any], Dict[str, Any]]] = None

    for win, node in candidates:
        score = 0
        if ev_wid is not None and int(ev_wid) >= 0 and int(win.get("id", -2)) == int(ev_wid):
            score += 15
        if _non_empty(ev_pkg) and (node.get("packageName") == ev_pkg or win.get("packageName") == ev_pkg):
            score += 10

        if _non_empty(ev_ref) and node.get("ref") == ev_ref:
            score += 100
        if _non_empty(ev_vid) and node.get("viewId") and str(node.get("viewId")).endswith(str(ev_vid)):
            score += 80
        if _non_empty(ev_desc) and node.get("contentDescription") == ev_desc:
            score += 70

        if ev_type in ("TYPE_VIEW_CLICKED", "TYPE_VIEW_LONG_CLICKED"):
            if node.get("clickable") or node.get("longClickable") or node.get("checkable"):
                score += 25
            else:
                score -= 10
        elif ev_type == "TYPE_VIEW_TEXT_CHANGED":
            if node.get("editable"):
                score += 35
                if node.get("focused"):
                    score += 15
            else:
                score -= 15
        elif ev_type == "TYPE_VIEW_SCROLLED":
            if node.get("scrollable"):
                score += 35
            else:
                score -= 15

        if _non_empty(ev_cls):
            if node.get("className") == ev_cls:
                score += 25
            elif ev_short_cls and node.get("shortClass") == ev_short_cls:
                score += 15

        if ev_text:
            n_text = (node.get("text") or "").strip()
            n_desc = (node.get("contentDescription") or "").strip()
            if n_text == ev_text or n_desc == ev_text:
                score += 55
            else:
                sub = _collect_subtree_text(node)
                if sub and (sub == ev_text or ev_text in sub):
                    score += 35

        if not (node.get("children") or []):
            score += 3

        if score > best_score:
            best_score = score
            best_pair = (win, node)

    if best_pair is None or best_score < 20:
        fallback_win = candidates[0][0] if candidates else None
        return None, fallback_win, []

    matched_win, matched_node = best_pair
    win_id = matched_win.get("id")
    win_nodes = [n for (w, n) in pairs if w.get("id") == win_id]
    return matched_node, matched_win, win_nodes


def _describe_step(action: str, selector: Optional[Dict[str, Any]], extra: str = "") -> str:
    label = ""
    if selector:
        for key in ("desc", "text", "id", "contains", "className", "pkg"):
            val = selector.get(key)
            if _non_empty(val):
                s = str(val)
                if key == "id" and "/" in s:
                    s = s.rsplit("/", 1)[-1]
                label = s[:40]
                break
        if not label and "rel_x" in selector and "rel_y" in selector:
            label = f"relative({selector['rel_x']:.2f}, {selector['rel_y']:.2f})"

    prefix = action.capitalize()
    if extra:
        return f"{prefix} {extra}" + (f" on {label}" if label else "")
    return f"{prefix} {label}".strip()


def normalize_events_to_steps(
    events: Sequence[Dict[str, Any]],
    snapshots: Sequence[Dict[str, Any]],
    pkg_filter: Optional[str] = None,
    include_window_waits: bool = True,
    include_window_title: bool = False,
    redact_inputs: bool = True,
) -> List[Dict[str, Any]]:
    """Normalize raw PicoCU ``EventDto`` records + ``TreeSnapshotResponse`` snapshots into v1 steps.

    - Window waits match only ``pkg`` by default (set ``include_window_title=True`` to also include title ``contains``).
    - Scroll directions adapt device ``EventDto.direction`` (``up``/``left`` -> ``backward``; ``down``/``right`` -> ``forward``).
    - Typed input values are redacted by default (``redact_inputs=True``); password fields are ALWAYS force-redacted.
    """
    sorted_events = sorted(
        (e for e in events if isinstance(e, dict)),
        key=lambda e: (int(e.get("timestampMs", 0)), int(e.get("seq", 0))),
    )

    steps: List[Dict[str, Any]] = []
    last_window_key: Optional[Tuple[str, str]] = None
    last_text_meta: Optional[Tuple[int, str]] = None
    last_scroll_meta: Optional[Tuple[int, str]] = None

    for ev in sorted_events:
        ev_type = str(ev.get("eventType") or "")
        if ev_type not in SUPPORTED_EVENT_TYPES:
            continue

        ev_pkg = str(ev.get("packageName") or "")
        if pkg_filter and ev_pkg and ev_pkg != pkg_filter:
            continue

        ev_ts = int(ev.get("timestampMs", 0))
        snap = _pick_snapshot_for_event(ev_ts, snapshots)
        node, win, win_nodes = _match_event_to_node(ev, snap)

        if ev_type == "TYPE_WINDOW_STATE_CHANGED":
            if not include_window_waits or not ev_pkg:
                continue
            ev_cls = str(ev.get("className") or "")
            if "Toast" in ev_cls or "InputMethod" in ev_cls:
                continue
            win_key = (ev_pkg, ev_cls)
            if win_key == last_window_key:
                continue
            last_window_key = win_key
            sel: Dict[str, Any] = {"pkg": ev_pkg}
            if include_window_title:
                ev_text = (ev.get("text") or "").strip()
                if ev_text:
                    sel["contains"] = ev_text[:48]
            steps.append(
                {
                    "action": "wait",
                    "description": f"Wait for {ev_pkg}",
                    "selector": sel,
                    "gone": False,
                    "timeout_ms": 5000,
                }
            )
            continue

        selector = _build_selector(
            node,
            win,
            win_nodes,
            ev,
            for_text_input=(ev_type == "TYPE_VIEW_TEXT_CHANGED"),
        )

        if ev_type in ("TYPE_VIEW_CLICKED", "TYPE_VIEW_LONG_CLICKED"):
            if not selector:
                continue
            is_long = ev_type == "TYPE_VIEW_LONG_CLICKED"
            step: Dict[str, Any] = {
                "action": "click",
                "description": _describe_step("long-click" if is_long else "click", selector),
                "selector": selector,
            }
            if is_long:
                step["long_click"] = True
            steps.append(step)
            last_text_meta = None
            last_scroll_meta = None
            continue

        if ev_type == "TYPE_VIEW_TEXT_CHANGED":
            ev_text = ev.get("text")
            if ev_text is None:
                continue
            raw_text_val = str(ev_text)
            is_pwd = _is_password_event(ev, node, selector)
            should_redact = is_pwd or redact_inputs
            recorded_text = (
                "<REDACTED_PASSWORD>" if is_pwd else ("<REDACTED_INPUT>" if should_redact else raw_text_val)
            )
            desc_extra = "[REDACTED]" if should_redact else "input"
            sig = f"{ev_pkg}|{ev.get('windowId')}|{selector}|{is_pwd}"
            if (
                steps
                and steps[-1].get("action") == "type"
                and last_text_meta is not None
                and last_text_meta[1] == sig
                and (ev_ts - last_text_meta[0]) <= TEXT_MERGE_WINDOW_MS
            ):
                steps[-1]["text"] = recorded_text
                steps[-1]["description"] = _describe_step("type", selector, extra=desc_extra)
                if should_redact:
                    steps[-1]["redacted"] = True
                    steps[-1]["originalLength"] = len(raw_text_val)
                if is_pwd:
                    steps[-1]["sensitive"] = True
                last_text_meta = (ev_ts, sig)
                continue

            step = {
                "action": "type",
                "description": _describe_step("type", selector, extra=desc_extra),
                "text": recorded_text,
                "submit": False,
            }
            if should_redact:
                step["redacted"] = True
                step["originalLength"] = len(raw_text_val)
            if is_pwd:
                step["sensitive"] = True
            if selector:
                step["selector"] = selector
            steps.append(step)
            last_text_meta = (ev_ts, sig)
            last_scroll_meta = None
            continue

        if ev_type == "TYPE_VIEW_SCROLLED":
            direction = _normalize_scroll_direction(ev.get("direction"))
            sig = f"{ev_pkg}|{ev.get('windowId')}|{selector}|{direction}"
            if (
                steps
                and steps[-1].get("action") == "scroll"
                and last_scroll_meta is not None
                and last_scroll_meta[1] == sig
                and (ev_ts - last_scroll_meta[0]) <= SCROLL_MERGE_WINDOW_MS
            ):
                last_scroll_meta = (ev_ts, sig)
                continue

            step = {
                "action": "scroll",
                "description": _describe_step("scroll", selector, extra=direction),
                "direction": direction,
            }
            if selector:
                step["selector"] = selector
            steps.append(step)
            last_scroll_meta = (ev_ts, sig)
            last_text_meta = None

    final_steps: List[Dict[str, Any]] = []
    for idx, st in enumerate(steps, start=1):
        clean: Dict[str, Any] = {"id": f"step-{idx}"}
        clean.update(st)
        final_steps.append(clean)
    return final_steps


class FlowRecorder:
    """Polls ``/v1/events`` and ``/v1/tree`` on a live PicoCU bridge and produces a v1 JSON flow."""

    def __init__(self, client: PicoClient) -> None:
        self.client = client

    def record(
        self,
        duration_sec: float = 30.0,
        poll_interval_sec: float = 0.4,
        pkg: Optional[str] = None,
        name: str = "recorded-flow",
        description: Optional[str] = None,
        include_window_waits: bool = True,
        include_window_title: bool = False,
        append_final_snapshot: bool = True,
        density: float = 2.0,
        min_touch_dp: float = 44.0,
        timeout_ms: int = 5000,
        redact_inputs: bool = True,
        redact_host: bool = True,
    ) -> Dict[str, Any]:
        """Record user interactions for ``duration_sec`` seconds."""
        seen_seqs = set()
        since_ms = 0

        try:
            init_events = self.client.events(limit=120, since_ms=0).get("events") or []
            for ev in init_events:
                if isinstance(ev, dict):
                    seen_seqs.add(ev.get("seq"))
                    ts = int(ev.get("timestampMs", 0))
                    if ts > since_ms:
                        since_ms = ts
        except Exception:
            pass

        snapshots: List[Dict[str, Any]] = []
        try:
            init_tree = self.client.tree(pkg=pkg, all_windows=(pkg is None))
            snapshots.append(init_tree)
        except Exception:
            pass

        collected_events: List[Dict[str, Any]] = []
        deadline = time.monotonic() + max(0.0, float(duration_sec))
        poll_sleep = max(0.05, float(poll_interval_sec))

        while True:
            ev_resp = self.client.events(limit=120, since_ms=since_ms)
            batch = ev_resp.get("events") or []
            new_in_batch: List[Dict[str, Any]] = []
            for ev in batch:
                if not isinstance(ev, dict):
                    continue
                seq = ev.get("seq")
                if seq in seen_seqs:
                    continue
                seen_seqs.add(seq)
                ts = int(ev.get("timestampMs", 0))
                if ts > since_ms:
                    since_ms = ts
                new_in_batch.append(ev)

            if new_in_batch:
                collected_events.extend(new_in_batch)
                try:
                    snap = self.client.tree(pkg=pkg, all_windows=(pkg is None))
                    snapshots.append(snap)
                except Exception:
                    pass

            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            time.sleep(min(poll_sleep, remaining))

        steps = normalize_events_to_steps(
            events=collected_events,
            snapshots=snapshots,
            pkg_filter=pkg,
            include_window_waits=include_window_waits,
            include_window_title=include_window_title,
            redact_inputs=redact_inputs,
        )

        if append_final_snapshot:
            snap_step: Dict[str, Any] = {
                "id": f"step-{len(steps) + 1}",
                "action": "snapshot",
                "name": "final",
                "audit": True,
                "mode": "auto",
            }
            if pkg:
                snap_step["pkg"] = pkg
            steps.append(snap_step)

        now_iso = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        safe_target = sanitize_url(self.client.base_url, mask_host=redact_host)
        flow: Dict[str, Any] = {
            "schema_version": 1,
            "name": name,
            "description": description or f"Recorded from {safe_target} at {now_iso}",
            "defaults": {
                "timeout_ms": int(timeout_ms),
                "density": float(density),
                "min_touch_dp": float(min_touch_dp),
            },
            "steps": steps,
        }
        if pkg:
            flow["package"] = pkg
        return flow
