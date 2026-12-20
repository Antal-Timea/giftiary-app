"""Proves, on the isolated SEC-01 test stack only, that an account's deletion, the writes of its
Storage rows, and the delete guard are serialized. Races between real database sessions, each with
positive evidence: the waiting session is seen in pg_locks waiting for the account's or the
object's lock. The purge is enabled first (private.account_purge_settings), as after the rollout.

1. A write under way when the account is deleted: private.delete_account waits for it, then
   queues its row for the purge with the account's others.
2. A write arriving while the account is being deleted: it waits, then is refused because the
   account is gone, and leaves no row.
3. The Storage API's own completion: a policy probe as the caller in a savepoint that is rolled
   back (which releases a lock taken there), then the row written as a role no policy sees. The
   deletion can commit between the two, and the write is then refused by the trigger; a deletion
   starting after the write waits for it and queues the row.
4. A row starting to name an object while the object is being deleted: the delete waits for the
   row's transaction, then the guard refuses it (42501); the object stays.
5. The other order: the delete first. The row waits for it, then names a missing object (the same
   state as a photo whose upload is still pending); the guard never saw a name it let go.
6. A deletion request's answer is final: the outcome question asked while the deletion is still
   committing waits for it on the request's row, then answers "deleted"; asked first, it settles
   the request, and the deletion arriving after it waits, then is refused and deletes nothing.
7. Two deletion requests of one account at once: the second waits for the account's lock (not
   the request row first, which deadlocked), then succeeds; both requests answer "deleted".

    python -IB tools/storage-deletion/concurrency_check.py --project giftiary-sec01 --network sec01net_giftiary-sec01

Synthetic accounts only, made and removed here. It refuses to run unless the database is exactly
the isolated project's, published on loopback only (harness.stack_identity).
"""

import argparse
import hashlib
import os
import sys
import time
import uuid

# Run as `python -IB script.py`, which leaves the script's own folder off sys.path.
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import harness
from harness import HarnessError, as_user

BLOCK_SECONDS = 3.0
FINISH_SECONDS = 15.0


def photo(uid):
    return f"{uid}/{uuid.uuid4()}.jpg"


def insert(uid):
    return f"insert into storage.objects (bucket_id, name) values ('gift-photos', '{photo(uid)}')"


def request(admin, uid):
    """A deletion request registered by [uid], as the app does: its secret, which only it keeps."""
    secret = os.urandom(32).hex()
    digest = hashlib.sha256(bytes.fromhex(secret)).hexdigest()
    admin.run(f"begin; {as_user(uid)}; select public.prepare_account_deletion('{digest}'); commit")
    return secret


def waits_on_row(admin, session, marker):
    """The statement has not finished, and its session waits for a row's lock (a transaction's)."""
    if session.wait(marker, BLOCK_SECONDS) is not None:
        return False
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        rows = admin.run(f"select count(*) from pg_locks where pid = {int(session.pid)} and not granted"
                         " and locktype in ('transactionid', 'tuple')")
        if int(rows[0]) > 0:
            return True
        time.sleep(0.2)
    return False


