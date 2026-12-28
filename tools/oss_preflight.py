#!/usr/bin/env python3
"""Offline privacy and release checks. Print locations and rule IDs, never matching data."""

from __future__ import annotations

import argparse
import collections
import hashlib
import io
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
ALLOWLIST = "tools/oss_allowlist.tsv"
CHECKSUMS = "gradle/dependencies.sha256"
OCTET = r"(?:25[0-5]|2[0-4]\d|1?\d?\d)"
RULES = {
    "PII-01": r"/(?:home|Users)/(?!<user>|user/|runner/)[\w.-]+",
    "PII-02": r"""(?i)[A-Z]:[\\/]+Users[\\/]+(?!<user>|Public[\\/])[^\\/\s"']+""",
    "PII-03": rf"(?<![\d.])(?:{OCTET}\.){{3}}{OCTET}(?![\d.])",
    "PII-04": r"(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b",
    "PII-05": r"(?i)\b(?:[a-z0-9-]+\.)+(?:internal|intranet|corp|lan|local)\b",
    "PII-06": r"(?<!\d)1[3-9]\d{9}(?!\d)",
    "PII-07": r"(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b",
    "PII-08": (
        r"""(?im)(?:\b(?:(?:android|picocu)_)?(?:serial|device_id|android_id)\b["']?\s*[:=]\s*"""
        r"""|--serial[= ]+|\badb(?:\.exe)?\s+-s\s+)["']?[A-Z0-9:_-]{8,}(?=$|[\s"',';])"""
    ),
    "SEC-01": r"-----BEGIN (?:RSA |EC |OPENSSH |ENCRYPTED |DSA )?PRIVATE KEY-----",
    "SEC-02": r"(?i)\bBearer\s+[A-Za-z0-9._~+/-]{20,}=*",
    "SEC-03": r"\b(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,}|sk-[A-Za-z0-9_-]{20,}|AKIA[0-9A-Z]{16})\b",
    "SEC-04": (
        r"""(?im)\b(?:(?:picocu(?:_copilot)?|openai|anthropic)_)?(?:api[_-]?key|secret|token|password)"""
        r"""\b["']?\s*[:=]\s*(?:["'][^"'\s]{12,}["']|[A-Z0-9_~+/-]{12,}={0,2}(?=\s*(?:$|#)))"""
    ),
    "SEC-05": r"\b[0-9a-fA-F]{64}\b",
}
PATTERNS = {key: re.compile(value) for key, value in RULES.items()}
SECRET_PATH = re.compile(r"(?i)(?:\.(?:jks|keystore|p12|pem|key|token|secret)|(?:^|/)keystore\.properties|(?:^|/)\.env(?!\.example$).*)$")
NOREPLY = re.compile(r"(?i)(?:\d+\+)?[a-z0-9][a-z0-9-]*(?:\[bot\])?@users\.noreply\.github\.com")
EXAMPLE_EMAIL = re.compile(r"(?i)[\w.+-]+@example\.(?:com|org|net)")
ZIP_TYPES = {".apk", ".aar", ".jar", ".zip", ".aab"}


def git(*args):
    return subprocess.check_output(["git", "-C", str(ROOT), *args], stderr=subprocess.PIPE)


def dex_strings(data):
    # A DEX string starts with a variable-length UTF-16 count. Treating that
    # prefix as text can change both a hostname and a token boundary.
    count, base = struct.unpack_from("<II", data, 56)
    if count > len(data) // 4 or base + count * 4 > len(data):
        raise ValueError("Bad DEX index")
    for i in range(count):
        pos = struct.unpack_from("<I", data, base + 4 * i)[0]
        while pos < len(data) and data[pos] & 0x80:
            pos += 1
        start = pos + 1
        end = data.index(b"\x00", start)
        yield data[start:end].decode("utf-8", "replace")


def load_allowlist():
    allowed = set()
    for line in (ROOT / ALLOWLIST).read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#"):
            continue
        rule, path, literals, reason, reviewer = line.split("\t")
        if rule not in {"PII-03", "PII-05", "SEC-05"} or not reason or not reviewer or "*" in path:
            raise ValueError("Invalid allowlist")
        for literal in literals.split():
            if not PATTERNS[rule].fullmatch(literal):
                raise ValueError("Invalid allowlist value")
            allowed.add((rule, path, literal))
            allowed.add((rule, ALLOWLIST, literal))
    return allowed


