"""Baseline screenshot comparison and offline single-file interactive HTML reporter.

Features:
- Pure Python standard-library image header parsing (PNG / JPEG / WebP dimensions + SHA-256).
- Strict image security hardening:
    * Whitelisted image MIME types only (``image/png``, ``image/jpeg``, ``image/webp``).
    * Strict base64 & magic-byte validation to block XSS via crafted MIME/data URIs.
    * Real-path directory containment for ``screenshotFile`` and baseline files to block LFI.
    * Strict Content-Security-Policy (CSP) meta header in generated HTML reports.
- Graceful baseline comparison:
    * Without Pillow: compares PNG/JPEG/WebP dimensions, byte size, and SHA-256 hash;
      embeds both baseline and current screenshots for side-by-side & slider visual diff.
    * With optional Pillow: additionally computes pixel diff percentage (0.0% treated as
      ``unchanged``) and generates a highlighted pixel diff overlay PNG.
- Proportional overlay box mapping for both full-resolution and downscaled screenshots.
"""

from __future__ import annotations

import base64
import copy
import hashlib
import html
import io
import json
import os
import re
import struct
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from qa.auditor import RULE_LABELS
from qa.replayer import ALLOWED_IMAGE_MIMES, slugify_scene

_B64_STRICT_RE = re.compile(r"^[A-Za-z0-9+/]+={0,2}$")
_ALLOWED_OVERALL_STATUSES = frozenset({"PASS", "WARN", "FAIL"})
_TEMPLATE_PLACEHOLDER_RE = re.compile(
    r"__(?:TITLE|OVERALL|P1_COUNT|P2_COUNT|SCENE_COUNT|REPORT_JSON)__"
)


def parse_image_info(data: bytes) -> Dict[str, Any]:
    """Parse image format, MIME type, dimensions, size, and SHA-256 using only stdlib."""
    info: Dict[str, Any] = {
        "format": "unknown",
        "mimeType": "application/octet-stream",
        "width": 0,
        "height": 0,
        "bytes": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
    }
    if not data:
        return info

    # PNG: 8-byte signature + IHDR chunk (width, height at bytes 16..24)
    if len(data) >= 24 and data[:8] == b"\x89PNG\r\n\x1a\n" and data[12:16] == b"IHDR":
        w, h = struct.unpack(">II", data[16:24])
        info["format"] = "png"
        info["mimeType"] = "image/png"
        info["width"] = int(w)
        info["height"] = int(h)
        return info

    # JPEG: scan SOF markers
    if len(data) >= 4 and data[:2] == b"\xff\xd8":
        info["format"] = "jpeg"
        info["mimeType"] = "image/jpeg"
        pos = 2
        n = len(data)
        sof_markers = {
            0xC0, 0xC1, 0xC2, 0xC3,
            0xC5, 0xC6, 0xC7,
            0xC9, 0xCA, 0xCB,
            0xCD, 0xCE, 0xCF,
        }
        while pos + 4 <= n:
            if data[pos] != 0xFF:
                pos += 1
                continue
            while pos < n and data[pos] == 0xFF:
                pos += 1
            if pos >= n:
                break
            marker = data[pos]
            pos += 1
            if marker in (0xD8, 0xD9, 0x01) or (0xD0 <= marker <= 0xD7):
                continue
            if pos + 2 > n:
                break
            seg_len = struct.unpack(">H", data[pos : pos + 2])[0]
            if seg_len < 2 or pos + seg_len > n:
                break
            if marker in sof_markers and seg_len >= 7:
                h, w = struct.unpack(">HH", data[pos + 3 : pos + 7])
                info["width"] = int(w)
                info["height"] = int(h)
                break
            pos += seg_len
        return info

    # WebP: RIFF....WEBP
    if len(data) >= 30 and data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        info["format"] = "webp"
        info["mimeType"] = "image/webp"
        chunk = data[12:16]
        if chunk == b"VP8X" and len(data) >= 30:
            w = 1 + int.from_bytes(data[24:27], "little")
            h = 1 + int.from_bytes(data[27:30], "little")
            info["width"] = w
            info["height"] = h
        elif chunk == b"VP8 " and len(data) >= 30 and data[23:26] == b"\x9d\x01\x2a":
            w, h = struct.unpack("<HH", data[26:30])
            info["width"] = int(w & 0x3FFF)
            info["height"] = int(h & 0x3FFF)
        elif chunk == b"VP8L" and len(data) >= 25 and data[20] == 0x2F:
            bits = struct.unpack("<I", data[21:25])[0]
            info["width"] = int((bits & 0x3FFF) + 1)
            info["height"] = int(((bits >> 14) & 0x3FFF) + 1)
        return info

    return info


def validate_image_mime(mime: Optional[str]) -> Optional[str]:
    """Return normalized MIME type if in PNG/JPEG/WebP whitelist, else None."""
    if not isinstance(mime, str):
        return None
    norm = mime.split(";", 1)[0].strip().lower()
    return norm if norm in ALLOWED_IMAGE_MIMES else None


def decode_validated_image_b64(b64: Any) -> Optional[Tuple[bytes, str]]:
    """Strictly decode base64 image data and verify PNG/JPEG/WebP magic bytes."""
    if not isinstance(b64, str) or not b64:
        return None
    compact = b64.strip()
    if not compact or len(compact) % 4 != 0 or not _B64_STRICT_RE.fullmatch(compact):
        return None
    try:
        raw = base64.b64decode(compact, validate=True)
    except Exception:
        return None
    info = parse_image_info(raw)
    mime = validate_image_mime(info.get("mimeType"))
    if mime is None:
        return None
    return raw, mime


def _is_path_within_dir(target: Path, allowed_dir: Path) -> bool:
    try:
        resolved_dir = allowed_dir.resolve(strict=True)
        resolved_target = target.resolve(strict=True)
    except OSError:
        return False
    if not resolved_target.is_file():
        return False
    try:
        return os.path.commonpath([str(resolved_dir), str(resolved_target)]) == str(resolved_dir) and (
            resolved_target != resolved_dir
        )
    except ValueError:
        return False


def _read_safe_image_file(fpath: str, allowed_dir: Optional[Path]) -> Optional[Tuple[bytes, str]]:
    """Read an image file only if its real path stays inside ``allowed_dir`` and magic bytes are PNG/JPEG/WebP."""
    if not isinstance(fpath, str) or not fpath.strip() or allowed_dir is None:
        return None
    candidate = Path(fpath)
    if not candidate.is_absolute():
        candidate = allowed_dir / candidate
    if not _is_path_within_dir(candidate, allowed_dir):
        return None
    try:
        raw = candidate.resolve(strict=True).read_bytes()
    except OSError:
        return None
    info = parse_image_info(raw)
    mime = validate_image_mime(info.get("mimeType"))
    if mime is None:
        return None
    return raw, mime


@dataclass
class BaselineDiffResult:
    status: str  # "unchanged" | "changed" | "size_changed" | "new" | "missing_current"
    engine: str  # "stdlib-sha256" | "pillow"
    baselineSource: Optional[str] = None
    baselineWidth: int = 0
    baselineHeight: int = 0
    currentWidth: int = 0
    currentHeight: int = 0
    baselineBytes: int = 0
    currentBytes: int = 0
    baselineSha256: Optional[str] = None
    currentSha256: Optional[str] = None
    diffPercent: Optional[float] = None
    changedPixels: Optional[int] = None
    totalPixels: Optional[int] = None
    baselineMimeType: Optional[str] = None
    baselineBase64: Optional[str] = None
    diffBase64: Optional[str] = None
    note: Optional[str] = None

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self)


