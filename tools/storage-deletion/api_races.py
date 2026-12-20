"""SEC-01 through the real Storage, Auth, REST and Edge Function APIs of the isolated test stack:
an account's deletion with the server-side purge (option A1), with synthetic accounts made through
the Auth admin API.

    python -IB tools/storage-deletion/api_races.py --project giftiary-sec01 --network sec01net_giftiary-sec01 --phase before|after

--phase before runs on the schema before the fix (the workflow holds its migrations back) and must
REPRODUCE the finding: an app-style deletion leaves objects in sub-folders and past the first
page, and the account is deleted anyway, its objects still stored.
--phase after runs on the fixed schema, the purge enabled and the purge-storage function served:
  A. a slow upload, its bytes still arriving when the account is deleted, is refused at
     completion, leaves no row and is not retrievable; its stored bytes are removed;
  B. uploads racing the deletion: the account goes; the purge leaves no row, no retrievable object
     and no stored bytes;
  C. the original finding (sub-folders, more than a page): one RPC, then the purge, nothing left;
  D. a released app's sweep (pages of 100, stops at a short page) over 120 photos rows still show:
     the first page is refused as a whole, the loop ends, nothing named is lost; the app's own
     unnamed photos still delete; a replaced photo deletes after its row moved on;
  E. the deleted account's still-valid token: no download, no signed URL, no upload;
  F. a lost answer: asking again succeeds and queues nothing twice;
  G. a worker that dies with a leased batch: the batch waits for its lease, then is purged;
  H. the function without its trigger secret does nothing;
  I. a live account: a row naming an object first, then the object's deletion through Storage is
     refused and its bytes stay; the deletion first, then a stale row naming it, is accepted and
     counted as a dead reference, the bytes gone;
  J. the deletion request: deleted through a registered request, the outcome asked with no session
     answers deleted, a lost answer retried succeeds; a request asked about first is refused.
--phase anon (the compatibility job, after M2) checks that no session means no access:
  K. with the publishable key alone, a user's photo does not download, a listing of the user's
     folder names nothing, and a delete leaves the object with its bytes. A denial is one of
     DENIED (Storage answers a missing or forbidden object with 400, newer versions 404; 401/403
     for a refused role); a 3xx, 5xx or any other status fails. A list may also answer 200 with
     an empty array, a delete 200 with an empty array (nothing deleted). Each check first shows
     the owner's own session can do the same thing (positive control).

Disk evidence: the stored-file counter reads Storage's own backend path and is checked against a
positive control (the objects just uploaded, byte for byte) before any zero is believed.

The released app's sweep is a Python port of GiftPhotoRemote.emptyFolder (beta.5 and beta.9). The
keys come from SEC01_PUBLISHABLE_KEY and SEC01_SECRET_KEY, the trigger secret from
SEC01_PURGE_TRIGGER_SECRET. Output is fixed words, counts and HTTP status codes only.
"""

import argparse
import hashlib
import http.client
import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.parse
import uuid

# Run as `python -IB script.py`, which leaves the script's own folder off sys.path.
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import harness
from harness import HarnessError

BUCKET = "gift-photos"
PURGE_PATH = "/functions/v1/purge-storage"
PAGE = 100
JPEG = b"\xff\xd8\xff\xe0" + b"\x00" * 2048 + b"\xff\xd9"
# Storage removes the bytes of a refused upload through its own background delete.
BYTES_GRACE_SECONDS = 30
_CODE = re.compile(r"[A-Za-z0-9_ ]{1,40}")


