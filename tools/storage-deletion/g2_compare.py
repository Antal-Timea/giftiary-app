"""Compares a G2 or G2b result from the isolated stack with hosted's, for the compatibility job.

    python -IB tools/storage-deletion/g2_compare.py BASELINE.csv HOSTED.csv ALLOWED.csv

Both CSVs are the check files' own result grids (columns n, check, value, verdict). It passes only
when neither side has a STOP or an unknown verdict, and every 'compare' row has the same value on
both sides, keyed on the check's name. A row on one side only, of any verdict, is a difference. ALLOWED.csv lists
explained differences approved in review (columns check, hosted, local, reason; lines starting
with '#' are notes): one covers a check only when hosted's and the stack's values are exactly the
listed pair, so any other value of that check still fails. It is printed as ALLOWED, never
silently passed.

    python -IB tools/storage-deletion/g2_compare.py --versioning AFTER.csv HOSTED_G2B.csv

checks a G2b result taken after the migrations: both photo buckets present and explicitly DISABLED,
no lifecycle configuration, no delete marker, archived or versioned object (fixed values, each row
'ok'), and the bucket columns and settings rows exactly as on hosted.

Prints check names and counts only: the values are schema text, printed by the job itself.
"""
import csv
import sys


def read(path):
    with open(path, newline="", encoding="utf-8-sig") as f:
        rows = list(csv.DictReader(f))
    if not rows or not {"check", "value", "verdict"} <= set(rows[0]):
        raise ValueError(f"{path}: not a check result")
    names = [r["check"] for r in rows]
    if len(names) != len(set(names)):
        raise ValueError(f"{path}: a check name repeats")
    return {r["check"]: (r["value"], r["verdict"]) for r in rows}


def allowed(path):
    with open(path, newline="", encoding="utf-8") as f:
        rows = list(csv.DictReader(line for line in f if not line.startswith("#")))
    pairs = {}
    for r in rows:
        if not {"check", "hosted", "local", "reason"} <= set(r) or not (r["reason"] or "").strip():
            raise ValueError("an allowed difference needs check, hosted, local and a reason")
        if r["check"] in pairs:
            raise ValueError("an allowed check repeats")
        pairs[r["check"]] = (r["hosted"], r["local"])
    return pairs


def compare(local, hosted, allow):
    """Lines to print, and whether it passes."""
    lines, ok = [], True
    # A row on one side only is a difference whatever its verdict, an 'ok' row included.
    for name in sorted(set(local) ^ set(hosted)):
        lines.append(f"DIFF {'local only' if name in local else 'hosted only'}: {name}")
        ok = False
    for side, rows in (("local", local), ("hosted", hosted)):
        for name, (_, verdict) in sorted(rows.items()):
            if verdict not in ("ok", "compare"):
                lines.append(f"{verdict.upper() if verdict == 'STOP' else 'UNKNOWN'} {side}: {name}")
                ok = False
    for name in sorted(set(local) & set(hosted)):
        a, b = local[name], hosted[name]
        if a[1] != b[1]:
            lines.append(f"DIFF verdict kind: {name}")
            ok = False
            continue
        if a[1] != "compare" or a[0] == b[0]:
            continue
        if allow.get(name) == (b[0], a[0]):
            lines.append(f"ALLOWED value: {name}")
        else:
            lines.append(f"DIFF value: {name}")
            ok = False
    same = sum(1 for n in set(local) & set(hosted) if local[n][1] == "compare" and local[n] == hosted[n])
    lines.append(f"{'PASS' if ok else 'FAIL'}: {same} compare rows equal, {len(local)} local rows, {len(hosted)} hosted rows")
    return lines, ok


VERSIONING = {
    "photo buckets present": "2",
    "photo buckets versioning_status": "gift-photos=DISABLED, profile-avatars=DISABLED",
    "photo buckets with a lifecycle configuration": "0",
    "photo objects: delete markers / archived / versioned": "0 / 0 / 0",
}
AS_HOSTED = ("storage.buckets versioning/lifecycle columns", "photo buckets public / size limit / mime types")


def versioning(after, hosted):
    """Lines to print, and whether the photo buckets are still unversioned after the migrations."""
    lines, ok = [], True
    for name, value in VERSIONING.items():
        if after.get(name) != (value, "ok"):
            lines.append(f"DIFF versioning: {name}")
            ok = False
    for name in AS_HOSTED:
        if name not in hosted or after.get(name) != hosted[name]:
            lines.append(f"DIFF versioning: {name}")
            ok = False
    lines.append(f"{'PASS' if ok else 'FAIL'}: {len(VERSIONING) + len(AS_HOSTED)} versioning rows checked")
    return lines, ok


def main(argv):
    if len(argv) == 4 and argv[1] == "--versioning":
        try:
            lines, ok = versioning(read(argv[2]), read(argv[3]))
        except (OSError, ValueError, csv.Error) as error:
            print(f"refused: {type(error).__name__}")
            return 2
        print("\n".join(lines))
        return 0 if ok else 1
    if len(argv) != 4:
        print("usage: g2_compare.py BASELINE.csv HOSTED.csv ALLOWED.csv | --versioning AFTER.csv HOSTED_G2B.csv")
        return 2
    try:
        lines, ok = compare(read(argv[1]), read(argv[2]), allowed(argv[3]))
    except (OSError, ValueError, csv.Error) as error:
        print(f"refused: {type(error).__name__}")
        return 2
    print("\n".join(lines))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
