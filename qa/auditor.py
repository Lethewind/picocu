"""Spatial UI static layout auditor for PICO OS / Android XR.

Inspects a captured ``/v1/windows`` + ``/v1/tree`` snapshot and flags five
high-value spatial UI defects with exact ``@ref``, package name, bounds,
severity (P1/P2), metrics, and actionable fix hints:

1. ``zero_size_interactive`` (P1): visible clickable/editable node with width <= 0 or height <= 0.
2. ``window_clipping`` (P1/P2): visible node bounds extending beyond its parent window bounds
   by more than ``clip_tolerance_px`` (default 4px), or completely outside the window (100% clipped).
3. ``small_touch_target`` (P1/P2): clickable node narrower or shorter than
   ``min_touch_dp * density`` (default 44dp * 2.0 = 88px; critical pain point for XR raycast),
   distinguishing partially scrolled edge-clipped list items from genuinely small targets.
4. ``clickable_overlap`` (P1): non-ancestor/non-descendant clickable nodes in the same window
   whose intersection exceeds ``overlap_ratio_threshold`` (default 60%) of the smaller node area,
   with full-window scrim exemption and multi-target container overlap deduplication.
5. ``missing_a11y_label`` (P2): clickable icon-only control with empty text/contentDescription/hint
   and no visible descendant providing text or contentDescription.
"""

from __future__ import annotations

import math
from dataclasses import asdict, dataclass, field
from typing import Any, Dict, FrozenSet, List, Optional, Sequence, Set, Tuple, Union


RULE_ZERO_SIZE = "zero_size_interactive"
RULE_WINDOW_CLIPPING = "window_clipping"
RULE_SMALL_TOUCH_TARGET = "small_touch_target"
RULE_CLICKABLE_OVERLAP = "clickable_overlap"
RULE_MISSING_A11Y_LABEL = "missing_a11y_label"

RULE_LABELS = {
    RULE_ZERO_SIZE: "Zero-Size Interactive Node",
    RULE_WINDOW_CLIPPING: "Window Boundary Clipping",
    RULE_SMALL_TOUCH_TARGET: "Small Ray/Touch Target",
    RULE_CLICKABLE_OVERLAP: "Clickable Node Overlap",
    RULE_MISSING_A11Y_LABEL: "Missing Accessibility Label",
}

_SCRIM_HINTS = ("scrim", "backdrop", "overlay", "dim", "mask", "barrier")
_CONTAINER_SHORT_CLASSES = {
    "View",
    "ViewGroup",
    "FrameLayout",
    "LinearLayout",
    "RelativeLayout",
    "ConstraintLayout",
    "ComposeView",
    "AndroidComposeView",
    "CoordinatorLayout",
    "Dialog",
}


@dataclass
class AuditConfig:
    density: float = 2.0
    min_touch_dp: float = 44.0
    clip_tolerance_px: int = 4
    overlap_ratio_threshold: float = 0.60
    include_invisible: bool = False
    pkg_filter: Optional[str] = None
    overlap_exempt_classes: Tuple[str, ...] = ()
    overlap_exempt_ids: Tuple[str, ...] = ()
    exempt_scrim_overlays: bool = True
    scrim_window_coverage_threshold: float = 0.75

    def __post_init__(self) -> None:
        if (
            isinstance(self.density, bool)
            or not isinstance(self.density, (int, float))
            or not math.isfinite(self.density)
            or self.density <= 0
        ):
            raise ValueError(f"AuditConfig.density must be a finite number > 0, got {self.density!r}")
        if (
            isinstance(self.min_touch_dp, bool)
            or not isinstance(self.min_touch_dp, (int, float))
            or not math.isfinite(self.min_touch_dp)
            or self.min_touch_dp < 0
        ):
            raise ValueError(f"AuditConfig.min_touch_dp must be a finite number >= 0, got {self.min_touch_dp!r}")
        if isinstance(self.clip_tolerance_px, bool) or not isinstance(self.clip_tolerance_px, int) or self.clip_tolerance_px < 0:
            raise ValueError(f"AuditConfig.clip_tolerance_px must be an integer >= 0, got {self.clip_tolerance_px!r}")
        if (
            isinstance(self.overlap_ratio_threshold, bool)
            or not isinstance(self.overlap_ratio_threshold, (int, float))
            or not math.isfinite(self.overlap_ratio_threshold)
            or not (0.0 < self.overlap_ratio_threshold <= 1.0)
        ):
            raise ValueError(
                f"AuditConfig.overlap_ratio_threshold must be in (0, 1], got {self.overlap_ratio_threshold!r}"
            )
        if (
            isinstance(self.scrim_window_coverage_threshold, bool)
            or not isinstance(self.scrim_window_coverage_threshold, (int, float))
            or not math.isfinite(self.scrim_window_coverage_threshold)
            or not (0.0 < self.scrim_window_coverage_threshold <= 1.0)
        ):
            raise ValueError(
                f"AuditConfig.scrim_window_coverage_threshold must be in (0, 1], got {self.scrim_window_coverage_threshold!r}"
            )

    @property
    def min_touch_px(self) -> float:
        return self.min_touch_dp * self.density

    def to_dict(self) -> Dict[str, Any]:
        return {
            "density": self.density,
            "minTouchDp": self.min_touch_dp,
            "minTouchPx": round(self.min_touch_px, 2),
            "clipTolerancePx": self.clip_tolerance_px,
            "overlapRatioThreshold": self.overlap_ratio_threshold,
            "includeInvisible": self.include_invisible,
            "pkgFilter": self.pkg_filter,
            "exemptScrimOverlays": self.exempt_scrim_overlays,
            "scrimWindowCoverageThreshold": self.scrim_window_coverage_threshold,
        }