class Api:
    """Requests to the local API origin only, http://127.0.0.1:<port>, never anywhere else."""

    def __init__(self, port, publishable, secret):
        self.port, self.publishable, self.secret = port, publishable, secret

    def request(self, method, path, body=None, token=None, key=None, headers=None, timeout=60):
        if not (path.startswith(("/auth/v1/", "/rest/v1/", "/storage/v1/")) or path == PURGE_PATH) or ".." in path:
            raise HarnessError("only the local Auth, REST, Storage and purge APIs")
        key = key or self.publishable
        data = body if isinstance(body, (bytes, type(None))) else json.dumps(body).encode()
        h = {"apikey": key, "Authorization": f"Bearer {token or key}", "Content-Type": "application/json", **(headers or {})}
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=timeout)
        try:
            conn.request(method, path, body=data, headers=h)
            response = conn.getresponse()
            return response.status, response.read()
        finally:
            conn.close()

    def user(self, admin_users):
        """A new synthetic account with a session; its id is also handed to [admin_users]."""
        uid_hint = uuid.uuid4().hex[:12]
        email, password = f"sec01-{uid_hint}@example.test", uuid.uuid4().hex
        status, body = self.request("POST", "/auth/v1/admin/users", {"email": email, "password": password, "email_confirm": True}, key=self.secret)
        if status != 200:
            raise HarnessError(f"creating a synthetic account: HTTP {status}")
        uid = json.loads(body)["id"]
        admin_users.ids.append(uid)
        status, body = self.request("POST", "/auth/v1/token?grant_type=password", {"email": email, "password": password})
        if status != 200:
            raise HarnessError(f"signing a synthetic account in: HTTP {status}")
        return uid, json.loads(body)["access_token"]

    def upload(self, token, path, upsert=False):
        headers = {"Content-Type": "image/jpeg"}
        if upsert:
            headers["x-upsert"] = "true"
        return self.request("POST", f"/storage/v1/object/{BUCKET}/{quote(path)}", JPEG, token=token, headers=headers)[0]

    def slow_upload(self, token, path, size, started, release, result):
        """Streams [size] bytes: sets [started] after the first chunk, waits for [release], sends
        the rest. Puts the status and the Storage error code in [result]."""
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=120)
        try:
            conn.putrequest("POST", f"/storage/v1/object/{BUCKET}/{quote(path)}")
            for k, v in (("apikey", self.publishable), ("Authorization", f"Bearer {token}"),
                         ("Content-Type", "image/jpeg"), ("Content-Length", str(size))):
                conn.putheader(k, v)
            conn.endheaders()
            body = JPEG[:4] + b"\x00" * (size - 6) + JPEG[-2:]
            conn.send(body[:4096])
            started.set()
            release.wait(60)
            for i in range(4096, size, 65536):
                conn.send(body[i:i + 65536])
            response = conn.getresponse()
            result["status"], result["error"] = response.status, storage_error(response.read())
        except (OSError, http.client.HTTPException):
            result["status"], result["error"] = None, "connection"
        finally:
            started.set()
            conn.close()

    def rpc(self, token, name, args=None):
        status, body = self.request("POST", f"/rest/v1/rpc/{name}", args or {}, token=token)
        code = None
        if status >= 400:
            try:
                parsed = json.loads(body)
                code = parsed.get("code")
                if parsed.get("message") == "storage not empty":
                    code = f"{code} storage not empty"
            except ValueError:
                pass
        return status, code

    def list(self, token, prefix, offset, key=None):
        status, body = self.request("POST", f"/storage/v1/object/list/{BUCKET}",
                                    {"prefix": prefix, "limit": PAGE, "offset": offset, "sortBy": {"column": "name", "order": "asc"}},
                                    token=token, key=key)
        if status != 200:
            raise HarnessError(f"listing: HTTP {status}")
        return json.loads(body)

    def delete(self, token, paths, key=None):
        status = self.delete_status(token, paths, key=key)
        if status != 200:
            raise HarnessError(f"deleting: HTTP {status}")

    def delete_status(self, token, paths, key=None):
        return self.request("DELETE", f"/storage/v1/object/{BUCKET}", {"prefixes": paths}, token=token, key=key)[0]

    def download_status(self, token, path):
        return self.request("GET", f"/storage/v1/object/authenticated/{BUCKET}/{quote(path)}", token=token)[0]

    def sign_status(self, token, path):
        return self.request("POST", f"/storage/v1/object/sign/{BUCKET}/{quote(path)}", {"expiresIn": 60}, token=token)[0]

    def purge(self, trigger):
        """Asks the purge-storage function to run; its status and answer (counts only)."""
        status, body = self.request("POST", PURGE_PATH, {}, headers={"x-purge-trigger": trigger}, timeout=120)
        try:
            return status, json.loads(body) if body else {}
        except ValueError:
            return status, {}

    def retrievable(self, path):
        """Whether the service role can still download [path]."""
        status, _ = self.request("GET", f"/storage/v1/object/authenticated/{BUCKET}/{quote(path)}", key=self.secret)
        return status == 200


def quote(path):
    return urllib.parse.quote(path, safe="/")


def storage_error(body):
    try:
        parsed = json.loads(body)
    except ValueError:
        return "unreadable"
    code = f"{parsed.get('statusCode')} {parsed.get('error')}"
    return code if _CODE.fullmatch(code) else "other"


def photo():
    return f"{uuid.uuid4()}.jpg"


# ---- the app's sweeps, ported ----

def old_sweep(api, token, folder):
    """The app before the fix: one level, pages of 100, folders skipped, stops at a short page."""
    while True:
        page = [o for o in api.list(token, folder, 0) if o.get("id") is not None]
        if not page:
            return
        api.delete(token, [f"{folder}/{o['name']}" for o in page])
        if len(page) < PAGE:
            return


