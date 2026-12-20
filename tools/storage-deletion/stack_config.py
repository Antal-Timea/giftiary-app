"""Copies the repository's Supabase project into an isolated workdir for the SEC-01 tests.

    python -IB tools/storage-deletion/stack_config.py <repo>/supabase <workdir> [--hold <migration>]...

The copy has its own project id, keeps the API on 127.0.0.1:54321, and turns off what the tests
never use at the start: Studio, analytics, the edge runtime, realtime and the seed file. The
purge-storage function is copied too: the workflow serves it with `supabase functions serve` once
the stack's keys are known. The migrations, the database tests and the function are copied byte
for byte; the repository's own files are never changed.

--hold (repeatable) leaves a migration out of the copy and writes it to <workdir>/held/ instead,
so the stack first starts at the schema before it (to reproduce the original finding), and the
workflow then applies it with `supabase migration up`. Same approach as tools/c2/stack_config.py
(PR #47).
"""
import os
import re
import shutil
import sys
import tomllib

PROJECT_ID = "giftiary-sec01"
API_PORT = 54321
DISABLED_SECTIONS = ("studio", "analytics", "edge_runtime", "realtime", "db.seed")
FUNCTION = "purge-storage"


def isolated_config(text):
    text, count = re.subn(r'(?m)^project_id = ".*"$', f'project_id = "{PROJECT_ID}"', text)
    if count != 1:
        raise SystemExit("config.toml has no single project_id line")
    for section in DISABLED_SECTIONS:
        pattern = rf"(?ms)^(\[{re.escape(section)}\]\n(?:(?!^\[).)*?^enabled = )(?:true|false)$"
        text, count = re.subn(pattern, r"\1false", text, count=1)
        if count != 1:
            raise SystemExit(f"config.toml has no [{section}] enabled line")
    parsed = tomllib.loads(text)
    if parsed["api"]["port"] != API_PORT:
        raise SystemExit(f"the API port is not {API_PORT}")
    if "remotes" in parsed:
        raise SystemExit("config.toml names remotes; the isolated copy must not")
    return text


def ports(config_text):
    """Every port the project's config names, used or not: none may be taken before the stack starts."""
    found = set()

    def walk(table):
        for key, value in table.items():
            if isinstance(value, dict):
                walk(value)
            elif key.endswith("port") and isinstance(value, int):
                found.add(value)

    walk(tomllib.loads(config_text))
    return sorted(found)


def write(source, workdir, hold=()):
    target = os.path.join(workdir, "supabase")
    if os.path.exists(target):
        raise SystemExit("the workdir already holds a project")
    with open(os.path.join(source, "config.toml"), encoding="utf-8") as f:
        config = isolated_config(f.read())
    hold = list(hold)
    migrations = sorted(os.listdir(os.path.join(source, "migrations")))
    if any(h not in migrations for h in hold):
        raise SystemExit("a migration to hold is not in the project")
    if hold and min(hold) <= max(m for m in migrations if m not in hold):
        raise SystemExit("only the latest migrations can be held")
    shutil.copytree(os.path.join(source, "migrations"), os.path.join(target, "migrations"),
                    ignore=lambda _dir, names: [n for n in names if n in hold])
    shutil.copytree(os.path.join(source, "tests"), os.path.join(target, "tests"))
    shutil.copytree(os.path.join(source, "functions", FUNCTION), os.path.join(target, "functions", FUNCTION),
                    ignore=lambda _dir, names: [n for n in names if n.endswith(".test.ts") or n.startswith(".env")])
    if hold:
        os.makedirs(os.path.join(workdir, "held"))
        for h in hold:
            shutil.copy2(os.path.join(source, "migrations", h), os.path.join(workdir, "held", h))
    with open(os.path.join(target, "config.toml"), "w", encoding="utf-8", newline="\n") as f:
        f.write(config)
    return config


if __name__ == "__main__":
    args = sys.argv[1:]
    held = []
    while len(args) >= 4 and args[-2] == "--hold" and re.fullmatch(r"\d{14}_[a-z0-9_]+\.sql", args[-1]):
        held.insert(0, args[-1])
        args = args[:-2]
    if len(args) != 2:
        raise SystemExit(__doc__)
    written = write(args[0], args[1], held)
    # One line, read by the workflow: the ports to check before the start.
    print("ports " + " ".join(str(port) for port in ports(written)))
