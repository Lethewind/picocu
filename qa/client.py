"""HTTP client and secure Bearer token loader for PicoCU QA Suite.

Uses only the Python standard library and ensures bearer tokens are never leaked
into logs, exception messages, reports, or object reprs.
"""

from __future__ import annotations

import ipaddress
import json
import os
import re
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Dict, Mapping, Optional, Tuple


class PicoQAError(RuntimeError):
    """Base exception for PicoCU QA Suite errors."""


_BEARER_REDACT_RE = re.compile(r"(?i)(Bearer\s+)(?!\[REDACTED\])([^\s\"',;\]}]+)")


def validate_token(token: str) -> str:
    """Validate Bearer token value and reject whitespace or control characters."""
    if not isinstance(token, str):
        raise PicoQAError("Bearer token must be a string")
    stripped = token.strip()
    if not stripped:
        raise PicoQAError("Bearer token must not be empty")
    for ch in stripped:
        code = ord(ch)
        if code < 0x20 or code == 0x7F or ch.isspace():
            raise PicoQAError("Bearer token contains forbidden whitespace or control characters")
    return stripped


def _read_token_file(file_path: str) -> str:
    path = Path(file_path).expanduser()
    try:
        raw = path.read_text(encoding="utf-8")
    except OSError as exc:
        raise PicoQAError(f"Unable to read token file '{path}': {exc.strerror or exc}") from None
    for line in raw.splitlines():
        candidate = line.strip()
        if candidate and not candidate.startswith("#"):
            return validate_token(candidate)
    raise PicoQAError(f"Token file '{path}' is empty")


def load_token(
    token: Optional[str] = None,
    token_file: Optional[str] = None,
    env_var: str = "PICOCU_TOKEN",
    file_env_var: str = "PICOCU_TOKEN_FILE",
    env: Optional[Mapping[str, str]] = None,
) -> Optional[str]:
    """Load an optional bearer token with unified precedence.

    Precedence:
      1. Explicit ``token`` argument
      2. Explicit ``token_file`` argument (e.g. ``--token-file``)
      3. Environment variable ``env_var`` (default ``PICOCU_TOKEN``)
      4. Environment variable ``file_env_var`` (default ``PICOCU_TOKEN_FILE``)

    Never logs or returns the token in error messages.
    """
    environ = env if env is not None else os.environ

    if token is not None and token.strip():
        return validate_token(token)

    if token_file is not None and token_file.strip():
        return _read_token_file(token_file.strip())

    env_val = environ.get(env_var, "")
    if env_val and env_val.strip():
        return validate_token(env_val)

    env_file = environ.get(file_env_var, "")
    if env_file and env_file.strip():
        return _read_token_file(env_file.strip())

    return None


def is_private_or_loopback_host(host: Optional[str]) -> bool:
    """Return True only for localhost, loopback, RFC1918 private LAN, or IPv6 ULA/link-local literals."""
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
    # IPv6 Unique Local Address (fc00::/7)
    return (ip.packed[0] & 0xFE) == 0xFC


def normalize_base_url(url: str) -> str:
    """Normalize a PicoCU HTTP base URL (adds http:// if scheme omitted, strips trailing slash)."""
    raw = (url or "").strip()
    if not raw:
        raise PicoQAError("Target --url must not be empty")
    if "://" not in raw:
        raw = "http://" + raw
    try:
        parsed = urllib.parse.urlsplit(raw)
        _ = parsed.port  # validate port range
    except ValueError:
        raise PicoQAError(f"Invalid PicoCU base URL: {sanitize_url(raw)}") from None
    if parsed.scheme not in ("http", "https") or not parsed.netloc or not parsed.hostname:
        raise PicoQAError(f"Invalid PicoCU base URL: {sanitize_url(raw)}")
    path = parsed.path.rstrip("/")
    return urllib.parse.urlunsplit((parsed.scheme, parsed.netloc, path, "", ""))


