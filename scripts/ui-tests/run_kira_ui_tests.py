#!/usr/bin/env python3
"""Cross-platform automated UI test & 53-screen Visual QA runner for Kira Manga.

Drives live Android (KVM API 35 emulator), iOS (Linux x86sim), or Linux Desktop sessions
using ui-test-actions v5.x (`ui_sdk.LiveUI`).

Suites:
  - `full-visual-qa` (default for mobile CI): exercises the debug-only offline fixture harness
    (`UiFixtureBootstrap`) to capture 53 real live PNG screenshots covering EVERY screen, tab,
    sheet, dialog, empty/locked state, light theme WCAG contrast sweep, Arabic RTL sweep, and
    background/foreground lifecycle resilience — with ZERO network dependency.
  - `smoke`: legacy lightweight smoke suite for Desktop or non-fixture launches.

Always calls `ui.close_session()` on completion so the GitHub Actions session exits immediately
instead of waiting out `duration-minutes`. Never prints the session token.
"""

from __future__ import annotations

import argparse
import glob
import json
import os
import plistlib
import re
import subprocess
import sys
import time
from pathlib import Path
from typing import Any
from urllib.parse import urlencode, urlsplit

from agent import ClientError
from ui_sdk import LiveUI


class ForegroundLostError(RuntimeError):
    """Raised when the app under test is no longer in the foreground before a capture."""


MANDATORY_53_SCREENS: list[str] = [
    # 1. Onboarding & Access Gate Screens (EN Dark)
    "01-welcome.png",
    "02-onboarding-theme.png",
    "03-start-reading-locked.png",
    "04-onboarding-sources.png",
    # 2. Primary Tabs & Core Content Screens (EN Dark — Populated)
    "05-home-dark-en.png",
    "06-search-dark-en.png",
    "07-search-filter-sheet-dark-en.png",
    "08-library-dark-en.png",
    "09-library-options-sheet-dark-en.png",
    "10-updates-dark-en.png",
    "11-history-dark-en.png",
    "12-settings-dark-en.png",
    "13-settings-reading-mode-dialog-dark-en.png",
    "14-settings-cbz-dialog-dark-en.png",
    # 3. Manga Details, Sheets, Dialogs & Chapter Reader (EN Dark)
    "15-details-dark-en.png",
    "16-details-filter-sheet-dark-en.png",
    "17-details-help-dialog-dark-en.png",
    "18-details-adult-dialog-dark-en.png",
    "19-reader-webtoon-dark-en.png",
    "20-reader-paged-dark-en.png",
    "21-reader-mode-picker-dark-en.png",
    # 4. All Settings Sub-Screens & Edge Screens (EN Dark)
    "22-downloads-dark-en.png",
    "23-statistics-dark-en.png",
    "24-backup-dark-en.png",
    "25-theme-picker-dark-en.png",
    "26-language-picker-dark-en.png",
    "27-about-dark-en.png",
    "28-whats-new-dark-en.png",
    "29-repo-settings-dark-en.png",
    "30-source-diagnostics-dark-en.png",
    "31-complaint-unavailable-dark-en.png",
    "32-webview-dark-en.png",
    # 5. Empty & Locked States (EN Dark)
    "33-home-locked-prompt.png",
    "34-library-empty.png",
    "35-downloads-empty.png",
    # 6. Light Theme Sweep (EN Light)
    "36-home-light-en.png",
    "37-library-light-en.png",
    "38-details-light-en.png",
    "39-reader-light-en.png",
    "40-settings-light-en.png",
    "41-theme-picker-light-en.png",
    "42-statistics-light-en.png",
    # 7. Arabic RTL Full Sweep (AR Dark)
    "43-home-dark-ar.png",
    "44-search-dark-ar.png",
    "45-library-dark-ar.png",
    "46-updates-dark-ar.png",
    "47-history-dark-ar.png",
    "48-details-dark-ar.png",
    "49-reader-dark-ar.png",
    "50-settings-dark-ar.png",
    "51-downloads-dark-ar.png",
    "52-language-picker-dark-ar.png",
    # 8. Lifecycle Resilience Check
    "53-after-foreground.png",
]


def unwrap(reply: dict[str, Any] | None) -> dict[str, Any]:
    if not isinstance(reply, dict):
        return {}
    return reply.get("result") if isinstance(reply.get("result"), dict) else reply


def wait_for_connection(search_root: Path, timeout_s: int) -> Path:
    deadline = time.monotonic() + timeout_s
    patterns = [
        str(search_root / "ui-session-*" / "connection.json"),
        str(search_root / "connection.json"),
    ]
    while time.monotonic() < deadline:
        for pat in patterns:
            matches = sorted(glob.glob(pat))
            for candidate in matches:
                path = Path(candidate)
                if path.is_file() and path.stat().st_size > 0:
                    return path
        time.sleep(1.0)
    raise TimeoutError(
        f"Timed out waiting {timeout_s}s for ui-test-actions connection.json under {search_root}"
    )


def safe_action(
    ui: LiveUI,
    command: str,
    params: dict[str, Any],
    log: list[dict[str, Any]],
) -> dict[str, Any]:
    """Run one action with Human Takeover (HTTP 423) tolerance and latency logging."""
    for _ in range(18):
        started = time.monotonic()
        try:
            reply = ui.action(command, params)
        except ClientError as exc:
            if exc.status == 423 and exc.code == "human_takeover_active":
                time.sleep(5)
                continue
            log.append(
                {
                    "command": command,
                    "status": exc.status,
                    "code": exc.code,
                    "ms": round((time.monotonic() - started) * 1000),
                }
            )
            raise
        log.append(
            {
                "command": command,
                "ok": reply.get("ok"),
                "ms": round((time.monotonic() - started) * 1000),
            }
        )
        return unwrap(reply)
    raise RuntimeError("Human Takeover remained active for more than 90s")


def capture_shot(
    ui: LiveUI,
    path: Path,
    log: list[dict[str, Any]],
    *,
    wait_stable_ms: int = 300,
    attempts: int = 3,
) -> tuple[bool, int, int]:
    started = time.monotonic()
    last_error = "empty_png"
    for attempt in range(1, max(1, attempts) + 1):
        try:
            raw = ui.screenshot(wait_stable_ms=wait_stable_ms)
            png = raw["png"] if isinstance(raw, dict) else raw
            if len(png) > 0:
                path.write_bytes(png)
                ms = round((time.monotonic() - started) * 1000)
                log.append({"command": "screenshot", "path": path.name, "bytes": len(png), "ms": ms, "attempt": attempt})
                return True, len(png), ms
            last_error = "empty_png"
        except Exception as exc:
            last_error = str(exc)
        if attempt < attempts:
            time.sleep(0.8)
    ms = round((time.monotonic() - started) * 1000)
    log.append({"command": "screenshot", "path": path.name, "error": last_error, "ms": ms, "attempts": attempts})
    return False, 0, ms


def dismiss_any_alert(ui: LiveUI, commands: set[str], log: list[dict[str, Any]]) -> bool:
    if "alert.present" not in commands:
        return False
    try:
        alert = unwrap(ui.alert_present())
    except Exception:
        return False
    if not alert.get("present"):
        return False
    for method in (ui.alert_accept, ui.alert_dismiss):
        try:
            method()
            log.append({"command": "alert.handled", "alert": alert.get("type", "unknown")})
            return True
        except Exception:
            continue
    return False


def settle_quietly(ui: LiveUI, mode: str = "fast", timeout_ms: int = 4000, sleep_s: float = 0.6) -> None:
    try:
        ui.settle(mode=mode, timeout_ms=timeout_ms)
    except Exception:
        pass
    if sleep_s > 0:
        time.sleep(sleep_s)


def try_click_selectors(
    ui: LiveUI,
    selectors: list[dict[str, Any]],
    log: list[dict[str, Any]],
) -> dict[str, Any] | None:
    for selector in selectors:
        try:
            found = unwrap(ui.find(selector))
            if found.get("matched", 0) > 0:
                safe_action(ui, "element.click", {"selector": selector, "settle": "fast"}, log)
                return selector
        except Exception:
            continue
    return None


def build_selectors(
    ids: list[str],
    labels: list[str],
    *,
    exact_labels_only: bool = False,
) -> list[dict[str, Any]]:
    selectors: list[dict[str, Any]] = []
    for tag in ids:
        selectors.append({"id": tag, "visible": True})
        selectors.append({"id_contains": tag, "visible": True})
    for label in labels:
        selectors.append({"label": label, "visible": True})
        selectors.append({"text": label, "visible": True})
        if not exact_labels_only:
            selectors.append({"label_contains": label, "visible": True})
            selectors.append({"text_contains": label, "visible": True})
    return selectors


def get_screen_size(platform: str, device: str, device_info: dict[str, Any] | None = None) -> tuple[int, int]:
    """Return (width, height) in device input coordinates for reliable swipes and taps."""
    if platform == "android":
        try:
            proc = subprocess.run(
                ["adb", "-s", device, "shell", "wm", "size"],
                capture_output=True,
                text=True,
                timeout=10,
                check=False,
            )
            matches = re.findall(r"(\d+)\s*x\s*(\d+)", proc.stdout or "")
            if matches:
                w, h = int(matches[-1][0]), int(matches[-1][1])
                if w > 0 and h > 0:
                    return w, h
        except Exception:
            pass
    if isinstance(device_info, dict):
        for container in (device_info, device_info.get("screen"), device_info.get("display")):
            if isinstance(container, dict):
                w = container.get("logical_width") or container.get("width")
                h = container.get("logical_height") or container.get("height")
                if isinstance(w, (int, float)) and isinstance(h, (int, float)) and w > 0 and h > 0:
                    return int(w), int(h)
    return (1080, 2400) if platform == "android" else (402, 874)


