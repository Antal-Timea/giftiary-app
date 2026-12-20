"""Host memory and owned-process watch for the low-memory capture plan (Windows only).

A capture on this machine runs close to its physical memory: Docker's VM, a Gradle build and an
emulator in turn. The thresholds below come from the measured plan (audit note, sections G and H):
new work waits while less than TARGET_MB is available, and a run is aborted at once below
CRITICAL_MB, after PAGING_SECONDS of heavy paging, or when memory cannot be measured. Nothing here
changes a system setting.

The bounded build runs in a Windows Job Object created for it: Gradle is started suspended, put into
the job, then resumed, so every process it starts is in the job (the kernel tracks membership, and the
job does not allow breakaway). The job is the only thing ever terminated, and closing it ends anything
left, so no unrelated process can be ended. Exit is proven by the job's own active-process count; a
count that cannot be read is treated as "not proven", never as "exited".
"""
import ctypes
import os
import subprocess
import time
from collections import namedtuple

import safety

TARGET_MB = 1000
CRITICAL_MB = 700
PAGING_PAGES_PER_SECOND = 500
PAGING_SECONDS = 30
# The paging counter needs two samples; after this long without a valid one the watch fails closed.
COUNTER_WARMUP_SECONDS = 10

# What may run inside the build's job. Java processes are told apart by their main class.
GRADLE_CLIENT = "org.gradle.wrapper.GradleWrapperMain"
GRADLE_DAEMON = "org.gradle.launcher.daemon.bootstrap.GradleDaemon"
KOTLIN_DAEMON = "org.jetbrains.kotlin.daemon.KotlinCompileDaemon"
TOOLS = ("cmd.exe", "conhost.exe", "aapt2.exe", "jlink.exe")
HEAP, METASPACE = "-Xmx1536m", "-XX:MaxMetaspaceSize=512m"
# JVM options that would also bound the heap; any of them is a conflict.
CONFLICTING = ("-XX:MaxHeapSize=", "-XX:MaxRAM", "-XX:MaxRAMPercentage=", "-XX:MaxRAMFraction=")
# Environment a JVM reads without it appearing on its command line.
JVM_ENVIRONMENT = ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS")

Member = namedtuple("Member", "name argv")
ABORTS = {"critical": 3, "paging": 4, "counter": 5}


class WatchAbort(Exception):
    """Memory fell to, or could not be proven above, a level where the run must stop at once."""


class Watch:
    """Judges successive samples: ok, pause (no new work), or critical, paging, counter (abort)."""

    def __init__(self, started):
        self.started = started
        self.paging_since = None

    def judge(self, now, available_mb, pages_per_second):
        if available_mb is None or available_mb < CRITICAL_MB:
            return "critical"
        if pages_per_second is None:
            if now - self.started > COUNTER_WARMUP_SECONDS:
                return "counter"
        elif pages_per_second > PAGING_PAGES_PER_SECOND:
            if self.paging_since is None:
                self.paging_since = now
            if now - self.paging_since >= PAGING_SECONDS:
                return "paging"
        else:
            self.paging_since = None
        return "pause" if available_mb < TARGET_MB else "ok"


# --- what ran in the job ----------------------------------------------------------------------------

def java_main(argv):
    """(JVM options, main class) of a java argv; main is None for -jar, modules, @argfiles or none."""
    options, i = [], 1
    while i < len(argv):
        arg = argv[i]
        if arg.startswith("@") or arg in ("-jar", "--module", "-m"):
            return options, None
        if arg in ("-cp", "-classpath", "--class-path", "-p", "--module-path"):
            i += 2
            continue
        if not arg.startswith("-"):
            return options, arg
        options.append(arg)
        i += 1
    return options, None


