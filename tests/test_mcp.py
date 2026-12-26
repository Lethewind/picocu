"""End-to-end unit & integration tests for PicoCU MCP Server, Client, and pico-type CLI."""

from __future__ import annotations

import base64
import hashlib
import http.server
import importlib.machinery
import importlib.util
import io
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.parse
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

REPO_ROOT = Path(__file__).resolve().parent.parent
MCP_DIR = REPO_ROOT / "mcp"
MCP_BIN = MCP_DIR / "picocu_mcp.py"
PICO_TYPE_BIN = REPO_ROOT / "bin" / "pico-type"

if str(MCP_DIR) not in sys.path:
    sys.path.insert(0, str(MCP_DIR))

import client as picocu_client  # noqa: E402
import server as picocu_server  # noqa: E402

# Load bin/pico-type as a module for unit-level helper testing as well.
_pt_loader = importlib.machinery.SourceFileLoader("pico_type_cli", str(PICO_TYPE_BIN))
_pt_spec = importlib.util.spec_from_loader(_pt_loader.name, _pt_loader)
assert _pt_spec is not None
pico_type = importlib.util.module_from_spec(_pt_spec)
_pt_loader.exec_module(pico_type)

# Valid 1x1 transparent PNG bytes.
SAMPLE_PNG = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII="
)
# Minimal JPEG header+EOI bytes for format testing.
SAMPLE_JPEG = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00\xff\xd9"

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


class MockPicoCuServer:
    """Thread-safe local Mock PicoCU HTTP server strictly aligned with real v0.3.0 device routes."""

    def __init__(
        self,
        *,
        expected_token: Optional[str] = None,
        echo_bad_token_in_error: bool = False,
        disable_ping: bool = False,
    ) -> None:
        self.expected_token = expected_token
        self.echo_bad_token_in_error = echo_bad_token_in_error
        self.disable_ping = disable_ping
        self.snapshot_id = 7
        self.increment_snapshot_on_tree = False
        self.windows_override: Optional[List[Dict[str, Any]]] = None
        self.requests: List[Dict[str, Any]] = []
        self.force_status: Dict[str, Tuple[int, Dict[str, Any]]] = {}
        self.screenshot_payload_override: Optional[bytes] = None
        self._lock = threading.Lock()
        self._server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), self._make_handler())
        self.port = self._server.server_address[1]
        self.base_url = f"http://127.0.0.1:{self.port}"
        self._thread = threading.Thread(
            target=self._server.serve_forever,
            kwargs={"poll_interval": 0.05},
            daemon=True,
        )

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._server.shutdown()
        self._server.server_close()
        self._thread.join(timeout=3)

    def last_request(self) -> Dict[str, Any]:
        with self._lock:
            return self.requests[-1]

    def _record(self, entry: Dict[str, Any]) -> None:
        with self._lock:
            self.requests.append(entry)

    def _make_handler(self):
        parent = self

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def _send_json(self, status: int, obj: Dict[str, Any]) -> None:
                raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def _send_text(self, status: int, text: str) -> None:
                raw = text.encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def _send_binary(self, status: int, content_type: str, data: bytes, extra: Dict[str, str]) -> None:
                self.send_response(status)
                self.send_header("Content-Type", content_type)
                self.send_header("Content-Length", str(len(data)))
                for k, v in extra.items():
                    self.send_header(k, v)
                self.end_headers()
                self.wfile.write(data)

            def _check_auth(self) -> bool:
                if not parent.expected_token:
                    return True
                auth = self.headers.get("Authorization", "")
                if auth == f"Bearer {parent.expected_token}":
                    return True
                err_msg = "Invalid or missing bearer token"
                if parent.echo_bad_token_in_error and auth:
                    err_msg = f"Rejected header: {auth}"
                self._send_json(401, {"ok": False, "error": err_msg})
                return False

            def _handle(self, method: str) -> None:
                parsed = urllib.parse.urlsplit(self.path)
                path = parsed.path
                query = {k: v[-1] for k, v in urllib.parse.parse_qs(parsed.query).items()}
                content_len = int(self.headers.get("Content-Length") or "0")
                raw_body = self.rfile.read(content_len) if content_len > 0 else b""
                headers_lower = {k.lower(): v for k, v in self.headers.items()}

                json_body: Optional[Dict[str, Any]] = None
                if raw_body and "json" in headers_lower.get("content-type", ""):
                    try:
                        json_body = json.loads(raw_body.decode("utf-8"))
                    except Exception:
                        json_body = None

                parent._record(
                    {
                        "method": method,
                        "path": path,
                        "query": query,
                        "headers": headers_lower,
                        "raw_body": raw_body,
                        "json_body": json_body,
                    }
                )

                if method == "GET" and path == "/v1/ping":
                    if parent.disable_ping:
                        self._send_json(404, {"ok": False, "error": "Not found: GET /v1/ping"})
                        return
                    self._send_json(200, {"ok": True, "pong": True, "version": "0.3.0"})
                    return

                if not self._check_auth():
                    return

                if path in parent.force_status:
                    code, body = parent.force_status[path]
                    self._send_json(code, body)
                    return

                if method == "GET" and path == "/v1/health":
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "version": "0.3.0",
                            "sdkInt": 34,
                            "serviceConnected": True,
                            "windowCount": 2,
                            "canTakeWindowScreenshot": True,
                            "canTakeDisplayScreenshot": True,
                            "canPerformGestures": True,
                        },
                    )
                    return

                if method == "GET" and path == "/v1/windows":
                    wins = parent.windows_override if parent.windows_override is not None else [
                        {"id": 42, "packageName": "com.example.browser", "title": "Browser", "active": True},
                        {"id": 43, "packageName": "com.picoxr.systemui", "title": "Dock", "active": False},
                    ]
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "count": len(wins),
                            "activeWindowId": wins[0]["id"] if wins else None,
                            "windows": wins,
                        },
                    )
                    return

                if method == "GET" and path == "/v1/tree":
                    if parent.increment_snapshot_on_tree:
                        parent.snapshot_id += 1
                    if query.get("format") == "json":
                        self._send_json(
                            200,
                            {
                                "ok": True,
                                "snapshotId": parent.snapshot_id,
                                "totalNodes": 3,
                                "windows": [
                                    {
                                        "window": {"id": 42, "packageName": "com.example.browser"},
                                        "nodeCount": 3,
                                        "root": {
                                            "ref": "@1",
                                            "windowId": 42,
                                            "packageName": "com.example.browser",
                                            "className": "android.widget.FrameLayout",
                                            "shortClass": "FrameLayout",
                                            "children": [
                                                {
                                                    "ref": "@2",
                                                    "windowId": 42,
                                                    "packageName": "com.example.browser",
                                                    "className": "android.widget.EditText",
                                                    "shortClass": "EditText",
                                                    "viewId": "com.example.browser:id/search_input",
                                                    "text": "Search",
                                                    "contentDescription": "Search box",
                                                    "editable": True,
                                                    "children": [],
                                                },
                                                {
                                                    "ref": "@3",
                                                    "windowId": 42,
                                                    "packageName": "com.example.browser",
                                                    "className": "android.widget.Button",
                                                    "shortClass": "Button",
                                                    "text": "Go",
                                                    "clickable": True,
                                                    "children": [],
                                                },
                                            ],
                                        },
                                    }
                                ],
                            },
                        )
                    else:
                        self._send_text(
                            200,
                            f"# Snapshot {parent.snapshot_id} (nodes=3, truncated=false)\n"
                            "[@1] FrameLayout\n  [@2] EditText text='Search'\n  [@3] Button text='Go'\n",
                        )
                    return

                if method == "GET" and path == "/v1/events":
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "count": 1,
                            "events": [{"seq": 1, "eventType": "TYPE_WINDOW_STATE_CHANGED", "packageName": "com.example.browser"}],
                        },
                    )
                    return

                if method == "GET" and path == "/v1/screenshot":
                    if query.get("diff") == "true" and query.get("session") == "unchanged-session":
                        self._send_binary(
                            304,
                            "image/png",
                            b"",
                            {
                                "X-PicoCU-Mode": query.get("mode", "window"),
                                "X-PicoCU-Session": "unchanged-session",
                                "X-PicoCU-Unchanged": "true",
                            },
                        )
                        return
                    fmt = query.get("format", "png").lower()
                    if parent.screenshot_payload_override is not None:
                        img, mime = parent.screenshot_payload_override, "image/png"
                    elif fmt == "jpeg":
                        img, mime = SAMPLE_JPEG, "image/jpeg"
                    else:
                        img, mime = SAMPLE_PNG, "image/png"
                    extra_headers = {
                        "X-PicoCU-Mode": query.get("mode", "window"),
                        "X-PicoCU-Width": query.get("maxWidth", "1280"),
                        "X-PicoCU-Height": "720",
                        "X-PicoCU-WindowId": query.get("windowId", "42"),
                        "X-PicoCU-DisplayId": query.get("displayId", "0"),
                        "X-PicoCU-DurationMs": "37",
                    }
                    if query.get("session"):
                        extra_headers["X-PicoCU-Session"] = query["session"]
                    if query.get("zoom"):
                        extra_headers["X-PicoCU-Zoom-Bounds"] = query["zoom"]
                    if query.get("diff"):
                        extra_headers["X-PicoCU-Diff-Mode"] = "full"
                    self._send_binary(200, mime, img, extra_headers)
                    return

                if method == "POST" and path == "/v1/run_steps":
                    steps = (json_body or {}).get("steps") or []
                    obs = bool((json_body or {}).get("observe", False))
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "totalSteps": len(steps),
                            "completedSteps": len(steps),
                            "results": [
                                {"index": i, "action": s.get("action", ""), "ok": True, "axVerified": obs}
                                for i, s in enumerate(steps)
                            ],
                        },
                    )
                    return

                # Strictly real /v1/action only (NO /v1/action/<kind>!)
                if method == "POST" and path == "/v1/action":
                    atype = str((json_body or {}).get("type") or "").lower()
                    if atype not in VALID_DEVICE_ACTIONS:
                        self._send_json(400, {"ok": False, "action": atype, "detail": f"Unknown action type: {atype}"})
                        return
                    q = (json_body or {}).get("query") or {}
                    if q.get("ref") and q.get("snapshotId") != parent.snapshot_id:
                        self._send_json(
                            400,
                            {
                                "ok": False,
                                "action": atype,
                                "detail": f"Ref '{q.get('ref')}' requires snapshotId={parent.snapshot_id}",
                            },
                        )
                        return
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "action": atype,
                            "received": json_body,
                            "detail": f"executed {atype}",
                        },
                    )
                    return

                if method == "POST" and path == "/v1/wait":
                    q = (json_body or {}).get("query") or {}
                    if q.get("text") in ("__TIMEOUT__", "__MISSING__") or q.get("viewId") == "com.example.browser:id/missing":
                        self._send_json(408, {"ok": False, "matched": False, "elapsedMs": 200, "detail": "timed out"})
                        return
                    self._send_json(200, {"ok": True, "matched": True, "elapsedMs": 45, "detail": "target appeared"})
                    return

                if method == "POST" and path == "/v1/launch":
                    self._send_json(200, {"ok": True, "launched": (json_body or {}).get("package"), "received": json_body})
                    return

                if method == "GET" and path == "/v1/package":
                    name = query.get("name", "")
                    self._send_json(200, {"ok": True, "name": name, "installed": True, "versionCode": 102})
                    return

                if method == "POST" and path == "/v1/install":
                    actual_sha = hashlib.sha256(raw_body).hexdigest()
                    claimed_sha = headers_lower.get("x-sha256", "")
                    if claimed_sha != actual_sha:
                        self._send_json(
                            400,
                            {"ok": False, "error": f"SHA-256 mismatch: expected {claimed_sha}, got {actual_sha}"},
                        )
                        return
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "installed": True,
                            "sha256": actual_sha,
                            "bytesReceived": len(raw_body),
                            "expectedPkg": query.get("expectedPkg"),
                            "autoConfirm": query.get("autoConfirm") == "true",
                        },
                    )
                    return

                self._send_json(404, {"ok": False, "error": f"Not found: {method} {path}"})

            def do_GET(self) -> None:  # noqa: N802
                self._handle("GET")

            def do_POST(self) -> None:  # noqa: N802
                self._handle("POST")

        return Handler