@dataclass
class Finding:
    id: str
    rule: str
    severity: str  # "P1" or "P2"
    ref: str
    windowId: int
    packageName: str
    bounds: Dict[str, int]
    windowBounds: Dict[str, int]
    title: str
    message: str
    fixHint: str
    className: Optional[str] = None
    shortClass: Optional[str] = None
    viewId: Optional[str] = None
    text: Optional[str] = None
    contentDescription: Optional[str] = None
    relatedRef: Optional[str] = None
    relatedBounds: Optional[Dict[str, int]] = None
    overlapBounds: Optional[Dict[str, int]] = None
    metrics: Dict[str, Any] = field(default_factory=dict)

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self)


@dataclass
class AuditResult:
    config: Dict[str, Any]
    windowCount: int
    nodeCount: int
    findings: List[Finding]
    windows: List[Dict[str, Any]] = field(default_factory=list)
    truncated: bool = False
    auditErrors: List[str] = field(default_factory=list)
    auditWarnings: List[str] = field(default_factory=list)

    @property
    def p1_count(self) -> int:
        return sum(1 for f in self.findings if f.severity == "P1")

    @property
    def p2_count(self) -> int:
        return sum(1 for f in self.findings if f.severity == "P2")

    @property
    def empty_tree(self) -> bool:
        return self.windowCount == 0 or self.nodeCount == 0

    @property
    def status(self) -> str:
        if self.empty_tree or self.p1_count > 0 or self.auditErrors:
            return "FAIL"
        if self.truncated or self.p2_count > 0 or self.auditWarnings:
            return "WARN"
        return "PASS"

    def summary(self) -> Dict[str, Any]:
        by_rule: Dict[str, int] = {
            RULE_ZERO_SIZE: 0,
            RULE_WINDOW_CLIPPING: 0,
            RULE_SMALL_TOUCH_TARGET: 0,
            RULE_CLICKABLE_OVERLAP: 0,
            RULE_MISSING_A11Y_LABEL: 0,
        }
        for f in self.findings:
            by_rule[f.rule] = by_rule.get(f.rule, 0) + 1
        return {
            "status": self.status,
            "total": len(self.findings),
            "p1": self.p1_count,
            "p2": self.p2_count,
            "byRule": by_rule,
            "windowCount": self.windowCount,
            "nodeCount": self.nodeCount,
            "emptyTree": self.empty_tree,
            "truncated": self.truncated,
            "errors": list(self.auditErrors),
            "warnings": list(self.auditWarnings),
        }

    def to_dict(self) -> Dict[str, Any]:
        return {
            "config": self.config,
            "summary": self.summary(),
            "windows": self.windows,
            "findings": [f.to_dict() for f in self.findings],
            "truncated": self.truncated,
            "auditErrors": list(self.auditErrors),
            "auditWarnings": list(self.auditWarnings),
        }


def _parse_bounds(raw: Optional[Dict[str, Any]]) -> Dict[str, int]:
    if not isinstance(raw, dict):
        return {"left": 0, "top": 0, "right": 0, "bottom": 0}
    return {
        "left": int(raw.get("left", 0)),
        "top": int(raw.get("top", 0)),
        "right": int(raw.get("right", 0)),
        "bottom": int(raw.get("bottom", 0)),
    }


