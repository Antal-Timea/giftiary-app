"""Builds the debug app for the capture in a disposable worktree, pointed at the isolated stack.

The repository's app sources are not changed. Into the disposable worktree only, and only for the
build, this writes a debug-source-set network security config allowing cleartext to the emulator's
alias for this machine (10.0.2.2, the local stack serves plain HTTP). It is deleted again
afterwards and never committed; release builds have no such file.

The stack's URL and its local publishable key (the local stack's own demo key, not a credential of
any real project) reach Gradle as -P properties, which outrank every other source; local.properties,
gradle.properties entries and SUPABASE environment overrides are refused or removed first.

The APK is then inspected offline with the SDK's own tools, and the same inspection runs again
before the capture installs it: the compiled BuildConfig.SUPABASE_URL and SUPABASE_PUBLISHABLE_KEY
must equal the isolated stack's values exactly, and the packaged manifest's network security config
must be exactly the temporary rule. If a tool is missing or its output cannot be read, nothing is
installed. Keys are compared, never printed.
"""
import glob
import hashlib
import hmac
import json
import os
import re
import shutil
import subprocess

import hostwatch
import safety
import stack

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "out")
BUILD_OUT = os.path.join(OUT, "build")
PROVENANCE = os.path.join(BUILD_OUT, "build.json")
APK_COPY = os.path.join(BUILD_OUT, "app-debug.apk")
SETTINGS = ("supabase.url", "supabase.publishableKey")

# `--low-memory`: the reviewed bounded build for a host near its memory limit (audit note, section G).
# A fixed list, never extended from the command line or the environment.
LOW_MEMORY_ARGS = ("--max-workers=1", "--no-parallel",
                   "-Dorg.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8",
                   "-Pkotlin.compiler.execution.strategy=in-process")
# Measured stage gate before the bounded build starts, with the isolated stack running.
LOW_MEMORY_GATE_MB = 3700

MANIFEST = """<?xml version="1.0" encoding="utf-8"?>
<!-- Temporary, written by tools/screenshots/build.py into a disposable worktree; never committed. -->
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application android:networkSecurityConfig="@xml/store_shots_local_backend" />
</manifest>
"""
NETWORK_CONFIG = """<?xml version="1.0" encoding="utf-8"?>
<!-- Temporary, written by tools/screenshots/build.py; cleartext only to the emulator's host alias. -->
<network-security-config>
    <domain-config cleartextTrafficPermitted="true">
        <domain includeSubdomains="false">10.0.2.2</domain>
    </domain-config>
</network-security-config>
"""


def gradle_overrides(android, env):
    """Where else a Supabase setting could come from; -P wins over them, but none may exist at all."""
    found = []
    home = env.get("GRADLE_USER_HOME") or os.path.join(os.path.expanduser("~"), ".gradle")
    for path in (os.path.join(android, "gradle.properties"), os.path.join(home, "gradle.properties")):
        if os.path.isfile(path):
            with open(path, encoding="utf-8", errors="replace") as f:
                if re.search(r"(?m)^\s*(systemProp\.)?(org\.gradle\.project\.)?supabase\.", f.read()):
                    found.append(path)
    found += [k for k in env if k.upper().startswith("ORG_GRADLE_PROJECT_SUPABASE")
              or "supabase." in env[k] and k.upper() in ("GRADLE_OPTS", "JAVA_TOOL_OPTIONS", "JAVA_OPTS")]
    return found


EXPECTED_NETWORK_CONFIG = ["E: network-security-config", "E: domain-config", "A: cleartextTrafficPermitted=true",
                           "E: domain", "A: includeSubdomains=false", "T: '10.0.2.2'"]
_ANDROID_ATTR = "http://schemas.android.com/apk/res/android:"


def sdk_tools(env=None):
    """apkanalyzer and aapt2 from the Android SDK named by ANDROID_HOME or ANDROID_SDK_ROOT."""
    env = os.environ if env is None else env
    sdk = env.get("ANDROID_HOME") or env.get("ANDROID_SDK_ROOT")
    if not sdk:
        raise safety.SafetyError("ANDROID_HOME is not set; the APK cannot be inspected")
    windows = os.name == "nt"
    apkanalyzer = os.path.join(sdk, "cmdline-tools", "latest", "bin", "apkanalyzer" + (".bat" if windows else ""))
    versions = sorted(glob.glob(os.path.join(sdk, "build-tools", "*", "aapt2" + (".exe" if windows else ""))),
                      key=lambda path: [int(p) if p.isdigit() else -1 for p in re.split(r"[.-]", os.path.basename(os.path.dirname(path)))])
    if not os.path.isfile(apkanalyzer) or not versions:
        raise safety.SafetyError("apkanalyzer or aapt2 is missing from the Android SDK; the APK cannot be inspected")
    return apkanalyzer, versions[-1]


def _tool(args):
    result = subprocess.run(args, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=300)
    if result.returncode != 0:
        # Tool output can contain the compiled values; only the failure is reported.
        raise safety.SafetyError(f"{os.path.basename(args[0])} could not read the APK (exit {result.returncode})")
    return result.stdout