def tree(api, token, folder, key=None):
    found, folders = [], [folder]
    while folders:
        current = folders.pop()
        offset = 0
        while True:
            page = api.list(token, current, offset, key=key)
            if not page:
                break
            for o in page:
                (found if o.get("id") is not None else folders).append(f"{current}/{o['name']}")
            offset += len(page)
    return found


def new_sweep(api, token, folder, rounds=3, key=None):
    """The fixed app: the whole tree, deleted, verified, in up to [rounds] rounds."""
    for _ in range(rounds):
        found = tree(api, token, folder, key=key)
        if not found:
            return True
        for i in range(0, len(found), PAGE):
            api.delete(token, found[i:i + PAGE], key=key)
    return not tree(api, token, folder, key=key)


# ---- evidence from the stack ----

def rows(admin, uid):
    return int(admin.run(f"select count(*) from storage.objects where (storage.foldername(name))[1] = '{uid}'")[0])


def account_exists(admin, uid):
    return int(admin.run(f"select count(*) from auth.users where id = '{uid}'")[0]) == 1


_SAFE_PATH = re.compile(r"/[A-Za-z0-9_./-]{0,100}")


def storage_root(project):
    """Where the Storage container keeps object bytes, read from the running container as Storage
    itself reads it (STORAGE_FILE_BACKEND_PATH, else FILE_STORAGE_BACKEND_PATH), and whether a
    volume is mounted there or above it."""
    try:
        out = subprocess.run(
            ["docker", "inspect", "--format", '{"env":{{json .Config.Env}},"mounts":{{json .Mounts}}}',
             f"supabase_storage_{project}"],
            capture_output=True, text=True, timeout=30,
        )
    except (OSError, subprocess.TimeoutExpired):
        raise HarnessError("docker inspect of Storage could not be run")
    try:
        described = json.loads(out.stdout) if out.returncode == 0 else None
        env = dict(e.split("=", 1) for e in described["env"] if "=" in e)
        mounts = [str(m.get("Destination", "")) for m in described["mounts"] or []]
    except (TypeError, KeyError, ValueError, AttributeError):
        raise HarnessError("the Storage container's configuration is not readable")
    if env.get("STORAGE_BACKEND") != "file":
        raise HarnessError("Storage does not use its file backend")
    root = (env.get("STORAGE_FILE_BACKEND_PATH") or env.get("FILE_STORAGE_BACKEND_PATH") or "").rstrip("/")
    if not _SAFE_PATH.fullmatch(root) or ".." in root:
        raise HarnessError("Storage has no absolute file backend path")
    mounted = any(root == m or root.startswith(m.rstrip("/") + "/") for m in mounts if m.startswith("/"))
    return root, mounted


def _exec(project, argv, what):
    try:
        out = subprocess.run(["docker", "exec", f"supabase_storage_{project}", *argv],
                             capture_output=True, text=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired):
        raise HarnessError(f"could not {what}")
    # Any complaint (an unreadable directory, a vanished file) makes the count unknown, not lower.
    if out.returncode != 0 or out.stderr.strip():
        raise HarnessError(f"could not {what}")
    return out.stdout.splitlines()


def stored_files(project, uid):
    """The files and bytes Storage holds for [uid]'s folder under its backend path, mounted volume
    included (no -xdev), failing rather than reporting fewer when anything cannot be read."""
    root, _ = storage_root(project)
    paths = _exec(project, ["find", root, "-type", "f", "-path", f"*/{BUCKET}/{uid}/*"], "list the stored files")
    total = 0
    for i in range(0, len(paths), 200):
        sizes = _exec(project, ["stat", "-c", "%s", *paths[i:i + 200]], "size the stored files")
        if len(sizes) != len(paths[i:i + 200]) or not all(s.isdigit() for s in sizes):
            raise HarnessError("could not size the stored files")
        total += sum(int(s) for s in sizes)
    return len(paths), total


def control(project, uid, objects, check, label):
    """The positive control: the counter must see exactly the objects just uploaded, byte for byte,
    or a later count of zero would prove nothing."""
    files, size = stored_files(project, uid)
    check(f"{label}: the disk count sees the {objects} uploaded objects ({files} file(s), {size} bytes)",
          files == objects and size == objects * len(JPEG))


def files_settle(project, uid, target=0):
    """The stored file count once it reaches [target], or as it stands after the grace period."""
    deadline = time.monotonic() + BYTES_GRACE_SECONDS
    while True:
        n = stored_files(project, uid)[0]
        if n <= target or time.monotonic() > deadline:
            return n
        time.sleep(2)


