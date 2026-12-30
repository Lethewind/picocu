"""PicoCU Spatial QA Suite.

Pure Python standard-library spatial UI layout auditing, semantic recording/replay,
baseline visual diffing, and offline single-file HTML reporting for PICO OS / Android XR.
"""

from __future__ import annotations

__version__ = "0.6.5"

from qa.auditor import AuditConfig, AuditResult, Finding, LayoutAuditor
from qa.client import PicoClient, PicoQAError, load_token, sanitize_url
from qa.recorder import FlowRecorder, normalize_events_to_steps
from qa.replayer import FlowReplayer
from qa.reporter import (
    BaselineDiffResult,
    compare_with_baseline,
    generate_html_report,
    parse_image_info,
)

__all__ = [
    "__version__",
    "AuditConfig",
    "AuditResult",
    "Finding",
    "LayoutAuditor",
    "PicoClient",
    "PicoQAError",
    "load_token",
    "sanitize_url",
    "FlowRecorder",
    "normalize_events_to_steps",
    "FlowReplayer",
    "BaselineDiffResult",
    "compare_with_baseline",
    "generate_html_report",
    "parse_image_info",
]
