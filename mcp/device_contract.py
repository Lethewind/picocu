"""Health diagnostics and native screenshot metadata shared by the CLI and MCP."""

from __future__ import annotations

import http.client
import math
import re
import struct
import urllib.error
from typing import Any


LOCAL_ADB_PORT = 18767
DEVICE_PORT = 18765
BRIDGE_ERRORS = {
    "ADB_FORWARD_FAILED": "本机 ADB 端口转发失败。",
    "BRIDGE_UNREACHABLE": "本机转发端口拒绝连接。",
    "BRIDGE_CONNECTION_CLOSED": "收到设备端 HTTP 桥接的完整响应前，连接被关闭或重置。",
    "BRIDGE_PROBE_FAILED": "设备端 HTTP 桥接未返回有效的探测响应。",
}
BRIDGE_HEALTH_HINT = (
    "请在头显核对 PicoCU 版本和无障碍服务，必要时重新开启服务，"
    "再运行 pico-cu --target local --serial <serial> health 检查设备端 HTTP 桥接。"
)


SSH_TIMEOUT_DEFAULT = 30
SSH_TIMEOUT_MIN = 5
SSH_TIMEOUT_MAX = 120
# Printed by the relay script before any other work. Its absence means the handshake never finished.
RELAY_READY_MARKER = "===PICOCU_STAGE===RELAY_READY==="
TUNNEL_STAGES = {
    "jump_host_timeout": (
        "SSH 握手在时限内未完成，设备状态未知。",
        "跳板认证较慢时，请用 --ssh-timeout 或 PICOCU_SSH_TIMEOUT 增大握手时限（5 到 120 秒）后重试。",
    ),
    "relay_host_unreachable": (
        "无法通过 SSH 登录中继主机，设备状态未知。",
        "请确认中继主机已开机联网，并核对 SSH 配置、主机指纹和登录密钥。",
    ),
    "forward_bind_failed": (
        "已连上中继主机，但端口转发建立失败。",
        "请在中继主机运行 adb forward --list，检查端口占用后重试。",
    ),
    "adb_target_offline": (
        "已连上中继主机，但 ADB 没有可用的目标设备。",
        "请在中继主机运行 adb devices，必要时重新连接无线 ADB。连接多台设备时用 --serial 指定。",
    ),
    "adb_unauthorized": (
        "已连上中继主机，但设备尚未授权 ADB 调试。",
        "请在头显中允许该中继主机的 ADB 调试请求后重试。",
    ),
}
TUNNEL_REASONS = (
    "handshake_timeout", "auth_failed", "host_key_rejected", "name_resolution_failed",
    "connection_refused", "network_unreachable", "connection_closed", "ssh_failed",
)


def parse_ssh_timeout(raw: Any) -> int:
    """Whole seconds allowed for the SSH handshake, separate from the remote command's own budget."""
    text = str(raw).strip()
    if not re.fullmatch(r"[0-9]{1,4}", text) or not SSH_TIMEOUT_MIN <= int(text) <= SSH_TIMEOUT_MAX:
        raise ValueError(
            f"SSH timeout must be a whole number of seconds from {SSH_TIMEOUT_MIN} to {SSH_TIMEOUT_MAX}"
        )
    return int(text)


def classify_ssh_failure(stderr: str) -> tuple[str, str]:
    """Map OpenSSH output to a fixed (stage, reason). The text names hosts and users, so never return it."""
    text = stderr.lower()

    def has(*needles: str) -> bool:
        return any(needle in text for needle in needles)

    if has("address already in use", "cannot listen to port", "port forwarding failed",
           "could not request local forwarding"):
        return "forward_bind_failed", "ssh_failed"
    # The jump host answered and refused or failed to open the second hop.
    if has("stdio forwarding failed", "open failed: connect failed"):
        return "relay_host_unreachable", "network_unreachable"
    if has("host key verification failed", "remote host identification has changed"):
        return "relay_host_unreachable", "host_key_rejected"
    if has("permission denied", "too many authentication failures"):
        return "relay_host_unreachable", "auth_failed"
    if has("could not resolve hostname"):
        return "relay_host_unreachable", "name_resolution_failed"
    if has("timed out", "timeout"):
        return "jump_host_timeout", "handshake_timeout"
    if has("connection refused"):
        return "relay_host_unreachable", "connection_refused"
    if has("no route to host", "network is unreachable"):
        return "relay_host_unreachable", "network_unreachable"
    if has("connection closed", "connection reset", "kex_exchange_identification"):
        return "relay_host_unreachable", "connection_closed"
    return "relay_host_unreachable", "ssh_failed"


def tunnel_error(stage: str, reason: str | None = None, ssh_timeout: int | None = None) -> dict[str, Any]:
    message, hint = TUNNEL_STAGES[stage]
    result: dict[str, Any] = {
        "ok": False, "errorCode": stage.upper(), "stage": stage, "error": message, "hint": hint,
    }
    if reason in TUNNEL_REASONS:
        result["reason"] = reason
    if ssh_timeout is not None:
        result["sshTimeoutSeconds"] = ssh_timeout
    return result


