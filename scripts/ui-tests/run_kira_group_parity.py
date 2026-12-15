#!/usr/bin/env python3
"""Multi-device parity UI test driver for Kira Manga using ui-test-actions SessionGroup.

Drives concurrent Android (KVM emulator) and iOS (Linux x86sim) seats held in one
ubuntu-24.04 GitHub Actions job via `ui-test-actions/ui-test-actions/group`.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Any

from ui_sdk import SessionGroup


def unwrap(reply: dict[str, Any] | None) -> dict[str, Any]:
    if not isinstance(reply, dict):
        return {}
    return reply.get("result") if isinstance(reply.get("result"), dict) else reply


def main() -> int:
    parser = argparse.ArgumentParser(description="Run Android + iOS side-by-side Kira parity checks.")
    parser.add_argument("manifest", help="Path to UI_TEST_SESSIONS_MANIFEST JSON")
    parser.add_argument("evidence_dir", help="Directory for side-by-side parity artifacts")
    parser.add_argument("--app-id", default="me.manga.kira.debug")
    args = parser.parse_args()

    evidence = Path(args.evidence_dir)
    evidence.mkdir(parents=True, exist_ok=True)

    summary: dict[str, Any] = {"seats": {}}
    failures: list[str] = []

    with SessionGroup.open(Path(args.manifest)) as group:
        for seat_name in group.sessions():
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

            tree = unwrap(ui.inspect(format="compact", interactive_only=False))
            tree_text = tree.get("text") or json.dumps(tree)
            (seat_dir / "tree.txt").write_text(tree_text, encoding="utf-8")

            raw_shot = ui.screenshot(wait_stable_ms=300)
            shot = raw_shot["png"] if isinstance(raw_shot, dict) else raw_shot
            (seat_dir / "screen.png").write_bytes(shot)

            if not tree_text.strip() or len(shot) == 0:
                failures.append(f"{seat_name}: empty accessibility tree or screenshot")

            summary["seats"][seat_name] = {
                "command_count": len(commands),
                "tree_chars": len(tree_text),
                "screenshot_bytes": len(shot),
            }

    summary["passed"] = len(failures) == 0
    summary["failures"] = failures
    (evidence / "parity-report.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")

    lines = [
        "# Kira Multi-Device UI Parity Report (Android + iOS on Linux)",
        "",
        "| Seat | Commands | Tree Chars | Screenshot Bytes |",
        "|---|---|---|---|",
    ]
    for seat, info in summary["seats"].items():
        lines.append(
            f"| `{seat}` | {info['command_count']} | {info['tree_chars']} | {info['screenshot_bytes']} |"
        )
    if failures:
        lines.extend(["", "## Failures"] + [f"- {f}" for f in failures])
    (evidence / "parity-report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")

    return 0 if not failures else 1


if __name__ == "__main__":
    raise SystemExit(main())
