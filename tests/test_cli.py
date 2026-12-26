import argparse
import base64
import hashlib
import http.server
import importlib.machinery
import importlib.util
import io
import json
import os
import stat
import subprocess
import tempfile
import threading
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest import mock

CLI_PATH = Path(__file__).resolve().parent.parent / "bin" / "pico-cu"
loader = importlib.machinery.SourceFileLoader("pico_cu_cli", str(CLI_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
pico_cu = importlib.util.module_from_spec(spec)
loader.exec_module(pico_cu)


class PicoCuCliTest(unittest.TestCase):
    def test_extract_marker_and_headers(self):
        sample = (
            "noise\n===PICOCU_START===\n"
            "===HTTP_CODE===200===HTTP_CODE_END===\n"
            "===HDR_B64==="
            + base64.b64encode(b"HTTP/1.1 200 OK\r\nX-PicoCU-Mode: window\r\nX-PicoCU-Width: 2640\r\n").decode()
            + "===HDR_END===\n"
        )
        self.assertEqual(pico_cu._extract_marker(sample, "===HTTP_CODE===", "===HTTP_CODE_END==="), "200")
        hdr_b64 = pico_cu._extract_marker(sample, "===HDR_B64===", "===HDR_END===")
        hdrs = pico_cu._parse_headers(base64.b64decode(hdr_b64))
        self.assertEqual(hdrs["x-picocu-mode"], "window")
        self.assertEqual(hdrs["x-picocu-width"], "2640")

    def test_parser_subcommands_backward_compat_and_v021(self):
        parser = pico_cu.build_parser()
        args = parser.parse_args(["--target", "emulator", "shot", "-o", "/tmp/a.png", "--mode", "window", "--max-width", "1280"])
        self.assertEqual(args.target, "emulator")
        self.assertEqual(args.cmd, "shot")
        self.assertEqual(args.mode, "window")
        self.assertEqual(args.max_width, 1280)

        args2 = parser.parse_args(["type", "中文搜索", "--ref", "@12", "--snapshot-id", "5", "--submit"])
        self.assertEqual(args2.cmd, "type")
        self.assertEqual(args2.value, "中文搜索")
        self.assertEqual(args2.ref, "@12")
        self.assertEqual(args2.snapshot_id, 5)
        self.assertTrue(args2.submit)

        args3 = parser.parse_args(["--target", "pico", "shot", "-o", "/tmp/xr.jpg", "--mode", "pico-xr", "--cleanup"])
        self.assertEqual(args3.mode, "pico-xr")
        self.assertTrue(args3.cleanup)

        args4 = parser.parse_args(["--target", "pico-lan", "install", "/tmp/app.apk", "--expected-pkg", "dev.lethewind.bilispace", "--auto-confirm", "--timeout", "90"])
        self.assertEqual(args4.target, "pico-lan")
        self.assertEqual(args4.cmd, "install")
        self.assertEqual(args4.apk_path, "/tmp/app.apk")
        self.assertEqual(args4.expected_pkg, "dev.lethewind.bilispace")
        self.assertTrue(args4.auto_confirm)
        self.assertEqual(args4.timeout, 90)

        args5 = parser.parse_args(["--target", "pico", "--transport", "lan", "lan-discover", "--timeout", "4.5", "--show-ip"])
        self.assertEqual(args5.transport, "lan")
        self.assertEqual(args5.cmd, "lan-discover")
        self.assertEqual(args5.timeout, 4.5)
        self.assertTrue(args5.show_ip)

        args6 = parser.parse_args(["package", "dev.lethewind.bilispace"])
        self.assertEqual(args6.cmd, "package")
        self.assertEqual(args6.name, "dev.lethewind.bilispace")

        args7 = parser.parse_args(["--target", "pico-lan", "launch", "dev.lethewind.bilispace/.MainActivity", "--clear-task"])
        self.assertEqual(args7.cmd, "launch")
        self.assertEqual(args7.component, "dev.lethewind.bilispace/.MainActivity")
        self.assertTrue(args7.clear_task)

    def test_per_target_token_files_isolate_emulator_from_pico(self):
        with mock.patch.dict(os.environ, {}, clear=False):
            os.environ.pop("PICOCU_TOKEN_FILE", None)
            os.environ.pop("PICOCU_LAN_ENDPOINT_FILE", None)
            t_pico = pico_cu.Transport("pico")
            t_pico_lan = pico_cu.Transport("pico-lan")
            t_emu = pico_cu.Transport("emulator")
            t_local = pico_cu.Transport("local")

            self.assertEqual(t_pico.token_file, t_pico_lan.token_file)
            self.assertNotEqual(t_pico.token_file, t_emu.token_file)
            self.assertNotEqual(t_pico.token_file, t_local.token_file)
            self.assertTrue(t_emu.token_file.name.endswith("emulator.token"))
            self.assertTrue(t_local.token_file.name.endswith("local.token"))

    def test_config_dir_resolution_uses_home_xdg_and_env_override(self):
        with mock.patch.dict(os.environ, {}, clear=False):
            os.environ.pop("PICOCU_CONFIG_DIR", None)
            os.environ.pop("XDG_CONFIG_HOME", None)
            self.assertEqual(pico_cu.resolve_default_config_dir(), Path.home() / ".config" / "picocu")

        with mock.patch.dict(os.environ, {"XDG_CONFIG_HOME": "/tmp/custom-xdg"}, clear=False):
            os.environ.pop("PICOCU_CONFIG_DIR", None)
            self.assertEqual(pico_cu.resolve_default_config_dir(), Path("/tmp/custom-xdg/picocu"))

        with mock.patch.dict(
            os.environ,
            {"XDG_CONFIG_HOME": "/tmp/custom-xdg", "PICOCU_CONFIG_DIR": "/tmp/picocu-override"},
            clear=False,
        ):
            self.assertEqual(pico_cu.resolve_default_config_dir(), Path("/tmp/picocu-override"))

    def test_default_transport_is_direct_local_without_relay(self):
        with mock.patch.dict(os.environ, {}, clear=False):
            os.environ.pop("PICOCU_RELAY_HOST", None)
            t = pico_cu.Transport("pico")
            self.assertFalse(t.uses_relay)
            self.assertIsNone(t.relay_host)

        t_relay = pico_cu.Transport("pico", relay_host="relay-host")
        self.assertTrue(t_relay.uses_relay)
        self.assertEqual(t_relay.relay_host, "relay-host")

        # --target local always stays direct local even when PICOCU_RELAY_HOST is set
        with mock.patch.dict(os.environ, {"PICOCU_RELAY_HOST": "relay-host"}, clear=False):
            t_local = pico_cu.Transport("local")
            self.assertFalse(t_local.uses_relay)

    def test_relay_ps_uses_stdin_never_encoded_command_and_sanitizes_timeout(self):
        secret_tok = "a1b2c3d4e5f60718" * 4
        captured = {}

        def fake_run(cmd, input=None, capture_output=True, timeout=None, check=False):
            captured["cmd"] = cmd
            captured["input"] = input
            return subprocess.CompletedProcess(
                cmd,
                0,
                stdout=b"===PICOCU_START===\n===ADB_STATUS===OK===ADB_STATUS_END===\n",
                stderr=b"",
            )

        with mock.patch.object(subprocess, "run", side_effect=fake_run):
            pico_cu._run_relay_ps(
                "Write-Output '{}'".format(secret_tok),
                relay_host="relay-host",
                timeout=10,
                secrets_to_redact=[secret_tok],
            )

        cmd_joined = " ".join(captured["cmd"])
        self.assertIn("relay-host", captured["cmd"])
        self.assertIn("-Command -", cmd_joined)
        self.assertNotIn("-EncodedCommand", cmd_joined)
        self.assertNotIn(secret_tok, cmd_joined)
        self.assertIsNotNone(captured["input"])

        # TimeoutExpired must raise sanitized SubprocessTimeoutError without leaking cmd or token
        with mock.patch.object(
            subprocess,
            "run",
            side_effect=subprocess.TimeoutExpired(cmd=["ssh", "secret_" + secret_tok], timeout=5),
        ):
            with self.assertRaises(pico_cu.SubprocessTimeoutError) as ctx:
                pico_cu._run_relay_ps(
                    "secret " + secret_tok,
                    relay_host="relay-host",
                    timeout=5,
                    secrets_to_redact=[secret_tok],
                )
            self.assertNotIn(secret_tok, str(ctx.exception))
            self.assertIsNone(ctx.exception.__cause__)

    def test_transport_effective_mode_auto_fallback_and_non_idempotent_post_guard(self):
        self.assertEqual(pico_cu.Transport("pico", transport="auto").effective_mode(), "auto")
        self.assertEqual(pico_cu.Transport("pico", transport="adb").effective_mode(), "adb")
        self.assertEqual(pico_cu.Transport("pico", transport="lan").effective_mode(), "lan")
        self.assertEqual(pico_cu.Transport("pico-lan", transport="auto").effective_mode(), "lan")
        self.assertEqual(pico_cu.Transport("emulator", transport="auto").effective_mode(), "adb")
        self.assertEqual(pico_cu.Transport("local", transport="auto").effective_mode(), "adb")

        # Auto fallback when local ADB detects no device
        t = pico_cu.Transport("pico", transport="auto")
        no_dev_local = subprocess.CompletedProcess(
            ["adb", "devices", "-l"],
            0,
            stdout=b"List of devices attached\n\n",
            stderr=b"",
        )
        with mock.patch.object(t, "_resolve_adb_token", return_value="a" * 64), \
             mock.patch.object(subprocess, "run", return_value=no_dev_local), \
             mock.patch.object(t, "_http_lan", return_value=(200, {}, b'{"ok":true,"via":"lan"}')) as m_lan:
            st, _, body = t.http("GET", "/v1/health")
            self.assertEqual(st, 200)
            self.assertIn(b'"via":"lan"', body)
            m_lan.assert_called_once()

        # Auto fallback when optional relay ADB reports structured NO_DEVICE exit code
        t_rel = pico_cu.Transport("pico", transport="auto", relay_host="relay-host")
        no_dev_proc = subprocess.CompletedProcess(
            ["ssh"],
            pico_cu.EXIT_ADB_NO_DEVICE,
            stdout=b"===PICOCU_START===\n===ADB_STATUS===NO_DEVICE===ADB_STATUS_END===\n",
            stderr=b"",
        )
        with mock.patch.object(t_rel, "_resolve_adb_token", return_value="a" * 64), \
             mock.patch.object(subprocess, "run", return_value=no_dev_proc), \
             mock.patch.object(t_rel, "_http_lan", return_value=(200, {}, b'{"ok":true,"via":"lan-relay"}')) as m_lan_rel:
            st_r, _, body_r = t_rel.http("GET", "/v1/health")
            self.assertEqual(st_r, 200)
            self.assertIn(b"lan-relay", body_r)
            m_lan_rel.assert_called_once()

        # Auto fallback when ADB GET times out
        with mock.patch.object(t_rel, "_resolve_adb_token", return_value="a" * 64), \
             mock.patch.object(subprocess, "run", side_effect=subprocess.TimeoutExpired(cmd=["ssh"], timeout=5)), \
             mock.patch.object(t_rel, "_http_lan", return_value=(200, {}, b'{"ok":true,"via":"lan-after-timeout"}')) as m_lan_to:
            st_to, _, body_to = t_rel.http("GET", "/v1/health")
            self.assertEqual(st_to, 200)
            self.assertIn(b"lan-after-timeout", body_to)
            m_lan_to.assert_called_once()

        # Explicit --transport adb must NOT fall back to LAN
        t_adb = pico_cu.Transport("pico", transport="adb")
        with mock.patch.object(t_adb, "_http_adb", side_effect=pico_cu.AdbUnavailableError("NO_DEVICE")), \
             mock.patch.object(t_adb, "_http_lan") as m_lan2:
            with self.assertRaises(pico_cu.AdbUnavailableError):
                t_adb.http("GET", "/v1/health")
            m_lan2.assert_not_called()

        # _http_lan retries stale cached endpoint ONLY for GET, NEVER for POST
        with tempfile.TemporaryDirectory() as td:
            tok_file = Path(td) / "picocu.token"
            ep_file = Path(td) / ".last_lan_endpoint"
            pico_cu._write_secret_file(tok_file, "d" * 64)
            pico_cu.save_lan_endpoint(ep_file, {"host": "192.0.2.99", "port": 18768})
            t_lan = pico_cu.Transport("pico-lan", token_file=tok_file, endpoint_file=ep_file)

            with mock.patch.object(
                t_lan,
                "_http_lan_once",
                side_effect=[pico_cu.PicoCuError("dead cached ip"), (200, {}, b'{"ok":true}')],
            ) as m_once, mock.patch.object(
                t_lan, "resolve_lan_endpoint", side_effect=[("192.0.2.99", 18768), ("192.0.2.100", 18768)]
            ) as m_res:
                st_get, _, _ = t_lan._http_lan("GET", "/v1/health")
                self.assertEqual(st_get, 200)
                self.assertEqual(m_once.call_count, 2)
                self.assertEqual(m_res.call_count, 2)

            # POST must NEVER retry after _http_lan_once fails
            with mock.patch.object(
                t_lan, "_http_lan_once", side_effect=pico_cu.PicoCuError("timed out after sending POST")
            ) as m_once_post, mock.patch.object(
                t_lan, "resolve_lan_endpoint", return_value=("192.0.2.99", 18768)
            ) as m_res_post:
                with self.assertRaises(pico_cu.PicoCuError):
                    t_lan._http_lan("POST", "/v1/action", json_body={"type": "tap", "x": 10, "y": 20})
                self.assertEqual(m_once_post.call_count, 1)
                self.assertEqual(m_res_post.call_count, 1)

    def test_discovery_v2_hmac_verification_port_range_and_redaction(self):
        token = "0123456789abcdef" * 4
        nonce = "aabbccddeeff00112233445566778899"
        good_ip = "192.0.2.22"
        good_hmac = pico_cu.compute_discovery_hmac(token, nonce, 18768, good_ip)
        bad_hmac = pico_cu.compute_discovery_hmac("f" * 64, nonce, 18768, "192.0.2.66")

        raw = [
            # Spoofed device with wrong HMAC -> MUST be dropped
            {
                "host": "192.0.2.66",
                "payload": json.dumps({
                    "ok": True,
                    "service": "picocu",
                    "version": "0.3.0",
                    "port": 18768,
                    "model": "FAKE",
                    "sdkInt": 34,
                    "serviceConnected": True,
                    "deviceIp": "192.0.2.66",
                    "challengeEcho": nonce,
                    "hmac": bad_hmac,
                }),
            },
            # Relayed/forwarded genuine packet from a DIFFERENT source IP -> MUST be dropped!
            {
                "host": "192.0.2.99",
                "payload": json.dumps({
                    "ok": True,
                    "service": "picocu",
                    "version": "0.3.0",
                    "port": 18768,
                    "model": "RELAYED",
                    "sdkInt": 34,
                    "serviceConnected": True,
                    "deviceIp": good_ip,
                    "challengeEcho": nonce,
                    "hmac": good_hmac,
                }),
            },
            # Attacker overwrote deviceIp to its own IP while reusing genuine HMAC -> MUST be dropped!
            {
                "host": "192.0.2.98",
                "payload": json.dumps({
                    "ok": True,
                    "service": "picocu",
                    "version": "0.3.0",
                    "port": 18768,
                    "model": "TAMPERED_IP",
                    "sdkInt": 34,
                    "serviceConnected": True,
                    "deviceIp": "192.0.2.98",
                    "challengeEcho": nonce,
                    "hmac": good_hmac,
                }),
            },
            # Invalid port out of range -> MUST be dropped
            {
                "host": "192.0.2.67",
                "payload": json.dumps({
                    "ok": True,
                    "service": "picocu",
                    "version": "0.3.0",
                    "port": 70000,
                    "model": "BADPORT",
                    "sdkInt": 34,
                    "serviceConnected": True,
                    "deviceIp": "192.0.2.67",
                    "challengeEcho": nonce,
                    "hmac": pico_cu.compute_discovery_hmac(token, nonce, 70000, "192.0.2.67"),
                }),
            },
            # Wrong nonce echo -> MUST be dropped
            {
                "host": "192.0.2.68",
                "payload": json.dumps({
                    "ok": True,
                    "service": "picocu",
                    "version": "0.3.0",
                    "port": 18768,
                    "model": "REPLAY",
                    "sdkInt": 34,
                    "serviceConnected": True,
                    "deviceIp": "192.0.2.68",
                    "challengeEcho": "00000000000000000000000000000000",
                    "hmac": pico_cu.compute_discovery_hmac(token, nonce, 18768, "192.0.2.68"),
                }),
            },
            # Legitimate authenticated device
            {
                "host": good_ip,
                "payload": json.dumps({
                    "ok": True,
                    "service": "picocu",
                    "version": "0.3.0",
                    "port": 18768,
                    "model": "PICO XR",
                    "sdkInt": 34,
                    "serviceConnected": True,
                    "deviceIp": good_ip,
                    "challengeEcho": nonce,
                    "hmac": good_hmac,
                }),
            },
        ]
        devices = pico_cu.parse_discovery_entries(raw, expected_nonce=nonce, token=token)
        self.assertEqual(len(devices), 1)
        self.assertEqual(devices[0]["host"], "192.0.2.22")
        self.assertTrue(devices[0]["authenticated"])
        self.assertEqual(devices[0]["hostMasked"], "192.0.*.*")

        redacted = pico_cu.redact_device_for_output(devices[0], show_ip=False)
        self.assertNotIn("host", redacted)
        self.assertEqual(redacted["hostMasked"], "192.0.*.*")

        shown = pico_cu.redact_device_for_output(devices[0], show_ip=True)
        self.assertEqual(shown["host"], "192.0.2.22")

        with tempfile.TemporaryDirectory() as td:
            ep_file = Path(td) / ".last_lan_endpoint"
            pico_cu.save_lan_endpoint(ep_file, devices[0])
            mode = stat.S_IMODE(os.stat(str(ep_file)).st_mode)
            self.assertEqual(mode, 0o600)
            loaded = pico_cu.load_lan_endpoint(ep_file)
            self.assertEqual(loaded["host"], "192.0.2.22")
            self.assertEqual(loaded["port"], 18768)

    def test_ping_never_sends_authorization_header(self):
        captured_headers = {}

        class PingHandler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                captured_headers["auth"] = self.headers.get("Authorization")
                body = b'{"ok":true,"service":"picocu","version":"0.2.1","authRequired":true}'
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, format, *args):
                pass

        srv = http.server.HTTPServer(("127.0.0.1", 0), PingHandler)
        port = srv.server_address[1]
        th = threading.Thread(target=srv.serve_forever, daemon=True)
        th.start()
        try:
            with tempfile.TemporaryDirectory() as td:
                tok_file = Path(td) / "picocu.token"
                pico_cu._write_secret_file(tok_file, "e" * 64)
                t = pico_cu.Transport("local", transport="lan", lan_host="127.0.0.1", lan_port=port, token_file=tok_file)
                st, _, _ = t._http_lan("GET", "/v1/ping", require_auth=False)
                self.assertEqual(st, 200)
                self.assertIsNone(captured_headers["auth"])

                # Even if caller mistakenly passes require_auth=True for /v1/ping, Authorization MUST NOT be sent
                st2, _, _ = t._http_lan("GET", "/v1/ping", require_auth=True)
                self.assertEqual(st2, 200)
                self.assertIsNone(captured_headers["auth"])
        finally:
            srv.shutdown()
            srv.server_close()

    def test_token_loading_priority_and_auth_headers(self):
        with tempfile.TemporaryDirectory() as td:
            tok_file = Path(td) / "picocu.token"
            pico_cu._write_secret_file(tok_file, "a" * 64 + "\n")
            self.assertEqual(stat.S_IMODE(os.stat(str(tok_file)).st_mode), 0o600)

            with mock.patch.dict(os.environ, {}, clear=False):
                os.environ.pop("PICOCU_TOKEN", None)
                tok = pico_cu.load_lan_token(tok_file)
                self.assertEqual(tok, "a" * 64)
                self.assertEqual(pico_cu.build_auth_headers(tok), {"Authorization": "Bearer " + "a" * 64})

            with mock.patch.dict(os.environ, {"PICOCU_TOKEN": "b" * 64}, clear=False):
                self.assertEqual(pico_cu.load_lan_token(tok_file), "b" * 64)

            self.assertEqual(pico_cu.build_auth_headers(None), {})

    def test_launch_uses_http_in_lan_and_falls_back_in_auto(self):
        t_lan = pico_cu.Transport("pico-lan")
        args = pico_cu.build_parser().parse_args(["--target", "pico-lan", "launch", "dev.lethewind.bilispace/.MainActivity", "--clear-task"])
        buf = io.StringIO()
        with mock.patch.object(t_lan, "http", return_value=(200, {}, b'{"ok":true,"package":"dev.lethewind.bilispace"}')) as m_http:
            with redirect_stdout(buf):
                rc = pico_cu.cmd_launch(t_lan, args)
        self.assertEqual(rc, 0)
        m_http.assert_called_once_with(
            "POST",
            "/v1/launch",
            json_body={"package": "dev.lethewind.bilispace", "activity": ".MainActivity", "clearTask": True},
        )

        t_auto = pico_cu.Transport("pico", transport="auto")
        args2 = pico_cu.build_parser().parse_args(["--target", "pico", "launch", "dev.lethewind.bilispace"])
        buf2 = io.StringIO()
        with mock.patch.object(t_auto, "adb_shell", side_effect=pico_cu.AdbUnavailableError("no device")), \
             mock.patch.object(t_auto, "http", return_value=(200, {}, b'{"ok":true,"package":"dev.lethewind.bilispace"}')) as m_http2:
            with redirect_stdout(buf2):
                rc2 = pico_cu.cmd_launch(t_auto, args2)
        self.assertEqual(rc2, 0)
        m_http2.assert_called_once_with(
            "POST",
            "/v1/launch",
            json_body={"package": "dev.lethewind.bilispace", "clearTask": False},
        )

    def test_click_ref_disables_fallback_tap(self):
        with mock.patch.object(pico_cu, "cmd_action", return_value=0) as m_act:
            rc = pico_cu.main(["click", "--ref", "@12", "--snapshot-id", "7"])
        self.assertEqual(rc, 0)
        payload = m_act.call_args[0][1]
        self.assertEqual(payload["type"], "click_node")
        self.assertEqual(payload["query"]["ref"], "@12")
        self.assertEqual(payload["query"]["snapshotId"], 7)
        self.assertFalse(payload["fallbackTap"])

    def test_upload_timeout_scaling_pre_upload_ping_and_cleanup_on_failure(self):
        self.assertEqual(pico_cu.compute_upload_timeout(5 * 1024 * 1024, 60), 120)
        self.assertEqual(pico_cu.compute_upload_timeout(50 * 1024 * 1024, 60), 260)

        with tempfile.TemporaryDirectory() as td:
            apk = Path(td) / "demo.apk"
            apk.write_bytes(b"PK\x03\x04" + b"0" * 1024)
            tok_file = Path(td) / "picocu.token"
            pico_cu._write_secret_file(tok_file, "c" * 64)
            t = pico_cu.Transport("pico-lan", lan_host="192.0.2.50", token_file=tok_file, relay_host="relay-host")

            with mock.patch.object(t, "_resolve_verified_lan_endpoint_for_upload", return_value=("192.0.2.50", 18768)), \
                 mock.patch.object(pico_cu, "_scp_to_relay", return_value=None), \
                 mock.patch.object(pico_cu, "_run_relay_ps", side_effect=pico_cu.SubprocessTimeoutError("timed out")), \
                 mock.patch.object(pico_cu, "_cleanup_relay_temp_file") as m_clean:
                with self.assertRaises(pico_cu.SubprocessTimeoutError):
                    t.http_upload_file("/v1/install", apk)
                m_clean.assert_called_once()

    def test_install_sha256_and_streaming_upload_against_local_http_server(self):
        captured = {}
        expected_token = "c" * 64

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                if self.path == "/v1/ping":
                    captured["ping_auth"] = self.headers.get("Authorization")
                    body = b'{"ok":true,"service":"picocu","version":"0.2.1","authRequired":true}'
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                self.send_response(404)
                self.end_headers()

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                body = self.rfile.read(length)
                captured["path"] = self.path
                captured["auth"] = self.headers.get("Authorization")
                captured["sha256"] = self.headers.get("X-Sha256")
                captured["body"] = body
                resp = json.dumps({
                    "ok": True,
                    "package": "dev.lethewind.bilispace",
                    "versionName": "1.0.2",
                    "versionCode": 25,
                    "status": "SUCCESS",
                }).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(resp)))
                self.end_headers()
                self.wfile.write(resp)

            def log_message(self, format, *args):
                pass

        srv = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        port = srv.server_address[1]
        th = threading.Thread(target=srv.serve_forever, daemon=True)
        th.start()
        try:
            with tempfile.TemporaryDirectory() as td:
                apk_path = Path(td) / "test.apk"
                content = b"PK\x03\x04" + os.urandom(128 * 1024)
                apk_path.write_bytes(content)
                expected_sha = hashlib.sha256(content).hexdigest().lower()

                sha_calc, size_calc = pico_cu.compute_file_sha256(apk_path)
                self.assertEqual(sha_calc, expected_sha)
                self.assertEqual(size_calc, len(content))

                tok_file = Path(td) / "picocu.token"
                pico_cu._write_secret_file(tok_file, expected_token)

                t = pico_cu.Transport(
                    target="local",
                    transport="lan",
                    lan_host="127.0.0.1",
                    lan_port=port,
                    token_file=tok_file,
                )
                args = pico_cu.build_parser().parse_args([
                    "--target", "local", "--transport", "lan",
                    "install", str(apk_path),
                    "--expected-pkg", "dev.lethewind.bilispace",
                    "--auto-confirm", "--timeout", "45",
                ])
                out_buf = io.StringIO()
                with mock.patch.dict(os.environ, {}, clear=False):
                    os.environ.pop("PICOCU_TOKEN", None)
                    with redirect_stdout(out_buf):
                        rc = pico_cu.cmd_install(t, args)

                self.assertEqual(rc, 0)
                self.assertIsNone(captured["ping_auth"])
                self.assertEqual(captured["auth"], "Bearer " + expected_token)
                self.assertEqual(captured["sha256"], expected_sha)
                self.assertEqual(captured["body"], content)
                self.assertIn("expectedPkg=dev.lethewind.bilispace", captured["path"])
                self.assertIn("autoConfirm=true", captured["path"])
                self.assertIn("timeoutSec=45", captured["path"])
                parsed_out = json.loads(out_buf.getvalue())
                self.assertTrue(parsed_out["ok"])
                self.assertEqual(parsed_out["sha256"], expected_sha)
                self.assertEqual(parsed_out["transport"], "lan")
        finally:
            srv.shutdown()
            srv.server_close()

    def test_self_update_polls_health_after_disconnect_and_confirms_upgrade(self):
        with tempfile.TemporaryDirectory() as td:
            apk_path = Path(td) / "picocu-0.2.1.apk"
            apk_path.write_bytes(b"PK\x03\x04dummy-self-update")
            t = pico_cu.Transport("pico-lan", lan_host="192.0.2.20")
            args = pico_cu.build_parser().parse_args([
                "--target", "pico-lan", "install", str(apk_path),
                "--expected-pkg", "dev.lethewind.picocu", "--auto-confirm", "--timeout", "30",
            ])

            health_sequence = [
                # Pre-install health check (v0.2.0 / code 2)
                (200, {}, json.dumps({"ok": True, "version": "0.2.0", "versionCode": 2, "serviceConnected": True, "uptimeMs": 999999}).encode()),
                # First poll during restart fails
                pico_cu.PicoCuError("connection refused"),
                # Second poll succeeds with upgraded version 0.2.1 / code 3
                (200, {}, json.dumps({"ok": True, "version": "0.2.1", "versionCode": 3, "serviceConnected": True, "uptimeMs": 1200}).encode()),
            ]
            out_buf = io.StringIO()
            with mock.patch.object(t, "http", side_effect=health_sequence), \
                 mock.patch.object(t, "http_upload_file", side_effect=pico_cu.PicoCuError("RemoteDisconnected")), \
                 mock.patch.object(pico_cu.time, "sleep", return_value=None):
                with redirect_stdout(out_buf):
                    rc = pico_cu.cmd_install(t, args)

            self.assertEqual(rc, 0)
            parsed = json.loads(out_buf.getvalue())
            self.assertTrue(parsed["ok"])
            self.assertTrue(parsed["selfUpdate"])
            self.assertEqual(parsed["status"], "SELF_UPDATE_CONFIRMED")
            self.assertEqual(parsed["versionName"], "0.2.1")
            self.assertEqual(parsed["versionCode"], 3)
            self.assertEqual(parsed["previousVersionCode"], 2)

    def test_lan_bootstrap_uses_adb_run_as_enables_lan_and_reports_real_install_perm(self):
        secret_tok = "0123456789abcdef" * 4
        with tempfile.TemporaryDirectory() as td:
            tok_file = Path(td) / "picocu.token"
            t = pico_cu.Transport("pico", token_file=tok_file)
            en_bytes = json.dumps({
                "ok": True,
                "lanEnabled": True,
                "lanRunning": True,
                "lanPort": 18768,
                "discoveryPort": 18769,
            }).encode("utf-8")
            health_bytes = json.dumps({
                "ok": True,
                "version": "0.2.1",
                "canRequestPackageInstalls": False,
            }).encode("utf-8")

            def fake_adb_shell(cmd, timeout=25):
                if "files/picocu.token" in cmd:
                    return secret_tok + "\n"
                if "appops set" in cmd:
                    return ""
                return ""

            out_buf = io.StringIO()
            with mock.patch.object(t, "adb_shell", side_effect=fake_adb_shell) as m_shell, \
                 mock.patch.object(t, "_http_adb", side_effect=[(200, {}, en_bytes), (200, {}, health_bytes)]) as m_http_adb:
                with redirect_stdout(out_buf):
                    rc = pico_cu.cmd_lan_bootstrap(t, argparse.Namespace())

            self.assertEqual(rc, 0)
            self.assertEqual(tok_file.read_text(encoding="utf-8").strip(), secret_tok)
            self.assertEqual(stat.S_IMODE(os.stat(str(tok_file)).st_mode), 0o600)
            # Verified POST /v1/lan/enable followed by GET /v1/health
            self.assertEqual(m_http_adb.call_args_list[0][0][:2], ("POST", "/v1/lan/enable"))
            self.assertEqual(m_http_adb.call_args_list[1][0][:2], ("GET", "/v1/health"))
            self.assertTrue(any("run-as dev.lethewind.picocu" in c[0][0] for c in m_shell.call_args_list))

            out_txt = out_buf.getvalue()
            self.assertNotIn(secret_tok, out_txt)
            self.assertIn("012345••••••abcdef", out_txt)
            parsed = json.loads(out_txt)
            # Must report REAL canRequestPackageInstalls (False here, not hardcoded True!)
            self.assertFalse(parsed["canRequestPackageInstalls"])
            self.assertFalse(parsed["installPermissionGranted"])

        # Also test XML prefs fallback parser
        xml = '<?xml version="1.0" encoding="utf-8"?><map><string name="lan_bearer_token">{}</string></map>'.format(secret_tok)
        self.assertEqual(pico_cu._extract_token_from_prefs_xml(xml), secret_tok)

    def test_package_and_doctor_redaction(self):
        secret_tok = "fedcba9876543210" * 4
        with tempfile.TemporaryDirectory() as td:
            tok_file = Path(td) / "picocu.token"
            ep_file = Path(td) / ".last_lan_endpoint"
            pico_cu._write_secret_file(tok_file, secret_tok)
            pico_cu.save_lan_endpoint(ep_file, {"host": "192.0.2.77", "port": 18768, "model": "PICO XR", "version": "0.2.1"})

            t = pico_cu.Transport("pico", transport="auto", token_file=tok_file, endpoint_file=ep_file)
            pkg_buf = io.StringIO()
            with mock.patch.object(t, "http", return_value=(200, {}, b'{"ok":true,"package":"dev.lethewind.bilispace","installed":true,"versionName":"1.0.1","versionCode":24}')) as m_http:
                args = pico_cu.build_parser().parse_args(["package", "dev.lethewind.bilispace"])
                with redirect_stdout(pkg_buf):
                    rc = pico_cu.cmd_package(t, args)
            self.assertEqual(rc, 0)
            m_http.assert_called_once_with("GET", "/v1/package", query={"name": "dev.lethewind.bilispace"})

            doc_buf = io.StringIO()
            with mock.patch.dict(os.environ, {}, clear=False):
                os.environ.pop("PICOCU_TOKEN", None)
                with mock.patch.object(t, "adb_shell", side_effect=pico_cu.AdbUnavailableError("NO_DEVICE")), \
                     mock.patch.object(t, "_http_lan", side_effect=[
                         (200, {}, b'{"ok":true,"service":"picocu","version":"0.2.1","authRequired":true}'),
                         (200, {}, b'{"ok":true,"version":"0.2.1","lanEnabled":true,"canRequestPackageInstalls":true}'),
                     ]):
                    with redirect_stdout(doc_buf):
                        rc2 = pico_cu.cmd_doctor(t, argparse.Namespace())
            self.assertEqual(rc2, 0)
            out_txt = doc_buf.getvalue()
            self.assertNotIn("192.0.2.77", out_txt)
            self.assertNotIn(secret_tok, out_txt)
            parsed = json.loads(out_txt)
            self.assertEqual(parsed["lan"]["cachedEndpoint"]["hostMasked"], "192.0.*.*")
            self.assertEqual(parsed["lan"]["bridgeHttpStatus"], 200)
            self.assertEqual(parsed["adb"]["bridgeHttpStatus"], 0)

    def test_diagnostics_cli_subcommand_query_and_reset(self):
        parser = pico_cu.build_parser()
        args_default = parser.parse_args(["diagnostics"])
        self.assertEqual(args_default.cmd, "diagnostics")
        self.assertEqual(args_default.pkg, "dev.lethewind.bilispace")
        self.assertEqual(args_default.kind, "summary")
        self.assertFalse(args_default.reset)

        args_events = parser.parse_args([
            "--target", "pico-lan",
            "diagnostics",
            "--pkg", "dev.lethewind.bilispace",
            "--kind", "events",
            "--limit", "20",
            "--since-ms", "1760000000000",
        ])
        t = pico_cu.Transport("pico-lan")
        buf = io.StringIO()
        with mock.patch.object(
            t,
            "http",
            return_value=(200, {}, b'{"ok":true,"package":"dev.lethewind.bilispace","kind":"events","redacted":true,"data":{"count":2}}'),
        ) as m_http:
            with redirect_stdout(buf):
                rc = pico_cu.cmd_diagnostics(t, args_events)
        self.assertEqual(rc, 0)
        m_http.assert_called_once_with(
            "GET",
            "/v1/debug/diagnostics",
            query={
                "pkg": "dev.lethewind.bilispace",
                "kind": "events",
                "limit": 20,
                "sinceMs": 1760000000000,
            },
        )
        parsed = json.loads(buf.getvalue())
        self.assertTrue(parsed["ok"])
        self.assertTrue(parsed["redacted"])

        # Reset flow
        args_reset = parser.parse_args(["diagnostics", "--pkg", "dev.lethewind.bilispace", "--reset"])
        buf_reset = io.StringIO()
        with mock.patch.object(
            t,
            "http",
            return_value=(200, {}, b'{"ok":true,"package":"dev.lethewind.bilispace","kind":"reset"}'),
        ) as m_reset:
            with redirect_stdout(buf_reset):
                rc_reset = pico_cu.cmd_diagnostics(t, args_reset)
        self.assertEqual(rc_reset, 0)
        m_reset.assert_called_once_with(
            "POST",
            "/v1/debug/diagnostics/reset",
            query={"pkg": "dev.lethewind.bilispace"},
        )

        # Non-whitelisted package 403 returns exit code 1
        args_bad = parser.parse_args(["diagnostics", "--pkg", "com.evil.app", "--kind", "last_crash"])
        buf_bad = io.StringIO()
        with mock.patch.object(
            t,
            "http",
            return_value=(403, {}, b'{"ok":false,"errorCode":"PACKAGE_NOT_ALLOWED"}'),
        ):
            with redirect_stdout(buf_bad):
                rc_bad = pico_cu.cmd_diagnostics(t, args_bad)
        self.assertEqual(rc_bad, 1)

    def test_safety_cli_subcommand_status_stop_resume_and_ball(self):
        parser = pico_cu.build_parser()
        t = pico_cu.Transport("pico")

        # Default action is status -> GET /v1/safety/status
        args_status = parser.parse_args(["safety"])
        self.assertEqual(args_status.cmd, "safety")
        self.assertEqual(args_status.action, "status")
        buf1 = io.StringIO()
        with mock.patch.object(
            t,
            "http",
            return_value=(200, {}, b'{"ok":true,"controlState":"IDLE","emergencyStopped":false,"epoch":0}'),
        ) as m1:
            with redirect_stdout(buf1):
                rc1 = pico_cu.cmd_safety(t, args_status)
        self.assertEqual(rc1, 0)
        m1.assert_called_once_with("GET", "/v1/safety/status")

        # safety stop --reason ... -> POST /v1/safety/stop
        args_stop = parser.parse_args(["safety", "stop", "--reason", "manual-check"])
        buf2 = io.StringIO()
        with mock.patch.object(
            t,
            "http",
            return_value=(200, {}, b'{"ok":true,"controlState":"EMERGENCY_STOPPED","emergencyStopped":true,"epoch":1}'),
        ) as m2:
            with redirect_stdout(buf2):
                rc2 = pico_cu.cmd_safety(t, args_stop)
        self.assertEqual(rc2, 0)
        m2.assert_called_once_with("POST", "/v1/safety/stop", json_body={"reason": "manual-check"})

        # safety resume -> POST /v1/safety/resume (403 on LAN returns rc=1)
        args_resume = parser.parse_args(["safety", "resume"])
        buf3 = io.StringIO()
        with mock.patch.object(
            t,
            "http",
            return_value=(403, {}, b'{"ok":false,"errorCode":"LOOPBACK_ONLY"}'),
        ) as m3:
            with redirect_stdout(buf3):
                rc3 = pico_cu.cmd_safety(t, args_resume)
        self.assertEqual(rc3, 1)
        m3.assert_called_once_with("POST", "/v1/safety/resume", json_body={})

        # safety ball-on -> POST /v1/safety/copilot {"visible": true} with spatial_companion mode
        args_ball_on = parser.parse_args(["safety", "ball-on"])
        buf4_on = io.StringIO()
        with mock.patch.object(
            t,
            "http",
            return_value=(
                200,
                {},
                b'{"ok":true,"copilotBallVisible":true,"indicatorAttached":true,"overlayMode":"spatial_companion"}',
            ),
        ) as m4_on:
            with redirect_stdout(buf4_on):
                rc4_on = pico_cu.cmd_safety(t, args_ball_on)
        self.assertEqual(rc4_on, 0)
        m4_on.assert_called_once_with("POST", "/v1/safety/copilot", json_body={"visible": True})
        self.assertEqual(json.loads(buf4_on.getvalue())["overlayMode"], "spatial_companion")

        # safety ball-off -> POST /v1/safety/copilot {"visible": false}
        args_ball = parser.parse_args(["safety", "ball-off"])
        buf4 = io.StringIO()
        with mock.patch.object(
            t,
            "http",
            return_value=(200, {}, b'{"ok":true,"copilotBallVisible":false,"overlayMode":"spatial_companion"}'),
        ) as m4:
            with redirect_stdout(buf4):
                rc4 = pico_cu.cmd_safety(t, args_ball)
        self.assertEqual(rc4, 0)
        m4.assert_called_once_with("POST", "/v1/safety/copilot", json_body={"visible": False})

    def test_self_update_requires_version_change_and_rejects_bare_service_restart(self):
        with tempfile.TemporaryDirectory() as td:
            apk_path = Path(td) / "picocu-0.3.1.apk"
            apk_path.write_bytes(b"PK\x03\x04dummy-self-update")
            t = pico_cu.Transport("pico-lan", lan_host="192.0.2.20")
            args = pico_cu.build_parser().parse_args([
                "--target", "pico-lan", "install", str(apk_path),
                "--expected-pkg", "dev.lethewind.picocu", "--auto-confirm", "--timeout", "20",
            ])

            # 1. Health keeps returning OLD version (0.3.0 / code 4) with monotonically increasing uptime -> FAIL
            monotonic_vals = [0.0, 1.0, 10.0, 25.0]
            stale_healths = [
                (200, {}, json.dumps({"ok": True, "version": "0.3.0", "versionCode": 4, "serviceConnected": True, "uptimeMs": 50000}).encode()),
                (200, {}, json.dumps({"ok": True, "version": "0.3.0", "versionCode": 4, "serviceConnected": True, "uptimeMs": 55000}).encode()),
                (200, {}, json.dumps({"ok": True, "version": "0.3.0", "versionCode": 4, "serviceConnected": True, "uptimeMs": 60000}).encode()),
            ]
            out_buf = io.StringIO()
            with mock.patch.object(t, "http", side_effect=stale_healths), \
                 mock.patch.object(t, "http_upload_file", side_effect=pico_cu.PicoCuError("RemoteDisconnected")), \
                 mock.patch.object(pico_cu.time, "monotonic", side_effect=monotonic_vals), \
                 mock.patch.object(pico_cu.time, "sleep", return_value=None):
                with redirect_stdout(out_buf):
                    rc = pico_cu.cmd_install(t, args)

            self.assertEqual(rc, 1)
            parsed = json.loads(out_buf.getvalue())
            self.assertFalse(parsed["ok"])
            self.assertEqual(parsed["status"], "SELF_UPDATE_NOT_CONFIRMED")

            # 2. P2-self-update: Service restarts (uptime drops 80000 -> 1200) while version & versionCode are UNCHANGED -> MUST FAIL!
            monotonic_vals2 = [0.0, 1.0, 5.0, 25.0]
            restart_same_ver_healths = [
                (200, {}, json.dumps({"ok": True, "version": "0.3.0", "versionCode": 4, "serviceConnected": True, "uptimeMs": 80000}).encode()),
                pico_cu.PicoCuError("restarting"),
                (200, {}, json.dumps({"ok": True, "version": "0.3.0", "versionCode": 4, "serviceConnected": True, "uptimeMs": 1200}).encode()),
            ]
            out_buf2 = io.StringIO()
            with mock.patch.object(t, "http", side_effect=restart_same_ver_healths), \
                 mock.patch.object(t, "http_upload_file", side_effect=pico_cu.PicoCuError("RemoteDisconnected")), \
                 mock.patch.object(pico_cu.time, "monotonic", side_effect=monotonic_vals2), \
                 mock.patch.object(pico_cu.time, "sleep", return_value=None):
                with redirect_stdout(out_buf2):
                    rc2 = pico_cu.cmd_install(t, args)
            self.assertEqual(rc2, 1)
            parsed2 = json.loads(out_buf2.getvalue())
            self.assertFalse(parsed2["ok"])
            self.assertEqual(parsed2["status"], "SELF_UPDATE_NOT_CONFIRMED")

            # 3. Actual version upgrade (0.3.0 / code 4 -> 0.3.1 / code 5) -> Confirmed!
            upgraded_healths = [
                (200, {}, json.dumps({"ok": True, "version": "0.3.0", "versionCode": 4, "serviceConnected": True, "uptimeMs": 80000}).encode()),
                pico_cu.PicoCuError("restarting"),
                (200, {}, json.dumps({"ok": True, "version": "0.3.1", "versionCode": 5, "serviceConnected": True, "uptimeMs": 1200}).encode()),
            ]
            out_buf3 = io.StringIO()
            with mock.patch.object(t, "http", side_effect=upgraded_healths), \
                 mock.patch.object(t, "http_upload_file", side_effect=pico_cu.PicoCuError("RemoteDisconnected")), \
                 mock.patch.object(pico_cu.time, "sleep", return_value=None):
                with redirect_stdout(out_buf3):
                    rc3 = pico_cu.cmd_install(t, args)
            self.assertEqual(rc3, 0)
            parsed3 = json.loads(out_buf3.getvalue())
            self.assertTrue(parsed3["ok"])
            self.assertEqual(parsed3["status"], "SELF_UPDATE_CONFIRMED")
            self.assertEqual(parsed3["versionName"], "0.3.1")
            self.assertEqual(parsed3["versionCode"], 5)

            # 4. Explicit --expected-version & --expected-version-code: mismatch fails, exact match succeeds
            args_target = pico_cu.build_parser().parse_args([
                "--target", "pico-lan", "install", str(apk_path),
                "--expected-pkg", "dev.lethewind.picocu",
                "--expected-version", "0.3.1",
                "--expected-version-code", "5",
                "--timeout", "20",
            ])
            monotonic_vals4 = [0.0, 1.0, 25.0]
            wrong_target_healths = [
                (200, {}, json.dumps({"ok": True, "version": "0.3.0", "versionCode": 4, "serviceConnected": True, "uptimeMs": 80000}).encode()),
                (200, {}, json.dumps({"ok": True, "version": "0.3.0-hotfix", "versionCode": 4, "serviceConnected": True, "uptimeMs": 1000}).encode()),
            ]
            out_buf4 = io.StringIO()
            with mock.patch.object(t, "http", side_effect=wrong_target_healths), \
                 mock.patch.object(t, "http_upload_file", side_effect=pico_cu.PicoCuError("RemoteDisconnected")), \
                 mock.patch.object(pico_cu.time, "monotonic", side_effect=monotonic_vals4), \
                 mock.patch.object(pico_cu.time, "sleep", return_value=None):
                with redirect_stdout(out_buf4):
                    rc4 = pico_cu.cmd_install(t, args_target)
            self.assertEqual(rc4, 1)
            self.assertEqual(json.loads(out_buf4.getvalue())["status"], "SELF_UPDATE_NOT_CONFIRMED")

            matching_target_healths = [
                (200, {}, json.dumps({"ok": True, "version": "0.3.0", "versionCode": 4, "serviceConnected": True, "uptimeMs": 80000}).encode()),
                (200, {}, json.dumps({"ok": True, "version": "0.3.1", "versionCode": 5, "serviceConnected": True, "uptimeMs": 1000}).encode()),
            ]
            out_buf5 = io.StringIO()
            with mock.patch.object(t, "http", side_effect=matching_target_healths), \
                 mock.patch.object(t, "http_upload_file", side_effect=pico_cu.PicoCuError("RemoteDisconnected")), \
                 mock.patch.object(pico_cu.time, "sleep", return_value=None):
                with redirect_stdout(out_buf5):
                    rc5 = pico_cu.cmd_install(t, args_target)
            self.assertEqual(rc5, 0)
            self.assertEqual(json.loads(out_buf5.getvalue())["status"], "SELF_UPDATE_CONFIRMED")

    def test_tree_records_snapshot_id_and_click_ref_auto_attaches_or_rejects_missing(self):
        with tempfile.TemporaryDirectory() as td:
            snap_file = Path(td) / ".last_tree_snapshot"
            with mock.patch.dict(os.environ, {"PICOCU_SNAPSHOT_FILE": str(snap_file)}, clear=False):
                # 1. Without cached snapshot or --snapshot-id, click --ref MUST fail with rc=2
                err_buf = io.StringIO()
                with mock.patch("sys.stderr", err_buf):
                    rc_missing = pico_cu.main(["click", "--ref", "@12"])
                self.assertEqual(rc_missing, 2)
                self.assertIn("snapshotId", err_buf.getvalue())

                # 2. Compact tree response records snapshotId=19
                t = pico_cu.Transport("pico", snapshot_file=snap_file)
                tree_args = pico_cu.build_parser().parse_args(["tree"])
                out_buf = io.StringIO()
                with mock.patch.object(
                    t,
                    "http",
                    return_value=(200, {}, b"# Snapshot 19 (nodes=3, truncated=false)\n## Window id=1\n"),
                ):
                    with redirect_stdout(out_buf):
                        rc_tree = pico_cu.cmd_tree(t, tree_args)
                self.assertEqual(rc_tree, 0)
                self.assertEqual(pico_cu.load_last_snapshot_id(snap_file), 19)

                # 3. Subsequent click --ref @12 auto-attaches snapshotId=19!
                with mock.patch.object(pico_cu, "cmd_action", return_value=0) as m_act:
                    rc_click = pico_cu.main(["click", "--ref", "@12"])
                self.assertEqual(rc_click, 0)
                payload = m_act.call_args[0][1]
                self.assertEqual(payload["query"]["ref"], "@12")
                self.assertEqual(payload["query"]["snapshotId"], 19)
                self.assertFalse(payload["fallbackTap"])

                # 4. JSON tree response updates snapshotId=25
                json_tree_args = pico_cu.build_parser().parse_args(["tree", "--json"])
                out_buf2 = io.StringIO()
                with mock.patch.object(
                    t,
                    "http",
                    return_value=(200, {}, b'{"ok":true,"snapshotId":25,"totalNodes":1,"windows":[]}'),
                ):
                    with redirect_stdout(out_buf2):
                        rc_tree2 = pico_cu.cmd_tree(t, json_tree_args)
                self.assertEqual(rc_tree2, 0)
                self.assertEqual(pico_cu.load_last_snapshot_id(snap_file), 25)

    def test_powershell_scripts_set_error_action_continue_around_native_adb_and_curl(self):
        captured_scripts = []

        def fake_ps(script, relay_host=None, ssh_config=None, timeout=40, secrets_to_redact=()):
            captured_scripts.append(script)
            return (
                0,
                "===PICOCU_START===\n===ADB_STATUS===OK===ADB_STATUS_END===\n"
                "===CURL_RC===0===CURL_RC_END===\n===HTTP_CODE===200===HTTP_CODE_END===\n",
                "",
            )

        t = pico_cu.Transport("pico", relay_host="relay-host")
        with mock.patch.object(t, "_resolve_adb_token", return_value="a" * 64), \
             mock.patch.object(pico_cu, "_run_relay_ps", side_effect=fake_ps):
            t._http_adb("GET", "/v1/health")
            t._http_lan_once("192.0.2.20", 18768, "GET", "/v1/health", None, "a" * 64, 10)

        self.assertEqual(len(captured_scripts), 2)
        for idx, ps in enumerate(captured_scripts):
            self.assertIn(
                "$ErrorActionPreference = 'Continue'",
                ps,
                "Expected temporary Continue ErrorActionPreference around native adb/curl in script #{}".format(idx),
            )

    def test_clipboard_watch_sanitizes_ansi_bidi_nul_and_acks_only_after_write(self):
        # Verify COP-06 sanitization removes NUL, CSI, OSC, ESC, and Unicode BiDi controls
        dirty = (
            "prefix\x00\x1b[31mRED\x1b[0m"
            "\x1b]0;evil-title\x07"
            "\u202ereversed\u202c"
            "\u2066iso\u2069\u200f\nline2\tindented"
        )
        clean = pico_cu.sanitize_clipboard_text(dirty)
        self.assertEqual(clean, "prefixREDeversediso\nline2\tindented".replace("REDeversed", "REDreversed"))
        self.assertNotIn("\x00", clean)
        self.assertNotIn("\x1b", clean)
        self.assertNotIn("\u202e", clean)
        self.assertNotIn("\u2066", clean)
        self.assertNotIn("\u200f", clean)

        # Verify write-before-ack order via Mock Transport
        t = pico_cu.Transport("pico-lan")
        call_order = []
        written_texts = []

        def fake_http(method, path, query=None, json_body=None, timeout=30, require_auth=True):
            call_order.append((method, path, query, json_body))
            if method == "GET" and path == "/v1/clipboard/outbox":
                return (
                    200,
                    {},
                    json.dumps(
                        {
                            "ok": True,
                            "items": [
                                {
                                    "seq": 42,
                                    "id": "item-uuid-1",
                                    "kind": "code",
                                    "text": "echo \x1b[31mhi\x1b[0m\u202e\x00",
                                    "createdAtMs": 1760000000000,
                                }
                            ],
                            "next": 42,
                        }
                    ).encode("utf-8"),
                )
            if method == "POST" and path == "/v1/clipboard/ack":
                return 200, {}, b'{"ok":true,"ackedIds":["item-uuid-1"],"remaining":0}'
            return 404, {}, b'{"ok":false}'

        def fake_writer(text):
            call_order.append(("CLIPBOARD_WRITE", text))
            written_texts.append(text)
            return "pbcopy"

        args = pico_cu.build_parser().parse_args(
            ["--target", "pico-lan", "clipboard", "watch", "--after", "41", "--wait-ms", "25000", "--client-id", "mac-1", "--once"]
        )
        out_buf = io.StringIO()
        with mock.patch.object(t, "http", side_effect=fake_http):
            rc = pico_cu.cmd_clipboard_watch(t, args, clipboard_writer=fake_writer, stdout_stream=out_buf)

        self.assertEqual(rc, 0)
        self.assertEqual(written_texts, ["echo hi"])
        self.assertEqual(call_order[0][0], "GET")
        self.assertEqual(call_order[0][1], "/v1/clipboard/outbox")
        self.assertEqual(call_order[0][2], {"after": 41, "waitMs": 25000, "clientId": "mac-1"})
        self.assertEqual(call_order[1], ("CLIPBOARD_WRITE", "echo hi"))
        self.assertEqual(call_order[2][0], "POST")
        self.assertEqual(call_order[2][1], "/v1/clipboard/ack")
        self.assertEqual(call_order[2][3], {"ids": ["item-uuid-1"], "clientId": "mac-1"})

        # If clipboard write fails -> MUST NOT call /v1/clipboard/ack!
        ack_called = []

        def failing_writer(_text):
            raise pico_cu.PicoCuError("clipboard unavailable")

        def track_http(method, path, query=None, json_body=None, timeout=30, require_auth=True):
            if path == "/v1/clipboard/ack":
                ack_called.append(json_body)
            return fake_http(method, path, query, json_body, timeout, require_auth)

        with mock.patch.object(t, "http", side_effect=track_http):
            with self.assertRaises(pico_cu.PicoCuError):
                pico_cu.cmd_clipboard_watch(t, args, clipboard_writer=failing_writer, stdout_stream=io.StringIO())
        self.assertEqual(ack_called, [])

        # --stdout-only works without host clipboard utility and still acks
        args_stdout = pico_cu.build_parser().parse_args(
            ["--target", "pico-lan", "clipboard", "watch", "--stdout-only", "--once"]
        )
        out_only = io.StringIO()
        with mock.patch.object(t, "http", side_effect=fake_http):
            rc_so = pico_cu.cmd_clipboard_watch(t, args_stdout, stdout_stream=out_only)
        self.assertEqual(rc_so, 0)
        parsed_line = json.loads(out_only.getvalue().strip())
        self.assertEqual(parsed_line["text"], "echo hi")
        self.assertEqual(parsed_line["destination"], "stdout")

    def test_skydive_cli_run_steps_tree_since_and_shot_diff_zoom(self):
        t = pico_cu.Transport("pico-lan")
        parser = pico_cu.build_parser()

        # 1. tree --since 42 forwards sinceSnapshot=42
        tree_args = parser.parse_args(["--target", "pico-lan", "tree", "--since", "42", "--json"])
        with mock.patch.object(
            t,
            "http",
            return_value=(200, {}, b'{"ok":true,"snapshotId":43,"diff":true,"windows":[]}'),
        ) as m_tree:
            with redirect_stdout(io.StringIO()):
                self.assertEqual(pico_cu.cmd_tree(t, tree_args), 0)
        self.assertEqual(m_tree.call_args[1]["query"]["sinceSnapshot"], 42)

        # 2. shot --diff --session s1 --zoom 10,20,300,200 forwards Skydive params
        with tempfile.TemporaryDirectory() as td:
            out_png = Path(td) / "zoom.png"
            shot_args = parser.parse_args(
                [
                    "--target",
                    "pico-lan",
                    "shot",
                    "-o",
                    str(out_png),
                    "--diff",
                    "--session",
                    "s1",
                    "--zoom",
                    "10,20,300,200",
                ]
            )
            with mock.patch.object(
                t,
                "http",
                return_value=(
                    200,
                    {"x-picocu-mode": "window", "x-picocu-zoom": "10,20,300,200", "x-picocu-diff-changed": "true"},
                    b"\x89PNG\r\n\x1a\n",
                ),
            ) as m_shot:
                buf = io.StringIO()
                with redirect_stdout(buf):
                    self.assertEqual(pico_cu.cmd_shot(t, shot_args), 0)
            q = m_shot.call_args[1]["query"]
            self.assertEqual(q["diff"], "true")
            self.assertEqual(q["session"], "s1")
            self.assertEqual(q["zoom"], "10,20,300,200")
            meta = json.loads(buf.getvalue())
            self.assertEqual(meta["zoom"], "10,20,300,200")

            # 304 Not Modified handled cleanly
            with mock.patch.object(t, "http", return_value=(304, {"x-picocu-session": "s1"}, b"")):
                buf304 = io.StringIO()
                with redirect_stdout(buf304):
                    self.assertEqual(pico_cu.cmd_shot(t, shot_args), 0)
            self.assertTrue(json.loads(buf304.getvalue())["unchanged"])

            # Invalid --zoom rejected
            bad_zoom = parser.parse_args(["--target", "pico-lan", "shot", "-o", str(out_png), "--zoom", "10,20,0,50"])
            with self.assertRaises(pico_cu.PicoCuError):
                pico_cu.cmd_shot(t, bad_zoom)

            # 3. run-steps --file <json> -> POST /v1/run_steps and graceful 404 on older devices
            steps_file = Path(td) / "steps.json"
            steps_file.write_text(
                json.dumps([{"action": "click", "query": {"text": "OK"}}, {"action": "scroll", "viewId": "list", "direction": "down"}]),
                encoding="utf-8",
            )
            steps_args = parser.parse_args(["--target", "pico-lan", "run-steps", "--file", str(steps_file)])
            with mock.patch.object(
                t,
                "http",
                return_value=(200, {}, b'{"ok":true,"totalSteps":2,"completedSteps":2,"results":[{"index":0,"action":"click","ok":true,"axVerified":true}]}'),
            ) as m_steps:
                buf_ok = io.StringIO()
                with redirect_stdout(buf_ok):
                    self.assertEqual(pico_cu.cmd_run_steps(t, steps_args), 0)
            self.assertEqual(m_steps.call_args[0], ("POST", "/v1/run_steps"))
            sent_body = m_steps.call_args[1]["json_body"]
            self.assertEqual(len(sent_body["steps"]), 2)
            self.assertTrue(sent_body["observe"])
            self.assertTrue(sent_body["stopOnError"])

            with mock.patch.object(t, "http", return_value=(404, {}, b'{"ok":false,"error":"Not found"}')):
                buf_404 = io.StringIO()
                with redirect_stdout(buf_404):
                    self.assertEqual(pico_cu.cmd_run_steps(t, steps_args), 1)
            err_obj = json.loads(buf_404.getvalue())
            self.assertEqual(err_obj["code"], "UNSUPPORTED_ENDPOINT")
            self.assertIn("v0.4.0", err_obj["error"])


if __name__ == "__main__":
    unittest.main()