# ---- the phases ----

def seed_original(api, admin, token, uid, nested_key=None):
    """The original finding's shape: objects in sub-folders, and more than a page."""
    for i in range(3):
        status = api.request("POST", f"/storage/v1/object/{BUCKET}/{uid}/0-folder-{i}/{photo()}", JPEG,
                             token=None if nested_key else token, key=nested_key, headers={"Content-Type": "image/jpeg"})[0]
        if status != 200:
            raise HarnessError(f"seeding an object in a sub-folder: HTTP {status}")
    for _ in range(150):
        if api.upload(token, f"{uid}/{photo()}") != 200:
            raise HarnessError("seeding a flat photo")
    return rows(admin, uid)


def before(api, admin, project, users, check):
    uid, token = api.user(users)
    seeded = seed_original(api, admin, token, uid)
    check(f"seeded {seeded} objects, 3 in sub-folders, as the account itself", seeded == 153)
    control(project, uid, 153, check, "the seed")
    old_sweep(api, token, uid)
    left = rows(admin, uid)
    status, _ = api.rpc(token, "delete_my_account")
    gone = not account_exists(admin, uid)
    orphaned = sum(api.retrievable(p) for p in tree(api, None, uid, key=api.secret))
    files = files_settle(project, uid, left)
    check(f"REPRODUCED: the old sweep left {left} objects, the account was deleted (HTTP {status}), "
          f"{orphaned} objects still retrievable, {files} file(s) still stored",
          left > 0 and gone and status < 300 and orphaned == left and files == left)


def queued(admin, uid):
    return int(admin.run(f"select count(*) from private.storage_purge where name like '{uid}/%'")[0])


def name_in_rows(admin, uid, paths):
    """People rows of [uid] naming [paths], as a synced device would have pushed them."""
    values = ", ".join(f"(gen_random_uuid(), '{uid}', 'Synthetic', '{p}', gen_random_uuid())" for p in paths)
    admin.run(f"insert into public.people (id, owner_user_id, name, photo_path, last_mutation_id) values {values}")


# Every purge loop's admin statements (queued, due again) and E's final row count; run 50323250166
# stopped on one of E's without naming it.
STEPS = {f"{phase}-{kind}" for phase in "BCDGI" for kind in "QU"} | {"D-R", "E-Q", "E-U", "E-R"}


def timed(project, admin, step_id, call):
    """Runs one admin statement of phase D as a fixed step: prints its time, and after a statement
    timeout what a second, bounded session sees of the stuck backend. The step's own error is
    always the one raised; the observer never replaces it. Evidence only, not a counted check."""
    if step_id not in STEPS:
        raise ValueError("unknown step")
    start = time.monotonic()
    try:
        return call()
    except HarnessError:
        if getattr(admin, "timed_out", False):
            markers = getattr(admin, "markers_seen", 0)
            try:
                parts = harness.observe(project, getattr(admin, "pid", None))
            except Exception:
                parts = ("unavailable",)
            print(f"EVIDENCE timeout {step_id}: markers seen {markers if markers in (0, 1, 2) else 'other'} of 2")
            for part in parts:
                print(f"EVIDENCE timeout {step_id}: {part}")
        raise
    finally:
        print(f"EVIDENCE step {step_id} {int((time.monotonic() - start) * 1000)} ms")


def purge_until_empty(api, admin, trigger, uid, runs=5, step=None, label="D"):
    """Runs the purge until [uid] has nothing queued (or [runs] runs); the last status. [step], when
    given, runs each admin statement as a timed step named after [label] (the phase letter)."""
    step = step or (lambda step_id, call: call())
    status = None
    for _ in range(runs):
        status, _ = api.purge(trigger)
        if step(f"{label}-Q", lambda: queued(admin, uid)) == 0:
            break
        # A failed batch waits for its backoff; make it due again for the next run.
        step(f"{label}-U", lambda: admin.run(f"update private.storage_purge set next_attempt_at = now() where name like '{uid}/%'"))
    return status