def classify(member):
    """The kind of one job member, from its image name and argv; the argv itself is never kept."""
    if member is None:
        return {"kind": "unknown"}
    name = member.name.lower()
    if name in ("java.exe", "javaw.exe"):
        options, main = java_main(member.argv)
        if main == GRADLE_CLIENT:
            return {"kind": "gradle-client"}
        if main == GRADLE_DAEMON:
            heaps = [o for o in options if o.startswith("-Xmx")]
            metaspaces = [o for o in options if o.startswith("-XX:MaxMetaspaceSize=")]
            bounded = (bool(heaps) and set(heaps) == {HEAP} and bool(metaspaces) and set(metaspaces) == {METASPACE}
                       and not any(o.startswith(CONFLICTING) for o in options))
            return {"kind": "gradle-daemon", "bounded": bounded}
        if main == KOTLIN_DAEMON:
            return {"kind": "kotlin-daemon"}
        return {"kind": "java-other"}
    return {"kind": "tool" if name in TOOLS else "unknown"}


def bounded_build_problems(kinds):
    """Why the processes that ran do not prove the bounded build; empty when they do.

    This proves where compilation could have run: exactly one Gradle build JVM with exactly the caps
    and no conflicting bound, and no Kotlin daemon or other JVM in the job (out-of-process
    compilation would be one). It does not read the Kotlin plugin's own setting; the authorized run
    checks that separately.
    """
    problems = []
    daemons = [k for k in kinds if k["kind"] == "gradle-daemon"]
    if len(daemons) != 1:
        problems.append(f"{len(daemons)} Gradle build JVMs ran, not exactly one")
    elif not daemons[0]["bounded"]:
        problems.append(f"the Gradle build JVM did not run with exactly {HEAP} and {METASPACE}")
    for kind, text in (("kotlin-daemon", "Kotlin compile daemon"), ("java-other", "other JVM"),
                       ("unknown", "unidentified process")):
        count = sum(k["kind"] == kind for k in kinds)
        if count:
            problems.append(f"{count} {text}(s) ran in the build's job")
    return problems


# --- Windows ----------------------------------------------------------------------------------------

_PROCESS_TERMINATE = 0x0001
_PROCESS_SET_QUOTA = 0x0100
_PROCESS_SUSPEND_RESUME = 0x0800
_PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
_CREATE_SUSPENDED = 0x00000004
_JOB_LIMIT_KILL_ON_JOB_CLOSE = 0x00002000
_JOB_BASIC_ACCOUNTING, _JOB_PROCESS_ID_LIST, _JOB_EXTENDED_LIMITS = 1, 3, 9
_PROCESS_COMMAND_LINE_INFORMATION = 60
_PDH_FMT_DOUBLE = 0x00000200
_PDH_VALID = (0, 1)  # PDH_CSTATUS_VALID_DATA, PDH_CSTATUS_NEW_DATA


class _MemoryStatus(ctypes.Structure):
    _fields_ = [("dwLength", ctypes.c_ulong), ("dwMemoryLoad", ctypes.c_ulong),
                ("ullTotalPhys", ctypes.c_ulonglong), ("ullAvailPhys", ctypes.c_ulonglong),
                ("ullTotalPageFile", ctypes.c_ulonglong), ("ullAvailPageFile", ctypes.c_ulonglong),
                ("ullTotalVirtual", ctypes.c_ulonglong), ("ullAvailVirtual", ctypes.c_ulonglong),
                ("ullAvailExtendedVirtual", ctypes.c_ulonglong)]


class _Accounting(ctypes.Structure):
    _fields_ = [("TotalUserTime", ctypes.c_longlong), ("TotalKernelTime", ctypes.c_longlong),
                ("ThisPeriodTotalUserTime", ctypes.c_longlong), ("ThisPeriodTotalKernelTime", ctypes.c_longlong),
                ("TotalPageFaultCount", ctypes.c_ulong), ("TotalProcesses", ctypes.c_ulong),
                ("ActiveProcesses", ctypes.c_ulong), ("TotalTerminatedProcesses", ctypes.c_ulong)]


