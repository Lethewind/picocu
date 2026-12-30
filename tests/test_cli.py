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
import struct
import subprocess
import tempfile
import threading
import unittest
import urllib.error
import zlib
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

CLI_PATH = Path(__file__).resolve().parent.parent / "bin" / "pico-cu"
loader = importlib.machinery.SourceFileLoader("pico_cu_cli", str(CLI_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
pico_cu = importlib.util.module_from_spec(spec)
loader.exec_module(pico_cu)


def rgba_png(last_alpha=0, width=2, height=5):
    """Cycle through the five PNG filters and split data across IDAT chunks."""
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    header = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    rows = bytearray()
    for index in range(height):
        rows.extend(bytes([index % 5]) + b"\x01\x02\x03\x00" * width)
    rows[-1] = last_alpha
    stream = zlib.compress(rows)
    return (
        b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header)
        + chunk(b"IDAT", stream[:6]) + chunk(b"IDAT", stream[6:]) + chunk(b"IEND", b"")
    )


class PicoCuCliTest(unittest.TestCase):
    def test_status_and_health_share_transport_response_and_exit_code(self):
        for command in ("status", "health"):
            for status in (200, 403):
                with self.subTest(command=command, status=status), mock.patch.object(pico_cu.Transport, "http") as http:
                    body = {"ok": status == 200, "version": "0.6.5", "versionCode": 13}
                    http.return_value = status, {}, json.dumps(body).encode()
                    with redirect_stdout(io.StringIO()) as out:
                        result = pico_cu.main(["--target", "pico-lan", command])
                    http.assert_called_once_with("GET", "/v1/health")
                    self.assertEqual(0 if status == 200 else 1, result)
                    self.assertEqual(body, json.loads(out.getvalue()))

    def test_health_and_status_detect_empty_windows_and_binding_failures_on_legacy_bridges(self):
        for command in ("status", "health"):
            for fields, state, code in (
                ({"windowCount": 0}, "degraded", "ACCESSIBILITY_WINDOWS_EMPTY"),
                ({"windows": []}, "degraded", "ACCESSIBILITY_WINDOWS_EMPTY"),
                ({"bindingAbnormal": True, "windowCount": 5}, "unhealthy", "ACCESSIBILITY_SERVICE_UNBOUND"),
                ({"serviceLifecycle": {"bindingAbnormal": True}}, "unhealthy", "ACCESSIBILITY_SERVICE_UNBOUND"),
                ({"serviceConnected": False}, "unhealthy", "ACCESSIBILITY_SERVICE_UNBOUND"),
            ):
                data = {"ok": True, "serviceConnected": True, **fields}
                with self.subTest(command=command, fields=fields), redirect_stdout(io.StringIO()) as out, \
                        mock.patch.object(pico_cu.Transport, "http", return_value=(200, {}, json.dumps(data).encode())):
                    self.assertEqual(1, pico_cu.main(["--target", "pico-lan", command]))
                    result = json.loads(out.getvalue())
                    self.assertFalse(result["ok"])
                    self.assertEqual(data["serviceConnected"], result["serviceConnected"])
                    self.assertEqual(state, result["healthStatus"])
                    self.assertEqual(code, result["errorCode"])
                    self.assertIn("无障碍", result["hint"])

    def test_health_preserves_device_diagnostics_and_distinguishes_unknown_count(self):
        connected = {"ok": True, "serviceConnected": True}
        degraded = {
            "ok": False, "serviceConnected": True, "healthStatus": "degraded", "windowCount": 0,
            "errorCode": "WINDOW_QUERY_FAILED", "hint": "重新开启无障碍服务",
            "serviceLifecycle": {"lastWindowCount": 2, "lastInterruptAtMs": 50, "bindCount": 1},
        }
        for data, rc in ((connected, 0), ({**connected, "windowCount": 2}, 0), (degraded, 1)):
            with self.subTest(data=data), redirect_stdout(io.StringIO()) as out, \
                    mock.patch.object(pico_cu.Transport, "http", return_value=(200, {}, json.dumps(data).encode())):
                self.assertEqual(rc, pico_cu.main(["--target", "pico-lan", "status"]))
                self.assertEqual(data, json.loads(out.getvalue()))

    def test_window_role_filter_and_bound_gestures(self):
        new = {"ok": True, "windows": [
            {"id": 1, "role": "main", "coordinateSpace": "screen"},
            {"id": 2, "role": "subwindow", "coordinateSpace": "window_local"},
        ]}
        old = {"ok": True, "windows": [{"id": 1}, {"id": 2}]}

        def run(windows, *argv):
            calls = []

            def fake(_self, method, path, query=None, json_body=None, **_kw):
                calls.append((path, query or json_body))
                return 200, {}, json.dumps(windows if path == "/v1/windows" else {"ok": True}).encode()

            with mock.patch.object(pico_cu.Transport, "http", autospec=True, side_effect=fake), \
                    redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()) as err:
                rc = pico_cu.main(list(argv))
            return rc, calls, json.loads(err.getvalue() or "{}").get("errorCode")

        rc, calls, _ = run(new, "tap", "10", "20", "--window", "1", "--display", "3")
        self.assertEqual(0, rc)
        self.assertEqual((1, 3), (calls[-1][1]["windowId"], calls[-1][1]["displayId"]))
        rc, calls, _ = run(new, "tree", "--json", "--role", "subwindow")
        self.assertEqual((0, "subwindow"), (rc, calls[-1][1]["role"]))
        for windows, window, code in (
            (new, "2", "WINDOW_COORDINATES_NOT_SCREEN"),
            (new, "9", "WINDOW_NOT_FOUND"),
            (old, "1", "WINDOW_METADATA_UNAVAILABLE"),
        ):
            for gesture in (("tap", "1", "2"), ("swipe", "1", "2", "3", "4"), ("pinch", "50", "50", "10", "20")):
                with self.subTest(code=code, gesture=gesture[0]):
                    rc, calls, error = run(windows, *gesture, "--window", window)
                    self.assertEqual((2, code), (rc, error))
                    self.assertEqual(["/v1/windows"], [path for path, _ in calls])
        # Gestures without --window keep their previous single request.
        self.assertEqual(["/v1/action"], [path for path, _ in run(old, "tap", "1", "2")[1]])

        with tempfile.TemporaryDirectory() as td:
            steps = Path(td) / "steps.json"
            steps.write_text(json.dumps([{"action": "swipe", "windowId": 1, "x1": 1, "y1": 1, "x2": 2, "y2": 2}]))
            self.assertEqual("WINDOW_METADATA_UNAVAILABLE", run(old, "run-steps", "--file", str(steps))[2])
            self.assertEqual("/v1/run_steps", run(new, "run-steps", "--file", str(steps))[1][-1][0])

    def test_doctor_keeps_transport_status_separate_from_window_health(self):
        data = b'{"ok":true,"serviceConnected":true,"windowCount":0}'
        with mock.patch.object(pico_cu.Transport, "adb_shell", return_value=""), \
                mock.patch.object(pico_cu.Transport, "_http_adb", return_value=(200, {}, data)), \
                redirect_stdout(io.StringIO()) as out:
            self.assertEqual(1, pico_cu.main(["--transport", "adb", "doctor"]))
            report = json.loads(out.getvalue())
            self.assertEqual(200, report["bridgeHttpStatus"])
            self.assertEqual("degraded", report["health"]["healthStatus"])
            self.assertFalse(report["adb"]["health"]["ok"])

    def test_local_default_and_explicit_relay_configuration(self):
        parser = pico_cu.build_parser()
        self.assertEqual("local", parser.parse_args(["status"]).target)
        with mock.patch.object(pico_cu, "DEFAULT_SSH_HOST", ""), mock.patch.object(subprocess, "run") as run:
            with self.assertRaisesRegex(pico_cu.PicoCuError, "PICOCU_SSH_HOST"):
                pico_cu._run_homewin_ps("unused")
            run.assert_not_called()
        with mock.patch.dict(os.environ, {"PICOCU_CONFIG_DIR": "/tmp/config-test"}):
            self.assertEqual(Path("/tmp/config-test"), pico_cu.config_directory())
        self.assertIn("get-serialno", pico_cu._ps_resolve_serial_snippet("pico", None))
        self.assertIn("-e get-serialno", pico_cu._ps_resolve_serial_snippet("emulator", None))
        self.assertIn("USB01", pico_cu._ps_resolve_serial_snippet("pico", "USB01"))

    def test_cli_version_matches_android_release(self):
        with redirect_stdout(io.StringIO()) as out, self.assertRaises(SystemExit) as exit_status:
            pico_cu.build_parser().parse_args(["--version"])
        self.assertEqual(0, exit_status.exception.code)
        self.assertEqual("pico-cu 0.6.5", out.getvalue().strip())
        gradle = (CLI_PATH.parents[1] / "app" / "build.gradle").read_text(encoding="utf-8")
        self.assertIn(f'versionName "{pico_cu.CLI_VERSION}"', gradle)
        self.assertIn("versionCode 13", gradle)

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

    @mock.patch.object(pico_cu, "DEFAULT_SSH_HOST", "relay.example.org")
    def test_homewin_ps_uses_stdin_never_encoded_command_and_sanitizes_timeout(self):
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
            pico_cu._run_homewin_ps("Write-Output '{}'".format(secret_tok), timeout=10, secrets_to_redact=[secret_tok])

        cmd_joined = " ".join(captured["cmd"])
        self.assertIn("-Command -", cmd_joined)
        self.assertNotIn("-EncodedCommand", cmd_joined)
        self.assertNotIn(secret_tok, cmd_joined)
        self.assertIsNotNone(captured["input"])

        # TimeoutExpired must raise sanitized SubprocessTimeoutError without leaking cmd or token
        with mock.patch.object(
            subprocess,
            "run",
            side_effect=subprocess.TimeoutExpired(
                cmd=["ssh", "secret_" + secret_tok], timeout=5, output=pico_cu.RELAY_READY_MARKER.encode(),
            ),
        ):
            with self.assertRaises(pico_cu.SubprocessTimeoutError) as ctx:
                pico_cu._run_homewin_ps("secret " + secret_tok, timeout=5, secrets_to_redact=[secret_tok])
            self.assertNotIn(secret_tok, str(ctx.exception))
            self.assertIsNone(ctx.exception.__cause__)

    @mock.patch.object(pico_cu, "DEFAULT_SSH_HOST", "relay.example.org")
    def test_transport_effective_mode_auto_fallback_and_non_idempotent_post_guard(self):
        self.assertEqual(pico_cu.Transport("pico", transport="auto").effective_mode(), "auto")
        self.assertEqual(pico_cu.Transport("pico", transport="adb").effective_mode(), "adb")
        self.assertEqual(pico_cu.Transport("pico", transport="lan").effective_mode(), "lan")
        self.assertEqual(pico_cu.Transport("pico-lan", transport="auto").effective_mode(), "lan")
        self.assertEqual(pico_cu.Transport("emulator", transport="auto").effective_mode(), "adb")
        self.assertEqual(pico_cu.Transport("local", transport="auto").effective_mode(), "adb")

        # Auto fallback when ADB reports structured NO_DEVICE exit code
        t = pico_cu.Transport("pico", transport="auto")
        no_dev_proc = subprocess.CompletedProcess(
            ["ssh"],
            pico_cu.EXIT_ADB_NO_DEVICE,
            stdout=b"===PICOCU_START===\n===ADB_STATUS===NO_DEVICE===ADB_STATUS_END===\n",
            stderr=b"",
        )
        with mock.patch.object(t, "_resolve_adb_token", return_value="a" * 64), \
             mock.patch.object(subprocess, "run", return_value=no_dev_proc), \
             mock.patch.object(t, "_http_lan", return_value=(200, {}, b'{"ok":true,"via":"lan"}')) as m_lan:
            st, _, body = t.http("GET", "/v1/health")
            self.assertEqual(st, 200)
            self.assertIn(b'"via":"lan"', body)
            m_lan.assert_called_once()

        # Auto fallback when ADB GET times out
        with mock.patch.object(t, "_resolve_adb_token", return_value="a" * 64), \
             mock.patch.object(subprocess, "run", side_effect=subprocess.TimeoutExpired(
                 cmd=["ssh"], timeout=5, output=pico_cu.RELAY_READY_MARKER.encode())), \
             mock.patch.object(t, "_http_lan", return_value=(200, {}, b'{"ok":true,"via":"lan-after-timeout"}')) as m_lan_to:
            st_to, _, body_to = t.http("GET", "/v1/health")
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
            pico_cu.save_lan_endpoint(ep_file, {"host": "198.51.100.99", "port": 18768})
            t_lan = pico_cu.Transport("pico-lan", token_file=tok_file, endpoint_file=ep_file)

            with mock.patch.object(
                t_lan,
                "_http_lan_once",
                side_effect=[pico_cu.PicoCuError("dead cached ip"), (200, {}, b'{"ok":true}')],
            ) as m_once, mock.patch.object(
                t_lan, "resolve_lan_endpoint", side_effect=[("198.51.100.99", 18768), ("198.51.100.100", 18768)]
            ) as m_res:
                st_get, _, _ = t_lan._http_lan("GET", "/v1/health")
                self.assertEqual(st_get, 200)
                self.assertEqual(m_once.call_count, 2)
                self.assertEqual(m_res.call_count, 2)

            # POST must NEVER retry after _http_lan_once fails
            with mock.patch.object(
                t_lan, "_http_lan_once", side_effect=pico_cu.PicoCuError("timed out after sending POST")
            ) as m_once_post, mock.patch.object(
                t_lan, "resolve_lan_endpoint", return_value=("198.51.100.99", 18768)
            ) as m_res_post:
                with self.assertRaises(pico_cu.PicoCuError):
                    t_lan._http_lan("POST", "/v1/action", json_body={"type": "tap", "x": 10, "y": 20})
                self.assertEqual(m_once_post.call_count, 1)
                self.assertEqual(m_res_post.call_count, 1)

    def test_discovery_v2_hmac_verification_port_range_and_redaction(self):
        token = "01234567" * 8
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
                    "model": "PICO Example",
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

    def test_lan_discovery_requires_an_unambiguous_verified_cache(self):
        token = "a1b2" + "c3d4" * 14 + "9f0e"
        self.assertEqual("SHA256-118c3f9a", pico_cu._mask_token(token))
        with tempfile.TemporaryDirectory() as td, mock.patch.dict(os.environ, {"PICOCU_TOKEN": token}):
            endpoint = Path(td) / "endpoint"
            transport = pico_cu.Transport("local", endpoint_file=endpoint)
            pico_cu.save_lan_endpoint(endpoint, {"host": "192.0.2.1"})
            devices = [{"host": ip, "authenticated": True} for ip in ("192.0.2.22", "192.0.2.66")]
            with mock.patch.object(pico_cu, "discover_lan_devices", return_value=devices):
                with self.assertRaisesRegex(pico_cu.PicoCuError, "--lan-host"):
                    transport.resolve_lan_endpoint()
                with redirect_stdout(io.StringIO()) as out:
                    pico_cu.cmd_lan_discover(transport, argparse.Namespace(timeout=1, no_cache=False, show_ip=False))
                self.assertFalse(json.loads(out.getvalue())["cached"])
            with mock.patch.object(pico_cu, "discover_lan_devices", return_value=devices[:1]) as discover:
                for _ in range(2):
                    self.assertEqual(("192.0.2.22", 18768), transport.resolve_lan_endpoint())
                discover.assert_called_once()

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

    def test_lan_key_dispatches_canonical_global_action_once(self):
        aliases = {
            "back": ("back", "KEYCODE_BACK", "4"),
            "home": ("Home", "keycode_home", "3"),
            "recents": ("recents", "app-switch", "KEYCODE_APP_SWITCH", "KEYCODE_RECENT_APPS", "187", "312"),
            "notifications": ("notifications", "KEYCODE_NOTIFICATION", "83"),
            "quick_settings": ("quick_settings", "KEYCODE_QUICK_SETTINGS", "quick-settings", "qs"),
        }
        with mock.patch.object(pico_cu.Transport, "adb_shell") as shell, \
             mock.patch.object(pico_cu.Transport, "_http_adb") as adb, \
             mock.patch.object(pico_cu.Transport, "_http_lan", return_value=(200, {}, b'{"ok":true}')) as lan:
            for action, keys in aliases.items():
                for key in keys:
                    with self.subTest(key=key), redirect_stdout(io.StringIO()):
                        lan.reset_mock()
                        self.assertEqual(0, pico_cu.main(["--target", "pico-lan", "key", key]))
                        lan.assert_called_once()
                        self.assertEqual(lan.call_args.args, ("POST", "/v1/action"))
                        self.assertEqual(lan.call_args.kwargs["json_body"], {"type": "global", "globalAction": action})
            lan.reset_mock()
            denial = {"ok": False, "errorCode": "EMERGENCY_STOPPED"}
            lan.return_value = (423, {}, json.dumps(denial).encode())
            with redirect_stdout(io.StringIO()) as out:
                self.assertEqual(1, pico_cu.main(["--transport", "lan", "key", "back"]))
            lan.assert_called_once()
            self.assertEqual(denial, json.loads(out.getvalue()))
            shell.assert_not_called()
            adb.assert_not_called()

    def test_key_rejects_raw_lan_events_and_keeps_adb_passthrough(self):
        with mock.patch.object(pico_cu.Transport, "adb_shell", return_value="") as shell, \
             mock.patch.object(pico_cu.Transport, "http") as http:
            for key in ("KEYCODE_VOLUME_UP", "26", "KEYCODE_3", "KEYCODE_4", "BUTTON_B"):
                with redirect_stderr(io.StringIO()) as err:
                    self.assertEqual(2, pico_cu.main(["--target", "pico-lan", "key", key]))
                message = json.loads(err.getvalue())["error"]
                self.assertIn(key, message)
                self.assertIn("quick_settings", message)
                self.assertIn("--transport adb", message)
            shell.assert_not_called()
            with redirect_stdout(io.StringIO()) as out:
                self.assertEqual(0, pico_cu.main(["--transport", "adb", "key", "BUTTON_B"]))
            shell.assert_called_once_with("input keyevent BUTTON_B")
            self.assertEqual("BUTTON_B", json.loads(out.getvalue())["keycode"])
            http.assert_not_called()

    def test_shot_rejects_transparent_http_200_and_bridge_error_without_overwriting(self):
        bridge_error = {"ok": False, "code": -10, "errorCode": "SCREENSHOT_TRANSPARENT_FRAME", "retryable": False}
        with tempfile.TemporaryDirectory() as td, mock.patch.object(pico_cu.Transport, "http") as http:
            dest = Path(td) / "shot.png"
            dest.write_bytes(b"previous")
            for mode in ("display", "auto"):
                for status, mime, body in (
                    (200, "image/png", rgba_png()),
                    (500, "application/json", json.dumps(bridge_error).encode()),
                ):
                    with self.subTest(mode=mode, status=status), redirect_stdout(io.StringIO()) as out:
                        http.return_value = status, {"content-type": mime}, body
                        args = ["--target", "pico-lan", "shot", "--mode", mode, "-o", str(dest)]
                        self.assertEqual(1, pico_cu.main(args))
                        error = json.loads(out.getvalue())
                        self.assertEqual(-10, error["code"])
                        self.assertEqual("SCREENSHOT_TRANSPARENT_FRAME", error["errorCode"])
                        self.assertFalse(error["retryable"])
                        self.assertIn("全透明空帧", error["hint"])
                        self.assertIn("--target pico shot --mode pico-xr --cleanup", error["hint"])
                        self.assertEqual(b"previous", dest.read_bytes())

    def test_shot_accepts_single_faint_pixel_and_transparent_partial_frames(self):
        with tempfile.TemporaryDirectory() as td, mock.patch.object(pico_cu.Transport, "http") as http:
            dest = Path(td) / "shot.png"
            args = ["--target", "pico-lan", "shot", "-o", str(dest)]
            for extra, headers, image in (
                (["--mode", "display"], {}, rgba_png(1)),
                (["--mode", "window"], {}, rgba_png()),
                (["--zoom", "0,0,16,16"], {}, rgba_png()),
                (["--diff"], {"x-picocu-diff-mode": "roi"}, rgba_png()),
            ):
                with self.subTest(extra=extra), redirect_stdout(io.StringIO()):
                    http.return_value = 200, {"content-type": "image/png", **headers}, image
                    self.assertEqual(0, pico_cu.main(args + extra))
                    self.assertEqual(image, dest.read_bytes())

    def test_pico_xr_failures_have_distinct_recovery_hints_and_drop_raw_traces(self):
        with tempfile.TemporaryDirectory() as td, mock.patch.object(pico_cu.Transport, "_resolve_adb_token", return_value=None), \
                mock.patch.object(pico_cu, "_run_homewin_ps") as remote, mock.patch.object(pico_cu.Transport, "http") as http:
            dest = Path(td) / "shot.jpg"
            args = ["--target", "pico", "shot", "--mode", "pico-xr", "--cleanup", "-o", str(dest)]
            for code, stage, detail, hint in (
                ("PICO_XR_ENTRY_MISSING", "trigger", "未找到系统截图入口", "快捷项"),
                ("PICO_XR_ENTRY_NOT_VISIBLE", "trigger", "不可见", "遮挡弹窗"),
                ("PICO_XR_DCIM_UNAVAILABLE", "trigger", "尚未触发", "存储访问权限"),
                ("PICO_XR_FILE_TIMEOUT", "wait_file", "新文件落盘超时", "存储空间"),
                ("PICO_XR_PULL_FAILED", "pull", "拉取失败", "ADB"),
            ):
                with self.subTest(code=code), redirect_stderr(io.StringIO()) as err:
                    trace = base64.b64encode(b"private trace").decode()
                    remote.return_value = 0, (
                        f"===XR_ERR==={code}===XR_ERR_END===\n===XR_TRACE==={trace}===XR_TRACE_END==="
                    ), ""
                    self.assertEqual(2, pico_cu.main(args))
                    result = json.loads(err.getvalue())
                    self.assertEqual(code, result["errorCode"])
                    self.assertEqual(stage, result["stage"])
                    self.assertIn(detail, result["error"])
                    self.assertIn(hint, result["hint"])
                    self.assertNotIn("private trace", err.getvalue())
                    self.assertFalse(dest.exists())
            http.assert_not_called()
            script = remote.call_args.args[0]
            self.assertIn("visibleOnly=$false", script)
            self.assertNotIn("XR_TRACE", script)
            self.assertLess(script.index("PICO_XR_ENTRY_NOT_VISIBLE"), script.index("$latestName = ''"))
            self.assertLess(script.index("PICO_XR_ENTRY_MISSING"), script.index("$latestName = ''"))
            self.assertGreater(script.index("PICO_XR_FILE_TIMEOUT"), script.index("if (-not $latestName)"))
            wait = script.split("===PICOCU_STAGE===XR_WAIT===")[1].split("===PICOCU_STAGE===XR_PULL===")[0]
            self.assertNotIn("Invoke-XrClick", wait)
            self.assertIn("$before.ContainsKey($name)", wait)
            self.assertIn(base64.b64encode(pico_cu.XR_STABLE_SIZE_SH.encode()).decode(), wait)
            self.assertIn("$timer.ElapsedMilliseconds -lt 25000", wait)
            self.assertLess(script.index("$origBytes -ne $stableBytes"), script.index("rm -f"))

    def test_pico_xr_stability_probe_rejects_empty_growing_and_paused_files(self):
        # Execute the actual shell probe locally. Replace sleep with deterministic writes.
        image = rgba_png(255)
        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / "Screen capture.png"
            finished = Path(td) / "ready"
            finished.write_bytes(image)
            for initial, change, expected in (
                (b"", ":", ""),
                (image[:-2], ":", ""),
                (image, 'cat "$ready" >> "$file"', ""),
                (image, 'rm -f "$file"', ""),
                (image, ":", str(len(image))),
                (image[:-2], 'if [ "$attempt" = 3 ]; then cp "$ready" "$file"; fi', str(len(image))),
                (b"\xff\xd8test\xff\xd9", ":", "8"),
            ):
                with self.subTest(size=len(initial), change=change):
                    path.write_bytes(initial)
                    script = 'file=$1\nready=$2\nsleep() { ' + change + '; }\n'
                    proc = subprocess.run(
                        ["sh", "-s", "--", str(path), str(finished)],
                        input=script + pico_cu.XR_STABLE_SIZE_SH, text=True, capture_output=True, check=True,
                    )
                    self.assertEqual(expected, proc.stdout.strip())

    @mock.patch.object(pico_cu, "DEFAULT_SSH_HOST", "relay.example.org")
    def test_ssh_timeout_sources_bounds_and_budget(self):
        done = subprocess.CompletedProcess(["ssh"], 0, stdout=b"===PICOCU_START===\n", stderr=b"")

        def run_with(env, override=None):
            with mock.patch.dict(os.environ, env), mock.patch.object(pico_cu, "_ssh_timeout_override", override), \
                    mock.patch.object(subprocess, "run", return_value=done) as run:
                pico_cu._run_homewin_ps("unused", timeout=40)
            cmd = run.call_args.args[0]
            connect = next(part for part in cmd if part.startswith("ConnectTimeout="))
            return int(connect.split("=")[1]), run.call_args.kwargs["timeout"]

        self.assertEqual((30, 70), run_with({"PICOCU_SSH_TIMEOUT": ""}))
        self.assertEqual((45, 85), run_with({"PICOCU_SSH_TIMEOUT": "45"}))
        self.assertEqual((60, 100), run_with({"PICOCU_SSH_TIMEOUT": "45"}, 60))
        for bad in ("4", "121", "1.5", "nan", "-20", "private-value"):
            with self.subTest(bad=bad), mock.patch.dict(os.environ, {"PICOCU_SSH_TIMEOUT": bad}), \
                    mock.patch.object(subprocess, "run") as run:
                with self.assertRaisesRegex(pico_cu.PicoCuError, "PICOCU_SSH_TIMEOUT") as ctx:
                    pico_cu._run_homewin_ps("unused")
                self.assertNotIn("private-value", str(ctx.exception))
                run.assert_not_called()
                with redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                    pico_cu.build_parser().parse_args(["--ssh-timeout", bad, "status"])

    @mock.patch.object(pico_cu, "DEFAULT_SSH_HOST", "relay.example.org")
    def test_tunnel_failures_report_stage_without_addresses_or_lan_retry(self):
        ready = pico_cu.RELAY_READY_MARKER.encode() + b"\n===PICOCU_START===\n"
        adb = b"===ADB_STATUS===%s===ADB_STATUS_END===\n"
        private = b"private-user" + b"@relay.example.org: "
        cases = (
            (255, b"", b"ssh: connect to host relay.example.org port 22: Connection timed out", "jump_host_timeout", "handshake_timeout"),
            (255, b"", b"Connection timed out during banner exchange", "jump_host_timeout", "handshake_timeout"),
            (255, b"", b"channel 0: open failed: connect failed: Connection timed out\nstdio forwarding failed", "relay_host_unreachable", "network_unreachable"),
            (255, b"", private + b"Permission denied (publickey).", "relay_host_unreachable", "auth_failed"),
            (255, b"", b"Host key verification failed.", "relay_host_unreachable", "host_key_rejected"),
            (255, b"", b"bind: Address already in use", "forward_bind_failed", "ssh_failed"),
            (11, ready + adb % b"FORWARD_FAILED", b"", "forward_bind_failed", None),
            (10, ready + adb % b"NO_DEVICE", b"", "adb_target_offline", None),
            (13, ready + adb % b"UNAUTHORIZED", b"", "adb_unauthorized", None),
        )
        for rc, stdout, stderr, stage, reason in cases:
            proc = subprocess.CompletedProcess(["ssh"], rc, stdout=stdout, stderr=stderr)
            with self.subTest(stage=stage, reason=reason), redirect_stderr(io.StringIO()) as err, \
                    mock.patch.object(pico_cu.Transport, "_resolve_adb_token", return_value=None), \
                    mock.patch.object(subprocess, "run", return_value=proc):
                self.assertEqual(2, pico_cu.main(["--target", "pico", "--transport", "adb", "--ssh-timeout", "20", "windows"]))
                report = json.loads(err.getvalue())
                self.assertEqual((stage, stage.upper(), reason), (report["stage"], report["errorCode"], report.get("reason")))
                self.assertFalse(report["ok"])
                self.assertTrue(report["hint"])
                self.assertEqual(20 if reason else None, report.get("sshTimeoutSeconds"))
                for secret in ("relay.example.org", "private-user", "port 22"):
                    self.assertNotIn(secret, err.getvalue())

        # LAN requests of relay targets use the same SSH hop, so a failed login must not start another one.
        t = pico_cu.Transport("pico", transport="auto")
        with mock.patch.object(t, "_resolve_adb_token", return_value=None), \
                mock.patch.object(subprocess, "run", side_effect=subprocess.TimeoutExpired(["ssh"], 5)), \
                mock.patch.object(t, "_http_lan") as lan, self.assertRaises(pico_cu.TunnelError) as ctx:
            t.http("GET", "/v1/health")
        lan.assert_not_called()
        self.assertEqual("jump_host_timeout", ctx.exception.diagnosis["stage"])

        # When ADB is offline and LAN fails too, keep the ADB diagnosis.
        offline = pico_cu.AdbUnavailableError("offline")
        offline.diagnosis = pico_cu.tunnel_error("adb_target_offline")
        with mock.patch.object(t, "_http_adb", side_effect=offline), \
                mock.patch.object(t, "_http_lan", side_effect=pico_cu.PicoCuError("lan failed")), \
                self.assertRaisesRegex(pico_cu.PicoCuError, "lan failed") as ctx:
            t.http("GET", "/v1/health")
        self.assertEqual("adb_target_offline", ctx.exception.diagnosis["stage"])

        for snippet in (pico_cu._ps_resolve_serial_snippet("pico", None), pico_cu._ps_resolve_serial_snippet("pico", "SERIAL")):
            self.assertIn("UNAUTHORIZED", snippet)
            self.assertEqual(snippet.count("{"), snippet.count("}"))
            self.assertNotIn("{{", snippet)

    @mock.patch.object(pico_cu, "DEFAULT_SSH_HOST", "relay.example.org")
    def test_pico_xr_timeouts_are_classified_from_safe_progress_markers(self):
        with tempfile.TemporaryDirectory() as td, mock.patch.object(pico_cu.Transport, "_resolve_adb_token", return_value=None):
            dest = Path(td) / "existing.jpg"
            dest.write_bytes(b"previous")
            for progress, expected in (
                (b"", "JUMP_HOST_TIMEOUT"),
                (b"===PICOCU_STAGE===RELAY_READY===", "PICO_XR_REQUEST_FAILED"),
                (b"===PICOCU_STAGE===XR_WAIT===", "PICO_XR_FILE_TIMEOUT"),
                (b"===PICOCU_STAGE===XR_WAIT===\n===PICOCU_STAGE===XR_PULL===", "PICO_XR_PULL_FAILED"),
            ):
                timeout = subprocess.TimeoutExpired("ssh", 75, output=progress + b"private trace")
                with self.subTest(expected=expected), redirect_stderr(io.StringIO()) as err, \
                        mock.patch.object(subprocess, "run", side_effect=timeout):
                    self.assertEqual(2, pico_cu.main(["--target", "pico", "shot", "--mode", "pico-xr", "-o", str(dest)]))
                    self.assertEqual(expected, json.loads(err.getvalue())["errorCode"])
                    self.assertNotIn("private trace", err.getvalue())
                    self.assertEqual(b"previous", dest.read_bytes())

    def test_pico_xr_kind_uses_original_dimensions_and_reports_scaled_size(self):
        with tempfile.TemporaryDirectory() as td, mock.patch.object(pico_cu.Transport, "_resolve_adb_token", return_value=None), \
                mock.patch.object(pico_cu, "_run_homewin_ps") as remote:
            dest = Path(td) / "shot.png"
            for original, sent, kind in (
                ("2622x1664", "1280x812", "window_hint"),
                ("2560x1440", "1280x720", "fov_hint"),
                ("2048x2048", "1280x1280", "unknown"),
            ):
                width, height = map(int, sent.split("x"))
                image = rgba_png(255, width, height)
                fields = {
                    "FILE": "/sdcard/DCIM/Screenshots/shot.png",
                    "ORIG": "40960", "ORIG_SIZE": original, "SIZE": sent, "CLEANED": "1",
                    "BYTES": str(len(image)), "B64": base64.b64encode(image).decode(),
                }
                raw = "\n".join(f"===XR_{k}==={v}===XR_{k}_END===" for k, v in fields.items())
                remote.return_value = 0, raw, ""
                with self.subTest(original=original), redirect_stdout(io.StringIO()) as out:
                    self.assertEqual(0, pico_cu.main(["--target", "pico", "shot", "--mode", "pico-xr", "--cleanup", "-o", str(dest)]))
                    meta = json.loads(out.getvalue())
                    self.assertEqual("pico-xr", meta["mode"])
                    self.assertEqual(kind, meta["capture_kind"])
                    self.assertEqual((width, height), (meta["width"], meta["height"]))
                    self.assertEqual(original, f"{meta['origWidth']}x{meta['origHeight']}")
                    self.assertEqual(40960, meta["origBytes"])
                    self.assertTrue(meta["cleanedUp"])
                    self.assertEqual(image, dest.read_bytes())

    def test_pico_xr_rejects_corrupt_or_truncated_output_before_replacing_previous_image(self):
        with tempfile.TemporaryDirectory() as td:
            dest = Path(td) / "shot.png"
            dest.write_bytes(b"previous")
            image = rgba_png(255)
            for encoded, n in (
                ("", 0),
                ("%%%", 3),
                (base64.b64encode(image[:-8]).decode(), len(image) - 8),
                (base64.b64encode(image).decode(), len(image) + 1),
            ):
                raw = (
                    "===XR_ORIG===400===XR_ORIG_END===\n===XR_ORIG_SIZE===2x5===XR_ORIG_SIZE_END===\n"
                    f"===XR_SIZE===2x5===XR_SIZE_END===\n===XR_BYTES==={n}===XR_BYTES_END===\n"
                    f"===XR_B64==={encoded}===XR_B64_END==="
                )
                with self.subTest(n=n), redirect_stderr(io.StringIO()) as err:
                    self.assertEqual(2, pico_cu._save_xr_shot(raw, dest, 0))
                    self.assertEqual("PICO_XR_PULL_FAILED", json.loads(err.getvalue())["errorCode"])
                    self.assertEqual(b"previous", dest.read_bytes())

    def test_lan_shot_preserves_android_errors_and_never_overwrites_previous_image(self):
        with tempfile.TemporaryDirectory() as td, mock.patch.object(pico_cu.Transport, "_http_lan") as lan:
            dest = Path(td) / "shot.png"
            dest.write_bytes(b"previous")
            args = ["--target", "pico-lan", "shot", "--mode", "window", "--window", "7", "-o", str(dest)]
            errors = [
                (500, {"ok": False, "error": "INTERNAL_ERROR"}, "--mode display"),
                (500, {"code": 1, "error": "window(7) capture failed: INTERNAL_ERROR (code=1)"}, "--mode auto"),
                (403, {"code": 2, "errorCode": "ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS"}, "权限"),
                (429, {"code": 3, "errorCode": "ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT", "retryable": True}, "间隔"),
                (400, {"code": 4, "errorCode": "ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY"}, "--display"),
                (400, {"code": 5, "errorCode": "ERROR_TAKE_SCREENSHOT_INVALID_WINDOW"}, "--window"),
                (403, {"code": 403, "screenshotCode": 6, "errorCode": "SENSITIVE_SCREEN_BLOCKED",
                       "ruleId": "window.flag_secure", "retryable": False}, "FLAG_SECURE"),
                (504, {"code": -4, "errorCode": "SCREENSHOT_TIMEOUT"}, "超时"),
                (200, {"code": -8, "errorCode": "SCREENSHOT_ENCODE_FAILED", "ok": False}, "--max-width"),
            ]
            for status, error, hint in errors:
                with self.subTest(status=status, error=error), redirect_stdout(io.StringIO()) as out:
                    lan.reset_mock()
                    lan.return_value = (status, {"content-type": "application/json"}, json.dumps(error).encode())
                    self.assertEqual(1, pico_cu.main(args))
                    lan.assert_called_once()
                    self.assertEqual(lan.call_args.args, ("GET", "/v1/screenshot"))
                    self.assertEqual(lan.call_args.kwargs["query"]["mode"], "window")
                    self.assertEqual(lan.call_args.kwargs["query"]["windowId"], 7)
                    actual = json.loads(out.getvalue())
                    self.assertIn(hint, actual.pop("hint", ""))
                    self.assertEqual(actual, error)
                    self.assertEqual(dest.read_bytes(), b"previous")

    def test_lan_shot_fallback_metadata_reaches_cli_even_on_unchanged_frame(self):
        with tempfile.TemporaryDirectory() as td, mock.patch.object(pico_cu.Transport, "_http_lan") as lan:
            dest = Path(td) / "shot.png"
            args = ["--target", "pico-lan", "shot", "--mode", "auto", "--diff", "-o", str(dest)]
            fallback = "window(7) capture failed: ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR (code=1)"
            headers = {"x-picocu-mode": "display", "x-picocu-fallback": fallback}
            for mime, body in (("image/png", b"frame"), ("application/json", b'{"ok":true,"unchanged":true}')):
                lan.return_value = (200, {**headers, "content-type": mime}, body)
                with redirect_stdout(io.StringIO()) as out:
                    self.assertEqual(0, pico_cu.main(args))
                meta = json.loads(out.getvalue())
                self.assertEqual("display", meta["mode"])
                self.assertEqual(fallback, meta["fallback"])
                self.assertEqual(dest.read_bytes(), b"frame")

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
            t = pico_cu.Transport("pico-lan", lan_host="198.51.100.50", token_file=tok_file)

            with mock.patch.object(t, "_resolve_verified_lan_endpoint_for_upload", return_value=("198.51.100.50", 18768)), \
                 mock.patch.object(pico_cu, "_scp_to_homewin", return_value=None), \
                 mock.patch.object(pico_cu, "_run_homewin_ps", side_effect=pico_cu.SubprocessTimeoutError("timed out")), \
                 mock.patch.object(pico_cu, "_cleanup_homewin_temp_file") as m_clean:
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
            t = pico_cu.Transport("pico-lan", lan_host="198.51.100.20")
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
            parsed = json.loads(out_txt)
            self.assertEqual("SHA256-" + hashlib.sha256(secret_tok.encode()).hexdigest()[:8], parsed["tokenPreview"])
            self.assertNotIn(secret_tok[:6], parsed["tokenPreview"])
            self.assertNotIn(secret_tok[-6:], parsed["tokenPreview"])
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
            pico_cu.save_lan_endpoint(ep_file, {"host": "203.0.113.77", "port": 18768, "model": "PICO Example", "version": "0.2.1"})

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
            self.assertNotIn("203.0.113.77", out_txt)
            self.assertNotIn(secret_tok, out_txt)
            parsed = json.loads(out_txt)
            self.assertEqual(parsed["lan"]["cachedEndpoint"]["hostMasked"], "203.0.*.*")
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
            t = pico_cu.Transport("pico-lan", lan_host="198.51.100.20")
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

        def fake_ps(script, timeout=40, secrets_to_redact=()):
            captured_scripts.append(script)
            return (
                0,
                "===PICOCU_START===\n===ADB_STATUS===OK===ADB_STATUS_END===\n"
                "===CURL_RC===0===CURL_RC_END===\n===HTTP_CODE===200===HTTP_CODE_END===\n",
                "",
            )

        t = pico_cu.Transport("pico")
        with mock.patch.object(t, "_resolve_adb_token", return_value="a" * 64), \
             mock.patch.object(pico_cu, "_run_homewin_ps", side_effect=fake_ps):
            t._http_adb("GET", "/v1/health")
            t._http_lan_once("198.51.100.20", 18768, "GET", "/v1/health", None, "a" * 64, 10)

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


