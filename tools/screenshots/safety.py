"""Fail-closed guards for the store screenshot tooling.

Everything here runs against one dedicated, disposable local Supabase project and one dedicated
emulator. The owner's own local stack ("Giftiary", ports 543xx), the hosted project and any other
device are refused before anything is sent, reset, installed or written.
"""
import glob
import json
import os
import re
import subprocess
import urllib.parse
import zipfile

# The isolated stack: its own project id (so its own containers and volumes) and its own ports.
PROJECT_ID = "giftiary-store-shots"
PORTS = {54320: 55620, 54321: 55621, 54322: 55622, 54323: 55623, 54324: 55624, 54327: 55627, 54329: 55629, 8083: 55683}
API_PORT = PORTS[54321]
DB_PORT = PORTS[54322]
# Exactly this origin: a numeric loopback address, so no hosts file or resolver can redirect it.
LOCAL_API = f"http://127.0.0.1:{API_PORT}"
# What the emulator uses to reach LOCAL_API on this machine; compiled into the capture build.
EMULATOR_API = f"http://10.0.2.2:{API_PORT}"
DB_CONTAINER = f"supabase_db_{PROJECT_ID}"
# The label the Supabase CLI puts on a project's containers.
PROJECT_LABEL = "com.supabase.cli.project"
# Only an AVD created for this purpose is driven; the owner's emulators have other names.
AVD_PREFIX = "GiftiaryStoreShots"
OPT_IN = "--disposable"
API_PATHS = ("/auth/v1/", "/rest/v1/", "/storage/v1/")


class SafetyError(SystemExit):
    def __init__(self, message):
        super().__init__(f"Refusing: {message}")


def require_local_api(url):
    """The isolated stack's API origin and nothing else: not the owner's 54321, not a hosted project."""
    if url != LOCAL_API:
        raise SafetyError(f"the API is not the isolated local screenshot stack ({LOCAL_API})")
    return url


def require_local_url(url):
    """Every HTTP request goes to the isolated stack's API: exact origin, a known API path, nothing else."""
    try:
        parts = urllib.parse.urlsplit(url or "")
        port = parts.port
    except ValueError:
        raise SafetyError("the request URL cannot be parsed")
    # The exact netloc also excludes user info, other spellings of the host and a leading-zero port.
    if (parts.scheme != "http" or parts.netloc != f"127.0.0.1:{API_PORT}" or port != API_PORT or parts.fragment
            or "\\" in url or "/../" in parts.path or "/./" in parts.path or not parts.path.startswith(API_PATHS)):
        raise SafetyError("the request does not go to the isolated local screenshot stack's API")
    return url


def require_opt_in(argv):
    if OPT_IN not in argv:
        raise SafetyError(f"this step deletes, installs or rewrites data; pass {OPT_IN} to confirm it targets "
                          f"only the disposable '{PROJECT_ID}' stack and its dedicated emulator")


def require_stack_status(env):
    """`supabase status -o env` of the isolated stack: its API and database are this machine's 556xx."""
    require_local_api(env.get("API_URL", ""))
    try:
        db = urllib.parse.urlsplit(env.get("DB_URL", ""))
        db_port = db.port
    except ValueError:
        raise SafetyError("the database URL cannot be parsed")
    if db.scheme != "postgresql" or db.hostname != "127.0.0.1" or db_port != DB_PORT:
        raise SafetyError("the database is not the isolated local screenshot stack")


def require_disposable_emulator(serial, avd_name, qemu=None):
    if not re.match(r"^emulator-\d+$", serial or ""):
        raise SafetyError(f"{serial!r} is not an emulator")
    if not (avd_name or "").startswith(AVD_PREFIX):
        raise SafetyError(f"emulator {serial} runs AVD {avd_name!r}; only a disposable AVD named "
                          f"{AVD_PREFIX}* is driven, never an existing one")
    if qemu is not None and qemu != "1":
        raise SafetyError(f"{serial} does not report itself as an emulator (ro.kernel.qemu)")


# Docker Desktop on Windows listens on a named pipe on this machine (authority "."), Docker on Linux and
# macOS on a Unix socket given by an absolute path. Anything else (tcp://, ssh://, a pipe on another
# server, a socket URL with a host, a relative or malformed endpoint) is refused. This checks the
# endpoint's form, not where the daemon physically runs: a local pipe or socket can itself forward to
# another machine, so the capture also requires the owner's trusted local Docker Desktop context.
_LOCAL_PIPE = re.compile(r"^npipe:////\./pipe/[A-Za-z0-9_.-]+$")
_LOCAL_SOCKET = re.compile(r"^unix:///(?!/)[^?#\s]*[^/?#\s]$")


def is_local_docker_endpoint(endpoint):
    if not isinstance(endpoint, str):
        return False
    if _LOCAL_PIPE.match(endpoint):
        return True
    return bool(_LOCAL_SOCKET.match(endpoint)) and "/../" not in endpoint + "/" and "/./" not in endpoint + "/"