def after(api, admin, project, users, check, trigger):
    admin.run("update private.account_purge_settings set enqueue_enabled = true")
    step = lambda step_id, call: timed(project, admin, step_id, call)  # noqa: E731

    # H. Without the trigger secret nothing runs.
    status, _ = api.purge("wrong-" + uuid.uuid4().hex)
    check(f"H the function refuses a run without its trigger secret (HTTP {status})", status == 401)
    # The schedule exists before anything is deleted: the purge every 5 minutes, the watchdog hourly.
    jobs = admin.run("select count(*) from cron.job where active and jobname in ('storage-purge', 'storage-purge-watchdog')")
    check(f"H both schedules are installed and active ({jobs[0] if jobs else 'none'} of 2)", jobs == ["2"])
    # A watchdog that never ran is an alert (watchdog_stale), as on a fresh install until its first
    # hourly run. Set here, so the hourly run cannot race the check.
    admin.run("update private.storage_purge_alerts set last_run_at = null where id")
    status, body = api.purge(trigger)
    health = body.get("health") or {}
    check(f"H with it, before the watchdog's first run, an empty queue answers 503 (HTTP {status})",
          status == 503 and body.get("purged") == 0 and health.get("watchdog_stale") is True)
    admin.run("select private.storage_purge_watchdog()")
    status, body = api.purge(trigger)
    health = body.get("health") or {}
    check(f"H once the watchdog ran, an empty queue answers 200 (HTTP {status})",
          status == 200 and body.get("purged") == 0 and health.get("watchdog_stale") is False)

    # A. A slow upload whose bytes are still arriving when the account is deleted.
    uid, token = api.user(users)
    path = f"{uid}/{photo()}"
    started, release, result = threading.Event(), threading.Event(), {}
    t = threading.Thread(target=api.slow_upload, args=(token, path, 1_048_576, started, release, result))
    t.start()
    started.wait(30)
    time.sleep(1.0)
    print(f"EVIDENCE A: {stored_files(project, uid)[0]} file(s) on disk while the bytes arrive")
    status, code = api.rpc(token, "delete_my_account")
    check(f"A the account is deleted while the upload's bytes are arriving (HTTP {status})", status < 300 and not account_exists(admin, uid))
    release.set()
    t.join(120)
    print(f"EVIDENCE A: the upload ended with HTTP {result.get('status')}, Storage error {result.get('error')}")
    check("A the upload is refused at completion", result.get("status") is not None and result["status"] >= 400)
    check("A no row is left for it", rows(admin, uid) == 0)
    check("A and it is not retrievable", not api.retrievable(path))
    n = files_settle(project, uid)
    check(f"A its stored bytes are removed within {BYTES_GRACE_SECONDS} s ({n} file(s) left)", n == 0)

    # B. Uploads racing the deletion.
    uid, token = api.user(users)
    for _ in range(20):
        api.upload(token, f"{uid}/{photo()}")
    control(project, uid, 20, check, "B")
    stop, accepted, refused = threading.Event(), [], []

    def keep_uploading():
        while not stop.is_set():
            p = f"{uid}/{photo()}"
            (accepted if api.upload(token, p) == 200 else refused).append(p)

    racers = [threading.Thread(target=keep_uploading) for _ in range(3)]
    for r in racers:
        r.start()
    time.sleep(1.0)
    delete_status, delete_code = api.rpc(token, "delete_my_account")
    time.sleep(1.0)
    stop.set()
    for r in racers:
        r.join(60)
    print(f"EVIDENCE B: {len(accepted)} racing upload(s) accepted, {len(refused)} refused; delete HTTP {delete_status} {delete_code or ''}".rstrip())
    check("B one RPC deletes the account", delete_status < 300 and not account_exists(admin, uid))
    check(f"B every object it had is queued ({queued(admin, uid)} queued, {rows(admin, uid)} rows)", queued(admin, uid) == rows(admin, uid))
    status = purge_until_empty(api, admin, trigger, uid, step=step, label="B")
    check(f"B the purge empties the queue (HTTP {status})", queued(admin, uid) == 0)
    check("B no row is left", rows(admin, uid) == 0)
    check("B no accepted upload is retrievable", not any(api.retrievable(p) for p in accepted))
    n = files_settle(project, uid)
    check(f"B no stored bytes are left ({n} file(s))", n == 0)

    # C. The original finding: sub-folders and more than a page, one RPC, then the purge.
    uid, token = api.user(users)
    seeded = seed_original(api, admin, token, uid, nested_key=api.secret)
    control(project, uid, 153, check, "C")
    status, _ = api.rpc(token, "delete_my_account")
    check(f"C the account with {seeded} objects is deleted by one RPC, all of them queued", status < 300 and queued(admin, uid) == 153)
    status = purge_until_empty(api, admin, trigger, uid, step=step, label="C")
    n = files_settle(project, uid)
    check(f"C the purge leaves no row and no stored file ({rows(admin, uid)} row(s), {n} file(s); HTTP {status})", rows(admin, uid) == 0 and n == 0)

    # D. A released app's sweep against photos rows still show (the delete guard).
    uid, token = api.user(users)
    named = [f"{uid}/{photo()}" for _ in range(120)]
    for p in named:
        if api.upload(token, p) != 200:
            raise HarnessError("seeding a named photo")
    name_in_rows(admin, uid, named)
    control(project, uid, 120, check, "D")
    statuses = []
    try:
        old_sweep(api, token, uid)
    except HarnessError:
        pass
    page = [o for o in api.list(token, uid, 0) if o.get("id") is not None]
    statuses.append(api.delete_status(token, [f"{uid}/{o['name']}" for o in page]))
    print(f"EVIDENCE D: a page of {len(page)} named photos is refused with HTTP {statuses[0]}")
    check("D the released sweep's first page is refused as a whole and the loop ends",
          statuses[0] >= 400 and rows(admin, uid) == 120 and stored_files(project, uid)[0] == 120)
    unnamed = f"{uid}/{photo()}"
    api.upload(token, unnamed)
    check("D an unnamed photo still deletes, as the app's cleanup does", api.delete_status(token, [unnamed]) == 200)
    replaced = named[0]
    fresh = f"{uid}/{photo()}"
    api.upload(token, fresh)
    admin.run(f"update public.people set photo_path = '{fresh}', last_mutation_id = gen_random_uuid() where photo_path = '{replaced}'")
    check("D after a replacement the old photo deletes", api.delete_status(token, [replaced]) == 200)
    check("D the new one does not, and its bytes stay",
          api.delete_status(token, [fresh]) >= 400 and api.retrievable(fresh) and stored_files(project, uid)[0] == 120)
    status, _ = api.rpc(token, "delete_my_account")
    status = purge_until_empty(api, admin, trigger, uid, step=step)
    n = files_settle(project, uid)
    left = step("D-R", lambda: rows(admin, uid))
    check(f"D the updated app's deletion then purges them all ({left} row(s), {n} file(s))", left == 0 and n == 0)

    # E and F. The deleted account's token, and a lost answer.
    uid, token = api.user(users)
    path = f"{uid}/{photo()}"
    api.upload(token, path)
    check("E before the deletion its token downloads its photo", api.download_status(token, path) == 200)
    status, _ = api.rpc(token, "delete_my_account")
    again, _ = api.rpc(token, "delete_my_account")
    check(f"F asking again after a lost answer succeeds (HTTP {status}, then {again}) and queues once",
          status < 300 and again < 300 and queued(admin, uid) == 1)
    check(f"E after it, the still-valid token downloads nothing (HTTP {api.download_status(token, path)})", api.download_status(token, path) >= 400)
    check(f"E nor signs a URL (HTTP {api.sign_status(token, path)})", api.sign_status(token, path) >= 400)
    check("E nor uploads", api.upload(token, f"{uid}/{photo()}") >= 400)
    purge_until_empty(api, admin, trigger, uid, step=step, label="E")
    left = step("E-R", lambda: rows(admin, uid))
    check("E and the purge removes the photo", left == 0 and not api.retrievable(path))

    # G. A worker that dies holding a lease.
    uid, token = api.user(users)
    for _ in range(5):
        api.upload(token, f"{uid}/{photo()}")
    api.rpc(token, "delete_my_account")
    status, body = api.request("POST", "/rest/v1/rpc/storage_purge_claim", {"p_limit": 100, "p_lease_seconds": 300}, key=api.secret)
    check(f"G a worker leases the batch and dies (HTTP {status})", status == 200 and len(json.loads(body)) >= 5)
    api.purge(trigger)
    check("G another run leaves the leased batch alone", queued(admin, uid) == 5 and rows(admin, uid) == 5)
    admin.run(f"update private.storage_purge set lease_until = now() - interval '1 second' where name like '{uid}/%'")
    status = purge_until_empty(api, admin, trigger, uid, step=step, label="G")
    n = files_settle(project, uid)
    check(f"G once the lease expires the batch is purged ({n} file(s) left)", queued(admin, uid) == 0 and rows(admin, uid) == 0 and n == 0)

    # I. A live account: a row naming an object, and the object's deletion, in both orders.
    uid, token = api.user(users)
    first, later = f"{uid}/{photo()}", f"{uid}/{photo()}"
    for p in (first, later):
        if api.upload(token, p) != 200:
            raise HarnessError("seeding a photo")
    control(project, uid, 2, check, "I")
    name_in_rows(admin, uid, [first])
    status = api.delete_status(token, [first])
    check(f"I the row first: deleting the object it names is refused (HTTP {status}), its bytes stay",
          status >= 400 and api.retrievable(first) and stored_files(project, uid)[0] == 2)
    status = api.delete_status(token, [later])
    n = files_settle(project, uid, 1)
    check(f"I the deletion first: the object goes (HTTP {status}), its bytes too ({n} file(s) left)", status == 200 and n == 1)
    dead = int(admin.run("select dead_references_total from private.storage_purge_runs")[0])
    admin.run(f"update public.people set photo_path = '{later}', last_mutation_id = gen_random_uuid() where photo_path = '{first}'")
    now_dead = int(admin.run("select dead_references_total from private.storage_purge_runs")[0])
    check("I a stale row naming the deleted object afterwards is accepted and counted as a dead reference",
          now_dead == dead + 1 and not api.retrievable(later))
    api.rpc(token, "delete_my_account")
    purge_until_empty(api, admin, trigger, uid, step=step, label="I")
    n = files_settle(project, uid)
    check(f"I the account's deletion then purges the rest ({rows(admin, uid)} row(s), {n} file(s))", rows(admin, uid) == 0 and n == 0)

    # J. The deletion request: the authoritative answer to "was I deleted?".
    def outcome(secret):
        status, body = api.request("POST", "/rest/v1/rpc/account_deletion_outcome", {"p_request": secret})
        return json.loads(body) if status == 200 else f"HTTP {status}"

    uid, token = api.user(users)
    secret = os.urandom(32).hex()
    prepared, _ = api.rpc(token, "prepare_account_deletion", {"p_request_hash": hashlib.sha256(bytes.fromhex(secret)).hexdigest()})
    status, _ = api.rpc(token, "delete_my_account", {"p_request": secret})
    check(f"J a registered request deletes the account (HTTP {prepared}, then {status})",
          prepared < 300 and status < 300 and not account_exists(admin, uid))
    check("J the outcome, asked with no session, answers deleted", outcome(secret) == "deleted")
    again, _ = api.rpc(token, "delete_my_account", {"p_request": secret})
    check(f"J a lost answer retried with the still-valid token succeeds (HTTP {again})", again < 300)
    uid, token = api.user(users)
    secret = os.urandom(32).hex()
    api.rpc(token, "prepare_account_deletion", {"p_request_hash": hashlib.sha256(bytes.fromhex(secret)).hexdigest()})
    answer = outcome(secret)
    status, code = api.rpc(token, "delete_my_account", {"p_request": secret})
    check(f"J asked about first ({answer}), the request is refused (HTTP {status} {code}) and the account stays",
          answer == "not_deleted" and status >= 400 and code == "55000" and account_exists(admin, uid))

    health = admin.run("select queued || ' ' || stuck || ' ' || queue_stale || ' ' || worker_stale from private.storage_purge_health")
    print(f"EVIDENCE health: queued stuck queue_stale worker_stale = {health[0] if health else 'unreadable'}")