def races(admin, a, b, users, check):
    def count(sql):
        return int(admin.run(sql)[0])

    def objects(uid):
        return count(f"select count(*) from storage.objects where (storage.foldername(name))[1] = '{uid}'")

    def queued(uid):
        return count(f"select count(*) from private.storage_purge where name like '{uid}/%'")

    def blocked(session, marker, key):
        """The statement has not finished, and its session is seen waiting for [key]'s lock."""
        return session.wait(marker, BLOCK_SECONDS) is None and bool(harness.await_waiter(admin, key, session.pid))

    admin.run("update private.account_purge_settings set enqueue_enabled = true")
    d, f, g, h = (users.make(str(uuid.uuid4())) for _ in range(4))

    # 1. A write under way when the account is deleted.
    a.run(f"begin; {as_user(d)}")
    a.run(insert(d))
    delete = b.send(f"select private.delete_account('{d}')")
    check("1 the deletion waits for the write under way, on the account's lock", blocked(b, delete, d))
    a.run("commit")
    b.finish(delete, FINISH_SECONDS)
    check("1 then deletes the account", count(f"select count(*) from auth.users where id = '{d}'") == 0)
    check("1 and queues the committed row for the purge", objects(d) == 1 and queued(d) == 1)

    # 2. A write arriving while the account is being deleted.
    b.run(f"begin; select private.delete_account('{f}')")
    write = a.send(f"begin; {as_user(f)}; {insert(f)}; rollback")
    check("2 the write waits for the deletion, on the account's lock", blocked(a, write, f))
    b.run("commit")
    a.finish(write, FINISH_SECONDS, errors=["42501"])
    check("2 then is refused (42501), the account gone", count(f"select count(*) from auth.users where id = '{f}'") == 0)
    check("2 and leaves no row", objects(f) == 0)

    # 3. The Storage API's own completion: probe in a savepoint, then the row as its own role.
    name = photo(g)
    a.run(f"begin; savepoint probe; {as_user(g)}; insert into storage.objects (bucket_id, name) values ('gift-photos', '{name}'); rollback to savepoint probe")
    delete = b.send(f"select private.delete_account('{g}')")
    early = b.wait(delete, BLOCK_SECONDS)
    if early is not None:
        print("EVIDENCE 3: the probe's lock is released with its savepoint; the deletion committed before the row was written")
        check("3 the deletion committed (no error)", harness.errors_in(early) == [])
        a.run(f"insert into storage.objects (bucket_id, name) values ('gift-photos', '{name}')", errors=["42501"])
        a.run("rollback")
        check("3 the row written after it, as a role no policy sees, is refused by the trigger (42501)", objects(g) == 0)
    else:
        print("EVIDENCE 3: the probe's lock is kept after its savepoint; the deletion waits for the write")
        check("3 the deletion waits, on the account's lock", bool(harness.await_waiter(admin, g, b.pid)))
        a.run(f"insert into storage.objects (bucket_id, name) values ('gift-photos', '{name}')")
        a.run("commit")
        b.finish(delete, FINISH_SECONDS)
        check("3 and then queues the row", objects(g) == 1 and queued(g) == 1)
    # The other order: the row written first holds the lock until it commits.
    e = users.make(str(uuid.uuid4()))
    a.run(f"begin; insert into storage.objects (bucket_id, name) values ('gift-photos', '{photo(e)}')")
    delete = b.send(f"select private.delete_account('{e}')")
    check("3 a deletion starting after that write waits for it, on the account's lock", blocked(b, delete, e))
    a.run("commit")
    b.finish(delete, FINISH_SECONDS)
    check("3 and then queues its row", queued(e) == 1)

    # 4. A row starts to name an object while the object is being deleted.
    # Session b deletes as the Storage API does: its own direct-delete protection
    # (storage.protect_delete, Storage 0055) lets a statement through only with this setting.
    b.run("set storage.allow_delete_query = 'true'")
    p = photo(h)
    admin.run(f"insert into storage.objects (bucket_id, name) values ('gift-photos', '{p}')")
    person = str(uuid.uuid4())
    admin.run(f"insert into public.people (id, owner_user_id, name, last_mutation_id) values ('{person}', '{h}', 'Synthetic', gen_random_uuid())")
    a.run(f"begin; update public.people set photo_path = '{p}', last_mutation_id = gen_random_uuid() where id = '{person}'")
    delete = b.send(f"delete from storage.objects where bucket_id = 'gift-photos' and name = '{p}'")
    key = f"storage-object:gift-photos/{p}"
    check("4 the delete waits for the row naming the object, on the object's lock", blocked(b, delete, key))
    a.run("commit")
    b.finish(delete, FINISH_SECONDS, errors=["42501"])
    check("4 then the guard refuses it (42501) and the object stays", count(f"select count(*) from storage.objects where name = '{p}'") == 1)

    # 5. The delete first: the row waits for it.
    q = photo(h)
    admin.run(f"insert into storage.objects (bucket_id, name) values ('gift-photos', '{q}')")
    b.run(f"begin; delete from storage.objects where bucket_id = 'gift-photos' and name = '{q}'")
    update = a.send(f"update public.people set photo_path = '{q}', last_mutation_id = gen_random_uuid() where id = '{person}'")
    check("5 a row starting to name an object being deleted waits, on the object's lock",
          blocked(a, update, f"storage-object:gift-photos/{q}"))
    b.run("commit")
    a.finish(update, FINISH_SECONDS)
    check("5 then names a missing object, as a pending upload would; nothing named was deleted",
          count(f"select count(*) from storage.objects where name = '{q}'") == 0)

    # 6. The answer to "was I deleted?" races the deletion it is about.
    k, m = users.make(str(uuid.uuid4())), users.make(str(uuid.uuid4()))
    secret = request(admin, k)
    b.run(f"begin; {as_user(k)}; select public.delete_my_account('{secret}')")
    outcome = a.send(f"select public.account_deletion_outcome('{secret}')")
    check("6 the outcome asked while the deletion commits waits for it, on the request's row", waits_on_row(admin, a, outcome))
    b.run("commit")
    check("6 then answers deleted", a.finish(outcome, FINISH_SECONDS) == ["deleted"])
    secret = request(admin, m)
    a.run(f"begin; select public.account_deletion_outcome('{secret}')")
    delete = b.send(f"begin; {as_user(m)}; select public.delete_my_account('{secret}'); rollback")
    check("6 asked first, the deletion arriving after it waits, on the request's row", waits_on_row(admin, b, delete))
    a.run("commit")
    b.finish(delete, FINISH_SECONDS, errors=["55000"])
    check("6 then is refused (55000) and the account stays", count(f"select count(*) from auth.users where id = '{m}'") == 1)
    check("6 and the answer stays not deleted",
          admin.run(f"select public.account_deletion_outcome('{secret}')") == ["not_deleted"])

    # 7. Two requests of one account deleting at once (two devices, or a retry racing the first).
    n = users.make(str(uuid.uuid4()))
    first, second = request(admin, n), request(admin, n)
    a.run(f"begin; {as_user(n)}; select public.delete_my_account('{first}')")
    delete = b.send(f"begin; {as_user(n)}; select public.delete_my_account('{second}'); commit")
    check("7 the second request waits, on the account's lock", blocked(b, delete, n))
    a.run("commit")
    out = b.wait(delete, FINISH_SECONDS)
    check("7 then succeeds, no deadlock (40P01) or other error", out is not None and harness.errors_in(out) == [])
    b.run("rollback")
    check("7 and both requests answer deleted",
          [admin.run(f"select public.account_deletion_outcome('{s}')") for s in (first, second)] == [["deleted"], ["deleted"]])
    return users


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--project", required=True)
    parser.add_argument("--network", required=True)
    args = parser.parse_args(argv)
    results = []

    def check(name, ok):
        results.append((name, bool(ok)))
        print(("PASS " if ok else "FAIL ") + name)

    try:
        harness.stack_identity(harness.containers(args.project), args.project, args.network)
    except HarnessError as error:
        print(f"refused: {error}")
        return 2

    admin = a = b = None
    users = None
    left = 0
    try:
        admin = harness.Session(args.project)
        a, b = harness.Session(args.project), harness.Session(args.project)
        users = harness.Users(admin)
        races(admin, a, b, users, check)
    except HarnessError as error:
        check(f"the run stopped: {error}", False)
    except (OSError, ValueError) as error:
        check(f"the run stopped: {type(error).__name__}", False)
    finally:
        if admin is not None:
            left = harness.cleanup(admin, [s for s in (a, b) if s is not None], users.ids if users else [])
            admin.close()
    check("cleanup: no synthetic row or account left", left == 0)

    failed = [name for name, ok in results if not ok]
    print(f"{len(results) - len(failed)}/{len(results)} PASS")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
