#!/usr/bin/env python3
"""Multi-device parity UI test driver for Kira Manga using ui-test-actions SessionGroup.

Drives concurrent Android (KVM emulator) and iOS (Linux x86sim) seats held in one
ubuntu-24.04 GitHub Actions job via `ui-test-actions/ui-test-actions/group`, verifying
side-by-side navigation across core tabs, manga details, settings, and the chapter reader.
"""

from __future__ import annotations

import argparse
import json
import os
import plistlib
import subprocess
import time
from pathlib import Path
from typing import Any
from urllib.parse import urlencode

from ui_sdk import SessionGroup

PARITY_SURFACES: list[tuple[str, tuple[str, ...], tuple[str, ...]]] = [
    ("home", ("Home", "Browse"), ("home", "discover", "popular", "crimson", "edit sources", "kira")),
    ("library", ("Library",), ("library", "crimson", "manga", "options", "filter")),
    ("updates", ("Updates",), ("updates", "chapter", "today", "recent")),
    ("history", ("History",), ("history", "chapter", "continue", "read")),
    ("settings", ("Settings", "More"), ("settings", "theme", "language", "about", "downloads", "backup")),
    ("details", (), ("chapter", "read", "library", "crimson", "bookmark", "description", "synopsis")),
    ("reader_webtoon", (), ("page", "chapter", "webtoon", "reader", "mode", "1")),
]


def unwrap(reply: dict[str, Any] | None) -> dict[str, Any]:
    if not isinstance(reply, dict):
        return {}
    return reply.get("result") if isinstance(reply.get("result"), dict) else reply


def find_ios_app_container(app_id: str) -> Path | None:
    sim_data = Path(os.environ.get("X86SIM_DATA", "/mnt/x86sim/data"))
    if not sim_data.is_dir():
        return None
    for meta in sim_data.glob(
        "**/Containers/Data/Application/*/.com.apple.mobile_container_manager.metadata.plist"
    ):
        try:
            if plistlib.loads(meta.read_bytes()).get("MCMMetadataIdentifier") == app_id:
                return meta.parent
        except Exception:
            continue
    return None


def wait_ios_ack(ack_path: Path, target_seq: int, timeout_s: float = 15.0) -> bool:
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        if ack_path.is_file():
            try:
                data = json.loads(ack_path.read_text(encoding="utf-8"))
                if int(data.get("seq", 0)) >= target_seq:
                    return True
            except Exception:
                pass
        time.sleep(0.25)
    return False


def navigate_surface(
    *,
    ui: Any,
    seat_name: str,
    commands: set[str],
    app_id: str,
    android_device: str,
    route: str,
    tab_labels: tuple[str, ...],
    seq: int,
) -> tuple[bool, str]:
    """Navigate one seat to `route` via the debug fixture channel, falling back to UI tab clicks."""
    is_android = "android" in seat_name.lower()
    is_ios = "ios" in seat_name.lower()

    if is_android:
        cmd = [
            "adb",
            "-s",
            android_device,
            "shell",
            "am",
            "broadcast",
            "-a",
            f"{app_id}.UI_QA_NAVIGATE",
            "-p",
            app_id,
            "--es",
            "seq",
            str(seq),
            "--es",
            "profile",
            "full_catalog",
            "--es",
            "theme",
            "dark",
            "--es",
            "locale",
            "en",
            "--es",
            "route",
            route,
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=20, check=False)
        if proc.returncode == 0 and "broadcast completed" in (proc.stdout or "").lower():
            time.sleep(1.3)
            return True, "android_fixture_broadcast"

    if is_ios:
        container = find_ios_app_container(app_id)
        if container is not None:
            fixture_dir = container / "Library" / "Caches" / "ui_fixtures"
            fixture_dir.mkdir(parents=True, exist_ok=True)
            payload = {
                "seq": seq,
                "profile": "full_catalog",
                "theme": "dark",
                "locale": "en",
                "route": route,
            }
            tmp_path = fixture_dir / "command.json.tmp"
            tmp_path.write_text(json.dumps(payload), encoding="utf-8")
            tmp_path.replace(fixture_dir / "command.json")
            acked = wait_ios_ack(fixture_dir / "ack.json", seq, timeout_s=15.0)
            time.sleep(1.5)
            return acked, "ios_fixture_command_file"
        if "app.deeplink" in commands:
            params = urlencode(
                {"seq": str(seq), "profile": "full_catalog", "theme": "dark", "locale": "en", "route": route}
            )
            ui.action("app.deeplink", {"url": f"kiramanga://debug-qa?{params}"})
            time.sleep(1.5)
            return True, "ios_fixture_deeplink"

    for label in tab_labels:
        for selector in ({"label": label, "visible": True}, {"text": label, "visible": True}):
            try:
                found = unwrap(ui.find(selector))
                if found.get("matched", 0) > 0:
                    ui.action("element.click", {"selector": selector, "settle": "fast"})
                    time.sleep(1.0)
                    return True, f"click:{label}"
            except Exception:
                continue

    return False, "navigation_unavailable"


