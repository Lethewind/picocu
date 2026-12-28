"""Regression tests for the release gate, using only synthetic local fixtures."""

import contextlib
import hashlib
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import zipfile

from tools import oss_preflight as preflight


class PreflightTests(unittest.TestCase):
    def test_repository_and_release_contract(self):
        result = subprocess.run(
            [sys.executable, "-B", str(preflight.ROOT / "tools/oss_preflight.py")],
            cwd=preflight.ROOT, capture_output=True, text=True,
        )
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("findings=0", result.stdout)
        workflow = (preflight.ROOT / ".github/workflows/ci.yml").read_text()
        self.assertIn("contents: read", workflow)
        self.assertNotIn("pull_request_target", workflow)
        for line in workflow.splitlines():
            if "uses:" in line:
                self.assertRegex(line, r"@[0-9a-f]{40}$")

    def test_each_class_is_detected_without_a_private_dictionary(self):
        probes = {
            "PII-01": "/home/" + "test-person/work",
            "PII-02": "C:" + "\\Users\\" + "test-person\\work",
            "PII-03": ".".join(("192", "168", "77", "23")),
            "PII-04": "person" + "@example.invalid",
            "PII-05": "node." + "internal",
            "PII-06": "139" + "0" * 8,
            "PII-07": ":".join(["a0"] * 6),
            "PII-08": '\"serial\": \"' + "D" * 12 + '"',
            "SEC-01": "-----BEGIN " + "PRIVATE KEY-----",
            "SEC-02": "Bearer " + "q" * 20,
            "SEC-03": "ghp_" + "Z" * 32,
            "SEC-04": 'token = "' + "q" * 20 + '"',
            "SEC-05": "a" * 64,
        }
        self.assertEqual(set(preflight.RULES), set(probes))
        for rule, value in probes.items():
            audit = preflight.Audit()
            with self.subTest(rule=rule):
                audit.scan_text("example", "ok\n" + value)
                self.assertIn((rule, "example", 2), audit.locations)

    def test_unquoted_configuration_and_adb_arguments(self):
        for field in ("ANDROID_SERIAL=", "adb -s ", "--serial="):
            audit = preflight.Audit()
            audit.scan_text("config", field + "D" * 12 + " shell")
            self.assertEqual(1, audit.findings["PII-08"])
        for field in ("PICOCU_TOKEN", "PICOCU_COPILOT_SECRET", "OPENAI_API_KEY", "password"):
            audit = preflight.Audit()
            audit.scan_text("config", "export " + field + "=" + "Q" * 24)
            self.assertEqual(1, audit.findings["SEC-04"])

    def test_history_checks_both_identities_and_commit_messages(self):
        public = "contributor" + "@users.noreply.github.com"
        for author, committer, expected in ((public, public, 0), ("private", public, 1), (public, "private", 1)):
            audit = preflight.Audit()
            meta = "\n".join([author, committer, "Writer", "Committer", "Bearer " + "Z" * 32])
            with mock.patch.object(preflight, "git", side_effect=[b"revision", meta.encode(), b"", b"", b""]):
                audit.history("main..HEAD")
            self.assertEqual(expected, audit.findings["GIT-IDENTITY"])
            self.assertEqual(1, audit.findings["SEC-02"])

    def test_exceptions_are_exact_and_the_private_list_has_priority(self):
        literal = ".".join(["127", "0", "0", "1"])
        audit = preflight.Audit()
        audit.scan_text("mcp/client.py", literal)
        self.assertFalse(audit.findings)
        audit.scan_text("other.py", literal)
        audit.scan_text("mcp/client.py", literal[:-1] + "2")
        self.assertEqual(2, audit.findings["PII-03"])
        audit = preflight.Audit([literal, "SampleWord"])
        audit.scan_text("mcp/client.py", literal + " sampleWORD")
        self.assertEqual(2, audit.findings["PRIVATE"])

    def test_archive_contents_utf16_filenames_and_bad_checksum(self):
        with tempfile.TemporaryDirectory() as td:
            archive = Path(td) / "sample.apk"
            with zipfile.ZipFile(archive, "w") as apk:
                apk.writestr("assets/private.token", b"")
                apk.writestr("resources.arsc", ("Bearer " + "A" * 20).encode("utf-16le"))
            sums = Path(td) / "SHA256SUMS.txt"
            sums.write_text(hashlib.sha256(archive.read_bytes()).hexdigest() + "  sample.apk\n")
            audit = preflight.Audit()
            audit.artifact(archive)
            audit.artifact(sums)
            self.assertEqual({"SECRET-FILE": 1, "SEC-02": 1}, dict(audit.findings))
            archive.write_bytes(b"changed")
            audit.artifact(sums)
            self.assertEqual(1, audit.findings["CHECKSUM"])

    def test_partial_staging_uses_index_bytes(self):
        audit = preflight.Audit()
        def read(*args):
            if args[0] == "ls-files":
                return b"README.md\0"
            if args[0] == "diff":
                return b"README.md\0"
            self.assertEqual(("show", ":README.md"), args)
            return b"Bearer " + b"q" * 20
        with mock.patch.object(preflight, "git", side_effect=read):
            audit.worktree()
        self.assertEqual(1, audit.findings["SEC-02"])

    def test_scan_errors_and_hits_have_distinct_exit_codes_and_private_output(self):
        with tempfile.TemporaryDirectory() as td, mock.patch.dict(os.environ, {"PRIVATE_DENYLIST": ""}):
            artifact = Path(td) / "note"
            artifact.write_text("Bearer " + "A" * 24)
            with mock.patch.object(preflight.Audit, "worktree"), contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(1, preflight.main(["--artifact", str(artifact)]))
            self.assertNotIn("A" * 24, out.getvalue())
            with contextlib.redirect_stderr(io.StringIO()) as err:
                self.assertEqual(2, preflight.main(["--denylist", str(artifact.parent / "missing")]))
            self.assertNotIn(td, err.getvalue())