def _dims(bounds: Dict[str, int]) -> Tuple[int, int]:
    return bounds["right"] - bounds["left"], bounds["bottom"] - bounds["top"]


def _non_empty(val: Optional[str]) -> bool:
    return isinstance(val, str) and bool(val.strip())


def _node_own_has_label(node: Dict[str, Any]) -> bool:
    return (
        _non_empty(node.get("text"))
        or _non_empty(node.get("contentDescription"))
        or _non_empty(node.get("stateDescription"))
        or _non_empty(node.get("hint"))
    )


def _node_label_preview(node: Dict[str, Any]) -> str:
    for key in ("text", "contentDescription", "viewId", "shortClass", "className"):
        val = node.get(key)
        if _non_empty(val):
            s = str(val).strip()
            if key == "viewId" and "/" in s:
                s = s.rsplit("/", 1)[-1]
            return s[:48]
    return str(node.get("ref") or "Node")


def _edge_clipped_scroll_side(
    bounds: Dict[str, int],
    width: int,
    height: int,
    min_px: float,
    scroll_ancestor_bounds: Tuple[Dict[str, int], ...],
    win_bounds: Dict[str, int],
    edge_tol: int,
) -> Optional[str]:
    """Return the matched edge name ('top'/'bottom'/'left'/'right') if a clickable node looks like
    a list item partially clipped at a scroll/window edge, or ``None`` otherwise.

    A genuine tiny button is either small on BOTH axes (e.g. 40x40px icon) or is not flush
    with a scroll container / window clip boundary along its short axis.
    A partially scrolled list item inside a scrollable container has normal size on the
    perpendicular axis (>= min_px) and is truncated right against the container's or window's
    corresponding edge on the short axis.
    """
    if not scroll_ancestor_bounds:
        return None

    small_w = width < min_px
    small_h = height < min_px
    if small_w and small_h:
        # Both axes are below threshold -> likely a genuinely tiny icon/button even near an edge.
        return None

    clip_rects: List[Dict[str, int]] = list(scroll_ancestor_bounds)
    win_w, win_h = _dims(win_bounds)
    if win_w > 0 and win_h > 0:
        clip_rects.append(win_bounds)

    if small_h and not small_w:
        for rect in clip_rects:
            rw, rh = _dims(rect)
            if rw <= 0 or rh <= 0:
                continue
            if abs(bounds["top"] - rect["top"]) <= edge_tol or bounds["top"] < rect["top"]:
                return "top"
            if abs(bounds["bottom"] - rect["bottom"]) <= edge_tol or bounds["bottom"] > rect["bottom"]:
                return "bottom"

    if small_w and not small_h:
        for rect in clip_rects:
            rw, rh = _dims(rect)
            if rw <= 0 or rh <= 0:
                continue
            if abs(bounds["left"] - rect["left"]) <= edge_tol or bounds["left"] < rect["left"]:
                return "left"
            if abs(bounds["right"] - rect["right"]) <= edge_tol or bounds["right"] > rect["right"]:
                return "right"

    return None


def _is_edge_clipped_scroll_item(
    bounds: Dict[str, int],
    width: int,
    height: int,
    min_px: float,
    scroll_ancestor_bounds: Tuple[Dict[str, int], ...],
    win_bounds: Dict[str, int],
    edge_tol: int,
) -> bool:
    return (
        _edge_clipped_scroll_side(
            bounds=bounds,
            width=width,
            height=height,
            min_px=min_px,
            scroll_ancestor_bounds=scroll_ancestor_bounds,
            win_bounds=win_bounds,
            edge_tol=edge_tol,
        )
        is not None
    )


@dataclass
class _IndexedNode:
    uid: int
    depth: int
    window_id: int
    pkg: str
    node: Dict[str, Any]
    bounds: Dict[str, int]
    width: int
    height: int
    ancestors: FrozenSet[int]
    has_subtree_label: bool
    scroll_ancestor_bounds: Tuple[Dict[str, int], ...] = ()


