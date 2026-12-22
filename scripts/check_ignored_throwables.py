#!/usr/bin/env python3
"""Ratchet gate: fail if new `catch (Throwable ignored)` appears in app/src/main/java.

This does NOT block existing debt; it prevents regressions (REMEDIATION_PLAN 11.1.4).
Update BASELINE downward when debt is reduced.
"""
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app" / "src" / "main" / "java"
# Baseline as of 2026-12-21 (audit). Reduce this number when cleaning up.
# Baseline as of 2026-12-21 (ratchet tightened after bind-fallback fix).
BASELINE = 731
PATTERN = re.compile(r"catch\s*\(\s*Throwable\s+ignored\s*\)")


def main() -> int:
    matches = []
    for path in sorted(SRC.rglob("*.java")):
        try:
            lines = path.read_text(encoding="utf-8", errors="ignore").splitlines()
        except OSError:
            continue
        for i, line in enumerate(lines, 1):
            if PATTERN.search(line):
                matches.append(f"{path.relative_to(ROOT)}:{i}:{line.strip()}")

    count = len(matches)
    print(f"catch(Throwable ignored) count: {count} (baseline {BASELINE})")
    if count > BASELINE:
        print(f"ERROR: {count - BASELINE} new ignored Throwable catches detected.", file=sys.stderr)
        for m in matches[:50]:
            print(m, file=sys.stderr)
        return 1
    if count < BASELINE:
        print(f"OK: debt reduced by {BASELINE - count}. Please lower BASELINE to {count}.")
    else:
        print("OK: no new ignored Throwable catches.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
