"""Cross-side Kotlin <-> Python v0.4.0 Skydive & Clipboard Outbox contract tests."""

from __future__ import annotations

import importlib.machinery
import importlib.util
import io
import json
import os
import re
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest import mock

REPO_ROOT = Path(__file__).resolve().parents[1]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from mcp.client import PicoCuClient, PicoCuError  # noqa: E402
from mcp.server import PicoCuMcpServer  # noqa: E402
from tests.test_mcp import MockPicoCuServer, SAMPLE_PNG  # noqa: E402


def _load_pico_cu():
    path = REPO_ROOT / "bin" / "pico-cu"
    loader = importlib.machinery.SourceFileLoader("pico_cu_v04_contract", str(path))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    assert spec is not None
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


pico_cu = _load_pico_cu()
SESSION_REGEX = re.compile(r"^[A-Za-z0-9._:-]{1,64}$")


class V04SkydiveAndClipboardContractTest(unittest.TestCase):
    """Validates exact wire-level alignment between Kotlin device endpoints and Python CLI/MCP."""

    def setUp(self) -> None:
        self.mock = MockPicoCuServer(expected_token="contract-token-1234567890")
        self.mock.start()
        self.client = PicoCuClient(
            base_url=self.mock.base_url,
            token="contract-token-1234567890",
            timeout=5.0,
            max_retries=0,
        )
        self.server = PicoCuMcpServer(self.client)

    def tearDown(self) -> None:
        self.mock.stop()

    def _call_mcp(self, name: str, arguments: dict) -> dict:
        resp = self.server.handle_message(
            {
                "jsonrpc": "2.0",
                "id": 1,
                "method": "tools/call",
                "params": {"name": name, "arguments": arguments},
            }
        )
        assert resp is not None
        return resp["result"]

    def test_run_steps_contract_http_200_ok_false_423_403_and_op_normalization(self) -> None:
        # 1. MCP picocu_run_steps normalizes `op` -> `action`, sends `observe` & `sinceSnapshot`
        self.mock.force_status["/v1/run_steps"] = (
            200,
            {
                "ok": True,
                "totalSteps": 2,
                "completedSteps": 2,
                "results": [
                    {"index": 0, "action": "click", "ok": True, "axVerified": True, "axEvidence": "checked false -> true"},
                    {"index": 1, "action": "scroll", "ok": True},
                ],
                "tree": {"ok": True, "snapshotId": 99, "baseSnapshotId": 50, "diffMode": "delta", "unchanged": False, "added": [], "removed": [], "changed": []},
                "durationMs": 42,
            },
        )
        res = self._call_mcp(
            "picocu_run_steps",
            {
                "steps": [
                    {"action": "click", "query": {"text": "Go"}},
                    {"op": "scroll", "viewId": "list", "direction": "down"},
                ],
                "stopOnError": True,
                "observe": True,
                "sinceSnapshot": 50,
            },
        )
        self.assertFalse(res["isError"], msg=res)
        sent = self.mock.last_request()["json_body"]
        self.assertEqual(sent["steps"][0]["action"], "click")
        self.assertEqual(sent["steps"][1]["action"], "scroll")
        self.assertTrue(sent["observe"])
        self.assertEqual(sent["sinceSnapshot"], 50)
        self.assertEqual(self.client.last_snapshot_id, 99)

        # 2. HTTP 200 with ok=false MUST be reported as failure in BOTH MCP and CLI!
        partial_fail_body = {
            "ok": False,
            "totalSteps": 2,
            "completedSteps": 1,
            "failedStep": 1,
            "errorCode": "STALE_REF",
            "error": "steps[1] click failed: Ref '@5' expired",
            "results": [
                {"index": 0, "action": "click", "ok": True},
                {"index": 1, "action": "click", "ok": False, "errorCode": "STALE_REF"},
            ],
            "durationMs": 28,
        }
        self.mock.force_status["/v1/run_steps"] = (200, partial_fail_body)
        mcp_fail = self._call_mcp("picocu_run_steps", {"steps": [{"action": "click", "query": {"text": "A"}}]})
        self.assertTrue(mcp_fail["isError"], "HTTP 200 ok=false must set MCP isError=True")
        parsed_mcp_fail = json.loads(mcp_fail["content"][0]["text"])
        self.assertFalse(parsed_mcp_fail["ok"])
        self.assertEqual(parsed_mcp_fail["completedSteps"], 1)
        self.assertEqual(parsed_mcp_fail["failedStep"], 1)

        with tempfile.TemporaryDirectory() as td:
            steps_file = Path(td) / "steps.json"
            steps_file.write_text(json.dumps([{"action": "click", "query": {"text": "A"}}]), encoding="utf-8")
            t = pico_cu.Transport("pico-lan")
            args = pico_cu.build_parser().parse_args(["--target", "pico-lan", "run-steps", "--file", str(steps_file)])
            with mock.patch.object(t, "http", return_value=(200, {}, json.dumps(partial_fail_body).encode("utf-8"))):
                buf = io.StringIO()
                with redirect_stdout(buf):
                    rc = pico_cu.cmd_run_steps(t, args)
            self.assertEqual(rc, 1, "CLI run-steps must exit 1 on HTTP 200 ok=false")

        # 3. HTTP 423 EMERGENCY_STOPPED & HTTP 403 SENSITIVE_SCREEN_BLOCKED preserve errorCode & ruleId
        self.mock.force_status["/v1/run_steps"] = (
            423,
            {
                "ok": False,
                "totalSteps": 2,
                "completedSteps": 1,
                "failedStep": 1,
                "code": 423,
                "errorCode": "EMERGENCY_STOPPED",
                "error": "Batch aborted by emergency stop",
                "retryable": False,
            },
        )
        mcp_423 = self._call_mcp("picocu_run_steps", {"steps": [{"action": "wait", "durationMs": 10}]})
        self.assertTrue(mcp_423["isError"])
        err_423 = json.loads(mcp_423["content"][0]["text"])
        self.assertEqual(err_423["code"], "EMERGENCY_STOPPED")
        self.assertEqual(err_423["statusCode"], 423)

        self.mock.force_status["/v1/run_steps"] = (
            403,
            {
                "ok": False,
                "totalSteps": 2,
                "completedSteps": 0,
                "failedStep": 0,
                "code": 403,
                "errorCode": "SENSITIVE_SCREEN_BLOCKED",
                "ruleId": "payment.package",
                "error": "Batch aborted: blocked by SensitiveScreenGuard (rule=payment.package)",
                "retryable": False,
            },
        )
        mcp_403 = self._call_mcp("picocu_run_steps", {"steps": [{"action": "click", "query": {"text": "Pay"}}]})
        self.assertTrue(mcp_403["isError"])
        err_403 = json.loads(mcp_403["content"][0]["text"])
        self.assertEqual(err_403["code"], "SENSITIVE_SCREEN_BLOCKED")
        self.assertEqual(err_403["statusCode"], 403)
        self.assertIn("payment.package", err_403["error"])

    def test_tree_diff_contract_fields_match_kotlin_tree_diff_response(self) -> None:
        kotlin_diff_payload = {
            "ok": True,
            "snapshotId": 43,
            "baseSnapshotId": 42,
            "timestampMs": 1760000000000,
            "totalNodes": 4,
            "truncated": False,
            "diffMode": "delta",
            "unchanged": False,
            "nodes": [],
            "added": [{"ref": "@5", "parentRef": "@1", "childRefs": [], "windowId": 42, "text": "New", "bounds": {"left": 0, "top": 0, "right": 10, "bottom": 10}, "center": [5, 5]}],
            "removed": ["@4"],
            "changed": [],
            "windowStates": [],
        }
        self.mock.force_status["/v1/tree"] = (200, kotlin_diff_payload)
        res = self._call_mcp("picocu_tree", {"sinceSnapshot": 42, "format": "json"})
        self.assertFalse(res["isError"])
        parsed = json.loads(res["content"][0]["text"])
        self.assertEqual(parsed["diffMode"], "delta")
        self.assertFalse(parsed["unchanged"])
        self.assertEqual(parsed["snapshotId"], 43)
        self.assertEqual(parsed["baseSnapshotId"], 42)
        self.assertEqual(parsed["removed"], ["@4"])
        self.assertEqual(len(parsed["added"]), 1)
        self.assertEqual(self.client.last_snapshot_id, 43)

    def test_screenshot_diff_auto_session_http200_json_unchanged_and_kotlin_headers(self) -> None:
        # 1. diff=true WITHOUT explicit session auto-generates valid stable session matching Kotlin regex
        res_auto = self._call_mcp("picocu_screenshot", {"diff": True})
        self.assertFalse(res_auto["isError"], msg=res_auto)
        req_q = self.mock.last_request()["query"]
        auto_session = req_q.get("session")
        self.assertIsNotNone(auto_session, "Client must auto-generate session when diff=true omits session")
        self.assertRegex(auto_session, SESSION_REGEX)

        # Repeated call reuses the same stable client session
        self._call_mcp("picocu_screenshot", {"diff": True})
        self.assertEqual(self.mock.last_request()["query"].get("session"), auto_session)

        # 2. Kotlin HTTP 200 JSON unchanged response: MCP emits metadata-only (no corrupt image block!)
        self.mock.force_status["/v1/screenshot"] = (
            200,
            {
                "ok": True,
                "unchanged": True,
                "diffMode": "unchanged",
                "width": 1280,
                "height": 720,
                "format": "none",
            },
        )
        res_200_unchanged = self._call_mcp("picocu_screenshot", {"diff": True, "session": "agent-1"})
        self.assertFalse(res_200_unchanged["isError"], msg=res_200_unchanged)
        self.assertEqual(len(res_200_unchanged["content"]), 1)
        self.assertEqual(res_200_unchanged["content"][0]["type"], "text")
        meta = json.loads(res_200_unchanged["content"][0]["text"])
        self.assertTrue(meta["unchanged"])
        self.assertEqual(meta["diffMode"], "unchanged")
        self.assertFalse(meta["diffChanged"])
        self.assertEqual(meta["width"], 1280)
        self.assertEqual(meta["height"], 720)
        self.mock.force_status.pop("/v1/screenshot", None)

        # 3. CLI shot handles HTTP 200 JSON unchanged WITHOUT writing JSON into out.png AND auto-supplies session
        with tempfile.TemporaryDirectory() as td:
            out_png = Path(td) / "frame.png"
            t = pico_cu.Transport("pico-lan")
            args = pico_cu.build_parser().parse_args(["--target", "pico-lan", "shot", "-o", str(out_png), "--diff"])
            unchanged_json = json.dumps(
                {"ok": True, "unchanged": True, "diffMode": "unchanged", "width": 1280, "height": 720, "format": "none"}
            ).encode("utf-8")
            with mock.patch.object(
                t,
                "http",
                return_value=(200, {"content-type": "application/json; charset=utf-8", "x-picocu-diff-mode": "unchanged"}, unchanged_json),
            ) as m_http:
                buf = io.StringIO()
                with redirect_stdout(buf):
                    rc = pico_cu.cmd_shot(t, args)
            self.assertEqual(rc, 0)
            self.assertFalse(out_png.exists(), "Unchanged 200 JSON response must not create a corrupt PNG file")
            cli_session = m_http.call_args[1]["query"].get("session")
            self.assertIsNotNone(cli_session)
            self.assertRegex(cli_session, SESSION_REGEX)
            cli_meta = json.loads(buf.getvalue())
            self.assertTrue(cli_meta["unchanged"])
            self.assertEqual(cli_meta["diffMode"], "unchanged")

            # 4. CLI & MCP parse real Kotlin headers: X-PicoCU-Diff-Mode, X-PicoCU-Dirty-Bounds, X-PicoCU-Zoom-Bounds, X-PicoCU-Full-Size
            args_roi = pico_cu.build_parser().parse_args(
                ["--target", "pico-lan", "shot", "-o", str(out_png), "--diff", "--session", "cli-1", "--zoom", "10,20,300,200"]
            )
            roi_headers = {
                "content-type": "image/png",
                "x-picocu-mode": "window",
                "x-picocu-width": "64",
                "x-picocu-height": "64",
                "x-picocu-diff-mode": "roi",
                "x-picocu-dirty-bounds": "64,64,64,64",
                "x-picocu-zoom-bounds": "10,20,300,200",
                "x-picocu-full-size": "1280x720",
            }
            with mock.patch.object(t, "http", return_value=(200, roi_headers, SAMPLE_PNG)):
                buf_roi = io.StringIO()
                with redirect_stdout(buf_roi):
                    rc_roi = pico_cu.cmd_shot(t, args_roi)
            self.assertEqual(rc_roi, 0)
            self.assertTrue(out_png.exists())
            roi_meta = json.loads(buf_roi.getvalue())
            self.assertEqual(roi_meta["diffMode"], "roi")
            self.assertEqual(roi_meta["dirtyBounds"], "64,64,64,64")
            self.assertEqual(roi_meta["zoomBounds"], "10,20,300,200")
            self.assertEqual(roi_meta["fullSize"], "1280x720")
            self.assertTrue(roi_meta["diffChanged"])

    def test_clipboard_outbox_contract_handles_423_emergency_stop(self) -> None:
        # 1. HTTP 423 records paused state and backs off/retries instead of exiting 1; resumes cleanly on 200
        t = pico_cu.Transport("pico-lan")
        args = pico_cu.build_parser().parse_args(
            ["--target", "pico-lan", "clipboard", "watch", "--max-polls", "3"]
        )
        err_423 = json.dumps({"ok": False, "code": 423, "errorCode": "EMERGENCY_STOPPED", "error": "Locked"}).encode("utf-8")
        ok_200 = json.dumps(
            {
                "ok": True,
                "instance_id": "inst-a",
                "items": [{"seq": 1, "id": "i1", "kind": "code", "text": "echo ok"}],
                "next": 1,
            }
        ).encode("utf-8")
        ack_200 = json.dumps({"ok": True, "ackedIds": ["i1"], "remaining": 0}).encode("utf-8")

        sleeps = []
        written = []
        responses = [
            (423, {}, err_423),
            (423, {}, err_423),
            (200, {}, ok_200),
            (200, {}, ack_200),
        ]
        with mock.patch.object(t, "http", side_effect=responses):
            buf = io.StringIO()
            rc = pico_cu.cmd_clipboard_watch(
                t,
                args,
                clipboard_writer=lambda text: (written.append(text), "pbcopy")[1],
                stdout_stream=buf,
                sleep_fn=lambda sec: sleeps.append(sec),
                backoff_base_sec=1.0,
                backoff_max_sec=8.0,
            )
        self.assertEqual(rc, 0, "HTTP 423 must pause & retry instead of exiting 1")
        self.assertEqual(sleeps, [1.0, 2.0], "Exponential backoff must run between 423 retries")
        self.assertEqual(written, ["echo ok"])
        lines = [json.loads(line) for line in buf.getvalue().splitlines() if line.strip()]
        self.assertTrue(any(rec.get("paused") is True and rec.get("code") == "EMERGENCY_STOPPED" for rec in lines))
        self.assertTrue(any(rec.get("resumed") is True for rec in lines))

    def test_clipboard_watch_merges_multi_items_and_resets_cursor_on_instance_id_change(self) -> None:
        t = pico_cu.Transport("pico-lan")
        args = pico_cu.build_parser().parse_args(
            ["--target", "pico-lan", "clipboard", "watch", "--max-polls", "3"]
        )
        # Poll 1: two items arrive together -> MUST merge into one clipboard write so item1 is NOT overwritten
        poll1_body = json.dumps(
            {
                "ok": True,
                "instance_id": "inst-old",
                "items": [
                    {"seq": 5, "id": "id-1", "kind": "url", "text": "https://a.example", "host": "a.example"},
                    {"seq": 6, "id": "id-2", "kind": "code", "text": "print(42)"},
                ],
                "next": 6,
            }
        ).encode("utf-8")
        ack1_body = json.dumps({"ok": True, "ackedIds": ["id-1", "id-2"], "remaining": 0}).encode("utf-8")
        # Poll 2: server restarted with new instance_id and empty items (because stale after=6 > new seq=1)
        poll2_body = json.dumps({"ok": True, "instance_id": "inst-new", "items": [], "next": 0}).encode("utf-8")
        # Poll 3: client automatically resets after=0 and receives seq=1 from inst-new!
        poll3_body = json.dumps(
            {
                "ok": True,
                "instance_id": "inst-new",
                "items": [{"seq": 1, "id": "id-new-1", "kind": "code", "text": "after_restart()"}],
                "next": 1,
            }
        ).encode("utf-8")
        ack3_body = json.dumps({"ok": True, "ackedIds": ["id-new-1"], "remaining": 0}).encode("utf-8")

        seen_calls = []
        side_effects = [
            (200, {}, poll1_body),
            (200, {}, ack1_body),
            (200, {}, poll2_body),
            (200, {}, poll3_body),
            (200, {}, ack3_body),
        ]

        def fake_http(method, path, query=None, json_body=None, timeout=30):
            seen_calls.append((method, path, dict(query or {}), json_body))
            return side_effects.pop(0)

        clipboard_writes = []
        buf = io.StringIO()
        with mock.patch.object(t, "http", side_effect=fake_http):
            rc = pico_cu.cmd_clipboard_watch(
                t,
                args,
                clipboard_writer=lambda text: (clipboard_writes.append(text), "pbcopy")[1],
                stdout_stream=buf,
            )
        self.assertEqual(rc, 0)
        # First batch merged cleanly into a SINGLE clipboard write containing both items
        self.assertEqual(clipboard_writes[0], "https://a.example\n\nprint(42)")
        self.assertEqual(seen_calls[1][3]["ids"], ["id-1", "id-2"])
        # Poll 3 MUST have reset after=0 after detecting inst-old -> inst-new
        poll3_query = seen_calls[3][2]
        self.assertEqual(poll3_query["after"], 0)
        self.assertEqual(poll3_query["instance_id"], "inst-new")
        self.assertEqual(clipboard_writes[1], "after_restart()")

    def test_zoom_integer_min_side_16_and_run_steps_default_timeout_at_least_90s(self) -> None:
        # 1. CLI & MCP reject non-integer zoom and sides < 16 or > 4096
        for bad in ("10.5,20,100,100", "10,20.2,100,100", "0,0,15,100", "0,0,100,15", "0,0,4097,100", "-1,0,100,100"):
            with self.assertRaises(pico_cu.PicoCuError, msg="CLI must reject zoom={!r}".format(bad)):
                pico_cu.parse_zoom_region(bad)
            res = self._call_mcp("picocu_screenshot", {"zoom": bad})
            self.assertTrue(res["isError"], msg="MCP screenshot must reject zoom={!r}".format(bad))

        # MCP picocu_zoom_region rejects float and <16 side
        res_float = self._call_mcp("picocu_zoom_region", {"x": 10.5, "y": 20, "w": 100, "h": 100})
        self.assertTrue(res_float["isError"])
        res_small = self._call_mcp("picocu_zoom_region", {"x": 0, "y": 0, "w": 15, "h": 16})
        self.assertTrue(res_small["isError"])

        # Valid minimum boundary 16x16 succeeds on CLI & MCP
        self.assertEqual(pico_cu.parse_zoom_region("0,0,16,16"), "0,0,16,16")
        res_min_ok = self._call_mcp("picocu_zoom_region", {"x": 0, "y": 0, "w": 16, "h": 16})
        self.assertFalse(res_min_ok["isError"], msg=res_min_ok)

        # 2. run_steps host default timeout >= 90s (and scales dynamically for large batches)
        recorded_timeouts = []
        orig_req = self.client._transport.request

        def spy_request(method, path, **kwargs):
            if path == "/v1/run_steps":
                recorded_timeouts.append(kwargs.get("timeout"))
            return orig_req(method, path, **kwargs)

        self.mock.force_status["/v1/run_steps"] = (200, {"ok": True, "totalSteps": 1, "completedSteps": 1, "results": []})
        with mock.patch.object(self.client._transport, "request", side_effect=spy_request):
            self.client.run_steps([{"action": "wait", "durationMs": 10}])
            self.client.run_steps([{"action": "wait", "durationMs": 10}] * 10)
        self.assertGreaterEqual(recorded_timeouts[0], 90.0)
        self.assertGreaterEqual(recorded_timeouts[1], 130.0)

        # CLI run-steps default timeout >= 90s
        with tempfile.TemporaryDirectory() as td:
            steps_file = Path(td) / "steps.json"
            steps_file.write_text(json.dumps([{"action": "wait", "durationMs": 10}]), encoding="utf-8")
            t = pico_cu.Transport("pico-lan")
            args = pico_cu.build_parser().parse_args(["--target", "pico-lan", "run-steps", "--file", str(steps_file)])
            with mock.patch.object(t, "http", return_value=(200, {}, b'{"ok":true}')) as m_http:
                buf = io.StringIO()
                with redirect_stdout(buf):
                    rc = pico_cu.cmd_run_steps(t, args)
            self.assertEqual(rc, 0)
            self.assertGreaterEqual(m_http.call_args[1]["timeout"], 90)


if __name__ == "__main__":
    unittest.main()
