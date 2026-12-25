#!/usr/bin/env python3
"""Fail when a JVM test skipped itself that tools/expected_skips.txt does not name.

JUnit reports a skipped test in green, so CI runs this after `./kotlin test -p jvm`. It reads the
reports of that run in build/reports/<module>/jvm.

  tools/check_skips.py [report folder...]
"""
from pathlib import Path
import sys
import xml.etree.ElementTree as ElementTree

ROOT = Path(__file__).resolve().parents[1]


def main():
    folders = [Path(f) for f in sys.argv[1:]] or sorted((ROOT / "build/reports").glob("*/jvm"))
    lines = (ROOT / "tools/expected_skips.txt").read_text().splitlines()
    expected = {line.split("#")[0].strip() for line in lines} - {""}
    ran = 0
    unexpected = []
    for report in (r for f in folders for r in sorted(f.glob("TEST-*.xml"))):
        for case in ElementTree.parse(report).iter("testcase"):
            ran += 1
            skipped = case.find("skipped")
            name = f"{case.get('classname').rsplit('.', 1)[-1]}.{case.get('name')}"
            if skipped is not None and name not in expected:
                reason = next(iter((skipped.text or skipped.get("message") or "").strip().splitlines()), "no reason")
                unexpected.append(f"{name} skipped: {reason}")
    # Reports that moved or changed their form would otherwise pass as a run without skips.
    if ran == 0:
        sys.exit(f"::error::no test in the reports of {', '.join(map(str, folders)) or 'build/reports'}")
    for problem in unexpected:
        print(f"::error::{problem}")
    if unexpected:
        sys.exit(1)
    print(f"{ran} tests, and none skipped but those of tools/expected_skips.txt")


if __name__ == "__main__":
    main()