def _try_pillow_pixel_diff(
    baseline_bytes: bytes,
    current_bytes: bytes,
) -> Optional[Tuple[float, int, int, Optional[str]]]:
    """If Pillow is installed, compute pixel diff percentage and a red-highlighted diff PNG."""
    try:
        from PIL import Image, ImageChops  # type: ignore
    except ImportError:
        return None

    try:
        img_a = Image.open(io.BytesIO(baseline_bytes)).convert("RGB")
        img_b = Image.open(io.BytesIO(current_bytes)).convert("RGB")
        if img_a.size != img_b.size:
            return None
        diff = ImageChops.difference(img_a, img_b)
        diff_data = diff.getdata()
        total = img_a.size[0] * img_a.size[1]
        if total <= 0:
            return None

        changed = 0
        highlight = Image.new("RGBA", img_a.size)
        cur_rgba = img_b.convert("RGBA")
        cur_pixels = list(cur_rgba.getdata())
        out_pixels: List[Tuple[int, int, int, int]] = []
        threshold = 12  # per-channel sum threshold to ignore tiny compression jitter

        for idx, (dr, dg, db) in enumerate(diff_data):
            if (dr + dg + db) > threshold:
                changed += 1
                out_pixels.append((255, 59, 92, 230))
            else:
                r, g, b, _ = cur_pixels[idx]
                out_pixels.append((int(r * 0.45), int(g * 0.45), int(b * 0.45), 255))

        diff_pct = round((changed / float(total)) * 100.0, 3)
        if changed == 0 or diff_pct == 0.0:
            return 0.0, 0, total, None

        highlight.putdata(out_pixels)
        buf = io.BytesIO()
        highlight.save(buf, format="PNG")
        diff_b64 = base64.b64encode(buf.getvalue()).decode("ascii")
        return diff_pct, changed, total, diff_b64
    except Exception:
        return None


def _load_scene_bytes(
    scene: Dict[str, Any],
    allowed_dir: Optional[Path] = None,
) -> Optional[bytes]:
    decoded = decode_validated_image_b64(scene.get("screenshotBase64"))
    if decoded is not None:
        return decoded[0]
    fpath = scene.get("screenshotFile")
    if isinstance(fpath, str) and fpath:
        loaded = _read_safe_image_file(fpath, allowed_dir)
        if loaded is not None:
            return loaded[0]
    return None


def _safe_filename_stem(raw: str) -> Optional[str]:
    val = raw.strip()
    if not val or "/" in val or "\\" in val or ".." in val or "\x00" in val:
        return None
    return val


def _find_baseline_bytes(
    scene: Dict[str, Any],
    baseline_dir: Path,
    baseline_report_cache: Optional[Dict[str, bytes]] = None,
) -> Tuple[Optional[bytes], Optional[str]]:
    """Locate matching baseline image bytes for ``scene`` inside ``baseline_dir``."""
    candidates_names: List[str] = []
    for key in ("slug", "scene", "stepId"):
        val = scene.get(key)
        if isinstance(val, str) and val.strip():
            s = val.strip()
            if s not in candidates_names:
                candidates_names.append(s)
            if key == "scene":
                slugged = slugify_scene(s)
                if slugged not in candidates_names:
                    candidates_names.append(slugged)

    # Direct image files in baseline_dir (strictly contained inside baseline_dir)
    for stem in candidates_names:
        safe_stem = _safe_filename_stem(stem)
        if not safe_stem:
            continue
        for ext in (".png", ".jpg", ".jpeg", ".webp"):
            p = baseline_dir / f"{safe_stem}{ext}"
            loaded = _read_safe_image_file(str(p), baseline_dir)
            if loaded is not None:
                return loaded[0], p.name

    # Embedded screenshots from baseline_dir/run_report.json
    if baseline_report_cache:
        for key in candidates_names:
            if key in baseline_report_cache:
                return baseline_report_cache[key], f"run_report.json#{key}"

    return None, None


def _load_baseline_report_index(baseline_dir: Path) -> Dict[str, bytes]:
    index: Dict[str, bytes] = {}
    rep_file = baseline_dir / "run_report.json"
    if not _is_path_within_dir(rep_file, baseline_dir):
        return index
    try:
        data = json.loads(rep_file.read_text(encoding="utf-8"))
    except Exception:
        return index
    for sc in data.get("scenes") or []:
        if not isinstance(sc, dict):
            continue
        raw = _load_scene_bytes(sc, allowed_dir=baseline_dir)
        if raw is None:
            continue
        for k in ("slug", "scene", "stepId"):
            val = sc.get(k)
            if isinstance(val, str) and val.strip():
                index[val.strip()] = raw
    return index


def compare_with_baseline(
    scene: Dict[str, Any],
    baseline_dir: Optional[str],
    baseline_report_cache: Optional[Dict[str, bytes]] = None,
    use_pillow: bool = True,
    allowed_dir: Optional[Path] = None,
) -> Optional[BaselineDiffResult]:
    """Compare a scene screenshot against a baseline directory with graceful stdlib fallback."""
    if not baseline_dir:
        return None
    bdir = Path(baseline_dir)
    if not bdir.exists() or not bdir.is_dir():
        return BaselineDiffResult(
            status="new",
            engine="stdlib-sha256",
            note=f"Baseline directory not found: {bdir.name}",
        )

    cur_bytes = _load_scene_bytes(scene, allowed_dir=allowed_dir)
    if cur_bytes is None:
        return BaselineDiffResult(
            status="missing_current",
            engine="stdlib-sha256",
            note="Current scene has no valid screenshot bytes",
        )

    cur_info = parse_image_info(cur_bytes)
    cache = baseline_report_cache if baseline_report_cache is not None else _load_baseline_report_index(bdir)
    base_bytes, base_src = _find_baseline_bytes(scene, bdir, cache)

    if base_bytes is None:
        return BaselineDiffResult(
            status="new",
            engine="stdlib-sha256",
            currentWidth=cur_info["width"],
            currentHeight=cur_info["height"],
            currentBytes=cur_info["bytes"],
            currentSha256=cur_info["sha256"],
            note="No matching baseline screenshot found (new scene)",
        )

    base_info = parse_image_info(base_bytes)
    base_mime = validate_image_mime(base_info.get("mimeType"))
    if base_mime is None:
        return BaselineDiffResult(
            status="new",
            engine="stdlib-sha256",
            currentWidth=cur_info["width"],
            currentHeight=cur_info["height"],
            currentBytes=cur_info["bytes"],
            currentSha256=cur_info["sha256"],
            note="Baseline screenshot rejected (unsupported MIME/image format)",
        )
    base_b64 = base64.b64encode(base_bytes).decode("ascii")

    if cur_info["sha256"] == base_info["sha256"]:
        return BaselineDiffResult(
            status="unchanged",
            engine="stdlib-sha256",
            baselineSource=base_src,
            baselineWidth=base_info["width"],
            baselineHeight=base_info["height"],
            currentWidth=cur_info["width"],
            currentHeight=cur_info["height"],
            baselineBytes=base_info["bytes"],
            currentBytes=cur_info["bytes"],
            baselineSha256=base_info["sha256"],
            currentSha256=cur_info["sha256"],
            diffPercent=0.0,
            baselineMimeType=base_mime,
            baselineBase64=base_b64,
            note="Identical SHA-256 digest",
        )

    size_changed = (
        base_info["width"] > 0
        and cur_info["width"] > 0
        and (base_info["width"] != cur_info["width"] or base_info["height"] != cur_info["height"])
    )
    if size_changed:
        return BaselineDiffResult(
            status="size_changed",
            engine="stdlib-sha256",
            baselineSource=base_src,
            baselineWidth=base_info["width"],
            baselineHeight=base_info["height"],
            currentWidth=cur_info["width"],
            currentHeight=cur_info["height"],
            baselineBytes=base_info["bytes"],
            currentBytes=cur_info["bytes"],
            baselineSha256=base_info["sha256"],
            currentSha256=cur_info["sha256"],
            baselineMimeType=base_mime,
            baselineBase64=base_b64,
            note=(
                f"Resolution changed from {base_info['width']}x{base_info['height']} "
                f"to {cur_info['width']}x{cur_info['height']}"
            ),
        )

    # Same dimensions, different bytes: optionally run Pillow pixel diff
    if use_pillow:
        pil_res = _try_pillow_pixel_diff(base_bytes, cur_bytes)
        if pil_res is not None:
            diff_pct, changed_px, total_px, diff_b64 = pil_res
            is_unchanged = changed_px == 0 or diff_pct == 0.0
            return BaselineDiffResult(
                status="unchanged" if is_unchanged else "changed",
                engine="pillow",
                baselineSource=base_src,
                baselineWidth=base_info["width"],
                baselineHeight=base_info["height"],
                currentWidth=cur_info["width"],
                currentHeight=cur_info["height"],
                baselineBytes=base_info["bytes"],
                currentBytes=cur_info["bytes"],
                baselineSha256=base_info["sha256"],
                currentSha256=cur_info["sha256"],
                diffPercent=diff_pct,
                changedPixels=changed_px,
                totalPixels=total_px,
                baselineMimeType=base_mime,
                baselineBase64=base_b64,
                diffBase64=diff_b64,
                note=(
                    "Pixel diff: 0.00% (visually identical)"
                    if is_unchanged
                    else f"Pixel diff: {diff_pct:.2f}% ({changed_px}/{total_px} px changed)"
                ),
            )

    delta_bytes = cur_info["bytes"] - base_info["bytes"]
    sign = "+" if delta_bytes >= 0 else ""
    return BaselineDiffResult(
        status="changed",
        engine="stdlib-sha256",
        baselineSource=base_src,
        baselineWidth=base_info["width"],
        baselineHeight=base_info["height"],
        currentWidth=cur_info["width"],
        currentHeight=cur_info["height"],
        baselineBytes=base_info["bytes"],
        currentBytes=cur_info["bytes"],
        baselineSha256=base_info["sha256"],
        currentSha256=cur_info["sha256"],
        baselineMimeType=base_mime,
        baselineBase64=base_b64,
        note=f"SHA-256 changed ({sign}{delta_bytes} bytes; install Pillow for pixel-level diff)",
    )