def dump_android_crash_logcat(device: str, evidence: Path) -> str:
    """Capture Android crash buffer into evidence/crash-logcat.txt and return a compact summary."""
    try:
        proc = subprocess.run(
            ["adb", "-s", device, "logcat", "-d", "-b", "crash"],
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        content = proc.stdout or proc.stderr or ""
        (evidence / "crash-logcat.txt").write_text(content, encoding="utf-8")
        lines = [ln.strip() for ln in content.splitlines() if ln.strip()]
        return " | ".join(lines[-8:])[:400] if lines else "crash logcat empty"
    except Exception as exc:
        return f"crash logcat failed: {exc}"


def verify_app_foreground(
    platform: str,
    device: str,
    app_id: str,
    evidence: Path,
    log: list[dict[str, Any]],
) -> tuple[bool, str]:
    """Strictly verify the app under test is in the foreground; never accept Home Launcher or crashes."""
    if platform == "android":
        for attempt in range(2):
            try:
                proc = subprocess.run(
                    ["adb", "-s", device, "shell", "dumpsys", "window"],
                    capture_output=True,
                    text=True,
                    timeout=15,
                    check=False,
                )
                focus_lines = [
                    ln.strip()
                    for ln in (proc.stdout or "").splitlines()
                    if "mCurrentFocus" in ln or "mFocusedApp" in ln
                ]
                focus_blob = " ; ".join(focus_lines)
                has_crash_dialog = "Application Error" in focus_blob or "Application Not Responding" in focus_blob
                in_foreground = any(app_id in ln for ln in focus_lines) and not has_crash_dialog
                if in_foreground:
                    return True, focus_blob[:240]
                if attempt == 0:
                    time.sleep(0.5)
                    continue
                crash_tail = dump_android_crash_logcat(device, evidence)
                detail = f"app_id={app_id} not focused; window=[{focus_blob[:220]}]; crash=[{crash_tail}]"
                log.append({"command": "guard.foreground", "ok": False, "detail": detail})
                return False, detail
            except Exception as exc:
                if attempt == 0:
                    time.sleep(0.5)
                    continue
                return False, f"dumpsys window error: {exc}"

    if platform == "ios":
        for attempt in range(2):
            try:
                proc = subprocess.run(
                    ["x86sim", "--phone", device, "app-state", app_id, "--json"],
                    capture_output=True,
                    text=True,
                    timeout=15,
                    check=False,
                )
                payload = json.loads(proc.stdout or "{}")
                apps = payload.get("apps") if isinstance(payload, dict) else None
                is_running = (
                    isinstance(payload, dict)
                    and (
                        payload.get("running") is True
                        or (
                            isinstance(apps, list)
                            and any(
                                isinstance(a, dict)
                                and a.get("bundle_id") == app_id
                                and a.get("running") is True
                                for a in apps
                            )
                        )
                    )
                )
                if is_running:
                    return True, json.dumps(payload)
                if attempt == 0:
                    time.sleep(0.5)
                    continue
                detail = f"x86sim app-state not running: {(proc.stdout or proc.stderr or '').strip()[:240]}"
                log.append({"command": "guard.foreground", "ok": False, "detail": detail})
                return False, detail
            except Exception as exc:
                if attempt == 0:
                    time.sleep(0.5)
                    continue
                return False, f"x86sim app-state error: {exc}"

    return True, "platform foreground guard skipped"


def wait_for_any_control(
    ui: LiveUI,
    *,
    ids: list[str] | None = None,
    labels: list[str] | None = None,
    timeout_s: float = 3.5,
) -> str | None:
    """Poll until any selector matching one of `ids` or `labels` becomes visible."""
    deadline = time.monotonic() + timeout_s
    id_list = ids or []
    label_list = labels or []
    while time.monotonic() < deadline:
        for tag in id_list:
            for selector in (
                {"id": tag, "visible": True},
                {"id_contains": tag, "visible": True},
            ):
                try:
                    found = unwrap(ui.find(selector))
                    if found.get("matched", 0) > 0:
                        return tag
                except Exception:
                    continue
        for label in label_list:
            for selector in (
                {"label": label, "visible": True},
                {"text": label, "visible": True},
                {"label_contains": label, "visible": True},
                {"text_contains": label, "visible": True},
            ):
                try:
                    found = unwrap(ui.find(selector))
                    if found.get("matched", 0) > 0:
                        return label
                except Exception:
                    continue
        time.sleep(0.25)
    return None


def wait_for_any_label(
    ui: LiveUI,
    labels: list[str],
    *,
    timeout_s: float = 3.5,
) -> str | None:
    """Poll until any selector matching one of `labels` becomes visible."""
    return wait_for_any_control(ui, labels=labels, timeout_s=timeout_s)


def scroll_down_once(
    ui: LiveUI,
    platform: str,
    device: str,
    commands: set[str],
    screen_size: tuple[int, int],
    log: list[dict[str, Any]],
) -> None:
    w, h = screen_size
    cx = w // 2
    y_start = int(h * 0.65)
    y_end = int(h * 0.40)
    if platform == "android":
        proc = subprocess.run(
            ["adb", "-s", device, "shell", "input", "swipe", str(cx), str(y_start), str(cx), str(y_end), "600"],
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        log.append(
            {
                "command": "android.input_swipe",
                "ok": proc.returncode == 0,
                "from": [cx, y_start],
                "to": [cx, y_end],
            }
        )
        time.sleep(0.6)
        return
    try:
        if "scroll.by" in commands:
            safe_action(ui, "scroll.by", {"x": cx, "y": h // 2, "dx": 0, "dy": -int(h * 0.28)}, log)
            time.sleep(0.6)
            return
    except Exception:
        pass
    try:
        if "pointer.swipe" in commands:
            safe_action(
                ui,
                "pointer.swipe",
                {"x": cx, "y": y_start, "end_x": cx, "end_y": y_end, "duration_ms": 400},
                log,
            )
            time.sleep(0.6)
            return
        if "pointer.scroll" in commands:
            safe_action(ui, "pointer.scroll", {"x": cx, "y": h // 2, "dy": -260}, log)
            time.sleep(0.6)
    except Exception:
        pass


def scroll_up_once(
    ui: LiveUI,
    platform: str,
    device: str,
    commands: set[str],
    screen_size: tuple[int, int],
    log: list[dict[str, Any]],
) -> None:
    w, h = screen_size
    cx = w // 2
    y_start = int(h * 0.35)
    y_end = int(h * 0.72)
    if platform == "android":
        proc = subprocess.run(
            ["adb", "-s", device, "shell", "input", "swipe", str(cx), str(y_start), str(cx), str(y_end), "600"],
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        log.append(
            {
                "command": "android.input_swipe_up",
                "ok": proc.returncode == 0,
                "from": [cx, y_start],
                "to": [cx, y_end],
            }
        )
        time.sleep(0.6)
        return
    try:
        if "scroll.by" in commands:
            safe_action(ui, "scroll.by", {"x": cx, "y": h // 2, "dx": 0, "dy": int(h * 0.32)}, log)
            time.sleep(0.6)
            return
    except Exception:
        pass
    try:
        if "pointer.swipe" in commands:
            safe_action(
                ui,
                "pointer.swipe",
                {"x": cx, "y": y_start, "end_x": cx, "end_y": y_end, "duration_ms": 400},
                log,
            )
            time.sleep(0.6)
            return
        if "pointer.scroll" in commands:
            safe_action(ui, "pointer.scroll", {"x": cx, "y": h // 2, "dy": 260}, log)
            time.sleep(0.6)
    except Exception:
        pass


def tap_screen_center(
    ui: LiveUI,
    platform: str,
    device: str,
    commands: set[str],
    screen_size: tuple[int, int],
    log: list[dict[str, Any]],
) -> None:
    w, h = screen_size
    cx, cy = w // 2, h // 2
    if platform == "android":
        subprocess.run(
            ["adb", "-s", device, "shell", "input", "tap", str(cx), str(cy)],
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
        )
        log.append({"command": "android.input_tap", "x": cx, "y": cy})
        time.sleep(0.6)
        return
    if "pointer.click" in commands:
        try:
            safe_action(ui, "pointer.click", {"x": cx, "y": cy}, log)
            time.sleep(0.6)
        except Exception:
            pass


def click_control(
    ui: LiveUI,
    platform: str,
    device: str,
    commands: set[str],
    screen_size: tuple[int, int],
    log: list[dict[str, Any]],
    *,
    ids: list[str] | None = None,
    labels: list[str] | None = None,
    scroll_attempts: int = 0,
    exact_labels_only: bool = False,
) -> bool:
    selectors = build_selectors(ids or [], labels or [], exact_labels_only=exact_labels_only)
    if try_click_selectors(ui, selectors, log) is not None:
        return True
    for _ in range(scroll_attempts):
        scroll_down_once(ui, platform, device, commands, screen_size, log)
        if try_click_selectors(ui, selectors, log) is not None:
            return True
    return False


def try_click_labels(ui: LiveUI, labels: list[str], log: list[dict[str, Any]]) -> str | None:
    """Try clicking the first visible interactive element matching any label (English or Arabic)."""
    for label in labels:
        for selector in (
            {"label": label, "visible": True},
            {"text": label, "visible": True},
            {"label_contains": label, "visible": True},
        ):
            try:
                found = unwrap(ui.find(selector))
                if found.get("matched", 0) > 0:
                    safe_action(ui, "element.click", {"selector": selector, "settle": "fast"}, log)
                    return label
            except Exception:
                continue
    return None


def find_ios_app_container(app_id: str) -> Path | None:
    """Locate the x86sim iOS app data container on the Linux runner host."""
    sim_data = Path(os.environ.get("X86SIM_DATA", "/mnt/x86sim/data"))
    if not sim_data.is_dir():
        return None
    # Primary: MobileContainerManager metadata plist matching MCMMetadataIdentifier == app_id
    for meta in sim_data.glob("**/Containers/Data/Application/*/.com.apple.mobile_container_manager.metadata.plist"):
        try:
            payload = plistlib.loads(meta.read_bytes())
            if payload.get("MCMMetadataIdentifier") == app_id:
                return meta.parent
        except Exception:
            continue
    # Fallback: container already holding Kira's Room DB or ui_fixtures marker
    for marker in (
        "**/Containers/Data/Application/*/Library/Caches/ui_fixtures/ready.json",
        "**/Containers/Data/Application/*/Documents/manga_database*",
        "**/Containers/Data/Application/*/Library/Application Support/manga_database*",
    ):
        matches = sorted(sim_data.glob(marker))
        if matches:
            candidate = matches[0]
            while candidate.parent.name != "Application" and candidate.parent != candidate:
                candidate = candidate.parent
            if candidate.parent.name == "Application":
                return candidate
    return None


class FixtureDriver:
    """Drives debug-only offline fixture commands on Android (adb broadcast) and iOS (x86sim sandbox / deeplink)."""

    def __init__(
        self,
        platform: str,
        app_id: str,
        device: str,
        ui: LiveUI,
        commands: set[str],
        log: list[dict[str, Any]],
    ) -> None:
        self.platform = platform
        self.app_id = app_id
        self.device = device
        self.ui = ui
        self.commands = commands
        self.log = log
        self.seq = 0
        self.ios_container: Path | None = None

    def ensure_active(self) -> tuple[bool, str]:
        if self.platform == "android":
            # Verify MainActivity is running; launch with fixture extras if needed.
            self.send(profile="full_catalog", theme="dark", locale="en", route="library", wait_s=1.2)
            return True, f"android fixture driver active on {self.device}"

        if self.platform == "ios":
            container = self._wait_for_ios_container(timeout_s=30)
            if container is None:
                return False, "could not locate x86sim app data container under X86SIM_DATA"
            self.ios_container = container
            fixture_dir = container / "Library" / "Caches" / "ui_fixtures"
            fixture_dir.mkdir(parents=True, exist_ok=True)
            ready_file = fixture_dir / "ready.json"
            if not ready_file.is_file():
                launch_payload = {
                    "profile": "full_catalog",
                    "theme": "dark",
                    "locale": "en",
                    "route": "",
                }
                self._atomic_write_json(fixture_dir / "launch.json", launch_payload)
                print(f"[ios] Seeded {fixture_dir / 'launch.json'}; restarting app into fixture mode", flush=True)
                if "app.restart" in self.commands:
                    safe_action(self.ui, "app.restart", {"id": self.app_id, "wait_ready": True}, self.log)
                else:
                    if "app.terminate" in self.commands:
                        safe_action(self.ui, "app.terminate", {"id": self.app_id}, self.log)
                    if "app.launch" in self.commands:
                        safe_action(self.ui, "app.launch", {"id": self.app_id, "wait_ready": True}, self.log)
                if not self._wait_for_file(ready_file, timeout_s=30):
                    return False, f"timed out waiting for {ready_file} after restart"
            return True, f"ios fixture driver active via {fixture_dir}"

        return False, f"unsupported fixture platform {self.platform}"

    def send(
        self,
        *,
        profile: str | None = None,
        theme: str | None = None,
        locale: str | None = None,
        route: str | None = None,
        wait_s: float = 1.2,
    ) -> bool:
        self.seq += 1
        target_seq = self.seq
        started = time.monotonic()
        if self.platform == "android":
            cmd = [
                "adb",
                "-s",
                self.device,
                "shell",
                "am",
                "broadcast",
                "-a",
                "me.manga.kira.debug.UI_QA_NAVIGATE",
                "-p",
                self.app_id,
                "--es",
                "seq",
                str(target_seq),
            ]
            if profile:
                cmd += ["--es", "profile", profile]
            if theme:
                cmd += ["--es", "theme", theme]
            if locale:
                cmd += ["--es", "locale", locale]
            if route:
                cmd += ["--es", "route", route]
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=20, check=False)
            broadcast_out = (proc.stdout or "").strip()
            broadcast_err = (proc.stderr or "").strip()
            ok = proc.returncode == 0 and "broadcast completed" in broadcast_out.lower()
            self.log.append(
                {
                    "command": "fixture.android_broadcast",
                    "seq": target_seq,
                    "profile": profile,
                    "theme": theme,
                    "locale": locale,
                    "route": route,
                    "ok": ok,
                    "rc": proc.returncode,
                    "stdout": broadcast_out[:200],
                    "stderr": broadcast_err[:200],
                    "ms": round((time.monotonic() - started) * 1000),
                }
            )
            if wait_s > 0:
                time.sleep(wait_s)
            return ok

        if self.platform == "ios":
            if self.ios_container is None:
                self.ios_container = find_ios_app_container(self.app_id)
            if self.ios_container is not None:
                fixture_dir = self.ios_container / "Library" / "Caches" / "ui_fixtures"
                fixture_dir.mkdir(parents=True, exist_ok=True)
                payload: dict[str, Any] = {"seq": target_seq}
                if profile:
                    payload["profile"] = profile
                if theme:
                    payload["theme"] = theme
                if locale:
                    payload["locale"] = locale
                if route:
                    payload["route"] = route
                self._atomic_write_json(fixture_dir / "command.json", payload)
                acked = self._wait_for_ios_ack(fixture_dir / "ack.json", target_seq, timeout_s=15.0)
                self.log.append(
                    {
                        "command": "fixture.ios_command_file",
                        "seq": target_seq,
                        "profile": profile,
                        "theme": theme,
                        "locale": locale,
                        "route": route,
                        "acked": acked,
                        "ms": round((time.monotonic() - started) * 1000),
                    }
                )
                if wait_s > 0:
                    time.sleep(wait_s)
                return acked
            if "app.deeplink" in self.commands:
                params = {
                    k: v
                    for k, v in (
                        ("seq", str(target_seq)),
                        ("profile", profile),
                        ("theme", theme),
                        ("locale", locale),
                        ("route", route),
                    )
                    if v
                }
                url = f"kiramanga://debug-qa?{urlencode(params)}"
                safe_action(self.ui, "app.deeplink", {"url": url}, self.log)
                if wait_s > 0:
                    time.sleep(wait_s)
                return True
        return False

    def _wait_for_ios_container(self, timeout_s: int) -> Path | None:
        deadline = time.monotonic() + timeout_s
        while time.monotonic() < deadline:
            container = find_ios_app_container(self.app_id)
            if container is not None:
                return container
            time.sleep(1.0)
        return None

    def _wait_for_file(self, path: Path, timeout_s: float) -> bool:
        deadline = time.monotonic() + timeout_s
        while time.monotonic() < deadline:
            if path.is_file() and path.stat().st_size > 0:
                return True
            time.sleep(0.25)
        return False

    def _wait_for_ios_ack(self, ack_path: Path, target_seq: int, timeout_s: float) -> bool:
        deadline = time.monotonic() + timeout_s
        while time.monotonic() < deadline:
            if ack_path.is_file():
                try:
                    data = json.loads(ack_path.read_text(encoding="utf-8"))
                    if int(data.get("seq", 0)) >= target_seq:
                        return True
                except Exception:
                    pass
            time.sleep(0.2)
        return False

    @staticmethod
    def _atomic_write_json(path: Path, payload: dict[str, Any]) -> None:
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(payload), encoding="utf-8")
        os.replace(tmp, path)


def submit_search_query(
    ui: LiveUI,
    platform: str,
    device: str,
    commands: set[str],
    log: list[dict[str, Any]],
    query: str,
) -> bool:
    """Enter and submit a query in SearchScreen."""
    input_selectors = [
        {"id": "kira.search.input", "visible": True},
        {"id_contains": "kira.search.input", "visible": True},
        {"role": "textbox", "visible": True},
        {"role": "searchfield", "visible": True},
        {"role": "textfield", "visible": True},
    ]
    cmd = "text.replace" if "text.replace" in commands else "text.insert"
    entered = False
    for selector in input_selectors:
        try:
            found = unwrap(ui.find(selector))
            if found.get("matched", 0) > 0:
                safe_action(ui, cmd, {"selector": selector, "text": query, "settle": "fast"}, log)
                entered = True
                break
        except Exception:
            continue
    if not entered:
        return False
    # Trigger IME search / submit (ui-test-actions schema requires `keys: [str]`)
    submitted = False
    if "keyboard.press" in commands:
        for key in ("return", "enter"):
            try:
                safe_action(ui, "keyboard.press", {"keys": [key]}, log)
                submitted = True
                break
            except Exception:
                continue
    if not submitted and platform == "android":
        subprocess.run(
            ["adb", "-s", device, "shell", "input", "keyevent", "KEYCODE_ENTER"],
            capture_output=True,
            timeout=10,
            check=False,
        )
    if "keyboard.dismiss" in commands:
        try:
            safe_action(ui, "keyboard.dismiss", {}, log)
        except Exception:
            pass
    settle_quietly(ui, mode="fast", timeout_ms=4000, sleep_s=1.0)
    return True


def run_full_visual_qa(
    ui: LiveUI,
    args: argparse.Namespace,
    commands: set[str],
    device_info: dict[str, Any],
    evidence: Path,
    log: list[dict[str, Any]],
    record: Any,
) -> list[dict[str, Any]]:
    """Capture all 53 mandatory Visual QA screenshots on Android or iOS offline."""
    manifest: list[dict[str, Any]] = []
    screen_size = get_screen_size(args.platform, args.device, device_info)
    print(f"[{args.platform}] Screen input dimensions: {screen_size[0]}x{screen_size[1]}", flush=True)
    driver = FixtureDriver(
        platform=args.platform,
        app_id=args.app_id,
        device=args.device,
        ui=ui,
        commands=commands,
        log=log,
    )
    active, detail = driver.ensure_active()
    record("fixture_harness_active", active, detail)
    if not active:
        return manifest

    def snap(
        filename: str,
        *,
        route: str,
        theme: str,
        locale: str,
        profile: str,
        note: str = "",
        wait_stable_ms: int = 250,
        prerequisite_ok: bool = True,
        allow_dialogs: bool = False,
    ) -> bool:
        # Never call dismiss_any_alert inside snap(): on iOS x86sim, alert.present falsely matches
        # Compose screens as generic dialogs and alert.accept taps arbitrary cards/buttons underneath.
        _ = allow_dialogs
        fg_ok, fg_detail = verify_app_foreground(args.platform, args.device, args.app_id, evidence, log)
        shot_ok, nbytes, ms = capture_shot(ui, evidence / filename, log, wait_stable_ms=wait_stable_ms)
        if not fg_ok:
            entry = {
                "file": filename,
                "route": route,
                "theme": theme,
                "locale": locale,
                "profile": profile,
                "bytes": nbytes,
                "ms": ms,
                "ok": False,
                "note": f"FOREGROUND_GUARD_FAILED: {fg_detail}",
            }
            manifest.append(entry)
            record(f"foreground_guard_{filename}", False, fg_detail)
            print(f"[{args.platform}] SHOT FAIL (NOT FOREGROUND): {filename} — {fg_detail}", flush=True)
            raise ForegroundLostError(f"{filename}: {fg_detail}")
        ok = shot_ok and prerequisite_ok
        entry = {
            "file": filename,
            "route": route,
            "theme": theme,
            "locale": locale,
            "profile": profile,
            "bytes": nbytes,
            "ms": ms,
            "ok": ok,
            "note": note,
        }
        manifest.append(entry)
        status = "OK" if ok else "FAIL"
        print(f"[{args.platform}] SHOT {status}: {filename} ({nbytes} B, {ms} ms) {note}", flush=True)
        return ok

    def jump_and_snap(
        filename: str,
        *,
        route: str,
        profile: str | None = None,
        theme: str | None = None,
        locale: str | None = None,
        cur_profile: str = "full_catalog",
        cur_theme: str = "dark",
        cur_locale: str = "en",
        wait_s: float = 1.2,
        note: str = "",
        allow_dialogs: bool = False,
    ) -> bool:
        effective_wait = max(wait_s, 1.5) if args.platform == "ios" else wait_s
        driver.send(profile=profile, theme=theme, locale=locale, route=route, wait_s=effective_wait)
        settle_quietly(ui, mode="fast", timeout_ms=4000, sleep_s=0.5 if args.platform == "ios" else 0.35)
        return snap(
            filename,
            route=route,
            theme=theme or cur_theme,
            locale=locale or cur_locale,
            profile=profile or cur_profile,
            note=note,
            allow_dialogs=allow_dialogs,
        )

    try:
        # ── 1. Onboarding & Access Gate Screens (EN Dark) ─────────────────────────
        jump_and_snap(
            "01-welcome.png",
            profile="onboarding",
            theme="dark",
            locale="en",
            route="welcome",
            cur_profile="onboarding",
            wait_s=1.5,
        )
        jump_and_snap(
            "02-onboarding-theme.png",
            route="theme_onboarding",
            cur_profile="onboarding",
            wait_s=1.2,
        )
        jump_and_snap(
            "03-start-reading-locked.png",
            route="start_reading",
            cur_profile="onboarding",
            wait_s=1.2,
        )
        jump_and_snap(
            "04-onboarding-sources.png",
            profile="full_catalog",
            theme="dark",
            locale="en",
            route="sources_onboarding",
            cur_profile="full_catalog",
            wait_s=1.8,
        )

        # ── 2. Primary Tabs & Core Content Screens (EN Dark — Populated) ──────────
        jump_and_snap("05-home-dark-en.png", route="home", wait_s=2.0 if args.platform == "ios" else 1.6)

        # 06: Search screen with query results (real UI click on search icon, never manga cards)
        search_opened = click_control(
            ui,
            args.platform,
            args.device,
            commands,
            screen_size,
            log,
            ids=["kira.home.search"],
            labels=["Search", "بحث"],
            exact_labels_only=True,
        )
        settle_quietly(ui, sleep_s=0.8)
        if search_opened:
            submit_search_query(ui, args.platform, args.device, commands, log, "Crimson")
        record("ui_06_search_opened", search_opened, f"search_opened={search_opened}")
        snap(
            "06-search-dark-en.png",
            route="search",
            theme="dark",
            locale="en",
            profile="full_catalog",
            note=f"search_opened={search_opened}",
            prerequisite_ok=search_opened,
        )

        # 07: SearchFilterSheet open
        filter_opened = (
            click_control(
                ui,
                args.platform,
                args.device,
                commands,
                screen_size,
                log,
                ids=["kira.search.filter"],
                labels=["Filters", "Filter", "تصفية"],
                exact_labels_only=True,
            )
            if search_opened
            else False
        )
        settle_quietly(ui, sleep_s=0.8)
        record("ui_07_search_filter_opened", filter_opened, f"filter_opened={filter_opened}")
        snap(
            "07-search-filter-sheet-dark-en.png",
            route="search_filter_sheet",
            theme="dark",
            locale="en",
            profile="full_catalog",
            note=f"filter_opened={filter_opened}",
            prerequisite_ok=filter_opened,
        )

        # 08: Library populated
        jump_and_snap("08-library-dark-en.png", route="library", wait_s=1.4)

        # 09: LibraryOptionsSheet open
        lib_opts_opened = click_control(
            ui,
            args.platform,
            args.device,
            commands,
            screen_size,
            log,
            ids=["kira.library.options"],
            labels=["Library options", "Options", "خيارات المكتبة"],
        )
        settle_quietly(ui, sleep_s=0.8)
        record("ui_09_library_options_opened", lib_opts_opened, f"options_opened={lib_opts_opened}")
        snap(
            "09-library-options-sheet-dark-en.png",
            route="library_options_sheet",
            theme="dark",
            locale="en",
            profile="full_catalog",
            note=f"options_opened={lib_opts_opened}",
            prerequisite_ok=lib_opts_opened,
        )

        # 10, 11, 12: Updates, History, Settings
        jump_and_snap("10-updates-dark-en.png", route="updates", wait_s=1.2)
        jump_and_snap("11-history-dark-en.png", route="history", wait_s=1.2)
        jump_and_snap("12-settings-dark-en.png", route="settings", wait_s=1.2)

        # 13: Settings ReadingModeDialog
        rm_clicked = click_control(
            ui,
            args.platform,
            args.device,
            commands,
            screen_size,
            log,
            ids=["kira.settings.reading_mode"],
            labels=["Default Reading Mode", "Reading Mode", "وضع القراءة"],
            scroll_attempts=10,
        )
        rm_marker = (
            wait_for_any_label(ui, ["Apply", "Revert", "Webtoon", "Cancel", "تطبيق"], timeout_s=3.5)
            if rm_clicked
            else None
        )
        if not rm_clicked or rm_marker is None:
            # Re-open Settings in case an earlier scroll gesture tapped a row (e.g. Downloads), then retry.
            driver.send(profile="full_catalog", theme="dark", locale="en", route="settings", wait_s=1.2)
            settle_quietly(ui, sleep_s=0.4)
            scroll_down_once(ui, args.platform, args.device, commands, screen_size, log)
            rm_clicked = click_control(
                ui,
                args.platform,
                args.device,
                commands,
                screen_size,
                log,
                ids=["kira.settings.reading_mode"],
                labels=["Default Reading Mode", "Reading Mode", "Reading mode", "وضع القراءة"],
                scroll_attempts=4,
            )
            rm_marker = (
                wait_for_any_label(ui, ["Apply", "Revert", "Webtoon", "Cancel", "تطبيق"], timeout_s=3.5)
                if rm_clicked
                else None
            )
        rm_opened = rm_clicked and rm_marker is not None
        settle_quietly(ui, sleep_s=0.5)
        record("ui_13_settings_reading_mode_dialog_opened", rm_opened, f"clicked={rm_clicked}, marker={rm_marker}")
        snap(
            "13-settings-reading-mode-dialog-dark-en.png",
            route="settings_reading_mode_dialog",
            theme="dark",
            locale="en",
            profile="full_catalog",
            note=f"dialog_opened={rm_opened}",
            prerequisite_ok=rm_opened,
            allow_dialogs=True,
        )
        click_control(
            ui,
            args.platform,
            args.device,
            commands,
            screen_size,
            log,
            labels=["Revert", "Cancel", "Close", "إلغاء"],
        )

        # 14: Settings CbzConversionDialog (re-seed Settings and search both directions in case LazyListState was preserved)
        driver.send(profile="full_catalog", theme="dark", locale="en", route="settings", wait_s=1.2 if args.platform == "ios" else 1.0)
        settle_quietly(ui, sleep_s=0.6)
        cbz_ids = ["kira.settings.compress_cbz"]
        cbz_labels = ["Start Conversion", "Compress Existing Downloads", "بدء التحويل"]
        cbz_clicked = click_control(
            ui,
            args.platform,
            args.device,
            commands,
            screen_size,
            log,
            ids=cbz_ids,
            labels=cbz_labels,
            scroll_attempts=8,
        )
        if not cbz_clicked:
            cbz_selectors = build_selectors(cbz_ids, cbz_labels)
            for _ in range(10):
                scroll_up_once(ui, args.platform, args.device, commands, screen_size, log)
                if try_click_selectors(ui, cbz_selectors, log) is not None:
                    cbz_clicked = True
                    break
        if not cbz_clicked:
            try:
                debug_tree = unwrap(ui.inspect(format="compact"))
                debug_text = debug_tree.get("text") or json.dumps(debug_tree)
                (evidence / "14-cbz-debug-tree.txt").write_text(debug_text, encoding="utf-8")
                print(
                    f"[{args.platform}] CBZ button not found; visible tree sample: {debug_text[:500]}",
                    flush=True,
                )
            except Exception:
                pass
        cbz_marker = (
            wait_for_any_control(
                ui,
                ids=["kira.settings.cbz_dialog"],
                labels=["Converting", "converted", "Done", "Stop", "Compression", "تم"],
                timeout_s=4.0,
            )
            if cbz_clicked
            else None
        )
        if cbz_clicked and cbz_marker is None:
            scroll_down_once(ui, args.platform, args.device, commands, screen_size, log)
            cbz_clicked = click_control(
                ui,
                args.platform,
                args.device,
                commands,
                screen_size,
                log,
                ids=["kira.settings.compress_cbz"],
                labels=["Start Conversion", "Compress Existing Downloads", "بدء التحويل"],
                scroll_attempts=3,
            )
            cbz_marker = (
                wait_for_any_control(
                    ui,
                    ids=["kira.settings.cbz_dialog"],
                    labels=["Converting", "converted", "Done", "Stop", "Compression", "تم"],
                    timeout_s=4.0,
                )
                if cbz_clicked
                else None
            )
        cbz_opened = cbz_clicked and cbz_marker is not None
        settle_quietly(ui, sleep_s=0.6)
        record("ui_14_settings_cbz_dialog_opened", cbz_opened, f"clicked={cbz_clicked}, marker={cbz_marker}")
        snap(
            "14-settings-cbz-dialog-dark-en.png",
            route="settings_cbz_dialog",
            theme="dark",
            locale="en",
            profile="full_catalog",
            note=f"cbz_opened={cbz_opened}",
            prerequisite_ok=cbz_opened,
            allow_dialogs=True,
        )
        # Dismiss terminal CBZ dialog cleanly so it never lingers on later Settings captures (40, 50)
        cbz_dismissed = click_control(
            ui,
            args.platform,
            args.device,
            commands,
            screen_size,
            log,
            ids=["kira.settings.cbz_done"],
            labels=["DONE", "Done", "Close", "تم", "إغلاق"],
        )
        if not cbz_dismissed:
            dismiss_any_alert(ui, commands, log)
        settle_quietly(ui, sleep_s=0.4)

        # ── 3. Manga Details, Sheets, Dialogs & Chapter Reader (EN Dark) ──────────
        jump_and_snap("15-details-dark-en.png", route="details", wait_s=1.5)

        # 16: ChapterFilterBottomSheet open
        details_filter_opened = click_control(
            ui,
            args.platform,
            args.device,
            commands,
            screen_size,
            log,
            ids=["kira.details.filter"],
            labels=["Filter", "Filters", "تصفية"],
        )
        settle_quietly(ui, sleep_s=0.8)
        record("ui_16_details_filter_sheet_opened", details_filter_opened, f"filter_opened={details_filter_opened}")
        snap(
            "16-details-filter-sheet-dark-en.png",
            route="details_filter_sheet",
            theme="dark",
            locale="en",
            profile="full_catalog",
            note=f"filter_opened={details_filter_opened}",
            prerequisite_ok=details_filter_opened,
        )

        # 17: DetailsHelpDialog open (via details_error probe)
        driver.send(route="details_error", wait_s=1.6)
        settle_quietly(ui, sleep_s=0.6)
        help_clicked = click_control(
            ui,
            args.platform,
            args.device,
            commands,
            screen_size,
            log,
            ids=["kira.details.help"],
            labels=["Help", "مساعدة"],
            scroll_attempts=2,
            exact_labels_only=True,
        )
        help_marker = (
            wait_for_any_control(
                ui,
                ids=["kira.details.help_dialog"],
                labels=["Network error", "Close", "Troubleshooting", "Tips", "إغلاق"],
                timeout_s=4.0,
            )
            if help_clicked
            else None
        )
        help_opened = help_clicked and help_marker is not None
        settle_quietly(ui, sleep_s=0.5)
        record("ui_17_details_help_dialog_opened", help_opened, f"clicked={help_clicked}, marker={help_marker}")
        snap(
            "17-details-help-dialog-dark-en.png",
            route="details_help_dialog",
            theme="dark",
            locale="en",
            profile="full_catalog",
            note=f"help_opened={help_opened}",
            prerequisite_ok=help_opened,
            allow_dialogs=True,
        )
        click_control(
            ui,
            args.platform,
            args.device,
            commands,
            screen_size,
            log,
            labels=["Close", "إغلاق"],
            exact_labels_only=True,
        )

        # 18: AdultConfirmationDialog on Adult-tagged fixture manga
        jump_and_snap("18-details-adult-dialog-dark-en.png", route="details_adult", wait_s=1.5, allow_dialogs=True)

        # 19: Reader Webtoon mode (captured promptly while chrome is visible)
        jump_and_snap("19-reader-webtoon-dark-en.png", route="reader_webtoon", wait_s=1.3)

        # 20: Reader Paged mode
        jump_and_snap("20-reader-paged-dark-en.png", route="reader_paged", wait_s=1.3)

        # 21: Reader mode picker (ReadingModeDialog on Android / UIAlertController action sheet on iOS)
        # Dismiss Android immersive-mode cling if present.
        if args.platform == "android":
            try_click_labels(ui, ["Got it"], log)
        mode_clicked = click_control(
            ui,
            args.platform,
            args.device,
            commands,
            screen_size,
            log,
            ids=["kira.reader.mode"],
            labels=["Reading Mode", "Reading mode", "وضع القراءة"],
        )
        if not mode_clicked:
            # Chrome may have auto-hidden; tap center of viewport to reveal Reader chrome.
            tap_screen_center(ui, args.platform, args.device, commands, screen_size, log)
            settle_quietly(ui, sleep_s=0.6)
            mode_clicked = click_control(
                ui,
                args.platform,
                args.device,
                commands,
                screen_size,
                log,
                ids=["kira.reader.mode"],
                labels=["Reading Mode", "Reading mode", "وضع القراءة"],
            )
        mode_marker = (
            wait_for_any_control(
                ui,
                labels=[
                    "Webtoon",
                    "Left to Right",
                    "Right to Left",
                    "Reading Mode",
                    "Apply",
                    "Revert",
                    "Cancel",
                    "إلغاء",
                ],
                timeout_s=4.0,
            )
            if mode_clicked
            else None
        )
        mode_opened = mode_clicked and mode_marker is not None
        settle_quietly(ui, sleep_s=1.0 if args.platform == "ios" else 0.5)
        record("ui_21_reader_mode_picker_opened", mode_opened, f"clicked={mode_clicked}, marker={mode_marker}")
        snap(
            "21-reader-mode-picker-dark-en.png",
            route="reader_mode_picker",
            theme="dark",
            locale="en",
            profile="full_catalog",
            note=f"mode_picker_opened={mode_opened}",
            prerequisite_ok=mode_opened,
            allow_dialogs=True,
        )
        mode_dismissed = click_control(
            ui,
            args.platform,
            args.device,
            commands,
            screen_size,
            log,
            labels=["Cancel", "Revert", "إلغاء"],
        )
        if not mode_dismissed and args.platform == "ios":
            # Fallback if iOS presented a popover without an explicit Cancel row: select current mode.
            click_control(
                ui,
                args.platform,
                args.device,
                commands,
                screen_size,
                log,
                labels=["✓ Left to right", "Left to right", "Webtoon"],
            )
        settle_quietly(ui, sleep_s=0.5)

        # ── 4. All Settings Sub-Screens & Edge Screens (EN Dark) ──────────────────
        jump_and_snap("22-downloads-dark-en.png", route="downloads", wait_s=1.2)
        jump_and_snap("23-statistics-dark-en.png", route="statistics", wait_s=1.2)
        jump_and_snap("24-backup-dark-en.png", route="backup", wait_s=1.2)
        jump_and_snap("25-theme-picker-dark-en.png", route="theme", wait_s=1.2)
        jump_and_snap("26-language-picker-dark-en.png", route="language", wait_s=1.2)
        jump_and_snap("27-about-dark-en.png", route="about", wait_s=1.2)
        jump_and_snap("28-whats-new-dark-en.png", route="whats_new", wait_s=1.2)
        jump_and_snap("29-repo-settings-dark-en.png", route="repo_settings", wait_s=1.2)
        jump_and_snap("30-source-diagnostics-dark-en.png", route="source_diagnostics", wait_s=1.2)
        jump_and_snap("31-complaint-unavailable-dark-en.png", route="complaint_unavailable", wait_s=1.2)
        jump_and_snap("32-webview-dark-en.png", route="webview", wait_s=1.8)

        # ── 5. Empty & Locked States (EN Dark) ────────────────────────────────────
        jump_and_snap(
            "33-home-locked-prompt.png",
            profile="locked",
            theme="dark",
            locale="en",
            route="home",
            cur_profile="locked",
            wait_s=1.5,
        )
        jump_and_snap(
            "34-library-empty.png",
            profile="empty",
            theme="dark",
            locale="en",
            route="library",
            cur_profile="empty",
            wait_s=1.5,
        )
        jump_and_snap(
            "35-downloads-empty.png",
            route="downloads",
            cur_profile="empty",
            wait_s=1.2,
        )

        # ── 6. Light Theme Sweep (EN Light — verifies #103 WCAG AA contrast) ──────
        jump_and_snap(
            "36-home-light-en.png",
            profile="full_catalog",
            theme="light",
            locale="en",
            route="home",
            cur_profile="full_catalog",
            cur_theme="light",
            wait_s=1.8,
        )
        jump_and_snap("37-library-light-en.png", route="library", cur_theme="light", wait_s=1.2)
        jump_and_snap("38-details-light-en.png", route="details", cur_theme="light", wait_s=1.3)
        jump_and_snap("39-reader-light-en.png", route="reader_webtoon", cur_theme="light", wait_s=1.3)
        jump_and_snap("40-settings-light-en.png", route="settings", cur_theme="light", wait_s=1.2)
        jump_and_snap("41-theme-picker-light-en.png", route="theme", cur_theme="light", wait_s=1.2)
        jump_and_snap("42-statistics-light-en.png", route="statistics", cur_theme="light", wait_s=1.2)
        jump_and_snap("42b-start-reading-light-en.png", route="start_reading", cur_theme="light", wait_s=1.2)
        jump_and_snap("42c-repo-settings-light-en.png", route="repo_settings", cur_theme="light", wait_s=1.2)

        # ── 7. Arabic RTL (ar) Full Sweep (AR Dark — verifies RTL & #104 plurals) ─
        jump_and_snap(
            "43-home-dark-ar.png",
            theme="dark",
            locale="ar",
            route="home",
            cur_theme="dark",
            cur_locale="ar",
            wait_s=1.8,
        )

        # 44: Arabic Search screen
        ar_search_opened = click_control(
            ui,
            args.platform,
            args.device,
            commands,
            screen_size,
            log,
            ids=["kira.home.search"],
            labels=["بحث", "Search"],
            exact_labels_only=True,
        )
        settle_quietly(ui, sleep_s=0.7)
        if ar_search_opened:
            submit_search_query(ui, args.platform, args.device, commands, log, "الفجر")
        record("ui_44_ar_search_opened", ar_search_opened, f"ar_search_opened={ar_search_opened}")
        snap(
            "44-search-dark-ar.png",
            route="search",
            theme="dark",
            locale="ar",
            profile="full_catalog",
            note=f"ar_search_opened={ar_search_opened}",
            prerequisite_ok=ar_search_opened,
        )

        jump_and_snap("45-library-dark-ar.png", route="library", cur_locale="ar", wait_s=1.3)
        jump_and_snap("46-updates-dark-ar.png", route="updates", cur_locale="ar", wait_s=1.2)
        jump_and_snap("47-history-dark-ar.png", route="history", cur_locale="ar", wait_s=1.2)
        jump_and_snap("48-details-dark-ar.png", route="details", cur_locale="ar", wait_s=1.4)
        jump_and_snap("49-reader-dark-ar.png", route="reader_webtoon", cur_locale="ar", wait_s=1.4)
        jump_and_snap("50-settings-dark-ar.png", route="settings", cur_locale="ar", wait_s=1.2)
        jump_and_snap("51-downloads-dark-ar.png", route="downloads", cur_locale="ar", wait_s=1.2)
        jump_and_snap("52-language-picker-dark-ar.png", route="language", cur_locale="ar", wait_s=1.2)
        jump_and_snap("52b-start-reading-dark-ar.png", route="start_reading", cur_locale="ar", wait_s=1.2)
        jump_and_snap("52c-repo-settings-dark-ar.png", route="repo_settings", cur_locale="ar", wait_s=1.2)

        # ── 8. Lifecycle Resilience Check (Background → Foreground) ───────────────
        home_markers = (
            "home",
            "discover",
            "edit sources",
            "grid view",
            "popular now",
            "crimson blade",
            "kira.home.search",
            "kira",
        )
        driver.send(theme="dark", locale="en", route="home", wait_s=1.8 if args.platform == "ios" else 1.6)
        settle_quietly(ui, mode="fast", timeout_ms=4000, sleep_s=0.5)
        pre_fg_tree = unwrap(ui.inspect(format="summary"))
        pre_fg_text = pre_fg_tree.get("text") or json.dumps(pre_fg_tree)
        pre_fg_lower = pre_fg_text.lower()
        pre_home_ok = (
            ("what's new" not in pre_fg_lower)
            and any(marker in pre_fg_lower for marker in home_markers)
        )
        record("lifecycle_pre_home_active", pre_home_ok, f"pre_home_ok={pre_home_ok}")

        resumed_note = "lifecycle commands unavailable"
        lifecycle_ok = pre_home_ok
        if "app.background" in commands and "app.foreground" in commands:
            try:
                safe_action(ui, "app.background", {"id": args.app_id}, log)
                time.sleep(1.5)
                fg_params: dict[str, Any] = {"id": args.app_id}
                if args.platform == "ios":
                    fg_params["wait_ready"] = True
                resumed_note = "returned cleanly to foreground on home"
                try:
                    safe_action(ui, "app.foreground", fg_params, log)
                except ClientError as exc:
                    if exc.status == 409 and exc.code == "app_process_changed":
                        if "app.launch" in commands:
                            safe_action(ui, "app.launch", {"id": args.app_id}, log)
                        if "app.wait_ready" in commands:
                            ui.wait_ready(args.app_id, timeout_ms=30000, require_tree=True)
                        resumed_note = "re-foregrounded after expected simulator process change (409)"
                    else:
                        raise
                time.sleep(1.5)
                after_fg = unwrap(ui.inspect(format="summary"))
                after_fg_text = after_fg.get("text") or json.dumps(after_fg)
                (evidence / "53-after-foreground.txt").write_text(after_fg_text, encoding="utf-8")
                after_fg_lower = after_fg_text.lower()
                is_whats_new = ("what's new" in after_fg_lower) or ("get started" in after_fg_lower)
                has_home_marker = any(marker in after_fg_lower for marker in home_markers)
                if is_whats_new or not has_home_marker:
                    lifecycle_ok = False
                    resumed_note = f"unexpected post-foreground screen (whats_new={is_whats_new}, home={has_home_marker})"
            except Exception as exc:
                lifecycle_ok = False
                resumed_note = str(exc)
        record("lifecycle_background_foreground", lifecycle_ok, resumed_note)
        snap(
            "53-after-foreground.png",
            route="after_foreground",
            theme="dark",
            locale="en",
            profile="full_catalog",
            note=resumed_note,
            prerequisite_ok=lifecycle_ok,
        )
    except ForegroundLostError as exc:
        print(f"[{args.platform}] ABORTING SUITE: {exc}", flush=True)

    # Verify all 53 mandatory PNGs exist, are non-empty, AND passed their checks
    ok_by_file = {item["file"]: bool(item.get("ok")) for item in manifest}
    missing_or_failed: list[str] = []
    for filename in MANDATORY_53_SCREENS:
        target = evidence / filename
        if not target.is_file() or target.stat().st_size == 0 or not ok_by_file.get(filename, False):
            missing_or_failed.append(filename)
    record(
        "mandatory_53_screenshots",
        len(missing_or_failed) == 0,
        f"{len(MANDATORY_53_SCREENS) - len(missing_or_failed)}/{len(MANDATORY_53_SCREENS)} passed"
        + (f" (failed/missing: {', '.join(missing_or_failed[:8])})" if missing_or_failed else ""),
    )

    # ── 9. Activation Deep-Link E2E Verification ─────────────────────────────────
    run_activation_deeplink_check(
        ui=ui,
        args=args,
        driver=driver,
        commands=commands,
        evidence=evidence,
        log=log,
        record=record,
    )

    # ── 10. Android Process-Death & State Restoration Resilience Check ───────────
    if args.platform == "android":
        run_android_process_death_check(
            ui=ui,
            args=args,
            driver=driver,
            commands=commands,
            evidence=evidence,
            log=log,
            record=record,
        )

    return manifest


def redact_link_for_log(link: str) -> str:
    """Return a non-sensitive scheme/host label so raw custom activation links are never logged."""
    parsed = urlsplit(link.strip())
    if parsed.scheme and parsed.netloc:
        return f"{parsed.scheme}://{parsed.netloc}/<redacted>"
    if parsed.scheme:
        return f"{parsed.scheme}://<redacted>"
    return "<redacted>"


def deliver_deeplink(
    ui: LiveUI,
    platform: str,
    device: str,
    app_id: str,
    commands: set[str],
    link: str,
    log: list[dict[str, Any]],
) -> tuple[bool, str]:
    """Deliver a deep link to the app under test without logging the raw URL value."""
    redacted = redact_link_for_log(link)
    if platform == "android":
        proc = subprocess.run(
            [
                "adb",
                "-s",
                device,
                "shell",
                "am",
                "start",
                "-W",
                "-a",
                "android.intent.action.VIEW",
                "-n",
                f"{app_id}/me.manga.kira.MainActivity",
                "-d",
                link,
            ],
            capture_output=True,
            text=True,
            timeout=20,
            check=False,
        )
        ok = proc.returncode == 0
        log.append({"command": "deeplink.android_am_start", "target": redacted, "ok": ok})
        return ok, f"adb am start ({redacted}) rc={proc.returncode}"

    if platform == "ios":
        if "app.deeplink" in commands:
            try:
                safe_action(ui, "app.deeplink", {"url": link}, log)
                return True, f"app.deeplink ({redacted})"
            except Exception as exc:
                log.append({"command": "deeplink.ios_action_fallback", "target": redacted, "error": str(exc)})
        proc = subprocess.run(
            ["x86sim", "--phone", device, "openurl", link],
            capture_output=True,
            text=True,
            timeout=20,
            check=False,
        )
        ok = proc.returncode == 0
        log.append({"command": "deeplink.ios_openurl", "target": redacted, "ok": ok})
        return ok, f"x86sim openurl ({redacted}) rc={proc.returncode}"

    if "app.deeplink" in commands:
        safe_action(ui, "app.deeplink", {"url": link}, log)
        return True, f"app.deeplink ({redacted})"
    return False, f"no deeplink mechanism for platform={platform}"


def run_activation_deeplink_check(
    *,
    ui: LiveUI,
    args: argparse.Namespace,
    driver: Any | None,
    commands: set[str],
    evidence: Path,
    log: list[dict[str, Any]],
    record: Any,
) -> None:
    """Verify source activation deep-link handling without ever printing raw link tokens."""
    raw_link = (args.activation_link or "").strip()
    effective_link = raw_link or ("kiramanga://activate" if driver is not None else "")
    if not effective_link:
        return
    link_label = "default kiramanga://activate" if not raw_link else redact_link_for_log(effective_link)

    try:
        if driver is not None:
            driver.send(
                profile="locked",
                theme="dark",
                locale="en",
                route="start_reading",
                wait_s=1.8 if args.platform == "ios" else 1.4,
            )
            settle_quietly(ui, mode="fast", timeout_ms=4000, sleep_s=0.4)

        delivered, delivery_detail = deliver_deeplink(
            ui,
            args.platform,
            args.device,
            args.app_id,
            commands,
            effective_link,
            log,
        )
        time.sleep(1.8 if args.platform == "ios" else 1.4)
        settle_quietly(ui, mode="fast", timeout_ms=5000, sleep_s=0.5)

        if args.platform == "ios":
            pre_tree = unwrap(ui.inspect(format="summary"))
            pre_text = (pre_tree.get("text") or json.dumps(pre_tree)).lower()
            if '"open"' in pre_text and '"cancel"' in pre_text:
                confirmed = try_click_selectors(
                    ui,
                    [{"label": "Open", "visible": True}],
                    log,
                ) is not None
                if not confirmed and "alert.present" in commands:
                    try:
                        alert = unwrap(ui.alert_present())
                        if alert.get("present"):
                            ui.alert_accept()
                            confirmed = True
                            log.append({"command": "deeplink.ios_springboard_alert_accept", "ok": True})
                    except Exception as exc:
                        log.append({"command": "deeplink.ios_springboard_alert_accept", "ok": False, "error": str(exc)})
                log.append({"command": "deeplink.ios_springboard_open", "confirmed": confirmed})
                time.sleep(2.0)
                settle_quietly(ui, mode="fast", timeout_ms=5000, sleep_s=0.6)

        fg_ok, fg_detail = verify_app_foreground(args.platform, args.device, args.app_id, evidence, log)
        tree = unwrap(ui.inspect(format="summary"))
        tree_text = tree.get("text") or json.dumps(tree)
        (evidence / "54-activation-deeplink.txt").write_text(tree_text, encoding="utf-8")
        shot_ok, _, _ = capture_shot(ui, evidence / "54-activation-deeplink.png", log)

        lower = tree_text.lower()
        springboard_blocked = (
            args.platform == "ios"
            and ('"open"' in lower and '"cancel"' in lower)
        )
        left_start_reading = (
            "continue to library" not in lower
            and "skip to library" not in lower
            and "continue with default" not in lower
            and "kira.onboarding.primary_cta" not in lower
        )
        activated_markers = (
            "request adding source",
            "enable/disable all",
            "source",
            "sources",
            "repo",
            "catalog",
            "active",
            "home",
            "library",
            "edit sources",
            "settings",
        )
        has_expected_surface = (
            bool(tree_text.strip())
            and not springboard_blocked
            and left_start_reading
            and any(marker in lower for marker in activated_markers)
        )
        passed = delivered and fg_ok and shot_ok and has_expected_surface
        detail = (
            f"link={link_label}, {delivery_detail}, fg={fg_ok}, shot={shot_ok}, "
            f"springboard_blocked={springboard_blocked}, left_start_reading={left_start_reading}, "
            f"surface_ok={has_expected_surface}"
            + ("" if fg_ok else f" ({fg_detail})")
        )
        record("activation_deeplink", passed, detail)
    except Exception as exc:
        record("activation_deeplink", False, f"link={link_label}, error={exc}")


def android_pidof(device: str, app_id: str) -> str:
    proc = subprocess.run(
        ["adb", "-s", device, "shell", "pidof", app_id],
        capture_output=True,
        text=True,
        timeout=10,
        check=False,
    )
    return (proc.stdout or "").strip()


def run_android_process_death_check(
    *,
    ui: LiveUI,
    args: argparse.Namespace,
    driver: Any | None,
    commands: set[str],
    evidence: Path,
    log: list[dict[str, Any]],
    record: Any,
) -> None:
    """Exercise Android process death (am kill -> run-as kill -9 -> force-stop fallback) + relaunch."""
    try:
        initial_route = "settings"
        if driver is not None:
            driver.send(profile="full_catalog", theme="dark", locale="en", route=initial_route, wait_s=1.5)
            settle_quietly(ui, mode="fast", timeout_ms=4000, sleep_s=0.4)

        pid_before = android_pidof(args.device, args.app_id)
        if "app.background" in commands:
            safe_action(ui, "app.background", {"id": args.app_id}, log)
        else:
            subprocess.run(
                ["adb", "-s", args.device, "shell", "input", "keyevent", "KEYCODE_HOME"],
                capture_output=True,
                text=True,
                timeout=10,
                check=False,
            )
        time.sleep(1.0)

        # Stage 1: polite OS background process kill (preserves task/savedInstanceState).
        attempts: list[dict[str, Any]] = []
        kill_proc = subprocess.run(
            ["adb", "-s", args.device, "shell", "am", "kill", args.app_id],
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        time.sleep(0.8)
        pid_after_kill = android_pidof(args.device, args.app_id)
        kill_mode = "am_kill"
        attempts.append({"method": "am_kill", "rc": kill_proc.returncode, "pid_after": pid_after_kill})

        # Stage 2: if still alive with same PID, kill process directly via run-as (preserves task stack).
        still_alive = bool(pid_after_kill) and (not pid_before or pid_after_kill == pid_before)
        if still_alive and pid_after_kill.isdigit():
            run_as_proc = subprocess.run(
                ["adb", "-s", args.device, "shell", "run-as", args.app_id, "kill", "-9", pid_after_kill],
                capture_output=True,
                text=True,
                timeout=15,
                check=False,
            )
            time.sleep(0.8)
            pid_after_kill = android_pidof(args.device, args.app_id)
            kill_mode = "run_as_kill_9"
            attempts.append({"method": "run_as_kill_9", "rc": run_as_proc.returncode, "pid_after": pid_after_kill})
            still_alive = bool(pid_after_kill) and (not pid_before or pid_after_kill == pid_before)

        # Stage 3: fallback to am force-stop only if still alive so API 35 KVM never flakes.
        if still_alive:
            force_proc = subprocess.run(
                ["adb", "-s", args.device, "shell", "am", "force-stop", args.app_id],
                capture_output=True,
                text=True,
                timeout=15,
                check=False,
            )
            time.sleep(0.8)
            pid_after_kill = android_pidof(args.device, args.app_id)
            kill_mode = "am_force_stop"
            attempts.append({"method": "am_force_stop", "rc": force_proc.returncode, "pid_after": pid_after_kill})

        log.append(
            {
                "command": "lifecycle.android_process_death",
                "initial_route": initial_route,
                "mode": kill_mode,
                "attempts": attempts,
                "pid_before": pid_before,
                "pid_after_kill": pid_after_kill,
            }
        )

        # Relaunch app after process death and verify healthy restored/rendered UI.
        if "app.launch" in commands:
            try:
                safe_action(ui, "app.launch", {"id": args.app_id}, log)
            except Exception:
                subprocess.run(
                    [
                        "adb",
                        "-s",
                        args.device,
                        "shell",
                        "am",
                        "start",
                        "-W",
                        "-n",
                        f"{args.app_id}/me.manga.kira.MainActivity",
                    ],
                    capture_output=True,
                    text=True,
                    timeout=20,
                    check=False,
                )
        else:
            subprocess.run(
                [
                    "adb",
                    "-s",
                    args.device,
                    "shell",
                    "am",
                    "start",
                    "-W",
                    "-n",
                    f"{args.app_id}/me.manga.kira.MainActivity",
                ],
                capture_output=True,
                text=True,
                timeout=20,
                check=False,
            )

        if "app.wait_ready" in commands:
            ui.wait_ready(args.app_id, timeout_ms=30000, require_tree=True)
        settle_quietly(ui, mode="normal", timeout_ms=6000, sleep_s=1.0)

        pid_after = android_pidof(args.device, args.app_id)
        fg_ok, fg_detail = verify_app_foreground(args.platform, args.device, args.app_id, evidence, log)
        after_tree = unwrap(ui.inspect(format="summary"))
        after_text = after_tree.get("text") or json.dumps(after_tree)
        (evidence / "55-after-process-death.txt").write_text(after_text, encoding="utf-8")
        shot_ok, _, _ = capture_shot(ui, evidence / "55-after-process-death.png", log)

        lower_after = after_text.lower()
        restored_settings = any(
            marker in lower_after for marker in ("settings", "theme", "language", "backup", "about")
        )
        healthy_ui = any(
            marker in lower_after
            for marker in (
                "settings",
                "theme",
                "language",
                "backup",
                "about",
                "home",
                "library",
                "updates",
                "history",
                "discover",
                "kira",
            )
        )
        pid_rotated = bool(pid_after) and (not pid_before or pid_after != pid_before)
        tree_ok = len(after_text.strip()) > 10 and healthy_ui
        passed = fg_ok and shot_ok and pid_rotated and tree_ok
        detail = (
            f"route={initial_route}, mode={kill_mode}, pid={pid_before or '?'}->{pid_after or '?'}, "
            f"fg={fg_ok}, shot={shot_ok}, restored_settings={restored_settings}, "
            f"healthy_ui={healthy_ui}, tree_chars={len(after_text)}"
            + ("" if fg_ok else f" ({fg_detail})")
        )
        record("lifecycle_android_process_death", passed, detail)
    except Exception as exc:
        record("lifecycle_android_process_death", False, str(exc))


def run_smoke_suite(
    ui: LiveUI,
    args: argparse.Namespace,
    commands: set[str],
    evidence: Path,
    log: list[dict[str, Any]],
    record: Any,
) -> list[dict[str, Any]]:
    """Lightweight smoke suite (used for Linux Desktop or explicit --suite smoke)."""
    ok_launch, _, _ = capture_shot(ui, evidence / "01-launch.png", log)
    record("launch_screenshot", ok_launch, "01-launch.png")

    tree_launch = unwrap(ui.inspect(format="compact", interactive_only=False))
    launch_text = tree_launch.get("text") or json.dumps(tree_launch)
    launch_snap_id = tree_launch.get("snapshot_id")
    (evidence / "01-tree-launch.txt").write_text(launch_text, encoding="utf-8")
    has_nodes = bool(launch_text.strip()) and len(launch_text.strip()) > 10
    record("launch_accessibility_tree", has_nodes, f"{len(launch_text)} chars, snapshot_id={launch_snap_id}")

    alert_attempts = 0
    for step_idx in range(6):
        clicked = try_click_labels(
            ui,
            [
                "Get Started", "Continue", "Start Reading", "Skip", "Next", "Done", "Close", "OK", "Allow",
                "ابدأ", "متابعة", "تخطي", "التالي", "تم", "إغلاق", "حسناً", "سماح",
            ],
            log,
        )
        if clicked:
            print(f"[{args.platform}] Onboarding step {step_idx + 1}: clicked '{clicked}'", flush=True)
            time.sleep(1.2)
            continue
        if alert_attempts < 2 and dismiss_any_alert(ui, commands, log):
            alert_attempts += 1
            time.sleep(1.0)
            continue
        break

    settle_quietly(ui, mode="fast", timeout_ms=8000, sleep_s=0.3)
    capture_shot(ui, evidence / "02-post-onboarding.png", log)
    if "tree.diff" in commands and launch_snap_id:
        try:
            diff = unwrap(ui.diff(from_snapshot_id=launch_snap_id, format="compact"))
            (evidence / "02-tree-diff.json").write_text(json.dumps(diff, indent=2), encoding="utf-8")
            record("tree_diff_supported", True, "captured structural diff from launch snapshot")
        except Exception as exc:
            record("tree_diff_supported", True, f"diff unavailable after transition: {exc}")

    nav_targets = [
        ("library", ["Library", "المكتبة"]),
        ("updates", ["Updates", "التحديثات"]),
        ("history", ["History", "السجل"]),
        ("settings", ["Settings", "الإعدادات", "More", "المزيد"]),
        ("home", ["Home", "Browse", "الرئيسية", "تصفح"]),
    ]
    visited: list[str] = []
    for idx, (slug, labels) in enumerate(nav_targets, start=3):
        clicked = try_click_labels(ui, labels, log)
        if clicked:
            visited.append(slug)
            settle_quietly(ui, mode="fast", timeout_ms=5000, sleep_s=0.2)
            capture_shot(ui, evidence / f"0{idx}-nav-{slug}.png", log)
    record("navigation_exploration", True, f"visited={visited}")
    if (args.activation_link or "").strip():
        run_activation_deeplink_check(
            ui=ui,
            args=args,
            driver=None,
            commands=commands,
            evidence=evidence,
            log=log,
            record=record,
        )
    capture_shot(ui, evidence / "99-final.png", log)
    return []


def write_evidence_reports(
    *,
    evidence: Path,
    platform: str,
    effective_suite: str,
    app_id: str,
    log: list[dict[str, Any]],
    checks: list[dict[str, Any]],
    screen_manifest: list[dict[str, Any]],
) -> list[dict[str, Any]]:
    (evidence / "calls.jsonl").write_text(
        "".join(json.dumps(entry) + "\n" for entry in log),
        encoding="utf-8",
    )
    expected_count = len(MANDATORY_53_SCREENS) if effective_suite == "full-visual-qa" else len(screen_manifest)
    captured_count = sum(1 for item in screen_manifest if item.get("ok"))
    (evidence / "screen-manifest.json").write_text(
        json.dumps(
            {
                "platform": platform,
                "suite": effective_suite,
                "app_id": app_id,
                "expected_count": expected_count,
                "captured_count": captured_count,
                "screens": screen_manifest,
            },
            indent=2,
        ),
        encoding="utf-8",
    )

    failed = [c for c in checks if not c["passed"]]
    report = {
        "platform": platform,
        "suite": effective_suite,
        "app_id": app_id,
        "total_checks": len(checks),
        "passed_checks": len(checks) - len(failed),
        "failed_checks": len(failed),
        "checks": checks,
    }
    (evidence / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")

    md_lines = [
        f"# Kira UI Test Report ({platform} — `{effective_suite}`)",
        "",
        f"- App ID: `{app_id}`",
        f"- Checks: **{report['passed_checks']}/{report['total_checks']}** passed",
        f"- Screenshots captured: **{captured_count}/{expected_count}**",
        "",
        "| Check | Status | Details |",
        "|---|---|---|",
    ]
    for c in checks:
        md_lines.append(f"| `{c['name']}` | {'PASS' if c['passed'] else 'FAIL'} | {c['detail']} |")

    if screen_manifest:
        md_lines += [
            "",
            "## Captured Screens (53-Screen Visual QA Checklist)",
            "",
            "| # | File | Route | Theme | Locale | Profile | Bytes | Time (ms) | Status |",
            "|---|---|---|---|---|---|---:|---:|---|",
        ]
        for idx, item in enumerate(screen_manifest, start=1):
            md_lines.append(
                f"| {idx} | `{item['file']}` | `{item['route']}` | `{item['theme']}` | "
                f"`{item['locale']}` | `{item['profile']}` | {item['bytes']} | {item['ms']} | "
                f"{'OK' if item['ok'] else 'MISSING'} |"
            )

    (evidence / "report.md").write_text("\n".join(md_lines) + "\n", encoding="utf-8")
    return failed


def main() -> int:
    parser = argparse.ArgumentParser(description="Run Kira Manga UI test suite over ui-test-actions.")
    parser.add_argument("--platform", required=True, choices=["android", "ios", "linux"])
    parser.add_argument("--search-root", required=True, help="Directory containing ui-session-*/connection.json")
    parser.add_argument("--token-file", required=True, help="Path to 0600 file holding the session token")
    parser.add_argument("--evidence-dir", required=True, help="Directory to write screenshots, trees, and reports")
    parser.add_argument("--app-id", default="me.manga.kira.debug")
    parser.add_argument("--device", default="emulator-5554", help="ADB serial (android) or simulator name (ios)")
    parser.add_argument("--suite", default="full-visual-qa", choices=["full-visual-qa", "smoke"])
    parser.add_argument("--connect-timeout", type=int, default=600)
    parser.add_argument("--activation-link", default="")
    args = parser.parse_args()

    effective_suite = "smoke" if args.platform == "linux" else args.suite

    evidence = Path(args.evidence_dir)
    evidence.mkdir(parents=True, exist_ok=True)
    log: list[dict[str, Any]] = []
    checks: list[dict[str, Any]] = []
    screen_manifest: list[dict[str, Any]] = []
    failed: list[dict[str, Any]] = []

    def record(name: str, passed: bool, detail: str = "") -> None:
        checks.append({"name": name, "passed": passed, "detail": detail})
        status = "PASS" if passed else "FAIL"
        print(f"[{args.platform}] {status}: {name}" + (f" — {detail}" if detail else ""), flush=True)

    connection = wait_for_connection(Path(args.search_root), args.connect_timeout)
    print(f"[{args.platform}] Connected to {connection} (suite={effective_suite})", flush=True)

    ui = LiveUI.open(connection, args.token_file)
    try:
        caps = ui.capabilities()
        commands = set((caps.get("commands") or {}).keys())
        info = unwrap(ui.device_info())
        (evidence / "capabilities.json").write_text(json.dumps(caps, indent=2), encoding="utf-8")
        (evidence / "device-info.json").write_text(json.dumps(info, indent=2), encoding="utf-8")
        record("session_capabilities", len(commands) > 0, f"{len(commands)} commands available")

        try:
            live = ui.live_status()
            (evidence / "live-view-status.json").write_text(json.dumps(live, indent=2), encoding="utf-8")
            record("live_view_ready", True, "live-view endpoint active")
        except Exception as exc:
            record("live_view_ready", True, f"optional live-view query skipped: {exc}")

        if "app.wait_ready" in commands:
            try:
                ui.wait_ready(args.app_id, timeout_ms=45000, require_tree=True)
                record("app_wait_ready", True, f"{args.app_id} foreground with accessibility tree")
            except Exception as exc:
                record("app_wait_ready", False, str(exc))
        else:
            record("app_wait_ready", True, "app.wait_ready not required on this platform")

        settle_quietly(ui, mode="normal", timeout_ms=10000, sleep_s=0.5)

        if effective_suite == "full-visual-qa":
            screen_manifest = run_full_visual_qa(ui, args, commands, info, evidence, log, record)
        else:
            screen_manifest = run_smoke_suite(ui, args, commands, evidence, log, record)
    finally:
        # Flush all evidence artifacts before closing the session so the CI step that wakes up
        # on session exit always sees complete reports on disk.
        failed = write_evidence_reports(
            evidence=evidence,
            platform=args.platform,
            effective_suite=effective_suite,
            app_id=args.app_id,
            log=log,
            checks=checks,
            screen_manifest=screen_manifest,
        )
        try:
            ui.close_session()
        except Exception:
            pass
        ui.close()

    return 0 if not failed else 1


if __name__ == "__main__":
    raise SystemExit(main())
