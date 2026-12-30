#!/usr/bin/env python3
"""Executable stdio entrypoint for the PicoCU MCP Server."""

from __future__ import annotations

import argparse
import logging
import sys
from pathlib import Path
from typing import List, Optional

# Ensure sibling modules resolve to this repository's mcp/ directory even if a
# third-party 'mcp' package is installed in site-packages.
_MCP_DIR = Path(__file__).resolve().parent
if str(_MCP_DIR) not in sys.path:
    sys.path.insert(0, str(_MCP_DIR))

from client import PicoCuClient, PicoCuError  # noqa: E402
from server import PicoCuMcpServer, SERVER_NAME, SERVER_VERSION  # noqa: E402


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="picocu-mcp",
        description="PicoCU standard MCP Server (JSON-RPC 2.0 over stdio) for PICO OS / Android XR.",
    )
    parser.add_argument(
        "--url",
        help="PicoCU HTTP base URL (overrides PICOCU_URL, default: http://127.0.0.1:18765)",
    )
    parser.add_argument(
        "--token-file",
        help="Path to Bearer token file (overrides PICOCU_TOKEN and PICOCU_TOKEN_FILE)",
    )
    parser.add_argument(
        "--bridge-cmd",
        help="Optional pluggable bridge command (overrides PICOCU_BRIDGE_CMD)",
    )
    parser.add_argument(
        "--timeout",
        type=float,
        help="Default HTTP timeout in seconds (overrides PICOCU_TIMEOUT)",
    )
    parser.add_argument(
        "--ssh-timeout",
        type=int,
        help="SSH handshake limit in seconds for --bridge-cmd, 5-120 (overrides PICOCU_SSH_TIMEOUT, default: 30)",
    )
    parser.add_argument(
        "--allow-install",
        action="store_true",
        default=None,
        help="Enable picocu_install APK upload tool (disabled by default; also enabled by PICOCU_MCP_ALLOW_INSTALL=1)",
    )
    parser.add_argument(
        "--apk-dir",
        help="Optional directory restricting allowed APK paths for picocu_install (overrides PICOCU_MCP_APK_DIR)",
    )
    parser.add_argument(
        "--insecure-tls",
        action="store_true",
        help="Disable TLS certificate verification for self-signed HTTPS LAN bridges",
    )
    parser.add_argument(
        "--log-level",
        default="WARNING",
        choices=["DEBUG", "INFO", "WARNING", "ERROR"],
        help="Stderr log verbosity (never writes to stdout)",
    )
    parser.add_argument(
        "--version",
        action="version",
        version=f"{SERVER_NAME} {SERVER_VERSION}",
    )
    return parser


def main(argv: Optional[List[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    # Strictly log to stderr so stdout remains pure JSON-RPC frames.
    logging.basicConfig(
        stream=sys.stderr,
        level=getattr(logging, args.log_level, logging.WARNING),
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    )

    try:
        client = PicoCuClient(
            base_url=args.url,
            token_file=args.token_file,
            bridge_cmd=args.bridge_cmd,
            timeout=args.timeout,
            ssh_timeout=args.ssh_timeout,
            insecure_tls=args.insecure_tls,
            allow_install=True if args.allow_install else None,
            apk_dir=args.apk_dir,
        )
    except PicoCuError as exc:
        print(f"picocu-mcp startup error [{exc.code}]: {exc}", file=sys.stderr)
        return 2
    except Exception as exc:
        print(f"picocu-mcp startup error: {type(exc).__name__}", file=sys.stderr)
        return 2

    server = PicoCuMcpServer(client)
    try:
        return server.serve_stdio()
    except KeyboardInterrupt:
        return 0
    except Exception as exc:
        print(f"picocu-mcp runtime error: {type(exc).__name__}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