def docker_endpoint(env, home=None):
    """The Docker endpoint the docker and supabase commands would use, read offline; never asked of a daemon."""
    if env.get("DOCKER_HOST") and env.get("DOCKER_CONTEXT"):
        raise SafetyError("both DOCKER_HOST and DOCKER_CONTEXT are set; which one Docker uses is ambiguous")
    if env.get("DOCKER_HOST"):
        return env["DOCKER_HOST"]
    config_dir = env.get("DOCKER_CONFIG") or os.path.join(home or os.path.expanduser("~"), ".docker")
    context = env.get("DOCKER_CONTEXT")
    if not context:
        try:
            with open(os.path.join(config_dir, "config.json"), encoding="utf-8") as f:
                context = json.load(f).get("currentContext")
        except FileNotFoundError:
            context = None
        except (OSError, ValueError):
            raise SafetyError("the Docker client configuration cannot be read")
    if not context or context == "default":
        return "npipe:////./pipe/docker_engine" if os.name == "nt" else "unix:///var/run/docker.sock"
    matches = []
    for meta in glob.glob(os.path.join(config_dir, "contexts", "meta", "*", "meta.json")):
        try:
            with open(meta, encoding="utf-8") as f:
                data = json.load(f)
        except (OSError, ValueError):
            continue
        if data.get("Name") == context:
            matches.append((data.get("Endpoints", {}).get("docker", {}) or {}).get("Host", ""))
    if len(matches) != 1:
        raise SafetyError(f"the Docker context {context!r} cannot be resolved locally to one endpoint")
    return matches[0]


def require_local_docker(env, home=None):
    if not is_local_docker_endpoint(docker_endpoint(env, home)):
        raise SafetyError("Docker is not configured for this machine's named pipe or Unix socket "
                          "(DOCKER_HOST or the current context); only a local Docker endpoint is used")


def require_local_adb(env):
    """adb must use this machine's default server; an override could reach another machine's devices."""
    overrides = [k for k in ("ADB_SERVER_SOCKET", "ANDROID_ADB_SERVER_ADDRESS", "ANDROID_ADB_SERVER_PORT") if env.get(k)]
    if overrides:
        raise SafetyError(f"adb server overrides are set ({', '.join(overrides)}); unset them for the capture")


def git(path, *args):
    result = subprocess.run(["git", "-C", path, *args], capture_output=True, text=True)
    if result.returncode != 0:
        raise SafetyError(f"{path} is not a usable git worktree")
    return result.stdout.strip()


def require_real_path(path):
    """No component of path is a symlink or junction: the canonical path is the path itself."""
    absolute = os.path.abspath(path)
    if os.path.normcase(os.path.realpath(absolute)) != os.path.normcase(absolute):
        raise SafetyError(f"{path} is, or lies under, a link")
    probe = absolute
    while True:
        if os.path.islink(probe) or (hasattr(os.path, "isjunction") and os.path.isjunction(probe)):
            raise SafetyError(f"{probe} is a link")
        parent = os.path.dirname(probe)
        if parent == probe:
            return absolute
        probe = parent


def require_disposable_worktree(path, repo_root):
    """The root of a linked worktree of this repository: real path, clean, no local.properties, no debug set.

    The overlay is written only into such a worktree, never into the primary checkout, and never committed.
    """
    path = require_real_path(path)
    if os.path.normcase(os.path.abspath(git(path, "rev-parse", "--show-toplevel"))) != os.path.normcase(path):
        raise SafetyError(f"{path} is not the root of a worktree")
    common = os.path.normcase(os.path.abspath(os.path.join(path, git(path, "rev-parse", "--git-common-dir"))))
    own = os.path.normcase(os.path.abspath(os.path.join(path, git(path, "rev-parse", "--git-dir"))))
    repo_common = os.path.normcase(os.path.abspath(os.path.join(repo_root, git(repo_root, "rev-parse", "--git-common-dir"))))
    if common != repo_common:
        raise SafetyError(f"{path} is not a worktree of this repository")
    if own == common:
        raise SafetyError(f"{path} is the primary checkout; use a separate disposable worktree")
    if git(path, "status", "--porcelain", "--ignored=no"):
        raise SafetyError(f"{path} has uncommitted changes")
    android = os.path.join(path, "giftiary-android")
    for relative in ("giftiary-android", os.path.join("giftiary-android", "app"), os.path.join("giftiary-android", "app", "src")):
        target = os.path.join(path, relative)
        if not os.path.isdir(target):
            raise SafetyError(f"{target} is missing")
        require_real_path(target)
    if os.path.lexists(os.path.join(android, "local.properties")):
        raise SafetyError(f"{path} has a local.properties, which would override the local stack settings")
    debug = os.path.join(android, "app", "src", "debug")
    if os.path.lexists(debug):
        raise SafetyError(f"{debug} already exists; the overlay is only written into a worktree without one")
    return path


def apk_backend_problems(apk):
    """Negative evidence only: a hosted Supabase URL or the owner's 543xx stack anywhere in the APK's code.

    This is no proof of the backend; build.compiled_backend_problems() reads the compiled values exactly.
    """
    try:
        with zipfile.ZipFile(apk) as archive:
            dex = b"".join(archive.read(n) for n in archive.namelist() if re.fullmatch(r"classes\d*\.dex", n))
    except (OSError, zipfile.BadZipFile):
        return ["the APK cannot be read"]
    problems = []
    if not dex:
        problems.append("the APK has no code")
    if re.search(rb"https://[a-z0-9]{20}\.supabase\.co", dex):
        problems.append("the APK contains a hosted Supabase URL")
    if re.search(rb"http://(10\.0\.2\.2|127\.0\.0\.1|localhost):543\d\d", dex):
        problems.append("the APK contains the owner's local stack address")
    return problems
