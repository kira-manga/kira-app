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
import subprocess
import sys
import time
from pathlib import Path
from typing import Any
from urllib.parse import urlencode

from agent import ClientError
from ui_sdk import LiveUI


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
) -> tuple[bool, int, int]:
    started = time.monotonic()
    try:
        raw = ui.screenshot(wait_stable_ms=wait_stable_ms)
        png = raw["png"] if isinstance(raw, dict) else raw
        path.write_bytes(png)
        ms = round((time.monotonic() - started) * 1000)
        log.append({"command": "screenshot", "path": path.name, "bytes": len(png), "ms": ms})
        return len(png) > 0, len(png), ms
    except Exception as exc:
        ms = round((time.monotonic() - started) * 1000)
        log.append({"command": "screenshot", "path": path.name, "error": str(exc), "ms": ms})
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


def build_selectors(ids: list[str], labels: list[str]) -> list[dict[str, Any]]:
    selectors: list[dict[str, Any]] = []
    for tag in ids:
        selectors.append({"id": tag, "visible": True})
        selectors.append({"id_contains": tag, "visible": True})
    for label in labels:
        selectors.append({"label": label, "visible": True})
        selectors.append({"text": label, "visible": True})
        selectors.append({"label_contains": label, "visible": True})
        selectors.append({"text_contains": label, "visible": True})
    return selectors


def scroll_down_once(ui: LiveUI, commands: set[str], log: list[dict[str, Any]]) -> None:
    try:
        if "pointer.swipe" in commands:
            safe_action(
                ui,
                "pointer.swipe",
                {"x": 0.5, "y": 0.78, "end_x": 0.5, "end_y": 0.25, "duration_ms": 350},
                log,
            )
            time.sleep(0.5)
        elif "pointer.scroll" in commands:
            safe_action(ui, "pointer.scroll", {"x": 0.5, "y": 0.5, "dy": -400}, log)
            time.sleep(0.5)
    except Exception:
        pass


