"""Offline unit tests and Mock HTTP end-to-end tests for PicoCU Spatial QA Suite."""

from __future__ import annotations

import base64
import contextlib
import importlib.machinery
import importlib.util
import io
import json
import os
import re
import struct
import tempfile
import threading
import unittest
import urllib.parse
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple
from unittest import mock

from qa.auditor import (
    AuditConfig,
    LayoutAuditor,
    RULE_CLICKABLE_OVERLAP,
    RULE_MISSING_A11Y_LABEL,
    RULE_SMALL_TOUCH_TARGET,
    RULE_WINDOW_CLIPPING,
    RULE_ZERO_SIZE,
)
from qa.client import PicoClient, PicoQAError, load_token, sanitize_url
from qa.recorder import FlowRecorder, normalize_events_to_steps
from qa.replayer import FlowReplayer, _bind_window, _resolve_relative_xy, slugify_scene, validate_flow
from qa.reporter import compare_with_baseline, generate_html_report, parse_image_info


CLI_PATH = Path(__file__).resolve().parent.parent / "bin" / "pico-qa"
_loader = importlib.machinery.SourceFileLoader("pico_qa_cli", str(CLI_PATH))
_spec = importlib.util.spec_from_loader(_loader.name, _loader)
assert _spec is not None
pico_qa = importlib.util.module_from_spec(_spec)
_loader.exec_module(pico_qa)

VALID_DEVICE_ACTIONS = frozenset(
    {
        "tap",
        "double_tap",
        "long_press",
        "swipe",
        "drag",
        "pinch",
        "click_node",
        "long_click_node",
        "focus_node",
        "scroll_forward",
        "scroll_backward",
        "set_text",
        "type",
        "input",
        "global",
    }
)


def make_png(width: int, height: int, rgb: Tuple[int, int, int] = (30, 60, 120)) -> bytes:
    """Create a valid solid-color PNG using only Python stdlib (zlib + struct)."""
    def chunk(tag: bytes, data: bytes) -> bytes:
        body = tag + data
        crc = zlib.crc32(body) & 0xFFFFFFFF
        return struct.pack(">I", len(data)) + body + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    row = b"\x00" + bytes(rgb) * width
    raw = row * height
    idat = zlib.compress(raw, level=6)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", idat) + chunk(b"IEND", b"")


def make_window(
    wid: int = 10,
    pkg: str = "com.demo.app",
    bounds: Tuple[int, int, int, int] = (0, 0, 1920, 1080),
    title: str = "DemoWindow",
    active: bool = True,
    display_id: int = 0,
) -> Dict[str, Any]:
    l, t, r, b = bounds
    return {
        "id": wid,
        "title": title,
        "packageName": pkg,
        "type": 1,
        "typeName": "APPLICATION",
        "layer": 1,
        "displayId": display_id,
        "active": active,
        "focused": active,
        "accessibilityFocused": False,
        "pictureInPicture": False,
        "hasRoot": True,
        "bounds": {"left": l, "top": t, "right": r, "bottom": b},
    }


def make_node(
    ref: str,
    bounds: Tuple[int, int, int, int],
    *,
    wid: int = 10,
    pkg: str = "com.demo.app",
    cls: str = "android.widget.Button",
    view_id: Optional[str] = None,
    text: Optional[str] = None,
    desc: Optional[str] = None,
    clickable: bool = False,
    editable: bool = False,
    scrollable: bool = False,
    focused: bool = False,
    enabled: bool = True,
    visible: bool = True,
    password: bool = False,
    children: Optional[List[Dict[str, Any]]] = None,
) -> Dict[str, Any]:
    l, t, r, b = bounds
    cx = l + max(0, r - l) // 2
    cy = t + max(0, b - t) // 2
    return {
        "ref": ref,
        "windowId": wid,
        "className": cls,
        "shortClass": cls.rsplit(".", 1)[-1],
        "packageName": pkg,
        "viewId": view_id,
        "text": text,
        "contentDescription": desc,
        "hint": None,
        "stateDescription": None,
        "bounds": {"left": l, "top": t, "right": r, "bottom": b},
        "center": [cx, cy],
        "clickable": clickable,
        "longClickable": False,
        "scrollable": scrollable,
        "editable": editable,
        "checkable": False,
        "checked": False,
        "selected": False,
        "focused": focused,
        "enabled": enabled,
        "visible": visible,
        "password": password,
        "actions": [],
        "children": children or [],
    }


def make_tree(
    window: Dict[str, Any],
    root: Dict[str, Any],
    ts: int = 1000,
    snapshot_id: int = 1,
    truncated: bool = False,
) -> Dict[str, Any]:
    return {
        "ok": True,
        "snapshotId": snapshot_id,
        "timestampMs": ts,
        "totalNodes": 1,
        "truncated": truncated,
        "windows": [{"window": window, "nodeCount": 1, "root": root}],
    }


