"""Shared pieces of the SEC-01 race checks: the stack's identity, psql sessions, lock evidence.

Everything fails closed: a listing that is empty, unreadable or shaped differently than expected
is a refusal, never a pass. Output is fixed words and counts: never a key, token, id or email.
"""
import json
import queue
import re
import subprocess
import threading
import time

LOOPBACK = {"127.0.0.1", "::1"}
# The local stack's default database password, the same on every machine; not a secret.
DB_PASSWORD = "postgres"
# psql, with VERBOSITY verbose, prints "ERROR:  42501: message"; reading stdin it may prefix
# "psql:<stdin>:12: ".
_ERROR = re.compile(r"^(?:psql:[^ ]*: )?ERROR:\s+([0-9A-Z]{5}):")
_MARKER = re.compile(r"^__done_[0-9]+__$")
_NOISE = re.compile(r"^(?:psql:[^ ]*: )?(?:DETAIL|HINT|CONTEXT|LOCATION|STATEMENT|NOTICE|WARNING):")
_ROLE = re.compile(r"[a-z_]{1,40}")


class HarnessError(Exception):
    """The run cannot prove anything: it stops, and the checks so far count as failed."""


def containers(project):
    """The project's database, Storage and gateway containers, as `docker inspect` describes them."""
    names = [f"supabase_db_{project}", f"supabase_storage_{project}", f"supabase_kong_{project}"]
    try:
        out = subprocess.run(
            ["docker", "inspect", "--format",
             '{"name":{{json .Name}},"ports":{{json .NetworkSettings.Ports}},'
             '"networks":{{json .NetworkSettings.Networks}},"mode":{{json .HostConfig.NetworkMode}}}', *names],
            capture_output=True, text=True, timeout=30,
        )
    except (OSError, subprocess.TimeoutExpired):
        raise HarnessError("docker inspect could not be run")
    if out.returncode != 0:
        raise HarnessError("docker inspect failed: a container of the project is missing")
    try:
        return [json.loads(line) for line in out.stdout.splitlines() if line.strip()]
    except ValueError:
        raise HarnessError("docker inspect output not readable")


def stack_identity(described, project, network):
    """The host ports of the database and the API, if and only if these are exactly the project's
    three containers, each on the project's network alone, publishing on loopback only: the
    database its 5432 and the gateway its 8000 once each, Storage nothing."""
    publish = {f"supabase_db_{project}": "5432/tcp", f"supabase_kong_{project}": "8000/tcp", f"supabase_storage_{project}": None}
    found = {}
    for c in described or []:
        if not isinstance(c, dict):
            raise HarnessError("docker inspect output not readable")
        name = str(c.get("name", "")).lstrip("/")
        if name not in publish or name in found:
            raise HarnessError("a container is not one of the project's")
        mode = str(c.get("mode", ""))
        if mode == "host" or mode.startswith("container:"):
            raise HarnessError(f"{name} shares another network namespace")
        if set(c.get("networks") or {}) != {network}:
            raise HarnessError(f"{name} is not on {network} alone")
        host_ports = set()
        for container_port, bindings in (c.get("ports") or {}).items():
            for b in bindings or []:
                if b.get("HostIp") not in LOOPBACK or not str(b.get("HostPort", "")).isdigit():
                    raise HarnessError(f"{name} publishes on a non-loopback address")
                if container_port != publish[name]:
                    raise HarnessError(f"{name} publishes an unexpected port")
                host_ports.add(int(b["HostPort"]))
        if publish[name] is not None and len(host_ports) != 1:
            raise HarnessError(f"{name} does not publish its port once")
        found[name] = host_ports.pop() if host_ports else None
    if set(found) != set(publish):
        raise HarnessError("a container of the project is missing")
    return {"db": found[f"supabase_db_{project}"], "api": found[f"supabase_kong_{project}"]}


def errors_in(lines):
    return [m.group(1) for m in map(_ERROR.match, lines) if m]


def rows_in(lines):
    return [line for line in lines if not _ERROR.match(line) and not _NOISE.match(line) and not line.startswith("psql:")]


