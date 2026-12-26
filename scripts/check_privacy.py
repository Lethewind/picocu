#!/usr/bin/env python3
"""
PicoCU Open-Source Privacy, Secret-Leak & Bilingual README Consistency Checker.

Enforces all regex rules from docs/OPEN_SOURCE_CHECKLIST.md §3.2 using an exact
per-(rule, path, match) allowlist in scripts/privacy_allowlist.json (never directory-wide),
verifies required open-source governance files, and validates README.md / README.zh-CN.md
structural, version, and relative-link consistency.
"""

from __future__ import annotations

import argparse
import ipaddress
import json
import re
import sys
from pathlib import Path
from typing import Any, Dict, List, Set, Tuple

REPO_ROOT = Path(__file__).resolve().parent.parent
ALLOWLIST_REL_PATH = "scripts/privacy_allowlist.json"

SKIP_DIRS = {
    ".git",
    ".gradle",
    ".kotlin",
    "build",
    "__pycache__",
    ".pytest_cache",
    ".idea",
    ".venv",
    "venv",
    "qa-output",
    "recordings",
    "diagnostics",
}

SKIP_SUFFIXES = {
    ".jar",
    ".png",
    ".jpg",
    ".jpeg",
    ".webp",
    ".gif",
    ".ico",
    ".apk",
    ".aab",
    ".dex",
    ".so",
    ".class",
    ".pyc",
    ".pyo",
    ".zip",
    ".tar",
    ".gz",
}

# Rules from docs/OPEN_SOURCE_CHECKLIST.md §3.2 (PCRE2 / Python re compatible)
PRIVACY_RULES: List[Tuple[str, str, re.Pattern[str]]] = [
    ("PII-01", "Linux/macOS personal home directory", re.compile(r"/(?:home|Users)/(?!<user>|user/|runner/)[A-Za-z0-9._-]+")),
    ("PII-02", "Windows personal home directory", re.compile(r"(?i)[A-Z]:\\+Users\\+(?!<user>|Public)[^\\\s\"']+")),
    ("PII-03", "IPv4 address", re.compile(r"(?<![\d.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?![\d.])")),
    ("PII-04", "Email address", re.compile(r"(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b")),
    ("PII-05", "Internal-style hostname", re.compile(r"(?i)\b(?:[a-z0-9-]+\.)+(?:internal|intranet|corp|lan|local)\b")),
    ("PII-06", "Mainland China phone number", re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)")),
    ("PII-07", "MAC address", re.compile(r"(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b")),
    ("PII-08", "ADB/device serial assignment", re.compile(r"(?i)\b(?:serial|device_id|android_id)\b\s*[:=]\s*[\"'][A-Z0-9:_-]{8,}[\"']")),
    ("SEC-01", "Private key header", re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH |ENCRYPTED )?PRIVATE KEY-----")),
    ("SEC-02", "Bearer credential", re.compile(r"(?i)\bBearer\s+[A-Za-z0-9._~+/-]{20,}=*")),
    ("SEC-03", "Platform API key / token", re.compile(r"\b(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,}|sk-[A-Za-z0-9_-]{20,}|AKIA[0-9A-Z]{16})\b")),
    ("SEC-04", "Hardcoded secret assignment", re.compile(r"(?i)\b(?:api[_-]?key|secret|token|password)\b\s*[:=]\s*[\"'][^\"'\s]{12,}[\"']")),
    ("SEC-05", "64-hex digest or token", re.compile(r"\b[0-9a-f]{64}\b")),
]

# Rules that can NEVER be exempted even inside the allowlist JSON itself
HARD_BLOCK_IN_ALLOWLIST = {"PII-01", "PII-02", "PII-04", "PII-06", "PII-07", "SEC-01"}

RFC5737_NETS = (
    ipaddress.ip_network("192.0.2.0/24"),
    ipaddress.ip_network("198.51.100.0/24"),
    ipaddress.ip_network("203.0.113.0/24"),
)

ALWAYS_ALLOWED_IPV4 = {
    "127.0.0.1",
    "127.0.0.0",
    "0.0.0.0",
    "255.255.255.255",
}

CIDR_NETWORK_PREFIXES = (
    "10.0.0.0/8",
    "172.16.0.0/12",
    "192.168.0.0/16",
    "169.254.0.0/16",
)

REQUIRED_GOVERNANCE_FILES = [
    "LICENSE",
    "THIRD_PARTY_NOTICES.md",
    "CONTRIBUTING.md",
    "CODE_OF_CONDUCT.md",
    "CHANGELOG.md",
    "SECURITY.md",
    ".gitignore",
    "README.md",
    "README.zh-CN.md",
]


def is_standard_allowed_ipv4(ip_str: str, line: str) -> bool:
    if ip_str in ALWAYS_ALLOWED_IPV4:
        return True
    try:
        addr = ipaddress.ip_address(ip_str)
    except ValueError:
        return False
    for net in RFC5737_NETS:
        if addr in net:
            return True
    for cidr in CIDR_NETWORK_PREFIXES:
        base = cidr.split("/", 1)[0]
        if ip_str == base and f"{base}/" in line:
            return True
    return False


