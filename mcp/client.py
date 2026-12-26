"""Zero-dependency HTTP & pluggable bridge client for PicoCU (/v1/*)."""

from __future__ import annotations

import base64
import hashlib
import http.client
import ipaddress
import json
import math
import os
import re
import shlex
import socket
import ssl
import subprocess
import time
import urllib.parse
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Dict, Iterable, List, Mapping, Optional, Sequence, Tuple

DEFAULT_PICOCU_URL = "http://127.0.0.1:18765"
DEFAULT_TIMEOUT_SEC = 15.0
DEFAULT_RETRIES = 2
DEFAULT_RETRY_BACKOFF_SEC = 0.25
DEFAULT_SCREENSHOT_MAX_WIDTH = 1280
DEFAULT_MAX_SCREENSHOT_BYTES = 10 * 1024 * 1024  # 10 MiB
DEFAULT_MAX_RESPONSE_BYTES = 16 * 1024 * 1024  # 16 MiB
INTERNAL_RESOLVE_MAX_NODES = 1200
DEFAULT_SWIPE_BOUNDS: Dict[str, int] = {"left": 0, "top": 0, "right": 1280, "bottom": 720}
UPLOAD_CHUNK_SIZE = 64 * 1024
APK_ZIP_MAGIC = b"PK\x03\x04"

_COMPACT_SNAPSHOT_RE = re.compile(r"^#\s*Snapshot\s+(\d+)\b", re.MULTILINE)
_PKG_NAME_RE = re.compile(r"^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$")
_BEARER_RE = re.compile(r"(?i)(Bearer\s+)(?!\[REDACTED\])([^\s\"',;\]}]+)")
_PROTECTED_PKG_PREFIXES = (
    "android",
    "com.android.",
    "com.google.android.",
    "com.picoxr.",
    "com.pico.",
    "com.bytedance.pico.",
    "com.qualcomm.",
)


def redact_secrets(text: str, secrets: Iterable[Optional[str]] = ()) -> str:
    """Scrub configured tokens and Bearer credentials from error/log text."""
    if not text:
        return text
    out = _BEARER_RE.sub(r"\1[REDACTED]", text)
    for secret in secrets:
        if secret and len(secret) >= 4:
            out = out.replace(secret, "[REDACTED]")
    return out


def validate_token_value(token: str) -> str:
    """Validate Bearer token value and reject whitespace or control characters."""
    if not isinstance(token, str):
        raise PicoCuValidationError("Bearer token must be a string", code="INVALID_TOKEN")
    stripped = token.strip()
    if not stripped:
        raise PicoCuValidationError("Bearer token must not be empty", code="INVALID_TOKEN")
    for ch in stripped:
        code = ord(ch)
        if code < 0x20 or code == 0x7F or ch.isspace():
            raise PicoCuValidationError(
                "Bearer token contains forbidden whitespace or control characters",
                code="INVALID_TOKEN",
            )
    return stripped


def is_private_or_loopback_host(host: Optional[str]) -> bool:
    """Return True only for localhost, loopback, RFC1918 LAN, or IPv6 ULA/link-local literals."""
    if not host:
        return False
    h = host.strip().lower()
    if h.startswith("[") and h.endswith("]"):
        h = h[1:-1]
    if h == "localhost":
        return True
    try:
        ip = ipaddress.ip_address(h)
    except ValueError:
        return False
    if ip.is_loopback or ip.is_link_local:
        return True
    if isinstance(ip, ipaddress.IPv4Address):
        b0, b1, _, _ = ip.packed
        return (
            b0 == 127
            or b0 == 10
            or (b0 == 172 and 16 <= b1 <= 31)
            or (b0 == 192 and b1 == 168)
        )
    return (ip.packed[0] & 0xFE) == 0xFC


def _read_token_from_file(file_path: str) -> str:
    p = Path(file_path.strip()).expanduser()
    if not p.is_file():
        raise PicoCuValidationError(
            f"Token file not found: {p}",
            code="TOKEN_FILE_NOT_FOUND",
        )
    try:
        content = p.read_text(encoding="utf-8")
    except OSError as exc:
        raise PicoCuValidationError(
            f"Unable to read token file '{p}': {exc.strerror or exc}",
            code="TOKEN_FILE_READ_ERROR",
        ) from None
    for line in content.splitlines():
        stripped = line.strip()
        if stripped and not stripped.startswith("#"):
            return validate_token_value(stripped)
    raise PicoCuValidationError(
        f"Token file is empty: {p}",
        code="TOKEN_FILE_EMPTY",
    )


def resolve_token(
    token: Optional[str] = None,
    token_file: Optional[str] = None,
    env: Optional[Mapping[str, str]] = None,
) -> Optional[str]:
    """Resolve Bearer token with unified precedence:
    1. Explicit ``token`` argument
    2. Explicit ``token_file`` argument (e.g. CLI ``--token-file``)
    3. ``PICOCU_TOKEN`` environment variable
    4. ``PICOCU_TOKEN_FILE`` environment variable
    """
    environ = env if env is not None else os.environ

    if token is not None and token.strip():
        return validate_token_value(token)

    if token_file is not None and token_file.strip():
        return _read_token_from_file(token_file)

    env_token = environ.get("PICOCU_TOKEN")
    if env_token and env_token.strip():
        return validate_token_value(env_token)

    env_file = environ.get("PICOCU_TOKEN_FILE")
    if env_file and env_file.strip():
        return _read_token_from_file(env_file)

    return None


class PicoCuError(RuntimeError):
    """Structured error raised by PicoCuClient."""

    def __init__(
        self,
        message: str,
        *,
        code: str = "PICOCU_ERROR",
        status_code: Optional[int] = None,
        detail: Optional[str] = None,
        retryable: bool = False,
        secrets: Iterable[Optional[str]] = (),
    ) -> None:
        clean_msg = redact_secrets(message, secrets)
        clean_detail = redact_secrets(detail, secrets) if detail else None
        super().__init__(clean_msg)
        self.code = code
        self.status_code = status_code
        self.detail = clean_detail
        self.retryable = retryable

    def to_dict(self) -> Dict[str, Any]:
        data: Dict[str, Any] = {
            "ok": False,
            "code": self.code,
            "error": str(self),
        }
        if self.status_code is not None:
            data["statusCode"] = self.status_code
        if self.detail:
            data["detail"] = self.detail
        return data


class PicoCuAuthError(PicoCuError):
    pass


class PicoCuNotFoundError(PicoCuError):
    pass


class PicoCuTimeoutError(PicoCuError):
    pass


class PicoCuConnectionError(PicoCuError):
    pass


class PicoCuServerError(PicoCuError):
    pass


class PicoCuValidationError(PicoCuError):
    pass


class PicoCuBridgeError(PicoCuError):
    pass


@dataclass
class HttpResult:
    status: int
    headers: Dict[str, str]
    body: bytes


@dataclass
class ScreenshotResult:
    data: bytes
    mime_type: str
    headers: Dict[str, str] = field(default_factory=dict)
    width: Optional[int] = None
    height: Optional[int] = None
    mode_used: Optional[str] = None
    window_id: Optional[int] = None
    display_id: Optional[int] = None
    duration_ms: Optional[int] = None
    fallback: Optional[str] = None
    unchanged: bool = False
    diff_changed: Optional[bool] = None
    diff_mode: Optional[str] = None
    dirty_bounds: Optional[str] = None
    zoom_bounds: Optional[str] = None
    full_size: Optional[str] = None
    session: Optional[str] = None
    zoom: Optional[str] = None

    def summary_dict(self) -> Dict[str, Any]:
        meta: Dict[str, Any] = {
            "ok": True,
            "mimeType": self.mime_type,
            "bytes": len(self.data),
        }
        if self.mode_used is not None:
            meta["mode"] = self.mode_used
        if self.width is not None:
            meta["width"] = self.width
        if self.height is not None:
            meta["height"] = self.height
        if self.window_id is not None:
            meta["windowId"] = self.window_id
        if self.display_id is not None:
            meta["displayId"] = self.display_id
        if self.duration_ms is not None:
            meta["durationMs"] = self.duration_ms
        if self.fallback is not None:
            meta["fallback"] = self.fallback
        if self.unchanged:
            meta["unchanged"] = True
        if self.diff_changed is not None:
            meta["diffChanged"] = self.diff_changed
        if self.diff_mode is not None:
            meta["diffMode"] = self.diff_mode
        if self.dirty_bounds is not None:
            meta["dirtyBounds"] = self.dirty_bounds
        if self.zoom_bounds is not None:
            meta["zoomBounds"] = self.zoom_bounds
        if self.full_size is not None:
            meta["fullSize"] = self.full_size
        if self.session is not None:
            meta["session"] = self.session
        if self.zoom is not None:
            meta["zoom"] = self.zoom
        return meta


ZOOM_MIN_SIDE = 16
ZOOM_MAX_SIDE = 4096
DEFAULT_RUN_STEPS_MIN_TIMEOUT_SEC = 90.0


def parse_zoom_region(raw: str) -> str:
    """Validate and normalize a Skydive zoom region string 'x,y,w,h' (4 integers, x/y >= 0, 16 <= w,h <= 4096)."""
    if not isinstance(raw, str) or not raw.strip():
        raise PicoCuValidationError("zoom must be a non-empty 'x,y,w,h' integer string", code="INVALID_ARGUMENT")
    parts = [p.strip() for p in raw.split(",")]
    if len(parts) != 4:
        raise PicoCuValidationError("zoom must contain 4 comma-separated integers: x,y,w,h", code="INVALID_ARGUMENT")
    vals: List[int] = []
    for p in parts:
        if not re.fullmatch(r"[+-]?\d+", p):
            raise PicoCuValidationError(f"Invalid integer in zoom (must be integer pixels): {p!r}", code="INVALID_ARGUMENT")
        vals.append(int(p))
    x, y, w, h = vals
    if x < 0 or y < 0:
        raise PicoCuValidationError("zoom requires x >= 0 and y >= 0", code="INVALID_ARGUMENT")
    if not (ZOOM_MIN_SIDE <= w <= ZOOM_MAX_SIDE) or not (ZOOM_MIN_SIDE <= h <= ZOOM_MAX_SIDE):
        raise PicoCuValidationError(
            f"zoom requires {ZOOM_MIN_SIDE} <= w,h <= {ZOOM_MAX_SIDE} (got w={w}, h={h})",
            code="INVALID_ARGUMENT",
        )
    return f"{x},{y},{w},{h}"