class Session:
    """One psql session in the project's database container, as the local superuser, fed
    statements one at a time. Every statement's errors are checked against what is expected."""

    def __init__(self, project):
        try:
            proc = subprocess.Popen(
                ["docker", "exec", "-i", "-e", f"PGPASSWORD={DB_PASSWORD}", f"supabase_db_{project}",
                 "psql", "-h", "127.0.0.1", "-U", "supabase_admin", "-d", "postgres",
                 "-X", "-q", "-A", "-t", "-v", "ON_ERROR_STOP=0", "-v", "VERBOSITY=verbose"],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                text=True, encoding="utf-8", bufsize=1,
            )
        except OSError:
            raise HarnessError("psql in the database container could not be started")
        self._attach(proc)
        self.pid = int(self.run("select pg_backend_pid()")[0])

    def _attach(self, proc):
        """Reads psql's stdout and stderr on two pipes, one thread each. Never one shared pipe: docker
        copies the two streams as separate frames, and a stdout frame landing between \\warn's two
        writes (the marker, then its newline; psql command.c exec_command_echo) glued lines together
        and lost a marker (reproduced offline, audit of run 50338389472)."""
        self.proc, self.lines, self.n = proc, queue.Queue(), 0
        self.timed_out, self.markers_seen, self.poisoned, self.ended = False, 0, False, False
        self._pending, self._out, self._seen, self._closed = None, [], set(), set()
        for stream, tag in ((proc.stdout, "out"), (proc.stderr, "err")):
            threading.Thread(target=self._read, args=(stream, tag), daemon=True).start()

    def _read(self, stream, tag):
        try:
            for line in stream:
                self.lines.put((tag, line.rstrip("\n")))
        except (OSError, ValueError):
            pass
        finally:
            self.lines.put((tag, None))

    def _unusable(self, reason):
        # Late rows or errors of the lost statement would otherwise be read as the next one's.
        self.poisoned = True
        raise HarnessError(reason)

    def send(self, sql):
        """Sends [sql] without waiting; returns the marker that follows its output: \\echo on stdout,
        \\warn on stderr. The output is complete once each stream has carried it once.

        A session runs one statement at a time, and none after a statement it gave up on (a finish
        that timed out) or after psql ended."""
        if self.poisoned:
            raise HarnessError("the session is unusable: a statement timed out or psql ended")
        if self._pending is not None:
            raise HarnessError("a statement of this session is still pending")
        self.n += 1
        marker = f"__done_{self.n}__"
        self._pending, self._out, self._seen = marker, [], set()
        self.proc.stdin.write(sql.rstrip().rstrip(";") + ";\n\\echo " + marker + "\n\\warn " + marker + "\n")
        self.proc.stdin.flush()
        return marker

    def wait(self, marker, seconds):
        """The output up to [marker] on both streams, or None if it has not arrived within [seconds].
        None is a poll, not a failure: a later wait or finish on the same marker carries on with
        what has arrived so far (concurrency_check waits on a statement it expects to block). The
        session becomes unusable when psql's streams end, or a marker comes twice on one stream or
        is not the pending one."""
        if self.poisoned:
            raise HarnessError("the session is unusable: a statement timed out or psql ended")
        if marker != self._pending:
            raise HarnessError("not the pending statement of this session")
        deadline = time.monotonic() + seconds
        while True:
            left = deadline - time.monotonic()
            try:
                if left <= 0:
                    raise queue.Empty
                tag, line = self.lines.get(timeout=left)
            except queue.Empty:
                self.markers_seen = len(self._seen)
                return None
            if line is None:
                self._closed.add(tag)
                if len(self._closed) == 2:
                    self.ended, self.markers_seen = True, len(self._seen)
                    self._unusable("psql in the database container ended")
                continue
            if _MARKER.match(line):
                if line != marker or tag in self._seen:
                    self._unusable("an unexpected statement marker")
                self._seen.add(tag)
                if len(self._seen) == 2:
                    out, self._pending, self._out, self.markers_seen = self._out, None, [], 2
                    return out
                continue
            self._out.append(line)

    def finish(self, marker, seconds, errors=()):
        """The rows up to [marker]; the statements' error codes must be exactly [errors]."""
        self.timed_out = False
        out = self.wait(marker, seconds)
        if out is None:
            self.timed_out = self.poisoned = True
            raise HarnessError("a statement did not finish in time")
        found = errors_in(out)
        if found != list(errors):
            raise HarnessError(f"unexpected SQL outcome: {found or 'no error'} where {list(errors) or 'no error'} was expected")
        return rows_in(out)

    def run(self, sql, seconds=15, errors=()):
        return self.finish(self.send(sql), seconds, errors)

    def close(self, seconds=10):
        try:
            self.proc.stdin.close()
            self.proc.wait(timeout=seconds)
        except Exception:
            self.proc.kill()
            try:
                self.proc.wait(timeout=5)
            except Exception:
                pass


# What the timeout observer may print: Postgres's own fixed words, mapped to "other" otherwise.
STATES = {"active", "idle", "idle in transaction", "idle in transaction (aborted)", "fastpath function call",
          "disabled", "gone"}