def verify_app_foreground(
    *,
    seat_name: str,
    app_id: str,
    android_device: str,
    ios_sim_name: str,
) -> tuple[bool, str]:
    """Verify the app under test is in the foreground before capturing parity evidence."""
    lower = seat_name.lower()
    if "android" in lower:
        for attempt in range(2):
            try:
                proc = subprocess.run(
                    ["adb", "-s", android_device, "shell", "dumpsys", "window"],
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
                has_crash_dialog = (
                    "Application Error" in focus_blob or "Application Not Responding" in focus_blob
                )
                if any(app_id in ln for ln in focus_lines) and not has_crash_dialog:
                    return True, focus_blob[:240]
                if attempt == 0:
                    time.sleep(0.5)
                    continue
                return False, f"app_id={app_id} not focused; window=[{focus_blob[:220]}]"
            except Exception as exc:
                if attempt == 0:
                    time.sleep(0.5)
                    continue
                return False, f"dumpsys window error: {exc}"

    if "ios" in lower:
        for attempt in range(2):
            try:
                proc = subprocess.run(
                    ["x86sim", "--phone", ios_sim_name, "app-state", app_id, "--json"],
                    capture_output=True,
                    text=True,
                    timeout=15,
                    check=False,
                )
                payload = json.loads(proc.stdout or "{}")
                apps = payload.get("apps") if isinstance(payload, dict) else None
                is_running = isinstance(payload, dict) and (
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
                if is_running:
                    return True, json.dumps(payload)[:240]
                if attempt == 0:
                    time.sleep(0.5)
                    continue
                return False, f"x86sim app-state not running: {(proc.stdout or proc.stderr or '').strip()[:240]}"
            except Exception as exc:
                if attempt == 0:
                    time.sleep(0.5)
                    continue
                return False, f"x86sim app-state error: {exc}"

    return True, "foreground guard skipped"


def main() -> int:
    parser = argparse.ArgumentParser(description="Run Android + iOS side-by-side Kira parity checks.")
    parser.add_argument("manifest", help="Path to UI_TEST_SESSIONS_MANIFEST JSON")
    parser.add_argument("evidence_dir", help="Directory for side-by-side parity artifacts")
    parser.add_argument("--app-id", default="me.manga.kira.debug")
    parser.add_argument("--android-device", default="emulator-5554")
    parser.add_argument("--ios-sim-name", default=os.environ.get("SIM_NAME", "ci-phone"))
    args = parser.parse_args()

    evidence = Path(args.evidence_dir)
    evidence.mkdir(parents=True, exist_ok=True)

    summary: dict[str, Any] = {"seats": {}, "surfaces": [s[0] for s in PARITY_SURFACES]}
    failures: list[str] = []

    group = SessionGroup.open(Path(args.manifest))
    try:
        seat_names = sorted(group.clients.keys())
        if len(seat_names) < 2:
            failures.append(f"expected at least 2 parity seats, got {len(seat_names)}: {seat_names}")
        for seat_name in seat_names:
            ui = group.device(seat_name)
            seat_dir = evidence / seat_name
            seat_dir.mkdir(parents=True, exist_ok=True)

            caps = ui.capabilities()
            commands = set((caps.get("commands") or {}).keys())
            if "app.wait_ready" in commands:
                try:
                    ui.wait_ready(args.app_id, timeout_ms=45000, require_tree=True)
                except Exception as exc:
                    failures.append(f"{seat_name}: app.wait_ready failed: {exc}")

            try:
                ui.settle(mode="normal", timeout_ms=10000)
            except Exception:
                pass

            initial_tree = unwrap(ui.inspect(format="compact", interactive_only=False))
            initial_text = initial_tree.get("text") or json.dumps(initial_tree)
            (seat_dir / "tree.txt").write_text(initial_text, encoding="utf-8")

            raw_initial = ui.screenshot(wait_stable_ms=300)
            initial_shot = raw_initial["png"] if isinstance(raw_initial, dict) else raw_initial
            (seat_dir / "screen.png").write_bytes(initial_shot)

            if not initial_text.strip() or len(initial_shot) == 0:
                failures.append(f"{seat_name}: empty initial accessibility tree or screenshot")

            surface_results: dict[str, Any] = {}
            for seq, (surface, tab_labels, markers) in enumerate(PARITY_SURFACES, start=1):
                nav_ok, nav_mode = navigate_surface(
                    ui=ui,
                    seat_name=seat_name,
                    commands=commands,
                    app_id=args.app_id,
                    android_device=args.android_device,
                    route=surface,
                    tab_labels=tab_labels,
                    seq=seq,
                )
                try:
                    ui.settle(mode="fast", timeout_ms=5000)
                except Exception:
                    pass

                surface_dir = seat_dir / surface
                surface_dir.mkdir(parents=True, exist_ok=True)
                fg_ok, fg_detail = verify_app_foreground(
                    seat_name=seat_name,
                    app_id=args.app_id,
                    android_device=args.android_device,
                    ios_sim_name=args.ios_sim_name,
                )
                tree = unwrap(ui.inspect(format="compact", interactive_only=False))
                tree_text = tree.get("text") or json.dumps(tree)
                (surface_dir / "tree.txt").write_text(tree_text, encoding="utf-8")

                raw_shot = ui.screenshot(wait_stable_ms=300)
                shot = raw_shot["png"] if isinstance(raw_shot, dict) else raw_shot
                (surface_dir / "screen.png").write_bytes(shot)

                lower = tree_text.lower()
                matched_markers = [marker for marker in markers if marker in lower]
                markers_ok = bool(matched_markers) if markers else True
                surface_ok = nav_ok and fg_ok and bool(tree_text.strip()) and len(shot) > 0 and markers_ok
                if not surface_ok:
                    failures.append(
                        f"{seat_name}/{surface}: parity capture failed "
                        f"(nav_ok={nav_ok}, fg_ok={fg_ok}, fg={fg_detail}, mode={nav_mode}, "
                        f"tree={len(tree_text)}, png={len(shot)}, markers={len(matched_markers)}/{len(markers)})"
                    )

                surface_results[surface] = {
                    "ok": surface_ok,
                    "fg_ok": fg_ok,
                    "nav_mode": nav_mode,
                    "tree_chars": len(tree_text),
                    "screenshot_bytes": len(shot),
                    "matched_markers": matched_markers,
                }

            summary["seats"][seat_name] = {
                "command_count": len(commands),
                "tree_chars": len(initial_text),
                "screenshot_bytes": len(initial_shot),
                "surfaces": surface_results,
            }
    finally:
        close_fn = getattr(group, "close", None)
        if callable(close_fn):
            close_fn()

    if len(summary["seats"]) >= 2:
        for surface, _, _ in PARITY_SURFACES:
            seat_states = {
                seat: bool(info["surfaces"].get(surface, {}).get("ok"))
                for seat, info in summary["seats"].items()
            }
            if len(set(seat_states.values())) > 1:
                failures.append(f"parity divergence on surface '{surface}': {seat_states}")

    summary["passed"] = len(failures) == 0
    summary["failures"] = failures
    (evidence / "parity-report.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")

    lines = [
        "# Kira Multi-Device UI Parity Report (Android + iOS on Linux)",
        "",
        "| Seat | Commands | Initial Tree Chars | Initial Screenshot Bytes | Surfaces Passed |",
        "|---|---:|---:|---:|---|",
    ]
    for seat, info in summary["seats"].items():
        passed_surfaces = sum(1 for item in info["surfaces"].values() if item["ok"])
        total_surfaces = len(info["surfaces"])
        lines.append(
            f"| `{seat}` | {info['command_count']} | {info['tree_chars']} | "
            f"{info['screenshot_bytes']} | {passed_surfaces}/{total_surfaces} |"
        )
    lines.extend(["", "## Per-Surface Parity Matrix", "", "| Surface | Seat | Mode | Tree Chars | PNG Bytes | Markers | Status |", "|---|---|---|---:|---:|---|---|"])
    for surface, _, _ in PARITY_SURFACES:
        for seat, info in summary["seats"].items():
            surf = info["surfaces"].get(surface, {})
            markers_str = ", ".join(surf.get("matched_markers", [])) or "-"
            lines.append(
                f"| `{surface}` | `{seat}` | `{surf.get('nav_mode', '-')}` | "
                f"{surf.get('tree_chars', 0)} | {surf.get('screenshot_bytes', 0)} | "
                f"{markers_str} | {'PASS' if surf.get('ok') else 'FAIL'} |"
            )
    if failures:
        lines.extend(["", "## Failures"] + [f"- {f}" for f in failures])
    (evidence / "parity-report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")

    return 0 if not failures else 1


if __name__ == "__main__":
    raise SystemExit(main())