class LayoutAuditorTest(unittest.TestCase):
    def test_validate_density_and_config_bounds(self) -> None:
        with self.assertRaises(ValueError):
            AuditConfig(density=0)
        with self.assertRaises(ValueError):
            AuditConfig(density=-2.0)
        with self.assertRaises(ValueError):
            AuditConfig(density=float("nan"))
        with self.assertRaises(ValueError):
            AuditConfig(clip_tolerance_px=-1)
        with self.assertRaises(ValueError):
            AuditConfig(overlap_ratio_threshold=0.0)

    def test_detect_zero_size_interactive_and_ignore_invisible(self) -> None:
        win = make_window()
        root = make_node(
            "@1",
            (0, 0, 1920, 1080),
            cls="android.widget.FrameLayout",
            children=[
                make_node("@2", (100, 100, 100, 180), clickable=True, text="ZeroW"),
                make_node("@3", (200, 200, 320, 200), editable=True, text="ZeroH"),
                make_node("@4", (300, 300, 300, 300), clickable=True, visible=False, text="Hidden"),
            ],
        )
        res = LayoutAuditor().audit({"windows": [win]}, make_tree(win, root))
        z_findings = [f for f in res.findings if f.rule == RULE_ZERO_SIZE]
        self.assertEqual(len(z_findings), 2)
        self.assertEqual({f.ref for f in z_findings}, {"@2", "@3"})
        self.assertTrue(all(f.severity == "P1" for f in z_findings))

    def test_detect_window_clipping_including_completely_outside_within_tolerance(self) -> None:
        win = make_window(bounds=(100, 50, 1100, 650))
        root = make_node(
            "@1",
            (100, 50, 1100, 650),
            cls="android.widget.FrameLayout",
            children=[
                # Overflow by 40px on right -> flagged P1
                make_node("@2", (1000, 100, 1140, 200), clickable=True, text="OverflowBtn"),
                # Overflow by 3px (within default 4px tolerance, still mostly inside) -> NOT flagged
                make_node("@3", (100, 250, 1103, 350), clickable=True, text="WithinTol"),
                # Non-interactive slight overflow by 8px -> P2
                make_node("@4", (92, 400, 300, 500), clickable=False, text="SlightText"),
                # Completely outside window (100% clipped, even though max_ov=3 <= tolerance=4) -> MUST flag P1!
                make_node("@5", (1101, 200, 1103, 300), clickable=False, text="Offscreen"),
            ],
        )
        res = LayoutAuditor(AuditConfig(clip_tolerance_px=4)).audit({"windows": [win]}, make_tree(win, root))
        clip_findings = [f for f in res.findings if f.rule == RULE_WINDOW_CLIPPING]
        self.assertEqual({f.ref for f in clip_findings}, {"@2", "@4", "@5"})
        by_ref = {f.ref: f for f in clip_findings}
        self.assertEqual(by_ref["@2"].severity, "P1")
        self.assertEqual(by_ref["@2"].metrics["overflow"]["right"], 40)
        self.assertEqual(by_ref["@4"].severity, "P2")
        self.assertEqual(by_ref["@5"].severity, "P1")
        self.assertTrue(by_ref["@5"].metrics["completelyOutside"])

    def test_detect_small_touch_target_and_distinguish_scroll_edge_clipped_items(self) -> None:
        win = make_window()
        root = make_node(
            "@1",
            (0, 0, 1920, 1080),
            cls="android.widget.FrameLayout",
            children=[
                # 50x50px @ density 2.0 = 25dp -> P1
                make_node("@2", (100, 100, 150, 150), clickable=True, desc="TinyClose"),
                # 76x100px @ density 2.0 = 38x50dp (< 44dp, >= 32dp) -> P2
                make_node("@3", (300, 100, 376, 200), clickable=True, desc="NarrowBtn"),
                # 100x100px @ density 2.0 = 50dp -> OK
                make_node("@4", (500, 100, 600, 200), clickable=True, desc="HealthyBtn"),
                # Scrollable RecyclerView containing partially scrolled bottom card & genuine tiny button
                make_node(
                    "@5",
                    (0, 300, 1920, 900),
                    cls="androidx.recyclerview.widget.RecyclerView",
                    scrollable=True,
                    children=[
                        # Wide card clipped at bottom edge of RecyclerView (height=40 < 88, width=400 >= 88) -> NOT flagged
                        make_node("@6", (40, 860, 440, 900), clickable=True, text="PartiallyScrolledCard"),
                        # Genuine tiny icon button inside RecyclerView near top edge (both axes 40x40 < 88) -> STILL flagged P1!
                        make_node("@7", (40, 300, 80, 340), clickable=True, desc="TinyIconInList"),
                    ],
                ),
            ],
        )
        res = LayoutAuditor(AuditConfig(density=2.0, min_touch_dp=44.0)).audit({"windows": [win]}, make_tree(win, root))
        small = {f.ref: f for f in res.findings if f.rule == RULE_SMALL_TOUCH_TARGET}
        self.assertEqual(set(small.keys()), {"@2", "@3", "@7"})
        self.assertEqual(small["@2"].severity, "P1")
        self.assertEqual(small["@3"].severity, "P2")
        self.assertEqual(small["@7"].severity, "P1")
        self.assertNotIn("@6", small)

        # At density=3.0 (min=132px), @4 (100x100px = 33.3dp) also becomes small
        res3 = LayoutAuditor(AuditConfig(density=3.0, min_touch_dp=44.0)).audit({"windows": [win]}, make_tree(win, root))
        small3 = {f.ref for f in res3.findings if f.rule == RULE_SMALL_TOUCH_TARGET}
        self.assertEqual(small3, {"@2", "@3", "@4", "@7"})

    def test_r8_edge_clipped_scroll_exemption_retains_info_warn_notice(self) -> None:
        """R8: edge-clipped small clickable node inside scroll container is exempt from P1/P2 finding but retains WARN."""
        win = make_window()
        root = make_node(
            "@1",
            (0, 0, 1920, 1080),
            cls="android.widget.FrameLayout",
            children=[
                make_node(
                    "@2",
                    (0, 200, 1920, 900),
                    cls="androidx.recyclerview.widget.RecyclerView",
                    scrollable=True,
                    children=[
                        # Thin wide button sitting flush at top edge of RecyclerView (400x40px < 88px height)
                        make_node("@3", (40, 200, 440, 240), clickable=True, text="EdgeThinButton"),
                    ],
                ),
            ],
        )
        res = LayoutAuditor(AuditConfig(density=2.0, min_touch_dp=44.0)).audit({"windows": [win]}, make_tree(win, root))
        small = [f for f in res.findings if f.rule == RULE_SMALL_TOUCH_TARGET]
        self.assertEqual(small, [])
        self.assertEqual(res.status, "WARN")
        self.assertEqual(res.summary()["status"], "WARN")
        self.assertTrue(
            any("@3" in w and "EdgeThinButton" in w and "top" in w for w in res.auditWarnings),
            msg=f"Expected edge-exempt warning for @3, got: {res.auditWarnings}",
        )
        self.assertEqual(res.summary()["warnings"], res.auditWarnings)

    def test_detect_clickable_overlap_scrim_exemption_and_container_dedup(self) -> None:
        win = make_window()
        root = make_node(
            "@1",
            (0, 0, 1920, 1080),
            cls="android.widget.FrameLayout",
            children=[
                # Full-window unlabeled scrim (>= 75% of window) -> MUST be exempt from overlap noise
                make_node("@20", (0, 0, 1920, 1080), cls="android.view.View", clickable=True),
                # Parent card (clickable) containing nested child button (clickable) -> MUST NOT flag
                make_node(
                    "@2",
                    (50, 50, 450, 250),
                    clickable=True,
                    desc="CardContainer",
                    children=[
                        make_node("@3", (320, 100, 420, 200), clickable=True, desc="PlayInCard"),
                    ],
                ),
                # Sibling A & B overlapping 80% of B -> MUST flag P1 (single pair)
                make_node("@4", (600, 100, 800, 220), clickable=True, text="SiblingA"),
                make_node("@5", (620, 100, 720, 220), clickable=True, text="SiblingB"),
                # Non-scrim clickable container overlapping 3 buttons -> merged into ONE deduplicated finding!
                make_node("@10", (50, 600, 950, 800), clickable=True, text="OverlayPanel"),
                make_node("@11", (80, 620, 220, 740), clickable=True, text="UnderBtn1"),
                make_node("@12", (260, 620, 400, 740), clickable=True, text="UnderBtn2"),
                make_node("@13", (440, 620, 580, 740), clickable=True, text="UnderBtn3"),
                # Exempt by viewId
                make_node("@8", (1200, 400, 1400, 520), clickable=True, text="ExemptBase"),
                make_node(
                    "@9",
                    (1210, 400, 1390, 520),
                    clickable=True,
                    view_id="com.demo.app:id/exempt_overlay",
                    text="ExemptTop",
                ),
            ],
        )
        cfg = AuditConfig(overlap_exempt_ids=("exempt_overlay",))
        res = LayoutAuditor(cfg).audit({"windows": [win]}, make_tree(win, root))
        overlaps = [f for f in res.findings if f.rule == RULE_CLICKABLE_OVERLAP]
        self.assertEqual(len(overlaps), 2)
        refs_seen = {f.ref for f in overlaps}
        self.assertIn("@10", refs_seen)
        merged = [f for f in overlaps if f.ref == "@10"][0]
        self.assertEqual(merged.metrics["mergedOverlapCount"], 3)
        self.assertEqual(set(merged.metrics["overlappedRefs"]), {"@11", "@12", "@13"})
        single = [f for f in overlaps if f.ref != "@10"][0]
        self.assertEqual({single.ref, single.relatedRef}, {"@4", "@5"})

    def test_empty_tree_fails_and_truncated_tree_warns(self) -> None:
        empty_res = LayoutAuditor().audit({"windows": []}, {"ok": True, "windows": []})
        self.assertTrue(empty_res.empty_tree)
        self.assertEqual(empty_res.status, "FAIL")
        self.assertEqual(empty_res.summary()["status"], "FAIL")

        win = make_window()
        root = make_node(
            "@1",
            (0, 0, 1920, 1080),
            cls="android.widget.FrameLayout",
            children=[make_node("@2", (100, 100, 300, 220), clickable=True, text="Home")],
        )
        trunc_res = LayoutAuditor().audit({"windows": [win]}, make_tree(win, root, truncated=True))
        self.assertTrue(trunc_res.truncated)
        self.assertEqual(trunc_res.status, "WARN")
        self.assertEqual(trunc_res.summary()["status"], "WARN")

    def test_detect_missing_a11y_label_and_child_text_exemption(self) -> None:
        win = make_window()
        root = make_node(
            "@1",
            (0, 0, 1920, 1080),
            cls="android.widget.FrameLayout",
            children=[
                make_node("@2", (100, 100, 220, 220), cls="android.widget.ImageButton", clickable=True),
                make_node(
                    "@3",
                    (300, 100, 520, 220),
                    cls="android.widget.LinearLayout",
                    clickable=True,
                    children=[
                        make_node("@4", (310, 110, 500, 210), cls="android.widget.TextView", text="Settings"),
                    ],
                ),
                make_node("@5", (600, 100, 720, 220), cls="android.widget.ImageButton", clickable=True, desc="Favorite"),
            ],
        )
        res = LayoutAuditor().audit({"windows": [win]}, make_tree(win, root))
        a11y = [f for f in res.findings if f.rule == RULE_MISSING_A11Y_LABEL]
        self.assertEqual(len(a11y), 1)
        self.assertEqual(a11y[0].ref, "@2")
        self.assertEqual(a11y[0].severity, "P2")

    def test_clean_layout_produces_zero_findings(self) -> None:
        win = make_window()
        root = make_node(
            "@1",
            (0, 0, 1920, 1080),
            cls="android.widget.FrameLayout",
            children=[
                make_node("@2", (100, 100, 300, 220), clickable=True, text="Home"),
                make_node("@3", (400, 100, 600, 220), clickable=True, desc="Search"),
            ],
        )
        res = LayoutAuditor().audit({"windows": [win]}, make_tree(win, root))
        self.assertEqual(res.findings, [])
        self.assertEqual(res.status, "PASS")

    def test_merge_bounds_from_windows_response(self) -> None:
        win_valid = make_window(wid=10, bounds=(0, 0, 800, 600))
        win_zero = make_window(wid=10, bounds=(0, 0, 0, 0))
        root = make_node(
            "@1",
            (0, 0, 800, 600),
            cls="android.widget.FrameLayout",
            children=[make_node("@2", (750, 100, 900, 220), clickable=True, text="Clipped")],
        )
        res = LayoutAuditor().audit({"windows": [win_valid]}, make_tree(win_zero, root))
        self.assertTrue(any(f.rule == RULE_WINDOW_CLIPPING and f.ref == "@2" for f in res.findings))