def _compute_overlay_rect(
    finding: Dict[str, Any],
    scene: Dict[str, Any],
) -> Dict[str, Any]:
    """Compute normalized percentage overlay coordinates ``(leftPct, topPct, widthPct, heightPct)``.

    Properly accounts for downscaled thumbnail screenshots (e.g. ``maxWidth``) in both
    window-scoped and display-scoped capture modes by projecting UI coordinates from the
    original coordinate space onto the captured image aspect/scale.
    """
    bounds = finding.get("bounds") or {"left": 0, "top": 0, "right": 0, "bottom": 0}
    win_bounds = finding.get("windowBounds") or {"left": 0, "top": 0, "right": 0, "bottom": 0}
    shot_meta = scene.get("screenshotMeta") or {}
    shot_mode = str(shot_meta.get("mode") or "auto").lower()
    img_w = int(shot_meta.get("width") or 0)
    img_h = int(shot_meta.get("height") or 0)

    win_l = int(win_bounds.get("left", 0))
    win_t = int(win_bounds.get("top", 0))
    win_r = int(win_bounds.get("right", 0))
    win_b = int(win_bounds.get("bottom", 0))
    win_w = max(0, win_r - win_l)
    win_h = max(0, win_b - win_t)

    # Decide coordinate origin & full-resolution reference canvas dimensions
    if shot_mode == "display":
        origin_x, origin_y = 0.0, 0.0
        disp_w = int(shot_meta.get("displayWidth") or 0)
        disp_h = int(shot_meta.get("displayHeight") or 0)
        if disp_w <= 0 or disp_h <= 0:
            # Infer display coordinate space from windows in the scene
            max_r, max_b = win_r, win_b
            for w in scene.get("windows") or []:
                if isinstance(w, dict) and isinstance(w.get("bounds"), dict):
                    wb = w["bounds"]
                    max_r = max(max_r, int(wb.get("right", 0)))
                    max_b = max(max_b, int(wb.get("bottom", 0)))
            disp_w = max(disp_w, max_r)
            disp_h = max(disp_h, max_b)

        if disp_w > 0 and disp_h > 0 and (disp_w > img_w or disp_h > img_h or img_w <= 0 or img_h <= 0):
            # Thumbnail downscaled relative to full display coordinates: map using full display dims
            ref_w, ref_h = float(disp_w), float(disp_h)
        elif img_w > 0 and img_h > 0:
            ref_w, ref_h = float(img_w), float(img_h)
        else:
            return {"leftPct": 0.0, "topPct": 0.0, "widthPct": 4.0, "heightPct": 4.0, "isZeroSize": True, "clipped": False}
    elif win_w > 0 and win_h > 0:
        # Window-scoped screenshots map window bounds -> full image (auto-scales for downscaled thumbnails)
        origin_x, origin_y = float(win_l), float(win_t)
        ref_w, ref_h = float(win_w), float(win_h)
    elif img_w > 0 and img_h > 0:
        origin_x, origin_y = 0.0, 0.0
        ref_w, ref_h = float(img_w), float(img_h)
    else:
        return {"leftPct": 0.0, "topPct": 0.0, "widthPct": 4.0, "heightPct": 4.0, "isZeroSize": True, "clipped": False}

    scale_x = round(img_w / ref_w, 4) if (img_w > 0 and ref_w > 0) else 1.0
    scale_y = round(img_h / ref_h, 4) if (img_h > 0 and ref_h > 0) else 1.0

    bl = int(bounds.get("left", 0))
    bt = int(bounds.get("top", 0))
    br = int(bounds.get("right", 0))
    bb = int(bounds.get("bottom", 0))
    bw = br - bl
    bh = bb - bt
    is_zero = bw <= 0 or bh <= 0

    raw_left = ((bl - origin_x) / ref_w) * 100.0
    raw_top = ((bt - origin_y) / ref_h) * 100.0
    raw_right = ((br - origin_x) / ref_w) * 100.0
    raw_bottom = ((bb - origin_y) / ref_h) * 100.0

    clipped = raw_left < 0.0 or raw_top < 0.0 or raw_right > 100.0 or raw_bottom > 100.0

    clamped_l = max(0.0, min(98.0, raw_left))
    clamped_t = max(0.0, min(98.0, raw_top))
    if is_zero:
        w_pct = 2.6
        h_pct = 3.2
    else:
        clamped_r = max(clamped_l + 1.2, min(100.0, raw_right))
        clamped_b = max(clamped_t + 1.2, min(100.0, raw_bottom))
        w_pct = clamped_r - clamped_l
        h_pct = clamped_b - clamped_t

    return {
        "leftPct": round(clamped_l, 3),
        "topPct": round(clamped_t, 3),
        "widthPct": round(w_pct, 3),
        "heightPct": round(h_pct, 3),
        "scaleX": scale_x,
        "scaleY": scale_y,
        "isZeroSize": is_zero,
        "clipped": clipped,
    }