class _IoCounters(ctypes.Structure):
    _fields_ = [(n, ctypes.c_ulonglong) for n in ("ReadOps", "WriteOps", "OtherOps", "ReadBytes", "WriteBytes", "OtherBytes")]


class _BasicLimits(ctypes.Structure):
    _fields_ = [("PerProcessUserTimeLimit", ctypes.c_longlong), ("PerJobUserTimeLimit", ctypes.c_longlong),
                ("LimitFlags", ctypes.c_ulong), ("MinimumWorkingSetSize", ctypes.c_size_t),
                ("MaximumWorkingSetSize", ctypes.c_size_t), ("ActiveProcessLimit", ctypes.c_ulong),
                ("Affinity", ctypes.c_size_t), ("PriorityClass", ctypes.c_ulong), ("SchedulingClass", ctypes.c_ulong)]


class _ExtendedLimits(ctypes.Structure):
    _fields_ = [("BasicLimitInformation", _BasicLimits), ("IoInfo", _IoCounters),
                ("ProcessMemoryLimit", ctypes.c_size_t), ("JobMemoryLimit", ctypes.c_size_t),
                ("PeakProcessMemoryUsed", ctypes.c_size_t), ("PeakJobMemoryUsed", ctypes.c_size_t)]


class _CounterValue(ctypes.Structure):
    _fields_ = [("CStatus", ctypes.c_ulong), ("padding", ctypes.c_ulong), ("doubleValue", ctypes.c_double)]


class _Unicode(ctypes.Structure):
    _fields_ = [("Length", ctypes.c_ushort), ("MaximumLength", ctypes.c_ushort), ("Buffer", ctypes.c_void_p)]


def require_supported():
    if os.name != "nt" or ctypes.sizeof(ctypes.c_void_p) != 8:
        raise safety.SafetyError("--low-memory and monitor measure this 64-bit Windows host only")


def _kernel32():
    require_supported()
    k = ctypes.WinDLL("kernel32", use_last_error=True)
    handle, dword = ctypes.c_void_p, ctypes.c_ulong
    k.OpenProcess.restype = handle
    k.OpenProcess.argtypes = [dword, ctypes.c_int, dword]
    k.CreateJobObjectW.restype = handle
    k.CreateJobObjectW.argtypes = [ctypes.c_void_p, ctypes.c_wchar_p]
    k.SetInformationJobObject.argtypes = [handle, ctypes.c_int, ctypes.c_void_p, dword]
    k.QueryInformationJobObject.argtypes = [handle, ctypes.c_int, ctypes.c_void_p, dword, ctypes.POINTER(dword)]
    k.AssignProcessToJobObject.argtypes = [handle, handle]
    k.TerminateJobObject.argtypes = [handle, ctypes.c_uint]
    k.IsProcessInJob.argtypes = [handle, handle, ctypes.POINTER(ctypes.c_int)]
    k.QueryFullProcessImageNameW.argtypes = [handle, dword, ctypes.c_wchar_p, ctypes.POINTER(dword)]
    k.CloseHandle.argtypes = [handle]
    k.LocalFree.argtypes = [ctypes.c_void_p]
    k.GlobalMemoryStatusEx.argtypes = [ctypes.POINTER(_MemoryStatus)]
    return k


def available_mb():
    status = _MemoryStatus(dwLength=ctypes.sizeof(_MemoryStatus))
    if not _kernel32().GlobalMemoryStatusEx(ctypes.byref(status)):
        raise safety.SafetyError("available memory cannot be read")
    return status.ullAvailPhys // (1024 * 1024)