class FlowRecorderTest(unittest.TestCase):
    def test_semantic_priority_scroll_direction_window_wait_and_redaction(self) -> None:
        win = make_window(wid=10, pkg="com.demo.app", bounds=(0, 0, 1920, 1080))
        root = make_node(
            "@1",
            (0, 0, 1920, 1080),
            cls="android.widget.FrameLayout",
            children=[
                make_node(
                    "@2",
                    (100, 100, 300, 220),
                    view_id="com.demo.app:id/btn_search",
                    desc="Search Icon",
                    text="Search",
                    clickable=True,
                ),
                make_node(
                    "@3",
                    (400, 100, 600, 220),
                    desc="Profile Menu",
                    text="Me",
                    clickable=True,
                ),
                make_node(
                    "@4",
                    (100, 300, 700, 420),
                    cls="android.widget.EditText",
                    view_id="com.demo.app:id/et_query",
                    editable=True,
                    focused=True,
                ),
                make_node(
                    "@5",
                    (100, 450, 1800, 1000),
                    cls="androidx.recyclerview.widget.RecyclerView",
                    view_id="com.demo.app:id/rv_feed",
                    scrollable=True,
                ),
                make_node(
                    "@6",
                    (1620, 490, 1820, 590),
                    cls="android.widget.ImageView",
                    clickable=True,
                ),
                make_node(
                    "@7",
                    (100, 200, 700, 280),
                    cls="android.widget.EditText",
                    view_id="com.demo.app:id/et_password",
                    editable=True,
                    password=True,
                ),
            ],
        )
        snap = make_tree(win, root, ts=1000)

        events = [
            {
                "seq": 1,
                "timestampMs": 1050,
                "eventType": "TYPE_WINDOW_STATE_CHANGED",
                "packageName": "com.demo.app",
                "className": "com.demo.app.MainActivity",
                "windowId": 10,
                "text": "DemoHome",
            },
            {
                "seq": 2,
                "timestampMs": 1060,
                "eventType": "TYPE_WINDOW_STATE_CHANGED",
                "packageName": "com.demo.app",
                "className": "android.widget.Toast",
                "windowId": 10,
                "text": "Loaded",
            },
            {
                "seq": 3,
                "timestampMs": 1100,
                "eventType": "TYPE_VIEW_CLICKED",
                "packageName": "com.demo.app",
                "className": "android.widget.Button",
                "windowId": 10,
                "text": "Search",
            },
            {
                "seq": 4,
                "timestampMs": 1200,
                "eventType": "TYPE_VIEW_CLICKED",
                "packageName": "com.demo.app",
                "className": "android.widget.Button",
                "windowId": 10,
                "text": "Profile Menu",
            },
            {
                "seq": 5,
                "timestampMs": 1300,
                "eventType": "TYPE_VIEW_TEXT_CHANGED",
                "packageName": "com.demo.app",
                "className": "android.widget.EditText",
                "windowId": 10,
                "text": "PI",
            },
            {
                "seq": 6,
                "timestampMs": 1500,
                "eventType": "TYPE_VIEW_TEXT_CHANGED",
                "packageName": "com.demo.app",
                "className": "android.widget.EditText",
                "windowId": 10,
                "text": "PICO XR",
            },
            # Device EventDto.direction="up" -> must map to "backward"!
            {
                "seq": 7,
                "timestampMs": 1700,
                "eventType": "TYPE_VIEW_SCROLLED",
                "packageName": "com.demo.app",
                "className": "androidx.recyclerview.widget.RecyclerView",
                "windowId": 10,
                "direction": "up",
            },
            {
                "seq": 8,
                "timestampMs": 1900,
                "eventType": "TYPE_VIEW_SCROLLED",
                "packageName": "com.demo.app",
                "className": "androidx.recyclerview.widget.RecyclerView",
                "windowId": 10,
                "direction": "up",
            },
            # Device EventDto.direction="down" -> "forward"
            {
                "seq": 9,
                "timestampMs": 2000,
                "eventType": "TYPE_VIEW_SCROLLED",
                "packageName": "com.demo.app",
                "className": "androidx.recyclerview.widget.RecyclerView",
                "windowId": 10,
                "direction": "down",
            },
            {
                "seq": 10,
                "timestampMs": 2200,
                "eventType": "TYPE_VIEW_CLICKED",
                "packageName": "com.demo.app",
                "className": "android.widget.ImageView",
                "windowId": 10,
                "text": None,
            },
            {
                "seq": 11,
                "timestampMs": 2400,
                "eventType": "TYPE_VIEW_TEXT_CHANGED",
                "packageName": "com.demo.app",
                "className": "android.widget.EditText",
                "viewId": "com.demo.app:id/et_password",
                "windowId": 10,
                "text": "MySuperSecretPwd!",
                "isPassword": True,
            },
        ]

        # Default behavior: window wait pkg-only, inputs redacted, password force-redacted
        steps = normalize_events_to_steps(events, [snap])
        actions = [s["action"] for s in steps]
        self.assertEqual(actions, ["wait", "click", "click", "type", "scroll", "scroll", "click", "type"])

        # Step 1: window wait uses ONLY pkg by default (no brittle title 'contains')
        self.assertEqual(steps[0]["selector"], {"pkg": "com.demo.app"})

        # Step 2 & 3: selector priority id > desc
        self.assertEqual(steps[1]["selector"]["id"], "com.demo.app:id/btn_search")
        self.assertEqual(steps[2]["selector"]["desc"], "Profile Menu")

        # Step 4: normal input redacted by default
        self.assertEqual(steps[3]["text"], "<REDACTED_INPUT>")
        self.assertTrue(steps[3]["redacted"])
        self.assertNotIn("PICO XR", json.dumps(steps[3]))

        # Step 5 & 6: EventDto.direction adaptation (up -> backward, down -> forward)
        self.assertEqual(steps[4]["direction"], "backward")
        self.assertEqual(steps[5]["direction"], "forward")

        # Step 7: unlabeled ImageView -> rel_x / rel_y
        rel_sel = steps[6]["selector"]
        self.assertAlmostEqual(rel_sel["rel_x"], 1720.0 / 1920.0, places=3)
        self.assertAlmostEqual(rel_sel["rel_y"], 0.5, places=3)

        # Step 8: password input force-redacted
        self.assertEqual(steps[7]["text"], "<REDACTED_PASSWORD>")
        self.assertTrue(steps[7]["sensitive"])
        self.assertNotIn("MySuperSecretPwd!", json.dumps(steps))

        # Opt-in include_window_title=True & redact_inputs=False: non-password text kept, password STILL redacted!
        steps_plain = normalize_events_to_steps(events, [snap], include_window_title=True, redact_inputs=False)
        self.assertEqual(steps_plain[0]["selector"]["contains"], "DemoHome")
        self.assertEqual(steps_plain[3]["text"], "PICO XR")
        self.assertEqual(steps_plain[7]["text"], "<REDACTED_PASSWORD>")
        self.assertNotIn("MySuperSecretPwd!", json.dumps(steps_plain))

    def test_r2_compose_no_id_input_never_leaks_plaintext_in_selector_or_description(self) -> None:
        """R2: recording text input on a Compose field without viewId/contentDesc never puts plaintext in selector or description."""
        win = make_window(wid=20, pkg="com.compose.app", bounds=(0, 0, 1280, 720))
        root = make_node(
            "@1",
            (0, 0, 1280, 720),
            wid=20,
            pkg="com.compose.app",
            cls="android.widget.FrameLayout",
            children=[
                # First Compose input (no viewId, no contentDesc, has typed text)
                make_node(
                    "@2",
                    (100, 100, 700, 180),
                    wid=20,
                    pkg="com.compose.app",
                    cls="android.widget.EditText",
                    text="ComposeSecret1",
                    editable=True,
                    focused=False,
                ),
                # Second Compose input (no viewId, no contentDesc, password=True, has typed text)
                make_node(
                    "@3",
                    (100, 220, 700, 300),
                    wid=20,
                    pkg="com.compose.app",
                    cls="android.widget.EditText",
                    text="ComposePwd999!",
                    editable=True,
                    focused=True,
                    password=True,
                ),
            ],
        )
        snap = make_tree(win, root, ts=1000)
        events = [
            {
                "seq": 1,
                "timestampMs": 1100,
                "eventType": "TYPE_VIEW_TEXT_CHANGED",
                "packageName": "com.compose.app",
                "className": "android.widget.EditText",
                "windowId": 20,
                "text": "ComposeSecret",
            },
            {
                "seq": 2,
                "timestampMs": 1300,
                "eventType": "TYPE_VIEW_TEXT_CHANGED",
                "packageName": "com.compose.app",
                "className": "android.widget.EditText",
                "windowId": 20,
                "text": "ComposeSecret1",
            },
            {
                "seq": 3,
                "timestampMs": 4500,
                "eventType": "TYPE_VIEW_TEXT_CHANGED",
                "packageName": "com.compose.app",
                "className": "android.widget.EditText",
                "windowId": 20,
                "text": "ComposePwd999!",
                "isPassword": True,
            },
            # Input event with no viewId, no desc, and no className (and no matched node) -> focused strategy (omits selector)
            {
                "seq": 4,
                "timestampMs": 8000,
                "eventType": "TYPE_VIEW_TEXT_CHANGED",
                "packageName": "com.unmatched.compose",
                "windowId": 999,
                "text": "FocusedOnlySecret",
            },
        ]

        # Default (redact_inputs=True)
        steps = normalize_events_to_steps(events, [snap], include_window_waits=False)
        self.assertEqual(len(steps), 3)
        serialized = json.dumps(steps, ensure_ascii=False)
        self.assertNotIn("ComposeSecret", serialized)
        self.assertNotIn("ComposePwd999!", serialized)
        self.assertNotIn("FocusedOnlySecret", serialized)

        # Step 1: merged Compose input uses className (+ pkg), NEVER text!
        self.assertEqual(steps[0]["action"], "type")
        self.assertNotIn("text", steps[0]["selector"])
        self.assertEqual(steps[0]["selector"]["className"], "android.widget.EditText")
        self.assertEqual(steps[0]["selector"]["pkg"], "com.compose.app")

        # Step 2: second EditText disambiguated via index=1, NEVER text!
        self.assertEqual(steps[1]["action"], "type")
        self.assertNotIn("text", steps[1]["selector"])
        self.assertEqual(steps[1]["selector"]["className"], "android.widget.EditText")
        self.assertEqual(steps[1]["selector"]["index"], 1)
        self.assertEqual(steps[1]["text"], "<REDACTED_PASSWORD>")

        # Step 3: no viewId/desc/className -> focused strategy (no selector)
        steps_focused = normalize_events_to_steps([events[3]], [], include_window_waits=False)
        self.assertEqual(len(steps_focused), 1)
        self.assertEqual(steps_focused[0]["action"], "type")
        self.assertNotIn("selector", steps_focused[0])
        self.assertNotIn("FocusedOnlySecret", json.dumps(steps_focused, ensure_ascii=False))

        # Even with redact_inputs=False, selector & description MUST NOT contain plaintext input!
        steps_plain = normalize_events_to_steps(events, [snap], include_window_waits=False, redact_inputs=False)
        for st in steps_plain:
            self.assertNotIn("text", st.get("selector") or {})
            self.assertNotIn("ComposeSecret", st["description"])
            self.assertNotIn("ComposePwd999!", st["description"])
            self.assertNotIn("FocusedOnlySecret", st["description"])
        self.assertNotIn("ComposePwd999!", json.dumps(steps_plain, ensure_ascii=False))