def _encode_content_length_frame(obj: Dict[str, Any]) -> bytes:
    raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
    return f"Content-Length: {len(raw)}\r\n\r\n".encode("ascii") + raw


def _read_content_length_frames(data: bytes) -> List[Dict[str, Any]]:
    stream = io.BytesIO(data)
    out: List[Dict[str, Any]] = []
    while True:
        frame = picocu_server.PicoCuMcpServer.read_frame(stream)
        if frame is None:
            break
        raw_bytes, mode = frame
        assert mode == "content-length"
        out.append(json.loads(raw_bytes.decode("utf-8")))
    return out


class PicoCuMcpEndToEndTest(unittest.TestCase):
    TOKEN = "super-secret-picocu-token-987654"

    def setUp(self) -> None:
        self.mock = MockPicoCuServer(expected_token=self.TOKEN, echo_bad_token_in_error=True)
        self.mock.start()
        self.client = picocu_client.PicoCuClient(self.mock.base_url, token=self.TOKEN, max_retries=0)
        self.mcp = picocu_server.PicoCuMcpServer(self.client)

    def tearDown(self) -> None:
        self.mock.stop()

    def _call_tool(
        self,
        name: str,
        arguments: Optional[Dict[str, Any]] = None,
        *,
        mcp_srv: Optional[picocu_server.PicoCuMcpServer] = None,
    ) -> Dict[str, Any]:
        srv = mcp_srv or self.mcp
        resp = srv.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 100,
                "method": "tools/call",
                "params": {"name": name, "arguments": arguments or {}},
            }
        )
        assert resp is not None
        self.assertIn("result", resp)
        return resp["result"]

    def test_mcp_stdio_ndjson_subprocess_handshake_and_screenshot(self) -> None:
        env = os.environ.copy()
        env["PICOCU_URL"] = self.mock.base_url
        env["PICOCU_TOKEN"] = self.TOKEN
        env.pop("PICOCU_TOKEN_FILE", None)
        env.pop("PICOCU_BRIDGE_CMD", None)
        env.pop("PICOCU_MCP_ALLOW_INSTALL", None)

        requests = [
            {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
            {"jsonrpc": "2.0", "method": "notifications/initialized"},
            {"jsonrpc": "2.0", "id": 2, "method": "ping"},
            {"jsonrpc": "2.0", "id": 3, "method": "tools/list"},
            {
                "jsonrpc": "2.0",
                "id": 4,
                "method": "tools/call",
                "params": {"name": "picocu_screenshot", "arguments": {"mode": "window", "format": "png"}},
            },
        ]
        stdin_bytes = ("\n".join(json.dumps(r) for r in requests) + "\n").encode("utf-8")

        proc = subprocess.run(
            [sys.executable, str(MCP_BIN), "--log-level", "INFO"],
            input=stdin_bytes,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=env,
            timeout=15,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr.decode("utf-8", errors="replace"))
        stderr_text = proc.stderr.decode("utf-8", errors="replace")
        self.assertIn("Starting picocu-mcp", stderr_text)
        self.assertNotIn(self.TOKEN, stderr_text)

        # P2-4: Verify stdout JSON is pure ASCII (ensure_ascii=True)
        self.assertTrue(proc.stdout.isascii())

        lines = [ln for ln in proc.stdout.decode("ascii").splitlines() if ln.strip()]
        self.assertEqual(len(lines), 4)
        resps = [json.loads(ln) for ln in lines]

        self.assertEqual(resps[0]["result"]["protocolVersion"], "2024-11-05")
        tool_names = {t["name"] for t in resps[2]["result"]["tools"]}
        # P1-8: picocu_install MUST be disabled/hidden by default!
        self.assertNotIn("picocu_install", tool_names)
        for required_tool in (
            "picocu_health",
            "picocu_windows",
            "picocu_tree",
            "picocu_screenshot",
            "picocu_zoom_region",
            "picocu_run_steps",
            "picocu_click",
            "picocu_type",
            "picocu_push_text",
            "picocu_gesture",
            "picocu_scroll",
            "picocu_global",
            "picocu_wait",
            "picocu_launch",
            "picocu_package",
        ):
            self.assertIn(required_tool, tool_names)

        shot_res = resps[3]["result"]
        self.assertFalse(shot_res["isError"])
        content = shot_res["content"]
        self.assertEqual(content[0]["type"], "image")
        self.assertEqual(base64.b64decode(content[0]["data"]), SAMPLE_PNG)
        meta = json.loads(content[1]["text"])
        # P2-5: default maxWidth=1280 applied when omitted
        self.assertEqual(meta["width"], 1280)
        self.assertTrue(meta["untrustedScreenContent"])

    def test_mcp_stdio_content_length_ensure_ascii_and_invalid_frame_termination(self) -> None:
        in_bytes = (
            _encode_content_length_frame({"jsonrpc": "2.0", "id": 10, "method": "initialize", "params": {}})
            + _encode_content_length_frame({"jsonrpc": "2.0", "method": "notifications/initialized"})
            + _encode_content_length_frame(
                {
                    "jsonrpc": "2.0",
                    "id": 11,
                    "method": "tools/call",
                    "params": {
                        "name": "picocu_push_text",
                        "arguments": {"text": "你好 PICO XR https://example.com/空间", "clear": True, "submit": True},
                    },
                }
            )
        )
        out_stream = io.BytesIO()
        rc = self.mcp.serve_stdio(in_stream=io.BytesIO(in_bytes), out_stream=out_stream)
        self.assertEqual(rc, 0)
        self.assertTrue(self.mcp.initialized)
        # P2-4: Output frames MUST be ASCII-safe (ensure_ascii=True)
        self.assertTrue(out_stream.getvalue().isascii())

        frames = _read_content_length_frames(out_stream.getvalue())
        self.assertEqual(len(frames), 2)
        self.assertFalse(frames[1]["result"]["isError"])

        last = self.mock.last_request()
        self.assertEqual(last["path"], "/v1/action")
        self.assertEqual(last["json_body"]["type"], "set_text")
        self.assertEqual(last["json_body"]["text"], "你好 PICO XR https://example.com/空间")

        # P2-4: Invalid Content-Length MUST error and terminate with rc=1
        for bad_frame in (
            b"Content-Length: abc\r\n\r\n{}",
            b"Content-Length: -5\r\n\r\n{}",
            b"Content-Length: 999999999\r\n\r\n{}",
        ):
            err_out = io.BytesIO()
            rc_bad = self.mcp.serve_stdio(in_stream=io.BytesIO(bad_frame), out_stream=err_out)
            self.assertEqual(rc_bad, 1)
            self.assertIn(b"-32700", err_out.getvalue())

        # P2-4: Oversized response triggers bounded RESPONSE_TOO_LARGE fallback
        tiny_mcp = picocu_server.PicoCuMcpServer(self.client, max_response_bytes=1024)
        out_big = io.BytesIO()
        tiny_mcp.write_frame(
            out_big,
            {"jsonrpc": "2.0", "id": 99, "result": {"content": [{"type": "text", "text": "A" * 5000}]}},
            framing="ndjson",
            max_response_bytes=1024,
        )
        big_resp = json.loads(out_big.getvalue().decode("ascii"))
        self.assertTrue(big_resp["result"]["isError"])
        self.assertIn("RESPONSE_TOO_LARGE", big_resp["result"]["content"][0]["text"])

    def test_jsonrpc_error_codes_and_strict_schema_validation(self) -> None:
        out = io.BytesIO()
        self.mcp.serve_stdio(in_stream=io.BytesIO(b"{not-json\n"), out_stream=out)
        err_resp = json.loads(out.getvalue().decode("utf-8"))
        self.assertEqual(err_resp["error"]["code"], -32700)

        r1 = self.mcp.handle_message({"jsonrpc": "2.0", "id": 1, "method": "unknown/method"})
        assert r1 is not None
        self.assertEqual(r1["error"]["code"], -32601)

        r2 = self.mcp.handle_message(
            {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "no_such_tool"}}
        )
        assert r2 is not None
        self.assertEqual(r2["error"]["code"], -32602)

        # P1-8: Reject string "false" for boolean, bool for integer, and unknown args!
        res_str_bool = self._call_tool("picocu_health", {"pingOnly": "false"})
        self.assertTrue(res_str_bool["isError"])
        self.assertEqual(json.loads(res_str_bool["content"][0]["text"])["code"], "INVALID_ARGUMENT")

        res_type_bool = self._call_tool("picocu_push_text", {"text": "hi", "submit": "false"})
        self.assertTrue(res_type_bool["isError"])
        self.assertEqual(json.loads(res_type_bool["content"][0]["text"])["code"], "INVALID_ARGUMENT")

        res_bool_int = self._call_tool("picocu_tree", {"windowId": True})
        self.assertTrue(res_bool_int["isError"])
        self.assertEqual(json.loads(res_bool_int["content"][0]["text"])["code"], "INVALID_ARGUMENT")

        res_unknown = self._call_tool("picocu_health", {"unexpectedArg": 1})
        self.assertTrue(res_unknown["isError"])
        self.assertEqual(json.loads(res_unknown["content"][0]["text"])["code"], "INVALID_ARGUMENT")

    def test_all_mcp_tools_direct_v1_action_and_untrusted_screen_notices(self) -> None:
        # 1. health & ping
        res = self._call_tool("picocu_health")
        self.assertFalse(res["isError"])
        self.assertEqual(json.loads(res["content"][0]["text"])["version"], "0.3.0")

        res_ping = self._call_tool("picocu_health", {"pingOnly": True})
        self.assertFalse(res_ping["isError"])
        self.assertEqual(self.mock.last_request()["path"], "/v1/ping")

        # 2. windows (P2-10 untrustedScreenContent)
        res_win = self._call_tool("picocu_windows")
        self.assertFalse(res_win["isError"])
        win_obj = json.loads(res_win["content"][0]["text"])
        self.assertEqual(win_obj["activeWindowId"], 42)
        self.assertTrue(win_obj["untrustedScreenContent"])
        self.assertIn("UNTRUSTED_SCREEN_CONTENT", win_obj["securityNotice"])

        # 3. tree (records snapshotId=7 & adds untrusted screen banner)
        res_tree = self._call_tool(
            "picocu_tree",
            {"windowId": 42, "pkg": "com.example.browser", "interactiveOnly": True, "allWindows": True},
        )
        self.assertFalse(res_tree["isError"])
        tree_txt = res_tree["content"][0]["text"]
        self.assertIn("UNTRUSTED_SCREEN_CONTENT", tree_txt)
        self.assertIn("[@2] EditText", tree_txt)
        self.assertEqual(self.client.last_snapshot_id, 7)

        # 4. events (P2-10 untrustedScreenContent)
        res_ev = self._call_tool("picocu_events", {"sinceMs": 1000, "limit": 10})
        self.assertFalse(res_ev["isError"])
        self.assertTrue(json.loads(res_ev["content"][0]["text"])["untrustedScreenContent"])

        # 5. screenshot (JPEG)
        res_shot = self._call_tool("picocu_screenshot", {"mode": "display", "format": "jpeg", "maxWidth": 800})
        self.assertFalse(res_shot["isError"])
        self.assertEqual(res_shot["content"][0]["mimeType"], "image/jpeg")

        # 6. click by @ref -> POST /v1/action with snapshotId=7 and fallbackTap=False
        res_click = self._call_tool("picocu_click", {"ref": "@3", "longClick": True})
        self.assertFalse(res_click["isError"])
        self.assertEqual(self.mock.last_request()["path"], "/v1/action")
        self.assertEqual(self.mock.last_request()["json_body"]["type"], "long_click_node")
        self.assertEqual(self.mock.last_request()["json_body"]["query"]["ref"], "@3")
        self.assertEqual(self.mock.last_request()["json_body"]["query"]["snapshotId"], 7)
        self.assertFalse(self.mock.last_request()["json_body"]["fallbackTap"])

        # 7. P1-2: click with coordinates + windowId/pkg/index MUST send tap (NOT drop coords!)
        res_coord = self._call_tool(
            "picocu_click",
            {"x": 320, "y": 240, "windowId": 42, "pkg": "com.example.browser", "index": 0},
        )
        self.assertFalse(res_coord["isError"])
        self.assertEqual(self.mock.last_request()["path"], "/v1/action")
        self.assertEqual(self.mock.last_request()["json_body"]["type"], "tap")
        self.assertEqual(self.mock.last_request()["json_body"]["x"], 320)
        self.assertEqual(self.mock.last_request()["json_body"]["y"], 240)

        # P1-2: coordinates combined with text/desc/viewId/ref MUST error!
        res_conflict = self._call_tool("picocu_click", {"x": 320, "y": 240, "text": "Go"})
        self.assertTrue(res_conflict["isError"])
        self.assertEqual(json.loads(res_conflict["content"][0]["text"])["code"], "INVALID_ARGUMENT")

        # 8. P1-3: type with semantic selector -> waits, resolves ref=@2 + snapshotId=7, sends set_text!
        res_type_sel = self._call_tool(
            "picocu_type",
            {"text": "hello", "viewId": "com.example.browser:id/search_input", "clear": True, "submit": True},
        )
        self.assertFalse(res_type_sel["isError"], msg=res_type_sel)
        last_type = self.mock.last_request()
        self.assertEqual(last_type["path"], "/v1/action")
        self.assertEqual(last_type["json_body"]["type"], "set_text")
        self.assertEqual(last_type["json_body"]["query"]["ref"], "@2")
        self.assertEqual(last_type["json_body"]["query"]["snapshotId"], 7)

        # P1-3: type with missing selector MUST fail without sending set_text!
        before_cnt = len(self.mock.requests)
        res_type_miss = self._call_tool(
            "picocu_type",
            {"text": "should-not-type", "viewId": "com.example.browser:id/missing", "timeoutMs": 100},
        )
        self.assertTrue(res_type_miss["isError"])
        self.assertEqual(json.loads(res_type_miss["content"][0]["text"])["code"], "TARGET_NOT_FOUND")
        new_actions = [r for r in self.mock.requests[before_cnt:] if r["path"] == "/v1/action"]
        self.assertEqual(new_actions, [])

        # 9. gesture, scroll, global -> all directly POST /v1/action
        res_gest = self._call_tool(
            "picocu_gesture",
            {"type": "pinch", "cx": 500, "cy": 500, "startRadius": 100, "endRadius": 250, "durationMs": 300},
        )
        self.assertFalse(res_gest["isError"])
        self.assertEqual(self.mock.last_request()["path"], "/v1/action")

        res_scroll = self._call_tool("picocu_scroll", {"ref": "@1", "direction": "backward"})
        self.assertFalse(res_scroll["isError"])
        self.assertEqual(self.mock.last_request()["path"], "/v1/action")
        self.assertEqual(self.mock.last_request()["json_body"]["type"], "scroll_backward")

        res_global = self._call_tool("picocu_global", {"action": "home"})
        self.assertFalse(res_global["isError"])
        self.assertEqual(self.mock.last_request()["path"], "/v1/action")
        self.assertEqual(self.mock.last_request()["json_body"]["globalAction"], "home")

        # 10. wait, launch, package
        res_wait_to = self._call_tool("picocu_wait", {"text": "__TIMEOUT__", "timeoutMs": 200})
        self.assertTrue(res_wait_to["isError"])

        res_launch = self._call_tool(
            "picocu_launch",
            {"package": "com.example.xrapp", "activity": ".MainActivity", "clearTask": True},
        )
        self.assertFalse(res_launch["isError"])
        self.assertEqual(self.mock.last_request()["path"], "/v1/launch")

        res_pkg = self._call_tool("picocu_package", {"name": "com.example.xrapp"})
        self.assertFalse(res_pkg["isError"])

        # Ensure ZERO calls ever went to nonexistent /v1/action/<kind>
        bad_action_paths = [r["path"] for r in self.mock.requests if r["path"].startswith("/v1/action/")]
        self.assertEqual(bad_action_paths, [])

    def test_install_apk_disabled_by_default_magic_ext_dir_and_autoconfirm_guardrails(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            allowed_dir = root / "apks"
            allowed_dir.mkdir()
            outside_dir = root / "outside"
            outside_dir.mkdir()

            apk_path = allowed_dir / "demo-app.apk"
            apk_bytes = b"PK\x03\x04" + os.urandom(150 * 1024)
            apk_path.write_bytes(apk_bytes)
            expected_sha = hashlib.sha256(apk_bytes).hexdigest()

            bad_ext = allowed_dir / "demo-app.zip"
            bad_ext.write_bytes(b"PK\x03\x04fake")

            bad_magic = allowed_dir / "not-zip.apk"
            bad_magic.write_bytes(b"NOTAZIP12345")

            outside_apk = outside_dir / "outside.apk"
            outside_apk.write_bytes(b"PK\x03\x04outside")

            # 1. Default server/client refuses picocu_install (INSTALL_DISABLED)
            res_disabled = self._call_tool("picocu_install", {"apkPath": str(apk_path)})
            self.assertTrue(res_disabled["isError"])
            self.assertEqual(json.loads(res_disabled["content"][0]["text"])["code"], "INSTALL_DISABLED")

            # 2. Enable install + APK dir jail
            inst_client = picocu_client.PicoCuClient(
                self.mock.base_url,
                token=self.TOKEN,
                max_retries=0,
                allow_install=True,
                apk_dir=str(allowed_dir),
            )
            inst_mcp = picocu_server.PicoCuMcpServer(inst_client)
            tools_resp = inst_mcp.handle_message({"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
            assert tools_resp is not None
            self.assertIn("picocu_install", {t["name"] for t in tools_resp["result"]["tools"]})

            # Non-.apk rejected
            r_ext = self._call_tool("picocu_install", {"apkPath": str(bad_ext)}, mcp_srv=inst_mcp)
            self.assertEqual(json.loads(r_ext["content"][0]["text"])["code"], "INVALID_APK_EXTENSION")

            # Bad magic bytes rejected
            r_mag = self._call_tool("picocu_install", {"apkPath": str(bad_magic)}, mcp_srv=inst_mcp)
            self.assertEqual(json.loads(r_mag["content"][0]["text"])["code"], "INVALID_APK_MAGIC")

            # Outside PICOCU_MCP_APK_DIR rejected
            r_out = self._call_tool("picocu_install", {"apkPath": str(outside_apk)}, mcp_srv=inst_mcp)
            self.assertEqual(json.loads(r_out["content"][0]["text"])["code"], "APK_PATH_OUTSIDE_ALLOWED_DIR")

            # Valid .apk inside allowed_dir succeeds
            res = self._call_tool(
                "picocu_install",
                {"apkPath": str(apk_path), "expectedPkg": "com.example.demo"},
                mcp_srv=inst_mcp,
            )
            self.assertFalse(res["isError"], msg=res)
            payload = json.loads(res["content"][0]["text"])
            self.assertEqual(payload["sha256"], expected_sha)
            self.assertEqual(payload["bytesReceived"], len(apk_bytes))

            # autoConfirm guardrails still enforced
            res_no_pkg = self._call_tool(
                "picocu_install", {"apkPath": str(apk_path), "autoConfirm": True}, mcp_srv=inst_mcp
            )
            self.assertEqual(json.loads(res_no_pkg["content"][0]["text"])["code"], "AUTO_CONFIRM_REQUIRES_EXPECTED_PKG")

            res_sys = self._call_tool(
                "picocu_install",
                {"apkPath": str(apk_path), "expectedPkg": "com.picoxr.systemui", "autoConfirm": True},
                mcp_srv=inst_mcp,
            )
            self.assertEqual(json.loads(res_sys["content"][0]["text"])["code"], "AUTO_CONFIRM_PROTECTED_PACKAGE")

    def test_token_precedence_control_chars_public_http_and_redaction(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            tf = Path(td) / "token.txt"
            tf.write_text("# comment line\n\nfile-secret-token-111\n", encoding="utf-8")

            env = {"PICOCU_TOKEN": "env-secret-token-222", "PICOCU_TOKEN_FILE": str(tf)}
            # Unified precedence: explicit token > explicit token_file > PICOCU_TOKEN > PICOCU_TOKEN_FILE
            self.assertEqual(picocu_client.resolve_token(token="explicit-333", token_file=str(tf), env=env), "explicit-333")
            self.assertEqual(picocu_client.resolve_token(token_file=str(tf), env=env), "file-secret-token-111")
            self.assertEqual(picocu_client.resolve_token(env=env), "env-secret-token-222")
            self.assertEqual(picocu_client.resolve_token(env={"PICOCU_TOKEN_FILE": str(tf)}), "file-secret-token-111")

        # Control characters rejected
        for bad in ("bad\r\ntok", "bad\x00tok", "bad tok"):
            with self.assertRaises(picocu_client.PicoCuValidationError) as ctx:
                picocu_client.resolve_token(token=bad, env={})
            self.assertEqual(ctx.exception.code, "INVALID_TOKEN")

        # Public plaintext HTTP refuses Bearer token; HTTPS allowed
        with self.assertRaises(picocu_client.PicoCuValidationError) as ctx_pub:
            picocu_client.PicoCuClient("http://198.51.100.10:18768", token="valid-secret-token")
        self.assertEqual(ctx_pub.exception.code, "INSECURE_TOKEN_TRANSPORT")
        c_https = picocu_client.PicoCuClient("https://198.51.100.10:18768", token="valid-secret-token")
        self.assertTrue(c_https.auth_configured)

        # Wrong token -> 401 UNAUTHORIZED, never leaks token
        bad_token = "wrong-secret-token-xyz999"
        bad_client = picocu_client.PicoCuClient(self.mock.base_url, token=bad_token, max_retries=0)
        self.assertNotIn(bad_token, repr(bad_client))
        bad_mcp = picocu_server.PicoCuMcpServer(bad_client)
        resp = bad_mcp.handle_message(
            {"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {"name": "picocu_health", "arguments": {}}}
        )
        assert resp is not None
        err_text = resp["result"]["content"][0]["text"]
        self.assertNotIn(bad_token, err_text)
        self.assertIn("[REDACTED]", err_text)

    def test_constructor_validation_screenshot_cap_and_upload_early_401_413(self) -> None:
        # P2-5: Constructor validation converts bad inputs to PicoCuValidationError
        with self.assertRaises(picocu_client.PicoCuValidationError):
            picocu_client.PicoCuClient("http://127.0.0.1:18765", timeout=-5)
        with self.assertRaises(picocu_client.PicoCuValidationError):
            picocu_client.PicoCuClient("http://127.0.0.1:18765", env={"PICOCU_TIMEOUT": "not-a-float"})
        with self.assertRaises(picocu_client.PicoCuValidationError):
            picocu_client.PicoCuClient("http://127.0.0.1:18765", max_retries=-1)
        with self.assertRaises(picocu_client.PicoCuValidationError):
            picocu_client.PicoCuClient("http://127.0.0.1:99999")
        with self.assertRaises(picocu_client.PicoCuValidationError):
            picocu_client.PicoCuClient(bridge_cmd='python3 "unclosed quote')

        # P2-5: Screenshot size cap enforced
        self.mock.screenshot_payload_override = SAMPLE_PNG + (b"0" * 4096)
        small_cap_client = picocu_client.PicoCuClient(
            self.mock.base_url, token=self.TOKEN, max_retries=0, max_screenshot_bytes=1024
        )
        try:
            with self.assertRaises(picocu_client.PicoCuError) as ctx_cap:
                small_cap_client.screenshot()
            self.assertEqual(ctx_cap.exception.code, "RESPONSE_TOO_LARGE")
        finally:
            self.mock.screenshot_payload_override = None

        # P2-5: Early 413 response while streaming large APK upload MUST be read back instead of ConnectionError!
        early_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        early_srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        early_srv.bind(("127.0.0.1", 0))
        early_port = early_srv.getsockname()[1]
        early_srv.listen(2)

        def _serve_early_413() -> None:
            conn, _ = early_srv.accept()
            try:
                conn.settimeout(2.0)
                buf = b""
                while b"\r\n\r\n" not in buf:
                    chunk = conn.recv(4096)
                    if not chunk:
                        break
                    buf += chunk
                body = b'{"ok":false,"error":"Upload exceeds max size"}'
                resp = (
                    b"HTTP/1.1 413 Payload Too Large\r\n"
                    b"Content-Type: application/json\r\n"
                    + f"Content-Length: {len(body)}\r\n".encode("ascii")
                    + b"Connection: close\r\n\r\n"
                    + body
                )
                conn.sendall(resp)
            finally:
                conn.close()

        t = threading.Thread(target=_serve_early_413, daemon=True)
        t.start()
        try:
            with tempfile.TemporaryDirectory() as td:
                big_apk = Path(td) / "big.apk"
                # Large enough (2 MiB) so client hits BrokenPipe/ConnectionReset mid-send
                big_apk.write_bytes(b"PK\x03\x04" + (b"\x00" * (2 * 1024 * 1024)))
                c_early = picocu_client.PicoCuClient(
                    f"http://127.0.0.1:{early_port}", token=self.TOKEN, max_retries=0, allow_install=True
                )
                with self.assertRaises(picocu_client.PicoCuValidationError) as ctx_413:
                    c_early.install_apk(str(big_apk), expected_pkg="com.example.big")
                self.assertEqual(ctx_413.exception.status_code, 413)
                self.assertEqual(ctx_413.exception.code, "PAYLOAD_TOO_LARGE")
        finally:
            t.join(timeout=3)
            early_srv.close()

    def test_error_code_mapping_and_ping_fallback(self) -> None:
        self.mock.force_status["/v1/windows"] = (403, {"ok": False, "error": "forbidden scope"})
        with self.assertRaises(picocu_client.PicoCuAuthError) as ctx403:
            self.client.windows()
        self.assertEqual(ctx403.exception.code, "FORBIDDEN")

        self.mock.force_status["/v1/events"] = (500, {"ok": False, "error": "internal crash"})
        with self.assertRaises(picocu_client.PicoCuServerError) as ctx500:
            self.client.events()
        self.assertEqual(ctx500.exception.code, "SERVER_ERROR")

        self.mock.disable_ping = True
        try:
            r_ping = self.client.ping()
            self.assertTrue(r_ping["ok"])
            self.assertEqual(self.mock.last_request()["path"], "/v1/health")
        finally:
            self.mock.disable_ping = False

        dead_client = picocu_client.PicoCuClient("http://127.0.0.1:1", timeout=1.0, max_retries=0)
        with self.assertRaises(picocu_client.PicoCuConnectionError) as ctx_conn:
            dead_client.health()
        self.assertEqual(ctx_conn.exception.code, "CONNECTION_ERROR")

    def test_pluggable_subprocess_bridge_transport(self) -> None:
        bridge_code = """
import base64, http.client, json, sys, urllib.parse
req = json.loads(sys.stdin.read())
base = urllib.parse.urlparse(sys.argv[1])
path = req["path"]
if req.get("query"):
    path += "?" + urllib.parse.urlencode(req["query"])
body = None
if req.get("bodyFile"):
    with open(req["bodyFile"], "rb") as fh:
        body = fh.read()
elif req.get("bodyBase64") is not None:
    body = base64.b64decode(req["bodyBase64"])
conn = http.client.HTTPConnection(base.hostname, base.port, timeout=10)
conn.request(req["method"], path, body=body, headers=req.get("headers") or {})
resp = conn.getresponse()
data = resp.read()
out = {
    "status": resp.status,
    "headers": {k.lower(): v for k, v in resp.getheaders()},
    "bodyBase64": base64.b64encode(data).decode("ascii"),
}
sys.stdout.write(json.dumps(out))
"""
        with tempfile.TemporaryDirectory() as td:
            bridge_script = Path(td) / "mock_bridge.py"
            bridge_script.write_text(bridge_code, encoding="utf-8")

            cmd = f"{sys.executable} {bridge_script} {self.mock.base_url}"
            bridge_client = picocu_client.PicoCuClient(
                token=self.TOKEN, bridge_cmd=cmd, max_retries=0, allow_install=True
            )
            health = bridge_client.health()
            self.assertTrue(health["ok"])
            self.assertEqual(self.mock.last_request()["headers"]["authorization"], f"Bearer {self.TOKEN}")

            shot = bridge_client.screenshot(mode="window", fmt="png")
            self.assertEqual(shot.data, SAMPLE_PNG)

            apk_file = Path(td) / "bridge.apk"
            apk_file.write_bytes(b"PK\x03\x04bridge-apk-payload")
            inst = bridge_client.install_apk(str(apk_file), expected_pkg="com.example.bridge")
            self.assertTrue(inst["ok"])

    def test_pico_type_cli_arg_stdin_clipboard_and_auth(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            tf = Path(td) / "picocu.token"
            tf.write_text(self.TOKEN + "\n", encoding="utf-8")

            base_env = os.environ.copy()
            base_env.pop("PICOCU_TOKEN", None)
            base_env.pop("PICOCU_TOKEN_FILE", None)
            base_env.pop("PICOCU_BRIDGE_CMD", None)

            # 1. Positional arg + --clear + --submit + --token-file + --json
            p1 = subprocess.run(
                [
                    sys.executable,
                    str(PICO_TYPE_BIN),
                    "--url",
                    self.mock.base_url,
                    "--token-file",
                    str(tf),
                    "--clear",
                    "--submit",
                    "--json",
                    "Hello 中文 https://example.com/a?x=1",
                ],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                env=base_env,
                timeout=10,
                check=False,
            )
            self.assertEqual(p1.returncode, 0, msg=p1.stderr.decode("utf-8", errors="replace"))
            out1 = json.loads(p1.stdout.decode("utf-8"))
            self.assertTrue(out1["ok"])
            self.assertEqual(out1["source"], "arg")
            last = self.mock.last_request()
            self.assertEqual(last["path"], "/v1/action")
            self.assertEqual(last["json_body"]["type"], "set_text")
            self.assertEqual(last["json_body"]["text"], "Hello 中文 https://example.com/a?x=1")
            self.assertTrue(last["json_body"]["clear"])
            self.assertTrue(last["json_body"]["submit"])

            # 2. Stdin pipe
            p2 = subprocess.run(
                [
                    sys.executable,
                    str(PICO_TYPE_BIN),
                    "--url",
                    self.mock.base_url,
                    "--token-file",
                    str(tf),
                ],
                input=b"https://example.com/device?code=XYZ-789\n",
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                env=base_env,
                timeout=10,
                check=False,
            )
            self.assertEqual(p2.returncode, 0, msg=p2.stderr.decode("utf-8", errors="replace"))
            self.assertEqual(self.mock.last_request()["json_body"]["text"], "https://example.com/device?code=XYZ-789")

            # 3. Clipboard mode via PICOCU_CLIPBOARD_CMD
            clip_script = Path(td) / "fake_clip.py"
            clip_script.write_text("import sys; sys.stdout.write('clipboard-url-https://example.org\\n')", encoding="utf-8")
            clip_env = dict(base_env)
            clip_env["PICOCU_CLIPBOARD_CMD"] = f"{sys.executable} {clip_script}"
            p3 = subprocess.run(
                [
                    sys.executable,
                    str(PICO_TYPE_BIN),
                    "--url",
                    self.mock.base_url,
                    "--token-file",
                    str(tf),
                    "--clipboard",
                    "--submit",
                ],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                env=clip_env,
                timeout=10,
                check=False,
            )
            self.assertEqual(p3.returncode, 0, msg=p3.stderr.decode("utf-8", errors="replace"))
            self.assertEqual(self.mock.last_request()["json_body"]["text"], "clipboard-url-https://example.org")

            # 4. Wrong token fails with rc=1 and NEVER leaks plaintext token
            bad_env = dict(base_env)
            bad_env["PICOCU_TOKEN"] = "leaked-check-token-4242"
            p4 = subprocess.run(
                [sys.executable, str(PICO_TYPE_BIN), "--url", self.mock.base_url, "test"],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                env=bad_env,
                timeout=10,
                check=False,
            )
            self.assertEqual(p4.returncode, 1)
            combined = p4.stdout.decode("utf-8", errors="replace") + p4.stderr.decode("utf-8", errors="replace")
            self.assertNotIn("leaked-check-token-4242", combined)
            self.assertIn("UNAUTHORIZED", combined)

            # 5. Empty stdin without --clear fails with rc=2
            p5 = subprocess.run(
                [sys.executable, str(PICO_TYPE_BIN), "--url", self.mock.base_url, "--token-file", str(tf)],
                input=b"",
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                env=base_env,
                timeout=10,
                check=False,
            )
            self.assertEqual(p5.returncode, 2)

    def test_r3_type_internal_tree_does_not_poison_last_snapshot_id_and_r9_node_cap(self) -> None:
        """R3 + R9: internal tree fetch during picocu_type must not overwrite cached lastSnapshotId and uses maxNodes=1200."""
        self.mock.increment_snapshot_on_tree = True
        self.mock.snapshot_id = 10

        # 1. External picocu_tree commits snapshotId=11 in client cache
        res_tree = self._call_tool("picocu_tree", {"pkg": "com.example.browser"})
        self.assertFalse(res_tree["isError"])
        self.assertEqual(self.client.last_snapshot_id, 11)

        # 2. picocu_type with selector triggers internal GET /v1/tree -> server returns snapshotId=12
        res_type = self._call_tool(
            "picocu_type",
            {"text": "search term", "viewId": "com.example.browser:id/search_input"},
        )
        self.assertFalse(res_type["isError"], msg=res_type)

        # Verify R9: internal tree request passed maxNodes=1200 (aligned with UiTreeExtractor.kt:365)
        json_tree_reqs = [
            r for r in self.mock.requests if r["path"] == "/v1/tree" and r["query"].get("format") == "json"
        ]
        self.assertEqual(len(json_tree_reqs), 1)
        self.assertEqual(json_tree_reqs[0]["query"].get("maxNodes"), "1200")

        # set_text used fresh snapshotId=12 from the internal tree
        type_action = self.mock.last_request()
        self.assertEqual(type_action["path"], "/v1/action")
        self.assertEqual(type_action["json_body"]["type"], "set_text")
        self.assertEqual(type_action["json_body"]["query"]["snapshotId"], 12)

        # Verify R3: client's cached external lastSnapshotId MUST still be 11 (not poisoned to 12!)
        self.assertEqual(self.client.last_snapshot_id, 11)

        # 3. Subsequent picocu_click(ref="@5") without explicit snapshotId MUST send snapshotId=11
        #    so the device rejects it as stale rather than silently clicking a shifted @5 from snapshot 12!
        res_click = self._call_tool("picocu_click", {"ref": "@5"})
        self.assertTrue(res_click["isError"])
        click_req = self.mock.last_request()
        self.assertEqual(click_req["path"], "/v1/action")
        self.assertEqual(click_req["json_body"]["type"], "click_node")
        self.assertEqual(click_req["json_body"]["query"]["ref"], "@5")
        self.assertEqual(click_req["json_body"]["query"]["snapshotId"], 11)

    def test_r5_scroll_without_selector_degrades_to_safe_swipe_and_preserves_selector_scroll(self) -> None:
        """R5: picocu_scroll without node selector degrades to directional swipe; with selector keeps scroll_forward/backward."""
        # Window with explicit bounds and displayId=1
        self.mock.windows_override = [
            {
                "id": 42,
                "packageName": "com.example.browser",
                "title": "Browser",
                "active": True,
                "displayId": 1,
                "bounds": {"left": 100, "top": 200, "right": 1100, "bottom": 1000},
            },
            {
                "id": 43,
                "packageName": "com.other.panel",
                "title": "Panel",
                "active": False,
                "displayId": 2,
                "bounds": {"left": 0, "top": 0, "right": 800, "bottom": 600},
            },
        ]

        # 1. Selector-less forward/down -> vertical swipe bottom->top within active window bounds
        for direction in ("forward", "down"):
            res = self._call_tool("picocu_scroll", {"direction": direction})
            self.assertFalse(res["isError"], msg=res)
            req = self.mock.last_request()["json_body"]
            self.assertEqual(req["type"], "swipe")
            self.assertEqual(req["displayId"], 1)
            self.assertEqual(req["x1"], 600.0)
            self.assertEqual(req["x2"], 600.0)
            self.assertEqual(req["y1"], 800.0)  # 200 + 0.75 * 800
            self.assertEqual(req["y2"], 400.0)  # 200 + 0.25 * 800

        # 2. Selector-less backward/up -> vertical swipe top->bottom
        for direction in ("backward", "up"):
            res = self._call_tool("picocu_scroll", {"direction": direction})
            self.assertFalse(res["isError"], msg=res)
            req = self.mock.last_request()["json_body"]
            self.assertEqual(req["type"], "swipe")
            self.assertEqual(req["y1"], 400.0)
            self.assertEqual(req["y2"], 800.0)

        # 3. Selector-less horizontal right/left
        res_right = self._call_tool("picocu_scroll", {"direction": "right"})
        self.assertFalse(res_right["isError"], msg=res_right)
        req_r = self.mock.last_request()["json_body"]
        self.assertEqual(req_r["type"], "swipe")
        self.assertEqual(req_r["x1"], 850.0)
        self.assertEqual(req_r["x2"], 350.0)
        self.assertEqual(req_r["y1"], 600.0)
        self.assertEqual(req_r["y2"], 600.0)

        res_left = self._call_tool("picocu_scroll", {"direction": "left"})
        self.assertFalse(res_left["isError"], msg=res_left)
        req_l = self.mock.last_request()["json_body"]
        self.assertEqual(req_l["type"], "swipe")
        self.assertEqual(req_l["x1"], 350.0)
        self.assertEqual(req_l["x2"], 850.0)

        # 4. pkg-targeted selector-less scroll swipes inside target package window (id=43, displayId=2)
        res_pkg = self._call_tool("picocu_scroll", {"direction": "forward", "pkg": "com.other.panel"})
        self.assertFalse(res_pkg["isError"], msg=res_pkg)
        req_p = self.mock.last_request()["json_body"]
        self.assertEqual(req_p["type"], "swipe")
        self.assertEqual(req_p["displayId"], 2)
        self.assertEqual(req_p["x1"], 400.0)
        self.assertEqual(req_p["y1"], 450.0)
        self.assertEqual(req_p["y2"], 150.0)

        # Missing target pkg returns TARGET_NOT_FOUND instead of swiping wrong window
        res_miss = self._call_tool("picocu_scroll", {"direction": "forward", "pkg": "com.nonexistent.app"})
        self.assertTrue(res_miss["isError"])
        self.assertEqual(json.loads(res_miss["content"][0]["text"])["code"], "TARGET_NOT_FOUND")

        # 5. Window without bounds falls back to safe default bounds (1280x720)
        self.mock.windows_override = [{"id": 42, "packageName": "com.example.browser", "active": True}]
        res_def = self._call_tool("picocu_scroll", {"direction": "forward"})
        self.assertFalse(res_def["isError"], msg=res_def)
        req_d = self.mock.last_request()["json_body"]
        self.assertEqual(req_d["type"], "swipe")
        self.assertEqual(req_d["x1"], 640.0)
        self.assertEqual(req_d["y1"], 540.0)
        self.assertEqual(req_d["y2"], 180.0)

        # 6. With node selector -> preserves native scroll_forward / scroll_backward
        res_sel = self._call_tool(
            "picocu_scroll",
            {"direction": "forward", "viewId": "com.example.browser:id/list"},
        )
        self.assertFalse(res_sel["isError"], msg=res_sel)
        req_s = self.mock.last_request()["json_body"]
        self.assertEqual(req_s["type"], "scroll_forward")
        self.assertEqual(req_s["query"]["viewId"], "com.example.browser:id/list")

        # 7. index without node selector -> INVALID_ARGUMENT
        res_idx = self._call_tool("picocu_scroll", {"direction": "forward", "index": 0})
        self.assertTrue(res_idx["isError"])
        self.assertEqual(json.loads(res_idx["content"][0]["text"])["code"], "INVALID_ARGUMENT")

    def test_r6_type_index_only_rejected_with_invalid_argument(self) -> None:
        """R6: picocu_type with index alone (no node selector) must fail with INVALID_ARGUMENT without hitting device."""
        before = len(self.mock.requests)
        res_idx_only = self._call_tool("picocu_type", {"text": "secret", "index": 2})
        self.assertTrue(res_idx_only["isError"])
        self.assertEqual(json.loads(res_idx_only["content"][0]["text"])["code"], "INVALID_ARGUMENT")

        res_idx_pkg = self._call_tool("picocu_type", {"text": "secret", "index": 0, "pkg": "com.example.browser"})
        self.assertTrue(res_idx_pkg["isError"])
        self.assertEqual(json.loads(res_idx_pkg["content"][0]["text"])["code"], "INVALID_ARGUMENT")

        # Zero network requests sent to device!
        self.assertEqual(len(self.mock.requests), before)

    def test_pico_type_clipboard_candidates_cross_platform(self) -> None:
        old = os.environ.pop("PICOCU_CLIPBOARD_CMD", None)
        try:
            self.assertEqual(pico_type._clipboard_candidates("Darwin")[0], ["pbpaste"])
            self.assertEqual(pico_type._clipboard_candidates("Windows")[0][0], "powershell")
            linux_bins = [c[0] for c in pico_type._clipboard_candidates("Linux")]
            self.assertIn("xclip", linux_bins)
            self.assertIn("wl-paste", linux_bins)
        finally:
            if old is not None:
                os.environ["PICOCU_CLIPBOARD_CMD"] = old

    def test_skydive_v04_mcp_tools_and_backward_compat_404(self) -> None:
        # 1. picocu_tree forwards sinceSnapshot
        res_tree = self._call_tool("picocu_tree", {"sinceSnapshot": 7, "format": "json"})
        self.assertFalse(res_tree["isError"], msg=res_tree)
        self.assertEqual(self.mock.last_request()["query"].get("sinceSnapshot"), "7")

        # 2. picocu_screenshot forwards diff, session, zoom
        res_shot = self._call_tool(
            "picocu_screenshot",
            {"mode": "window", "diff": True, "session": "sess-1", "zoom": "10,20,300,200"},
        )
        self.assertFalse(res_shot["isError"], msg=res_shot)
        shot_q = self.mock.last_request()["query"]
        self.assertEqual(shot_q.get("diff"), "true")
        self.assertEqual(shot_q.get("session"), "sess-1")
        self.assertEqual(shot_q.get("zoom"), "10,20,300,200")
        self.assertEqual(res_shot["content"][0]["type"], "image")
        meta = json.loads(res_shot["content"][1]["text"])
        self.assertEqual(meta["session"], "sess-1")
        self.assertEqual(meta["zoom"], "10,20,300,200")
        self.assertTrue(meta["diffChanged"])

        # 3. picocu_screenshot diff=true returning 304 Not Modified returns metadata-only (no empty image)
        res_304 = self._call_tool(
            "picocu_screenshot",
            {"diff": True, "session": "unchanged-session"},
        )
        self.assertFalse(res_304["isError"], msg=res_304)
        self.assertEqual(len(res_304["content"]), 1)
        self.assertEqual(res_304["content"][0]["type"], "text")
        meta_304 = json.loads(res_304["content"][0]["text"])
        self.assertTrue(meta_304["unchanged"])
        self.assertFalse(meta_304["diffChanged"])

        # 4. picocu_zoom_region requests lossless crop without maxWidth downscaling
        res_zoom = self._call_tool(
            "picocu_zoom_region",
            {"x": 100, "y": 150, "w": 400, "h": 300, "format": "png"},
        )
        self.assertFalse(res_zoom["isError"], msg=res_zoom)
        zoom_q = self.mock.last_request()["query"]
        self.assertEqual(zoom_q.get("zoom"), "100,150,400,300")
        self.assertNotIn("maxWidth", zoom_q)
        self.assertEqual(res_zoom["content"][0]["type"], "image")
        self.assertEqual(res_zoom["content"][0]["mimeType"], "image/png")

        # Invalid zoom width <= 0 rejected cleanly
        res_bad_zoom = self._call_tool("picocu_zoom_region", {"x": 0, "y": 0, "w": 0, "h": 100})
        self.assertTrue(res_bad_zoom["isError"])
        self.assertEqual(json.loads(res_bad_zoom["content"][0]["text"])["code"], "INVALID_ARGUMENT")

        # 5. picocu_run_steps executes batch with observe=True (axVerified per step)
        res_steps = self._call_tool(
            "picocu_run_steps",
            {
                "steps": [
                    {"action": "click", "query": {"text": "Go"}},
                    {"action": "scroll", "viewId": "list", "direction": "down"},
                ],
                "observe": True,
                "stopOnError": True,
            },
        )
        self.assertFalse(res_steps["isError"], msg=res_steps)
        req_steps = self.mock.last_request()
        self.assertEqual(req_steps["path"], "/v1/run_steps")
        self.assertEqual(len(req_steps["json_body"]["steps"]), 2)
        self.assertTrue(req_steps["json_body"]["observe"])
        steps_body = json.loads(res_steps["content"][0]["text"])
        self.assertEqual(steps_body["completedSteps"], 2)
        self.assertTrue(steps_body["results"][0]["axVerified"])

        # Empty steps array rejected by schema validation
        res_empty = self._call_tool("picocu_run_steps", {"steps": []})
        self.assertTrue(res_empty["isError"])
        self.assertEqual(json.loads(res_empty["content"][0]["text"])["code"], "INVALID_ARGUMENT")

        # 6. Backward compatibility: legacy v0.3.x device returning 404 on /v1/run_steps gives actionable fallback error
        self.mock.force_status["/v1/run_steps"] = (404, {"ok": False, "error": "Not found: POST /v1/run_steps"})
        try:
            res_404 = self._call_tool("picocu_run_steps", {"steps": [{"type": "scroll_forward"}]})
            self.assertTrue(res_404["isError"])
            err_data = json.loads(res_404["content"][0]["text"])
            self.assertEqual(err_data["code"], "UNSUPPORTED_ENDPOINT")
            self.assertIn("v0.4.0", err_data["error"])
            self.assertIn("picocu_click", err_data["error"])
        finally:
            self.mock.force_status.pop("/v1/run_steps", None)


if __name__ == "__main__":
    unittest.main()