def load_allowlist(repo_root: Path) -> Tuple[Set[Tuple[str, str, str]], List[str]]:
    errors: List[str] = []
    allow_path = repo_root / ALLOWLIST_REL_PATH
    if not allow_path.is_file():
        return set(), [f"Missing allowlist file: {ALLOWLIST_REL_PATH}"]
    try:
        data = json.loads(allow_path.read_text(encoding="utf-8"))
    except Exception as exc:
        return set(), [f"Invalid JSON in {ALLOWLIST_REL_PATH}: {exc}"]

    entries = data.get("entries")
    if not isinstance(entries, list):
        return set(), [f"{ALLOWLIST_REL_PATH}: 'entries' must be a list"]

    allowed: Set[Tuple[str, str, str]] = set()
    for idx, entry in enumerate(entries):
        if not isinstance(entry, dict):
            errors.append(f"{ALLOWLIST_REL_PATH}: entries[{idx}] must be an object")
            continue
        rule = str(entry.get("rule") or "").strip()
        rel_path = str(entry.get("path") or "").strip()
        match = str(entry.get("match") or "")
        reason = str(entry.get("reason") or "").strip()
        reviewer = str(entry.get("reviewer") or "").strip()

        if not (rule and rel_path and match and reason and reviewer):
            errors.append(f"{ALLOWLIST_REL_PATH}: entries[{idx}] missing required fields (rule/path/match/reason/reviewer)")
            continue
        if "*" in rel_path or rel_path.endswith("/"):
            errors.append(f"{ALLOWLIST_REL_PATH}: entries[{idx}] directory/glob allowlisting is forbidden: {rel_path}")
            continue
        if not (repo_root / rel_path).is_file():
            errors.append(f"{ALLOWLIST_REL_PATH}: entries[{idx}] points to missing file: {rel_path}")
            continue
        allowed.add((rule, rel_path, match))
    return allowed, errors


def iter_repo_files(repo_root: Path) -> List[Path]:
    files: List[Path] = []
    for path in sorted(repo_root.rglob("*")):
        if not path.is_file():
            continue
        rel_parts = path.relative_to(repo_root).parts
        if any(part in SKIP_DIRS for part in rel_parts):
            continue
        if path.suffix.lower() in SKIP_SUFFIXES:
            continue
        files.append(path)
    return files


def scan_privacy(
    repo_root: Path,
    allowed: Set[Tuple[str, str, str]],
    denylist_terms: List[str],
) -> Tuple[List[str], int, int]:
    violations: List[str] = []
    files_scanned = 0
    allowlisted_hits = 0

    for path in iter_repo_files(repo_root):
        rel = path.relative_to(repo_root).as_posix()
        try:
            text = path.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue
        files_scanned += 1

        for lineno, line in enumerate(text.splitlines(), 1):
            for rule_id, rule_desc, pattern in PRIVACY_RULES:
                if rel == ALLOWLIST_REL_PATH and rule_id not in HARD_BLOCK_IN_ALLOWLIST:
                    continue
                for m in pattern.finditer(line):
                    matched = m.group(0)
                    if rule_id == "PII-03" and is_standard_allowed_ipv4(matched, line):
                        continue
                    if (rule_id, rel, matched) in allowed:
                        allowlisted_hits += 1
                        continue
                    violations.append(
                        f"[{rule_id}] {rel}:{lineno} ({rule_desc}): {matched!r}"
                    )

            if denylist_terms:
                lower_line = line.lower()
                for term in denylist_terms:
                    if term.lower() in lower_line:
                        violations.append(f"[DENYLIST] {rel}:{lineno}: matched forbidden term {term!r}")

    return violations, files_scanned, allowlisted_hits


def _extract_h2_headings(md_text: str) -> List[str]:
    headings: List[str] = []
    in_fence = False
    for line in md_text.splitlines():
        stripped = line.strip()
        if stripped.startswith("```"):
            in_fence = not in_fence
            continue
        if not in_fence and line.startswith("## "):
            headings.append(line[3:].strip())
    return headings


def _extract_relative_links(md_text: str) -> List[str]:
    links: List[str] = []
    in_fence = False
    link_re = re.compile(r"\[[^\]]+\]\(([^)]+)\)")
    for line in md_text.splitlines():
        stripped = line.strip()
        if stripped.startswith("```"):
            in_fence = not in_fence
            continue
        if in_fence:
            continue
        for m in link_re.finditer(line):
            target = m.group(1).strip()
            if not target or target.startswith(("http://", "https://", "mailto:", "#")):
                continue
            links.append(target.split("#", 1)[0])
    return links