class LayoutAuditor:
    """Static spatial UI layout auditor for PicoCU tree snapshots."""

    def __init__(self, config: Optional[AuditConfig] = None) -> None:
        self.config = config or AuditConfig()

    def audit(
        self,
        windows: Optional[Union[Dict[str, Any], Sequence[Dict[str, Any]]]],
        tree: Optional[Dict[str, Any]],
        pkg_filter: Optional[str] = None,
    ) -> AuditResult:
        """Audit a single ``windows`` + ``tree`` capture and return structured findings."""
        active_pkg_filter = pkg_filter if pkg_filter is not None else self.config.pkg_filter
        win_index = self._build_window_index(windows)

        truncated = bool(tree.get("truncated", False)) if isinstance(tree, dict) else False
        window_trees: List[Dict[str, Any]] = []
        if isinstance(tree, dict):
            raw_wt = tree.get("windows")
            if isinstance(raw_wt, list):
                window_trees = raw_wt

        findings: List[Finding] = []
        audited_windows: List[Dict[str, Any]] = []
        audit_errors: List[str] = []
        audit_warnings: List[str] = []
        total_nodes = 0
        finding_seq = 0
        uid_seq = 0

        def next_id() -> str:
            nonlocal finding_seq
            finding_seq += 1
            return f"F-{finding_seq:04d}"

        for wt in window_trees:
            if not isinstance(wt, dict):
                continue
            win_meta = self._merge_window_meta(wt.get("window"), win_index)
            win_id = int(win_meta.get("id", -1))
            win_pkg = str(win_meta.get("packageName") or "")
            win_bounds = _parse_bounds(win_meta.get("bounds"))
            root = wt.get("root")

            if active_pkg_filter:
                root_pkg = str((root or {}).get("packageName") or win_pkg)
                if win_pkg != active_pkg_filter and root_pkg != active_pkg_filter:
                    continue

            audited_windows.append(
                {
                    "id": win_id,
                    "title": win_meta.get("title"),
                    "packageName": win_pkg,
                    "bounds": win_bounds,
                    "active": bool(win_meta.get("active", False)),
                    "focused": bool(win_meta.get("focused", False)),
                }
            )

            if not isinstance(root, dict):
                continue

            indexed: List[_IndexedNode] = []

            def walk(
                node: Dict[str, Any],
                depth: int,
                ancestors: FrozenSet[int],
                scroll_ancestors: Tuple[Dict[str, int], ...],
            ) -> bool:
                nonlocal uid_seq, total_nodes
                visible = bool(node.get("visible", True))
                if not visible and not self.config.include_invisible and depth > 0:
                    return False

                uid_seq += 1
                my_uid = uid_seq
                total_nodes += 1

                bounds = _parse_bounds(node.get("bounds"))
                w, h = _dims(bounds)
                node_pkg = str(node.get("packageName") or win_pkg)

                next_ancestors = ancestors | frozenset((my_uid,))
                next_scroll_ancestors = scroll_ancestors
                if bool(node.get("scrollable", False)) and w > 0 and h > 0:
                    next_scroll_ancestors = scroll_ancestors + (bounds,)

                children = node.get("children") or []
                child_has_label = False
                for child in children:
                    if isinstance(child, dict):
                        if walk(child, depth + 1, next_ancestors, next_scroll_ancestors):
                            child_has_label = True

                own_label = _node_own_has_label(node) if visible else False
                has_subtree_label = own_label or child_has_label

                if visible or self.config.include_invisible:
                    indexed.append(
                        _IndexedNode(
                            uid=my_uid,
                            depth=depth,
                            window_id=win_id,
                            pkg=node_pkg,
                            node=node,
                            bounds=bounds,
                            width=w,
                            height=h,
                            ancestors=ancestors,
                            has_subtree_label=has_subtree_label,
                            scroll_ancestor_bounds=scroll_ancestors,
                        )
                    )
                return has_subtree_label

            walk(root, 0, frozenset(), ())

            # Run node-level rules 1, 2, 3, 5
            win_w, win_h = _dims(win_bounds)
            win_bounds_valid = win_w > 0 and win_h > 0
            win_area = win_w * win_h if win_bounds_valid else 0
            min_px = self.config.min_touch_px
            p1_touch_dp = min(32.0, self.config.min_touch_dp * 0.72)
            edge_tol = max(4, self.config.clip_tolerance_px)

            clickable_candidates: List[_IndexedNode] = []

            for item in indexed:
                node = item.node
                if active_pkg_filter and item.pkg and item.pkg != active_pkg_filter:
                    continue

                ref = str(node.get("ref") or f"@{item.uid}")
                visible = bool(node.get("visible", True))
                enabled = bool(node.get("enabled", True))
                clickable = bool(node.get("clickable", False))
                editable = bool(node.get("editable", False))
                interactive = clickable or editable

                # Rule 1: Zero-size visible interactive node
                if visible and interactive and (item.width <= 0 or item.height <= 0):
                    findings.append(
                        self._make_finding(
                            fid=next_id(),
                            rule=RULE_ZERO_SIZE,
                            severity="P1",
                            item=item,
                            ref=ref,
                            win_bounds=win_bounds,
                            title="Zero-size visible interactive node",
                            message=(
                                f"Interactive node {ref} ({_node_label_preview(node)}) is visible "
                                f"with degenerate bounds {item.width}x{item.height}px "
                                f"(clickable={clickable}, editable={editable})."
                            ),
                            fix_hint=(
                                "Ensure the view has non-zero layout dimensions (minWidth/minHeight) "
                                "or set visibility=GONE / clickable=false when collapsed."
                            ),
                            metrics={
                                "widthPx": item.width,
                                "heightPx": item.height,
                                "clickable": clickable,
                                "editable": editable,
                            },
                        )
                    )
                    continue

                # Rule 2: Window boundary clipping (also catch 100% offscreen nodes regardless of tolerance)
                if visible and win_bounds_valid and item.width > 0 and item.height > 0:
                    ov_left = max(0, win_bounds["left"] - item.bounds["left"])
                    ov_top = max(0, win_bounds["top"] - item.bounds["top"])
                    ov_right = max(0, item.bounds["right"] - win_bounds["right"])
                    ov_bottom = max(0, item.bounds["bottom"] - win_bounds["bottom"])
                    max_ov = max(ov_left, ov_top, ov_right, ov_bottom)
                    ix1 = max(item.bounds["left"], win_bounds["left"])
                    iy1 = max(item.bounds["top"], win_bounds["top"])
                    ix2 = min(item.bounds["right"], win_bounds["right"])
                    iy2 = min(item.bounds["bottom"], win_bounds["bottom"])
                    in_area = max(0, ix2 - ix1) * max(0, iy2 - iy1)
                    completely_outside = in_area == 0 and max_ov > 0

                    if max_ov > self.config.clip_tolerance_px or completely_outside:
                        area = item.width * item.height
                        clipped_ratio = round(1.0 - (in_area / float(area)), 4) if area > 0 else 1.0
                        sides = []
                        if ov_left > self.config.clip_tolerance_px or (completely_outside and ov_left > 0):
                            sides.append(f"left={ov_left}px")
                        if ov_top > self.config.clip_tolerance_px or (completely_outside and ov_top > 0):
                            sides.append(f"top={ov_top}px")
                        if ov_right > self.config.clip_tolerance_px or (completely_outside and ov_right > 0):
                            sides.append(f"right={ov_right}px")
                        if ov_bottom > self.config.clip_tolerance_px or (completely_outside and ov_bottom > 0):
                            sides.append(f"bottom={ov_bottom}px")
                        severity = (
                            "P1"
                            if (interactive or completely_outside or clipped_ratio >= 0.20 or max_ov >= 16)
                            else "P2"
                        )
                        findings.append(
                            self._make_finding(
                                fid=next_id(),
                                rule=RULE_WINDOW_CLIPPING,
                                severity=severity,
                                item=item,
                                ref=ref,
                                win_bounds=win_bounds,
                                title="Node clipped outside window bounds",
                                message=(
                                    f"Node {ref} ({_node_label_preview(node)}) overflows window "
                                    f"#{win_id} by {', '.join(sides)} "
                                    f"(clipped {clipped_ratio * 100:.1f}%, tolerance {self.config.clip_tolerance_px}px)."
                                ),
                                fix_hint=(
                                    "Use responsive constraints (ConstraintLayout / weight / Modifier.weight) "
                                    "and test across resizable PICO spatial window dimensions."
                                ),
                                metrics={
                                    "overflow": {
                                        "left": ov_left,
                                        "top": ov_top,
                                        "right": ov_right,
                                        "bottom": ov_bottom,
                                    },
                                    "maxOverflowPx": max_ov,
                                    "clippedRatio": clipped_ratio,
                                    "completelyOutside": completely_outside,
                                    "tolerancePx": self.config.clip_tolerance_px,
                                },
                            )
                        )

                # Rule 3: Small touch / XR raycast target (exempt partially scrolled edge-clipped list items with INFO/WARN notice)
                if visible and clickable and enabled and item.width > 0 and item.height > 0:
                    if item.width < min_px or item.height < min_px:
                        w_dp = round(item.width / self.config.density, 1)
                        h_dp = round(item.height / self.config.density, 1)
                        clipped_side = _edge_clipped_scroll_side(
                            bounds=item.bounds,
                            width=item.width,
                            height=item.height,
                            min_px=min_px,
                            scroll_ancestor_bounds=item.scroll_ancestor_bounds,
                            win_bounds=win_bounds,
                            edge_tol=edge_tol,
                        )
                        if clipped_side is None:
                            severity = "P1" if min(w_dp, h_dp) < p1_touch_dp else "P2"
                            findings.append(
                                self._make_finding(
                                    fid=next_id(),
                                    rule=RULE_SMALL_TOUCH_TARGET,
                                    severity=severity,
                                    item=item,
                                    ref=ref,
                                    win_bounds=win_bounds,
                                    title="Touch / XR ray target too small",
                                    message=(
                                        f"Clickable node {ref} ({_node_label_preview(node)}) is "
                                        f"{item.width}x{item.height}px ({w_dp}x{h_dp}dp), below "
                                        f"minimum {self.config.min_touch_dp:g}dp ({min_px:g}px at density={self.config.density:g})."
                                    ),
                                    fix_hint=(
                                        f"Expand clickable hit area to at least {self.config.min_touch_dp:g}dp x "
                                        f"{self.config.min_touch_dp:g}dp via minWidth/minHeight, padding, or TouchDelegate "
                                        "for comfortable PICO controller raycast pointing."
                                    ),
                                    metrics={
                                        "widthPx": item.width,
                                        "heightPx": item.height,
                                        "widthDp": w_dp,
                                        "heightDp": h_dp,
                                        "minTouchDp": self.config.min_touch_dp,
                                        "minTouchPx": round(min_px, 2),
                                        "density": self.config.density,
                                    },
                                )
                            )
                        else:
                            audit_warnings.append(
                                f"[INFO/WARN edge-exempt] Clickable node {ref} ({_node_label_preview(node)}) is "
                                f"{item.width}x{item.height}px ({w_dp}x{h_dp}dp, below {self.config.min_touch_dp:g}dp) "
                                f"at scroll/window {clipped_side} edge; exempted from {RULE_SMALL_TOUCH_TARGET} defect — "
                                "verify it is a partially scrolled item rather than an undersized edge button."
                            )

                # Collect candidates for Rule 4 (overlap), excluding configured exemptions and full-window scrims
                if (
                    visible
                    and clickable
                    and enabled
                    and item.width > 0
                    and item.height > 0
                    and not self._is_overlap_exempt(node, item=item, win_area=win_area)
                ):
                    clickable_candidates.append(item)

                # Rule 5: Missing accessibility label on icon-only clickable control
                children_list = node.get("children") or []
                is_root_container = item.depth == 0 and len(children_list) > 0
                if (
                    visible
                    and clickable
                    and enabled
                    and not is_root_container
                    and not item.has_subtree_label
                ):
                    findings.append(
                        self._make_finding(
                            fid=next_id(),
                            rule=RULE_MISSING_A11Y_LABEL,
                            severity="P2",
                            item=item,
                            ref=ref,
                            win_bounds=win_bounds,
                            title="Clickable control missing accessibility label",
                            message=(
                                f"Clickable node {ref} ({node.get('shortClass') or node.get('className') or 'View'}) "
                                "has no text, contentDescription, hint, or labeled child text."
                            ),
                            fix_hint=(
                                "Add a concise android:contentDescription (or Compose semantics "
                                "{ contentDescription = \"...\" }) so voice assistants, TalkBack, and AI agents can identify it."
                            ),
                            metrics={
                                "hasText": False,
                                "hasContentDescription": False,
                                "hasChildText": False,
                            },
                        )
                    )

            # Rule 4: Clickable node overlap within same window (deduplicate & merge container multi-overlaps)
            raw_overlaps: List[Tuple[_IndexedNode, _IndexedNode, float, int, int, Dict[str, int]]] = []
            seen_pairs: Set[Tuple[int, int]] = set()
            n_cand = len(clickable_candidates)
            for i in range(n_cand):
                a = clickable_candidates[i]
                area_a = a.width * a.height
                for j in range(i + 1, n_cand):
                    b = clickable_candidates[j]
                    if a.uid in b.ancestors or b.uid in a.ancestors:
                        continue
                    pair_key = (min(a.uid, b.uid), max(a.uid, b.uid))
                    if pair_key in seen_pairs:
                        continue
                    ix1 = max(a.bounds["left"], b.bounds["left"])
                    iy1 = max(a.bounds["top"], b.bounds["top"])
                    ix2 = min(a.bounds["right"], b.bounds["right"])
                    iy2 = min(a.bounds["bottom"], b.bounds["bottom"])
                    if ix2 <= ix1 or iy2 <= iy1:
                        continue
                    inter_area = (ix2 - ix1) * (iy2 - iy1)
                    area_b = b.width * b.height
                    smaller_area = min(area_a, area_b)
                    if smaller_area <= 0:
                        continue
                    ratio = inter_area / float(smaller_area)
                    if ratio > self.config.overlap_ratio_threshold:
                        seen_pairs.add(pair_key)
                        primary, other = (a, b) if area_a <= area_b else (b, a)
                        overlap_bounds = {"left": ix1, "top": iy1, "right": ix2, "bottom": iy2}
                        raw_overlaps.append((primary, other, ratio, inter_area, smaller_area, overlap_bounds))

            # Group multi-target overlaps caused by the same larger occluding container/overlay
            by_occluder: Dict[int, List[Tuple[_IndexedNode, _IndexedNode, float, int, int, Dict[str, int]]]] = {}
            for entry in raw_overlaps:
                occluder_uid = entry[1].uid
                by_occluder.setdefault(occluder_uid, []).append(entry)

            for occluder_uid, group in by_occluder.items():
                if len(group) == 1:
                    primary, other, ratio, inter_area, smaller_area, overlap_bounds = group[0]
                    primary_ref = str(primary.node.get("ref") or f"@{primary.uid}")
                    other_ref = str(other.node.get("ref") or f"@{other.uid}")
                    findings.append(
                        self._make_finding(
                            fid=next_id(),
                            rule=RULE_CLICKABLE_OVERLAP,
                            severity="P1",
                            item=primary,
                            ref=primary_ref,
                            win_bounds=win_bounds,
                            title="Severe overlap between clickable controls",
                            message=(
                                f"Clickable node {primary_ref} ({_node_label_preview(primary.node)}) "
                                f"overlaps {other_ref} ({_node_label_preview(other.node)}) by "
                                f"{ratio * 100:.1f}% of the smaller control's area "
                                f"(threshold > {self.config.overlap_ratio_threshold * 100:.0f}%)."
                            ),
                            fix_hint=(
                                "Separate sibling clickable hit regions with explicit spacing/margins, "
                                "or disable clickability on background layers when overlays are active."
                            ),
                            related_ref=other_ref,
                            related_bounds=other.bounds,
                            overlap_bounds=overlap_bounds,
                            metrics={
                                "overlapRatio": round(ratio, 4),
                                "overlapAreaPx": inter_area,
                                "smallerAreaPx": smaller_area,
                                "threshold": self.config.overlap_ratio_threshold,
                            },
                        )
                    )
                else:
                    # Merge multiple controls occluded by the same container/overlay into one deduplicated finding
                    group.sort(key=lambda e: (-e[2], e[0].uid))
                    top_primary, occluder, top_ratio, top_inter, top_smaller, top_ov = group[0]
                    occluder_ref = str(occluder.node.get("ref") or f"@{occluder.uid}")
                    overlapped_refs = [str(e[0].node.get("ref") or f"@{e[0].uid}") for e in group]
                    findings.append(
                        self._make_finding(
                            fid=next_id(),
                            rule=RULE_CLICKABLE_OVERLAP,
                            severity="P1",
                            item=occluder,
                            ref=occluder_ref,
                            win_bounds=win_bounds,
                            title="Clickable container/overlay overlaps multiple controls",
                            message=(
                                f"Clickable container {occluder_ref} ({_node_label_preview(occluder.node)}) "
                                f"overlaps {len(group)} clickable control(s) ({', '.join(overlapped_refs[:5])}"
                                f"{'...' if len(overlapped_refs) > 5 else ''}), max ratio {top_ratio * 100:.1f}% "
                                f"(merged from {len(group)} pairwise overlaps)."
                            ),
                            fix_hint=(
                                "Disable clickability on background layers while overlays are active, "
                                "or add this overlay container to overlap_exempt_ids/classes if intentional."
                            ),
                            related_ref=overlapped_refs[0],
                            related_bounds=top_primary.bounds,
                            overlap_bounds=top_ov,
                            metrics={
                                "overlapRatio": round(top_ratio, 4),
                                "overlapAreaPx": top_inter,
                                "smallerAreaPx": top_smaller,
                                "threshold": self.config.overlap_ratio_threshold,
                                "mergedOverlapCount": len(group),
                                "overlappedRefs": overlapped_refs,
                            },
                        )
                    )

        if len(audited_windows) == 0 or total_nodes == 0:
            audit_errors.append(
                f"Empty UI tree audit: captured {len(audited_windows)} window(s) and {total_nodes} node(s)"
            )
        if truncated:
            audit_warnings.append(
                "UI tree snapshot was truncated (truncated=true); spatial audit coverage is incomplete"
            )

        return AuditResult(
            config=self.config.to_dict(),
            windowCount=len(audited_windows),
            nodeCount=total_nodes,
            findings=findings,
            windows=audited_windows,
            truncated=truncated,
            auditErrors=audit_errors,
            auditWarnings=audit_warnings,
        )

    def _is_overlap_exempt(
        self,
        node: Dict[str, Any],
        *,
        item: Optional[_IndexedNode] = None,
        win_area: int = 0,
    ) -> bool:
        cls_name = str(node.get("className") or "")
        short_cls = str(node.get("shortClass") or (cls_name.rsplit(".", 1)[-1] if "." in cls_name else cls_name))
        view_id = str(node.get("viewId") or "")
        for exempt_cls in self.config.overlap_exempt_classes:
            if exempt_cls and (cls_name == exempt_cls or short_cls == exempt_cls or cls_name.endswith("." + exempt_cls)):
                return True
        for exempt_id in self.config.overlap_exempt_ids:
            if exempt_id and (view_id == exempt_id or view_id.endswith(exempt_id)):
                return True

        if self.config.exempt_scrim_overlays and item is not None and win_area > 0:
            area = item.width * item.height
            coverage = area / float(win_area)
            if coverage >= self.config.scrim_window_coverage_threshold:
                vid_low = view_id.lower()
                cls_low = cls_name.lower()
                has_scrim_hint = any(h in vid_low or h in cls_low for h in _SCRIM_HINTS)
                is_unlabeled_container = (not _node_own_has_label(node)) and (
                    short_cls in _CONTAINER_SHORT_CLASSES or not short_cls
                )
                if has_scrim_hint or is_unlabeled_container:
                    return True
        return False

    @staticmethod
    def _build_window_index(
        windows: Optional[Union[Dict[str, Any], Sequence[Dict[str, Any]]]]
    ) -> Dict[int, Dict[str, Any]]:
        out: Dict[int, Dict[str, Any]] = {}
        raw_list: Sequence[Any] = ()
        if isinstance(windows, dict):
            w = windows.get("windows")
            if isinstance(w, list):
                raw_list = w
        elif isinstance(windows, (list, tuple)):
            raw_list = windows
        for item in raw_list:
            if isinstance(item, dict) and "id" in item:
                out[int(item["id"])] = item
        return out

    @staticmethod
    def _merge_window_meta(
        tree_win: Optional[Dict[str, Any]],
        win_index: Dict[int, Dict[str, Any]],
    ) -> Dict[str, Any]:
        merged: Dict[str, Any] = {}
        if isinstance(tree_win, dict):
            merged.update(tree_win)
        wid = merged.get("id")
        if wid is not None and int(wid) in win_index:
            ref_win = win_index[int(wid)]
            tb = _parse_bounds(merged.get("bounds"))
            tw, th = _dims(tb)
            if tw <= 0 or th <= 0:
                merged["bounds"] = ref_win.get("bounds", merged.get("bounds"))
            if not merged.get("packageName") and ref_win.get("packageName"):
                merged["packageName"] = ref_win["packageName"]
            if not merged.get("title") and ref_win.get("title"):
                merged["title"] = ref_win["title"]
        return merged

    @staticmethod
    def _make_finding(
        fid: str,
        rule: str,
        severity: str,
        item: _IndexedNode,
        ref: str,
        win_bounds: Dict[str, int],
        title: str,
        message: str,
        fix_hint: str,
        metrics: Dict[str, Any],
        related_ref: Optional[str] = None,
        related_bounds: Optional[Dict[str, int]] = None,
        overlap_bounds: Optional[Dict[str, int]] = None,
    ) -> Finding:
        node = item.node
        return Finding(
            id=fid,
            rule=rule,
            severity=severity,
            ref=ref,
            windowId=item.window_id,
            packageName=item.pkg,
            className=node.get("className"),
            shortClass=node.get("shortClass"),
            viewId=node.get("viewId"),
            text=node.get("text"),
            contentDescription=node.get("contentDescription"),
            bounds=dict(item.bounds),
            windowBounds=dict(win_bounds),
            title=title,
            message=message,
            fixHint=fix_hint,
            relatedRef=related_ref,
            relatedBounds=dict(related_bounds) if related_bounds else None,
            overlapBounds=dict(overlap_bounds) if overlap_bounds else None,
            metrics=metrics,
        )