class LocalXrTest(unittest.TestCase):
    """Run the CLI with a fake ADB, loopback HTTP responses and a virtual clock."""

    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.dest = self.root / "out" / "capture.png"
        self.adb = self.root / "platform tools" / "adb"
        self.executable(self.adb)
        self.enterContext(mock.patch.dict(os.environ, {
            "PICOCU_ADB": str(self.adb), "PICOCU_TOKEN": "", "PATH": str(self.root / "bin"),
            "ANDROID_HOME": str(self.root / "sdk"),
        }))
        self.enterContext(mock.patch.object(Path, "home", return_value=self.root))
        self.enterContext(mock.patch.object(pico_cu, "_run_homewin_ps", side_effect=AssertionError("SSH")))
        self.enterContext(mock.patch.object(pico_cu.Transport, "_http_lan", side_effect=AssertionError("LAN")))
        self.enterContext(mock.patch.object(pico_cu, "_run_subprocess_safe", side_effect=self.run_command))
        self.clock = self.enterContext(mock.patch.object(pico_cu, "time"))
        self.now = 0.0
        self.clock.monotonic.side_effect = lambda: self.now
        self.clock.sleep.side_effect = self.advance
        self.opener = self.enterContext(mock.patch.object(pico_cu._NO_PROXY_OPENER, "open"))
        response = self.opener.return_value.__enter__.return_value
        response.status = 200
        response.read.return_value = b'{"ok":true,"action":"click_node"}'
        self.serial = "192.0.2.1:5555"
        self.states = iter([b"device"])
        self.forward_results = iter([])
        self.forward_list = (0, (self.serial + " tcp:18767 tcp:18765\n").encode(), b"")
        self.calls = []
        self.photo = rgba_png(255, 16, 9)
        self.path = "/sdcard/DCIM/Screenshots/Screen (1).PNG"
        self.names = b"old.jpg\r\nScreen (1).PNG\r\n"
        self.listings = iter([b"old.jpg\r\n"])
        self.probes = iter([])
        self.pull_rc = 0
        self.rm_rc = 0

    @staticmethod
    def executable(path):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("#!/bin/sh\nexit 1\n")
        path.chmod(0o700)

    def advance(self, seconds):
        self.now += seconds

    def run_command(self, cmd, *, timeout, label):
        if cmd[0] == str(self.root / "bin/ffmpeg"):
            self.assertIn("scale=1280:-1", cmd)
            Path(cmd[-1]).write_bytes(self.scaled)
            return 0, b"", b""
        self.assertEqual(str(self.adb), cmd[0])
        if cmd[1] == "connect":
            self.assertEqual(["connect", self.serial], cmd[1:])
            self.calls.append(cmd[1:])
            return 0, b"check state for actual result", b""
        self.assertEqual(["-s", self.serial], cmd[1:3])
        args = cmd[3:]
        self.calls.append(args)
        if args == ["get-state"]:
            state = next(self.states)
            return int(state != b"device"), state, b""
        if args == ["forward", "tcp:18767", "tcp:18765"]:
            return next(self.forward_results, 0), b"", b"private trace"
        if args == ["forward", "--list"]:
            return self.forward_list
        if args[0] == "pull":
            self.assertEqual(self.path, args[1])
            if self.pull_rc is None:
                raise pico_cu.SubprocessTimeoutError("private trace")
            Path(args[2]).write_bytes(self.photo)
            return self.pull_rc, b"", b"private trace"
        self.assertEqual("shell", args[0])
        command = args[1]
        if command.startswith("run-as "):
            return 0, b"a" * 64, b""
        if "ls -1t /sdcard/DCIM/Screenshots" in command:
            names = next(self.listings, self.names)
            if names is None:
                return 1, b"", b"private trace"
            return 0, names, b""
        if command.startswith("echo "):
            self.assertEqual(pico_cu.XR_STABLE_SIZE_SH, base64.b64decode(command.split()[1]).decode())
            self.assertTrue(command.endswith(f"| base64 -d | sh -s -- '{self.path}'"))
            return 0, next(self.probes, str(len(self.photo)).encode()), b""
        if command.startswith("rm "):
            self.assertEqual(f"rm -f '{self.path}'", command)
            self.assertTrue(self.dest.is_file())
            return self.rm_rc, b"", b""
        if command.startswith("am broadcast"):
            self.assertIn("android.intent.action.MEDIA_SCANNER_SCAN_FILE", command)
            self.assertIn("file:///sdcard/DCIM/Screenshots/Screen%20%281%29.PNG", command)
            return 0, b"", b""
        self.fail(f"Unexpected command {args!r}")

    def shot(self, *extra, expected=None, output=True):
        args = ["--target", "local", "--serial", self.serial, "--token-file", str(self.root / "token"),
                "shot", "--mode", "pico-xr", *extra]
        if output:
            args.extend(["-o", str(self.dest)])
        with redirect_stdout(io.StringIO()) as out, redirect_stderr(io.StringIO()) as err:
            rc = pico_cu.main(args)
        self.assertEqual(2 if expected else 0, rc, err.getvalue())
        self.assertEqual("", out.getvalue() if expected else err.getvalue())
        raw = err.getvalue() if expected else out.getvalue()
        self.assertNotIn(self.serial, raw)
        self.assertNotIn("private trace", raw)
        self.assertNotIn("a" * 64, raw)
        result = json.loads(raw)
        if expected:
            self.assertEqual(expected, (result["stage"], result["errorCode"]))
            self.assertFalse(result["ok"])
            self.assertTrue(result["hint"])
            self.assertFalse(any(args[1].startswith("rm ") for args in self.calls if args[0] == "shell"))
        return result

    def test_adb_search_order_and_executable_check(self):
        candidates = [self.adb, self.root / "bin/adb", self.root / ".local/bin/adb",
                      self.root / "sdk/platform-tools/adb"]
        for path in candidates:
            self.executable(path)
        for path in candidates:
            self.assertEqual(str(path), pico_cu._resolve_local_adb())
            path.chmod(0o600)
        with self.assertRaises(pico_cu.AdbUnavailableError):
            pico_cu._resolve_local_adb()

    def test_wireless_reconnect_and_authenticated_capture_cleanup(self):
        self.states = iter([b"offline", b"device"])
        meta = self.shot("--cleanup")
        self.assertEqual([["get-state"], ["connect", self.serial], ["get-state"]], self.calls[:3])
        self.assertIn("ls -1t", self.calls[3][1])
        self.assertIn(["forward", "tcp:18767", "tcp:18765"], self.calls)
        self.assertEqual(2, self.opener.call_count)
        probe = self.opener.call_args_list[0].args[0]
        self.assertEqual("GET", probe.get_method())
        self.assertEqual("http://127.0.0.1:18767/v1/ping", probe.full_url)
        self.assertIsNone(probe.get_header("Authorization"))
        req = self.opener.call_args.args[0]
        self.assertEqual("http://127.0.0.1:18767/v1/action", req.full_url)
        self.assertEqual("Bearer " + "a" * 64, req.get_header("Authorization"))
        self.assertEqual({"type": "click_node", "query": {"pkg": "com.picoxr.systemui", "desc": "截屏"},
                          "fallbackTap": False}, json.loads(req.data))
        self.assertEqual("pull", self.calls[-3][0])
        self.assertTrue(self.calls[-2][1].startswith("rm "))
        self.assertTrue(self.calls[-1][1].startswith("am broadcast"))
        self.assertEqual(self.photo, self.dest.read_bytes())
        self.assertEqual({
            "ok": True, "mode": "pico-xr", "capture_kind": "fov_hint",
            "width": 16, "height": 9, "origWidth": 16, "origHeight": 9,
            "output": str(self.dest.resolve()), "deviceFile": self.path,
            "origBytes": len(self.photo), "bytes": len(self.photo), "maxWidth": 1280, "cleanedUp": True,
        }, meta)

    def test_usb_retries_list_and_probe_without_retrigger_or_cleanup(self):
        self.serial = "USB01"
        self.listings = iter([b"old.jpg\n", None, b"OLD.JPG\n../other.png\nbad'file.jpg\nshot.jpg.tmp\n"])
        self.probes = iter([b"0", b"", b"partial"])
        meta = self.shot("--max-width", "0")
        self.assertFalse(meta["cleanedUp"])
        self.assertEqual(0, meta["maxWidth"])
        self.assertEqual("pull", self.calls[-1][0])
        self.assertFalse(any(args[0] == "connect" for args in self.calls))
        self.assertEqual(6, self.clock.sleep.call_count)
        self.assertEqual(["GET", "POST"], self.http_methods())

    def test_scaled_jpeg_uses_original_window_hint(self):
        # APP1 with a small payload followed by a progressive JPEG SOF.
        self.photo = (b"\xff\xd8\xff\xe1\x00\x06demo\xff\xc2\x00\x0b\x08"
                      + struct.pack(">HH", 1664, 2622) + b"\x01\x01\x11\x00\xff\xd9")
        self.path = "/sdcard/DCIM/Screenshots/new.jpeg"
        self.names = b"new.jpeg\n"
        self.executable(self.root / "bin/ffmpeg")
        self.scaled = rgba_png(255, 1280, 812)
        meta = self.shot()
        self.assertEqual("window_hint", meta["capture_kind"])
        self.assertEqual((2622, 1664), (meta["origWidth"], meta["origHeight"]))
        self.assertEqual((1280, 812), (meta["width"], meta["height"]))
        self.assertEqual(len(self.photo), meta["origBytes"])
        self.assertEqual(len(self.scaled), meta["bytes"])
        self.assertEqual(self.scaled, self.dest.read_bytes())

    def test_local_output_can_be_omitted_and_unscaled_original_is_retained(self):
        self.photo = rgba_png(255, 1400, 40)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(self.root)
        meta = self.shot(output=False)
        dest = Path(meta["output"])
        self.assertEqual(self.root.resolve(), dest.parent)
        self.assertTrue(dest.match("pico-xr-*.png"))
        self.assertEqual(self.photo, dest.read_bytes())
        self.assertEqual("unknown", meta["capture_kind"])
        self.assertEqual(1400, meta["width"])
        self.assertFalse(any(args[0] == "connect" for args in self.calls))

    def test_cleanup_failure_keeps_the_saved_file_and_skips_broadcast(self):
        self.rm_rc = 1
        self.assertFalse(self.shot("--cleanup")["cleanedUp"])
        self.assertTrue(self.calls[-1][1].startswith("rm "))
        self.assertEqual(self.photo, self.dest.read_bytes())

    def test_adb_only_capture_rejects_lan_and_http_options_before_connecting(self):
        for target, flags, extra in (("pico-lan", [], []), ("local", ["--transport", "lan"], []),
                                     ("local", [], ["--diff"]), ("local", [], ["--zoom", "0,0,32,32"])):
            with self.subTest(target=target, extra=extra), redirect_stderr(io.StringIO()) as err:
                args = ["--target", target, *flags, "shot", "--mode", "pico-xr", "-o", str(self.dest), *extra]
                self.assertEqual(2, pico_cu.main(args))
                self.assertFalse(json.loads(err.getvalue())["ok"])
                self.assertEqual([], self.calls)
                self.opener.assert_not_called()

    def test_cached_token_still_selects_wireless_device_before_forward(self):
        self.states = iter([b"offline", b"device"])
        token = self.root / "token"
        token.write_text("a" * 64)
        transport = pico_cu.Transport("local", serial=self.serial, token_file=token)
        transport.http("GET", "/v1/health")
        self.assertEqual([["get-state"], ["connect", self.serial], ["get-state"],
                          ["forward", "tcp:18767", "tcp:18765"]], self.calls)

    def http_methods(self):
        return [call.args[0].get_method() for call in self.opener.call_args_list]

    def test_bridge_probe_rebinds_and_triggers_once_after_disconnect(self):
        for exc, code in (
            (urllib.error.URLError(ConnectionRefusedError("private trace")), "BRIDGE_UNREACHABLE"),
            (http.client.RemoteDisconnected("private trace"), "BRIDGE_CONNECTION_CLOSED"),
            (urllib.error.URLError(ConnectionResetError("private trace")), "BRIDGE_CONNECTION_CLOSED"),
        ):
            with self.subTest(code=code, exc=type(exc)):
                self.calls.clear()
                self.states = iter([b"device"])
                self.listings = iter([b"old.jpg\n"])
                self.opener.reset_mock()
                self.opener.side_effect = [exc, mock.DEFAULT, mock.DEFAULT]
                meta = self.shot("--cleanup", "--max-width", "0")
                self.assertEqual(["GET", "GET", "POST"], self.http_methods())
                self.assertEqual(3, self.calls.count(["forward", "tcp:18767", "tcp:18765"]))
                self.assertEqual({"phase": "probe", "forwardStatus": "established",
                                  "hostPort": 18767, "devicePort": 18765, "retryCount": 1,
                                  "firstErrorCode": code}, meta["bridge"])
                self.assertTrue(meta["cleanedUp"])
                self.assertEqual(self.photo, self.dest.read_bytes())

    def test_persistent_disconnect_stops_at_probe_with_forward_and_health_hints(self):
        for exc, code in (
            (ConnectionRefusedError("private trace"), "BRIDGE_UNREACHABLE"),
            (http.client.RemoteDisconnected("private trace"), "BRIDGE_CONNECTION_CLOSED"),
            (ConnectionResetError("private trace"), "BRIDGE_CONNECTION_CLOSED"),
        ):
            with self.subTest(code=code, exc=type(exc)):
                self.states = iter([b"device"])
                self.calls.clear()
                self.opener.reset_mock()
                self.opener.side_effect = exc
                result = self.shot("--cleanup", "--max-width", "0", expected=("trigger", code))
                self.assertEqual(["GET", "GET"], self.http_methods())
                self.assertEqual(2, self.calls.count(["forward", "tcp:18767", "tcp:18765"]))
                self.assertEqual("probe", result["bridge"]["phase"])
                self.assertEqual(1, result["bridge"]["retryCount"])
                self.assertEqual("matched", result["bridge"]["forwardMapping"])
                for text in ("adb forward --list", "tcp:18767 tcp:18765", "无障碍", "health"):
                    self.assertIn(text, result["hint"])
                self.assertFalse(self.dest.exists())

    def test_forward_mapping_distinguishes_missing_wrong_and_unavailable_without_listing_ids(self):
        for rc, rows, mapping in (
            (0, b"other tcp:18766 tcp:18765\n", "missing"),
            (0, b"other tcp:18767 tcp:18765\n", "mismatch"),
            (0, (self.serial + " tcp:18767 tcp:18766\n").encode(), "mismatch"),
            (1, b"", "unknown"),
        ):
            with self.subTest(mapping=mapping):
                self.states = iter([b"device"])
                self.forward_list = (rc, rows, b"private trace")
                self.opener.side_effect = http.client.RemoteDisconnected("private trace")
                result = self.shot(expected=("trigger", "BRIDGE_CONNECTION_CLOSED"))
                self.assertEqual(mapping, result["bridge"]["forwardMapping"])
                self.assertNotIn("other", str(result))
                self.assertEqual(["forward", "--list"], self.calls[-1])

    def test_forward_failure_before_probe_or_during_recovery(self):
        for results, retries in (([1], 0), ([0, 1], 1)):
            with self.subTest(retries=retries):
                self.states = iter([b"device"])
                self.forward_results = iter(results)
                self.opener.reset_mock()
                self.opener.side_effect = ConnectionResetError("private trace")
                result = self.shot("--cleanup", expected=("trigger", "ADB_FORWARD_FAILED"))
                self.assertEqual(["GET"] * retries, self.http_methods())
                details = result["bridge"]
                self.assertEqual(("forward", "failed", retries),
                                 (details["phase"], details["forwardStatus"], details["retryCount"]))
                if retries:
                    self.assertEqual("BRIDGE_CONNECTION_CLOSED", details["firstErrorCode"])

    def test_only_refused_action_is_retried_and_uses_the_same_selector(self):
        self.opener.side_effect = [mock.DEFAULT, urllib.error.URLError(ConnectionRefusedError()), mock.DEFAULT]
        result = self.shot("--max-width", "0")
        self.assertEqual(["GET", "POST", "POST"], self.http_methods())
        requests = [call.args[0] for call in self.opener.call_args_list[1:]]
        self.assertEqual(requests[0].data, requests[1].data)
        self.assertEqual("action", result["bridge"]["phase"])
        self.assertEqual("BRIDGE_UNREACHABLE", result["bridge"]["firstErrorCode"])

    def test_uncertain_action_never_replays_and_recovery_budget_spans_the_shot(self):
        for failures, code, retries in (
            ([mock.DEFAULT, http.client.RemoteDisconnected("private trace")], "BRIDGE_CONNECTION_CLOSED", 0),
            ([mock.DEFAULT, ConnectionResetError("private trace")], "BRIDGE_CONNECTION_CLOSED", 0),
            ([mock.DEFAULT, http.client.IncompleteRead(b"private trace")], "BRIDGE_CONNECTION_CLOSED", 0),
            ([ConnectionResetError(), mock.DEFAULT, ConnectionRefusedError()], "BRIDGE_UNREACHABLE", 1),
        ):
            with self.subTest(code=code, retries=retries):
                self.states = iter([b"device"])
                self.opener.reset_mock()
                self.opener.side_effect = failures
                result = self.shot("--cleanup", expected=("trigger", code))
                self.assertEqual(["GET"] * (retries + 1) + ["POST"], self.http_methods())
                self.assertEqual("action", result["bridge"]["phase"])
                self.assertEqual(retries, result["bridge"]["retryCount"])
                if code == "BRIDGE_CONNECTION_CLOSED":
                    self.assertIn("相册", result["hint"])
                self.assertFalse(any(cmd[0] == "pull" for cmd in self.calls))

    def test_recovering_read_only_wait_keeps_previous_actions_single(self):
        response = self.opener.return_value.__enter__.return_value
        response.read.side_effect = [
            b'{"ok":true}', b'{"ok":false,"action":"click_node"}', b'{"ok":false,"action":"click_node"}',
            b'{"ok":true,"action":"click_node"}', ConnectionResetError(), b'{"ok":true,"matched":true}',
            b'{"ok":true,"action":"click_node"}',
        ]
        result = self.shot()
        self.assertEqual("wait", result["bridge"]["phase"])
        self.assertEqual(["ping", "action", "action", "action", "wait", "wait", "action"],
                         [call.args[0].full_url.rsplit("/", 1)[-1] for call in self.opener.call_args_list])

    def test_legacy_ping_404_allows_capture_and_invalid_probe_stops_before_click(self):
        self.opener.side_effect = [urllib.error.HTTPError("url", 404, "", {}, io.BytesIO()), mock.DEFAULT]
        self.shot()
        self.assertEqual(["GET", "POST"], self.http_methods())
        for body in (b"private trace", b'{"ok":true,"service":"other"}', b'{"ok":false}'):
            with self.subTest(body=body):
                self.states = iter([b"device"])
                self.opener.reset_mock()
                self.opener.side_effect = None
                self.opener.return_value.__enter__.return_value.read.return_value = body
                result = self.shot("--cleanup", expected=("trigger", "BRIDGE_PROBE_FAILED"))
                self.assertEqual(["GET"], self.http_methods())
                self.assertEqual(0, result["bridge"]["retryCount"])

    def test_local_health_diagnoses_disconnect_and_preserves_recovered_window_status(self):
        self.opener.return_value.__enter__.return_value.read.return_value = (
            b'{"ok":true,"serviceConnected":true,"windowCount":0,"serviceLifecycle":{"bindCount":2}}'
        )
        for command, second, rc, code in (
            ("health", ConnectionResetError("private trace"), 2, "BRIDGE_CONNECTION_CLOSED"),
            ("status", mock.DEFAULT, 1, "ACCESSIBILITY_WINDOWS_EMPTY"),
        ):
            with self.subTest(command=command), redirect_stdout(io.StringIO()) as out, redirect_stderr(io.StringIO()) as err:
                self.states = iter([b"device"])
                self.opener.reset_mock()
                self.opener.side_effect = [ConnectionRefusedError("private trace"), second]
                args = ["--target", "local", "--serial", self.serial, "--token-file", str(self.root / "token"), command]
                self.assertEqual(rc, pico_cu.main(args))
                raw = err.getvalue() if rc == 2 else out.getvalue()
                self.assertNotIn(self.serial, raw)
                self.assertNotIn("private trace", raw)
                result = json.loads(raw)
                self.assertEqual(code, result["errorCode"])
                self.assertEqual("health", result["bridge"]["phase"])
                self.assertEqual("BRIDGE_UNREACHABLE", result["bridge"]["firstErrorCode"])
                self.assertEqual(["GET", "GET"], self.http_methods())
                if rc == 1:
                    self.assertEqual(2, result["serviceLifecycle"]["bindCount"])
                else:
                    self.assertEqual("health", result["stage"])

    def test_failed_connection_and_dcim_errors_stop_before_trigger(self):
        for serial, states, connects in (("usb", [b"offline"], 0), (self.serial, [b"", b"offline"], 1),
                                         (self.serial, [b"device"], 0)):
            with self.subTest(serial=serial, states=states):
                self.serial = serial
                self.states = iter(states)
                self.calls.clear()
                self.listings = iter([None])
                self.shot("--cleanup", expected=("trigger", "PICO_XR_DCIM_UNAVAILABLE"))
                self.assertEqual(connects, self.calls.count(["connect", serial]))
                self.opener.assert_not_called()

    def test_control_center_waits_before_clicking_capture(self):
        miss = (400, {}, b'{"ok":false,"action":"click_node"}')
        ok = (200, {}, b'{"ok":true,"action":"click_node"}')
        replies = [(200, {}, b'{"ok":true}'), miss, miss, ok, (408, {}, b'{"ok":false,"matched":false}'),
                   ok, (200, {}, b'{"ok":true,"matched":true}'), ok]
        with mock.patch.object(pico_cu.Transport, "http", side_effect=replies) as http:
            self.shot()
        actions = [call.kwargs["json_body"] for call in http.call_args_list[1:]]
        self.assertEqual([2000, 3000], [actions[i]["timeoutMs"] for i in (3, 5)])
        self.assertEqual("电量", actions[2]["query"]["descContains"])
        self.assertEqual("ScreenCapture", actions[-1]["query"]["viewId"])
        self.assertTrue(all(action["fallbackTap"] is False for action in actions if "type" in action))
        self.assertEqual(mock.call(0.6), self.clock.sleep.call_args_list[0])

    def test_hidden_and_missing_entries_are_classified_without_polling_files(self):
        for hidden, code in ((True, "PICO_XR_ENTRY_NOT_VISIBLE"), (False, "PICO_XR_ENTRY_MISSING")):
            def post(method, path, timeout, json_body=None):
                if path == "/v1/ping":
                    return 200, {}, b'{"ok":true}'
                if path == "/v1/action":
                    return 400, {}, b'{"ok":false,"action":"click_node"}'
                self.assertEqual("/v1/wait", path)
                if hidden and json_body.get("visibleOnly") is False:
                    return 200, {}, b'{"ok":true,"matched":true}'
                return 408, {}, b'{"ok":false,"matched":false}'

            with self.subTest(hidden=hidden), mock.patch.object(pico_cu.Transport, "http", side_effect=post):
                self.states = iter([b"device"])
                self.calls.clear()
                self.shot("--cleanup", expected=("trigger", code))
                self.assertEqual(2, len(self.calls))

    def test_trigger_failure_never_replays_a_post(self):
        for failure in ((403, {}, b'{"ok":false,"errorCode":"SENSITIVE_SCREEN_BLOCKED"}'),
                        (200, {}, b"private trace"), (200, {}, b'{"ok":true}'),
                        pico_cu.SubprocessTimeoutError("private trace")):
            replies = [(200, {}, b'{"ok":true}'), failure]
            with self.subTest(failure=failure), mock.patch.object(pico_cu.Transport, "http", side_effect=replies) as http:
                self.states = iter([b"device"])
                self.calls.clear()
                self.shot("--cleanup", expected=("trigger", "PICO_XR_REQUEST_FAILED"))
                self.assertEqual(["GET", "POST"], [call.args[0] for call in http.call_args_list])
                self.assertEqual(2, len(self.calls))

    def test_file_timeout_stops_at_deadline_without_pull_or_retrigger(self):
        self.names = b"old.jpg\n"
        self.shot("--cleanup", expected=("wait_file", "PICO_XR_FILE_TIMEOUT"))
        self.assertAlmostEqual(25.0, self.now)
        self.assertLessEqual(max(call.args[0] for call in self.clock.sleep.call_args_list), 0.8)
        self.assertEqual(["GET", "POST"], self.http_methods())
        self.assertFalse(any(args[0] == "pull" for args in self.calls))
        self.assertFalse(self.dest.exists())

    def test_bad_pull_or_save_keeps_previous_file_and_skips_cleanup(self):
        original = self.photo
        self.dest.parent.mkdir()
        self.dest.write_bytes(b"previous")
        for rc, data, size in ((1, original, len(original)), (None, original, len(original)),
                               (0, original, len(original) + 1),
                               (0, original[:-1], len(original) - 1), (0, b"\xff\xd8\xff\xd9", 4)):
            with self.subTest(rc=rc, size=size):
                self.states = iter([b"device"])
                self.listings = iter([b"old.jpg\n"])
                self.pull_rc, self.photo = rc, data
                self.probes = iter([str(size).encode()])
                self.shot("--cleanup", expected=("pull", "PICO_XR_PULL_FAILED"))
                self.assertEqual(b"previous", self.dest.read_bytes())
        self.states = iter([b"device"])
        self.listings = iter([b"old.jpg\n"])
        self.photo = original
        with mock.patch.object(Path, "replace", side_effect=OSError("private trace")):
            self.shot("--cleanup", expected=("pull", "PICO_XR_PULL_FAILED"))
        self.assertEqual([self.dest], list(self.dest.parent.iterdir()))
        self.assertEqual(b"previous", self.dest.read_bytes())


if __name__ == "__main__":
    unittest.main()