def enrich_report(
    report: Dict[str, Any],
    baseline_dir: Optional[str] = None,
    use_pillow: bool = True,
    allowed_dir: Optional[Path] = None,
) -> Dict[str, Any]:
    """Validate embedded/file images, deduplicate slugs, attach overlays & baseline diffs."""
    data = copy.deepcopy(report)
    scenes = data.get("scenes") or []

    baseline_cache: Optional[Dict[str, bytes]] = None
    if baseline_dir:
        bdir = Path(baseline_dir)
        if bdir.is_dir():
            baseline_cache = _load_baseline_report_index(bdir)

    baseline_summary = {
        "enabled": bool(baseline_dir),
        "unchanged": 0,
        "changed": 0,
        "size_changed": 0,
        "new": 0,
    }

    seen_slugs: Dict[str, int] = {}

    for sc in scenes:
        if not isinstance(sc, dict):
            continue

        # Ensure collision-safe unique slugs across all scenes
        raw_slug = sc.get("slug") or slugify_scene(str(sc.get("scene") or sc.get("stepId") or "scene"))
        base_slug = str(raw_slug).strip() or slugify_scene("scene")
        if base_slug in seen_slugs:
            n = seen_slugs[base_slug] + 1
            while f"{base_slug}_{n}" in seen_slugs:
                n += 1
            seen_slugs[base_slug] = n
            final_slug = f"{base_slug}_{n}"
            seen_slugs[final_slug] = 1
            sc["slug"] = final_slug
        else:
            seen_slugs[base_slug] = 1
            sc["slug"] = base_slug

        # Strictly validate screenshotBase64 / screenshotFile (anti-XSS & anti-LFI)
        meta = sc.setdefault("screenshotMeta", {})
        validated_img: Optional[Tuple[bytes, str]] = None
        if sc.get("screenshotBase64") is not None:
            validated_img = decode_validated_image_b64(sc.get("screenshotBase64"))
            if validated_img is None:
                # Reject invalid base64 or non-whitelisted MIME (e.g. SVG/HTML)
                sc["screenshotBase64"] = None
                meta["mimeType"] = None
                sc["screenshotError"] = sc.get("screenshotError") or "Rejected invalid or disallowed screenshot payload"
        if validated_img is None and sc.get("screenshotFile"):
            validated_img = _read_safe_image_file(str(sc.get("screenshotFile")), allowed_dir)
            if validated_img is not None:
                sc["screenshotBase64"] = base64.b64encode(validated_img[0]).decode("ascii")
            else:
                # Clear potentially untrusted path so it is never leaked or trusted
                sc["screenshotBase64"] = None

        if validated_img is not None:
            raw, verified_mime = validated_img
            info = parse_image_info(raw)
            # Always overwrite mimeType with verified magic-byte MIME (never trust attacker header/JSON)
            meta["mimeType"] = verified_mime
            if not meta.get("width"):
                meta["width"] = info["width"]
            if not meta.get("height"):
                meta["height"] = info["height"]
            if not meta.get("bytes"):
                meta["bytes"] = info["bytes"]
            if not meta.get("sha256"):
                meta["sha256"] = info["sha256"]
        else:
            meta["mimeType"] = None

        # Sanitize any pre-existing baselineDiff images as well
        existing_bdiff = sc.get("baselineDiff")
        if isinstance(existing_bdiff, dict):
            if existing_bdiff.get("baselineBase64"):
                dec_b = decode_validated_image_b64(existing_bdiff.get("baselineBase64"))
                if dec_b is None:
                    existing_bdiff["baselineBase64"] = None
                    existing_bdiff["baselineMimeType"] = None
                else:
                    existing_bdiff["baselineMimeType"] = dec_b[1]
            if existing_bdiff.get("diffBase64"):
                dec_d = decode_validated_image_b64(existing_bdiff.get("diffBase64"))
                if dec_d is None:
                    existing_bdiff["diffBase64"] = None

        # Compute overlay rectangles for every finding
        audit = sc.get("audit") or {}
        for f in audit.get("findings") or []:
            if isinstance(f, dict):
                f["overlay"] = _compute_overlay_rect(f, sc)
                f["ruleLabel"] = RULE_LABELS.get(str(f.get("rule") or ""), str(f.get("rule") or ""))

        # Run baseline comparison if requested
        if baseline_dir:
            diff_res = compare_with_baseline(
                scene=sc,
                baseline_dir=baseline_dir,
                baseline_report_cache=baseline_cache,
                use_pillow=use_pillow,
                allowed_dir=allowed_dir,
            )
            if diff_res is not None:
                sc["baselineDiff"] = diff_res.to_dict()
                st = diff_res.status
                if st in baseline_summary:
                    baseline_summary[st] += 1

    data["baselineSummary"] = baseline_summary
    return data


def _enrich_report_for_html(
    report: Dict[str, Any],
    baseline_dir: Optional[str] = None,
    use_pillow: bool = True,
    allowed_dir: Optional[Path] = None,
) -> Dict[str, Any]:
    return enrich_report(
        report,
        baseline_dir=baseline_dir,
        use_pillow=use_pillow,
        allowed_dir=allowed_dir,
    )


def _safe_json_for_script(obj: Any) -> str:
    raw = json.dumps(obj, ensure_ascii=False, separators=(",", ":"))
    return (
        raw.replace("<", "\\u003c")
        .replace(">", "\\u003e")
        .replace("&", "\\u0026")
        .replace("\u2028", "\\u2028")
        .replace("\u2029", "\\u2029")
    )


def generate_html_report(
    report: Dict[str, Any],
    output_path: Optional[str] = None,
    baseline_dir: Optional[str] = None,
    title: Optional[str] = None,
    use_pillow: bool = True,
    allowed_dir: Optional[Path] = None,
) -> str:
    """Render an offline self-contained interactive HTML visual QA report.

    Guarantees zero external CDN/network references (all CSS, JS, and images are inlined)
    and enforces strict CSP, MIME whitelist, base64 validation, and LFI directory confinement.
    """
    effective_allowed_dir = allowed_dir
    if effective_allowed_dir is None and output_path:
        effective_allowed_dir = Path(output_path).resolve().parent

    enriched = enrich_report(
        report,
        baseline_dir=baseline_dir,
        use_pillow=use_pillow,
        allowed_dir=effective_allowed_dir,
    )
    page_title = title or f"PicoCU Spatial QA Report — {enriched.get('flowName') or 'Audit'}"
    escaped_title = html.escape(page_title, quote=True)

    summary = enriched.get("summary")
    if not isinstance(summary, dict):
        summary = {}
        enriched["summary"] = summary
    raw_overall = summary.get("overallStatus")
    if raw_overall is None:
        overall = "PASS"
    elif isinstance(raw_overall, str) and raw_overall in _ALLOWED_OVERALL_STATUSES:
        overall = raw_overall
    else:
        overall = "FAIL"
    summary["overallStatus"] = overall
    p1_cnt = int(summary.get("p1Findings", 0))
    p2_cnt = int(summary.get("p2Findings", 0))
    scene_cnt = int(summary.get("sceneCount", len(enriched.get("scenes") or [])))
    embedded_json = _safe_json_for_script(enriched)

    replacements = {
        "__TITLE__": escaped_title,
        "__OVERALL__": overall,
        "__P1_COUNT__": str(p1_cnt),
        "__P2_COUNT__": str(p2_cnt),
        "__SCENE_COUNT__": str(scene_cnt),
        "__REPORT_JSON__": embedded_json,
    }
    html_doc = _TEMPLATE_PLACEHOLDER_RE.sub(
        lambda m: replacements[m.group(0)],
        _HTML_TEMPLATE,
    )

    if output_path:
        out = Path(output_path)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(html_doc, encoding="utf-8")

    return html_doc