def _parse_bool_header(headers: Dict[str, str], name: str) -> Optional[bool]:
    val = headers.get(name.lower())
    if val is None:
        return None
    norm = val.strip().lower()
    if norm in ("1", "true", "yes"):
        return True
    if norm in ("0", "false", "no"):
        return False
    return None


def _parse_int_header(headers: Dict[str, str], name: str) -> Optional[int]:
    val = headers.get(name.lower())
    if val is None:
        return None
    try:
        return int(val.strip())
    except ValueError:
        return None


def _build_full_path(base_path: str, path: str, query: Optional[Dict[str, Any]]) -> str:
    clean_base = base_path.rstrip("/")
    clean_path = "/" + path.lstrip("/")
    full = clean_base + clean_path
    if query:
        items: List[Tuple[str, str]] = []
        for k, v in query.items():
            if v is None:
                continue
            if isinstance(v, bool):
                items.append((k, "true" if v else "false"))
            else:
                items.append((k, str(v)))
        if items:
            full += "?" + urllib.parse.urlencode(items)
    return full


def _read_bounded_response(resp: http.client.HTTPResponse, max_bytes: int, secrets: Iterable[Optional[str]]) -> bytes:
    """Read HTTP response body up to ``max_bytes`` to prevent unbounded memory consumption."""
    cl_raw = resp.getheader("Content-Length")
    if cl_raw is not None:
        try:
            if int(cl_raw.strip()) > max_bytes:
                raise PicoCuError(
                    f"Response body ({cl_raw.strip()} bytes) exceeds maximum allowed {max_bytes} bytes",
                    code="RESPONSE_TOO_LARGE",
                    secrets=secrets,
                )
        except ValueError:
            pass
    chunks: List[bytes] = []
    total = 0
    while True:
        chunk = resp.read(UPLOAD_CHUNK_SIZE)
        if not chunk:
            break
        total += len(chunk)
        if total > max_bytes:
            raise PicoCuError(
                f"Response body exceeds maximum allowed {max_bytes} bytes",
                code="RESPONSE_TOO_LARGE",
                secrets=secrets,
            )
        chunks.append(chunk)
    return b"".join(chunks)


class DirectHttpTransport:
    """Pure stdlib HTTP/HTTPS transport supporting streaming file uploads."""

    def __init__(self, base_url: str, *, insecure_tls: bool = False) -> None:
        try:
            parsed = urllib.parse.urlparse(base_url.strip())
            port = parsed.port
        except ValueError as exc:
            raise PicoCuValidationError(
                f"Invalid PICOCU_URL: {exc}",
                code="INVALID_URL",
            ) from None
        if parsed.scheme not in ("http", "https") or not parsed.hostname:
            raise PicoCuValidationError(
                f"Invalid PICOCU_URL (must be http:// or https://): {base_url}",
                code="INVALID_URL",
            )
        self.scheme = parsed.scheme
        self.host = parsed.hostname
        self.port = port or (443 if self.scheme == "https" else 80)
        self.base_path = parsed.path.rstrip("/")
        host_fmt = f"[{self.host}]" if ":" in self.host else self.host
        self.base_url = f"{self.scheme}://{host_fmt}:{self.port}{self.base_path}"
        self.insecure_tls = insecure_tls

    def _open_connection(self, timeout: float) -> http.client.HTTPConnection:
        if self.scheme == "https":
            ctx = ssl._create_unverified_context() if self.insecure_tls else ssl.create_default_context()
            return http.client.HTTPSConnection(self.host, self.port, timeout=timeout, context=ctx)
        return http.client.HTTPConnection(self.host, self.port, timeout=timeout)

    def request(
        self,
        method: str,
        path: str,
        *,
        query: Optional[Dict[str, Any]] = None,
        headers: Optional[Dict[str, str]] = None,
        body: Optional[bytes] = None,
        body_file: Optional[Path] = None,
        timeout: float = DEFAULT_TIMEOUT_SEC,
        max_response_bytes: int = DEFAULT_MAX_RESPONSE_BYTES,
        secrets: Iterable[Optional[str]] = (),
    ) -> HttpResult:
        full_path = _build_full_path(self.base_path, path, query)
        req_headers = dict(headers or {})
        conn = self._open_connection(timeout)
        try:
            if body_file is not None:
                file_size = body_file.stat().st_size
                req_headers["Content-Length"] = str(file_size)
                conn.putrequest(method, full_path)
                for k, v in req_headers.items():
                    conn.putheader(k, v)
                conn.endheaders()
                send_error: Optional[BaseException] = None
                try:
                    with body_file.open("rb") as fh:
                        while True:
                            chunk = fh.read(UPLOAD_CHUNK_SIZE)
                            if not chunk:
                                break
                            conn.send(chunk)
                except (BrokenPipeError, ConnectionResetError, OSError) as exc:
                    # Server may have rejected early with 401/413 and closed the socket;
                    # attempt to read the HTTP status/body before raising connection error.
                    send_error = exc

                try:
                    resp = conn.getresponse()
                    resp_body = _read_bounded_response(resp, max_response_bytes, secrets)
                    resp_headers = {k.lower(): v for k, v in resp.getheaders()}
                    return HttpResult(status=resp.status, headers=resp_headers, body=resp_body)
                except PicoCuError:
                    raise
                except Exception:
                    if send_error is not None:
                        raise send_error
                    raise
            else:
                if body is not None:
                    req_headers.setdefault("Content-Length", str(len(body)))
                conn.request(method, full_path, body=body, headers=req_headers)

            resp = conn.getresponse()
            resp_body = _read_bounded_response(resp, max_response_bytes, secrets)
            resp_headers = {k.lower(): v for k, v in resp.getheaders()}
            return HttpResult(status=resp.status, headers=resp_headers, body=resp_body)
        except PicoCuError:
            raise
        except socket.timeout as exc:
            raise PicoCuTimeoutError(
                f"Request timed out after {timeout:.1f}s: {method} {path}",
                code="TIMEOUT",
                detail=str(exc),
                retryable=True,
                secrets=secrets,
            ) from None
        except (OSError, http.client.HTTPException) as exc:
            raise PicoCuConnectionError(
                f"Failed to connect to PicoCU at {self.base_url} ({method} {path}): {exc}",
                code="CONNECTION_ERROR",
                detail=str(exc),
                retryable=True,
                secrets=secrets,
            ) from None
        finally:
            try:
                conn.close()
            except Exception:
                pass


class SubprocessBridgeTransport:
    """Pluggable transport invoking an external bridge command via JSON stdin/stdout.

    Protocol:
      stdin JSON:  {"method", "path", "query", "headers", "bodyBase64", "bodyFile", "timeout"}
      stdout JSON: {"status": int, "headers": {...}, "bodyBase64": "..."} (or "body": str|dict)
    """

    def __init__(self, bridge_cmd: str) -> None:
        try:
            argv = shlex.split(bridge_cmd.strip())
        except ValueError as exc:
            raise PicoCuValidationError(
                f"Invalid PICOCU_BRIDGE_CMD syntax: {exc}",
                code="INVALID_BRIDGE_CMD",
            ) from None
        if not argv:
            raise PicoCuValidationError("PICOCU_BRIDGE_CMD must not be empty", code="INVALID_BRIDGE_CMD")
        self.argv = argv

    def request(
        self,
        method: str,
        path: str,
        *,
        query: Optional[Dict[str, Any]] = None,
        headers: Optional[Dict[str, str]] = None,
        body: Optional[bytes] = None,
        body_file: Optional[Path] = None,
        timeout: float = DEFAULT_TIMEOUT_SEC,
        max_response_bytes: int = DEFAULT_MAX_RESPONSE_BYTES,
        secrets: Iterable[Optional[str]] = (),
    ) -> HttpResult:
        envelope: Dict[str, Any] = {
            "method": method,
            "path": path,
            "query": {k: v for k, v in (query or {}).items() if v is not None},
            "headers": dict(headers or {}),
            "bodyBase64": base64.b64encode(body).decode("ascii") if body is not None else None,
            "bodyFile": str(body_file.resolve()) if body_file is not None else None,
            "timeout": timeout,
        }
        payload = json.dumps(envelope, ensure_ascii=False).encode("utf-8")
        try:
            proc = subprocess.run(
                self.argv,
                input=payload,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                timeout=max(5.0, timeout + 5.0),
                check=False,
            )
        except subprocess.TimeoutExpired:
            # Never echo raw subprocess argv (could contain sensitive paths/flags)
            raise PicoCuTimeoutError(
                f"Bridge command timed out after {timeout:.1f}s: {method} {path}",
                code="BRIDGE_TIMEOUT",
                retryable=True,
                secrets=secrets,
            ) from None
        except OSError as exc:
            raise PicoCuBridgeError(
                f"Failed to start bridge command ({Path(self.argv[0]).name}): {exc.strerror or type(exc).__name__}",
                code="BRIDGE_EXEC_ERROR",
                retryable=False,
                secrets=secrets,
            ) from None

        stdout_text = (proc.stdout or b"").decode("utf-8", errors="replace").strip()
        stderr_text = (proc.stderr or b"").decode("utf-8", errors="replace").strip()
        if proc.returncode != 0:
            raise PicoCuBridgeError(
                f"Bridge command exited with code {proc.returncode}: {stderr_text or stdout_text}",
                code="BRIDGE_ERROR",
                detail=stderr_text or stdout_text,
                retryable=False,
                secrets=secrets,
            )

        try:
            resp_obj = json.loads(stdout_text)
        except Exception as exc:
            raise PicoCuBridgeError(
                f"Bridge command returned invalid JSON: {exc}",
                code="BRIDGE_INVALID_RESPONSE",
                detail=stdout_text[:300],
                retryable=False,
                secrets=secrets,
            ) from None

        if not isinstance(resp_obj, dict) or "status" not in resp_obj:
            raise PicoCuBridgeError(
                "Bridge response must be a JSON object containing 'status'",
                code="BRIDGE_INVALID_RESPONSE",
                secrets=secrets,
            )

        status = int(resp_obj["status"])
        raw_headers = resp_obj.get("headers") or {}
        resp_headers = {str(k).lower(): str(v) for k, v in raw_headers.items()}
        if resp_obj.get("bodyBase64") is not None:
            resp_body = base64.b64decode(resp_obj["bodyBase64"])
        elif resp_obj.get("body") is not None:
            body_val = resp_obj["body"]
            if isinstance(body_val, (dict, list)):
                resp_body = json.dumps(body_val, ensure_ascii=False).encode("utf-8")
            else:
                resp_body = str(body_val).encode("utf-8")
        else:
            resp_body = b""

        if len(resp_body) > max_response_bytes:
            raise PicoCuError(
                f"Bridge response body ({len(resp_body)} bytes) exceeds maximum allowed {max_response_bytes} bytes",
                code="RESPONSE_TOO_LARGE",
                secrets=secrets,
            )
        return HttpResult(status=status, headers=resp_headers, body=resp_body)


