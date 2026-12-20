"""The isolated local Supabase stack for store screenshots.

`stack-init` copies the repository's supabase/config.toml and migrations into tools/screenshots/stack/
(git-ignored) under its own project id and ports, so `supabase start --workdir` creates separate
containers and volumes. The owner's own local stack and the hosted project are never touched.

Before any Supabase CLI command runs, the workdir and its config are checked to be exactly that
isolated project (no link, no edit, no remote linkage), and Docker is asked which project owns the
isolated ports. Anything that cannot be proven fails closed.
"""
import os
import re
import shutil
import subprocess
import tomllib

import safety

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
SOURCE = os.path.join(REPO, "supabase")
WORKDIR = os.path.join(HERE, "stack")
CLI_PACKAGE = "supabase@2.121.0"

# Services the app does not use (it has no realtime, edge function or studio client). Turning them off
# keeps the disposable stack small; the database, auth, storage and REST API are unchanged.
DISABLED_SECTIONS = ("studio", "analytics", "edge_runtime", "realtime", "db.seed")


def isolated_config(text):
    """config.toml for the isolated project: own id, own ports, unused services and the seed file off."""
    text, count = re.subn(r'(?m)^project_id = ".*"$', f'project_id = "{safety.PROJECT_ID}"', text)
    if count != 1:
        raise SystemExit("config.toml has no single project_id line")

    def port(match):
        old = int(match.group(2))
        if old not in safety.PORTS:
            raise SystemExit(f"config.toml has an unmapped port {old}; add it to safety.PORTS")
        return f"{match.group(1)}{safety.PORTS[old]}"

    text = re.sub(r"(?m)^((?:port|shadow_port|inspector_port) = )(\d+)$", port, text)
    for section in DISABLED_SECTIONS:
        pattern = rf"(?ms)^(\[{re.escape(section)}\]\n(?:(?!^\[).)*?^enabled = )(?:true|false)$"
        text, count = re.subn(pattern, r"\1false", text, count=1)
        if count != 1:
            raise SystemExit(f"config.toml has no [{section}] enabled line")
    return text


def _ports(node):
    """Every port-like value anywhere in the parsed config."""
    if isinstance(node, dict):
        for key, value in node.items():
            if key.endswith("port") and isinstance(value, int):
                yield value
            else:
                yield from _ports(value)
    elif isinstance(node, list):
        for item in node:
            yield from _ports(item)


def require_isolated_workdir():
    """The workdir is this tool's own real folder holding exactly the isolated config; else refuse.

    Checked before every CLI call, so an edited, copied, linked or remotely linked config can never
    point a start, reset, status or stop at the owner's project.
    """
    workdir = os.path.abspath(WORKDIR)
    if os.path.normcase(os.path.dirname(workdir)) != os.path.normcase(safety.require_real_path(HERE)):
        raise safety.SafetyError("the stack workdir is not tools/screenshots/stack")
    supabase = os.path.join(workdir, "supabase")
    config_path = os.path.join(supabase, "config.toml")
    if not os.path.isfile(config_path):
        raise safety.SafetyError("the isolated stack is not prepared; run `stack-init` first")
    # Each check covers the path and every folder above it, the workdir included.
    safety.require_real_path(config_path)
    safety.require_real_path(os.path.join(supabase, "migrations"))
    for name in os.listdir(supabase):
        if name.startswith(".env") or name == ".temp" and os.path.exists(os.path.join(supabase, ".temp", "project-ref")):
            raise safety.SafetyError(f"the stack workdir has {name}, which could link or reconfigure it")
    with open(config_path, encoding="utf-8") as f:
        text = f.read()
    with open(os.path.join(SOURCE, "config.toml"), encoding="utf-8") as f:
        expected = isolated_config(f.read())
    if text != expected:
        raise safety.SafetyError("the stack config differs from the isolated copy of supabase/config.toml; "
                                 "delete tools/screenshots/stack and run `stack-init` again")
    config = tomllib.loads(text)
    if config.get("project_id") != safety.PROJECT_ID:
        raise safety.SafetyError("the stack config has another project id")
    if config["api"]["port"] != safety.API_PORT or config["db"]["port"] != safety.DB_PORT:
        raise safety.SafetyError("the stack config has other API or database ports")
    if not set(_ports(config)) <= set(safety.PORTS.values()):
        raise safety.SafetyError("the stack config has a port outside the isolated range")
    if "remotes" in config:
        raise safety.SafetyError("the stack config has remote project settings")
    return workdir