_HTML_TEMPLATE = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data: blob:; style-src 'unsafe-inline'; script-src 'unsafe-inline'; object-src 'none'; base-uri 'none'; form-action 'none'; connect-src 'none';" />
<title>__TITLE__</title>
<style>
:root {
  --bg: #0b1020;
  --surface: #131a2e;
  --surface-2: #1b2440;
  --border: #2a3659;
  --text: #e8eefc;
  --muted: #93a3c7;
  --accent: #4f8cff;
  --p1: #ff4d6d;
  --p1-bg: rgba(255, 77, 109, 0.16);
  --p2: #f59e0b;
  --p2-bg: rgba(245, 158, 11, 0.16);
  --pass: #22c55e;
  --pass-bg: rgba(34, 197, 94, 0.16);
  --info: #38bdf8;
  --mono: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, "Liberation Mono", monospace;
  --sans: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif;
}
* { box-sizing: border-box; }
body {
  margin: 0;
  font-family: var(--sans);
  background: var(--bg);
  color: var(--text);
  line-height: 1.5;
}
.container {
  max-width: 1440px;
  margin: 0 auto;
  padding: 20px 24px 64px;
}
.header {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  padding: 18px 22px;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 14px;
  margin-bottom: 18px;
}
.header-title {
  display: flex;
  align-items: center;
  gap: 12px;
}
.header h1 {
  margin: 0;
  font-size: 20px;
  font-weight: 700;
}
.meta-row {
  color: var(--muted);
  font-size: 12px;
  margin-top: 4px;
  font-family: var(--mono);
}
.badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 10px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 700;
  letter-spacing: 0.4px;
}
.badge-PASS { background: var(--pass-bg); color: var(--pass); border: 1px solid rgba(34,197,94,0.4); }
.badge-WARN { background: var(--p2-bg); color: var(--p2); border: 1px solid rgba(245,158,11,0.4); }
.badge-FAIL { background: var(--p1-bg); color: var(--p1); border: 1px solid rgba(255,77,109,0.4); }
.badge-P1 { background: var(--p1-bg); color: var(--p1); border: 1px solid rgba(255,77,109,0.45); }
.badge-P2 { background: var(--p2-bg); color: var(--p2); border: 1px solid rgba(245,158,11,0.45); }
.badge-unchanged { background: var(--pass-bg); color: var(--pass); }
.badge-changed { background: var(--p2-bg); color: var(--p2); }
.badge-size_changed { background: var(--p1-bg); color: var(--p1); }
.badge-new { background: rgba(56,189,248,0.16); color: var(--info); }
.badge-passed { background: var(--pass-bg); color: var(--pass); }
.badge-failed { background: var(--p1-bg); color: var(--p1); }
.badge-skipped { background: var(--p2-bg); color: var(--p2); }

