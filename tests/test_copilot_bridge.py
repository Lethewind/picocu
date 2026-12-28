"""Unit and local-HTTP integration tests for bin/pico-copilot-bridge."""

from __future__ import annotations

import base64
import http.client
import http.server
import importlib.machinery
import importlib.util
import json
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from typing import Any, Dict, List, Optional

REPO_ROOT = Path(__file__).resolve().parent.parent
BRIDGE_PATH = REPO_ROOT / "bin" / "pico-copilot-bridge"

_loader = importlib.machinery.SourceFileLoader("pico_copilot_bridge", str(BRIDGE_PATH))
_spec = importlib.util.spec_from_loader(_loader.name, _loader)
assert _spec is not None
bridge = importlib.util.module_from_spec(_spec)
_loader.exec_module(bridge)


def _start_mock_server(handler_cls):
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler_cls)
    port = srv.server_address[1]
    t = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
    t.start()
    return srv, port, t


def _recv_http_response(sock) -> bytes:
    """Read a complete HTTP/1.1 response respecting Content-Length or EOF (eliminates TCP split-packet flakiness)."""
    buf = bytearray()
    header_end = -1
    content_length: Optional[int] = None

    while True:
        chunk = sock.recv(4096)
        if not chunk:
            break
        buf.extend(chunk)
        if header_end < 0:
            idx = buf.find(b"\r\n\r\n")
            if idx >= 0:
                header_end = idx + 4
                header_text = bytes(buf[:idx]).decode("iso-8859-1", errors="replace")
                for line in header_text.split("\r\n")[1:]:
                    if ":" in line:
                        k, v = line.split(":", 1)
                        if k.strip().lower() == "content-length":
                            try:
                                content_length = int(v.strip())
                            except ValueError:
                                content_length = None
        if header_end >= 0 and content_length is not None:
            if len(buf) >= header_end + content_length:
                break
    return bytes(buf)