def build_config_strings(smali):
    """String constants of BuildConfig as apkanalyzer prints them; escaped values are refused, not guessed."""
    values = {}
    for name, raw in re.findall(r'(?m)^\.field public static final (\w+):Ljava/lang/String; = "(.*)"$', smali):
        if "\\" in raw or '"' in raw:
            raise safety.SafetyError(f"BuildConfig.{name} has an escaped value that is not compared")
        values[name] = raw
    return values


def manifest_network_config_id(xmltree):
    """The resource id of the <application> networkSecurityConfig in `aapt2 dump xmltree` output."""
    application = re.search(r"(?ms)^(\s*)E: application \(line=\d+\)\n(.*?)(?=^\1E: |\Z)", xmltree)
    if not application:
        raise safety.SafetyError("the packaged manifest has no application element")
    attributes = application.group(2)
    if re.search(rf"{re.escape(_ANDROID_ATTR)}usesCleartextTraffic\(0x[0-9a-f]+\)=(true|-1)", attributes):
        raise safety.SafetyError("the packaged manifest allows cleartext everywhere")
    ids = re.findall(rf"(?m)^\s*A: {re.escape(_ANDROID_ATTR)}networkSecurityConfig\(0x[0-9a-f]+\)=@(0x[0-9a-f]{{8}})$", attributes)
    if len(ids) != 1:
        raise safety.SafetyError("the packaged manifest has no single network security config")
    return ids[0]


def resource_files(resources, resource_id):
    """(name, [files]) of one resource in `aapt2 dump resources` output."""
    match = re.search(rf"(?m)^\s*resource {resource_id} (\S+)\n((?:\s+\(.*\n?)*)", resources)
    if not match:
        raise safety.SafetyError("the network security config resource is not in the APK")
    return match.group(1), re.findall(r"\(file\) (\S+)", match.group(2))


def network_config_lines(xmltree):
    return [re.sub(r" \(line=\d+\)$", "", line.strip()) for line in xmltree.splitlines() if line.strip()]


def compiled_backend_problems(apk, publishable, env=None):
    """Exact compiled evidence that the APK talks only to the isolated stack; empty when it does."""
    apkanalyzer, aapt2 = sdk_tools(env)
    problems = []
    values = build_config_strings(_tool([apkanalyzer, "dex", "code", "--class", "app.giftiary.BuildConfig", apk]))
    if values.get("SUPABASE_URL") != safety.EMULATOR_API:
        problems.append("BuildConfig.SUPABASE_URL is not the isolated stack")
    if not publishable or not hmac.compare_digest(values.get("SUPABASE_PUBLISHABLE_KEY", ""), publishable):
        problems.append("BuildConfig.SUPABASE_PUBLISHABLE_KEY is not the isolated stack's key")
    resource_id = manifest_network_config_id(_tool([aapt2, "dump", "xmltree", "--file", "AndroidManifest.xml", apk]))
    name, files = resource_files(_tool([aapt2, "dump", "resources", apk]), resource_id)
    if name != "xml/store_shots_local_backend" or len(files) != 1:
        problems.append("the network security config is not exactly the temporary local rule")
    else:
        config = network_config_lines(_tool([aapt2, "dump", "xmltree", "--file", files[0], apk]))
        if config != EXPECTED_NETWORK_CONFIG:
            problems.append("the packaged network security config is not exactly cleartext to 10.0.2.2")
    return problems + safety.apk_backend_problems(apk)


def sha256(path):
    with open(path, "rb") as f:
        return hashlib.sha256(f.read()).hexdigest()


def parse_args(argv):
    """(worktree, low_memory); any unknown, repeated or empty argument is refused before anything runs."""
    worktree, flags = None, set()
    for arg in argv:
        if arg in (safety.OPT_IN, "--low-memory") and arg not in flags:
            flags.add(arg)
        elif arg.startswith("--worktree=") and worktree is None and arg != "--worktree=":
            worktree = arg.split("=", 1)[1]
        else:
            raise SystemExit(f"build: unknown, repeated or empty argument {arg!r}")
    safety.require_opt_in(argv)
    if not worktree:
        raise SystemExit("Pass --worktree=PATH: a separate, clean, disposable worktree of this repository.")
    return worktree, "--low-memory" in flags


def gradle_command(gradlew, publishable, low_memory):
    properties = [f"-Psupabase.url={safety.EMULATOR_API}", f"-Psupabase.publishableKey={publishable}"]
    return [gradlew, "--no-daemon", ":app:assembleDebug", *(LOW_MEMORY_ARGS if low_memory else ()), *properties]


def require_bounded_build(summary):
    """The watched build really ran bounded, as shown by what ran in its job (see hostwatch)."""
    problems = hostwatch.bounded_build_problems(summary["kinds"])
    if problems:
        raise safety.SafetyError("the bounded build is not proven: " + "; ".join(problems))