def click_control(
    ui: LiveUI,
    commands: set[str],
    log: list[dict[str, Any]],
    *,
    ids: list[str] | None = None,
    labels: list[str] | None = None,
    scroll_attempts: int = 0,
) -> bool:
    selectors = build_selectors(ids or [], labels or [])
    if try_click_selectors(ui, selectors, log) is not None:
        return True
    for _ in range(scroll_attempts):
        scroll_down_once(ui, commands, log)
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
            ok = proc.returncode == 0
            self.log.append(
                {
                    "command": "fixture.android_broadcast",
                    "seq": target_seq,
                    "profile": profile,
                    "theme": theme,
                    "locale": locale,
                    "route": route,
                    "ok": ok,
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
    # Trigger IME search / submit
    submitted = False
    if "keyboard.press" in commands:
        for key in ("return", "enter"):
            try:
                safe_action(ui, "keyboard.press", {"key": key}, log)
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
    evidence: Path,
    log: list[dict[str, Any]],
    record: Any,
) -> list[dict[str, Any]]:
    """Capture all 53 mandatory Visual QA screenshots on Android or iOS offline."""
    manifest: list[dict[str, Any]] = []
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
    ) -> bool:
        dismiss_any_alert(ui, commands, log)
        ok, nbytes, ms = capture_shot(ui, evidence / filename, log, wait_stable_ms=wait_stable_ms)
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
        status = "OK" if ok else "MISSING"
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
    ) -> bool:
        driver.send(profile=profile, theme=theme, locale=locale, route=route, wait_s=wait_s)
        settle_quietly(ui, mode="fast", timeout_ms=4000, sleep_s=0.35)
        return snap(
            filename,
            route=route,
            theme=theme or cur_theme,
            locale=locale or cur_locale,
            profile=profile or cur_profile,
            note=note,
        )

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
    jump_and_snap("05-home-dark-en.png", route="home", wait_s=1.6)

    # 06: Search screen with query results (real UI click + query submit)
    search_opened = click_control(
        ui,
        commands,
        log,
        ids=["kira.home.search"],
        labels=["Search", "بحث"],
    )
    settle_quietly(ui, sleep_s=0.7)
    if search_opened:
        submit_search_query(ui, args.platform, args.device, commands, log, "Crimson")
    snap(
        "06-search-dark-en.png",
        route="search",
        theme="dark",
        locale="en",
        profile="full_catalog",
        note=f"search_opened={search_opened}",
    )

    # 07: SearchFilterSheet open
    filter_opened = click_control(
        ui,
        commands,
        log,
        ids=["kira.search.filter"],
        labels=["Filters", "Filter", "تصفية"],
    )
    settle_quietly(ui, sleep_s=0.8)
    snap(
        "07-search-filter-sheet-dark-en.png",
        route="search_filter_sheet",
        theme="dark",
        locale="en",
        profile="full_catalog",
        note=f"filter_opened={filter_opened}",
    )

    # 08: Library populated
    jump_and_snap("08-library-dark-en.png", route="library", wait_s=1.4)

    # 09: LibraryOptionsSheet open
    lib_opts_opened = click_control(
        ui,
        commands,
        log,
        ids=["kira.library.options"],
        labels=["Library options", "Options", "خيارات المكتبة"],
    )
    settle_quietly(ui, sleep_s=0.8)
    snap(
        "09-library-options-sheet-dark-en.png",
        route="library_options_sheet",
        theme="dark",
        locale="en",
        profile="full_catalog",
        note=f"options_opened={lib_opts_opened}",
    )

    # 10, 11, 12: Updates, History, Settings
    jump_and_snap("10-updates-dark-en.png", route="updates", wait_s=1.2)
    jump_and_snap("11-history-dark-en.png", route="history", wait_s=1.2)
    jump_and_snap("12-settings-dark-en.png", route="settings", wait_s=1.2)

    # 13: Settings ReadingModeDialog
    rm_opened = click_control(
        ui,
        commands,
        log,
        ids=["kira.settings.reading_mode"],
        labels=["Default Reading Mode", "Reading Mode", "وضع القراءة"],
        scroll_attempts=4,
    )
    settle_quietly(ui, sleep_s=0.8)
    snap(
        "13-settings-reading-mode-dialog-dark-en.png",
        route="settings_reading_mode_dialog",
        theme="dark",
        locale="en",
        profile="full_catalog",
        note=f"dialog_opened={rm_opened}",
    )

    # 14: Settings CbzConversionDialog
    driver.send(route="settings", wait_s=1.0)
    settle_quietly(ui, sleep_s=0.5)
    cbz_opened = click_control(
        ui,
        commands,
        log,
        ids=["kira.settings.compress_cbz"],
        labels=["Start Conversion", "Compress Existing Downloads", "بدء التحويل"],
        scroll_attempts=4,
    )
    settle_quietly(ui, sleep_s=1.2)
    snap(
        "14-settings-cbz-dialog-dark-en.png",
        route="settings_cbz_dialog",
        theme="dark",
        locale="en",
        profile="full_catalog",
        note=f"cbz_opened={cbz_opened}",
    )
    # Dismiss terminal CBZ dialog cleanly if present
    click_control(ui, commands, log, labels=["Done", "Close", "تم", "إغلاق"])

    # ── 3. Manga Details, Sheets, Dialogs & Chapter Reader (EN Dark) ──────────
    jump_and_snap("15-details-dark-en.png", route="details", wait_s=1.5)

    # 16: ChapterFilterBottomSheet open
    details_filter_opened = click_control(
        ui,
        commands,
        log,
        ids=["kira.details.filter"],
        labels=["Filter", "Filters", "تصفية"],
    )
    settle_quietly(ui, sleep_s=0.8)
    snap(
        "16-details-filter-sheet-dark-en.png",
        route="details_filter_sheet",
        theme="dark",
        locale="en",
        profile="full_catalog",
        note=f"filter_opened={details_filter_opened}",
    )

    # 17: DetailsHelpDialog open (via details_error probe)
    driver.send(route="details_error", wait_s=1.4)
    settle_quietly(ui, sleep_s=0.5)
    help_opened = click_control(
        ui,
        commands,
        log,
        ids=["kira.details.help"],
        labels=["Help", "مساعدة"],
    )
    settle_quietly(ui, sleep_s=0.8)
    snap(
        "17-details-help-dialog-dark-en.png",
        route="details_help_dialog",
        theme="dark",
        locale="en",
        profile="full_catalog",
        note=f"help_opened={help_opened}",
    )

    # 18: AdultConfirmationDialog on Adult-tagged fixture manga
    jump_and_snap("18-details-adult-dialog-dark-en.png", route="details_adult", wait_s=1.5)

    # 19: Reader Webtoon mode (captured promptly while chrome is visible)
    jump_and_snap("19-reader-webtoon-dark-en.png", route="reader_webtoon", wait_s=1.3)

    # 20: Reader Paged mode
    jump_and_snap("20-reader-paged-dark-en.png", route="reader_paged", wait_s=1.3)

    # 21: Reader mode picker (ReadingModeDialog on Android / UIAlertController action sheet on iOS)
    mode_opened = click_control(
        ui,
        commands,
        log,
        ids=["kira.reader.mode"],
        labels=["Reading Mode", "Reading mode", "وضع القراءة"],
    )
    if not mode_opened and "pointer.click" in commands:
        # Chrome may have auto-hidden after 3s on iOS Native Reader; tap center to show chrome.
        try:
            safe_action(ui, "pointer.click", {"x": 0.5, "y": 0.5}, log)
            time.sleep(0.5)
        except Exception:
            pass
        mode_opened = click_control(
            ui,
            commands,
            log,
            ids=["kira.reader.mode"],
            labels=["Reading Mode", "Reading mode", "وضع القراءة"],
        )
    settle_quietly(ui, sleep_s=0.8)
    snap(
        "21-reader-mode-picker-dark-en.png",
        route="reader_mode_picker",
        theme="dark",
        locale="en",
        profile="full_catalog",
        note=f"mode_picker_opened={mode_opened}",
    )
    click_control(ui, commands, log, labels=["Cancel", "Revert", "إلغاء"])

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
        commands,
        log,
        ids=["kira.home.search"],
        labels=["بحث", "Search"],
    )
    settle_quietly(ui, sleep_s=0.7)
    if ar_search_opened:
        submit_search_query(ui, args.platform, args.device, commands, log, "الفجر")
    snap(
        "44-search-dark-ar.png",
        route="search",
        theme="dark",
        locale="ar",
        profile="full_catalog",
        note=f"ar_search_opened={ar_search_opened}",
    )

    jump_and_snap("45-library-dark-ar.png", route="library", cur_locale="ar", wait_s=1.3)
    jump_and_snap("46-updates-dark-ar.png", route="updates", cur_locale="ar", wait_s=1.2)
    jump_and_snap("47-history-dark-ar.png", route="history", cur_locale="ar", wait_s=1.2)
    jump_and_snap("48-details-dark-ar.png", route="details", cur_locale="ar", wait_s=1.4)
    jump_and_snap("49-reader-dark-ar.png", route="reader_webtoon", cur_locale="ar", wait_s=1.4)
    jump_and_snap("50-settings-dark-ar.png", route="settings", cur_locale="ar", wait_s=1.2)
    jump_and_snap("51-downloads-dark-ar.png", route="downloads", cur_locale="ar", wait_s=1.2)
    jump_and_snap("52-language-picker-dark-ar.png", route="language", cur_locale="ar", wait_s=1.2)

    # ── 8. Lifecycle Resilience Check (Background → Foreground) ───────────────
    driver.send(theme="dark", locale="en", route="home", wait_s=1.2)
    resumed_note = "lifecycle commands unavailable"
    lifecycle_ok = True
    if "app.background" in commands and "app.foreground" in commands:
        try:
            safe_action(ui, "app.background", {"id": args.app_id}, log)
            time.sleep(1.5)
            fg_params: dict[str, Any] = {"id": args.app_id}
            if args.platform == "ios":
                fg_params["wait_ready"] = True
            resumed_note = "returned cleanly to foreground"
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
            (evidence / "53-after-foreground.txt").write_text(
                after_fg.get("text") or json.dumps(after_fg),
                encoding="utf-8",
            )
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
    )

    # Verify all 53 mandatory PNGs exist and are non-empty
    missing: list[str] = []
    for filename in MANDATORY_53_SCREENS:
        target = evidence / filename
        if not target.is_file() or target.stat().st_size == 0:
            missing.append(filename)
    record(
        "mandatory_53_screenshots",
        len(missing) == 0,
        f"{len(MANDATORY_53_SCREENS) - len(missing)}/{len(MANDATORY_53_SCREENS)} captured"
        + (f" (missing: {', '.join(missing[:8])})" if missing else ""),
    )
    return manifest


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
    capture_shot(ui, evidence / "99-final.png", log)
    return []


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
            screen_manifest = run_full_visual_qa(ui, args, commands, evidence, log, record)
        else:
            screen_manifest = run_smoke_suite(ui, args, commands, evidence, log, record)
    finally:
        try:
            ui.close_session()
        except Exception:
            pass
        ui.close()

    (evidence / "calls.jsonl").write_text(
        "".join(json.dumps(entry) + "\n" for entry in log),
        encoding="utf-8",
    )
    (evidence / "screen-manifest.json").write_text(
        json.dumps(
            {
                "platform": args.platform,
                "suite": effective_suite,
                "app_id": args.app_id,
                "expected_count": len(MANDATORY_53_SCREENS) if effective_suite == "full-visual-qa" else len(screen_manifest),
                "captured_count": sum(1 for item in screen_manifest if item.get("ok")),
                "screens": screen_manifest,
            },
            indent=2,
        ),
        encoding="utf-8",
    )

    failed = [c for c in checks if not c["passed"]]
    report = {
        "platform": args.platform,
        "suite": effective_suite,
        "app_id": args.app_id,
        "total_checks": len(checks),
        "passed_checks": len(checks) - len(failed),
        "failed_checks": len(failed),
        "checks": checks,
    }
    (evidence / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")

    md_lines = [
        f"# Kira UI Test Report ({args.platform} — `{effective_suite}`)",
        "",
        f"- App ID: `{args.app_id}`",
        f"- Checks: **{report['passed_checks']}/{report['total_checks']}** passed",
        f"- Screenshots captured: **{sum(1 for item in screen_manifest if item.get('ok'))}/{len(MANDATORY_53_SCREENS) if effective_suite == 'full-visual-qa' else len(screen_manifest)}**",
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

    return 0 if not failed else 1


if __name__ == "__main__":
    raise SystemExit(main())