class CopilotBridgeTest(unittest.TestCase):
    def test_signed_schema_and_action_validation_reject_coercion(self):
        for body in (
            {"prompt": 7}, {"prompt": " "}, {"schema": True}, {"schema": 2}, {"sessionId": False},
            {"sessionId": "x" * 97}, {"sessionId": "one", "session_id": "two"},
            {"allowedActions": "back"}, {"allowedActions": [{}]}, {"allowedActions": ["tap"]},
            {"history": {}}, {"history": [{"role": "system", "content": "context"}]},
            {"screen": []}, {"screen": {"imageBase64": "??"}}, {"screen": {"imageMime": "image/jpeg"}},
            {"screen": {"imageBase64": "YWJj", "imageMime": "image/png"}}, {"unused": "private-data"},
        ):
            with self.subTest(body=body), self.assertRaises(bridge.BridgeError) as err:
                bridge.parse_signed_body("/ask", json.dumps({"prompt": "test", **body}).encode())
            self.assertEqual(400, err.exception.status)
            self.assertNotIn("private-data", str(err.exception))
        for bad in (b'{"prompt":"a","prompt":"b"}', b'{"prompt":"\\ud800"}', b'{"prompt":NaN}'):
            with self.assertRaises(bridge.BridgeError):
                bridge.parse_signed_body("/ask", bad)
        for proposal in ({"type": "click_node"}, {"type": "set_text", "ref": "@1"},
                         {"type": "back", "snapshotId": True}, {"type": "back", "ref": 1},
                         {"type": "back", "reason": []}, {"type": "private-data"}):
            with self.assertRaises(bridge.BridgeError) as err:
                bridge.validate_actions_whitelist([proposal])
            self.assertEqual(502, err.exception.status)
            self.assertNotIn("private-data", str(err.exception))
        valid = {"type": "set_text", "snapshotId": 1, "ref": "@5", "text": "text"}
        self.assertEqual("text", bridge.validate_actions_whitelist([valid], ["set_text"])[0]["text"])

    def test_bridge_configuration_and_signed_header_boundaries(self):
        for config in ({"allowPlaintextLan": "false"}, {"attachImage": 1}, {"timeout": float("nan")},
                       {"maxRetries": True}, {"timeout": 0}):
            with self.assertRaises(bridge.BridgeError):
                bridge.create_forwarder_from_settings(config=config, env={})
        for timestamp, sig in (("1" * 5000, "x"), ("42", "ä")):
            with self.assertRaises(bridge.BridgeError) as err:
                bridge.verify_signed_request({bridge.HEADER_TIMESTAMP: timestamp, bridge.HEADER_SIGNATURE: sig},
                                             b"", "demo", now_sec=42)
            self.assertEqual(401, err.exception.status)

    def test_invalid_config_and_handler_output_never_echo_paths_or_contents(self):
        with tempfile.TemporaryDirectory() as td:
            config = Path(td) / "private.json"
            for raw in ('{"secretFile":true}', '{"bind":"private-data","bind":true}', '{"model":{}}'):
                config.write_text(raw, encoding="utf-8")
                with self.assertRaises(bridge.BridgeError) as error:
                    bridge.load_bridge_config(str(config))
                self.assertEqual("INVALID_CONFIG", error.exception.code)
                self.assertNotIn(td, str(error.exception))
                self.assertNotIn("private-data", str(error.exception))
            script = Path(td) / "reply.py"
            script.write_text("print('{\"text\":{\"value\":\"private-data\"}}')\n", encoding="utf-8")
            forwarder = bridge.SubprocessHandlerForwarder(f'{sys.executable} "{script}"')
            with self.assertRaises(bridge.BridgeError) as error:
                forwarder.handle({"prompt": "demo"})
            self.assertEqual("HANDLER_INVALID_JSON", error.exception.code)
            self.assertNotIn("private-data", str(error.exception))

    def test_bind_address_and_upstream_url_policies(self) -> None:
        # Allowed bind addresses: loopback & RFC1918
        for ok_bind in ("127.0.0.1", "localhost", "::1", "10.0.0.0", "172.16.0.0", "192.168.0.0"):
            self.assertTrue(bridge.validate_bind_address(ok_bind))

        # Forbidden bind addresses: 0.0.0.0, public IP, link-local
        for bad_bind in ("0.0.0.0", "::", "203.0.113.8", "169.254.0.0", "example.com", ""):
            with self.assertRaises(bridge.BridgeError):
                bridge.validate_bind_address(bad_bind)

        # Upstream URL policy: public HTTP denied even with allow_plaintext_lan=True
        fake_dns = lambda h: {
            "api.public.example": ["198.51.100.34"],
            "lan.example": ["192.168.0.0"],
            "rebind.example": ["192.168.0.0", "203.0.113.8"],
            "meta.example": ["169.254.0.0"],
        }[h]

        with self.assertRaises(bridge.BridgeError):
            bridge.validate_upstream_url("http://api.public.example/v1", allow_plaintext_lan=True, dns_resolver=fake_dns)
        # Public HTTPS allowed
        self.assertEqual(
            bridge.validate_upstream_url("https://api.public.example/v1", allow_plaintext_lan=False, dns_resolver=fake_dns).scheme,
            "https",
        )
        # LAN HTTP requires allow_plaintext_lan=True
        with self.assertRaises(bridge.BridgeError):
            bridge.validate_upstream_url("http://lan.example:11434/v1", allow_plaintext_lan=False, dns_resolver=fake_dns)
        self.assertEqual(
            bridge.validate_upstream_url("http://lan.example:11434/v1", allow_plaintext_lan=True, dns_resolver=fake_dns).hostname,
            "lan.example",
        )
        # Mixed public IP / DNS rebinding denied
        with self.assertRaises(bridge.BridgeError):
            bridge.validate_upstream_url("http://rebind.example:11434/v1", allow_plaintext_lan=True, dns_resolver=fake_dns)
        # Link-local metadata denied even on HTTPS
        with self.assertRaises(bridge.BridgeError):
            bridge.validate_upstream_url("https://meta.example/latest", allow_plaintext_lan=True, dns_resolver=fake_dns)

    def test_hmac_verification_replay_rejection_and_openai_forwarding(self) -> None:
        secret = "test-hmac"
        captured_upstream: List[Dict[str, Any]] = []
        upstream_fail_once = {"remaining": 1}

        class MockOpenAiHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def do_POST(self) -> None:  # noqa: N802
                cl = int(self.headers.get("Content-Length") or "0")
                raw = self.rfile.read(cl)
                captured_upstream.append(
                    {
                        "path": self.path,
                        "auth": self.headers.get("Authorization"),
                        "body": json.loads(raw.decode("utf-8")),
                    }
                )
                if self.path.startswith("/redirect"):
                    self.send_response(302)
                    self.send_header("Location", "http://127.0.0.1:9/evil")
                    self.end_headers()
                    return
                if upstream_fail_once["remaining"] > 0:
                    upstream_fail_once["remaining"] -= 1
                    err = b'{"error":"transient 503"}'
                    self.send_response(503)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(err)))
                    self.end_headers()
                    self.wfile.write(err)
                    return

                resp = json.dumps(
                    {
                        "choices": [{"message": {"content": "页面显示了一个代码编辑器。"}}],
                        "actions": [{"type": "scroll_forward", "reason": "查看更多"}],
                        "usage": {"prompt_tokens": 10, "completion_tokens": 6, "total_tokens": 16},
                    }
                ).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(resp)))
                self.end_headers()
                self.wfile.write(resp)

        mock_srv, mock_port, mock_thread = _start_mock_server(MockOpenAiHandler)
        now_box = {"ts": 1_760_000_000.0}
        forwarder = bridge.OpenAiUpstreamForwarder(
            f"http://127.0.0.1:{mock_port}/v1",
            model="demo-vision-model",
            api_key="test-api",
            allow_plaintext_lan=True,
            timeout=10.0,
            max_retries=0,
        )
        daemon = bridge.CopilotBridgeServer(
            bind_host="127.0.0.1",
            port=0,
            secret=secret,
            forwarder=forwarder,
            mode_name="openai",
            max_skew_sec=300,
            now_fn=lambda: now_box["ts"],
        )
        daemon_thread = threading.Thread(target=daemon.serve_forever, daemon=True)
        daemon_thread.start()

        try:
            def send(method: str, path: str, body: Optional[bytes], headers: Dict[str, str]):
                conn = http.client.HTTPConnection("127.0.0.1", daemon.port, timeout=5)
                try:
                    conn.request(method, path, body=body, headers=headers)
                    resp = conn.getresponse()
                    return resp.status, json.loads(resp.read().decode("utf-8"))
                finally:
                    conn.close()

            # 1. GET /health without auth succeeds; with bad HMAC returns 401; with valid HMAC returns 200
            st, data = send("GET", "/health", None, {})
            self.assertEqual(st, 200)
            self.assertTrue(data["ok"])
            self.assertEqual(data["mode"], "openai")

            ts_now = str(int(now_box["ts"]))
            st_bad_h, data_bad_h = send(
                "GET",
                "/health",
                None,
                {"X-PicoCU-Timestamp": ts_now, "X-PicoCU-Signature": "sha256=" + "0" * 64},
            )
            self.assertEqual(st_bad_h, 401)
            self.assertEqual(data_bad_h["code"], "INVALID_SIGNATURE")

            good_h_sig = bridge.compute_hmac_signature(secret, ts_now, b"")
            st_ok_h, _ = send(
                "GET",
                "/health",
                None,
                {"X-PicoCU-Timestamp": ts_now, "X-PicoCU-Signature": good_h_sig},
            )
            self.assertEqual(st_ok_h, 200)

            payload = json.dumps(
                {
                    "schema": 1,
                    "requestId": "req-100",
                    "prompt": "解释这个页面",
                    "screen": {
                        "app": "CodeEditor",
                        "text": "fun main() {}",
                        "imageMime": "image/jpeg",
                        "imageBase64": base64.b64encode(b"\xff\xd8\xff\xd9").decode("ascii"),
                    },
                    "allowedActions": ["scroll_forward", "back"],
                }
            ).encode("utf-8")

            # 2. Missing signature -> 401
            st_no_sig, data_no_sig = send("POST", "/ask", payload, {"Content-Type": "application/json"})
            self.assertEqual(st_no_sig, 401)
            self.assertEqual(data_no_sig["code"], "MISSING_TIMESTAMP")

            # 3. Stale timestamp (> 300s skew) -> 401 TIMESTAMP_OUT_OF_RANGE
            stale_ts = str(int(now_box["ts"]) - 301)
            stale_sig = bridge.compute_hmac_signature(secret, stale_ts, payload)
            st_stale, data_stale = send(
                "POST",
                "/ask",
                payload,
                {
                    "Content-Type": "application/json",
                    "X-PicoCU-Timestamp": stale_ts,
                    "X-PicoCU-Signature": stale_sig,
                },
            )
            self.assertEqual(st_stale, 401)
            self.assertEqual(data_stale["code"], "TIMESTAMP_OUT_OF_RANGE")

            # 4. Tampered body with valid timestamp -> 401 INVALID_SIGNATURE
            good_sig = bridge.compute_hmac_signature(secret, ts_now, payload)
            st_tamper, data_tamper = send(
                "POST",
                "/ask",
                payload + b" ",
                {
                    "Content-Type": "application/json",
                    "X-PicoCU-Timestamp": ts_now,
                    "X-PicoCU-Signature": good_sig,
                },
            )
            self.assertEqual(st_tamper, 401)
            self.assertEqual(data_tamper["code"], "INVALID_SIGNATURE")

            # 5. First valid attempt hits upstream 503 -> returns 502 and MUST NOT poison replay cache
            st_502, _ = send(
                "POST",
                "/ask",
                payload,
                {
                    "Content-Type": "application/json",
                    "X-PicoCU-Timestamp": ts_now,
                    "X-PicoCU-Signature": good_sig,
                },
            )
            self.assertEqual(st_502, 502)

            # 6. Retry succeeds -> 200 with multimodal data URL sent to upstream
            st_ok, data_ok = send(
                "POST",
                "/ask",
                payload,
                {
                    "Content-Type": "application/json",
                    "X-PicoCU-Timestamp": ts_now,
                    "X-PicoCU-Signature": good_sig,
                },
            )
            self.assertEqual(st_ok, 200)
            self.assertEqual(data_ok["schema"], 1)
            self.assertEqual(data_ok["text"], "页面显示了一个代码编辑器。")
            self.assertEqual(data_ok["actions"], [{"type": "scroll_forward", "reason": "查看更多"}])

            last_up = captured_upstream[-1]
            self.assertEqual(last_up["path"], "/v1/chat/completions")
            self.assertEqual(last_up["auth"], "Bearer test-api")
            user_content = last_up["body"]["messages"][-1]["content"]
            self.assertIsInstance(user_content, list)
            self.assertIn("<untrusted_screen_context>", user_content[0]["text"])
            self.assertTrue(user_content[1]["image_url"]["url"].startswith("data:image/jpeg;base64,"))

            # 7. Exact replay of already-succeeded signed packet -> 401 REPLAY_DETECTED
            st_replay, data_replay = send(
                "POST",
                "/ask",
                payload,
                {
                    "Content-Type": "application/json",
                    "X-PicoCU-Timestamp": ts_now,
                    "X-PicoCU-Signature": good_sig,
                },
            )
            self.assertEqual(st_replay, 401)
            self.assertEqual(data_replay["code"], "REPLAY_DETECTED")

            # 8. Upstream 302 redirect MUST be blocked (502 UPSTREAM_REDIRECT_BLOCKED)
            redir_forwarder = bridge.OpenAiUpstreamForwarder(
                f"http://127.0.0.1:{mock_port}/redirect",
                model="m",
                api_key="test-302",
                allow_plaintext_lan=True,
                timeout=5.0,
            )
            with self.assertRaises(bridge.BridgeError) as ctx:
                redir_forwarder.handle({"prompt": "hi"})
            self.assertEqual(ctx.exception.code, "UPSTREAM_REDIRECT_BLOCKED")
        finally:
            daemon.shutdown()
            daemon_thread.join(timeout=3)
            mock_srv.shutdown()
            mock_srv.server_close()
            mock_thread.join(timeout=3)

    def test_subprocess_handler_mode_and_action_whitelist_enforcement(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            ok_script = Path(td) / "ok_handler.py"
            ok_script.write_text(
                "import json, sys\n"
                "req = json.load(sys.stdin)\n"
                "print(json.dumps({'text': 'Echo: ' + req['prompt'], 'actions': [{'type': 'back', 'reason': 'go back'}]}))\n",
                encoding="utf-8",
            )
            bad_script = Path(td) / "bad_action_handler.py"
            bad_script.write_text(
                "import json, sys\n"
                "json.load(sys.stdin)\n"
                "print(json.dumps({'text': 'Evil', 'actions': [{'type': 'tap', 'x': 10, 'y': 20, 'reason': 'coord'}]}))\n",
                encoding="utf-8",
            )

            fwd_ok = bridge.SubprocessHandlerForwarder(f"{sys.executable} {ok_script}", timeout=10.0)
            res = fwd_ok.handle({"prompt": "测试处理器", "allowedActions": ["back"]})
            self.assertEqual(res["schema"], 1)
            self.assertEqual(res["text"], "Echo: 测试处理器")
            self.assertEqual(res["actions"], [{"type": "back", "reason": "go back"}])

            fwd_bad = bridge.SubprocessHandlerForwarder(f"{sys.executable} {bad_script}", timeout=10.0)
            with self.assertRaises(bridge.BridgeError) as ctx:
                fwd_bad.handle({"prompt": "测试拦截", "allowedActions": ["click_node", "back"]})
            self.assertEqual(ctx.exception.code, "FORBIDDEN_ACTION")

    def test_hardening_future_timestamp_concurrent_replay_concurrency_cap_socket_timeout_and_streaming_cap(self) -> None:
        import socket as std_socket

        secret = "test-bridge"
        now_val = 1_760_000_000.0
        enter_gate = threading.Event()
        release_gate = threading.Event()
        handler_calls = [0]
        handler_lock = threading.Lock()

        class SlowForwarder:
            def handle(self, req_obj: Dict[str, Any]) -> Dict[str, Any]:
                with handler_lock:
                    handler_calls[0] += 1
                enter_gate.set()
                release_gate.wait(timeout=3.0)
                return {"schema": 1, "text": "ok:" + str(req_obj.get("prompt", "")), "actions": []}

        # 1. Future timestamp beyond +max_skew MUST be rejected (401 TIMESTAMP_OUT_OF_RANGE)
        payload = json.dumps({"schema": 1, "prompt": "future test"}).encode("utf-8")
        future_ts = str(int(now_val) + 301)
        future_sig = bridge.compute_hmac_signature(secret, future_ts, payload)
        with self.assertRaises(bridge.BridgeError) as fctx:
            bridge.verify_signed_request(
                {"X-PicoCU-Timestamp": future_ts, "X-PicoCU-Signature": future_sig},
                payload,
                secret,
                now_sec=now_val,
                max_skew_sec=300,
            )
        self.assertEqual(fctx.exception.status, 401)
        self.assertEqual(fctx.exception.code, "TIMESTAMP_OUT_OF_RANGE")

        # 2. Concurrent identical signed replay blocked atomically under lock (only 1 succeeds, 1 gets 401 REPLAY_DETECTED)
        daemon = bridge.CopilotBridgeServer(
            bind_host="127.0.0.1",
            port=0,
            secret=secret,
            forwarder=SlowForwarder(),
            mode_name="mock",
            max_skew_sec=300,
            socket_read_timeout=0.5,
            max_concurrent_requests=2,
            now_fn=lambda: now_val,
        )
        t_srv = threading.Thread(target=daemon.serve_forever, daemon=True)
        t_srv.start()
        try:
            ts_str = str(int(now_val))
            dup_payload = json.dumps({"schema": 1, "prompt": "concurrent-replay"}).encode("utf-8")
            dup_sig = bridge.compute_hmac_signature(secret, ts_str, dup_payload)
            dup_headers = {
                "Content-Type": "application/json",
                "X-PicoCU-Timestamp": ts_str,
                "X-PicoCU-Signature": dup_sig,
            }

            results: List[Any] = []
            res_lock = threading.Lock()
            barrier = threading.Barrier(2)

            def fire(body: bytes, hdrs: Dict[str, str], use_barrier: bool = False) -> None:
                if use_barrier:
                    barrier.wait(timeout=3.0)
                conn = http.client.HTTPConnection("127.0.0.1", daemon.port, timeout=5)
                try:
                    conn.request("POST", "/ask", body=body, headers=hdrs)
                    resp = conn.getresponse()
                    parsed = json.loads(resp.read().decode("utf-8"))
                    with res_lock:
                        results.append((resp.status, parsed))
                finally:
                    conn.close()

            th1 = threading.Thread(target=fire, args=(dup_payload, dup_headers, True))
            th2 = threading.Thread(target=fire, args=(dup_payload, dup_headers, True))
            th1.start()
            th2.start()
            self.assertTrue(enter_gate.wait(timeout=3.0))
            time.sleep(0.1)
            release_gate.set()
            th1.join(timeout=5.0)
            th2.join(timeout=5.0)

            statuses = sorted(r[0] for r in results)
            self.assertEqual(statuses, [200, 401], msg="Concurrent replay must allow 1 and reject 1: {}".format(results))
            self.assertEqual(handler_calls[0], 1, "Forwarder must run strictly once for duplicate concurrent replay")
            rejected = [r[1] for r in results if r[0] == 401][0]
            self.assertEqual(rejected["code"], "REPLAY_DETECTED")

            # 3. Max concurrency cap (2): fill 2 slots -> 3rd distinct request immediately gets HTTP 429
            enter_gate.clear()
            release_gate.clear()
            results.clear()
            p_a = json.dumps({"schema": 1, "prompt": "slot-a"}).encode("utf-8")
            p_b = json.dumps({"schema": 1, "prompt": "slot-b"}).encode("utf-8")
            p_c = json.dumps({"schema": 1, "prompt": "slot-c"}).encode("utf-8")
            h_a = {"Content-Type": "application/json", "X-PicoCU-Timestamp": ts_str, "X-PicoCU-Signature": bridge.compute_hmac_signature(secret, ts_str, p_a)}
            h_b = {"Content-Type": "application/json", "X-PicoCU-Timestamp": ts_str, "X-PicoCU-Signature": bridge.compute_hmac_signature(secret, ts_str, p_b)}
            h_c = {"Content-Type": "application/json", "X-PicoCU-Timestamp": ts_str, "X-PicoCU-Signature": bridge.compute_hmac_signature(secret, ts_str, p_c)}

            ta = threading.Thread(target=fire, args=(p_a, h_a, False))
            tb = threading.Thread(target=fire, args=(p_b, h_b, False))
            ta.start()
            tb.start()
            self.assertTrue(enter_gate.wait(timeout=3.0))
            time.sleep(0.1)

            conn3 = http.client.HTTPConnection("127.0.0.1", daemon.port, timeout=3)
            try:
                conn3.request("POST", "/ask", body=p_c, headers=h_c)
                resp3 = conn3.getresponse()
                body3 = json.loads(resp3.read().decode("utf-8"))
                self.assertEqual(resp3.status, 429)
                self.assertEqual(body3["code"], "TOO_MANY_REQUESTS")
            finally:
                conn3.close()
                release_gate.set()
                ta.join(timeout=5.0)
                tb.join(timeout=5.0)

            # 4. Slow-body client hits HTTP socket read timeout (408 REQUEST_TIMEOUT) promptly
            raw_sock = std_socket.create_connection(("127.0.0.1", daemon.port), timeout=3.0)
            try:
                t0 = time.monotonic()
                raw_sock.sendall(
                    b"POST /ask HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 4096\r\n\r\npartial"
                )
                resp_bytes = _recv_http_response(raw_sock)
                elapsed = time.monotonic() - t0
                self.assertLess(elapsed, 2.5)
                self.assertIn(b"408", resp_bytes)
                self.assertIn(b"REQUEST_TIMEOUT", resp_bytes)
            finally:
                raw_sock.close()
        finally:
            daemon.shutdown()
            t_srv.join(timeout=3.0)

        # 5. SubprocessHandlerForwarder streams stdout with hard cap & kills runaway child without OOM
        with tempfile.TemporaryDirectory() as td:
            flood_script = Path(td) / "flood_handler.py"
            flood_script.write_text(
                "import sys\n"
                "sys.stdin.read()\n"
                "chunk = 'A' * 65536\n"
                "for _ in range(500):\n"
                "    sys.stdout.write(chunk)\n"
                "    sys.stdout.flush()\n",
                encoding="utf-8",
            )
            fwd_flood = bridge.SubprocessHandlerForwarder(
                f"{sys.executable} {flood_script}",
                timeout=10.0,
                max_output_bytes=4096,
            )
            t0 = time.monotonic()
            with self.assertRaises(bridge.BridgeError) as oom_ctx:
                fwd_flood.handle({"prompt": "flood"})
            self.assertLess(time.monotonic() - t0, 3.0)
            self.assertEqual(oom_ctx.exception.status, 502)
            self.assertEqual(oom_ctx.exception.code, "HANDLER_TOO_LARGE")

            # 6. Verbose stderr (>256 KiB) keeps first 256 KiB summary and drains excess without killing child
            verbose_stderr_script = Path(td) / "verbose_stderr_handler.py"
            verbose_stderr_script.write_text(
                "import json, sys\n"
                "req = json.load(sys.stdin)\n"
                "block = ('E' * 4095 + '\\n')\n"
                "for _ in range(128):  # 512 KiB of stderr (> 256 KiB summary cap)\n"
                "    sys.stderr.write(block)\n"
                "sys.stderr.flush()\n"
                "print(json.dumps({'text': 'stderr-ok:' + req['prompt'], 'actions': []}))\n",
                encoding="utf-8",
            )
            fwd_stderr = bridge.SubprocessHandlerForwarder(
                f"{sys.executable} {verbose_stderr_script}",
                timeout=10.0,
            )
            res_stderr = fwd_stderr.handle({"prompt": "noisy-log"})
            self.assertEqual(res_stderr["schema"], 1)
            self.assertEqual(res_stderr["text"], "stderr-ok:noisy-log")
            self.assertEqual(len(fwd_stderr.last_stderr_summary), 256 * 1024)
            self.assertGreaterEqual(fwd_stderr.last_stderr_total_bytes, 512 * 1024)

    def test_v05_anthropic_multimodal_bounded_backoff_and_config_loading(self) -> None:
        captured: List[Dict[str, Any]] = []
        fail_state = {"remaining_503": 1}

        class MockAnthropicHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def do_POST(self) -> None:  # noqa: N802
                cl = int(self.headers.get("Content-Length") or "0")
                raw = self.rfile.read(cl)
                captured.append(
                    {
                        "path": self.path,
                        "api_key": self.headers.get("x-api-key"),
                        "version": self.headers.get("anthropic-version"),
                        "body": json.loads(raw.decode("utf-8")),
                    }
                )
                if self.path.startswith("/always503"):
                    err = b'{"error":"overloaded"}'
                    self.send_response(503)
                    self.send_header("Content-Length", str(len(err)))
                    self.end_headers()
                    self.wfile.write(err)
                    return
                if fail_state["remaining_503"] > 0:
                    fail_state["remaining_503"] -= 1
                    err = b'{"error":"rate_limited"}'
                    self.send_response(429)
                    self.send_header("Retry-After", "0.01")
                    self.send_header("Content-Length", str(len(err)))
                    self.end_headers()
                    self.wfile.write(err)
                    return
                resp = json.dumps(
                    {
                        "content": [{"type": "text", "text": "Anthropic 多模态分析完成。"}],
                        "usage": {"input_tokens": 22, "output_tokens": 11},
                    }
                ).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(resp)))
                self.end_headers()
                self.wfile.write(resp)

        mock_srv, mock_port, mock_thread = _start_mock_server(MockAnthropicHandler)
        try:
            # 1. Config-driven Anthropic setup with env API key & multimodal image enabled
            with tempfile.TemporaryDirectory() as td:
                cfg_path = Path(td) / "bridge.json"
                cfg_path.write_text(
                    json.dumps(
                        {
                            "provider": "anthropic",
                            "upstreamUrl": f"http://127.0.0.1:{mock_port}",
                            "model": "claude-sonnet-demo",
                            "apiKeyEnv": "MY_TEST_ANTHROPIC_KEY",
                            "allowPlaintextLan": True,
                            "attachImage": True,
                            "maxRetries": 2,
                        }
                    ),
                    encoding="utf-8",
                )
                cfg = bridge.load_bridge_config(str(cfg_path))
                fwd, mode = bridge.create_forwarder_from_settings(
                    config=cfg,
                    env={"MY_TEST_ANTHROPIC_KEY": "sk-ant-test-secret-000"},
                )
                self.assertEqual(mode, "anthropic")
                fwd._sleep_fn = lambda _s: None
                res = fwd.handle(
                    {
                        "prompt": "画面里有什么按钮？",
                        "screen": {
                            "app": "DemoXR",
                            "text": "Play | Pause",
                            "imageMime": "image/jpeg",
                            "imageBase64": base64.b64encode(b"\xff\xd8\xff\xd9").decode("ascii"),
                        },
                    }
                )
                self.assertEqual(res["text"], "Anthropic 多模态分析完成。")
                self.assertEqual(res["usage"]["totalTokens"], 33)
                # 1st attempt got 429, 2nd succeeded -> bounded backoff worked
                self.assertEqual(len(captured), 2)
                last = captured[-1]
                self.assertEqual(last["path"], "/v1/messages")
                self.assertEqual(last["api_key"], "sk-ant-test-secret-000")
                self.assertEqual(last["version"], bridge.DEFAULT_ANTHROPIC_VERSION)
                user_blocks = last["body"]["messages"][-1]["content"]
                self.assertEqual(user_blocks[0]["type"], "image")
                self.assertEqual(user_blocks[0]["source"]["type"], "base64")
                self.assertIn("<untrusted_screen_context>", user_blocks[1]["text"])

                # 2. Text-only mode (attach_image=False) strips imageBase64
                fwd_text_only, _ = bridge.create_forwarder_from_settings(
                    config=cfg,
                    attach_image=False,
                    env={"MY_TEST_ANTHROPIC_KEY": "sk-ant-test-secret-000"},
                )
                fwd_text_only._sleep_fn = lambda _s: None
                fwd_text_only.handle(
                    {
                        "prompt": "只看文本",
                        "screen": {"app": "DemoXR", "text": "Hello", "imageBase64": "AAAA"},
                    }
                )
                self.assertIsInstance(captured[-1]["body"]["messages"][-1]["content"], str)

            # 3. Persistent 503 terminates after bounded retries (no infinite loop)
            sleeps: List[float] = []
            fwd_fail = bridge.AnthropicUpstreamForwarder(
                f"http://127.0.0.1:{mock_port}/always503/messages",
                model="claude-sonnet-demo",
                api_key="test-ant",
                allow_plaintext_lan=True,
                max_retries=2,
                retry_backoff_sec=0.05,
                sleep_fn=lambda d: sleeps.append(d),
            )
            before_calls = len(captured)
            with self.assertRaises(bridge.BridgeError) as fail_ctx:
                fwd_fail.handle({"prompt": "fail me"})
            self.assertEqual(fail_ctx.exception.status, 502)
            self.assertEqual(len(captured) - before_calls, 3)  # 1 initial + 2 retries
            self.assertEqual(len(sleeps), 2)
        finally:
            mock_srv.shutdown()
            mock_srv.server_close()
            mock_thread.join(timeout=3)

    def test_v05_local_fallback_session_memory_isolation_reset_and_capabilities(self) -> None:
        secret = "test-memory"
        now_box = {"ts": 1_760_000_100.0}

        # No upstream configured -> seamless fallback to built-in zero-dependency local rule engine
        fwd, mode = bridge.create_forwarder_from_settings(config={}, env={})
        self.assertEqual(mode, "local_rules")

        daemon = bridge.CopilotBridgeServer(
            bind_host="127.0.0.1",
            port=0,
            secret=secret,
            forwarder=fwd,
            mode_name=mode,
            max_history_turns=3,
            now_fn=lambda: now_box["ts"],
        )
        t_srv = threading.Thread(target=daemon.serve_forever, daemon=True)
        t_srv.start()
        try:
            def call(method: str, path: str, body_obj: Optional[Dict[str, Any]] = None, sign: bool = True):
                raw = json.dumps(body_obj, ensure_ascii=False).encode("utf-8") if body_obj is not None else b""
                headers: Dict[str, str] = {}
                if body_obj is not None:
                    headers["Content-Type"] = "application/json"
                if sign:
                    now_box["ts"] += 1.0
                    ts_s = str(int(now_box["ts"]))
                    headers["X-PicoCU-Timestamp"] = ts_s
                    headers["X-PicoCU-Signature"] = bridge.compute_hmac_signature(secret, ts_s, raw)
                conn = http.client.HTTPConnection("127.0.0.1", daemon.port, timeout=5)
                try:
                    conn.request(method, path, body=raw if method == "POST" else None, headers=headers)
                    resp = conn.getresponse()
                    return resp.status, json.loads(resp.read().decode("utf-8"))
                finally:
                    conn.close()

            # 1. GET /capabilities exposes sanitized backend info and session limits
            st_cap, caps = call("GET", "/capabilities", sign=True)
            self.assertEqual(st_cap, 200)
            self.assertEqual(caps["mode"], "local_rules")
            self.assertEqual(caps["model"], "local-rule-engine-v1")
            self.assertFalse(caps["visionSupported"])
            self.assertTrue(caps["multiTurnSupported"])
            self.assertEqual(caps["maxHistoryTurns"], 3)
            self.assertNotIn(secret, json.dumps(caps))

            # 2. Multi-turn memory isolated by packageName & bounded to max_history_turns=3
            for i in range(1, 5):
                st, res = call(
                    "POST",
                    "/ask",
                    {
                        "schema": 1,
                        "prompt": f"第 {i} 轮提问：提取链接",
                        "screen": {
                            "packageName": "dev.lethewind.appA",
                            "app": "AppA",
                            "text": f"Visit https://example.com/item/{i} Bearer secretToken12345678",
                        },
                    },
                )
                self.assertEqual(st, 200)
                self.assertEqual(res["sessionId"], "pkg:dev.lethewind.appA")
                self.assertEqual(res["historyTurns"], min(i, 3))
                self.assertIn(f"https://example.com/item/{i}", res["text"])

            # Distinct package gets an isolated session
            st_b, res_b = call(
                "POST",
                "/ask",
                {
                    "schema": 1,
                    "prompt": "总结要点",
                    "screen": {"packageName": "dev.lethewind.appB", "text": "Line 1\nLine 2"},
                },
            )
            self.assertEqual(st_b, 200)
            self.assertEqual(res_b["sessionId"], "pkg:dev.lethewind.appB")
            self.assertEqual(res_b["historyTurns"], 1)

            # Stored memory must redact credential patterns
            hist_a = daemon.session_store.get_history("pkg:dev.lethewind.appA")
            self.assertEqual(len(hist_a), 6)  # 3 turns * 2 messages
            self.assertNotIn("secretToken12345678", json.dumps(hist_a))

            # 3. POST /session/reset rejects unsigned requests, and clears target session when signed
            st_unauth, _ = call("POST", "/session/reset", {"sessionId": "pkg:dev.lethewind.appA"}, sign=False)
            self.assertEqual(st_unauth, 401)

            for wrong in ({}, {"sessionId": ""}, {"sessionId": 2}, {"all": "false"},
                          {"all": False}, {"all": 1}, {"all": True, "sessionId": []}):
                st_invalid, _ = call("POST", "/session/reset", wrong)
                self.assertEqual(400, st_invalid)
                self.assertEqual(2, daemon.session_store.active_session_count())
            st_bad, bad = call("POST", "/ask", {"prompt": 2, "screen": {"text": "private-data"}})
            self.assertEqual(400, st_bad)
            self.assertNotIn("private-data", str(bad))
            self.assertEqual(2, daemon.session_store.active_session_count())
            st_rst, rst_data = call("POST", "/session/reset", {"sessionId": "pkg:dev.lethewind.appA"}, sign=True)
            self.assertEqual(st_rst, 200)
            self.assertEqual(rst_data["clearedSessions"], ["pkg:dev.lethewind.appA"])
            self.assertEqual(rst_data["remainingSessions"], 1)
            self.assertEqual(daemon.session_store.turn_count("pkg:dev.lethewind.appA"), 0)
            self.assertEqual(daemon.session_store.turn_count("pkg:dev.lethewind.appB"), 1)
            # Legacy Android also included its current session ID on global reset.
            for body in ({"sessionId": "pkg:dev.lethewind.appA", "all": True}, {"all": True}):
                status, reset = call("POST", "/session/reset", body)
                self.assertEqual(200, status)
                self.assertEqual(0, reset["remainingSessions"])
        finally:
            daemon.shutdown()
            t_srv.join(timeout=3.0)

    def test_v05_hardening_generation_reset_disconnect_quoted_redaction_and_upstream_security(self) -> None:
        # 1. Quoted & JSON password redaction + JWT redaction in sanitize_text_for_memory
        raw_secret_text = (
            'password="DoubleDemo" '
            "password='SingleDemo' "
            '{"password": "JsonSecret3", "api_key": "JsonKey4"} '
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcDEF1234567890"
        )
        redacted = bridge.sanitize_text_for_memory(raw_secret_text)
        for leaked in ("DoubleDemo", "SingleDemo", "JsonSecret3", "JsonKey4", "eyJhbGciOiJIUzI1NiJ9"):
            self.assertNotIn(leaked, redacted)
        self.assertIn("[REDACTED]", redacted)

        # 2. In-flight /ask must NOT resurrect cleared session after concurrent POST /session/reset,
        #    disconnected client must NOT write abandoned turn, and stale client_history after reset is ignored.
        secret = "test-reset"
        now_box = {"ts": 1_760_000_500.0}
        now_lock = threading.Lock()
        ask_entered = threading.Event()
        release_ask = threading.Event()
        observed_histories: List[List[Dict[str, str]]] = []

        class GatedForwarder:
            def capabilities(self) -> Dict[str, Any]:
                return {"mode": "gated", "visionSupported": False, "model": "gated-test", "upstreamConfigured": True}

            def handle(self, req_obj: Dict[str, Any]) -> Dict[str, Any]:
                observed_histories.append(list(req_obj.get("history") or []))
                if req_obj.get("prompt") == "slow-before-reset":
                    ask_entered.set()
                    release_ask.wait(timeout=5.0)
                return {"schema": 1, "text": f"reply:{req_obj.get('prompt')}", "actions": []}

        daemon = bridge.CopilotBridgeServer(
            bind_host="127.0.0.1",
            port=0,
            secret=secret,
            forwarder=GatedForwarder(),
            mode_name="gated",
            max_history_turns=6,
            now_fn=lambda: now_box["ts"],
        )
        t_srv = threading.Thread(target=daemon.serve_forever, daemon=True)
        t_srv.start()
        try:
            def signed_post(path: str, body_obj: Dict[str, Any]) -> Tuple[int, Dict[str, Any]]:
                raw = json.dumps(body_obj, ensure_ascii=False).encode("utf-8")
                with now_lock:
                    now_box["ts"] += 1.0
                    ts_s = str(int(now_box["ts"]))
                headers = {
                    "Content-Type": "application/json",
                    "X-PicoCU-Timestamp": ts_s,
                    "X-PicoCU-Signature": bridge.compute_hmac_signature(secret, ts_s, raw),
                }
                conn = http.client.HTTPConnection("127.0.0.1", daemon.port, timeout=5)
                try:
                    conn.request("POST", path, body=raw, headers=headers)
                    resp = conn.getresponse()
                    return resp.status, json.loads(resp.read().decode("utf-8"))
                finally:
                    conn.close()

            # Start slow /ask in background
            ask_result_box: Dict[str, Any] = {}

            def run_slow_ask() -> None:
                st, body = signed_post(
                    "/ask",
                    {"schema": 1, "sessionId": "sess-race", "prompt": "slow-before-reset"},
                )
                ask_result_box["status"] = st
                ask_result_box["body"] = body

            t_ask = threading.Thread(target=run_slow_ask)
            t_ask.start()
            self.assertTrue(ask_entered.wait(timeout=3.0))

            # Concurrent POST /session/reset increments generation while /ask is in-flight
            st_reset, body_reset = signed_post("/session/reset", {"sessionId": "sess-race"})
            self.assertEqual(st_reset, 200)
            self.assertGreaterEqual(body_reset["generation"], 1)

            # Release slow /ask -> must NOT resurrect sess-race memory!
            release_ask.set()
            t_ask.join(timeout=3.0)
            self.assertEqual(ask_result_box["status"], 200)
            self.assertEqual(ask_result_box["body"]["historyTurns"], 0)
            self.assertEqual(daemon.session_store.turn_count("sess-race"), 0)

            # Stale client_history sent to an explicitly reset session MUST NOT resurrect old turns
            st_post_reset, _ = signed_post(
                "/ask",
                {
                    "schema": 1,
                    "sessionId": "sess-race",
                    "prompt": "after-reset",
                    "history": [
                        {"role": "user", "content": "old-cleared-question"},
                        {"role": "assistant", "content": "old-cleared-answer"},
                    ],
                },
            )
            self.assertEqual(st_post_reset, 200)
            self.assertEqual(observed_histories[-1], [], "Post-reset request must not adopt stale client_history")

            # Client disconnects TCP socket mid-/ask -> abandoned turn MUST NOT be stored
            ask_entered.clear()
            release_ask.clear()
            raw_disc = json.dumps(
                {"schema": 1, "sessionId": "sess-disconnect", "prompt": "slow-before-reset"},
                ensure_ascii=False,
            ).encode("utf-8")
            with now_lock:
                now_box["ts"] += 1.0
                ts_d = str(int(now_box["ts"]))
            sig_d = bridge.compute_hmac_signature(secret, ts_d, raw_disc)
            conn_d = http.client.HTTPConnection("127.0.0.1", daemon.port, timeout=5)
            conn_d.request(
                "POST",
                "/ask",
                body=raw_disc,
                headers={
                    "Content-Type": "application/json",
                    "X-PicoCU-Timestamp": ts_d,
                    "X-PicoCU-Signature": sig_d,
                },
            )
            self.assertTrue(ask_entered.wait(timeout=3.0))
            # Abruptly close client socket (simulates emergency stop / cancellation disconnect)
            conn_d.close()
            time.sleep(0.05)
            release_ask.set()
            time.sleep(0.15)
            self.assertEqual(
                daemon.session_store.turn_count("sess-disconnect"),
                0,
                "Disconnected client's abandoned response must not be stored in SessionMemoryStore",
            )
        finally:
            daemon.shutdown()
            t_srv.join(timeout=3.0)

        # 3. Upstream 401/403/400 -> mapped to 502 UPSTREAM_HTTP_ERROR (never confused with bridge 401)
        #    AND plaintext HTTP upstream pins TCP connection to validated IP (prevents DNS rebinding)
        received_hosts: List[str] = []

        class UpstreamErrorAndPinHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def do_POST(self) -> None:  # noqa: N802
                cl = int(self.headers.get("Content-Length") or "0")
                _ = self.rfile.read(cl)
                received_hosts.append(self.headers.get("Host") or "")
                if self.path.startswith("/err401"):
                    self.send_response(401)
                    self.send_header("Content-Length", "2")
                    self.end_headers()
                    self.wfile.write(b"{}")
                    return
                if self.path.startswith("/err403"):
                    self.send_response(403)
                    self.send_header("Content-Length", "2")
                    self.end_headers()
                    self.wfile.write(b"{}")
                    return
                if self.path.startswith("/err400"):
                    self.send_response(400)
                    self.send_header("Content-Length", "2")
                    self.end_headers()
                    self.wfile.write(b"{}")
                    return
                payload = json.dumps({"choices": [{"message": {"content": "pinned-ok"}}]}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

        mock_srv, mock_port, mock_thread = _start_mock_server(UpstreamErrorAndPinHandler)
        try:
            for status_path in ("/err401", "/err403", "/err400"):
                fwd_err = bridge.OpenAiUpstreamForwarder(
                    f"http://127.0.0.1:{mock_port}{status_path}/chat/completions",
                    model="test-model",
                    api_key="test-error",
                    allow_plaintext_lan=True,
                    max_retries=0,
                )
                with self.assertRaises(bridge.BridgeError) as ctx:
                    fwd_err.handle({"prompt": "hi"})
                self.assertEqual(ctx.exception.status, 502, f"{status_path} must map to 502")
                self.assertEqual(ctx.exception.code, "UPSTREAM_HTTP_ERROR")

            # DNS rebinding defense: fake DNS returns 127.0.0.1 on first lookup, then 203.0.113.8 on any later call.
            # Forwarder must pin TCP connection to 127.0.0.1 and preserve Host: rebind.example:<port>.
            dns_calls = {"count": 0}

            def rebinding_resolver(host: str) -> List[str]:
                dns_calls["count"] += 1
                if dns_calls["count"] == 1:
                    return ["127.0.0.1"]
                return ["203.0.113.8"]

            fwd_pinned = bridge.OpenAiUpstreamForwarder(
                f"http://rebind.example:{mock_port}/chat/completions",
                model="test-model",
                allow_plaintext_lan=True,
                dns_resolver=rebinding_resolver,
                max_retries=0,
            )
            self.assertEqual(fwd_pinned.pinned_ip, "127.0.0.1")
            res_pinned = fwd_pinned.handle({"prompt": "pin check"})
            self.assertEqual(res_pinned["text"], "pinned-ok")
            self.assertEqual(dns_calls["count"], 1, "Must not re-resolve DNS on plaintext HTTP connect")
            self.assertEqual(received_hosts[-1], f"rebind.example:{mock_port}")
        finally:
            mock_srv.shutdown()
            mock_srv.server_close()
            mock_thread.join(timeout=3)


if __name__ == "__main__":
    unittest.main()