def sanitize_url(url: str, *, mask_host: bool = False) -> str:
    """Return a log/report-safe version of a URL without userinfo or token query params."""
    if not url:
        return ""
    try:
        parsed = urllib.parse.urlsplit(url if "://" in url else "http://" + url)
    except Exception:
        return "<invalid-url>"
    host = parsed.hostname or ""
    if mask_host and host:
        display_host = "<redacted-host>"
    else:
        display_host = f"[{host}]" if (":" in host and not host.startswith("[")) else host
    try:
        port = parsed.port
    except ValueError:
        port = None
    netloc = f"{display_host}:{port}" if port else display_host
    if parsed.username or parsed.password:
        netloc = f"***@{netloc}"
    safe_query = ""
    if parsed.query:
        pairs = urllib.parse.parse_qsl(parsed.query, keep_blank_values=True)
        redacted = [
            (k, "***" if any(s in k.lower() for s in ("token", "secret", "key", "auth", "pass")) else v)
            for k, v in pairs
        ]
        safe_query = urllib.parse.urlencode(redacted)
    scheme = parsed.scheme if "://" in url else ""
    if scheme:
        return urllib.parse.urlunsplit((scheme, netloc, parsed.path, safe_query, ""))
    return netloc + parsed.path


class _RejectRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Reject all HTTP 3xx redirects so Bearer tokens are never forwarded to another host."""

    def redirect_request(
        self,
        req: urllib.request.Request,
        fp: Any,
        code: int,
        msg: str,
        headers: Any,
        newurl: str,
    ) -> Optional[urllib.request.Request]:
        raise urllib.error.HTTPError(
            req.full_url,
            int(code),
            f"HTTP redirect ({code}) rejected for token safety",
            headers,
            fp,
        )


def _build_direct_opener() -> urllib.request.OpenerDirector:
    """Build an opener that bypasses all system HTTP proxies and rejects 3xx redirects."""
    return urllib.request.build_opener(
        urllib.request.ProxyHandler({}),
        _RejectRedirectHandler(),
    )


class PicoClient:
    """Minimal stdlib HTTP client for PicoCU ``/v1/*`` endpoints."""

    def __init__(
        self,
        base_url: str,
        token: Optional[str] = None,
        timeout: float = 30.0,
    ) -> None:
        self.base_url = normalize_base_url(base_url)
        self._token = validate_token(token) if (token is not None and token != "") else None
        try:
            self.timeout = float(timeout)
        except (TypeError, ValueError):
            raise PicoQAError("timeout must be a positive number") from None
        if self.timeout <= 0:
            raise PicoQAError("timeout must be > 0")

        parsed = urllib.parse.urlsplit(self.base_url)
        if self._token and parsed.scheme == "http" and not is_private_or_loopback_host(parsed.hostname):
            raise PicoQAError(
                "Refusing to send Bearer token over plaintext HTTP to non-private/public host; use HTTPS instead"
            )
        self._opener = _build_direct_opener()

    @property
    def safe_base_url(self) -> str:
        return sanitize_url(self.base_url)

    @property
    def redacted_base_url(self) -> str:
        return sanitize_url(self.base_url, mask_host=True)

    @property
    def has_auth(self) -> bool:
        return bool(self._token)

    def __repr__(self) -> str:
        auth_state = "bearer" if self._token else "none"
        return f"<PicoClient base_url={self.safe_base_url!r} auth={auth_state}>"

    def _redact(self, text: str) -> str:
        out = _BEARER_REDACT_RE.sub(r"\1[REDACTED]", text)
        if self._token and self._token in out:
            out = out.replace(self._token, "***")
        return out

    def request_raw(
        self,
        method: str,
        path: str,
        query: Optional[Dict[str, Any]] = None,
        json_body: Optional[Dict[str, Any]] = None,
        timeout: Optional[float] = None,
    ) -> Tuple[int, Dict[str, str], bytes]:
        """Perform an HTTP request and return ``(status_code, lowercased_headers, body_bytes)``."""
        qs = ""
        if query:
            filtered = {k: str(v) for k, v in query.items() if v is not None}
            if filtered:
                qs = "?" + urllib.parse.urlencode(filtered)
        rel = path if path.startswith("/") else "/" + path
        url = self.base_url + rel + qs

        body_bytes: Optional[bytes] = None
        if json_body is not None:
            body_bytes = json.dumps(json_body, ensure_ascii=False).encode("utf-8")

        req = urllib.request.Request(url, data=body_bytes, method=method.upper())
        req.add_header("Accept", "application/json, image/*, */*")
        if body_bytes is not None:
            req.add_header("Content-Type", "application/json; charset=utf-8")
        if self._token:
            req.add_header("Authorization", f"Bearer {self._token}")

        req_timeout = self.timeout if timeout is None else float(timeout)
        try:
            with self._opener.open(req, timeout=req_timeout) as resp:
                status = int(resp.status)
                if 300 <= status < 400:
                    raise PicoQAError(
                        f"HTTP {method} {sanitize_url(url)} rejected redirect (HTTP {status})"
                    )
                hdrs = {k.lower(): v for k, v in resp.headers.items()}
                return status, hdrs, resp.read()
        except urllib.error.HTTPError as exc:
            status = int(exc.code)
            if 300 <= status < 400:
                try:
                    exc.close()
                except Exception:
                    pass
                raise PicoQAError(
                    f"HTTP {method} {sanitize_url(url)} rejected redirect (HTTP {status})"
                ) from None
            hdrs = {k.lower(): v for k, v in exc.headers.items()} if exc.headers else {}
            data = b""
            try:
                data = exc.read()
            except Exception:
                pass
            return status, hdrs, data
        except PicoQAError:
            raise
        except urllib.error.URLError as exc:
            reason = self._redact(str(exc.reason))
            raise PicoQAError(f"HTTP {method} {sanitize_url(url)} failed: {reason}") from None
        except Exception as exc:
            msg = self._redact(str(exc))
            raise PicoQAError(f"HTTP {method} {sanitize_url(url)} error: {msg}") from None

    def request_json(
        self,
        method: str,
        path: str,
        query: Optional[Dict[str, Any]] = None,
        json_body: Optional[Dict[str, Any]] = None,
        timeout: Optional[float] = None,
        allow_error_status: bool = False,
    ) -> Tuple[int, Dict[str, Any]]:
        status, _, body = self.request_raw(
            method=method,
            path=path,
            query=query,
            json_body=json_body,
            timeout=timeout,
        )
        try:
            payload = json.loads(body.decode("utf-8")) if body else {}
        except Exception:
            snippet = self._redact(body[:200].decode("utf-8", errors="replace"))
            if allow_error_status:
                return status, {"ok": False, "error": f"Non-JSON response (status={status}): {snippet}"}
            raise PicoQAError(f"Non-JSON response from {path} (status={status}): {snippet}") from None

        if not allow_error_status and status >= 400:
            err = payload.get("error") or payload.get("detail") or f"HTTP {status}"
            raise PicoQAError(f"{method} {path} failed (HTTP {status}): {self._redact(str(err))}")
        return status, payload

    def health(self) -> Dict[str, Any]:
        _, data = self.request_json("GET", "/v1/health")
        return data

    def windows(self) -> Dict[str, Any]:
        _, data = self.request_json("GET", "/v1/windows")
        return data

    def tree(
        self,
        window_id: Optional[int] = None,
        pkg: Optional[str] = None,
        all_windows: bool = False,
        max_depth: int = 30,
        max_nodes: int = 1000,
        visible_only: bool = True,
        interactive_only: bool = False,
    ) -> Dict[str, Any]:
        _, data = self.request_json(
            "GET",
            "/v1/tree",
            query={
                "windowId": window_id,
                "pkg": pkg,
                "all": "true" if all_windows else None,
                "maxDepth": max_depth,
                "maxNodes": max_nodes,
                "visibleOnly": "true" if visible_only else "false",
                "interactiveOnly": "true" if interactive_only else None,
                "format": "json",
            },
        )
        return data

    def events(self, limit: int = 80, since_ms: int = 0) -> Dict[str, Any]:
        _, data = self.request_json(
            "GET",
            "/v1/events",
            query={"limit": limit, "sinceMs": since_ms},
        )
        return data

    def screenshot(
        self,
        mode: str = "auto",
        window_id: Optional[int] = None,
        pkg: Optional[str] = None,
        display_id: int = 0,
        fmt: str = "png",
        quality: int = 85,
        max_width: Optional[int] = None,
        timeout: Optional[float] = None,
    ) -> Tuple[bytes, Dict[str, str]]:
        status, headers, body = self.request_raw(
            "GET",
            "/v1/screenshot",
            query={
                "mode": mode,
                "windowId": window_id,
                "pkg": pkg,
                "displayId": display_id,
                "format": fmt,
                "quality": quality,
                "maxWidth": max_width,
            },
            timeout=timeout or max(self.timeout, 30.0),
        )
        if status != 200:
            err_msg = ""
            try:
                err_obj = json.loads(body.decode("utf-8"))
                err_msg = str(err_obj.get("error") or err_obj)
            except Exception:
                err_msg = body[:200].decode("utf-8", errors="replace")
            raise PicoQAError(
                f"GET /v1/screenshot failed (HTTP {status}): {self._redact(err_msg)}"
            )
        return body, headers

    def action(self, payload: Dict[str, Any], timeout: Optional[float] = None) -> Tuple[int, Dict[str, Any]]:
        return self.request_json(
            "POST",
            "/v1/action",
            json_body=payload,
            timeout=timeout,
            allow_error_status=True,
        )

    def wait(
        self,
        query: Dict[str, Any],
        gone: bool = False,
        timeout_ms: int = 5000,
        poll_ms: int = 150,
    ) -> Tuple[int, Dict[str, Any]]:
        http_timeout = max(self.timeout, (timeout_ms / 1000.0) + 10.0)
        return self.request_json(
            "POST",
            "/v1/wait",
            json_body={
                "query": query,
                "gone": bool(gone),
                "timeoutMs": int(timeout_ms),
                "pollMs": int(poll_ms),
            },
            timeout=http_timeout,
            allow_error_status=True,
        )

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
    ) -> Tuple[int, Dict[str, Any]]:
        http_timeout = max(self.timeout, (timeout_ms / 1000.0) + 10.0)
        payload: Dict[str, Any] = {
            "stableMs": int(stable_ms),
            "timeoutMs": int(timeout_ms),
            "pollMs": int(poll_ms),
            "all": bool(all_windows),
            "includeTree": bool(include_tree),
            "format": str(fmt or "compact"),
        }
        if window_id is not None:
            payload["windowId"] = int(window_id)
        if pkg:
            payload["pkg"] = pkg
        return self.request_json(
            "POST",
            "/v1/wait_stable",
            json_body=payload,
            timeout=http_timeout,
            allow_error_status=True,
        )

    def launch(
        self,
        package: str,
        activity: Optional[str] = None,
        clear_task: bool = False,
    ) -> Tuple[int, Dict[str, Any]]:
        """Trigger app launch via ``POST /v1/launch`` (aligned with PicoCU device server)."""
        raw_pkg = (package or "").strip()
        raw_act = (activity or "").strip() if activity else None
        if not raw_act and "/" in raw_pkg:
            pkg_part, act_part = raw_pkg.split("/", 1)
            raw_pkg = pkg_part.strip()
            raw_act = act_part.strip() or None
        if not raw_pkg:
            raise PicoQAError("launch requires a non-empty 'package'")

        payload: Dict[str, Any] = {
            "package": raw_pkg,
            "clearTask": bool(clear_task),
        }
        if raw_act:
            payload["activity"] = raw_act

        return self.request_json(
            "POST",
            "/v1/launch",
            json_body=payload,
            allow_error_status=True,
        )