class PagingCounter:
    """Pages Input/sec from the system's performance counters; None for a missing or invalid sample."""

    def __init__(self):
        require_supported()
        self.pdh = ctypes.WinDLL("pdh")
        self.query, self.counter = ctypes.c_void_p(), ctypes.c_void_p()
        if self.pdh.PdhOpenQueryW(None, None, ctypes.byref(self.query)) != 0 or \
                self.pdh.PdhAddEnglishCounterW(self.query, "\\Memory\\Pages Input/sec", None, ctypes.byref(self.counter)) != 0:
            raise safety.SafetyError("the paging counter cannot be read")
        self.pdh.PdhCollectQueryData(self.query)

    def read(self):
        if self.pdh.PdhCollectQueryData(self.query) != 0:
            return None
        value = _CounterValue()
        if self.pdh.PdhGetFormattedCounterValue(self.counter, _PDH_FMT_DOUBLE, None, ctypes.byref(value)) != 0 \
                or value.CStatus not in _PDH_VALID:
            return None
        return value.doubleValue


class Job:
    """A kill-on-close Job Object holding one suspended-started process and all its descendants."""

    def __init__(self):
        self.k = _kernel32()
        self.ntdll = ctypes.WinDLL("ntdll")
        self.ntdll.NtResumeProcess.argtypes = [ctypes.c_void_p]
        self.ntdll.NtQueryInformationProcess.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_void_p,
                                                         ctypes.c_ulong, ctypes.POINTER(ctypes.c_ulong)]
        self.handle = self.k.CreateJobObjectW(None, None)
        if not self.handle:
            raise safety.SafetyError("a job object for the build cannot be created")
        limits = _ExtendedLimits()
        limits.BasicLimitInformation.LimitFlags = _JOB_LIMIT_KILL_ON_JOB_CLOSE  # and no breakaway allowed
        if not self.k.SetInformationJobObject(self.handle, _JOB_EXTENDED_LIMITS, ctypes.byref(limits), ctypes.sizeof(limits)):
            self.close()
            raise safety.SafetyError("the build's job object cannot be configured")

    def start(self, args, cwd, env):
        process = subprocess.Popen(args, cwd=cwd, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                   creationflags=_CREATE_SUSPENDED)
        try:
            # Popen holds the process handle, so this PID cannot be reused while it is opened here.
            h = self.k.OpenProcess(_PROCESS_SET_QUOTA | _PROCESS_TERMINATE | _PROCESS_SUSPEND_RESUME, False, process.pid)
            if not h:
                raise safety.SafetyError("the suspended Gradle process cannot be opened")
            try:
                if not self.k.AssignProcessToJobObject(self.handle, h):
                    raise safety.SafetyError("Gradle cannot be put into the build's job object")
                if self.ntdll.NtResumeProcess(h) != 0:
                    raise safety.SafetyError("Gradle cannot be resumed in the build's job object")
            finally:
                self.k.CloseHandle(h)
        except BaseException:
            process.kill()  # this one process, still suspended or alone in the job
            process.wait(timeout=30)
            raise
        return process

    def counts(self):
        """(active, total) processes of the job; raises if the kernel cannot be asked."""
        info = _Accounting()
        if not self.k.QueryInformationJobObject(self.handle, _JOB_BASIC_ACCOUNTING, ctypes.byref(info), ctypes.sizeof(info), None):
            raise safety.SafetyError("the build's job cannot be queried")
        return info.ActiveProcesses, info.TotalProcesses

    def pids(self):
        capacity = 1024
        buffer = (ctypes.c_size_t * (capacity + 1))()  # two DWORD counts share the first slot
        if not self.k.QueryInformationJobObject(self.handle, _JOB_PROCESS_ID_LIST, buffer, ctypes.sizeof(buffer), None):
            raise safety.SafetyError("the build's job processes cannot be listed")
        assigned, listed = buffer[0] & 0xFFFFFFFF, buffer[0] >> 32
        if assigned != listed:
            raise safety.SafetyError("the build's job has more processes than could be listed")
        return [buffer[1 + i] for i in range(listed)]

    def describe(self, pid):
        """Member(name, argv) of one process, only while it is in this job; None if unreadable."""
        h = self.k.OpenProcess(_PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
        if not h:
            return None
        try:
            inside = ctypes.c_int()
            if not self.k.IsProcessInJob(h, self.handle, ctypes.byref(inside)) or not inside.value:
                return None
            size = ctypes.c_ulong(1024)
            image = ctypes.create_unicode_buffer(size.value)
            if not self.k.QueryFullProcessImageNameW(h, 0, image, ctypes.byref(size)):
                return None
            buffer, used = ctypes.create_string_buffer(65536), ctypes.c_ulong()
            if self.ntdll.NtQueryInformationProcess(h, _PROCESS_COMMAND_LINE_INFORMATION, buffer, len(buffer),
                                                    ctypes.byref(used)) != 0:
                return None
            text = _Unicode.from_buffer(buffer)
            return Member(os.path.basename(image.value), _argv(ctypes.wstring_at(text.Buffer, text.Length // 2)))
        finally:
            self.k.CloseHandle(h)

    def terminate(self):
        """Ends every process of the job and waits for the kernel to confirm; None, or what remains."""
        if not self.handle:
            return "the job handle is already closed"
        if not self.k.TerminateJobObject(self.handle, 1):
            return "the job could not be terminated"
        for _ in range(60):
            try:
                active = self.counts()[0]
            except safety.SafetyError:
                return "the job's processes could not be counted after termination"
            if active == 0:
                return None
            time.sleep(0.5)
        return f"{active} process(es) still active 30 s after termination"

    def close(self):
        if self.handle:
            self.k.CloseHandle(self.handle)  # kill-on-close: nothing of the job outlives this
            self.handle = None


def _argv(command_line):
    shell32 = ctypes.WinDLL("shell32")
    shell32.CommandLineToArgvW.restype = ctypes.POINTER(ctypes.c_wchar_p)
    shell32.CommandLineToArgvW.argtypes = [ctypes.c_wchar_p, ctypes.POINTER(ctypes.c_int)]
    count = ctypes.c_int()
    array = shell32.CommandLineToArgvW(command_line, ctypes.byref(count))
    if not array:
        raise safety.SafetyError("a command line could not be parsed")
    try:
        return [array[i] for i in range(count.value)]
    finally:
        _kernel32().LocalFree(array)


# --- Watched build ----------------------------------------------------------------------------------

def run_watched(args, cwd, env, log, poll=0.25, sample=1.0, exit_wait=120, host=None):
    """Runs Gradle in its own job, watching memory, until every process of the job has exited.

    Returns {"returncode", "kinds"}: what each job member was (from its argv, which is never kept).
    On an abort, an error or an interrupt the job is terminated, and the kernel's count must reach
    zero; if it does not, the error says so instead of claiming the processes ended. `host` replaces
    the Windows calls in tests.
    """
    if host is None:
        host = _WindowsHost()
    job = host.job()
    try:
        process = job.start(args, cwd, env)
        seen = {}
        began = host.now()
        watch, exited_at, last_sample = Watch(began), None, None
        log.write("seconds,available_mb,pages_input_per_s,verdict,active\n")
        while True:
            now = host.now()
            if exited_at is None and process.poll() is not None:
                exited_at = now
            active, total = job.counts()
            for pid in job.pids():
                if pid not in seen:
                    seen[pid] = classify(job.describe(pid))
            if last_sample is None or now - last_sample >= sample:
                last_sample = now
                available, pages = host.available_mb(), host.pages()
                verdict = watch.judge(now, available, pages)
                log.write(f"{now - began:.0f},{available},{'' if pages is None else f'{pages:.0f}'},{verdict},{active}\n")
                if verdict in ABORTS:
                    raise WatchAbort(f"memory {verdict} (available {available} MB) during the build")
            if exited_at is not None and active == 0:
                break
            if exited_at is not None and now - exited_at > exit_wait:
                raise safety.SafetyError(f"{active} build process(es) still ran {exit_wait} s after Gradle exited")
            host.sleep(poll)
        if total != len(seen):
            raise safety.SafetyError(f"{total - len(seen)} of the build's {total} processes exited before they "
                                     "could be identified")
        return {"returncode": process.returncode, "kinds": list(seen.values())}
    except BaseException as error:
        remaining = job.terminate()
        if remaining:
            raise safety.SafetyError(f"stopping the build ({error}): its processes are NOT confirmed ended: "
                                     f"{remaining}") from error
        raise
    finally:
        job.close()


class _WindowsHost:
    def __init__(self):
        require_supported()
        self.paging = PagingCounter()

    job = staticmethod(Job)
    now = staticmethod(time.monotonic)
    sleep = staticmethod(time.sleep)

    @staticmethod
    def available_mb():
        try:
            return available_mb()
        except safety.SafetyError:
            return None  # judged critical

    def pages(self):
        return self.paging.read()


# --- monitor command --------------------------------------------------------------------------------

def check(path, max_age=10, now=None):
    """Why a monitor log does not show a live, calm monitor; None when it does."""
    try:
        age = (time.time() if now is None else now) - os.path.getmtime(path)
        with open(path, encoding="utf-8") as f:
            last = f.read().strip().splitlines()[-1].split(",")
    except (OSError, IndexError):
        return "the monitor log cannot be read"
    if age > max_age:
        return f"the monitor log is {age:.0f} s old: the monitor is not running"
    if len(last) != 4 or last[3] != "ok":
        return f"the monitor's last verdict is {last[-1]!r}, not ok"
    return None


def monitor(argv):
    """`--gate=MB` checks memory once; `--check=LOG` checks a running monitor; `--log=LOG` samples.

    Sampling exits 3 (critical or unreadable), 4 (sustained paging) or 5 (paging counter missing after
    warm-up), so whoever runs the stage can stop it at once. It prints only state changes and writes
    numbers only.
    """
    allowed = ("--gate=", "--check=", "--log=", "--interval=")
    seen = set()
    for arg in argv:
        prefix = next((p for p in allowed if arg.startswith(p)), None)
        if prefix is None or prefix in seen or arg == prefix:
            raise SystemExit(f"monitor: unknown, repeated or empty argument {arg!r}")
        seen.add(prefix)
    values = {a.split("=", 1)[0]: a.split("=", 1)[1] for a in argv}
    modes = [m for m in ("--gate", "--check", "--log") if m in values]
    if len(modes) != 1 or ("--interval" in values and modes != ["--log"]):
        raise SystemExit("monitor takes exactly one of --gate=MB, --check=LOG or --log=LOG [--interval=SECONDS]")
    if "--gate" in values:
        if not values["--gate"].isdigit():
            raise SystemExit("monitor --gate takes a whole number of MB")
        available = available_mb()
        print(f"Available {available} MB, gate {values['--gate']} MB: {'pass' if available >= int(values['--gate']) else 'FAIL'}")
        raise SystemExit(0 if available >= int(values["--gate"]) else 1)
    if "--check" in values:
        problem = check(values["--check"])
        print(problem or "monitor live, ok")
        raise SystemExit(1 if problem else 0)
    try:
        interval = float(values.get("--interval", "2"))
    except ValueError:
        interval = 0
    if not 1 <= interval <= 5:
        raise SystemExit("monitor --interval must be 1–5 seconds")
    path = values["--log"]
    if os.path.lexists(path):
        raise SystemExit(f"{path} exists; monitor never overwrites a log")
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    paging = PagingCounter()
    began = time.monotonic()
    watch, last = Watch(began), None
    with open(path, "x", encoding="utf-8", buffering=1) as log:
        log.write("seconds,available_mb,pages_input_per_s,verdict\n")
        while True:
            now = time.monotonic()
            available = _WindowsHost.available_mb()
            pages = paging.read()
            verdict = watch.judge(now, available, pages)
            log.write(f"{now - began:.0f},{available},{'' if pages is None else f'{pages:.0f}'},{verdict}\n")
            if verdict != last:
                print(f"{verdict} (available {available} MB)", flush=True)
                last = verdict
            if verdict in ABORTS:
                raise SystemExit(ABORTS[verdict])
            time.sleep(interval)