def build(argv):
    worktree, low_memory = parse_args(argv)
    worktree = safety.require_disposable_worktree(worktree, stack.REPO)
    settings = stack.status()
    android = os.path.join(worktree, "giftiary-android")
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith("ORG_GRADLE_PROJECT_SUPABASE")}
    overrides = gradle_overrides(android, dict(os.environ))
    if overrides:
        raise safety.SafetyError("Supabase settings are also defined elsewhere (" + ", ".join(overrides) +
                                 "); remove them so only the isolated stack can be built in")
    memory_log = os.path.join(BUILD_OUT, "memory.csv")
    if os.path.lexists(PROVENANCE) or os.path.lexists(APK_COPY) or os.path.lexists(memory_log):
        raise SystemExit(f"{BUILD_OUT} holds an earlier build; delete it to build again")
    if low_memory:
        hostwatch.require_supported()
        hidden = [k for k in hostwatch.JVM_ENVIRONMENT if os.environ.get(k)]
        if hidden:
            raise SystemExit(f"{', '.join(hidden)} would change the build JVM without showing on its command line; "
                             "unset it for the bounded build")
        available = hostwatch.available_mb()
        if available < LOW_MEMORY_GATE_MB:
            raise SystemExit(f"Available memory {available} MB is below the {LOW_MEMORY_GATE_MB} MB gate for "
                             "the bounded build; nothing was started")
    summary = None
    debug = os.path.join(android, "app", "src", "debug")
    created = False
    try:
        os.mkdir(debug)  # fails if anything appeared there since the check; then nothing is removed
        created = True
        os.makedirs(os.path.join(debug, "res", "xml"))
        with open(os.path.join(debug, "AndroidManifest.xml"), "w", encoding="utf-8") as f:
            f.write(MANIFEST)
        with open(os.path.join(debug, "res", "xml", "store_shots_local_backend.xml"), "w", encoding="utf-8") as f:
            f.write(NETWORK_CONFIG)
        gradlew = os.path.join(android, "gradlew.bat" if os.name == "nt" else "gradlew")
        command = gradle_command(gradlew, settings["publishable"], low_memory)
        if low_memory:
            os.makedirs(BUILD_OUT, exist_ok=True)
            with open(memory_log, "x", encoding="utf-8", buffering=1) as log:
                summary = hostwatch.run_watched(command, android, env, log)
            returncode = summary["returncode"]
        else:
            returncode = subprocess.run(command, cwd=android, env=env,
                                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode
        if returncode != 0:
            raise SystemExit("assembleDebug failed; run it by hand in the worktree to see why.")
    finally:
        if created:
            shutil.rmtree(debug)
    if safety.git(worktree, "status", "--porcelain"):
        raise SystemExit(f"{worktree} is not clean after the build; inspect it before capturing.")
    if low_memory:
        require_bounded_build(summary)
    apk = os.path.join(android, "app", "build", "outputs", "apk", "debug", "app-debug.apk")
    problems = compiled_backend_problems(apk, settings["publishable"])
    if problems:
        raise SystemExit("The built APK is not usable for the capture: " + "; ".join(problems))
    os.makedirs(BUILD_OUT, exist_ok=True)
    shutil.copyfile(apk, APK_COPY)
    provenance = {"commit": safety.git(worktree, "rev-parse", "HEAD"), "apk_sha256": sha256(APK_COPY),
                  "backend": safety.EMULATOR_API,
                  "publishable_sha256": hashlib.sha256(settings["publishable"].encode()).hexdigest(),
                  "gradle_options": list(LOW_MEMORY_ARGS) if low_memory else []}
    with open(PROVENANCE, "w", encoding="utf-8") as f:
        json.dump(provenance, f, indent=2)
    print(f"Built {provenance['commit'][:10]} debug APK for {safety.EMULATOR_API}, sha256 {provenance['apk_sha256']}.")


def verified_apk(commit, publishable):
    """The recorded APK, only if unchanged, built from the intended commit, and compiled for the running isolated stack."""
    if not re.fullmatch(r"[0-9a-f]{40}", commit or ""):
        raise SystemExit("Pass --commit=<full 40-character commit> the capture is meant to show.")
    try:
        with open(PROVENANCE, encoding="utf-8") as f:
            provenance = json.load(f)
    except (OSError, ValueError):
        raise safety.SafetyError("there is no readable build record; run `build` first")
    if provenance.get("commit") != commit:
        raise safety.SafetyError("the recorded build is of another commit")
    if provenance.get("backend") != safety.EMULATOR_API:
        raise safety.SafetyError("the recorded build is for another backend")
    if not os.path.isfile(APK_COPY) or sha256(APK_COPY) != provenance.get("apk_sha256"):
        raise safety.SafetyError("the APK differs from the one recorded at build time")
    problems = compiled_backend_problems(APK_COPY, publishable)
    if problems:
        raise safety.SafetyError("; ".join(problems))
    return APK_COPY, provenance