def init():
    if os.path.lexists(WORKDIR):
        raise SystemExit(f"{WORKDIR} exists; `stack-stop {safety.OPT_IN}` and delete it to start over")
    target = os.path.join(WORKDIR, "supabase")
    os.makedirs(target)
    with open(os.path.join(SOURCE, "config.toml"), encoding="utf-8") as f:
        config = isolated_config(f.read())
    with open(os.path.join(target, "config.toml"), "w", encoding="utf-8", newline="\n") as f:
        f.write(config)
    shutil.copytree(os.path.join(SOURCE, "migrations"), os.path.join(target, "migrations"))
    require_isolated_workdir()
    print(f"Isolated stack '{safety.PROJECT_ID}' prepared in {WORKDIR} (API {safety.LOCAL_API}).")


def _clean_env():
    """The environment for docker and the CLI: this machine's Docker only, no SUPABASE_* overrides."""
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith(("SUPABASE_", "ORG_GRADLE_PROJECT_SUPABASE"))}
    safety.require_local_docker(env)
    return env


def _cli(*args):
    """The Supabase CLI against the verified isolated workdir, as an argument vector (no shell text)."""
    workdir = require_isolated_workdir()
    env = _clean_env()
    npx = shutil.which("npx")
    if not npx:
        raise safety.SafetyError("npx is not available")
    return subprocess.run([npx, "-y", CLI_PACKAGE, *args, "--workdir", workdir],
                          capture_output=True, text=True, env=env)


def _docker_owners(port):
    """Which Supabase CLI project labels the containers publishing a host port carry."""
    env = _clean_env()
    try:
        result = subprocess.run(["docker", "ps", "--filter", f"publish={port}", "--format",
                                 f'{{{{.Label "{safety.PROJECT_LABEL}"}}}}'], capture_output=True, text=True, env=env)
    except OSError:
        raise safety.SafetyError("Docker cannot be asked which project owns the isolated ports")
    if result.returncode != 0:
        raise safety.SafetyError("Docker cannot be asked which project owns the isolated ports")
    # One line per container; an unlabelled container gives an empty owner, which never matches.
    return [line.strip() for line in result.stdout.splitlines()]


def require_ports_unclaimed():
    """Before starting: no container of another project already publishes an isolated port."""
    for port in (safety.API_PORT, safety.DB_PORT):
        if any(owner != safety.PROJECT_ID for owner in _docker_owners(port)):
            raise safety.SafetyError(f"port {port} is published by a container of another project")


def require_running_identity():
    """The containers serving the isolated API and database are labelled with the isolated project."""
    for port in (safety.API_PORT, safety.DB_PORT):
        owners = _docker_owners(port)
        if not owners or any(owner != safety.PROJECT_ID for owner in owners):
            raise safety.SafetyError(f"port {port} is not served by the '{safety.PROJECT_ID}' containers")


def status():
    """The isolated stack's settings; refuses unless they are the isolated local stack. Never printed."""
    result = _cli("status", "-o", "env")
    if result.returncode != 0:
        raise safety.SafetyError("the isolated stack is not running (supabase status failed)")
    env = dict(re.findall(r'^([A-Z_]+)="?([^"\n]*)"?$', result.stdout, re.M))
    safety.require_stack_status(env)
    require_running_identity()
    key = env.get("SECRET_KEY") or env.get("SERVICE_ROLE_KEY")
    publishable = env.get("PUBLISHABLE_KEY") or env.get("ANON_KEY")
    if not key or not publishable:
        raise safety.SafetyError("the isolated stack reports no local keys")
    return {"url": env["API_URL"], "secret": key, "publishable": publishable}


def _fail(result, step):
    # CLI output may echo keys or connection strings; only the step and exit code are shown.
    raise SystemExit(f"supabase {step} failed (exit {result.returncode}); run it by hand with --debug to see why.")


def start():
    require_isolated_workdir()
    require_ports_unclaimed()
    result = _cli("start")
    if result.returncode != 0:
        _fail(result, "start")
    status()
    print(f"Isolated stack '{safety.PROJECT_ID}' running at {safety.LOCAL_API}.")


def reset(argv):
    safety.require_opt_in(argv)
    status()
    result = _cli("db", "reset", "--local")
    if result.returncode != 0:
        _fail(result, "db reset")
    print(f"Isolated stack '{safety.PROJECT_ID}' reset to the repository migrations.")


def stop(argv):
    safety.require_opt_in(argv)
    require_isolated_workdir()
    # Proven by the verified config even when nothing runs; the CLI only removes this project's volumes.
    for port in (safety.API_PORT, safety.DB_PORT):
        if any(owner != safety.PROJECT_ID for owner in _docker_owners(port)):
            raise safety.SafetyError(f"port {port} is published by a container of another project")
    result = _cli("stop", "--no-backup", "--project-id", safety.PROJECT_ID)
    if result.returncode != 0:
        _fail(result, "stop")
    print(f"Isolated stack '{safety.PROJECT_ID}' stopped and its volumes removed.")
