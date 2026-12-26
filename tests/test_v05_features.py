"""End-to-end tests for v0.5 wireless automation primitives:
- POST /v1/wait_stable across CLI (pico-cu wait-stable), MCP (pico_wait_stable), and QA (replayer wait_stable)
- GET/POST /v1/clipboard across CLI (pico-cu clipboard get/set) and MCP (pico_clipboard)
"""

from __future__ import annotations

import contextlib
import http.server
import importlib.machinery
import importlib.util
import io
import json
import threading
import unittest
from pathlib import Path
from typing import Any, Dict, List

from mcp.client import PicoCuClient
from mcp.server import PicoCuMcpServer, UNTRUSTED_SCREEN_NOTICE
from qa.client import PicoClient
from qa.replayer import FlowReplayer

REPO_ROOT = Path(__file__).resolve().parent.parent
CLI_PATH = REPO_ROOT / "bin" / "pico-cu"

_cli_loader = importlib.machinery.SourceFileLoader("pico_cu_v05_cli", str(CLI_PATH))
_cli_spec = importlib.util.spec_from_loader(_cli_loader.name, _cli_loader)
assert _cli_spec is not None
pico_cu = importlib.util.module_from_spec(_cli_spec)
_cli_loader.exec_module(pico_cu)


class _MockV05DeviceHandler(http.server.BaseHTTPRequestHandler):
    token = "v05-test-bearer-token"
    records: List[Dict[str, Any]] = []
    clipboard_state: Dict[str, Any] = {"text": "hello-from-headset", "sensitive": False, "label": "PicoCU"}
    force_wait_stable_timeout = False

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        return

    def _send_json(self, status: int, obj: Dict[str, Any]) -> None:
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _check_auth(self) -> bool:
        auth = self.headers.get("Authorization") or ""
        if auth != f"Bearer {self.token}":
            self._send_json(401, {"ok": False, "error": "Unauthorized"})
            return False
        return True

    def do_GET(self) -> None:  # noqa: N802
        if self.path == "/v1/ping":
            self._send_json(200, {"ok": True, "service": "picocu", "version": "0.5.0", "authRequired": True})
            return
        if not self._check_auth():
            return
        if self.path.startswith("/v1/clipboard"):
            self.records.append({"method": "GET", "path": self.path})
            state = self.clipboard_state
            if state["sensitive"]:
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "hasText": True,
                        "text": "[REDACTED_SENSITIVE]",
                        "originalLength": len(state["text"]),
                        "truncated": False,
                        "redacted": True,
                        "sensitive": True,
                        "label": state["label"],
                    },
                )
            else:
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "hasText": bool(state["text"]),
                        "text": state["text"],
                        "originalLength": len(state["text"]),
                        "truncated": False,
                        "redacted": False,
                        "sensitive": False,
                        "label": state["label"],
                    },
                )
            return
        self._send_json(404, {"ok": False, "error": f"Unknown GET {self.path}"})

    def do_POST(self) -> None:  # noqa: N802
        if not self._check_auth():
            return
        cl = int(self.headers.get("Content-Length") or "0")
        body = json.loads(self.rfile.read(cl).decode("utf-8")) if cl > 0 else {}
        self.records.append({"method": "POST", "path": self.path, "body": body})

        if self.path == "/v1/wait_stable":
            if self.force_wait_stable_timeout:
                self._send_json(
                    408,
                    {
                        "ok": False,
                        "stable": False,
                        "elapsedMs": int(body.get("timeoutMs", 500)),
                        "stableMs": 0,
                        "polls": 6,
                        "treeHash": "deadbeef",
                        "detail": "UI tree did not stabilize",
                        "errorCode": "WAIT_STABLE_TIMEOUT",
                    },
                )
                return
            self._send_json(
                200,
                {
                    "ok": True,
                    "stable": True,
                    "elapsedMs": 420,
                    "stableMs": int(body.get("stableMs", 400)),
                    "polls": 5,
                    "treeHash": "a1b2c3d4e5f6",
                    "snapshotId": 77,
                    "totalNodes": 12,
                    "compactTree": "# Snapshot 77 (nodes=12, truncated=false)\n[@1 TextView text=\"Ready\"]\n",
                    "detail": "UI tree stabilized for 400ms after 5 polls",
                },
            )
            return

        if self.path == "/v1/clipboard":
            self.clipboard_state["text"] = str(body.get("text") or "")
            self.clipboard_state["sensitive"] = bool(body.get("sensitive", False))
            self.clipboard_state["label"] = str(body.get("label") or "PicoCU")
            self._send_json(
                200,
                {
                    "ok": True,
                    "length": len(self.clipboard_state["text"]),
                    "sensitive": self.clipboard_state["sensitive"],
                    "detail": "clipboard updated",
                },
            )
            return

        self._send_json(404, {"ok": False, "error": f"Unknown POST {self.path}"})