class BaselineAndReportSecurityTest(unittest.TestCase):
    def test_parse_png_stdlib_diff_and_zero_percent_unchanged(self) -> None:
        png_a = make_png(120, 80, (10, 20, 30))
        png_b = make_png(120, 80, (200, 40, 40))
        png_big = make_png(160, 90, (10, 20, 30))

        info = parse_image_info(png_a)
        self.assertEqual(info["format"], "png")
        self.assertEqual(info["width"], 120)
        self.assertEqual(info["height"], 80)

        with tempfile.TemporaryDirectory() as td:
            bdir = Path(td)
            (bdir / "same.png").write_bytes(png_a)
            (bdir / "changed.png").write_bytes(png_a)
            (bdir / "resized.png").write_bytes(png_a)

            def mk_scene(slug: str, raw: bytes) -> Dict[str, Any]:
                return {"scene": slug, "slug": slug, "screenshotBase64": base64.b64encode(raw).decode("ascii")}

            r_same = compare_with_baseline(mk_scene("same", png_a), td, use_pillow=False)
            assert r_same is not None
            self.assertEqual(r_same.status, "unchanged")

            r_chg = compare_with_baseline(mk_scene("changed", png_b), td, use_pillow=False)
            assert r_chg is not None
            self.assertEqual(r_chg.status, "changed")

            # Simulate Pillow reporting 0.0% pixel diff on different-hash bytes -> MUST be "unchanged"
            with mock.patch("qa.reporter._try_pillow_pixel_diff", return_value=(0.0, 0, 9600, None)):
                r_zero = compare_with_baseline(mk_scene("changed", png_b), td, use_pillow=True)
                assert r_zero is not None
                self.assertEqual(r_zero.status, "unchanged")
                self.assertEqual(r_zero.diffPercent, 0.0)

            r_sz = compare_with_baseline(mk_scene("resized", png_big), td, use_pillow=False)
            assert r_sz is not None
            self.assertEqual(r_sz.status, "size_changed")

            r_new = compare_with_baseline(mk_scene("brand_new", png_a), td, use_pillow=False)
            assert r_new is not None
            self.assertEqual(r_new.status, "new")

    def test_html_report_xss_mime_base64_lfi_and_csp(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            report_dir = root / "reports"
            report_dir.mkdir()
            outside_png = root / "outside_secret.png"
            outside_png.write_bytes(make_png(16, 16, (255, 0, 0)))

            svg_b64 = base64.b64encode(b"<svg onload=alert(1)></svg>").decode("ascii")
            crafted_report = {
                "runId": "run-sec-1",
                "flowName": "sec-test",
                "summary": {"overallStatus": "PASS", "sceneCount": 3, "p1Findings": 0, "p2Findings": 0},
                "steps": [],
                "scenes": [
                    {
                        "scene": "svg_xss",
                        "slug": "svg_xss",
                        "screenshotBase64": svg_b64,
                        "screenshotMeta": {"mimeType": "image/svg+xml\" onerror=\"alert(1)"},
                        "audit": {"findings": []},
                    },
                    {
                        "scene": "bad_b64",
                        "slug": "bad_b64",
                        "screenshotBase64": "not!valid!base64\" onclick=\"alert(1)",
                        "screenshotMeta": {"mimeType": "image/png"},
                        "audit": {"findings": []},
                    },
                    {
                        "scene": "lfi_attempt",
                        "slug": "lfi_attempt",
                        "screenshotBase64": None,
                        "screenshotFile": str(outside_png),
                        "screenshotMeta": {"mimeType": "image/png"},
                        "audit": {"findings": []},
                    },
                ],
            }
            out_html = report_dir / "out.html"
            html_text = generate_html_report(crafted_report, output_path=str(out_html), allowed_dir=report_dir)
            self.assertIn('http-equiv="Content-Security-Policy"', html_text)
            m = re.search(r'<script type="application/json" id="picocu-report-data">(.*?)</script>', html_text, re.DOTALL)
            assert m is not None
            embedded = json.loads(m.group(1))
            for sc in embedded["scenes"]:
                self.assertIsNone(sc["screenshotBase64"])
                self.assertIsNone(sc["screenshotMeta"].get("mimeType"))

    def test_r1_html_placeholder_single_pass_and_overall_status_whitelist(self) -> None:
        """R1: single-pass re.sub blocks secondary placeholder injection XSS and whitelists overallStatus."""
        malicious_report = {
            "runId": "run-r1-xss",
            "flowName": "Flow __REPORT_JSON__ __OVERALL__",
            "summary": {
                "overallStatus": "__REPORT_JSON__",
                "sceneCount": 1,
                "p1Findings": 0,
                "p2Findings": 0,
            },
            "steps": [],
            "scenes": [
                {
                    "scene": "payload_scene",
                    "slug": "payload_scene",
                    "audit": {"findings": []},
                }
            ],
        }
        html_text = generate_html_report(
            malicious_report,
            title='Title __REPORT_JSON__ " onclick="alert(1)',
        )
        # Invalid overallStatus "__REPORT_JSON__" MUST downgrade to FAIL
        body_match = re.search(r"<body\b([^>]*)>", html_text)
        assert body_match is not None
        body_attrs = body_match.group(1)
        self.assertIn('data-overall="FAIL"', body_attrs)
        self.assertNotIn("run-r1-xss", body_attrs)
        self.assertNotIn("onclick", body_attrs)
        self.assertIn('<span id="overall-badge" class="badge badge-FAIL">FAIL</span>', html_text)

        # Title placeholder "__REPORT_JSON__" MUST NOT expand into embedded JSON!
        title_match = re.search(r"<title>(.*?)</title>", html_text, re.DOTALL)
        assert title_match is not None
        self.assertIn("__REPORT_JSON__", title_match.group(1))
        self.assertNotIn("run-r1-xss", title_match.group(1))

        # Any other illegal overallStatus (e.g. XSS payload or unknown string) also downgrades to FAIL
        for bad_status in ('PASS" onload="alert(1)', "INVALID", "", 123):
            rep = {
                "runId": "r1-bad",
                "flowName": "t",
                "summary": {"overallStatus": bad_status, "sceneCount": 0, "p1Findings": 0, "p2Findings": 0},
                "steps": [],
                "scenes": [],
            }
            out = generate_html_report(rep)
            self.assertIn('data-overall="FAIL"', out)
            self.assertNotIn("onload=", out)

        # Valid whitelisted statuses PASS / WARN / FAIL are preserved
        for valid_status in ("PASS", "WARN", "FAIL"):
            rep = {
                "runId": "r1-ok",
                "flowName": "t",
                "summary": {"overallStatus": valid_status, "sceneCount": 0, "p1Findings": 0, "p2Findings": 0},
                "steps": [],
                "scenes": [],
            }
            out = generate_html_report(rep)
            self.assertIn(f'data-overall="{valid_status}"', out)
            self.assertIn(f'class="badge badge-{valid_status}"', out)

    def test_display_mode_thumbnail_overlay_scaling_and_chinese_slug(self) -> None:
        slug_home = slugify_scene("首页")
        slug_settings = slugify_scene("设置")
        self.assertTrue(slug_home.startswith("首页_"))
        self.assertTrue(slug_settings.startswith("设置_"))
        self.assertNotEqual(slug_home, slug_settings)
        self.assertEqual(slug_home, slugify_scene("首页"))  # stable hash

        # Display mode screenshot downscaled 2x (display 1280x720 -> thumbnail 640x360)
        from qa.reporter import _compute_overlay_rect

        scene = {
            "screenshotMeta": {
                "mode": "display",
                "width": 640,
                "height": 360,
                "displayWidth": 1280,
                "displayHeight": 720,
            },
            "windows": [{"bounds": {"left": 0, "top": 0, "right": 1280, "bottom": 720}}],
        }
        finding = {
            "bounds": {"left": 640, "top": 360, "right": 960, "bottom": 540},
            "windowBounds": {"left": 0, "top": 0, "right": 1280, "bottom": 720},
        }
        ov = _compute_overlay_rect(finding, scene)
        self.assertAlmostEqual(ov["leftPct"], 50.0, places=2)
        self.assertAlmostEqual(ov["topPct"], 50.0, places=2)
        self.assertAlmostEqual(ov["widthPct"], 25.0, places=2)
        self.assertAlmostEqual(ov["heightPct"], 25.0, places=2)
        self.assertAlmostEqual(ov["scaleX"], 0.5, places=2)


class SecurityAuthAndTransportTest(unittest.TestCase):
    def test_token_precedence_control_chars_and_public_http_refusal(self) -> None:
        secret_file = "FILE_SECRET_TOKEN_11111"
        secret_env = "ENV_SECRET_TOKEN_22222"
        secret_explicit = "EXPLICIT_TOKEN_33333"

        with tempfile.TemporaryDirectory() as td:
            tf = Path(td) / "token.txt"
            tf.write_text(f"# comment\n\n  {secret_file}  \n", encoding="utf-8")

            # Precedence: explicit token > explicit token_file > PICOCU_TOKEN > PICOCU_TOKEN_FILE
            env = {"PICOCU_TOKEN": secret_env, "PICOCU_TOKEN_FILE": str(tf)}
            self.assertEqual(load_token(token=secret_explicit, token_file=str(tf), env=env), secret_explicit)
            self.assertEqual(load_token(token_file=str(tf), env=env), secret_file)
            self.assertEqual(load_token(env=env), secret_env)
            self.assertEqual(load_token(env={"PICOCU_TOKEN_FILE": str(tf)}), secret_file)

        # Control characters / spaces rejected
        for bad_tok in ("abc\r\ndef", "abc\x00def", "abc def", "tok\t123"):
            with self.assertRaises(PicoQAError):
                load_token(token=bad_tok, env={})
            with self.assertRaises(PicoQAError):
                PicoClient("http://127.0.0.1:18765", token=bad_tok)

        # Public plaintext HTTP refuses Bearer token; HTTPS allowed
        with self.assertRaises(PicoQAError):
            PicoClient("http://198.51.100.10:18768", token="mock-token")
        with self.assertRaises(PicoQAError):
            PicoClient("http://example.com:18768", token="mock-token")
        c_https = PicoClient("https://198.51.100.10:18768", token="mock-token")
        self.assertTrue(c_https.has_auth)

        # Redaction
        client = PicoClient("http://user:pass@127.0.0.1:18765?token=leakme", token=secret_file)
        self.assertNotIn(secret_file, repr(client))
        self.assertNotIn("pass", client.safe_base_url)
        self.assertNotIn("leakme", sanitize_url("http://127.0.0.1:18765/v1/health?token=leakme"))
        self.assertIn("<redacted-host>", sanitize_url("http://192.0.2.10:18768/v1/health", mask_host=True))
        self.assertNotIn("192.0.2.10", sanitize_url("http://192.0.2.10:18768/v1/health", mask_host=True))

    def test_bypass_http_proxy_and_reject_302_cross_host_redirect(self) -> None:
        token = "mock-proxy"
        trap_hits: List[Dict[str, Any]] = []

        class TrapHandler(BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: Any) -> None:
                return

            def do_GET(self) -> None:
                trap_hits.append({"path": self.path, "auth": self.headers.get("Authorization")})
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'{"ok":true}')

        trap_srv = ThreadingHTTPServer(("127.0.0.1", 0), TrapHandler)
        trap_port = trap_srv.server_address[1]
        threading.Thread(target=trap_srv.serve_forever, daemon=True).start()

        class PrimaryHandler(BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: Any) -> None:
                return

            def do_GET(self) -> None:
                if self.path == "/v1/redirect":
                    self.send_response(302)
                    self.send_header("Location", f"http://127.0.0.1:{trap_port}/steal")
                    self.end_headers()
                    return
                body = b'{"ok":true,"direct":true}'
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        prim_srv = ThreadingHTTPServer(("127.0.0.1", 0), PrimaryHandler)
        prim_port = prim_srv.server_address[1]
        threading.Thread(target=prim_srv.serve_forever, daemon=True).start()

        try:
            with mock.patch.dict(
                os.environ,
                {
                    "HTTP_PROXY": f"http://127.0.0.1:{trap_port}",
                    "http_proxy": f"http://127.0.0.1:{trap_port}",
                },
            ):
                client = PicoClient(f"http://127.0.0.1:{prim_port}", token=token)
                # 1. Must bypass HTTP_PROXY and talk directly to primary server
                res = client.health()
                self.assertTrue(res["direct"])
                self.assertEqual(trap_hits, [])

                # 2. Must reject 302 redirect and NEVER send token to redirect target
                with self.assertRaises(PicoQAError) as ctx:
                    client.request_json("GET", "/v1/redirect")
                self.assertIn("302", str(ctx.exception))
                self.assertEqual(trap_hits, [])
        finally:
            prim_srv.shutdown()
            prim_srv.server_close()
            trap_srv.shutdown()
            trap_srv.server_close()