.btn {
  cursor: pointer;
  border: 1px solid var(--border);
  background: var(--surface-2);
  color: var(--text);
  padding: 7px 13px;
  border-radius: 8px;
  font-size: 13px;
  font-weight: 500;
  transition: background 0.15s, border-color 0.15s;
}
.btn:hover { background: #263357; border-color: var(--accent); }
.btn-primary { background: var(--accent); border-color: var(--accent); color: #fff; }
.btn-primary:hover { background: #3b78f0; }
.btn-sm { padding: 4px 9px; font-size: 12px; }
.btn.active { background: var(--accent); border-color: var(--accent); color: #fff; }

.kpi-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(165px, 1fr));
  gap: 12px;
  margin-bottom: 18px;
}
.kpi-card {
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 12px;
  padding: 14px 16px;
}
.kpi-label { font-size: 12px; color: var(--muted); }
.kpi-val { font-size: 26px; font-weight: 700; margin-top: 4px; font-family: var(--mono); }
.kpi-sub { font-size: 11px; color: var(--muted); margin-top: 2px; }

.toolbar {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: center;
  padding: 12px 16px;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 12px;
  margin-bottom: 18px;
}
.toolbar select, .toolbar input[type="text"] {
  background: var(--surface-2);
  color: var(--text);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 6px 10px;
  font-size: 13px;
}
.toolbar input[type="text"] { min-width: 210px; }
.toolbar label {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: var(--muted);
  cursor: pointer;
}

.section-title {
  font-size: 16px;
  font-weight: 700;
  margin: 24px 0 12px;
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.scene-card {
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 14px;
  margin-bottom: 20px;
  overflow: hidden;
}
.scene-head {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  padding: 12px 16px;
  background: var(--surface-2);
  border-bottom: 1px solid var(--border);
}
.scene-name { font-size: 15px; font-weight: 700; }
.scene-meta { font-size: 12px; color: var(--muted); font-family: var(--mono); }
.scene-body {
  display: grid;
  grid-template-columns: minmax(340px, 1.35fr) minmax(320px, 1fr);
  gap: 16px;
  padding: 16px;
}
@media (max-width: 980px) {
  .scene-body { grid-template-columns: 1fr; }
}

.visual-pane {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.view-tabs {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
  justify-content: space-between;
}
.stage-wrap {
  position: relative;
  width: 100%;
  background: #070b16;
  border: 1px solid var(--border);
  border-radius: 10px;
  overflow: hidden;
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 220px;
}
.overlay-stage {
  position: relative;
  display: inline-block;
  max-width: 100%;
  line-height: 0;
  cursor: zoom-in;
}
.overlay-stage img {
  display: block;
  max-width: 100%;
  max-height: 540px;
  height: auto;
  user-select: none;
}
.overlay-layer {
  position: absolute;
  inset: 0;
  pointer-events: none;
}
.defect-box {
  position: absolute;
  pointer-events: auto;
  cursor: pointer;
  border-radius: 3px;
  transition: transform 0.12s, box-shadow 0.12s, opacity 0.15s;
}
.defect-box.sev-P1 {
  border: 2px solid #ff4d6d;
  background: rgba(255, 77, 109, 0.18);
  box-shadow: 0 0 0 1px rgba(0, 0, 0, 0.55);
}
.defect-box.sev-P2 {
  border: 2px dashed #f59e0b;
  background: rgba(245, 158, 11, 0.16);
  box-shadow: 0 0 0 1px rgba(0, 0, 0, 0.55);
}
.defect-box.zero-size {
  border-style: dotted;
  background: rgba(255, 77, 109, 0.45);
}
.defect-box.selected, .defect-box:hover {
  z-index: 20;
  box-shadow: 0 0 0 3px #ffffff, 0 0 14px rgba(79, 140, 255, 0.85);
}
.defect-tag {
  position: absolute;
  top: -19px;
  left: -2px;
  padding: 1px 5px;
  border-radius: 3px;
  font-size: 10px;
  font-weight: 700;
  font-family: var(--mono);
  line-height: 1.3;
  white-space: nowrap;
  color: #fff;
}
.sev-P1 .defect-tag { background: #e11d48; }
.sev-P2 .defect-tag { background: #d97706; }

.compare-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
  width: 100%;
  padding: 10px;
}
.compare-col { text-align: center; }
.compare-col img { max-width: 100%; max-height: 460px; border-radius: 6px; border: 1px solid var(--border); }
.compare-label { font-size: 11px; color: var(--muted); margin-bottom: 4px; font-family: var(--mono); }

.slider-compare {
  position: relative;
  display: inline-block;
  max-width: 100%;
  line-height: 0;
  user-select: none;
}
.slider-compare img { display: block; max-width: 100%; max-height: 500px; }
.slider-after-clip {
  position: absolute;
  top: 0; left: 0; bottom: 0;
  overflow: hidden;
  border-right: 2px solid var(--accent);
}
.slider-after-clip img { max-width: none; height: 100%; width: auto; }
.slider-range { width: 100%; margin-top: 8px; }

.findings-pane {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 600px;
  overflow-y: auto;
  padding-right: 4px;
}
.finding-item {
  border: 1px solid var(--border);
  background: var(--surface-2);
  border-radius: 10px;
  padding: 10px 12px;
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s;
}
.finding-item:hover, .finding-item.selected {
  border-color: var(--accent);
  background: #202d50;
}
.finding-top {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-bottom: 4px;
}
.finding-rule { font-weight: 700; font-size: 13px; }
.finding-ref { font-family: var(--mono); font-size: 12px; color: var(--info); }
.finding-msg { font-size: 12.5px; color: var(--text); margin: 4px 0; }
.finding-coords { font-size: 11px; color: var(--muted); font-family: var(--mono); }
.finding-fix {
  margin-top: 6px;
  padding: 6px 8px;
  border-radius: 6px;
  background: rgba(79, 140, 255, 0.1);
  border-left: 3px solid var(--accent);
  font-size: 12px;
  color: #cfe0ff;
}

.steps-table {
  width: 100%;
  border-collapse: collapse;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 12px;
  overflow: hidden;
  font-size: 13px;
}
.steps-table th, .steps-table td {
  padding: 10px 12px;
  border-bottom: 1px solid var(--border);
  text-align: left;
  vertical-align: top;
}
.steps-table th {
  background: var(--surface-2);
  color: var(--muted);
  font-size: 12px;
  font-weight: 600;
}
.step-detail-pre {
  margin: 6px 0 0;
  padding: 8px;
  border-radius: 6px;
  background: #0a0f1f;
  color: #b7c8eb;
  font-size: 11px;
  font-family: var(--mono);
  overflow-x: auto;
  max-height: 220px;
}

.empty-box {
  padding: 24px;
  text-align: center;
  color: var(--muted);
  font-size: 13px;
}

.lightbox {
  display: none;
  position: fixed;
  inset: 0;
  z-index: 999;
  background: rgba(5, 8, 18, 0.92);
  padding: 24px;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
}
.lightbox.open { display: flex; }
.lightbox-bar {
  width: 100%;
  max-width: 1280px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  color: var(--text);
}
.lightbox-stage {
  position: relative;
  display: inline-block;
  max-width: 92vw;
  max-height: 82vh;
  line-height: 0;
}
.lightbox-stage img {
  display: block;
  max-width: 92vw;
  max-height: 82vh;
  border: 1px solid var(--border);
  border-radius: 8px;
}
</style>
</head>
<body data-overall="__OVERALL__" data-p1="__P1_COUNT__" data-p2="__P2_COUNT__" data-scenes="__SCENE_COUNT__">
<div class="container">
  <header class="header">
    <div>
      <div class="header-title">
        <h1 id="report-title">__TITLE__</h1>
        <span id="overall-badge" class="badge badge-__OVERALL__">__OVERALL__</span>
      </div>
      <div id="report-meta" class="meta-row"></div>
    </div>
    <div style="display:flex;gap:8px;flex-wrap:wrap;">
      <button type="button" class="btn btn-primary" id="btn-export-json">Export JSON</button>
    </div>
  </header>

  <section id="kpi-grid" class="kpi-grid"></section>

  <section class="toolbar" aria-label="Filters">
    <select id="filter-scene"><option value="">All Scenes</option></select>
    <select id="filter-severity">
      <option value="">All Severities</option>
      <option value="P1">P1 Critical Only</option>
      <option value="P2">P2 Warning Only</option>
    </select>
    <select id="filter-rule">
      <option value="">All Rules</option>
      <option value="zero_size_interactive">Zero-Size Interactive</option>
      <option value="window_clipping">Window Clipping</option>
      <option value="small_touch_target">Small Touch/Ray Target</option>
      <option value="clickable_overlap">Clickable Overlap</option>
      <option value="missing_a11y_label">Missing A11y Label</option>
    </select>
    <input type="text" id="filter-search" placeholder="Search @ref, pkg, viewId, text..." />
    <label><input type="checkbox" id="toggle-p1" checked /> Show P1 Overlays</label>
    <label><input type="checkbox" id="toggle-p2" checked /> Show P2 Overlays</label>
    <label><input type="checkbox" id="toggle-labels" checked /> Show Ref Tags</label>
  </section>

  <div class="section-title">
    <span>Visual Inspection &amp; Defect Overlays</span>
    <span id="visible-finding-count" class="scene-meta"></span>
  </div>
  <div id="scenes-container"></div>

  <div class="section-title">
    <span>Execution Steps Timeline</span>
  </div>
  <div id="steps-container"></div>
</div>

<div id="lightbox" class="lightbox" role="dialog" aria-modal="true">
  <div class="lightbox-bar">
    <span id="lightbox-title" style="font-weight:700;"></span>
    <button type="button" class="btn" id="lightbox-close">Close (Esc)</button>
  </div>
  <div id="lightbox-stage" class="lightbox-stage"></div>
</div>

<script type="application/json" id="picocu-report-data">__REPORT_JSON__</script>
<script>
(function () {
  "use strict";
  var rawNode = document.getElementById("picocu-report-data");
  var REPORT = JSON.parse(rawNode.textContent || "{}");
  var SCENES = REPORT.scenes || [];
  var STEPS = REPORT.steps || [];
  var SUMMARY = REPORT.summary || {};
  var BASELINE = REPORT.baselineSummary || {};
  var ALLOWED_MIMES = { "image/png": true, "image/jpeg": true, "image/webp": true };
  var B64_RE = /^[A-Za-z0-9+/]+={0,2}$/;

  var state = {
    scene: "",
    severity: "",
    rule: "",
    search: "",
    showP1: true,
    showP2: true,
    showLabels: true,
    selectedFindingKey: null,
    sceneViewMode: {}
  };

  function esc(str) {
    return String(str == null ? "" : str)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function dataUri(b64, mime) {
    var safeMime = (typeof mime === "string" && ALLOWED_MIMES[mime.toLowerCase()]) ? mime.toLowerCase() : "";
    if (!safeMime || typeof b64 !== "string" || !B64_RE.test(b64)) {
      return "";
    }
    return "data:" + safeMime + ";base64," + b64;
  }

  function renderHeaderAndKpis() {
    var cfg = REPORT.config || {};
    var metaParts = [
      "Run: " + (REPORT.runId || "-"),
      "Started: " + (REPORT.startedAt || "-"),
      "Duration: " + (REPORT.durationMs || 0) + "ms",
      "Density: " + (cfg.density || 2.0) + "x",
      "MinTouch: " + (cfg.minTouchDp || 44) + "dp (" + (cfg.minTouchPx || 88) + "px)"
    ];
    if (REPORT.targetUrl) metaParts.push("Target: " + REPORT.targetUrl);
    document.getElementById("report-meta").textContent = metaParts.join("  |  ");

    var baselineChanged = (BASELINE.changed || 0) + (BASELINE.size_changed || 0);
    var kpis = [
      { label: "Scenes Audited", val: SUMMARY.sceneCount || SCENES.length, sub: "Snapshots captured" },
      { label: "P1 Critical", val: SUMMARY.p1Findings || 0, sub: "Zero-size / Clip / Overlap / Tiny", color: (SUMMARY.p1Findings || 0) > 0 ? "var(--p1)" : "var(--pass)" },
      { label: "P2 Warnings", val: SUMMARY.p2Findings || 0, sub: "Small target / Missing label", color: (SUMMARY.p2Findings || 0) > 0 ? "var(--p2)" : "var(--pass)" },
      { label: "Steps Passed", val: (SUMMARY.passedSteps || 0) + "/" + (SUMMARY.totalSteps || STEPS.length), sub: "Failed: " + (SUMMARY.failedSteps || 0) + ", Skipped: " + (SUMMARY.skippedSteps || 0) },
      { label: "Baseline Diffs", val: BASELINE.enabled ? baselineChanged : "N/A", sub: BASELINE.enabled ? ("Unchanged: " + (BASELINE.unchanged || 0) + ", New: " + (BASELINE.new || 0)) : "No --baseline provided" }
    ];
    var grid = document.getElementById("kpi-grid");
    grid.innerHTML = kpis.map(function (k) {
      var style = k.color ? ' style="color:' + k.color + '"' : "";
      return '<div class="kpi-card"><div class="kpi-label">' + esc(k.label) +
        '</div><div class="kpi-val"' + style + '>' + esc(k.val) +
        '</div><div class="kpi-sub">' + esc(k.sub) + '</div></div>';
    }).join("");

    var sel = document.getElementById("filter-scene");
    SCENES.forEach(function (sc) {
      var opt = document.createElement("option");
      opt.value = sc.slug || sc.scene || "";
      opt.textContent = sc.scene || sc.stepId || "scene";
      sel.appendChild(opt);
    });
  }

  function findingMatches(f) {
    if (state.severity && f.severity !== state.severity) return false;
    if (state.rule && f.rule !== state.rule) return false;
    if (state.search) {
      var q = state.search.toLowerCase();
      var hay = [f.id, f.ref, f.packageName, f.viewId, f.text, f.contentDescription, f.rule, f.message, f.fixHint].join(" ").toLowerCase();
      if (hay.indexOf(q) === -1) return false;
    }
    return true;
  }

  function overlayVisible(f) {
    if (f.severity === "P1" && !state.showP1) return false;
    if (f.severity === "P2" && !state.showP2) return false;
    return true;
  }

  function buildOverlayBoxesHtml(sceneKey, findings) {
    return findings.map(function (f) {
      if (!overlayVisible(f) || !f.overlay) return "";
      var ov = f.overlay;
      var fkey = sceneKey + "::" + f.id;
      var cls = "defect-box sev-" + esc(f.severity) + (ov.isZeroSize ? " zero-size" : "") + (state.selectedFindingKey === fkey ? " selected" : "");
      var style = "left:" + Number(ov.leftPct || 0) + "%;top:" + Number(ov.topPct || 0) + "%;width:" + Number(ov.widthPct || 0) + "%;height:" + Number(ov.heightPct || 0) + "%;";
      var tip = esc(f.id + " [" + f.severity + "] " + f.ref + " — " + f.title);
      var tagHtml = state.showLabels ? '<span class="defect-tag">' + esc(f.id + " " + f.ref) + '</span>' : "";
      return '<div class="' + cls + '" data-finding-key="' + esc(fkey) + '" style="' + style + '" title="' + tip + '">' + tagHtml + '</div>';
    }).join("");
  }

  function openLightbox(sceneIdx, findings) {
    var sc = SCENES[sceneIdx];
    if (!sc || !sc.screenshotBase64) return;
    var meta = sc.screenshotMeta || {};
    var uri = dataUri(sc.screenshotBase64, meta.mimeType);
    if (!uri) return;
    var sceneKey = "sc-" + sceneIdx;
    document.getElementById("lightbox-title").textContent = (sc.scene || sceneKey) + " (" + (meta.width || "?") + "x" + (meta.height || "?") + ")";
    var stage = document.getElementById("lightbox-stage");
    stage.innerHTML = '<img src="' + esc(uri) + '" alt="' + esc(sc.scene) + '" />' +
      '<div class="overlay-layer">' + buildOverlayBoxesHtml(sceneKey, findings) + '</div>';
    document.getElementById("lightbox").classList.add("open");
  }

  function renderScenes() {
    var container = document.getElementById("scenes-container");
    var totalMatchedFindings = 0;
    var parts = [];

    SCENES.forEach(function (sc, idx) {
      var sceneName = sc.scene || sc.stepId || ("scene-" + (idx + 1));
      var sceneFilterKey = sc.slug || sceneName;
      if (state.scene && sceneFilterKey !== state.scene && sceneName !== state.scene) return;

      var sceneKey = "sc-" + idx;
      var meta = sc.screenshotMeta || {};
      var audit = sc.audit || {};
      var allFindings = audit.findings || [];
      var findings = allFindings.filter(findingMatches);
      totalMatchedFindings += findings.length;

      var p1 = allFindings.filter(function (f) { return f.severity === "P1"; }).length;
      var p2 = allFindings.filter(function (f) { return f.severity === "P2"; }).length;
      var bdiff = sc.baselineDiff || null;
      var mode = state.sceneViewMode[sceneKey] || "overlay";

      var bdiffBadge = "";
      if (bdiff) {
        var btxt = String(bdiff.status || "").toUpperCase();
        if (bdiff.diffPercent != null) btxt += " (" + bdiff.diffPercent + "%)";
        bdiffBadge = '<span class="badge badge-' + esc(bdiff.status) + '" title="' + esc(bdiff.note || "") + '">Baseline: ' + esc(btxt) + '</span>';
      }

      var curUri = sc.screenshotBase64 ? dataUri(sc.screenshotBase64, meta.mimeType) : "";
      var baseUri = (bdiff && bdiff.baselineBase64) ? dataUri(bdiff.baselineBase64, bdiff.baselineMimeType) : "";
      var diffUri = (bdiff && bdiff.diffBase64) ? dataUri(bdiff.diffBase64, "image/png") : "";

      var modeButtons = '<button type="button" class="btn btn-sm ' + (mode === "overlay" ? "active" : "") + '" data-scene-mode="' + sceneKey + ':overlay">Overlay</button>';
      if (baseUri) {
        modeButtons += ' <button type="button" class="btn btn-sm ' + (mode === "side" ? "active" : "") + '" data-scene-mode="' + sceneKey + ':side">Side-by-Side</button>';
        modeButtons += ' <button type="button" class="btn btn-sm ' + (mode === "slider" ? "active" : "") + '" data-scene-mode="' + sceneKey + ':slider">Slider</button>';
      }
      if (diffUri) {
        modeButtons += ' <button type="button" class="btn btn-sm ' + (mode === "diff" ? "active" : "") + '" data-scene-mode="' + sceneKey + ':diff">Pixel Diff</button>';
      }

      var visualContent = '<div class="empty-box">No valid screenshot captured for this scene.</div>';
      if (curUri) {
        if (mode === "side" && baseUri) {
          visualContent = '<div class="compare-grid">' +
            '<div class="compare-col"><div class="compare-label">Baseline (' + esc(bdiff.baselineWidth + "x" + bdiff.baselineHeight) + ')</div><img src="' + esc(baseUri) + '" alt="baseline" /></div>' +
            '<div class="compare-col"><div class="compare-label">Current (' + esc(meta.width + "x" + meta.height) + ')</div><img src="' + esc(curUri) + '" alt="current" /></div>' +
            '</div>';
        } else if (mode === "slider" && baseUri) {
          visualContent = '<div style="width:100%;padding:10px;text-align:center;">' +
            '<div class="slider-compare" data-slider-box="' + sceneKey + '">' +
            '<img src="' + esc(baseUri) + '" alt="baseline" />' +
            '<div class="slider-after-clip" style="width:50%;"><img src="' + esc(curUri) + '" alt="current" /></div>' +
            '</div>' +
            '<input type="range" min="0" max="100" value="50" class="slider-range" data-slider-input="' + sceneKey + '" />' +
            '</div>';
        } else if (mode === "diff" && diffUri) {
          visualContent = '<div class="overlay-stage" data-zoom-scene="' + idx + '"><img src="' + esc(diffUri) + '" alt="pixel diff" /></div>';
        } else {
          visualContent = '<div class="overlay-stage" data-zoom-scene="' + idx + '">' +
            '<img src="' + esc(curUri) + '" alt="' + esc(sceneName) + '" />' +
            '<div class="overlay-layer">' + buildOverlayBoxesHtml(sceneKey, findings) + '</div>' +
            '</div>';
        }
      }

      var bdiffNoteHtml = bdiff && bdiff.note ? '<div class="scene-meta">Baseline (' + esc(bdiff.engine) + '): ' + esc(bdiff.note) + '</div>' : "";

      var findingsHtml = "";
      if (findings.length === 0) {
        findingsHtml = '<div class="empty-box">No layout defects matched current filters.</div>';
      } else {
        findingsHtml = findings.map(function (f) {
          var fkey = sceneKey + "::" + f.id;
          var b = f.bounds || {};
          var coordStr = "bounds=(" + b.left + "," + b.top + "," + b.right + "," + b.bottom + ") " +
            "size=" + ((b.right || 0) - (b.left || 0)) + "x" + ((b.bottom || 0) - (b.top || 0)) + "px";
          var pkgStr = f.packageName ? (" | pkg=" + f.packageName) : "";
          var vidStr = f.viewId ? (" | id=" + f.viewId) : "";
          return '<div class="finding-item' + (state.selectedFindingKey === fkey ? " selected" : "") + '" data-finding-key="' + esc(fkey) + '">' +
            '<div class="finding-top">' +
            '<span class="badge badge-' + esc(f.severity) + '">' + esc(f.severity) + '</span>' +
            '<span class="finding-ref">' + esc(f.id + " " + f.ref) + '</span>' +
            '<span class="finding-rule">' + esc(f.ruleLabel || f.rule) + '</span>' +
            '</div>' +
            '<div class="finding-msg">' + esc(f.message) + '</div>' +
            '<div class="finding-coords">' + esc(coordStr + pkgStr + vidStr) + '</div>' +
            '<div class="finding-fix">Fix: ' + esc(f.fixHint) + '</div>' +
            '</div>';
        }).join("");
      }

      parts.push(
        '<article class="scene-card" data-scene-idx="' + idx + '">' +
        '<div class="scene-head">' +
          '<div>' +
            '<span class="scene-name">' + esc(sceneName) + '</span> ' +
            '<span class="scene-meta">' + esc((meta.width || "?") + "x" + (meta.height || "?") + " | mode=" + (meta.mode || "auto") + " | nodes=" + ((audit.summary && audit.summary.nodeCount) || 0)) + '</span>' +
          '</div>' +
          '<div style="display:flex;gap:6px;flex-wrap:wrap;align-items:center;">' +
            '<span class="badge badge-P1">P1: ' + p1 + '</span>' +
            '<span class="badge badge-P2">P2: ' + p2 + '</span>' +
            bdiffBadge +
          '</div>' +
        '</div>' +
        '<div class="scene-body">' +
          '<div class="visual-pane">' +
            '<div class="view-tabs">' +
              '<div>' + modeButtons + '</div>' +
              (curUri ? '<button type="button" class="btn btn-sm" data-zoom-btn="' + idx + '">Zoom Fullscreen</button>' : '') +
            '</div>' +
            '<div class="stage-wrap">' + visualContent + '</div>' +
            bdiffNoteHtml +
          '</div>' +
          '<div class="findings-pane">' + findingsHtml + '</div>' +
        '</div>' +
        '</article>'
      );
    });

    if (parts.length === 0) {
      container.innerHTML = '<div class="empty-box">No scenes captured in this report.</div>';
    } else {
      container.innerHTML = parts.join("");
    }
    document.getElementById("visible-finding-count").textContent = "Showing " + totalMatchedFindings + " finding(s)";
    bindSceneEvents();
  }

  function bindSceneEvents() {
    var container = document.getElementById("scenes-container");
    container.querySelectorAll("[data-scene-mode]").forEach(function (btn) {
      btn.addEventListener("click", function () {
        var pair = btn.getAttribute("data-scene-mode").split(":");
        state.sceneViewMode[pair[0]] = pair[1];
        renderScenes();
      });
    });
    container.querySelectorAll("[data-finding-key]").forEach(function (el) {
      el.addEventListener("click", function (ev) {
        ev.stopPropagation();
        var key = el.getAttribute("data-finding-key");
        state.selectedFindingKey = (state.selectedFindingKey === key) ? null : key;
        renderScenes();
        if (state.selectedFindingKey) {
          var targetItem = container.querySelector('.finding-item[data-finding-key="' + state.selectedFindingKey + '"]');
          if (targetItem && targetItem.scrollIntoView) {
            targetItem.scrollIntoView({ behavior: "smooth", block: "nearest" });
          }
        }
      });
    });
    container.querySelectorAll("[data-zoom-scene], [data-zoom-btn]").forEach(function (el) {
      el.addEventListener("click", function () {
        var idxAttr = el.getAttribute("data-zoom-scene") || el.getAttribute("data-zoom-btn");
        var idx = parseInt(idxAttr, 10);
        var sc = SCENES[idx];
        var findings = ((sc && sc.audit && sc.audit.findings) || []).filter(findingMatches);
        openLightbox(idx, findings);
      });
    });
    container.querySelectorAll("[data-slider-input]").forEach(function (inp) {
      inp.addEventListener("input", function () {
        var key = inp.getAttribute("data-slider-input");
        var box = container.querySelector('[data-slider-box="' + key + '"] .slider-after-clip');
        if (box) box.style.width = inp.value + "%";
      });
    });
  }

  function renderSteps() {
    var wrap = document.getElementById("steps-container");
    if (!STEPS.length) {
      wrap.innerHTML = '<div class="empty-box">No steps recorded.</div>';
      return;
    }
    var rows = STEPS.map(function (st) {
      var note = st.error || st.warning || st.detail || (st.scene ? ("scene=" + st.scene) : "");
      var optTag = st.optional ? ' <span class="badge badge-new">optional</span>' : "";
      var fbTag = st.usedRelativeFallback ? ' <span class="badge badge-changed">relative-coord</span>' : "";
      var payloadObj = { request: st.request || null, response: st.response || null, auditSummary: st.auditSummary || null };
      return '<tr>' +
        '<td style="font-family:var(--mono);">' + esc(st.id) + '</td>' +
        '<td><code>' + esc(st.action) + '</code></td>' +
        '<td>' + esc(st.name) + optTag + fbTag +
          '<details style="margin-top:4px;"><summary style="cursor:pointer;color:var(--muted);font-size:11px;">Payload &amp; Response</summary>' +
          '<pre class="step-detail-pre">' + esc(JSON.stringify(payloadObj, null, 2)) + '</pre></details>' +
        '</td>' +
        '<td><span class="badge badge-' + esc(st.status) + '">' + esc(st.status) + '</span></td>' +
        '<td style="font-family:var(--mono);">' + esc(st.durationMs || 0) + 'ms</td>' +
        '<td style="font-size:12px;color:var(--muted);">' + esc(note) + '</td>' +
      '</tr>';
    }).join("");

    wrap.innerHTML = '<table class="steps-table"><thead><tr>' +
      '<th>ID</th><th>Action</th><th>Step</th><th>Status</th><th>Duration</th><th>Detail</th>' +
      '</tr></thead><tbody>' + rows + '</tbody></table>';
  }

  document.getElementById("filter-scene").addEventListener("change", function (e) { state.scene = e.target.value; renderScenes(); });
  document.getElementById("filter-severity").addEventListener("change", function (e) { state.severity = e.target.value; renderScenes(); });
  document.getElementById("filter-rule").addEventListener("change", function (e) { state.rule = e.target.value; renderScenes(); });
  document.getElementById("filter-search").addEventListener("input", function (e) { state.search = e.target.value.trim(); renderScenes(); });
  document.getElementById("toggle-p1").addEventListener("change", function (e) { state.showP1 = e.target.checked; renderScenes(); });
  document.getElementById("toggle-p2").addEventListener("change", function (e) { state.showP2 = e.target.checked; renderScenes(); });
  document.getElementById("toggle-labels").addEventListener("change", function (e) { state.showLabels = e.target.checked; renderScenes(); });

  document.getElementById("lightbox-close").addEventListener("click", function () {
    document.getElementById("lightbox").classList.remove("open");
  });
  document.getElementById("lightbox").addEventListener("click", function (e) {
    if (e.target.id === "lightbox") document.getElementById("lightbox").classList.remove("open");
  });
  document.addEventListener("keydown", function (e) {
    if (e.key === "Escape") document.getElementById("lightbox").classList.remove("open");
  });

  document.getElementById("btn-export-json").addEventListener("click", function () {
    var blob = new Blob([JSON.stringify(REPORT, null, 2)], { type: "application/json;charset=utf-8" });
    var url = URL.createObjectURL(blob);
    var a = document.createElement("a");
    a.href = url;
    a.download = (REPORT.runId || "picocu-qa-report") + ".json";
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    setTimeout(function () { URL.revokeObjectURL(url); }, 1000);
  });

  renderHeaderAndKpis();
  renderScenes();
  renderSteps();
})();
</script>
</body>
</html>
"""