class V05WirelessPrimitivesTest(unittest.TestCase):
    def setUp(self) -> None:
        _MockV05DeviceHandler.records = []
        _MockV05DeviceHandler.clipboard_state = {"text": "hello-from-headset", "sensitive": False, "label": "PicoCU"}
        _MockV05DeviceHandler.force_wait_stable_timeout = False
        self.srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _MockV05DeviceHandler)
        self.port = self.srv.server_address[1]
        self.thread = threading.Thread(target=self.srv.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        self.thread.start()
        self.base_url = f"http://127.0.0.1:{self.port}"
        self.token = _MockV05DeviceHandler.token

    def tearDown(self) -> None:
        self.srv.shutdown()
        self.srv.server_close()
        self.thread.join(timeout=3)

    def test_mcp_pico_wait_stable_and_pico_clipboard(self) -> None:
        client = PicoCuClient(base_url=self.base_url, token=self.token)
        server = PicoCuMcpServer(client)

        tools_resp = server.handle_message({"jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {}})
        assert tools_resp is not None
        names = {t["name"] for t in tools_resp["result"]["tools"]}
        self.assertIn("pico_wait_stable", names)
        self.assertIn("pico_clipboard", names)

        # 1. pico_wait_stable success
        ws_resp = server.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 2,
                "method": "tools/call",
                "params": {
                    "name": "pico_wait_stable",
                    "arguments": {"stableMs": 450, "timeoutMs": 3000, "pollMs": 80, "pkg": "dev.lethewind.bilispace"},
                },
            }
        )
        assert ws_resp is not None
        self.assertFalse(ws_resp["result"]["isError"])
        ws_payload = json.loads(ws_resp["result"]["content"][0]["text"])
        self.assertTrue(ws_payload["stable"])
        self.assertEqual(ws_payload["polls"], 5)
        self.assertEqual(ws_payload["treeHash"], "a1b2c3d4e5f6")
        self.assertEqual(ws_payload["securityNotice"], UNTRUSTED_SCREEN_NOTICE)
        self.assertEqual(client._last_snapshot_id, 77)

        # 2. pico_clipboard get -> returns untrusted-annotated clipboard content
        get_resp = server.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": {"name": "pico_clipboard", "arguments": {"action": "get", "maxLength": 1024}},
            }
        )
        assert get_resp is not None
        self.assertFalse(get_resp["result"]["isError"])
        get_payload = json.loads(get_resp["result"]["content"][0]["text"])
        self.assertEqual(get_payload["text"], "hello-from-headset")
        self.assertTrue(get_payload["untrustedScreenContent"])

        # 3. pico_clipboard set with sensitive=true -> masks subsequent get
        set_resp = server.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 4,
                "method": "tools/call",
                "params": {
                    "name": "pico_clipboard",
                    "arguments": {"action": "set", "text": "otp-998877", "sensitive": True, "label": "OTP"},
                },
            }
        )
        assert set_resp is not None
        self.assertFalse(set_resp["result"]["isError"])
        set_payload = json.loads(set_resp["result"]["content"][0]["text"])
        self.assertTrue(set_payload["sensitive"])

        get_after = server.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 5,
                "method": "tools/call",
                "params": {"name": "pico_clipboard", "arguments": {"action": "get"}},
            }
        )
        assert get_after is not None
        after_payload = json.loads(get_after["result"]["content"][0]["text"])
        self.assertEqual(after_payload["text"], "[REDACTED_SENSITIVE]")
        self.assertTrue(after_payload["redacted"])
        self.assertTrue(after_payload["sensitive"])

        # 4. pico_clipboard set without text -> validation error
        bad_set = server.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 6,
                "method": "tools/call",
                "params": {"name": "pico_clipboard", "arguments": {"action": "set"}},
            }
        )
        assert bad_set is not None
        self.assertTrue(bad_set["result"]["isError"])

        # 5. P2-1: MCP pico_clipboard schema MUST NOT expose 'redact' and MUST reject redact=false
        clip_tool = next(t for t in tools_resp["result"]["tools"] if t["name"] == "pico_clipboard")
        self.assertNotIn("redact", clip_tool["inputSchema"]["properties"])
        reject_redact = server.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 7,
                "method": "tools/call",
                "params": {"name": "pico_clipboard", "arguments": {"action": "get", "redact": False}},
            }
        )
        assert reject_redact is not None
        self.assertTrue(reject_redact["result"]["isError"])

    def test_cli_wait_stable_and_clipboard_get_set(self) -> None:
        parser = pico_cu.build_parser()
        t = pico_cu.Transport(
            target="local",
            transport="lan",
            lan_host="127.0.0.1",
            lan_port=self.port,
        )
        # Inject bearer token directly via monkeypatched env
        import os

        old_tok = os.environ.get("PICOCU_TOKEN")
        os.environ["PICOCU_TOKEN"] = self.token
        try:
            # wait-stable
            args_ws = parser.parse_args(["wait-stable", "--stable-ms", "350", "--timeout", "2500", "--poll", "75"])
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = pico_cu.cmd_wait_stable(t, args_ws)
            self.assertEqual(rc, 0)
            ws_out = json.loads(buf.getvalue())
            self.assertTrue(ws_out["stable"])
            self.assertEqual(ws_out["treeHash"], "a1b2c3d4e5f6")

            # clipboard set --sensitive
            args_set = parser.parse_args(["clipboard", "set", "secret-val", "--sensitive", "--label", "Cred"])
            buf_set = io.StringIO()
            with contextlib.redirect_stdout(buf_set):
                rc_set = pico_cu.cmd_clipboard_set(t, args_set)
            self.assertEqual(rc_set, 0)
            set_out = json.loads(buf_set.getvalue())
            self.assertTrue(set_out["sensitive"])

            # clipboard get
            args_get = parser.parse_args(["clipboard", "get", "--max-length", "2048"])
            buf_get = io.StringIO()
            with contextlib.redirect_stdout(buf_get):
                rc_get = pico_cu.cmd_clipboard_get(t, args_get)
            self.assertEqual(rc_get, 0)
            get_out = json.loads(buf_get.getvalue())
            self.assertEqual(get_out["text"], "[REDACTED_SENSITIVE]")
        finally:
            if old_tok is None:
                os.environ.pop("PICOCU_TOKEN", None)
            else:
                os.environ["PICOCU_TOKEN"] = old_tok

    def test_qa_replayer_wait_stable_action(self) -> None:
        qa_client = PicoClient(base_url=self.base_url, token=self.token)
        replayer = FlowReplayer(qa_client, redact_inputs=True)

        flow_ok = {
            "schema_version": 1,
            "name": "wait-stable-smoke",
            "steps": [
                {
                    "id": "ws-1",
                    "action": "wait_stable",
                    "stable_ms": 400,
                    "timeout_ms": 3000,
                    "poll_ms": 100,
                    "include_tree": True,
                }
            ],
        }
        report = replayer.run_flow(flow_ok)
        self.assertEqual(report["summary"]["overallStatus"], "PASS")
        self.assertEqual(report["steps"][0]["status"], "passed")
        self.assertEqual(report["steps"][0]["response"]["treeHash"], "a1b2c3d4e5f6")
        # compactTree is redacted when redact_inputs=True
        self.assertEqual(report["steps"][0]["response"]["compactTree"], "[REDACTED_TREE]")

        # Timeout case with optional=true degrades to skipped
        _MockV05DeviceHandler.force_wait_stable_timeout = True
        flow_timeout = {
            "schema_version": 1,
            "name": "wait-stable-timeout",
            "steps": [
                {
                    "id": "ws-2",
                    "action": "wait_stable",
                    "stable_ms": 400,
                    "timeout_ms": 600,
                    "optional": True,
                }
            ],
        }
        report_to = replayer.run_flow(flow_timeout)
        self.assertEqual(report_to["steps"][0]["status"], "skipped")
        self.assertIn("WAIT_STABLE", str(report_to["steps"][0].get("response", {}).get("errorCode", "")))


if __name__ == "__main__":
    unittest.main()