class Audit:
    def __init__(self, denylist=()):
        self.allowed = load_allowlist()
        self.denied = [word.casefold() for word in denylist if word]
        self.counts = collections.Counter()
        self.findings = collections.Counter()
        self.locations = []
        self.approved = 0

    def fail(self, rule, path, line=0):
        self.findings[rule] += 1
        if len(self.locations) < 20:
            self.locations.append((rule, path, line))

    def scan_text(self, path, text):
        for rule, pattern in PATTERNS.items():
            for match in pattern.finditer(text):
                value = match.group()
                if ((rule, path, value) in self.allowed
                        or (rule == "PII-04" and (NOREPLY.fullmatch(value) or EXAMPLE_EMAIL.fullmatch(value)))):
                    self.approved += 1
                    continue
                self.fail(rule, path, text.count("\n", 0, match.start()) + 1)
        if self.denied:
            folded = text.casefold()
            for word in self.denied:
                if word in folded:
                    self.fail("PRIVATE", path)

    def scan_file(self, path, data, depth=0):
        self.scan_text(path, path)
        if SECRET_PATH.search(path):
            self.fail("SECRET-FILE", "<filename>")
        suffix = Path(path).suffix.lower()
        if suffix in ZIP_TYPES:
            if depth >= 4:
                raise ValueError("Nested archive limit")
            with zipfile.ZipFile(io.BytesIO(data)) as archive:
                if sum(i.file_size for i in archive.infolist()) > 256 * 1024 * 1024:
                    raise ValueError("Archive expansion limit")
                self.scan_text("<zip-comment>", archive.comment.decode("utf-8", "replace"))
                for info in archive.infolist():
                    if not info.is_dir():
                        self.counts["members"] += 1
                        self.scan_text("<zip-comment>", info.comment.decode("utf-8", "replace"))
                        self.scan_file(path + "!/" + info.filename, archive.read(info), depth + 1)
            return
        if suffix == ".dex" and data.startswith(b"dex\n"):
            self.scan_text(path, "\n".join(dex_strings(data)))
            return
        text = data.decode("utf-8", "replace")
        self.scan_text(path, text)
        if b"\x00" in data:
            # Android binary XML, resources and UTF-16 exports.
            for chunk in re.findall(rb"(?:[\x20-\x7e]\x00){6,}", data):
                self.scan_text(path, chunk.decode("utf-16le"))

    def worktree(self):
        files = git("ls-files", "--cached", "--others", "--exclude-standard", "-z").decode().split("\0")
        for name in filter(None, files):
            path = ROOT / name
            if path.is_symlink():
                self.scan_file(name, os.fsencode(os.readlink(path)))
            elif path.is_file():
                self.scan_file(name, path.read_bytes())
            elif not path.exists():
                continue
            else:
                raise ValueError("Unsupported repository entry")
            self.counts["files"] += 1
        # A partially staged change can differ from both HEAD and the working tree.
        staged = git("diff", "--cached", "--name-only", "--diff-filter=ACMRT", "-z").decode()
        for name in filter(None, staged.split("\0")):
            self.scan_file(name, git("show", ":" + name))
            self.counts["staged"] += 1

    def history(self, revisions):
        if revisions.startswith("-"):
            raise ValueError("Expected a revision or range")
        for oid in git("rev-list", revisions, "--").decode().splitlines():
            meta = git("show", "-s", "--format=%ae%n%ce%n%an%n%cn%n%B", oid).decode("utf-8", "replace")
            for email in meta.split("\n", 2)[:2]:
                if not NOREPLY.fullmatch(email):
                    self.fail("GIT-IDENTITY", "<commit>")
            self.scan_text("<commit>", meta)
            self.counts["commits"] += 1
        # Read each distinct blob once, including data deleted later in the range.
        objects = git("rev-list", "--objects", revisions, "--").decode().splitlines()
        for entry in objects:
            oid, _, name = entry.partition(" ")
            if name and git("cat-file", "-t", oid).strip() == b"blob":
                self.scan_file(name, git("cat-file", "blob", oid))
                self.counts["blobs"] += 1
        tags = git("for-each-ref", "--format=%(refname) %(taggername) %(taggeremail) %(contents)", "refs/tags")
        self.scan_text("<tags>", tags.decode("utf-8", "replace"))
        self.counts["tags"] = len(git("tag", "--list").splitlines())

    def artifact(self, path):
        data = path.read_bytes()
        if path.name == "SHA256SUMS.txt":
            records = data.decode("utf-8").splitlines()
            if not records:
                raise ValueError("Empty checksum file")
            seen = set()
            for line in records:
                digest, filename = line.split("  ", 1)
                target = path.parent / filename
                if (not filename or Path(filename).name != filename or filename in seen or target.is_symlink()
                        or not re.fullmatch("[a-f0-9]{64}", digest)):
                    raise ValueError("Invalid checksum record")
                seen.add(filename)
                if hashlib.sha256(target.read_bytes()).hexdigest() != digest:
                    self.fail("CHECKSUM", path.name)
                else:
                    self.allowed.add(("SEC-05", path.name, digest))
        self.scan_file(path.name, data)
        self.counts["artifacts"] += 1

    def checksums(self, cache=None):
        records = (ROOT / CHECKSUMS).read_text().splitlines()
        if not any(line.endswith("  gradle/wrapper/gradle-wrapper.jar") for line in records):
            self.fail("DEPENDENCY", CHECKSUMS)
        for line in records:
            expected, name = line.split("  ")
            if not re.fullmatch("[a-f0-9]{64}", expected) or not re.fullmatch(r"[\w./-]+", name):
                raise ValueError("Invalid dependency record")
            if Path(name).is_absolute() or ".." in Path(name).parts:
                raise ValueError("Invalid dependency path")
            if name == "gradle/wrapper/gradle-wrapper.jar":
                targets = [ROOT / name]
            elif cache is not None:
                relative = Path(name)
                targets = list((cache / relative.parent).glob("*/" + relative.name))
            else:
                continue
            if not targets or any(hashlib.sha256(p.read_bytes()).hexdigest() != expected for p in targets):
                self.fail("DEPENDENCY", CHECKSUMS)
            self.counts["verified"] += 1

    def compliance(self):
        for name in ("LICENSE", "SECURITY.md", "THIRD_PARTY_NOTICES.md", "CONTRIBUTING.md",
                     "CODE_OF_CONDUCT.md", "CHANGELOG.md", "app/src/main/assets/licenses/Apache-2.0.txt",
                     "app/src/main/assets/licenses/NOTICE.txt"):
            if not (ROOT / name).is_file():
                self.fail("MISSING", name)
        license_text = (ROOT / "LICENSE").read_text()
        if "MIT License" not in license_text or "Permission is hereby granted, free of charge" not in license_text:
            self.fail("LICENSE", "LICENSE")
        ignores = (ROOT / ".gitignore").read_text().splitlines()
        for rule in ("*.jks", "*.keystore", "*.p12", "*.pem", "*.token", ".env*", "!.env.example",
                     "keystore.properties", "qa-output/", "recordings/", "diagnostics/"):
            if rule not in ignores:
                self.fail("IGNORE", ".gitignore")
        gradle = (ROOT / "app/build.gradle").read_text()
        version = re.search(r'versionName "([\d.]+)"', gradle)[1]
        if "excludes" in gradle and "META-INF/LICENSE" in gradle:
            self.fail("LICENSE", "app/build.gradle")
        notices = (ROOT / "THIRD_PARTY_NOTICES.md").read_text()
        for dep, ver in re.findall(r"""(?:implementation|testImplementation|classpath)\s+['"]([\w.-]+:[\w.-]+):([\w.-]+)""",
                                   gradle + (ROOT / "build.gradle").read_text()):
            if not any(dep in row and ver in row and "https://" in row for row in notices.splitlines()):
                self.fail("NOTICE", "THIRD_PARTY_NOTICES.md")
        for name in ("README.md", "README.zh-CN.md", "SECURITY.md", "docs/SECURITY.md", "docs/MCP.md",
                     "docs/COPILOT_DESIGN.md", "CHANGELOG.md", "bin/pico-cu", "bin/pico-copilot-bridge",
                     "mcp/client.py", "mcp/server.py", "mcp/__init__.py", "qa/__init__.py"):
            if version not in (ROOT / name).read_text(encoding="utf-8"):
                self.fail("VERSION", name)
        readmes = []
        for page in [*ROOT.glob("*.md"), *(ROOT / "docs").glob("*.md")]:
            body = page.read_text(encoding="utf-8")
            links = []
            for link in re.findall(r"\[[^\]\n]+\]\(([^)\n]+)\)", body):
                if "://" in link or link.startswith("#"):
                    continue
                path = link.partition("#")[0]
                if not (page.parent / path).is_file():
                    self.fail("LINK", page.name)
                if not path.startswith("README"):
                    links.append(link)
            if page.name in ("README.md", "README.zh-CN.md"):
                count = len(re.findall(r"^## ", body, re.M))
                readmes.append((count, sorted(links), re.findall(r"\x60{3}bash\n(.*?)\x60{3}", body, re.S)))
        if len(readmes) != 2 or readmes[0] != readmes[1] or readmes[0][0] != 12:
            self.fail("README", "README.md")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--history", help="Scan all ancestors of a ref or a Git revision range plus local tags")
    parser.add_argument("--artifact", type=Path, action="append", default=[])
    parser.add_argument("--denylist", type=Path, default=os.getenv("PRIVATE_DENYLIST") or None)
    parser.add_argument("--gradle-cache", type=Path, help="Path to Gradle modules-2/files-2.1")
    args = parser.parse_args(argv)
    try:
        words = []
        if args.denylist:
            if ROOT in args.denylist.resolve().parents:
                raise ValueError("Private denylist must be external")
            words = args.denylist.read_text(encoding="utf-8").splitlines()
        audit = Audit(words)
        audit.worktree()
        audit.compliance()
        audit.checksums(args.gradle_cache)
        if args.history:
            audit.history(args.history)
        for path in args.artifact:
            audit.artifact(path)
    except (OSError, ValueError, KeyError, TypeError, struct.error, subprocess.CalledProcessError, zipfile.BadZipFile, RuntimeError) as exc:
        print("Preflight incomplete ({})".format(type(exc).__name__), file=sys.stderr)
        return 2
    print(" ".join("{}={}".format(k, v) for k, v in sorted(audit.counts.items())))
    for rule, path, number in audit.locations:
        # Never echo arbitrary filenames, including those in supplied archives.
        location = hashlib.sha256(path.encode()).hexdigest()[:10]
        print("{} file-id={} line={}".format(rule, location, number))
    print("approved={} findings={} {}".format(audit.approved, sum(audit.findings.values()), dict(audit.findings)))
    return int(bool(audit.findings))


if __name__ == "__main__":
    sys.exit(main())