class _MockPicoState:
    def __init__(self, expected_token: str) -> None:
        self.expected_token = expected_token
        self.win_bounds = (0, 0, 1280, 720)
        self.snapshot_id = 1
        self.actions_received: List[Dict[str, Any]] = []
        self.launches_received: List[Dict[str, Any]] = []
        self.waits_received: List[Dict[str, Any]] = []
        self.screenshots_received: List[Dict[str, Any]] = []
        self.tree_queries_received: List[Dict[str, str]] = []
        self.events_poll_count = 0
        self.png_bytes = make_png(1280, 720, (25, 45, 90))
        self.screenshot_content_type = "image/png"
        self.screenshot_window_id_header: Optional[str] = "42"
        self.screenshot_mode_override: Optional[str] = None
        self.screenshot_fallback_header: Optional[str] = None
        self.wait_node_override: Optional[Dict[str, Any]] = None
        self.tree_truncated = False
        self.tree_empty = False
        self.dialog_gone = True
        self.typed_text = ""

    def current_window(self) -> Dict[str, Any]:
        return make_window(wid=42, pkg="com.demo.spatial", bounds=self.win_bounds, title="SpatialApp")

    def current_windows_list(self) -> List[Dict[str, Any]]:
        return [
            self.current_window(),
            make_window(wid=99, pkg="com.other.app", bounds=(0, 0, 600, 400), title="OtherApp", active=False),
        ]

    def current_tree(self) -> Dict[str, Any]:
        if self.tree_empty:
            return {
                "ok": True,
                "snapshotId": self.snapshot_id,
                "timestampMs": 2000,
                "totalNodes": 0,
                "truncated": False,
                "windows": [],
            }
        win = self.current_window()
        root = make_node(
            "@1",
            self.win_bounds,
            wid=42,
            pkg="com.demo.spatial",
            cls="android.widget.FrameLayout",
            children=[
                make_node(
                    "@2",
                    (40, 40, 220, 140),
                    wid=42,
                    pkg="com.demo.spatial",
                    view_id="com.demo.spatial:id/btn_search",
                    desc="Search",
                    text="Search",
                    clickable=True,
                ),
                make_node(
                    "@3",
                    (260, 40, 760, 140),
                    wid=42,
                    pkg="com.demo.spatial",
                    cls="android.widget.EditText",
                    view_id="com.demo.spatial:id/et_input",
                    text=self.typed_text or "Ready",
                    editable=True,
                    focused=True,
                ),
                make_node(
                    "@4",
                    (800, 50, 840, 90),
                    wid=42,
                    pkg="com.demo.spatial",
                    cls="android.widget.ImageButton",
                    clickable=True,
                ),
                make_node(
                    "@5",
                    (1200, 200, 1340, 320),
                    wid=42,
                    pkg="com.demo.spatial",
                    text="ClippedAction",
                    clickable=True,
                ),
                make_node(
                    "@6",
                    (100, 300, 100, 360),
                    wid=42,
                    pkg="com.demo.spatial",
                    text="CollapsedBtn",
                    clickable=True,
                ),
                make_node(
                    "@7",
                    (40, 400, 1200, 680),
                    wid=42,
                    pkg="com.demo.spatial",
                    cls="androidx.recyclerview.widget.RecyclerView",
                    view_id="com.demo.spatial:id/rv_items",
                    scrollable=True,
                ),
            ],
        )
        return make_tree(win, root, ts=2000, snapshot_id=self.snapshot_id, truncated=self.tree_truncated)