WAIT_TYPES = {"none", "Activity", "BufferPin", "Client", "Extension", "IO", "IPC", "Lock", "LWLock", "Timeout"}
WAIT_EVENTS = {"none", "relation", "extend", "page", "tuple", "transactionid", "virtualxid", "advisory", "object",
               "userlock", "frozenid", "spectoken", "ClientRead", "ClientWrite", "DataFileRead", "DataFileWrite",
               "DataFileSync", "WALWrite", "WALSync", "WALInsert", "BufferMapping", "BufferContent", "LockManager",
               "PgSleep", "CheckpointStart", "CheckpointDone"}
ROLES = {"authenticator", "supabase_storage_admin", "supabase_admin", "supabase_auth_admin", "postgres", "none"}
LOCK_TYPES = {"relation", "extend", "page", "tuple", "transactionid", "virtualxid", "advisory", "object",
              "userlock", "frozenid", "spectoken", "applytransaction"}
LOCK_MODES = {"AccessShareLock", "RowShareLock", "RowExclusiveLock", "ShareUpdateExclusiveLock", "ShareLock",
              "ShareRowExclusiveLock", "ExclusiveLock", "AccessExclusiveLock", "SIReadLock"}
CRON_STATUSES = {"starting", "running", "sending", "connecting", "succeeded", "failed"}
OBSERVER_SECONDS = 4

# One row of fixed words and counts about backend {pid} (an integer); no query text, name or id.
_OBSERVE_SQL = """
select coalesce(a.state, 'gone') || '|' || coalesce(a.wait_event_type, 'none') || '|' || coalesce(a.wait_event, 'none')
    || '|' || coalesce((select string_agg(coalesce(b.usename::text, 'none'), ',') from pg_stat_activity b
                        where b.pid = any(pg_blocking_pids({pid}))), '')
    || '|' || coalesce((select string_agg(l.locktype || ':' || l.mode || ':' || l.granted::text || ':' || l.n, ',')
                        from (select locktype, mode, granted, count(*) n from pg_locks group by 1, 2, 3
                              order by count(*) desc limit 8) l), '')
    || '|' || coalesce((select string_agg(c.status || ':' || c.n, ',')
                        from (select status, count(*) n from cron.job_run_details
                              where start_time > now() - interval '60 seconds' group by 1) c), '')
from (select 1) one left join pg_stat_activity a on a.pid = {pid}
"""


def _word(value, allowed):
    return value if value in allowed else "other"


def classify(line):
    """The observer's row reduced to allowlisted words and counts, as three short evidence parts;
    None when the row is not of the expected shape."""
    parts = line.split("|")
    if len(parts) != 6:
        return None
    state, wait_type, wait_event, blockers, locks, cron = parts
    roles = {}
    for role in filter(None, blockers.split(",")):
        role = _word(role, ROLES)
        roles[role] = roles.get(role, 0) + 1
    lock_words = []
    for item in filter(None, locks.split(",")):
        fields = item.split(":")
        if len(fields) != 4 or not fields[3].isdigit():
            return None
        lock_words.append(f"{_word(fields[0], LOCK_TYPES)}:{_word(fields[1], LOCK_MODES)}:"
                          f"{'granted' if fields[2] == 'true' else 'waiting'}:{fields[3]}")
    cron_words = []
    for item in filter(None, cron.split(",")):
        fields = item.split(":")
        if len(fields) != 2 or not fields[1].isdigit():
            return None
        cron_words.append(f"{_word(fields[0], CRON_STATUSES)}:{fields[1]}")
    # Each part fits one evidence line (at most 240 characters with its prefix).
    while len(" ".join(lock_words)) > 180:
        lock_words = lock_words[:-1]
    blocked = sum(roles.values())
    return (f"state {_word(state, STATES)}; wait {_word(wait_type, WAIT_TYPES)}/{_word(wait_event, WAIT_EVENTS)}; "
            f"blockers {blocked}" + (" (" + " ".join(f"{r} {n}" for r, n in sorted(roles.items())) + ")" if blocked else ""),
            "locks " + (" ".join(lock_words) or "none"),
            "cron jobs started in 60 s " + (" ".join(cron_words) or "none"))


