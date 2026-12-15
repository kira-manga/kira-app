#!/usr/bin/env python3
"""Convert an Apple .dSYM bundle on Linux into Firebase Crashlytics symbol files.

Uses pinned Mozilla `dump_syms` (Rust, native Linux Mach-O + DWARF parser) to produce:
  - Breakpad `.sym` (for `firebase-crashlytics-buildtools` `-symbolGenerator breakpad`), OR
  - Crashlytics `.cSYM` (tab-delimited `code_mapping` matching `CSymWriter.java`,
    for `firebase-crashlytics-buildtools` `-symbolGenerator csym`).
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
from pathlib import Path


def locate_dwarf_binary(dsym_path: Path) -> Path:
    if dsym_path.is_file():
        return dsym_path
    dwarf_dir = dsym_path / "Contents" / "Resources" / "DWARF"
    if not dwarf_dir.is_dir():
        raise FileNotFoundError(f"dSYM DWARF directory missing: {dwarf_dir}")
    candidates = sorted(p for p in dwarf_dir.iterdir() if p.is_file())
    if len(candidates) != 1:
        raise RuntimeError(f"Expected exactly one DWARF binary under {dwarf_dir}, found {len(candidates)}")
    return candidates[0]


def normalize_uuid(raw: str) -> str:
    cleaned = re.sub(r"[^0-9a-fA-F]", "", raw).lower()
    if len(cleaned) == 33 and cleaned.endswith("0"):
        cleaned = cleaned[:-1]
    if len(cleaned) != 32:
        raise ValueError(f"Unexpected Mach-O UUID length ({len(cleaned)}) from '{raw}'")
    return cleaned


def run_dump_syms(dump_syms_bin: Path, dwarf_binary: Path, arch: str | None) -> str:
    cmd = [str(dump_syms_bin), "--type", "macho"]
    if arch:
        cmd.extend(["--arch", arch])
    cmd.append(str(dwarf_binary))
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        raise RuntimeError(f"dump_syms exited with {proc.returncode}: {proc.stderr.strip()[:400]}")
    if not proc.stdout.startswith("MODULE "):
        raise RuntimeError("dump_syms output did not begin with a Breakpad MODULE record")
    return proc.stdout


def parse_breakpad_metadata(sym_text: str) -> tuple[str, str, str]:
    """Return (arch, uuid_hex32_lower, module_name) from Breakpad text."""
    lines = sym_text.splitlines()
    if not lines or not lines[0].startswith("MODULE "):
        raise ValueError("Missing Breakpad MODULE header")
    parts = lines[0].split(" ", 4)
    if len(parts) < 5:
        raise ValueError(f"Malformed Breakpad MODULE header: {lines[0]}")
    arch = parts[2]
    module_id = parts[3]
    module_name = parts[4]
    code_id = None
    for line in lines[1:30]:
        if line.startswith("INFO CODE_ID "):
            tokens = line.split()
            if len(tokens) >= 3:
                code_id = tokens[2]
                break
    uuid_hex = normalize_uuid(code_id or module_id)
    return arch, uuid_hex, module_name


def convert_breakpad_to_csym(sym_text: str) -> tuple[str, str, str]:
    """Convert Breakpad `.sym` text to Crashlytics `.cSYM` text matching CSymWriter.java.

    Returns (uuid_hex, arch, csym_text).
    """
    arch, uuid_hex, _module_name = parse_breakpad_metadata(sym_text)

    # Map Breakpad file indices -> dense 0-based file table.
    file_index_by_bp_id: dict[int, int] = {}
    files: list[str] = []
    symbol_index: dict[str, int] = {}
    symbols: list[str] = []

    def intern_symbol(name: str) -> int:
        idx = symbol_index.get(name)
        if idx is None:
            idx = len(symbols)
            symbol_index[name] = idx
            symbols.append(name)
        return idx

    # Ranges: list of (offset_int, size_int, sym_idx, file_idx_or_neg1, line_int)
    ranges: list[tuple[int, int, int, int, int]] = []
    func_ranges: list[tuple[int, int, int]] = []
    public_symbols: list[tuple[int, int]] = []

    current_func_sym_idx: int | None = None
    current_func_has_lines = False
    current_func_addr = 0
    current_func_size = 0

    def flush_func_fallback() -> None:
        nonlocal current_func_sym_idx, current_func_has_lines
        if current_func_sym_idx is not None and not current_func_has_lines and current_func_size > 0:
            ranges.append((current_func_addr, current_func_size, current_func_sym_idx, -1, 0))
        current_func_sym_idx = None
        current_func_has_lines = False

    for line in sym_text.splitlines():
        if not line:
            continue
        if line.startswith("FILE "):
            parts = line.split(" ", 2)
            if len(parts) == 3:
                bp_id = int(parts[1])
                file_path = parts[2].replace("\t", " ")
                file_index_by_bp_id[bp_id] = len(files)
                files.append(file_path)
            continue

        if line.startswith("FUNC "):
            flush_func_fallback()
            rest = line[5:]
            if rest.startswith("m "):
                rest = rest[2:]
            parts = rest.split(" ", 3)
            if len(parts) == 4:
                addr = int(parts[0], 16)
                size = int(parts[1], 16)
                name = parts[3].replace("\t", " ")
                sym_idx = intern_symbol(name)
                current_func_sym_idx = sym_idx
                current_func_addr = addr
                current_func_size = size
                current_func_has_lines = False
                func_ranges.append((addr, size, sym_idx))
            continue

        if line.startswith("PUBLIC "):
            flush_func_fallback()
            rest = line[7:]
            if rest.startswith("m "):
                rest = rest[2:]
            parts = rest.split(" ", 2)
            if len(parts) == 3:
                addr = int(parts[0], 16)
                name = parts[2].replace("\t", " ")
                sym_idx = intern_symbol(name)
                public_symbols.append((addr, sym_idx))
            continue

        if line.startswith(("MODULE ", "INFO ", "INLINE", "STACK ")):
            if not line.startswith("INLINE"):
                flush_func_fallback()
            continue

        # Line record belonging to the current FUNC: "<addr_hex> <size_hex> <line_dec> <file_id>"
        if current_func_sym_idx is not None:
            parts = line.split(" ")
            if len(parts) == 4:
                try:
                    addr = int(parts[0], 16)
                    size = int(parts[1], 16)
                    line_no = int(parts[2], 10)
                    bp_file_id = int(parts[3], 10)
                except ValueError:
                    continue
                if size > 0:
                    file_idx = file_index_by_bp_id.get(bp_file_id, -1)
                    ranges.append((addr, size, current_func_sym_idx, file_idx, max(line_no, 0)))
                    current_func_has_lines = True

    flush_func_fallback()

    # Include PUBLIC symbols that do not overlap any DWARF FUNC range (e.g. stripped prebuilt libs).
    if public_symbols:
        covered_starts = {addr for addr, _size, _sym in func_ranges}
        sorted_pub = sorted(public_symbols, key=lambda item: item[0])
        for idx, (addr, sym_idx) in enumerate(sorted_pub):
            if addr in covered_starts:
                continue
            next_addr = sorted_pub[idx + 1][0] if idx + 1 < len(sorted_pub) else addr + 4
            size = max(1, min(next_addr - addr, 0x100000))
            ranges.append((addr, size, sym_idx, -1, 0))

    # Sort ranges by offset ascending and drop duplicate offsets while keeping deterministic output.
    ranges.sort(key=lambda r: (r[0], r[1]))

    # Format matches firebase-crashlytics-buildtools CSymWriter.java exactly:
    # Header: code_mapping\t1\tdwarf\t<uuid>\t<arch>\t<files>\t<symbols>\t<ranges>
    out_lines = [
        f"code_mapping\t1\tdwarf\t{uuid_hex}\t{arch}\t{len(files)}\t{len(symbols)}\t{len(ranges)}",
        f"files\t{len(files)}",
    ]
    out_lines.extend(files)
    out_lines.append(f"symbols\t{len(symbols)}")
    out_lines.extend(symbols)
    out_lines.append(f"ranges\t{len(ranges)}")
    for offset, size, sym_idx, file_idx, line_no in ranges:
        out_lines.append(f"{offset}\t{size}\t{sym_idx}\t{file_idx}\t{line_no}")

    return uuid_hex, arch, "\n".join(out_lines) + "\n"


def main() -> int:
    parser = argparse.ArgumentParser(description="Convert Apple .dSYM to Crashlytics Breakpad or cSYM on Linux.")
    parser.add_argument("--dump-syms", required=True, help="Path to pinned mozilla/dump_syms binary")
    parser.add_argument("--dsym", required=True, help="Path to .dSYM bundle or DWARF binary")
    parser.add_argument("--out-dir", required=True, help="Output directory for generated symbol file")
    parser.add_argument("--format", choices=("breakpad", "csym"), required=True)
    parser.add_argument("--arch", default="arm64", help="Mach-O architecture slice (default: arm64)")
    args = parser.parse_args()

    dump_syms_bin = Path(args.dump_syms)
    if not os.access(dump_syms_bin, os.X_OK):
        raise SystemExit(f"dump_syms binary is not executable: {dump_syms_bin}")

    dwarf_binary = locate_dwarf_binary(Path(args.dsym))
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    sym_text = run_dump_syms(dump_syms_bin, dwarf_binary, args.arch)
    arch, uuid_hex, module_name = parse_breakpad_metadata(sym_text)

    if args.format == "breakpad":
        # Ensure INFO CODE_ID is always present so BreakpadSymbolFileService extracts exact 32-hex UUID.
        if "\nINFO CODE_ID " not in sym_text[:512]:
            first, sep, rest = sym_text.partition("\n")
            sym_text = f"{first}\nINFO CODE_ID {uuid_hex}\n{rest}"
        out_path = out_dir / f"{module_name}-{arch}-{uuid_hex}.sym"
        out_path.write_text(sym_text, encoding="utf-8")
        print(f"Generated Breakpad symbol file: {out_path.name} (uuid={uuid_hex}, arch={arch}, bytes={out_path.stat().st_size})")
    else:
        uuid_hex, arch, csym_text = convert_breakpad_to_csym(sym_text)
        out_path = out_dir / f"{module_name}-{arch}-{uuid_hex}.cSYM"
        out_path.write_text(csym_text, encoding="utf-8")
        print(f"Generated Crashlytics cSYM file: {out_path.name} (uuid={uuid_hex}, arch={arch}, bytes={out_path.stat().st_size})")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