WINDOW_ROLES = ("main", "subwindow", "popup", "input_method", "system", "overlay", "unknown")


def window_metadata_error(response: Any) -> tuple[str, str] | None:
    """Bridges before 0.6.5 silently ignore role filters and window-bound gestures, so detect them first."""
    windows = response.get("windows") if isinstance(response, dict) else None
    if not isinstance(windows, list):
        return "WINDOW_METADATA_UNAVAILABLE", "The bridge did not return a window list"
    if not windows:
        return "WINDOW_METADATA_UNAVAILABLE", "The device reported no windows. Run pico-cu status"
    if any(not isinstance(w, dict) or "role" not in w or "coordinateSpace" not in w for w in windows):
        return "WINDOW_METADATA_UNAVAILABLE", "Window roles and window-bound gestures require PicoCU 0.6.5 on the device"
    return None


def has_window_bound_gesture(steps: list[dict[str, Any]]) -> bool:
    """True when a batch binds coordinates to a window, which older devices would drop or misread."""
    for step in steps:
        query = step.get("query")
        bound = step.get("windowId") is not None or (isinstance(query, dict) and query.get("windowId") is not None)
        if bound and (step.get("x") is not None or step.get("x1") is not None):
            return True
    return False


def window_gesture_error(response: Any, window_id: int) -> tuple[str, str] | None:
    """Preflight only. The device repeats this check and also validates display and points."""
    error = window_metadata_error(response)
    if error:
        return error
    window = next((w for w in response["windows"] if w.get("id") == window_id), None)
    if window is None:
        return "WINDOW_NOT_FOUND", f"Window {window_id} is not present"
    if window["coordinateSpace"] != "screen":
        return (
            "WINDOW_COORDINATES_NOT_SCREEN",
            f"Window {window_id} does not have confirmed screen coordinates. "
            "Click by selector with windowId instead of x/y",
        )
    return None


def bridge_connection_code(error: BaseException) -> str | None:
    """Classify socket failures without parsing or exposing platform error messages."""
    if isinstance(error, urllib.error.URLError):
        error = error.reason
    if isinstance(error, ConnectionRefusedError):
        return "BRIDGE_UNREACHABLE"
    if isinstance(error, (http.client.RemoteDisconnected, http.client.IncompleteRead, ConnectionResetError, BrokenPipeError)):
        return "BRIDGE_CONNECTION_CLOSED"
    return None


def bridge_details(phase: str, first_error: str | None = None) -> dict[str, Any]:
    """The forward status describes ADB's exit status, independent of HTTP readiness."""
    details = {
        "phase": phase,
        "hostPort": LOCAL_ADB_PORT,
        "devicePort": DEVICE_PORT,
        "forwardStatus": "failed" if phase == "forward" else "established",
        "retryCount": 0,
    }
    if first_error:
        details.update(firstErrorCode=first_error, retryCount=1)
    return details


def bridge_error(code: str, details: dict[str, Any] | None) -> dict[str, Any]:
    forward = f"tcp:{LOCAL_ADB_PORT} tcp:{DEVICE_PORT}"
    if details and details.get("forwardMapping") == "matched":
        hint = f"adb forward --list 已匹配 {forward}。"
    else:
        hint = f"用 adb forward --list 核对所选设备，必要时执行 adb -s <serial> forward {forward}。"
    hint += BRIDGE_HEALTH_HINT
    if code == "BRIDGE_CONNECTION_CLOSED" and details and details["phase"] == "action":
        hint = "点击可能已执行，请先检查头显相册再决定是否重试。" + hint
    result = {"ok": False, "errorCode": code, "error": BRIDGE_ERRORS[code], "hint": hint}
    if details:
        result["bridge"] = details
    return result


def diagnose_health(health: dict[str, Any]) -> dict[str, Any]:
    """Recognize stale connections on older bridges without assuming missing counts are zero."""
    connected = health.get("serviceConnected")
    lifecycle = health.get("serviceLifecycle")
    unbound = health.get("bindingAbnormal") is True or (
        isinstance(lifecycle, dict) and lifecycle.get("bindingAbnormal") is True
    )
    count = health.get("windowCount")
    if connected is False or unbound:
        state = "unhealthy"
        code = "ACCESSIBILITY_SERVICE_UNBOUND"
        hint = "请在系统设置中重新开启 PicoCU 无障碍服务，再运行 pico-cu status。"
    elif connected is True and ((type(count) is int and count == 0) or health.get("windows") == []):
        state = "unhealthy" if health.get("healthStatus") == "unhealthy" else "degraded"
        code = "ACCESSIBILITY_WINDOWS_EMPTY"
        hint = "请唤醒并解锁设备，打开应用窗口后重试 pico-cu status。若仍无窗口，请关闭再开启 PicoCU 无障碍服务。"
    elif health.get("errorCode") == "WINDOW_QUERY_FAILED":
        state = "unhealthy" if health.get("healthStatus") == "unhealthy" else "degraded"
        code = "WINDOW_QUERY_FAILED"
        hint = "请唤醒并解锁设备，打开应用窗口后重试 pico-cu status。"
    elif health.get("healthStatus") in ("degraded", "unhealthy"):
        state = health["healthStatus"]
        code = "ACCESSIBILITY_UNAVAILABLE"
        hint = "请检查 PicoCU 无障碍服务并重试 pico-cu status。"
    else:
        return health
    return {
        **health,
        "ok": False,
        "healthStatus": state,
        "errorCode": health.get("errorCode") or code,
        "hint": health.get("hint") or hint,
    }