def check_governance_and_readmes(repo_root: Path) -> List[str]:
    errors: List[str] = []

    for rel in REQUIRED_GOVERNANCE_FILES:
        if not (repo_root / rel).is_file():
            errors.append(f"[GOVERNANCE] Missing required file: {rel}")

    license_path = repo_root / "LICENSE"
    if license_path.is_file():
        lic_txt = license_path.read_text(encoding="utf-8")
        if "MIT License" not in lic_txt or "Copyright (c) 2026 Lethewind" not in lic_txt:
            errors.append("[GOVERNANCE] LICENSE must contain MIT License and 'Copyright (c) 2026 Lethewind'")

    en_path = repo_root / "README.md"
    zh_path = repo_root / "README.zh-CN.md"
    if not (en_path.is_file() and zh_path.is_file()):
        return errors

    en_txt = en_path.read_text(encoding="utf-8")
    zh_txt = zh_path.read_text(encoding="utf-8")

    # Cross-links near the top
    en_head = "\n".join(en_txt.splitlines()[:10])
    zh_head = "\n".join(zh_txt.splitlines()[:10])
    if "README.zh-CN.md" not in en_head:
        errors.append("[README] README.md must link to README.zh-CN.md at the top")
    if "README.md" not in zh_head:
        errors.append("[README] README.zh-CN.md must link to README.md at the top")

    # H2 section count and numbered order alignment
    en_h2 = _extract_h2_headings(en_txt)
    zh_h2 = _extract_h2_headings(zh_txt)
    if len(en_h2) != len(zh_h2):
        errors.append(f"[README] H2 heading count mismatch: README.md has {len(en_h2)}, README.zh-CN.md has {len(zh_h2)}")
    elif len(en_h2) < 10:
        errors.append(f"[README] Expected at least 10 H2 sections, found {len(en_h2)}")
    else:
        num_re = re.compile(r"^(\d+)\.\s+")
        for idx, (h_en, h_zh) in enumerate(zip(en_h2, zh_h2), 1):
            m_en = num_re.match(h_en)
            m_zh = num_re.match(h_zh)
            if not (m_en and m_zh and int(m_en.group(1)) == idx and int(m_zh.group(1)) == idx):
                errors.append(f"[README] H2 section #{idx} numbering mismatch: {h_en!r} vs {h_zh!r}")

    # Version consistency against app/build.gradle
    gradle_path = repo_root / "app" / "build.gradle"
    if gradle_path.is_file():
        m_ver = re.search(r'versionName\s+["\']([^"\']+)["\']', gradle_path.read_text(encoding="utf-8"))
        if m_ver:
            ver = m_ver.group(1)
            if f"v{ver}" not in en_txt:
                errors.append(f"[README] README.md missing version v{ver}")
            if f"v{ver}" not in zh_txt:
                errors.append(f"[README] README.zh-CN.md missing version v{ver}")

    # Ecosystem cross-links
    for repo_url in ("https://github.com/Lethewind/pico-type", "https://github.com/Lethewind/bilispace"):
        if repo_url not in en_txt:
            errors.append(f"[README] README.md missing ecosystem link: {repo_url}")
        if repo_url not in zh_txt:
            errors.append(f"[README] README.zh-CN.md missing ecosystem link: {repo_url}")

    # Verify all relative links resolve
    for name, content in (("README.md", en_txt), ("README.zh-CN.md", zh_txt)):
        for rel_target in _extract_relative_links(content):
            if not (repo_root / rel_target).exists():
                errors.append(f"[README] Broken relative link in {name}: {rel_target}")

    return errors


def load_denylist(path_str: str | None) -> List[str]:
    if not path_str:
        return []
    p = Path(path_str).expanduser()
    if not p.is_file():
        raise FileNotFoundError(f"Denylist file not found: {p}")
    terms: List[str] = []
    for raw in p.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if line and not line.startswith("#"):
            terms.append(line)
    return terms


def main(argv: List[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="PicoCU privacy & bilingual README checker")
    parser.add_argument("--root", default=str(REPO_ROOT), help="Repository root directory")
    parser.add_argument("--denylist", help="Optional external denylist file (kept outside repository)")
    args = parser.parse_args(argv)

    repo_root = Path(args.root).resolve()
    try:
        denylist_terms = load_denylist(args.denylist)
    except FileNotFoundError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    allowed, allow_errors = load_allowlist(repo_root)
    privacy_violations, files_scanned, allowlisted_hits = scan_privacy(repo_root, allowed, denylist_terms)
    doc_errors = check_governance_and_readmes(repo_root)

    all_errors = allow_errors + privacy_violations + doc_errors
    summary: Dict[str, Any] = {
        "ok": len(all_errors) == 0,
        "filesScanned": files_scanned,
        "allowlistEntries": len(allowed),
        "allowlistedHits": allowlisted_hits,
        "violations": len(privacy_violations),
        "docErrors": len(doc_errors),
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))

    if all_errors:
        for err in all_errors:
            print(f"FAIL: {err}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