SETTINGS = "private.account_purge_settings"


DENIED = (400, 401, 403, 404)


def empty_array(body):
    try:
        return json.loads(body) == []
    except ValueError:
        return False


def anon(api, admin, users, check):
    uid, token = api.user(users)
    path = f"{uid}/{photo()}"
    if api.upload(token, path) != 200:
        raise HarnessError("seeding a photo")
    url = f"/storage/v1/object/authenticated/{BUCKET}/{quote(path)}"
    listing = {"prefix": f"{uid}/", "limit": PAGE, "offset": 0, "sortBy": {"column": "name", "order": "asc"}}
    own = api.request("GET", url, token=token)
    status, _ = api.request("GET", url)
    check("K without a session the photo does not download",
          own == (200, JPEG) and status in DENIED)
    own_status, own_body = api.request("POST", f"/storage/v1/object/list/{BUCKET}", listing, token=token)
    named = own_status == 200 and path.rsplit("/", 1)[1] in [o.get("name") for o in json.loads(own_body)]
    status, body = api.request("POST", f"/storage/v1/object/list/{BUCKET}", listing)
    check("K nor does a listing of its folder name it",
          named and (status in DENIED or (status == 200 and empty_array(body))))
    status, body = api.request("DELETE", f"/storage/v1/object/{BUCKET}", {"prefixes": [path]})
    refused = status in DENIED or (status == 200 and empty_array(body))
    kept = api.request("GET", url, key=api.secret)
    check("K and a delete without a session leaves it, its bytes unchanged",
          refused and kept == (200, JPEG) and rows(admin, uid) == 1)