def observe(project, pid):
    """A second, short psql look at backend [pid] after a timeout, bounded to OBSERVER_SECONDS of wall
    clock: evidence parts from classify(), or ("unavailable",) if anything fails."""
    try:
        if not isinstance(pid, int):
            raise HarnessError("no backend")
        out = subprocess.run(
            ["docker", "exec", "-e", f"PGPASSWORD={DB_PASSWORD}", "-e", "PGOPTIONS=-c statement_timeout=2000",
             f"supabase_db_{project}", "psql", "-h", "127.0.0.1", "-U", "supabase_admin", "-d", "postgres",
             "-X", "-q", "-A", "-t", "-c", _OBSERVE_SQL.format(pid=pid)],
            capture_output=True, text=True, timeout=OBSERVER_SECONDS)
        lines = [line for line in out.stdout.splitlines() if line.strip()]
        parts = classify(lines[0]) if out.returncode == 0 and len(lines) == 1 else None
        return parts or ("unavailable",)
    except Exception:
        return ("unavailable",)


def as_user(uid):
    """Inside a transaction: the statements that follow run as [uid]'s token would."""
    claims = json.dumps({"sub": uid, "role": "authenticated"})
    return f"select set_config('request.jwt.claims', '{claims}', true); set local role authenticated"


def lock_waiters(admin, uid, pid=None):
    """Sessions waiting for the advisory lock on hashtextextended([uid], 0) (an account's lock, or
    an object's when [uid] is 'storage-object:<bucket>/<name>'), as (pid, role) pairs; only
    [pid]'s when given."""
    if "'" in uid:
        raise HarnessError("a lock key with a quote")
    rows = admin.run(f"""
        select l.pid, a.usename from pg_locks l join pg_stat_activity a on a.pid = l.pid
        where l.locktype = 'advisory' and not l.granted and l.objsubid = 1
          and ((l.classid::bigint << 32) | l.objid::bigint) = hashtextextended('{uid}', 0)
          {'' if pid is None else f'and l.pid = {int(pid)}'}""")
    waiting = []
    for row in rows:
        p, _, role = row.partition("|")
        if not p.isdigit():
            raise HarnessError("pg_locks output not readable")
        waiting.append((int(p), role if _ROLE.fullmatch(role) else "other"))
    return waiting


def await_waiter(admin, uid, pid=None, seconds=10):
    """Waits until a session waits for [uid]'s lock (only [pid] when given); the waiters, or []."""
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        found = lock_waiters(admin, uid, pid)
        if found:
            return found
        time.sleep(0.2)
    return []


class Users:
    """Synthetic accounts, made and removed by the harness alone, under a fixed email domain."""

    def __init__(self, admin):
        self.admin = admin
        self.ids = []

    def make(self, uid):
        self.admin.run(f"insert into auth.users (id, email) values ('{uid}', 'sec01-{uid[:8]}@example.test')")
        self.ids.append(uid)
        return uid


def cleanup(admin, sessions, ids, seconds=60):
    """Ends the other sessions (their open transactions too), then removes the synthetic accounts'
    rows and objects, all within [seconds]. Returns how many objects and accounts are left; a
    failure to check counts as left, never as clean."""
    deadline = time.monotonic() + seconds

    def left():
        return max(1, int(deadline - time.monotonic()))

    for s in sessions:
        try:
            admin.run(f"select pg_terminate_backend({s.pid})", seconds=left())
        except HarnessError:
            pass
        s.close(seconds=min(10, left()))
    if not ids:
        return 0
    names = ", ".join(f"'{u}'" for u in ids)
    replica = False
    try:
        # The objects are rows only (no file was stored), removed with Storage's guard against
        # direct deletes, and the write trigger, off for this session alone.
        replica = True
        admin.run("set session_replication_role = replica", seconds=left())
        admin.run(f"delete from storage.objects where (storage.foldername(name))[1] in ({names})", seconds=left())
        admin.run(f"delete from public.people where owner_user_id::text in ({names})", seconds=left())
        # The purge queue exists only on the fixed schema.
        if admin.run("select to_regclass('private.storage_purge') is not null", seconds=left()) == ["t"]:
            admin.run(f"delete from private.storage_purge where split_part(name, '/', 1) in ({names})", seconds=left())
        admin.run(f"delete from auth.users where id::text in ({names})", seconds=left())
        admin.run("set session_replication_role = origin", seconds=left())
        replica = False
        rows = admin.run(
            f"select (select count(*) from storage.objects where (storage.foldername(name))[1] in ({names}))"
            f" + (select count(*) from auth.users where id::text in ({names}))", seconds=left())
        return int(rows[0])
    except (HarnessError, ValueError, IndexError):
        return -1
    finally:
        # Triggers back on for whatever else this session runs; an unusable session runs nothing.
        if replica and not getattr(admin, "poisoned", False):
            try:
                admin.run("set session_replication_role = origin", seconds=left())
            except HarnessError:
                pass