def compute_sha256_file(path: Path) -> Tuple[str, int]:
    """Stream-hash a local file with SHA-256 and return (hex_digest, byte_size)."""
    hasher = hashlib.sha256()
    total = 0
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(UPLOAD_CHUNK_SIZE)
            if not chunk:
                break
            hasher.update(chunk)
            total += len(chunk)
    return hasher.hexdigest(), total


def _matches_allowlist(pkg: str, patterns: Sequence[str]) -> bool:
    for pat in patterns:
        p = pat.strip()
        if not p:
            continue
        if p.endswith("*"):
            if pkg.startswith(p[:-1]):
                return True
        elif pkg == p:
            return True
    return False


def validate_install_policy(
    expected_pkg: Optional[str],
    auto_confirm: bool,
    *,
    allowed_pkgs_env: Optional[str] = None,
) -> None:
    """Guard against unauthorized autoConfirm APK installations."""
    if expected_pkg is not None:
        if not _PKG_NAME_RE.match(expected_pkg):
            raise PicoCuValidationError(
                f"Invalid Android package name for expectedPkg: {expected_pkg!r}",
                code="INVALID_PACKAGE_NAME",
            )

    if not auto_confirm:
        return

    if not expected_pkg:
        raise PicoCuValidationError(
            "autoConfirm=true requires an explicit expectedPkg to prevent unauthorized package installation",
            code="AUTO_CONFIRM_REQUIRES_EXPECTED_PKG",
        )

    raw_allow = allowed_pkgs_env if allowed_pkgs_env is not None else os.environ.get("PICOCU_INSTALL_ALLOWED_PKGS", "")
    allowlist = [p.strip() for p in raw_allow.split(",") if p.strip()]

    if allowlist:
        if not _matches_allowlist(expected_pkg, allowlist):
            raise PicoCuValidationError(
                f"autoConfirm=true denied: package {expected_pkg!r} is not in PICOCU_INSTALL_ALLOWED_PKGS",
                code="AUTO_CONFIRM_DENIED",
            )
        return

    for prefix in _PROTECTED_PKG_PREFIXES:
        if expected_pkg == prefix or expected_pkg.startswith(prefix):
            raise PicoCuValidationError(
                f"autoConfirm=true denied for protected system package {expected_pkg!r}; "
                "set PICOCU_INSTALL_ALLOWED_PKGS explicitly to override",
                code="AUTO_CONFIRM_PROTECTED_PACKAGE",
            )


def _normalize_ref(ref: str) -> str:
    s = str(ref).strip()
    return s if s.startswith("@") else f"@{s}"


def _build_selector_query(
    *,
    ref: Optional[str] = None,
    snapshot_id: Optional[int] = None,
    window_id: Optional[int] = None,
    pkg: Optional[str] = None,
    text: Optional[str] = None,
    text_contains: Optional[str] = None,
    desc: Optional[str] = None,
    desc_contains: Optional[str] = None,
    view_id: Optional[str] = None,
    class_name: Optional[str] = None,
    index: Optional[int] = None,
) -> Optional[Dict[str, Any]]:
    q: Dict[str, Any] = {}
    if ref is not None:
        q["ref"] = _normalize_ref(ref)
    if snapshot_id is not None:
        q["snapshotId"] = int(snapshot_id)
    if window_id is not None:
        q["windowId"] = window_id
    if pkg is not None:
        q["pkg"] = pkg
    if text is not None:
        q["text"] = text
    if text_contains is not None:
        q["textContains"] = text_contains
    if desc is not None:
        q["desc"] = desc
    if desc_contains is not None:
        q["descContains"] = desc_contains
    if view_id is not None:
        q["viewId"] = view_id
    if class_name is not None:
        q["className"] = class_name
    if index is not None:
        q["index"] = index
    return q or None


def _node_matches_query(node: Dict[str, Any], win: Dict[str, Any], query: Dict[str, Any]) -> bool:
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


def _parse_positive_float(raw: Any, name: str) -> float:
    if isinstance(raw, bool):
        raise PicoCuValidationError(f"Invalid {name}: boolean is not allowed", code="INVALID_CONFIG")
    try:
        val = float(raw)
    except (TypeError, ValueError):
        raise PicoCuValidationError(f"Invalid {name}: expected a positive number", code="INVALID_CONFIG") from None
    if not math.isfinite(val) or val <= 0:
        raise PicoCuValidationError(f"Invalid {name}: must be a finite number > 0", code="INVALID_CONFIG")
    return val


def _parse_non_negative_float(raw: Any, name: str) -> float:
    if isinstance(raw, bool):
        raise PicoCuValidationError(f"Invalid {name}: boolean is not allowed", code="INVALID_CONFIG")
    try:
        val = float(raw)
    except (TypeError, ValueError):
        raise PicoCuValidationError(f"Invalid {name}: expected a non-negative number", code="INVALID_CONFIG") from None
    if not math.isfinite(val) or val < 0:
        raise PicoCuValidationError(f"Invalid {name}: must be a finite number >= 0", code="INVALID_CONFIG")
    return val


def _parse_non_negative_int(raw: Any, name: str) -> int:
    if isinstance(raw, bool):
        raise PicoCuValidationError(f"Invalid {name}: boolean is not allowed", code="INVALID_CONFIG")
    try:
        val = int(raw)
    except (TypeError, ValueError):
        raise PicoCuValidationError(f"Invalid {name}: expected a non-negative integer", code="INVALID_CONFIG") from None
    if val < 0:
        raise PicoCuValidationError(f"Invalid {name}: must be >= 0", code="INVALID_CONFIG")
    return val


def _parse_bool_env(raw: Optional[str]) -> bool:
    return (raw or "").strip().lower() in ("1", "true", "yes")


