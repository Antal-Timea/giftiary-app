"""Reduces a pg_prove log to fixed-format lines: test file names, line numbers, counts and SQLSTATEs.

The CI summary must never carry error text (it can quote data), so nothing of a matched line is
copied except the parts these patterns capture, each of a closed alphabet.

    python -IB pgtap_digest.py pgtap.log
"""

import re
import sys

FILE = r"(?:[^\s:]*/)?([0-9]{2}_[a-z0-9_]+\.test\.sql)"
PROGRESS = re.compile(rf"^{FILE} \.+")
PSQL_ERROR = re.compile(rf"^psql:{FILE}:([0-9]{{1,6}}): (?:ERROR|FATAL): +([0-9A-Z]{{5}}):")
SUMMARY = re.compile(rf"^{FILE} \(Wstat: ([0-9]+)(?: \(exited ([0-9]+)\))? Tests: ([0-9]+) Failed: ([0-9]+)\)$")
FAILED = re.compile(r"^ +Failed tests?: +([0-9][0-9, -]{0,200})$")
PLAN = re.compile(r"[Yy]ou planned ([0-9]+) tests? but ran ([0-9]+)")
TOTAL = re.compile(r"^Files=([0-9]+), Tests=([0-9]+),")


def digest(lines):
    out = []
    current = None
    for line in lines:
        line = line.rstrip("\n")
        if m := PSQL_ERROR.match(line):
            current = m.group(1)
            out.append(f"{current}: statement at line {m.group(2)} failed, SQLSTATE {m.group(3)}")
        elif m := SUMMARY.match(line):
            current = m.group(1)
            exited = f", exit {m.group(3)}" if m.group(3) else ""
            out.append(f"{current}: {m.group(4)} test(s) ran, {m.group(5)} failed{exited}")
        elif m := PROGRESS.match(line):
            current = m.group(1)
        elif (m := FAILED.match(line)) and current:
            out.append(f"{current}: failed test numbers {m.group(1).strip()}")
        elif (m := PLAN.search(line)) and current:
            out.append(f"{current}: planned {m.group(1)}, ran {m.group(2)}")
        elif m := TOTAL.match(line):
            out.append(f"all files: {m.group(1)} file(s), {m.group(2)} test(s) ran (ran, not passed)")
    # The same plan line appears in the stream and in the summary: report it once.
    return list(dict.fromkeys(out))


if __name__ == "__main__":
    with open(sys.argv[1], encoding="utf-8", errors="replace") as f:
        print("\n".join(digest(f)))