def guard_state(admin):
    """'absent' before the migrations, 'on' when the single settings row has the delete guard on,
    'off' otherwise (off, or not exactly one row)."""
    if admin.run(f"select to_regclass('{SETTINGS}') is not null") != ["t"]:
        return "absent"
    rows = admin.run(f"select count(*) filter (where delete_guard_enabled) || ' ' || count(*) from {SETTINGS}")
    return "on" if rows == ["1 1"] else "off"


def set_guard(admin, on):
    # The singleton row's key is true; the explicit WHERE also satisfies pg-safeupdate.
    admin.run(f"do $$ begin if to_regclass('{SETTINGS}') is not null then "
              f"update {SETTINGS} set delete_guard_enabled = {'true' if on else 'false'} where id = true; end if; end $$")


def clean(api, admin, project, users, require_guard):
    """Removes every synthetic account's objects through the Storage API (so their bytes go too),
    then the rows and accounts, and turns the delete guard back on. Returns what is left, or -1 if
    that cannot be told or the guard is not on again ([require_guard]: the migrations are applied).
    An unusable [admin] (a statement timed out) is replaced by a fresh session, which first ends the
    old backend; the result is still the fresh session's own count, never assumed."""
    fresh = None
    if getattr(admin, "poisoned", False):
        try:
            fresh = harness.Session(project)
            fresh.run(f"select pg_terminate_backend({int(admin.pid)})")
        except (HarnessError, TypeError, ValueError):
            if fresh is not None:
                fresh.close()
            return -1
        admin.close(seconds=5)
        admin = fresh
    try:
        return _clean(api, admin, project, users, require_guard)
    finally:
        if fresh is not None:
            fresh.close()