class PicoCuClient:
    """High-level client for PicoCU HTTP API (/v1/*) with auth, retry, and redaction."""

    def __init__(
        self,
        base_url: Optional[str] = None,
        *,
        token: Optional[str] = None,
        token_file: Optional[str] = None,
        bridge_cmd: Optional[str] = None,
        timeout: Optional[float] = None,
        max_retries: Optional[int] = None,
        retry_backoff: float = DEFAULT_RETRY_BACKOFF_SEC,
        insecure_tls: bool = False,
        allow_install: Optional[bool] = None,
        apk_dir: Optional[str] = None,
        max_screenshot_bytes: Optional[int] = None,
        env: Optional[Mapping[str, str]] = None,
    ) -> None:
        environ = env if env is not None else os.environ
        self._token = resolve_token(token=token, token_file=token_file, env=environ)
        resolved_bridge = bridge_cmd if bridge_cmd is not None else environ.get("PICOCU_BRIDGE_CMD")
        self._bridge_cmd = resolved_bridge.strip() if resolved_bridge and resolved_bridge.strip() else None
        self.base_url = (base_url or environ.get("PICOCU_URL") or DEFAULT_PICOCU_URL).strip()
        self._last_snapshot_id: Optional[int] = None
        self._default_diff_session: str = f"picocu-mcp-{uuid.uuid4().hex[:12]}"

        if timeout is not None:
            self.timeout = _parse_positive_float(timeout, "timeout")
        else:
            env_to = environ.get("PICOCU_TIMEOUT")
            self.timeout = _parse_positive_float(env_to, "PICOCU_TIMEOUT") if (env_to is not None and env_to.strip()) else DEFAULT_TIMEOUT_SEC

        if max_retries is not None:
            self.max_retries = _parse_non_negative_int(max_retries, "max_retries")
        else:
            env_ret = environ.get("PICOCU_RETRIES")
            self.max_retries = _parse_non_negative_int(env_ret, "PICOCU_RETRIES") if (env_ret is not None and env_ret.strip()) else DEFAULT_RETRIES

        self.retry_backoff = _parse_non_negative_float(retry_backoff, "retry_backoff")

        if allow_install is not None:
            self.allow_install = bool(allow_install)
        else:
            self.allow_install = _parse_bool_env(environ.get("PICOCU_MCP_ALLOW_INSTALL"))

        raw_apk_dir = apk_dir if apk_dir is not None else environ.get("PICOCU_MCP_APK_DIR")
        self.apk_dir = raw_apk_dir.strip() if raw_apk_dir and raw_apk_dir.strip() else None

        if max_screenshot_bytes is not None:
            self.max_screenshot_bytes = max(1024, _parse_non_negative_int(max_screenshot_bytes, "max_screenshot_bytes"))
        else:
            env_cap = environ.get("PICOCU_MAX_SCREENSHOT_BYTES")
            self.max_screenshot_bytes = (
                max(1024, _parse_non_negative_int(env_cap, "PICOCU_MAX_SCREENSHOT_BYTES"))
                if (env_cap is not None and env_cap.strip())
                else DEFAULT_MAX_SCREENSHOT_BYTES
            )

        if self._bridge_cmd:
            self._transport: Any = SubprocessBridgeTransport(self._bridge_cmd)
        else:
            transport = DirectHttpTransport(self.base_url, insecure_tls=insecure_tls)
            if self._token and transport.scheme == "http" and not is_private_or_loopback_host(transport.host):
                raise PicoCuValidationError(
                    "Refusing to send Bearer token over plaintext HTTP to non-private/public host; use HTTPS instead",
                    code="INSECURE_TOKEN_TRANSPORT",
                )
            self._transport = transport

    def __repr__(self) -> str:
        mode = "bridge" if self._bridge_cmd else "http"
        return f"PicoCuClient(mode={mode!r}, base_url={self.base_url!r}, auth_configured={bool(self._token)})"

    @property
    def auth_configured(self) -> bool:
        return bool(self._token)

    @property
    def last_snapshot_id(self) -> Optional[int]:
        return self._last_snapshot_id

    def _secrets(self) -> Tuple[Optional[str], ...]:
        return (self._token,) if self._token else ()

    def _build_headers(self, extra: Optional[Dict[str, str]] = None) -> Dict[str, str]:
        headers: Dict[str, str] = {"User-Agent": "PicoCU-MCP/0.4.0"}
        if self._token:
            headers["Authorization"] = f"Bearer {self._token}"
        if extra:
            headers.update(extra)
        return headers

    def _request_raw(
        self,
        method: str,
        path: str,
        *,
        query: Optional[Dict[str, Any]] = None,
        json_body: Optional[Dict[str, Any]] = None,
        body_file: Optional[Path] = None,
        extra_headers: Optional[Dict[str, str]] = None,
        timeout: Optional[float] = None,
        idempotent: Optional[bool] = None,
        max_response_bytes: int = DEFAULT_MAX_RESPONSE_BYTES,
    ) -> HttpResult:
        req_timeout = self.timeout if timeout is None else _parse_positive_float(timeout, "timeout")
        headers = self._build_headers(extra_headers)
        body_bytes: Optional[bytes] = None
        if json_body is not None:
            body_bytes = json.dumps(json_body, ensure_ascii=False).encode("utf-8")
            headers.setdefault("Content-Type", "application/json; charset=utf-8")

        can_retry = (method.upper() == "GET") if idempotent is None else bool(idempotent)
        attempts = (self.max_retries + 1) if can_retry else 1
        last_exc: Optional[Exception] = None

        for attempt in range(attempts):
            try:
                res = self._transport.request(
                    method.upper(),
                    path,
                    query=query,
                    headers=headers,
                    body=body_bytes,
                    body_file=body_file,
                    timeout=req_timeout,
                    max_response_bytes=max_response_bytes,
                    secrets=self._secrets(),
                )
                if can_retry and res.status in (502, 503, 504) and attempt + 1 < attempts:
                    time.sleep(self.retry_backoff * (attempt + 1))
                    continue
                return res
            except PicoCuError as exc:
                last_exc = exc
                if can_retry and exc.retryable and attempt + 1 < attempts:
                    time.sleep(self.retry_backoff * (attempt + 1))
                    continue
                raise

        assert last_exc is not None
        raise last_exc

    def _decode_json_body(self, body: bytes) -> Optional[Dict[str, Any]]:
        if not body:
            return None
        try:
            obj = json.loads(body.decode("utf-8"))
            if isinstance(obj, dict):
                return obj
            return {"data": obj}
        except Exception:
            return None

    def _raise_for_status(self, res: HttpResult, method: str, path: str) -> None:
        if 200 <= res.status < 300:
            return

        secrets = self._secrets()
        parsed = self._decode_json_body(res.body)
        raw_err = ""
        server_error_code: Optional[str] = None
        if parsed:
            raw_err = str(parsed.get("error") or parsed.get("detail") or parsed.get("message") or "")
            if parsed.get("errorCode"):
                server_error_code = str(parsed["errorCode"])
            if parsed.get("ruleId") and str(parsed["ruleId"]) not in raw_err:
                raw_err = f"{raw_err} (ruleId={parsed['ruleId']})".strip()
            if parsed.get("failedStep") is not None and "failedStep=" not in raw_err:
                raw_err = f"{raw_err} (failedStep={parsed['failedStep']}, completedSteps={parsed.get('completedSteps')})".strip()
        if not raw_err and res.body:
            raw_err = res.body.decode("utf-8", errors="replace").strip()[:400]
        raw_err = redact_secrets(raw_err, secrets)

        if res.status == 401:
            raise PicoCuAuthError(
                raw_err or f"Unauthorized ({method} {path}): check PICOCU_TOKEN / PICOCU_TOKEN_FILE",
                code=server_error_code or "UNAUTHORIZED",
                status_code=401,
                detail=raw_err,
                secrets=secrets,
            )
        if res.status == 403:
            raise PicoCuAuthError(
                raw_err or f"Forbidden ({method} {path})",
                code=server_error_code or "FORBIDDEN",
                status_code=403,
                detail=raw_err,
                secrets=secrets,
            )
        if res.status == 404:
            raise PicoCuNotFoundError(
                raw_err or f"Endpoint not found: {method} {path}",
                code=server_error_code or "NOT_FOUND",
                status_code=404,
                detail=raw_err,
                secrets=secrets,
            )
        if res.status == 408:
            raise PicoCuTimeoutError(
                raw_err or f"Operation timed out: {method} {path}",
                code=server_error_code or "TIMEOUT",
                status_code=408,
                detail=raw_err,
                secrets=secrets,
            )
        if res.status == 413:
            raise PicoCuValidationError(
                raw_err or f"Payload too large ({method} {path})",
                code=server_error_code or "PAYLOAD_TOO_LARGE",
                status_code=413,
                detail=raw_err,
                secrets=secrets,
            )
        if res.status == 400:
            raise PicoCuValidationError(
                raw_err or f"Bad request ({method} {path})",
                code=server_error_code or "BAD_REQUEST",
                status_code=400,
                detail=raw_err,
                secrets=secrets,
            )
        if res.status >= 500:
            raise PicoCuServerError(
                raw_err or f"PicoCU server error HTTP {res.status} ({method} {path})",
                code=server_error_code or "SERVER_ERROR",
                status_code=res.status,
                detail=raw_err,
                retryable=res.status in (502, 503, 504),
                secrets=secrets,
            )
        raise PicoCuError(
            raw_err or f"Unexpected HTTP {res.status} ({method} {path})",
            code=server_error_code or f"HTTP_{res.status}",
            status_code=res.status,
            detail=raw_err,
            secrets=secrets,
        )

    def _request_json(
        self,
        method: str,
        path: str,
        *,
        query: Optional[Dict[str, Any]] = None,
        json_body: Optional[Dict[str, Any]] = None,
        body_file: Optional[Path] = None,
        extra_headers: Optional[Dict[str, str]] = None,
        timeout: Optional[float] = None,
        idempotent: Optional[bool] = None,
        allow_statuses: Tuple[int, ...] = (),
    ) -> Dict[str, Any]:
        res = self._request_raw(
            method,
            path,
            query=query,
            json_body=json_body,
            body_file=body_file,
            extra_headers=extra_headers,
            timeout=timeout,
            idempotent=idempotent,
        )
        if res.status not in allow_statuses:
            self._raise_for_status(res, method, path)
        parsed = self._decode_json_body(res.body)
        if parsed is not None:
            return parsed
        text = redact_secrets(res.body.decode("utf-8", errors="replace"), self._secrets())
        return {"ok": 200 <= res.status < 300, "text": text, "statusCode": res.status}

    def _post_action(
        self,
        payload: Dict[str, Any],
        *,
        timeout: Optional[float] = None,
    ) -> Dict[str, Any]:
        """Directly dispatch ``POST /v1/action`` (aligned with PicoCU device API)."""
        return self._request_json(
            "POST",
            "/v1/action",
            json_body=payload,
            timeout=timeout,
            idempotent=False,
        )

    # --- Perception & Health endpoints ---

    def ping(self) -> Dict[str, Any]:
        res = self._request_raw("GET", "/v1/ping")
        if res.status == 404:
            return self.health()
        self._raise_for_status(res, "GET", "/v1/ping")
        parsed = self._decode_json_body(res.body)
        if parsed is not None:
            return parsed
        return {"ok": True, "text": redact_secrets(res.body.decode("utf-8", errors="replace"), self._secrets())}

    def health(self) -> Dict[str, Any]:
        return self._request_json("GET", "/v1/health")

    def windows(self) -> Dict[str, Any]:
        return self._request_json("GET", "/v1/windows")

    def events(self, *, since_ms: Optional[int] = None, limit: Optional[int] = None) -> Dict[str, Any]:
        return self._request_json(
            "GET",
            "/v1/events",
            query={"sinceMs": since_ms, "limit": limit},
        )

    def tree(
        self,
        *,
        window_id: Optional[int] = None,
        pkg: Optional[str] = None,
        interactive_only: bool = False,
        all_windows: bool = False,
        max_depth: Optional[int] = None,
        max_nodes: Optional[int] = None,
        visible_only: Optional[bool] = None,
        since_snapshot: Optional[int] = None,
        fmt: str = "compact",
        update_snapshot_cache: bool = True,
    ) -> Dict[str, Any]:
        query: Dict[str, Any] = {
            "windowId": window_id,
            "pkg": pkg,
            "maxDepth": max_depth,
            "maxNodes": max_nodes,
            "format": fmt,
        }
        if since_snapshot is not None:
            if isinstance(since_snapshot, bool) or not isinstance(since_snapshot, int) or since_snapshot < 1:
                raise PicoCuValidationError("sinceSnapshot must be a positive integer", code="INVALID_ARGUMENT")
            query["sinceSnapshot"] = since_snapshot
        if interactive_only:
            query["interactiveOnly"] = "true"
        if all_windows:
            query["all"] = "true"
        if visible_only is not None:
            query["visibleOnly"] = "true" if visible_only else "false"

        res = self._request_raw("GET", "/v1/tree", query=query)
        self._raise_for_status(res, "GET", "/v1/tree")
        ctype = res.headers.get("content-type", "")
        if "application/json" in ctype or fmt == "json":
            parsed = self._decode_json_body(res.body)
            if parsed is not None:
                sid = parsed.get("snapshotId")
                if update_snapshot_cache and isinstance(sid, int) and not isinstance(sid, bool) and sid > 0:
                    self._last_snapshot_id = sid
                return parsed
        text = res.body.decode("utf-8", errors="replace")
        parsed_sid: Optional[int] = None
        m = _COMPACT_SNAPSHOT_RE.search(text)
        if m:
            try:
                sid_val = int(m.group(1))
                if sid_val > 0:
                    parsed_sid = sid_val
                    if update_snapshot_cache:
                        self._last_snapshot_id = sid_val
            except ValueError:
                pass
        return {
            "ok": True,
            "format": fmt,
            "snapshotId": parsed_sid if parsed_sid is not None else self._last_snapshot_id,
            "tree": text,
        }

    def screenshot(
        self,
        *,
        mode: str = "auto",
        window_id: Optional[int] = None,
        pkg: Optional[str] = None,
        display_id: Optional[int] = None,
        fmt: str = "png",
        quality: Optional[int] = None,
        max_width: Optional[int] = DEFAULT_SCREENSHOT_MAX_WIDTH,
        diff: Optional[bool] = None,
        session: Optional[str] = None,
        zoom: Optional[str] = None,
        timeout: Optional[float] = None,
    ) -> ScreenshotResult:
        norm_zoom = parse_zoom_region(zoom) if zoom is not None else None
        effective_max_width: Optional[int]
        if max_width is None:
            effective_max_width = None if norm_zoom is not None else DEFAULT_SCREENSHOT_MAX_WIDTH
        elif int(max_width) <= 0:
            effective_max_width = None
        else:
            effective_max_width = int(max_width)

        effective_session = session.strip() if (session is not None and session.strip()) else None
        if diff is True and effective_session is None:
            # Device Skydive protocol requires session=<id> whenever diff=true (else HTTP 400 INVALID_DIFF_SESSION)
            effective_session = self._default_diff_session

        query: Dict[str, Any] = {
            "mode": mode,
            "windowId": window_id,
            "pkg": pkg,
            "displayId": display_id,
            "format": fmt,
            "quality": quality,
            "maxWidth": effective_max_width,
        }
        if diff is not None:
            query["diff"] = "true" if diff else "false"
        if effective_session is not None:
            query["session"] = effective_session
        if norm_zoom is not None:
            query["zoom"] = norm_zoom

        res = self._request_raw(
            "GET",
            "/v1/screenshot",
            query=query,
            timeout=timeout if timeout is not None else max(self.timeout, 30.0),
            max_response_bytes=self.max_screenshot_bytes,
        )
        if res.status == 304:
            zoom_bounds_hdr = res.headers.get("x-picocu-zoom-bounds") or res.headers.get("x-picocu-zoom") or norm_zoom
            return ScreenshotResult(
                data=b"",
                mime_type="image/jpeg" if fmt.lower() in ("jpg", "jpeg") else f"image/{fmt.lower()}",
                headers=res.headers,
                mode_used=res.headers.get("x-picocu-mode"),
                window_id=_parse_int_header(res.headers, "x-picocu-windowid"),
                display_id=_parse_int_header(res.headers, "x-picocu-displayid"),
                duration_ms=_parse_int_header(res.headers, "x-picocu-durationms"),
                unchanged=True,
                diff_changed=False,
                diff_mode="unchanged",
                zoom_bounds=zoom_bounds_hdr,
                full_size=res.headers.get("x-picocu-full-size"),
                session=res.headers.get("x-picocu-session") or effective_session,
                zoom=zoom_bounds_hdr,
            )

        self._raise_for_status(res, "GET", "/v1/screenshot")
        if len(res.body) > self.max_screenshot_bytes:
            raise PicoCuError(
                f"Screenshot size ({len(res.body)} bytes) exceeds limit ({self.max_screenshot_bytes} bytes)",
                code="RESPONSE_TOO_LARGE",
            )
        ctype = res.headers.get("content-type", "").split(";")[0].strip().lower()
        diff_mode_hdr = res.headers.get("x-picocu-diff-mode")
        zoom_bounds_hdr = res.headers.get("x-picocu-zoom-bounds") or res.headers.get("x-picocu-zoom") or norm_zoom
        dirty_bounds_hdr = res.headers.get("x-picocu-dirty-bounds")
        full_size_hdr = res.headers.get("x-picocu-full-size")

        # Handle v0.4.0 device HTTP 200 JSON unchanged response:
        # {"ok":true,"unchanged":true,"diffMode":"unchanged","width":W,"height":H,"format":"none"}
        if ctype == "application/json" or (diff_mode_hdr and diff_mode_hdr.strip().lower() == "unchanged"):
            parsed_json = self._decode_json_body(res.body)
            if parsed_json and (parsed_json.get("unchanged") is True or parsed_json.get("diffMode") == "unchanged"):
                w_val = parsed_json.get("width")
                h_val = parsed_json.get("height")
                return ScreenshotResult(
                    data=b"",
                    mime_type="application/json",
                    headers=res.headers,
                    width=int(w_val) if isinstance(w_val, int) and not isinstance(w_val, bool) else _parse_int_header(res.headers, "x-picocu-width"),
                    height=int(h_val) if isinstance(h_val, int) and not isinstance(h_val, bool) else _parse_int_header(res.headers, "x-picocu-height"),
                    mode_used=res.headers.get("x-picocu-mode"),
                    window_id=_parse_int_header(res.headers, "x-picocu-windowid"),
                    display_id=_parse_int_header(res.headers, "x-picocu-displayid"),
                    duration_ms=_parse_int_header(res.headers, "x-picocu-durationms"),
                    unchanged=True,
                    diff_changed=False,
                    diff_mode=str(parsed_json.get("diffMode") or "unchanged"),
                    zoom_bounds=zoom_bounds_hdr,
                    full_size=full_size_hdr,
                    session=res.headers.get("x-picocu-session") or effective_session,
                    zoom=zoom_bounds_hdr,
                )

        if not ctype or not ctype.startswith("image/"):
            ctype = "image/jpeg" if fmt.lower() in ("jpg", "jpeg") else f"image/{fmt.lower()}"
        unchanged_hdr = _parse_bool_header(res.headers, "x-picocu-unchanged")
        norm_diff_mode = diff_mode_hdr.strip().lower() if diff_mode_hdr else None
        if norm_diff_mode == "unchanged":
            diff_changed_val: Optional[bool] = False
        elif norm_diff_mode in ("full", "roi"):
            diff_changed_val = True
        else:
            diff_changed_val = _parse_bool_header(res.headers, "x-picocu-diff-changed")
        return ScreenshotResult(
            data=res.body,
            mime_type=ctype,
            headers=res.headers,
            width=_parse_int_header(res.headers, "x-picocu-width"),
            height=_parse_int_header(res.headers, "x-picocu-height"),
            mode_used=res.headers.get("x-picocu-mode"),
            window_id=_parse_int_header(res.headers, "x-picocu-windowid"),
            display_id=_parse_int_header(res.headers, "x-picocu-displayid"),
            duration_ms=_parse_int_header(res.headers, "x-picocu-durationms"),
            fallback=res.headers.get("x-picocu-fallback"),
            unchanged=bool(unchanged_hdr) or norm_diff_mode == "unchanged",
            diff_changed=diff_changed_val,
            diff_mode=norm_diff_mode,
            dirty_bounds=dirty_bounds_hdr,
            zoom_bounds=zoom_bounds_hdr,
            full_size=full_size_hdr,
            session=res.headers.get("x-picocu-session") or effective_session,
            zoom=zoom_bounds_hdr,
        )

    def zoom_region(
        self,
        x: int,
        y: int,
        w: int,
        h: int,
        *,
        mode: str = "auto",
        window_id: Optional[int] = None,
        pkg: Optional[str] = None,
        display_id: Optional[int] = None,
        fmt: str = "png",
        quality: Optional[int] = None,
        timeout: Optional[float] = None,
    ) -> ScreenshotResult:
        """Capture a lossless local crop region via Skydive v0.4.0+ GET /v1/screenshot?zoom=x,y,w,h."""
        for name, val in (("x", x), ("y", y), ("w", w), ("h", h)):
            if isinstance(val, bool) or not isinstance(val, int):
                raise PicoCuValidationError(
                    f"zoom_region '{name}' must be an integer pixel coordinate",
                    code="INVALID_ARGUMENT",
                )
        norm_zoom = parse_zoom_region(f"{x},{y},{w},{h}")
        try:
            return self.screenshot(
                mode=mode,
                window_id=window_id,
                pkg=pkg,
                display_id=display_id,
                fmt=fmt,
                quality=quality,
                max_width=None,
                zoom=norm_zoom,
                timeout=timeout,
            )
        except PicoCuNotFoundError as exc:
            raise PicoCuNotFoundError(
                "Lossless zoom_region is not supported by this PicoCU device version (requires v0.4.0+ Skydive kernel). "
                "Fall back to full picocu_screenshot.",
                code="UNSUPPORTED_ENDPOINT",
                status_code=404,
                detail=str(exc),
                secrets=self._secrets(),
            ) from None

    def run_steps(
        self,
        steps: List[Dict[str, Any]],
        *,
        stop_on_error: bool = True,
        observe: Optional[bool] = None,
        since_snapshot: Optional[int] = None,
        ax_verified: Optional[bool] = None,
        timeout: Optional[float] = None,
    ) -> Dict[str, Any]:
        """Execute a batch of safe actions with optional semantic verification (POST /v1/run_steps)."""
        if not isinstance(steps, list) or not steps:
            raise PicoCuValidationError("steps must be a non-empty list of action step objects", code="INVALID_ARGUMENT")
        normalized_steps: List[Dict[str, Any]] = []
        for idx, step in enumerate(steps):
            if not isinstance(step, dict):
                raise PicoCuValidationError(f"steps[{idx}] must be a JSON object", code="INVALID_ARGUMENT")
            step_copy = dict(step)
            if not step_copy.get("action") and isinstance(step_copy.get("op"), str) and step_copy["op"].strip():
                step_copy["action"] = step_copy["op"].strip()
            normalized_steps.append(step_copy)

        if since_snapshot is not None:
            if isinstance(since_snapshot, bool) or not isinstance(since_snapshot, int) or since_snapshot < 1:
                raise PicoCuValidationError("sinceSnapshot must be a positive integer", code="INVALID_ARGUMENT")

        effective_observe = (
            bool(observe)
            if observe is not None
            else (bool(ax_verified) if ax_verified is not None else True)
        )
        payload: Dict[str, Any] = {
            "steps": normalized_steps,
            "stopOnError": bool(stop_on_error),
            "observe": effective_observe,
        }
        if since_snapshot is not None:
            payload["sinceSnapshot"] = int(since_snapshot)

        default_batch_timeout = max(DEFAULT_RUN_STEPS_MIN_TIMEOUT_SEC, float(len(normalized_steps)) * 10.0 + 30.0)
        req_timeout = timeout if timeout is not None else max(self.timeout, default_batch_timeout)
        try:
            resp = self._request_json(
                "POST",
                "/v1/run_steps",
                json_body=payload,
                timeout=req_timeout,
                idempotent=False,
            )
            tree_obj = resp.get("tree") if isinstance(resp, dict) else None
            if isinstance(tree_obj, dict):
                sid = tree_obj.get("snapshotId")
                if isinstance(sid, int) and not isinstance(sid, bool) and sid > 0:
                    self._last_snapshot_id = sid
            return resp
        except PicoCuNotFoundError as exc:
            raise PicoCuNotFoundError(
                "POST /v1/run_steps is not supported by this PicoCU device version (requires v0.4.0+ Skydive kernel). "
                "Fall back to calling picocu_click, picocu_type, picocu_scroll, and picocu_wait individually.",
                code="UNSUPPORTED_ENDPOINT",
                status_code=404,
                detail=str(exc),
                secrets=self._secrets(),
            ) from None

    def clipboard_outbox(
        self,
        *,
        after: int = 0,
        wait_ms: int = 25000,
        client_id: Optional[str] = None,
        instance_id: Optional[str] = None,
    ) -> Dict[str, Any]:
        query: Dict[str, Any] = {"after": int(after), "waitMs": int(wait_ms)}
        if client_id and client_id.strip():
            query["clientId"] = client_id.strip()
        if instance_id and instance_id.strip():
            query["instance_id"] = instance_id.strip()
        req_timeout = max(self.timeout, (wait_ms / 1000.0) + 10.0)
        try:
            return self._request_json("GET", "/v1/clipboard/outbox", query=query, timeout=req_timeout)
        except PicoCuNotFoundError as exc:
            raise PicoCuNotFoundError(
                "GET /v1/clipboard/outbox requires PicoCU v0.4.0+ Live Screen Copilot outbox.",
                code="UNSUPPORTED_ENDPOINT",
                status_code=404,
                detail=str(exc),
                secrets=self._secrets(),
            ) from None

    def clipboard_ack(
        self,
        ids: Sequence[str],
        *,
        client_id: Optional[str] = None,
    ) -> Dict[str, Any]:
        payload: Dict[str, Any] = {"ids": [str(i) for i in ids if str(i).strip()]}
        if client_id and client_id.strip():
            payload["clientId"] = client_id.strip()
        return self._request_json("POST", "/v1/clipboard/ack", json_body=payload, idempotent=False)

    def wait_stable(
        self,
        *,
        stable_ms: int = 400,
        timeout_ms: int = 5000,
        poll_ms: int = 100,
        window_id: Optional[int] = None,
        pkg: Optional[str] = None,
        all_windows: bool = False,
        include_tree: bool = True,
        fmt: str = "compact",
    ) -> Dict[str, Any]:
        """Wait until the device UI tree fingerprint remains unchanged for ``stable_ms`` (POST /v1/wait_stable)."""
        if isinstance(stable_ms, bool) or not isinstance(stable_ms, int) or stable_ms < 50 or stable_ms > 10000:
            raise PicoCuValidationError("stableMs must be an integer in 50..10000", code="INVALID_ARGUMENT")
        if isinstance(timeout_ms, bool) or not isinstance(timeout_ms, int) or timeout_ms < 100 or timeout_ms > 30000:
            raise PicoCuValidationError("timeoutMs must be an integer in 100..30000", code="INVALID_ARGUMENT")
        if isinstance(poll_ms, bool) or not isinstance(poll_ms, int) or poll_ms < 40 or poll_ms > 1000:
            raise PicoCuValidationError("pollMs must be an integer in 40..1000", code="INVALID_ARGUMENT")
        norm_fmt = (fmt or "compact").strip().lower()
        if norm_fmt not in ("compact", "json", "none"):
            raise PicoCuValidationError("format must be one of 'compact', 'json', 'none'", code="INVALID_ARGUMENT")

        payload: Dict[str, Any] = {
            "stableMs": int(stable_ms),
            "timeoutMs": int(timeout_ms),
            "pollMs": int(poll_ms),
            "all": bool(all_windows),
            "includeTree": bool(include_tree),
            "format": norm_fmt,
        }
        if window_id is not None:
            payload["windowId"] = int(window_id)
        if pkg is not None and pkg.strip():
            payload["pkg"] = pkg.strip()

        http_timeout = max(self.timeout, (timeout_ms / 1000.0) + 10.0)
        try:
            resp = self._request_json(
                "POST",
                "/v1/wait_stable",
                json_body=payload,
                timeout=http_timeout,
                idempotent=False,
                allow_statuses=(408,),
            )
            sid = resp.get("snapshotId") if isinstance(resp, dict) else None
            if isinstance(sid, int) and not isinstance(sid, bool) and sid > 0:
                self._last_snapshot_id = sid
            return resp
        except PicoCuNotFoundError as exc:
            raise PicoCuNotFoundError(
                "POST /v1/wait_stable requires PicoCU v0.5.0+. Fall back to picocu_wait or picocu_tree.",
                code="UNSUPPORTED_ENDPOINT",
                status_code=404,
                detail=str(exc),
                secrets=self._secrets(),
            ) from None

    def clipboard_get(
        self,
        *,
        max_length: int = 4096,
        redact: bool = True,
    ) -> Dict[str, Any]:
        """Read headset clipboard via authenticated GET /v1/clipboard (bounded & redacted)."""
        if isinstance(max_length, bool) or not isinstance(max_length, int) or max_length < 1 or max_length > 16384:
            raise PicoCuValidationError("maxLength must be an integer in 1..16384", code="INVALID_ARGUMENT")
        try:
            return self._request_json(
                "GET",
                "/v1/clipboard",
                query={"maxLength": int(max_length), "redact": "true" if redact else "false"},
            )
        except PicoCuNotFoundError as exc:
            raise PicoCuNotFoundError(
                "GET /v1/clipboard requires PicoCU v0.5.0+ controlled clipboard sync.",
                code="UNSUPPORTED_ENDPOINT",
                status_code=404,
                detail=str(exc),
                secrets=self._secrets(),
            ) from None

    def clipboard_set(
        self,
        text: str,
        *,
        label: Optional[str] = None,
        sensitive: bool = False,
    ) -> Dict[str, Any]:
        """Write text to headset clipboard via authenticated POST /v1/clipboard."""
        if not isinstance(text, str):
            raise PicoCuValidationError("text must be a string", code="INVALID_ARGUMENT")
        if len(text.encode("utf-8")) > 65536:
            raise PicoCuValidationError("Clipboard text exceeds 64 KiB limit", code="CLIPBOARD_TOO_LARGE")
        payload: Dict[str, Any] = {
            "text": text,
            "sensitive": bool(sensitive),
        }
        if label is not None and label.strip():
            payload["label"] = label.strip()
        try:
            return self._request_json("POST", "/v1/clipboard", json_body=payload, idempotent=False)
        except PicoCuNotFoundError as exc:
            raise PicoCuNotFoundError(
                "POST /v1/clipboard requires PicoCU v0.5.0+ controlled clipboard sync.",
                code="UNSUPPORTED_ENDPOINT",
                status_code=404,
                detail=str(exc),
                secrets=self._secrets(),
            ) from None

    # --- Action endpoints (all via POST /v1/action) ---

    def click(
        self,
        *,
        ref: Optional[str] = None,
        snapshot_id: Optional[int] = None,
        window_id: Optional[int] = None,
        pkg: Optional[str] = None,
        text: Optional[str] = None,
        text_contains: Optional[str] = None,
        desc: Optional[str] = None,
        desc_contains: Optional[str] = None,
        view_id: Optional[str] = None,
        class_name: Optional[str] = None,
        index: Optional[int] = None,
        x: Optional[float] = None,
        y: Optional[float] = None,
        long_click: bool = False,
        fallback_tap: bool = True,
        display_id: Optional[int] = None,
    ) -> Dict[str, Any]:
        if (x is None) != (y is None):
            raise PicoCuValidationError(
                "Both x and y must be provided when clicking by coordinates",
                code="INVALID_ARGUMENT",
            )

        has_coords = x is not None and y is not None
        has_node_selector = any(
            v is not None
            for v in (ref, text, text_contains, desc, desc_contains, view_id, class_name)
        )

        if has_coords and has_node_selector:
            raise PicoCuValidationError(
                "Cannot combine coordinates (x, y) with node selectors (ref/text/textContains/desc/descContains/viewId/className)",
                code="INVALID_ARGUMENT",
            )

        if has_coords:
            payload: Dict[str, Any] = {
                "type": "long_press" if long_click else "tap",
                "x": x,
                "y": y,
                "displayId": display_id if display_id is not None else 0,
            }
            return self._post_action(payload)

        effective_sid = snapshot_id if snapshot_id is not None else (self._last_snapshot_id if ref is not None else None)
        query = _build_selector_query(
            ref=ref,
            snapshot_id=effective_sid if ref is not None else None,
            window_id=window_id,
            pkg=pkg,
            text=text,
            text_contains=text_contains,
            desc=desc,
            desc_contains=desc_contains,
            view_id=view_id,
            class_name=class_name,
            index=index,
        )
        if query is None:
            raise PicoCuValidationError(
                "click requires either a node selector (ref/text/textContains/desc/viewId/...) or coordinates (x, y)",
                code="INVALID_ARGUMENT",
            )
        if ref is not None and query.get("snapshotId") is None:
            raise PicoCuValidationError(
                "Clicking by @ref requires snapshotId (call picocu_tree first or pass snapshotId)",
                code="MISSING_SNAPSHOT_ID",
            )

        payload = {
            "type": "long_click_node" if long_click else "click_node",
            "query": query,
            "fallbackTap": False if ref is not None else bool(fallback_tap),
            "displayId": display_id if display_id is not None else 0,
        }
        return self._post_action(payload)

    def type_text(
        self,
        text: str,
        *,
        ref: Optional[str] = None,
        snapshot_id: Optional[int] = None,
        window_id: Optional[int] = None,
        pkg: Optional[str] = None,
        target_text: Optional[str] = None,
        text_contains: Optional[str] = None,
        desc: Optional[str] = None,
        desc_contains: Optional[str] = None,
        view_id: Optional[str] = None,
        class_name: Optional[str] = None,
        index: Optional[int] = None,
        clear: bool = False,
        submit: bool = False,
        timeout_ms: int = 3000,
    ) -> Dict[str, Any]:
        if text is None:
            raise PicoCuValidationError("text must not be None", code="INVALID_ARGUMENT")

        has_node_selector = any(
            v is not None
            for v in (ref, target_text, text_contains, desc, desc_contains, view_id, class_name)
        )
        if index is not None and not has_node_selector:
            raise PicoCuValidationError(
                "index cannot be used without a node selector "
                "(ref/targetText/textContains/desc/descContains/viewId/className)",
                code="INVALID_ARGUMENT",
            )

        effective_sid = snapshot_id if snapshot_id is not None else (self._last_snapshot_id if ref is not None else None)
        query = _build_selector_query(
            ref=ref,
            snapshot_id=effective_sid if ref is not None else None,
            window_id=window_id,
            pkg=pkg,
            text=target_text,
            text_contains=text_contains,
            desc=desc,
            desc_contains=desc_contains,
            view_id=view_id,
            class_name=class_name,
            index=index,
        )

        resolved_query: Optional[Dict[str, Any]] = None
        if query is not None:
            if ref is not None:
                if effective_sid is None:
                    raise PicoCuValidationError(
                        "Typing by @ref requires snapshotId (call picocu_tree first or pass snapshotId); "
                        "refusing to fall back to focused input",
                        code="MISSING_SNAPSHOT_ID",
                    )
                w_resp = self.wait(
                    ref=ref,
                    snapshot_id=effective_sid,
                    window_id=window_id,
                    pkg=pkg,
                    timeout_ms=timeout_ms,
                )
                if not w_resp.get("matched"):
                    raise PicoCuNotFoundError(
                        str(w_resp.get("detail") or f"Target ref {ref!r} not matched; refusing to fall back to focused input"),
                        code="TARGET_NOT_FOUND",
                    )
                resolved_query = dict(query)
            else:
                w_resp = self.wait(
                    window_id=window_id,
                    pkg=pkg,
                    text=target_text,
                    text_contains=text_contains,
                    desc=desc,
                    desc_contains=desc_contains,
                    view_id=view_id,
                    class_name=class_name,
                    index=index,
                    timeout_ms=timeout_ms,
                )
                if not w_resp.get("matched"):
                    raise PicoCuNotFoundError(
                        str(w_resp.get("detail") or "Target input selector not matched; refusing to fall back to focused input"),
                        code="TARGET_NOT_FOUND",
                    )

                wait_node = w_resp.get("node") if isinstance(w_resp.get("node"), dict) else None
                wait_sid = w_resp.get("snapshotId")
                if (
                    wait_node
                    and wait_node.get("ref")
                    and isinstance(wait_sid, int)
                    and not isinstance(wait_sid, bool)
                    and wait_sid > 0
                ):
                    resolved_query = {
                        "ref": _normalize_ref(str(wait_node["ref"])),
                        "snapshotId": int(wait_sid),
                    }
                    if wait_node.get("windowId") is not None:
                        resolved_query["windowId"] = wait_node["windowId"]
                    elif window_id is not None:
                        resolved_query["windowId"] = window_id
                    if wait_node.get("packageName"):
                        resolved_query["pkg"] = wait_node["packageName"]
                    elif pkg:
                        resolved_query["pkg"] = pkg
                else:
                    tree_resp = self.tree(
                        window_id=window_id,
                        pkg=pkg,
                        all_windows=(window_id is None and pkg is None),
                        max_nodes=INTERNAL_RESOLVE_MAX_NODES,
                        fmt="json",
                        update_snapshot_cache=False,
                    )
                    found = _find_node_in_tree(tree_resp, query)
                    if found is None:
                        raise PicoCuNotFoundError(
                            "Target input node disappeared before snapshot resolution; refusing to fall back to focused input",
                            code="TARGET_NOT_FOUND",
                        )
                    matched_ref, sid, matched_node, matched_win = found
                    resolved_query = {
                        "ref": matched_ref,
                        "snapshotId": int(sid),
                    }
                    wid = matched_node.get("windowId") if matched_node.get("windowId") is not None else matched_win.get("id")
                    if wid is not None:
                        resolved_query["windowId"] = wid
                    pkg_val = matched_node.get("packageName") or matched_win.get("packageName") or pkg
                    if pkg_val:
                        resolved_query["pkg"] = pkg_val

        payload: Dict[str, Any] = {
            "type": "set_text",
            "text": text,
            "submit": bool(submit),
        }
        if clear:
            payload["clear"] = True
        if resolved_query is not None:
            payload["query"] = resolved_query

        return self._post_action(payload)

    def gesture(
        self,
        gesture_type: str,
        *,
        x: Optional[float] = None,
        y: Optional[float] = None,
        x1: Optional[float] = None,
        y1: Optional[float] = None,
        x2: Optional[float] = None,
        y2: Optional[float] = None,
        cx: Optional[float] = None,
        cy: Optional[float] = None,
        start_radius: Optional[float] = None,
        end_radius: Optional[float] = None,
        duration_ms: Optional[int] = None,
        display_id: int = 0,
    ) -> Dict[str, Any]:
        kind = gesture_type.strip().lower()
        allowed = ("tap", "double_tap", "long_press", "swipe", "drag", "pinch")
        if kind not in allowed:
            raise PicoCuValidationError(
                f"Unsupported gesture type {gesture_type!r}; expected one of {', '.join(allowed)}",
                code="INVALID_ARGUMENT",
            )
        payload: Dict[str, Any] = {"type": kind, "displayId": display_id}
        for key, val in (
            ("x", x),
            ("y", y),
            ("x1", x1),
            ("y1", y1),
            ("x2", x2),
            ("y2", y2),
            ("cx", cx),
            ("cy", cy),
            ("startRadius", start_radius),
            ("endRadius", end_radius),
            ("durationMs", duration_ms),
        ):
            if val is not None:
                payload[key] = val

        return self._post_action(payload)

    def _resolve_swipe_bounds_for_scroll(
        self,
        *,
        window_id: Optional[int],
        pkg: Optional[str],
        display_id: Optional[int],
    ) -> Tuple[Dict[str, int], int]:
        """Resolve safe window/screen bounds and displayId for selector-less scroll swipe fallback."""
        selected_win: Optional[Dict[str, Any]] = None
        try:
            wins_resp = self.windows()
        except PicoCuError:
            if window_id is not None or pkg is not None:
                raise
            wins_resp = {}

        wins = wins_resp.get("windows") if isinstance(wins_resp, dict) else None
        win_list = [w for w in wins if isinstance(w, dict)] if isinstance(wins, list) else []

        if window_id is not None:
            for w in win_list:
                if w.get("id") == window_id:
                    if pkg is not None and w.get("packageName") != pkg:
                        continue
                    selected_win = w
                    break
            if selected_win is None:
                raise PicoCuNotFoundError(
                    f"Target window not found for scroll swipe (windowId={window_id!r}, pkg={pkg!r})",
                    code="TARGET_NOT_FOUND",
                )
        elif pkg is not None:
            for w in win_list:
                if w.get("packageName") == pkg and w.get("hasRoot", True):
                    selected_win = w
                    break
            if selected_win is None:
                for w in win_list:
                    if w.get("packageName") == pkg:
                        selected_win = w
                        break
            if selected_win is None:
                raise PicoCuNotFoundError(
                    f"Target package window not found for scroll swipe (pkg={pkg!r})",
                    code="TARGET_NOT_FOUND",
                )
        else:
            active_id = wins_resp.get("activeWindowId") if isinstance(wins_resp, dict) else None
            if active_id is not None:
                for w in win_list:
                    if w.get("id") == active_id:
                        selected_win = w
                        break
            if selected_win is None:
                for w in win_list:
                    if w.get("active"):
                        selected_win = w
                        break
            if selected_win is None and win_list:
                selected_win = win_list[0]

        bounds = dict(DEFAULT_SWIPE_BOUNDS)
        if selected_win is not None and isinstance(selected_win.get("bounds"), dict):
            raw_b = selected_win["bounds"]
            try:
                l = int(raw_b.get("left", 0))
                t = int(raw_b.get("top", 0))
                r = int(raw_b.get("right", 0))
                b = int(raw_b.get("bottom", 0))
                if (r - l) > 0 and (b - t) > 0:
                    bounds = {"left": l, "top": t, "right": r, "bottom": b}
            except (TypeError, ValueError):
                pass

        eff_display = display_id
        if eff_display is None:
            if selected_win is not None and selected_win.get("displayId") is not None:
                try:
                    eff_display = int(selected_win["displayId"])
                except (TypeError, ValueError):
                    eff_display = 0
            else:
                eff_display = 0

        return bounds, eff_display

    def scroll(
        self,
        *,
        direction: str = "forward",
        ref: Optional[str] = None,
        snapshot_id: Optional[int] = None,
        window_id: Optional[int] = None,
        pkg: Optional[str] = None,
        text: Optional[str] = None,
        text_contains: Optional[str] = None,
        desc: Optional[str] = None,
        desc_contains: Optional[str] = None,
        view_id: Optional[str] = None,
        class_name: Optional[str] = None,
        index: Optional[int] = None,
        display_id: Optional[int] = None,
    ) -> Dict[str, Any]:
        norm_dir = direction.strip().lower()
        if norm_dir not in ("forward", "backward", "up", "down", "left", "right"):
            raise PicoCuValidationError(
                f"Unsupported scroll direction: {direction!r}",
                code="INVALID_ARGUMENT",
            )

        has_node_selector = any(
            v is not None
            for v in (ref, text, text_contains, desc, desc_contains, view_id, class_name)
        )
        if not has_node_selector:
            if index is not None:
                raise PicoCuValidationError(
                    "index cannot be used in picocu_scroll without a node selector "
                    "(ref/text/textContains/desc/descContains/viewId/className)",
                    code="INVALID_ARGUMENT",
                )
            bounds, eff_display = self._resolve_swipe_bounds_for_scroll(
                window_id=window_id,
                pkg=pkg,
                display_id=display_id,
            )
            left, top = bounds["left"], bounds["top"]
            width = max(1, bounds["right"] - left)
            height = max(1, bounds["bottom"] - top)
            cx = left + 0.5 * width
            cy = top + 0.5 * height
            if norm_dir in ("forward", "down"):
                x1, y1, x2, y2 = cx, top + 0.75 * height, cx, top + 0.25 * height
            elif norm_dir in ("backward", "up"):
                x1, y1, x2, y2 = cx, top + 0.25 * height, cx, top + 0.75 * height
            elif norm_dir == "right":
                x1, y1, x2, y2 = left + 0.75 * width, cy, left + 0.25 * width, cy
            else:  # left
                x1, y1, x2, y2 = left + 0.25 * width, cy, left + 0.75 * width, cy

            swipe_payload: Dict[str, Any] = {
                "type": "swipe",
                "x1": round(x1, 1),
                "y1": round(y1, 1),
                "x2": round(x2, 1),
                "y2": round(y2, 1),
                "durationMs": 300,
                "displayId": eff_display,
            }
            return self._post_action(swipe_payload)

        effective_sid = snapshot_id if snapshot_id is not None else (self._last_snapshot_id if ref is not None else None)
        query = _build_selector_query(
            ref=ref,
            snapshot_id=effective_sid if ref is not None else None,
            window_id=window_id,
            pkg=pkg,
            text=text,
            text_contains=text_contains,
            desc=desc,
            desc_contains=desc_contains,
            view_id=view_id,
            class_name=class_name,
            index=index,
        )
        if ref is not None and (query is None or query.get("snapshotId") is None):
            raise PicoCuValidationError(
                "Scrolling by @ref requires snapshotId (call picocu_tree first or pass snapshotId)",
                code="MISSING_SNAPSHOT_ID",
            )

        action_type = "scroll_backward" if norm_dir in ("backward", "up", "left") else "scroll_forward"
        payload: Dict[str, Any] = {"type": action_type}
        if query is not None:
            payload["query"] = query
        if display_id is not None:
            payload["displayId"] = display_id

        return self._post_action(payload)

    def global_action(self, action: str) -> Dict[str, Any]:
        name = action.strip().lower()
        allowed = (
            "back",
            "home",
            "recents",
            "notifications",
            "quick_settings",
            "take_screenshot",
            "dismiss_notification_shade",
        )
        if name not in allowed:
            raise PicoCuValidationError(
                f"Unsupported global action {action!r}; expected one of {', '.join(allowed)}",
                code="INVALID_ARGUMENT",
            )
        return self._post_action({"type": "global", "globalAction": name})

    def wait(
        self,
        *,
        ref: Optional[str] = None,
        snapshot_id: Optional[int] = None,
        window_id: Optional[int] = None,
        pkg: Optional[str] = None,
        text: Optional[str] = None,
        text_contains: Optional[str] = None,
        desc: Optional[str] = None,
        desc_contains: Optional[str] = None,
        view_id: Optional[str] = None,
        class_name: Optional[str] = None,
        index: Optional[int] = None,
        gone: bool = False,
        timeout_ms: int = 5000,
        poll_ms: int = 150,
    ) -> Dict[str, Any]:
        effective_sid = snapshot_id if snapshot_id is not None else (self._last_snapshot_id if ref is not None else None)
        query = _build_selector_query(
            ref=ref,
            snapshot_id=effective_sid if ref is not None else None,
            window_id=window_id,
            pkg=pkg,
            text=text,
            text_contains=text_contains,
            desc=desc,
            desc_contains=desc_contains,
            view_id=view_id,
            class_name=class_name,
            index=index,
        )
        if not query:
            raise PicoCuValidationError(
                "wait requires at least one selector (ref/text/textContains/desc/descContains/viewId/className/pkg)",
                code="INVALID_ARGUMENT",
            )
        http_timeout = max(self.timeout, (timeout_ms / 1000.0) + 10.0)
        return self._request_json(
            "POST",
            "/v1/wait",
            json_body={
                "query": query,
                "gone": bool(gone),
                "timeoutMs": int(timeout_ms),
                "pollMs": int(poll_ms),
            },
            timeout=http_timeout,
            idempotent=False,
            allow_statuses=(408,),
        )

    # --- App lifecycle & APK install endpoints ---

    def launch(
        self,
        package: str,
        *,
        activity: Optional[str] = None,
        clear_task: bool = False,
    ) -> Dict[str, Any]:
        if not package or not package.strip():
            raise PicoCuValidationError("package must not be empty", code="INVALID_ARGUMENT")
        payload: Dict[str, Any] = {
            "package": package.strip(),
            "clearTask": bool(clear_task),
        }
        if activity and activity.strip():
            payload["activity"] = activity.strip()
        return self._request_json("POST", "/v1/launch", json_body=payload, idempotent=False)

    def package_info(self, name: str) -> Dict[str, Any]:
        if not name or not name.strip():
            raise PicoCuValidationError("package name must not be empty", code="INVALID_ARGUMENT")
        return self._request_json("GET", "/v1/package", query={"name": name.strip()})

    def install_apk(
        self,
        apk_path: str,
        *,
        expected_pkg: Optional[str] = None,
        auto_confirm: bool = False,
        timeout: Optional[float] = None,
    ) -> Dict[str, Any]:
        if not self.allow_install:
            raise PicoCuValidationError(
                "APK installation is disabled by default; enable via PICOCU_MCP_ALLOW_INSTALL=1 or --allow-install",
                code="INSTALL_DISABLED",
            )
        if not apk_path or not str(apk_path).strip():
            raise PicoCuValidationError("apkPath must not be empty", code="INVALID_ARGUMENT")

        raw_path = Path(apk_path).expanduser()
        try:
            resolved = raw_path.resolve(strict=True)
        except OSError:
            raise PicoCuValidationError(f"APK file not found: {raw_path}", code="APK_NOT_FOUND") from None
        if not resolved.is_file():
            raise PicoCuValidationError(f"APK path is not a regular file: {raw_path}", code="APK_NOT_FOUND")

        if resolved.suffix.lower() != ".apk":
            raise PicoCuValidationError(
                f"Only .apk files are permitted for installation (got {resolved.suffix or 'no extension'})",
                code="INVALID_APK_EXTENSION",
            )

        if self.apk_dir:
            try:
                allowed_root = Path(self.apk_dir).expanduser().resolve(strict=True)
            except OSError:
                raise PicoCuValidationError(
                    "Configured PICOCU_MCP_APK_DIR does not exist",
                    code="INVALID_APK_DIR",
                ) from None
            if not allowed_root.is_dir():
                raise PicoCuValidationError(
                    "Configured PICOCU_MCP_APK_DIR is not a directory",
                    code="INVALID_APK_DIR",
                )
            try:
                in_dir = os.path.commonpath([str(allowed_root), str(resolved)]) == str(allowed_root) and resolved != allowed_root
            except ValueError:
                in_dir = False
            if not in_dir:
                raise PicoCuValidationError(
                    "APK file path is outside configured PICOCU_MCP_APK_DIR",
                    code="APK_PATH_OUTSIDE_ALLOWED_DIR",
                )

        try:
            with resolved.open("rb") as fh:
                magic = fh.read(4)
        except OSError as exc:
            raise PicoCuValidationError(
                f"Unable to read APK file: {exc.strerror or type(exc).__name__}",
                code="APK_READ_ERROR",
            ) from None
        if magic != APK_ZIP_MAGIC:
            raise PicoCuValidationError(
                "Invalid APK file: missing ZIP local file header magic (PK\\x03\\x04)",
                code="INVALID_APK_MAGIC",
            )

        validate_install_policy(expected_pkg, bool(auto_confirm))
        sha256_hex, size_bytes = compute_sha256_file(resolved)
        if size_bytes <= 0:
            raise PicoCuValidationError(f"APK file is empty: {resolved}", code="APK_EMPTY")

        query: Dict[str, Any] = {
            "autoConfirm": "true" if auto_confirm else "false",
        }
        if expected_pkg:
            query["expectedPkg"] = expected_pkg

        upload_timeout = timeout if timeout is not None else max(self.timeout, 120.0)
        resp = self._request_json(
            "POST",
            "/v1/install",
            query=query,
            body_file=resolved,
            extra_headers={
                "Content-Type": "application/vnd.android.package-archive",
                "X-Sha256": sha256_hex,
            },
            timeout=upload_timeout,
            idempotent=False,
        )
        result = dict(resp)
        result.setdefault("sha256", sha256_hex)
        result.setdefault("sizeBytes", size_bytes)
        return result