XR_ERRORS = {
    "PICO_XR_ENTRY_MISSING": (
        "未找到系统截图入口。",
        "请在控制中心添加“截屏”快捷项，或打开系统截屏工具栏后重试。",
    ),
    "PICO_XR_ENTRY_NOT_VISIBLE": (
        "系统截图入口存在，但当前不可见、被遮挡或无法点击。",
        "请关闭遮挡弹窗，展开控制中心并确保截屏按钮可点击后重试。",
    ),
    "PICO_XR_DCIM_UNAVAILABLE": (
        "无法读取截图目录，尚未触发系统截图。",
        "请检查 ADB 连接和设备的存储访问权限后重试。",
    ),
    "PICO_XR_FILE_TIMEOUT": (
        "已触发系统截图，等待新文件落盘超时。",
        "请检查相册和剩余存储空间，确认截图已保存后再重试。",
    ),
    "PICO_XR_PULL_FAILED": (
        "截图文件拉取失败或收到的图片不完整。",
        "请检查 ADB 连接和本机剩余空间，并在设备相册中核对原图。",
    ),
    "RESPONSE_TOO_LARGE": (
        "截图大小超过主机响应上限。",
        "请减小 maxWidth 并确认本机可用 FFmpeg，或调整主机截图大小上限。",
    ),
    "PICO_XR_REQUEST_FAILED": (
        "系统截图请求失败。",
        "请用 pico-cu status 检查连接、授权、急停及敏感屏状态。",
    ),
}


def xr_capture_kind(width: int, height: int) -> str:
    """Aspect ratios are hints only. The headset chooses its current capture mode."""
    if width > 0 and height > 0:
        ratio = width / height
        if math.isclose(ratio, 2622 / 1664, rel_tol=0.02):
            return "window_hint"
        if math.isclose(ratio, 16 / 9, rel_tol=0.02):
            return "fov_hint"
    return "unknown"


def xr_error(code: str, bridge: dict[str, Any] | None = None) -> dict[str, Any]:
    if code in BRIDGE_ERRORS:
        return {**bridge_error(code, bridge), "stage": "trigger"}
    if code not in XR_ERRORS:
        code = "PICO_XR_REQUEST_FAILED"
    message, hint = XR_ERRORS[code]
    stage = {
        "PICO_XR_FILE_TIMEOUT": "wait_file",
        "PICO_XR_PULL_FAILED": "pull",
        "RESPONSE_TOO_LARGE": "pull",
    }.get(code, "trigger")
    result = {"ok": False, "errorCode": code, "stage": stage, "error": message, "hint": hint}
    if bridge:
        result["bridge"] = bridge
    return result


def xr_image_size(data: bytes) -> tuple[int, int]:
    """Read PNG IHDR or JPEG SOF dimensions without a host image library."""
    if data.startswith(b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR") and len(data) >= 45:
        return struct.unpack_from(">II", data, 16)
    if data.startswith(b"\xff\xd8"):
        # Skip length-prefixed segments, including any thumbnail inside EXIF.
        pos = 2
        while pos + 4 <= len(data) and data[pos] == 0xff:
            marker = data[pos + 1]
            if marker == 0xff:
                pos += 1
                continue
            if marker in (0xda, 0xd9):
                break
            length = struct.unpack_from(">H", data, pos + 2)[0]
            if length < 2 or pos + 2 + length > len(data):
                break
            if 0xc0 <= marker <= 0xcf and marker not in (0xc4, 0xc8, 0xcc) and length >= 7:
                height, width = struct.unpack_from(">HH", data, pos + 5)
                return width, height
            pos += 2 + length
    raise ValueError("Missing XR image dimensions")


def complete_xr_image(data: bytes) -> bool:
    jpeg = data.startswith(b"\xff\xd8") and data.endswith(b"\xff\xd9")
    png = data.startswith(b"\x89PNG\r\n\x1a\n") and data.endswith(b"IEND\xaeB\x60\x82")
    return jpeg or png