def _start_mock_server(state: _MockPicoState) -> Tuple[ThreadingHTTPServer, str]:
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:
            return

        def _send_json(self, code: int, payload: Dict[str, Any]) -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _check_auth(self) -> bool:
            auth = self.headers.get("Authorization", "")
            if auth != f"Bearer {state.expected_token}":
                self._send_json(401, {"ok": False, "error": "Unauthorized"})
                return False
            return True

        def do_GET(self) -> None:
            if not self._check_auth():
                return
            parsed = urllib.parse.urlsplit(self.path)
            query = {k: v[-1] for k, v in urllib.parse.parse_qs(parsed.query).items()}
            if parsed.path == "/v1/health":
                self._send_json(200, {"ok": True, "version": "0.3.0", "serviceConnected": True})
                return
            if parsed.path == "/v1/windows":
                wins = state.current_windows_list()
                self._send_json(200, {"ok": True, "count": len(wins), "activeWindowId": 42, "windows": wins})
                return
            if parsed.path == "/v1/tree":
                state.tree_queries_received.append(query)
                state.snapshot_id += 1
                self._send_json(200, state.current_tree())
                return
            if parsed.path == "/v1/events":
                state.events_poll_count += 1
                if state.events_poll_count == 1:
                    self._send_json(200, {"ok": True, "count": 0, "events": []})
                else:
                    evs = [
                        {
                            "seq": 101,
                            "timestampMs": 2050,
                            "eventType": "TYPE_VIEW_CLICKED",
                            "packageName": "com.demo.spatial",
                            "className": "android.widget.Button",
                            "windowId": 42,
                            "text": "Search",
                        }
                    ]
                    self._send_json(200, {"ok": True, "count": len(evs), "events": evs})
                return
            if parsed.path == "/v1/screenshot":
                state.screenshots_received.append(query)
                raw = state.png_bytes
                self.send_response(200)
                self.send_header("Content-Type", state.screenshot_content_type)
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("X-PicoCU-Mode", state.screenshot_mode_override or query.get("mode", "window"))
                self.send_header("X-PicoCU-Width", str(state.win_bounds[2] - state.win_bounds[0]))
                self.send_header("X-PicoCU-Height", str(state.win_bounds[3] - state.win_bounds[1]))
                if state.screenshot_window_id_header is not None:
                    self.send_header("X-PicoCU-WindowId", state.screenshot_window_id_header)
                if state.screenshot_fallback_header is not None:
                    self.send_header("X-PicoCU-Fallback", state.screenshot_fallback_header)
                self.end_headers()
                self.wfile.write(raw)
                return
            self._send_json(404, {"ok": False, "error": "Not found"})

        def do_POST(self) -> None:
            if not self._check_auth():
                return
            length = int(self.headers.get("Content-Length", "0"))
            body = self.rfile.read(length) if length > 0 else b"{}"
            payload = json.loads(body.decode("utf-8"))
            parsed = urllib.parse.urlsplit(self.path)

            if parsed.path == "/v1/launch":
                pkg = (payload.get("package") or "").strip()
                if not pkg:
                    self._send_json(400, {"ok": False, "error": "Missing 'package' field"})
                    return
                state.launches_received.append(payload)
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "package": pkg,
                        "activity": payload.get("activity"),
                        "clearTask": bool(payload.get("clearTask", False)),
                        "detail": f"launched {pkg}",
                    },
                )
                return

            if parsed.path == "/v1/action":
                state.actions_received.append(payload)
                atype = str(payload.get("type") or "").lower()
                # Strictly align with real ActionExecutor: unknown actions return 400!
                if atype not in VALID_DEVICE_ACTIONS:
                    self._send_json(400, {"ok": False, "action": atype, "detail": f"Unknown action type: {atype}"})
                    return

                q = payload.get("query") or {}
                if q.get("ref") and q.get("snapshotId") != state.snapshot_id:
                    self._send_json(
                        400,
                        {
                            "ok": False,
                            "action": atype,
                            "detail": f"Ref '{q.get('ref')}' requires current snapshotId={state.snapshot_id}",
                        },
                    )
                    return

                if atype == "click_node" and q.get("text") == "NonExistentBanner":
                    self._send_json(400, {"ok": False, "action": "click_node", "detail": "No matching node found"})
                    return
                if atype == "set_text":
                    state.typed_text = str(payload.get("text") or "")
                self._send_json(200, {"ok": True, "action": atype, "detail": "ok", "matchedRef": q.get("ref") or "@2"})
                return

            if parsed.path == "/v1/wait":
                state.waits_received.append(payload)
                q = payload.get("query") or {}
                gone = bool(payload.get("gone", False))
                if q.get("text") in ("NonExistentBanner", "MissingInput") or q.get("viewId") == "com.demo.spatial:id/missing":
                    matched = gone
                elif q.get("viewId") == "com.demo.spatial:id/loading_spinner":
                    matched = gone and state.dialog_gone
                else:
                    matched = not gone
                code = 200 if matched else 408
                wait_body: Dict[str, Any] = {
                    "ok": matched,
                    "matched": matched,
                    "elapsedMs": 12,
                    "detail": "matched" if matched else "timed out",
                }
                if matched and state.wait_node_override is not None:
                    wait_body["node"] = dict(state.wait_node_override)
                self._send_json(code, wait_body)
                return

            self._send_json(404, {"ok": False, "error": "Not found"})

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, f"http://127.0.0.1:{port}"