def _clean(api, admin, project, users, require_guard):
    try:
        try:
            # The test stack only: the guard would keep photos the synthetic rows still name.
            set_guard(admin, False)
            for uid in users.ids:
                new_sweep(api, None, uid, key=api.secret)
            left = harness.cleanup(admin, [], users.ids)
            files = sum(stored_files(project, uid)[0] for uid in users.ids)
        finally:
            # Later stages (M2's R3) run on this stack and rely on the guard being on.
            set_guard(admin, True)
        state = guard_state(admin)
        if state != "on" and (require_guard or state != "absent"):
            return -1
        return -1 if left < 0 else left + files
    except HarnessError:
        return -1


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--project", required=True)
    parser.add_argument("--network", required=True)
    parser.add_argument("--phase", choices=("before", "after", "guard", "anon"), required=True)
    args = parser.parse_args(argv)
    results = []

    def check(name, ok):
        results.append((name, bool(ok)))
        print(("PASS " if ok else "FAIL ") + name)

    publishable, secret = os.environ.get("SEC01_PUBLISHABLE_KEY"), os.environ.get("SEC01_SECRET_KEY")
    trigger = os.environ.get("SEC01_PURGE_TRIGGER_SECRET", "")
    try:
        if not publishable or not secret:
            raise HarnessError("no local keys in the environment")
        if args.phase == "after" and len(trigger) < 32:
            raise HarnessError("no purge trigger secret in the environment")
        ports = harness.stack_identity(harness.containers(args.project), args.project, args.network)
        if ports["api"] != 54321:
            raise HarnessError("the API is not on 127.0.0.1:54321")
        _, mounted = storage_root(args.project)
        admin = harness.Session(args.project)
    except HarnessError as error:
        print(f"refused: {error}")
        return 2

    if args.phase == "guard":
        # Only reads: the delete guard M2 relies on, right before it runs.
        try:
            state = guard_state(admin)
        except HarnessError:
            state = "unreadable"
        finally:
            admin.close()
        print(f"EVIDENCE delete guard: {state}")
        return 0 if state == "on" else 1

    print(f"EVIDENCE storage: the file backend, {'a mounted volume' if mounted else 'no volume mounted'} at its path")
    api = Api(ports["api"], publishable, secret)
    users = harness.Users(admin)
    left = -1
    try:
        if args.phase == "before":
            before(api, admin, args.project, users, check)
        elif args.phase == "anon":
            anon(api, admin, users, check)
        else:
            after(api, admin, args.project, users, check, trigger)
    except (HarnessError, OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        check(f"the run stopped: {type(error).__name__}: {error if isinstance(error, HarnessError) else 'unexpected response'}", False)
    finally:
        left = clean(api, admin, args.project, users, require_guard=args.phase in ("after", "anon"))
        admin.close()
    if args.phase == "anon":
        # The compatibility job counts the three K checks; the cleanup is its gate, not a check.
        print(f"EVIDENCE anon cleanup: {'complete' if left == 0 else 'incomplete'} ({left})")
    else:
        check(f"cleanup: no synthetic account, row or stored file left ({left})", left == 0)

    failed = [name for name, ok in results if not ok]
    print(f"{len(results) - len(failed)}/{len(results)} PASS")
    return 1 if failed or left != 0 else 0


if __name__ == "__main__":
    sys.exit(main())