class MockHttpEndToEndTest(unittest.TestCase):
    def setUp(self) -> None:
        self.secret = "mock-qa-e2e"
        self.state = _MockPicoState(expected_token=self.secret)
        self.server, self.base_url = _start_mock_server(self.state)

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()

    def test_auth_rejected_without_token_and_unknown_action_returns_400(self) -> None:
        client = PicoClient(self.base_url, token=None)
        with self.assertRaises(PicoQAError) as ctx:
            client.windows()
        self.assertIn("401", str(ctx.exception))

        auth_client = PicoClient(self.base_url, token=self.secret)
        status, resp = auth_client.action({"type": "launch", "text": "com.demo.spatial"})
        self.assertEqual(status, 400)
        self.assertFalse(resp["ok"])

    def test_flow_validation_and_bilispace_compatibility(self) -> None:
        client = PicoClient(self.base_url, token=self.secret)
        replayer = FlowReplayer(client=client)

        with self.assertRaises(PicoQAError):
            replayer.run_flow({"name": "no-ver", "steps": [{"action": "sleep", "ms": 1}]})
        with self.assertRaises(PicoQAError):
            replayer.run_flow({"schema_version": 2, "steps": [{"action": "sleep", "ms": 1}]})
        with self.assertRaises(PicoQAError):
            replayer.run_flow({"schema_version": 1, "steps": []})

        # Both version="1.0" and schema_version=1 accepted
        validate_flow({"version": "1.0", "steps": [{"action": "sleep", "ms": 1}]})

        # Verify compatibility with the real 113-step BiliSpace regression flow if present
        bili_path = Path.home() / "pico-bilibili" / "qa" / "bilispace_regression_flow.json"
        if bili_path.is_file():
            bili_flow = json.loads(bili_path.read_text(encoding="utf-8"))
            validated = validate_flow(bili_flow)
            self.assertEqual(len(validated["steps"]), 113)

            # Dry-replay all 113 BiliSpace steps against a mock matching dev.lethewind.bilispace
            bili_win = make_window(wid=77, pkg="dev.lethewind.bilispace", bounds=(0, 0, 1280, 720), title="BiliSpace")
            bili_root = make_node(
                "@1",
                (0, 0, 1280, 720),
                wid=77,
                pkg="dev.lethewind.bilispace",
                cls="android.widget.FrameLayout",
                children=[
                    make_node("@2", (40, 40, 240, 140), wid=77, pkg="dev.lethewind.bilispace", clickable=True, desc="推荐", text="为你精选 · 首页推荐"),
                ],
            )
            bili_tree = make_tree(bili_win, bili_root, ts=3000, snapshot_id=1)

            class _BiliMockClient:
                base_url = "http://127.0.0.1:18765"
                has_auth = True

                def _redact(self, s: str) -> str:
                    return s

                def windows(self) -> Dict[str, Any]:
                    return {"ok": True, "count": 1, "activeWindowId": 77, "windows": [bili_win]}

                def tree(self, **_kwargs: Any) -> Dict[str, Any]:
                    return bili_tree

                def screenshot(self, **_kwargs: Any) -> Tuple[bytes, Dict[str, str]]:
                    return (
                        make_png(1280, 720, (20, 30, 40)),
                        {
                            "content-type": "image/png",
                            "x-picocu-mode": "window",
                            "x-picocu-width": "1280",
                            "x-picocu-height": "720",
                            "x-picocu-windowid": "77",
                        },
                    )

                def launch(self, **_kwargs: Any) -> Tuple[int, Dict[str, Any]]:
                    return 200, {"ok": True}

                def wait(self, **_kwargs: Any) -> Tuple[int, Dict[str, Any]]:
                    return 200, {"ok": True, "matched": True, "elapsedMs": 5}

                def action(self, payload: Dict[str, Any], **_kwargs: Any) -> Tuple[int, Dict[str, Any]]:
                    assert payload.get("type") in VALID_DEVICE_ACTIONS, f"Invalid action: {payload}"
                    return 200, {"ok": True, "action": payload.get("type")}

            with mock.patch("qa.replayer.time.sleep", return_value=None):
                bili_rep = FlowReplayer(client=_BiliMockClient()).run_flow(bili_flow)  # type: ignore[arg-type]
            self.assertEqual(bili_rep["summary"]["totalSteps"], 113)
            self.assertEqual(bili_rep["summary"]["failedSteps"], 0, msg=bili_rep["steps"])
            self.assertEqual(bili_rep["summary"]["passedSteps"], 113)
            self.assertEqual(bili_rep["summary"]["sceneCount"], 14)
            # Verify BiliSpace assert_exists without explicit timeout_ms inherited defaults.timeout_ms=5000
            home_title_step = [s for s in bili_rep["steps"] if s["id"] == "home_title"][0]
            self.assertEqual(home_title_step["request"]["timeoutMs"], 5000)

    def test_replay_v1_contract_launch_wait_ref_snapshot_redaction_and_html(self) -> None:
        client = PicoClient(self.base_url, token=self.secret)
        replayer = FlowReplayer(client=client)

        flow = {
            "schema_version": 1,
            "name": "spatial-e2e-regression",
            "description": "End-to-end v1 contract verification",
            "package": "com.demo.spatial",
            "defaults": {"timeout_ms": 2000, "density": 2.0, "min_touch_dp": 44, "display_id": 2},
            "steps": [
                {"id": "s1", "action": "launch", "package": "com.demo.spatial", "activity": ".MainActivity", "clear_task": True},
                {"id": "s2", "action": "wait", "selector": {"desc": "Search"}, "gone": False, "timeout_ms": 1500},
                {"id": "s3", "action": "click", "selector": {"text": "NonExistentBanner"}, "timeout_ms": 300, "optional": True},
                # No timeout_ms -> MUST inherit defaults.timeout_ms (2000) and call wait first!
                {"id": "s4", "action": "click", "selector": {"id": "com.demo.spatial:id/btn_search"}},
                {"id": "s5", "action": "click", "selector": {"pkg": "com.demo.spatial", "rel_x": 0.5, "rel_y": 0.25}},
                # Type with selector -> waits, resolves ref=@3 + snapshotId, redacts text in report!
                {"id": "s6", "action": "type", "selector": {"id": "com.demo.spatial:id/et_input"}, "text": "空间计算", "clear": True, "submit": True},
                # Scroll without timeout_ms -> inherits defaults.timeout_ms and waits first!
                {"id": "s7", "action": "scroll", "selector": {"id": "com.demo.spatial:id/rv_items"}, "direction": "forward"},
                {"id": "s8", "action": "gesture", "kind": "swipe", "rel_x": 0.5, "rel_y": 0.8, "rel_x2": 0.5, "rel_y2": 0.2, "duration_ms": 250},
                {"id": "s9", "action": "gesture", "kind": "pinch", "x": 640, "y": 360, "start_radius": 100, "end_radius": 220, "duration_ms": 300},
                {"id": "s10", "action": "global", "name": "back"},
                {"id": "s11", "action": "sleep", "ms": 10},
                {"id": "s12", "action": "assert_exists", "selector": {"contains": "空间"}, "timeout_ms": 1000},
                {"id": "s13", "action": "assert_gone", "selector": {"id": "com.demo.spatial:id/loading_spinner"}, "timeout_ms": 1000},
                {"id": "s14", "action": "snapshot", "name": "home_screen", "audit": True, "mode": "window"},
            ],
        }

        report = replayer.run_flow(flow)
        summary = report["summary"]
        self.assertEqual(summary["failedSteps"], 0, msg=report["steps"])
        self.assertEqual(summary["optionalSkippedSteps"], 1)
        self.assertEqual(summary["passedSteps"], 13)
        self.assertEqual(summary["sceneCount"], 1)
        self.assertGreaterEqual(summary["p1Findings"], 3)
        self.assertGreaterEqual(summary["p2Findings"], 1)

        # P0-1: Launch MUST hit POST /v1/launch (NOT /v1/action)
        self.assertEqual(len(self.state.launches_received), 1)
        self.assertEqual(self.state.launches_received[0]["package"], "com.demo.spatial")
        self.assertEqual(self.state.launches_received[0]["activity"], ".MainActivity")
        self.assertTrue(self.state.launches_received[0]["clearTask"])

        # P1-3: set_text received resolved ref=@3 + valid snapshotId
        set_text_actions = [a for a in self.state.actions_received if a.get("type") == "set_text"]
        self.assertEqual(len(set_text_actions), 1)
        self.assertEqual(set_text_actions[0]["query"]["ref"], "@3")
        self.assertIsInstance(set_text_actions[0]["query"]["snapshotId"], int)
        self.assertEqual(self.state.typed_text, "空间计算")

        # P2-10: Typed text & target host IP redacted by default in run_report!
        type_step = [s for s in report["steps"] if s["id"] == "s6"][0]
        self.assertEqual(type_step["request"]["text"], "[REDACTED]")
        self.assertNotIn("127.0.0.1", report["targetUrl"])

        # P1-7: click (s4), type (s6), scroll (s7) all inherited defaults.timeout_ms=2000 and waited!
        waited_view_ids = [w["query"].get("viewId") for w in self.state.waits_received]
        self.assertIn("com.demo.spatial:id/btn_search", waited_view_ids)
        self.assertIn("com.demo.spatial:id/et_input", waited_view_ids)
        self.assertIn("com.demo.spatial:id/rv_items", waited_view_ids)

        # P2-9: displayId=2 propagated through click, scroll, gesture, and screenshot!
        click_actions = [a for a in self.state.actions_received if a.get("type") == "click_node"]
        self.assertEqual(click_actions[0]["displayId"], 2)
        self.assertEqual(self.state.screenshots_received[-1]["displayId"], "2")

        # Verify relative coordinate resolution
        tap_actions = [a for a in self.state.actions_received if a.get("type") == "tap"]
        self.assertEqual(len(tap_actions), 1)
        self.assertEqual(tap_actions[0]["x"], 640.0)
        self.assertEqual(tap_actions[0]["y"], 180.0)

        # Verify run_report JSON never leaks token
        self.assertNotIn(self.secret, json.dumps(report, ensure_ascii=False))

        # Generate offline HTML report with baseline diff
        with tempfile.TemporaryDirectory() as td:
            bdir = Path(td) / "baseline"
            bdir.mkdir()
            (bdir / "home_screen.png").write_bytes(make_png(1280, 720, (120, 30, 30)))

            html_path = Path(td) / "report.html"
            html_text = generate_html_report(report, output_path=str(html_path), baseline_dir=str(bdir))
            self.assertTrue(html_path.is_file())
            self.assertNotIn(self.secret, html_text)
            self.assertIn('http-equiv="Content-Security-Policy"', html_text)
            self.assertIsNone(re.search(r'<script[^>]+src\s*=', html_text, re.IGNORECASE))
            self.assertIsNone(re.search(r'<link[^>]+href\s*=', html_text, re.IGNORECASE))

    def test_p1_edge_cases_type_miss_relative_miss_empty_audit_pkg_mismatch_and_chinese_dedup(self) -> None:
        client = PicoClient(self.base_url, token=self.secret)
        with tempfile.TemporaryDirectory() as td:
            replayer = FlowReplayer(client=client, artifacts_dir=td)

            # 1. P1-3: type with non-matching selector MUST fail without sending set_text!
            rep_type_miss = replayer.run_flow(
                {
                    "schema_version": 1,
                    "name": "type-miss",
                    "steps": [
                        {"id": "t1", "action": "type", "selector": {"id": "com.demo.spatial:id/missing"}, "text": "nope", "timeout_ms": 100},
                    ],
                }
            )
            self.assertEqual(rep_type_miss["summary"]["failedSteps"], 1)
            self.assertEqual([a for a in self.state.actions_received if a.get("type") == "set_text"], [])

            # 2. P1-5: relative click with missing pkg / windowId MUST fail, NOT fall back to active window!
            rep_rel_miss = replayer.run_flow(
                {
                    "schema_version": 1,
                    "name": "rel-miss",
                    "steps": [
                        {"id": "r1", "action": "click", "selector": {"pkg": "com.nonexistent.app", "rel_x": 0.5, "rel_y": 0.5}},
                        {"id": "r2", "action": "gesture", "kind": "tap", "windowId": 9999, "rel_x": 0.5, "rel_y": 0.5},
                    ],
                }
            )
            self.assertEqual(rep_rel_miss["summary"]["failedSteps"], 2)
            self.assertEqual([a for a in self.state.actions_received if a.get("type") == "tap"], [])

            # 3. P1-6: duplicate pure-Chinese scene names preserve Chinese + hash and deduplicate files
            rep_zh = replayer.run_flow(
                {
                    "schema_version": 1,
                    "name": "zh-scenes",
                    "package": "com.demo.spatial",
                    "steps": [
                        {"id": "z1", "action": "snapshot", "name": "首页", "audit": False},
                        {"id": "z2", "action": "snapshot", "name": "首页", "audit": False},
                        {"id": "z3", "action": "snapshot", "name": "设置", "audit": False},
                    ],
                }
            )
            slugs = [sc["slug"] for sc in rep_zh["scenes"]]
            self.assertEqual(len(set(slugs)), 3)
            self.assertTrue(slugs[0].startswith("首页_"))
            self.assertEqual(slugs[1], f"{slugs[0]}_2")
            self.assertTrue(slugs[2].startswith("设置_"))
            for sc in rep_zh["scenes"]:
                self.assertTrue(Path(sc["screenshotFile"]).is_file())

            # 4. P1-4: empty audit (0 windows/nodes) -> FAIL; truncated -> WARN; wrong screenshot pkg -> FAIL
            self.state.tree_empty = True
            rep_empty = replayer.run_single_audit(scene_name="empty", pkg="com.demo.spatial")
            self.assertEqual(rep_empty["summary"]["overallStatus"], "FAIL")
            self.assertEqual(rep_empty["summary"]["failedSteps"], 1)
            self.state.tree_empty = False

            self.state.tree_truncated = True
            rep_trunc = replayer.run_flow(
                {
                    "schema_version": 1,
                    "name": "trunc-warn",
                    "steps": [{"id": "s1", "action": "snapshot", "name": "trunc", "audit": False}],
                }
            )
            self.assertEqual(rep_trunc["summary"]["overallStatus"], "WARN")
            self.state.tree_truncated = False

            # Screenshot window #99 belongs to com.other.app while expected pkg=com.demo.spatial -> FAIL
            self.state.screenshot_window_id_header = "99"
            rep_wrong_pkg = replayer.run_single_audit(scene_name="wrong_pkg", pkg="com.demo.spatial")
            self.assertEqual(rep_wrong_pkg["summary"]["failedSteps"], 1)
            self.assertIn("com.other.app", rep_wrong_pkg["steps"][0]["error"])
            self.state.screenshot_window_id_header = "42"

            # P1-1: replayer rejects non-whitelisted screenshot payload (e.g. SVG)
            orig_png = self.state.png_bytes
            self.state.png_bytes = b"<svg xmlns='http://www.w3.org/2000/svg'></svg>"
            self.state.screenshot_content_type = "image/svg+xml"
            try:
                rep_svg = replayer.run_single_audit(scene_name="svg_reject", pkg="com.demo.spatial")
                self.assertEqual(rep_svg["summary"]["failedSteps"], 1)
            finally:
                self.state.png_bytes = orig_png
                self.state.screenshot_content_type = "image/png"

    def test_r4_shot_fallback_r7_wait_redaction_r9_node_cap_and_assert_default_timeout(self) -> None:
        """Verify R4 (display fallback WARN), R7 (wait node text redaction), R9 (maxNodes=1200), and assert default timeout."""
        client = PicoClient(self.base_url, token=self.secret)

        # 1. R4: pkg specified + screenshot falls back to display mode without X-PicoCU-WindowId -> explicit WARN
        self.state.screenshot_mode_override = "display"
        self.state.screenshot_window_id_header = None
        self.state.screenshot_fallback_header = "window_capture_failed"
        try:
            replayer_r4 = FlowReplayer(client=client)
            rep_r4 = replayer_r4.run_flow(
                {
                    "schema_version": 1,
                    "name": "r4-shot-fallback",
                    "package": "com.demo.spatial",
                    "steps": [{"id": "snap1", "action": "snapshot", "name": "fallback_scene", "audit": False}],
                }
            )
            self.assertEqual(rep_r4["summary"]["failedSteps"], 0)
            self.assertEqual(rep_r4["summary"]["overallStatus"], "WARN")
            sc_audit = rep_r4["scenes"][0]["audit"]
            self.assertEqual(sc_audit["summary"]["status"], "WARN")
            self.assertTrue(
                any("display" in w.lower() and "com.demo.spatial" in w for w in sc_audit["auditWarnings"]),
                msg=sc_audit["auditWarnings"],
            )
            self.assertIn("display", rep_r4["steps"][0].get("warning", "").lower())
        finally:
            self.state.screenshot_mode_override = None
            self.state.screenshot_window_id_header = "42"
            self.state.screenshot_fallback_header = None

        # 2. R7 + R9 + assert default timeout:
        #    - click & type waitResponse.node.text redacted by default
        #    - password node force-redacted even when redact_inputs=False
        #    - type internal tree fetch passes maxNodes=1200
        #    - assert_exists & assert_gone without timeout_ms inherit defaults.timeout_ms (7500, not 3000)
        self.state.wait_node_override = {
            "ref": "@3",
            "windowId": 42,
            "packageName": "com.demo.spatial",
            "className": "android.widget.EditText",
            "viewId": "com.demo.spatial:id/et_input",
            "text": "SensitiveExistingInput987",
            "editable": True,
            "password": False,
        }
        try:
            self.state.waits_received.clear()
            self.state.tree_queries_received.clear()
            replayer_redacted = FlowReplayer(client=client, redact_inputs=True)
            rep = replayer_redacted.run_flow(
                {
                    "schema_version": 1,
                    "name": "r7-r9-assert-test",
                    "defaults": {"timeout_ms": 7500},
                    "steps": [
                        {"id": "c1", "action": "click", "selector": {"id": "com.demo.spatial:id/et_input"}},
                        {"id": "t1", "action": "type", "selector": {"id": "com.demo.spatial:id/et_input"}, "text": "NewSecret456"},
                        {"id": "w1", "action": "wait", "selector": {"id": "com.demo.spatial:id/et_input"}},
                        {"id": "a1", "action": "assert_exists", "selector": {"id": "com.demo.spatial:id/et_input"}},
                        {"id": "a2", "action": "assert_gone", "selector": {"id": "com.demo.spatial:id/loading_spinner"}},
                        {"id": "a3", "action": "assert_exists", "selector": {"id": "com.demo.spatial:id/et_input"}, "timeout_ms": 1200},
                    ],
                }
            )
            self.assertEqual(rep["summary"]["failedSteps"], 0, msg=rep["steps"])
            rep_json = json.dumps(rep, ensure_ascii=False)
            # R7 (redact_inputs=True): matched wait node text & typed text NEVER leak in run_report!
            self.assertNotIn("SensitiveExistingInput987", rep_json)
            self.assertNotIn("NewSecret456", rep_json)
            by_id = {s["id"]: s for s in rep["steps"]}
            self.assertEqual(by_id["c1"]["waitResponse"]["node"]["text"], "[REDACTED]")
            self.assertEqual(by_id["t1"]["waitResponse"]["node"]["text"], "[REDACTED]")
            self.assertEqual(by_id["w1"]["response"]["node"]["text"], "[REDACTED]")
            self.assertEqual(by_id["a1"]["response"]["node"]["text"], "[REDACTED]")

            # R9: internal tree resolution in replayer._resolve_type_target sent maxNodes=1200
            self.assertTrue(
                any(q.get("maxNodes") == "1200" for q in self.state.tree_queries_received),
                msg=self.state.tree_queries_received,
            )

            # Assert default timeout inheritance: a1 & a2 inherited defaults.timeout_ms=7500; a3 used explicit 1200
            self.assertEqual(by_id["a1"]["request"]["timeoutMs"], 7500)
            self.assertEqual(by_id["a2"]["request"]["timeoutMs"], 7500)
            self.assertEqual(by_id["a3"]["request"]["timeoutMs"], 1200)

            # R7 with redact_inputs=False: normal wait node text preserved, password wait node STILL force-redacted!
            replayer_plain = FlowReplayer(client=client, redact_inputs=False)
            rep_plain = replayer_plain.run_flow(
                {
                    "schema_version": 1,
                    "name": "r7-plain-nonpwd",
                    "steps": [{"id": "c1", "action": "click", "selector": {"id": "com.demo.spatial:id/et_input"}}],
                }
            )
            self.assertEqual(rep_plain["steps"][0]["waitResponse"]["node"]["text"], "SensitiveExistingInput987")

            self.state.wait_node_override = {
                "ref": "@3",
                "windowId": 42,
                "packageName": "com.demo.spatial",
                "className": "android.widget.EditText",
                "viewId": "com.demo.spatial:id/et_password",
                "text": "TopSecretPwd!@#",
                "editable": True,
                "password": True,
            }
            rep_pwd = replayer_plain.run_flow(
                {
                    "schema_version": 1,
                    "name": "r7-plain-pwd",
                    "steps": [{"id": "c1", "action": "click", "selector": {"id": "com.demo.spatial:id/et_password"}}],
                }
            )
            self.assertEqual(rep_pwd["steps"][0]["waitResponse"]["node"]["text"], "[REDACTED_PASSWORD]")
            self.assertNotIn("TopSecretPwd!@#", json.dumps(rep_pwd, ensure_ascii=False))
        finally:
            self.state.wait_node_override = None

    def test_cli_audit_record_replay_report_and_fail_on_diff(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            token_file = root / "token"
            token_file.write_text(self.secret + "\n", encoding="utf-8")

            baseline_same = root / "baseline_same"
            baseline_same.mkdir()
            (baseline_same / "final.png").write_bytes(make_png(1280, 720, (25, 45, 90)))

            baseline_diff = root / "baseline_diff"
            baseline_diff.mkdir()
            (baseline_diff / "final.png").write_bytes(make_png(1280, 720, (250, 10, 10)))

            # 1. pico-qa audit (invalid density <= 0 rejected with rc=2)
            err_buf = io.StringIO()
            with contextlib.redirect_stderr(err_buf):
                rc_bad = pico_qa.main(
                    ["audit", "--url", self.base_url, "--token-file", str(token_file), "--density", "0"]
                )
            self.assertEqual(rc_bad, 2)

            # Valid audit
            audit_html = root / "audit.html"
            audit_json = root / "audit.json"
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = pico_qa.main(
                    [
                        "audit",
                        "--url",
                        self.base_url,
                        "--token-file",
                        str(token_file),
                        "--pkg",
                        "com.demo.spatial",
                        "--density",
                        "2.0",
                        "--out",
                        str(audit_html),
                        "--json-out",
                        str(audit_json),
                    ]
                )
            self.assertEqual(rc, 0)
            self.assertTrue(audit_html.is_file())
            self.assertNotIn(self.secret, buf.getvalue())

            # 2. pico-qa record
            flow_file = root / "recorded_flow.json"
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = pico_qa.main(
                    [
                        "record",
                        "--url",
                        self.base_url,
                        "--token-file",
                        str(token_file),
                        "--duration",
                        "0.2",
                        "--poll-interval",
                        "0.06",
                        "--out",
                        str(flow_file),
                    ]
                )
            self.assertEqual(rc, 0)
            flow_data = json.loads(flow_file.read_text(encoding="utf-8"))
            self.assertEqual(flow_data["schema_version"], 1)
            self.assertNotIn("127.0.0.1", flow_data["description"])

            # 3. pico-qa replay with matching baseline + --fail-on-diff -> rc=0
            run_json = root / "run_report.json"
            replay_html = root / "replay.html"
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = pico_qa.main(
                    [
                        "replay",
                        str(flow_file),
                        "--url",
                        self.base_url,
                        "--token-file",
                        str(token_file),
                        "--baseline",
                        str(baseline_same),
                        "--report-json",
                        str(run_json),
                        "--out",
                        str(replay_html),
                        "--fail-on-diff",
                    ]
                )
            self.assertEqual(rc, 0)

            # 4. pico-qa report with differing baseline + --fail-on-diff -> rc=1!
            rerender_html = root / "rerender.html"
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc_diff = pico_qa.main(
                    [
                        "report",
                        str(run_json),
                        "--baseline",
                        str(baseline_diff),
                        "--out",
                        str(rerender_html),
                        "--fail-on-diff",
                    ]
                )
            self.assertEqual(rc_diff, 1)


class WindowCoordinateTest(unittest.TestCase):
    def test_relative_coordinates_require_screen_space_and_bind_the_window(self) -> None:
        win = {"id": 7, "displayId": 2, "coordinateSpace": "screen",
               "bounds": {"left": 10, "top": 20, "right": 110, "bottom": 220}}
        self.assertEqual((109, 219), _resolve_relative_xy(win, 1.0, 1.0)[:2])
        payload: Dict[str, Any] = {"type": "tap"}
        _bind_window(payload, win)
        self.assertEqual({"type": "tap", "windowId": 7, "displayId": 2}, payload)
        for space in ("window_local", "unknown"):
            with self.assertRaisesRegex(PicoQAError, space):
                _resolve_relative_xy({**win, "coordinateSpace": space}, 0.5, 0.5)
        # Older devices report no coordinate space and keep their previous behavior.
        old = {k: v for k, v in win.items() if k != "coordinateSpace"}
        self.assertEqual((110, 220), _resolve_relative_xy(old, 1.0, 1.0)[:2])
        payload = {"type": "tap"}
        _bind_window(payload, old)
        self.assertEqual({"type": "tap"}, payload)


if __name__ == "__main__":
    unittest.main()
