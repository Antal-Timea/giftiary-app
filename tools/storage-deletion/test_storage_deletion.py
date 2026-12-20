"""Tests of the SEC-01 tooling itself, with no Docker and no stack: the guards fail closed, the
SQL outcome checks are exact, the isolated config is what the workflow expects, and the ported
sweeps behave as the app's do.

    python -IB -m unittest discover -s tools/storage-deletion -p 'test_*.py'
"""
import io
import json
import os
import queue
import re
import subprocess
import sys
import tempfile
import time
import tomllib
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import api_races  # noqa: E402
import concurrency_check  # noqa: E402
import g2_compare  # noqa: E402
import harness  # noqa: E402
import pgtap_digest  # noqa: E402
import stack_config  # noqa: E402
from harness import HarnessError  # noqa: E402

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
P, N = "giftiary-sec01", "sec01net_giftiary-sec01"


def container(name, ports=None, networks=None, mode=None):
    return {"name": f"/{name}_{P}", "ports": ports or {}, "networks": {N: {}} if networks is None else networks, "mode": mode or N}


def good():
    return [
        container("supabase_db", {"5432/tcp": [{"HostIp": "127.0.0.1", "HostPort": "54322"}]}),
        container("supabase_storage", {"5000/tcp": None}),
        container("supabase_kong", {"8000/tcp": [{"HostIp": "127.0.0.1", "HostPort": "54321"}, {"HostIp": "::1", "HostPort": "54321"}]}),
    ]


class StackIdentityTest(unittest.TestCase):

    def test_the_isolated_project_on_loopback_passes(self):
        self.assertEqual({"db": 54322, "api": 54321}, harness.stack_identity(good(), P, N))

    def refused(self, described):
        with self.assertRaises(HarnessError):
            harness.stack_identity(described, P, N)

    def test_nothing_listed_is_refused_not_passed(self):
        self.refused([])
        self.refused(None)

    def test_a_missing_container_is_refused(self):
        self.refused(good()[:2])

    def test_another_projects_container_is_refused(self):
        self.refused(good() + [{"name": "/supabase_db_Giftiary", "ports": {}, "networks": {N: {}}, "mode": N}])

    def test_a_wide_or_empty_bind_is_refused(self):
        for ip in ("0.0.0.0", "::", "", None, "192.168.1.5"):
            described = good()
            described[0]["ports"]["5432/tcp"][0]["HostIp"] = ip
            self.refused(described)

    def test_storage_publishing_anything_is_refused(self):
        described = good()
        described[1]["ports"] = {"5000/tcp": [{"HostIp": "127.0.0.1", "HostPort": "5000"}]}
        self.refused(described)

    def test_another_network_or_the_host_namespace_is_refused(self):
        described = good()
        described[2]["networks"] = {N: {}, "bridge": {}}
        self.refused(described)
        described = good()
        described[0]["mode"] = "host"
        self.refused(described)

    def test_the_database_published_twice_or_not_at_all_is_refused(self):
        described = good()
        described[0]["ports"]["5432/tcp"].append({"HostIp": "127.0.0.1", "HostPort": "15432"})
        self.refused(described)
        described = good()
        described[0]["ports"] = {}
        self.refused(described)

    def test_a_failed_docker_listing_refuses_the_harness_run(self):
        with mock.patch.object(harness, "containers", side_effect=HarnessError("docker inspect failed")), redirect_stdout(io.StringIO()) as out:
            self.assertEqual(2, concurrency_check.main(["--project", P, "--network", N]))
        self.assertIn("refused", out.getvalue())

    def test_api_races_refuses_without_keys(self):
        with mock.patch.dict(os.environ, {}, clear=True), redirect_stdout(io.StringIO()) as out:
            self.assertEqual(2, api_races.main(["--project", P, "--network", N, "--phase", "after"]))
        self.assertIn("refused", out.getvalue())

    def test_api_races_after_refuses_without_the_purge_trigger_secret(self):
        keys = {"SEC01_PUBLISHABLE_KEY": "p", "SEC01_SECRET_KEY": "s", "SEC01_PURGE_TRIGGER_SECRET": "short"}
        with mock.patch.dict(os.environ, keys, clear=True), redirect_stdout(io.StringIO()) as out:
            self.assertEqual(2, api_races.main(["--project", P, "--network", N, "--phase", "after"]))
        self.assertIn("refused: no purge trigger secret", out.getvalue())

    def test_requests_reach_only_the_local_apis_and_the_purge_function(self):
        api = api_races.Api(54321, "p", "s")
        for path in ("/functions/v1/other", "/functions/v1/purge-storage/../x", "/rest/v1/../admin", "http://example.test/"):
            with self.subTest(path=path), self.assertRaises(HarnessError):
                api.request("POST", path)

    def test_the_scripts_start_as_the_workflow_runs_them(self):
        # Run 49638104569: under `python -I` both scripts stopped at `import harness`, with no line
        # the workflow keeps. Started the same way, from another folder, they must reach main.
        here = os.path.dirname(os.path.abspath(__file__))
        env = {k: v for k, v in os.environ.items() if not k.startswith("SEC01_")}
        for script, args in (("api_races.py", ["--phase", "after"]), ("concurrency_check.py", [])):
            with self.subTest(script=script), tempfile.TemporaryDirectory() as cwd:
                if script == "concurrency_check.py":
                    env["PATH"] = cwd  # no docker: the identity check must refuse, not crash
                run = subprocess.run([sys.executable, "-IB", os.path.join(here, script), "--project", P, "--network", N, *args],
                                     cwd=cwd, env=env, capture_output=True, text=True, timeout=60)
                self.assertEqual(2, run.returncode, run.stderr[-300:])
                self.assertRegex(run.stdout, r"(?m)^refused: ")


class StoredFilesTest(unittest.TestCase):
    """The disk count behind "no stored bytes left": it must look where Storage writes, and an
    unreadable answer must stop the run rather than read as zero."""

    def docker(self, env=("STORAGE_BACKEND=file", "FILE_STORAGE_BACKEND_PATH=/mnt"), mounts=("/mnt",),
               find=(0, "", ""), stat=None):
        calls = []

        def run(argv, **kwargs):
            calls.append(argv)
            if argv[1] == "inspect":
                body = {"env": list(env), "mounts": [{"Destination": m} for m in mounts]}
                return subprocess.CompletedProcess(argv, 0, json.dumps(body), "")
            if argv[3] == "find":
                return subprocess.CompletedProcess(argv, find[0], find[1], find[2])
            sizes = stat if stat is not None else "\n".join(str(len(api_races.JPEG)) for _ in argv[6:])
            return subprocess.CompletedProcess(argv, 0, sizes, "")
        return calls, mock.patch.object(api_races.subprocess, "run", side_effect=run)

    def test_it_counts_under_the_backend_path_including_a_mounted_volume(self):
        listing = "\n".join(f"/data/stub/stub/gift-photos/u/{i}.jpg/v1" for i in range(3))
        calls, patch = self.docker(env=("STORAGE_BACKEND=file", "STORAGE_FILE_BACKEND_PATH=/data",
                                        "FILE_STORAGE_BACKEND_PATH=/mnt"), mounts=("/data",), find=(0, listing, ""))
        with patch:
            self.assertEqual(("/data", True), api_races.storage_root(P))
            self.assertEqual((3, 3 * len(api_races.JPEG)), api_races.stored_files(P, "u"))
        find = next(c for c in calls if c[3:4] == ["find"])
        self.assertEqual("/data", find[4])
        self.assertNotIn("-xdev", find)

    def test_an_unusable_configuration_is_refused(self):
        for env in [("STORAGE_BACKEND=s3", "FILE_STORAGE_BACKEND_PATH=/mnt"), ("STORAGE_BACKEND=file",),
                    ("STORAGE_BACKEND=file", "FILE_STORAGE_BACKEND_PATH=data"), ("STORAGE_BACKEND=file", "FILE_STORAGE_BACKEND_PATH=/a/../b")]:
            with self.subTest(env=env), self.docker(env=env)[1], self.assertRaises(HarnessError):
                api_races.storage_root(P)

    def test_a_failed_or_complaining_listing_is_not_read_as_zero(self):
        for find in [(1, "", ""), (0, "", "find: /mnt/x: Permission denied"), (0, "/mnt/stub/stub/gift-photos/u/a/v", "")]:
            stat = "" if find[1] else None  # the last case: a listed file whose size cannot be read
            with self.subTest(find=find), self.docker(find=find, stat=stat)[1], self.assertRaises(HarnessError):
                api_races.stored_files(P, "u")

    def test_the_positive_control_fails_when_the_count_misses_uploaded_bytes(self):
        results = []
        listing = "/mnt/stub/stub/gift-photos/u/a/v"
        with self.docker(find=(0, listing, ""))[1]:
            api_races.control(P, "u", 1, lambda name, ok: results.append(ok), "B")
            api_races.control(P, "u", 2, lambda name, ok: results.append(ok), "B")
        with self.docker(find=(0, listing, ""), stat="7")[1]:
            api_races.control(P, "u", 1, lambda name, ok: results.append(ok), "B")
        self.assertEqual([True, False, False], results)


class SqlOutcomeTest(unittest.TestCase):

    def test_error_codes_are_read_from_verbose_psql_output(self):
        lines = ["psql:<stdin>:4: ERROR:  42501: new row violates row-level security policy", "LOCATION:  x", "t"]
        self.assertEqual(["42501"], harness.errors_in(lines))
        self.assertEqual(["t"], harness.rows_in(lines))

    def test_a_session_insists_on_exactly_the_expected_errors(self):
        session = harness.Session.__new__(harness.Session)
        session.wait = lambda marker, seconds: ["ERROR:  P0001: storage not empty"]
        self.assertEqual([], session.finish("m", 1, errors=["P0001"]))
        with self.assertRaises(HarnessError):
            session.finish("m", 1)
        with self.assertRaises(HarnessError):
            session.finish("m", 1, errors=["42501"])
        session.wait = lambda marker, seconds: ["1"]
        with self.assertRaises(HarnessError):
            session.finish("m", 1, errors=["42501"])

    def test_a_statement_that_does_not_finish_stops_the_run(self):
        session = harness.Session.__new__(harness.Session)
        session.wait = lambda marker, seconds: None
        with self.assertRaises(HarnessError):
            session.finish("m", 1)

    def test_lock_waiters_need_readable_rows(self):
        admin = mock.Mock()
        admin.run.return_value = ["123|supabase_storage_admin", "124|Robert'); drop"]
        self.assertEqual([(123, "supabase_storage_admin"), (124, "other")], harness.lock_waiters(admin, "u"))
        admin.run.return_value = ["x|y"]
        with self.assertRaises(HarnessError):
            harness.lock_waiters(admin, "u")


class FakePsql:
    """psql as Session's reader threads see it: real OS pipes for stdout and stderr, written in
    whatever pieces and order a test chooses, and what was sent on stdin."""

    def __init__(self):
        out_r, self.out_w = os.pipe()
        err_r, self.err_w = os.pipe()
        self.stdout = os.fdopen(out_r, "r", encoding="utf-8")
        self.stderr = os.fdopen(err_r, "r", encoding="utf-8")
        self.stdin = io.StringIO()
        self.open = True

    def out(self, text):
        os.write(self.out_w, text.encode())

    def err(self, text):
        os.write(self.err_w, text.encode())

    def eof(self):
        if self.open:
            self.open = False
            os.close(self.out_w)
            os.close(self.err_w)

    def wait(self, timeout=None):
        return 0

    def kill(self):
        pass


class SessionStreamTest(unittest.TestCase):

    def setUp(self):
        self.psql = FakePsql()
        self.session = harness.Session.__new__(harness.Session)
        self.session._attach(self.psql)
        self.addCleanup(self.psql.eof)

    def test_split_warn_writes_and_interleaving_lose_nothing_in_either_order(self):
        # On the old shared pipe this order glued "__done_1__" to the next line: a timeout.
        m = self.session.send("select 5")
        self.psql.err(m)
        self.psql.out("5\n" + m + "\n")
        self.psql.err("\n")
        self.assertEqual(["5"], self.session.finish(m, 2))
        m = self.session.send("select 6")
        self.psql.out("6\n" + m[:4])
        self.psql.err(m + "\n")
        self.psql.out(m[4:] + "\n")
        self.assertEqual(["6"], self.session.finish(m, 2))
        self.assertIn("\\warn " + m, self.psql.stdin.getvalue())

    def test_an_error_after_the_stdout_marker_still_counts(self):
        m = self.session.send("insert")
        self.psql.out(m + "\n")
        self.psql.err("psql:<stdin>:9: ERROR:  42501: account storage closed\n" + m + "\n")
        self.assertEqual([], self.session.finish(m, 2, errors=["42501"]))

    def test_a_marker_twice_on_one_stream_is_not_the_end_and_spoils_the_session(self):
        m = self.session.send("select 1")
        self.psql.out(m + "\n" + m + "\n")
        start = time.monotonic()
        with self.assertRaisesRegex(HarnessError, "unexpected statement marker"):
            self.session.finish(m, 5)
        self.assertLess(time.monotonic() - start, 2)
        self.assertTrue(self.session.poisoned)

    def test_after_a_terminal_timeout_late_rows_and_errors_reach_no_later_statement(self):
        m = self.session.send("select count(*)")
        self.psql.out("3\n" + m + "\n")
        with self.assertRaisesRegex(HarnessError, "did not finish in time"):
            self.session.finish(m, 0.2)
        self.assertEqual((True, True, 1), (self.session.timed_out, self.session.poisoned, self.session.markers_seen))
        self.psql.err("psql:<stdin>:3: ERROR:  57014: canceling statement\n" + m + "\n")
        with self.assertRaisesRegex(HarnessError, "unusable"):
            self.session.run("select 1")
        self.assertNotIn("select 1", self.psql.stdin.getvalue())

    def test_a_poll_keeps_what_arrived_for_the_finish_on_the_same_statement(self):
        m = self.session.send("select private.delete_account('x')")
        self.psql.err("psql:<stdin>:4: ERROR:  42501: account storage closed\n")
        self.assertIsNone(self.session.wait(m, 0.2))
        self.assertFalse(self.session.poisoned)
        with self.assertRaises(HarnessError):
            self.session.send("select 2")
        self.psql.out(m + "\n")
        self.psql.err(m + "\n")
        self.assertEqual([], self.session.finish(m, 2, errors=["42501"]))
        self.assertIsNotNone(self.session.send("select 2"))

    def test_ended_streams_fail_at_once_with_their_own_error(self):
        m = self.session.send("select 1")
        self.psql.eof()
        start = time.monotonic()
        with self.assertRaisesRegex(HarnessError, "ended"):
            self.session.finish(m, 10)
        self.assertLess(time.monotonic() - start, 2)
        self.assertEqual((True, False), (self.session.poisoned, self.session.timed_out))


class CleanupSessionTest(unittest.TestCase):

    class Admin:
        def __init__(self, fail_on=None, poison=False):
            self.sql, self.fail_on, self.poison, self.poisoned = [], fail_on, poison, False

        def run(self, sql, seconds=15, errors=()):
            self.sql.append(sql)
            if self.poisoned:
                raise HarnessError("unusable")
            if self.fail_on and self.fail_on in sql:
                self.poisoned = self.poison
                raise HarnessError("x")
            return ["t"] if "to_regclass" in sql else ["0"]

    def test_the_replication_role_is_restored_on_a_usable_session_after_a_failure(self):
        admin = self.Admin(fail_on="delete from public.people")
        self.assertEqual(-1, harness.cleanup(admin, [], ["u"]))
        self.assertEqual("set session_replication_role = origin", admin.sql[-1])

    def test_an_unusable_session_is_left_alone_and_the_result_is_never_clean(self):
        admin = self.Admin(fail_on="delete from public.people", poison=True)
        self.assertEqual(-1, harness.cleanup(admin, [], ["u"]))
        # Nothing at all is sent to it after it became unusable.
        self.assertTrue(admin.sql[-1].startswith("delete from public.people"))

    def test_a_poisoned_admin_is_replaced_and_its_backend_ended_before_cleaning(self):
        old = mock.Mock(poisoned=True, pid=4242)
        fresh = mock.Mock(poisoned=False)
        with mock.patch.object(api_races.harness, "Session", return_value=fresh), \
                mock.patch.object(api_races, "_clean", return_value=0) as inner:
            self.assertEqual(0, api_races.clean("api", old, "p", mock.Mock(ids=[]), True))
        fresh.run.assert_called_once_with("select pg_terminate_backend(4242)")
        old.close.assert_called_once()
        self.assertIs(fresh, inner.call_args[0][1])
        fresh.close.assert_called_once()
        with mock.patch.object(api_races.harness, "Session", side_effect=HarnessError("no psql")):
            self.assertEqual(-1, api_races.clean("api", old, "p", mock.Mock(ids=[]), True))


class StackConfigTest(unittest.TestCase):

    def setUp(self):
        with open(os.path.join(REPO, "supabase", "config.toml"), encoding="utf-8") as f:
            self.source = f.read()

    def test_the_copy_is_isolated(self):
        config = tomllib.loads(stack_config.isolated_config(self.source))
        self.assertEqual(P, config["project_id"])
        self.assertEqual(54321, config["api"]["port"])
        for section in ("studio", "analytics", "edge_runtime", "realtime"):
            self.assertFalse(config[section]["enabled"], section)
        self.assertFalse(config["db"]["seed"]["enabled"])

    HELD = ("20261215120000_account_deletion_storage.sql", "20261216120000_account_deletion_purge.sql",
            "20261217100000_missing_photo_paths.sql")

    def test_the_held_migrations_are_left_out_and_kept_aside(self):
        with tempfile.TemporaryDirectory() as work:
            stack_config.write(os.path.join(REPO, "supabase"), work, self.HELD)
            for migration in self.HELD:
                self.assertNotIn(migration, os.listdir(os.path.join(work, "supabase", "migrations")))
                self.assertTrue(os.path.exists(os.path.join(work, "held", migration)))
            self.assertIn("23_storage_purge.test.sql", os.listdir(os.path.join(work, "supabase", "tests", "database")))
            # The function is served from the copy; its tests and any env file stay behind.
            self.assertEqual(["index.ts", "purge.ts"], sorted(os.listdir(os.path.join(work, "supabase", "functions", "purge-storage"))))

    def test_an_unknown_or_an_earlier_migration_cannot_be_held(self):
        for hold in (["20990101000000_nothing.sql"], ["20261215120000_account_deletion_storage.sql"]):
            with self.subTest(hold=hold), tempfile.TemporaryDirectory() as work, self.assertRaises(SystemExit):
                stack_config.write(os.path.join(REPO, "supabase"), work, hold)


class SafeUpdateTest(unittest.TestCase):
    """Supabase loads pg-safeupdate for API sessions: an UPDATE or DELETE without a WHERE clause is
    refused there, inside functions too (run 49848922232: the purge's claim answered HTTP 400).
    PGlite does not have it, so the migrations are checked here."""

    MIGRATIONS = ("20261215120000_account_deletion_storage.sql", "20261216120000_account_deletion_purge.sql",
                  "20261217100000_missing_photo_paths.sql")

    @staticmethod
    def bare_writes(sql):
        import re
        found = []
        for m in re.finditer(r"(?is)\b(update|delete\s+from)\s+(only\s+)?[a-z_]+\.[a-z_]+\b(?!\s+for\s+each).*?;", sql):
            statement = m.group(0)
            before = sql[max(0, m.start() - 40):m.start()].lower()
            # An upsert's DO UPDATE and a trigger's or policy's event list are no write statements.
            if before.rstrip().endswith("do") or re.search(r"(before|after|insert or|for)\s*$", before):
                continue
            if not re.search(r"(?i)\bwhere\b", statement):
                found.append(sql[:m.start()].count("\n") + 1)
        return found

    def test_every_update_and_delete_in_the_fix_migrations_has_a_where_clause(self):
        root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "supabase", "migrations")
        for name in self.MIGRATIONS:
            with open(os.path.join(root, name), encoding="utf-8") as f:
                self.assertEqual([], self.bare_writes(f.read()), name)

    def test_the_check_finds_a_bare_update(self):
        self.assertEqual([2], self.bare_writes("select 1;\nupdate private.t set a = 1;\nupdate private.t set a = 2 where id;"))


class PgtapDigestTest(unittest.TestCase):
    LOG = """/home/runner/work/_temp/s/supabase/tests/database/22_account_deletion_storage.test.sql ...... ok
/home/runner/work/_temp/s/supabase/tests/database/23_storage_purge.test.sql ...... 
psql:/home/runner/work/_temp/s/supabase/tests/database/23_storage_purge.test.sql:325: ERROR:  42501: permission denied for function _crypto_aead_det_noncegen
CONTEXT:  owner@example.test 're_test_only' bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb/x.jpg
# Looks like you planned 65 tests but ran 51.
# Failed test 9: "a secret-looking description"
Dubious, test returned 3 (wstat 768, 0x300)
Test Summary Report
-------------------
/home/runner/work/_temp/s/supabase/tests/database/23_storage_purge.test.sql (Wstat: 768 (exited 3) Tests: 51 Failed: 1)
  Failed test:  9
  Non-zero exit status: 3
  Parse errors: Bad plan.  You planned 65 tests but ran 51.
Files=25, Tests=1014,  5 wallclock secs
Result: FAIL
""".splitlines()

    def test_it_keeps_only_names_numbers_and_sqlstates(self):
        self.assertEqual([
            "23_storage_purge.test.sql: statement at line 325 failed, SQLSTATE 42501",
            "23_storage_purge.test.sql: planned 65, ran 51",
            "23_storage_purge.test.sql: 51 test(s) ran, 1 failed, exit 3",
            "23_storage_purge.test.sql: failed test numbers 9",
            "all files: 25 file(s), 1014 test(s) ran (ran, not passed)",
        ], pgtap_digest.digest(self.LOG))

    def test_no_error_text_or_data_leaves(self):
        out = "\n".join(pgtap_digest.digest(self.LOG))
        for leak in ("owner@example", "re_test_only", "bbbbbbbb", "permission", "noncegen", "secret-looking", "/home/"):
            self.assertNotIn(leak, out)

    def test_an_error_without_a_sqlstate_or_with_text_in_the_code_is_dropped(self):
        self.assertEqual([], pgtap_digest.digest([
            "psql:/x/23_storage_purge.test.sql:7: ERROR:  permission denied for owner@example.test",
            "psql:/x/23_storage_purge.test.sql:7: ERROR:  a@b.c: text",
        ]))


class FakeStorage:
    """Storage's listing as the sweeps see it: one level, folders with no id, sorted, paged."""

    def __init__(self, paths):
        self.objects = set(paths)

    def list(self, token, prefix, offset, key=None):
        entries = {}
        for path in self.objects:
            if path.startswith(prefix + "/"):
                head, _, rest = path[len(prefix) + 1:].partition("/")
                entries[head] = None if rest else "id"
        names = sorted(entries)
        return [{"name": n, "id": entries[n]} for n in names[offset:offset + api_races.PAGE]]

    def delete(self, token, paths, key=None):
        self.objects -= set(paths)


class SweepTest(unittest.TestCase):

    def original(self):
        return {f"u/0-folder-{i}/x{i}.jpg" for i in range(3)} | {f"u/p{i:03}.jpg" for i in range(150)}

    def test_the_old_sweep_leaves_the_original_finding(self):
        storage = FakeStorage(self.original())
        api_races.old_sweep(storage, None, "u")
        # The first page holds the 3 folders and 97 photos: 97 < 100 ends it, 53 photos and the
        # 3 objects in sub-folders stay.
        self.assertEqual(56, len(storage.objects))

    def test_the_new_sweep_leaves_nothing(self):
        storage = FakeStorage(self.original() | {"u/a/b/c/d.jpg"})
        self.assertTrue(api_races.new_sweep(storage, None, "u"))
        self.assertEqual(set(), storage.objects)

    def test_storage_errors_are_reduced_to_safe_words(self):
        self.assertEqual("403 Unauthorized", api_races.storage_error(b'{"statusCode":"403","error":"Unauthorized","message":"secret path"}'))
        self.assertEqual("other", api_races.storage_error(b'{"statusCode":"403","error":"<x@y>"}'))
        self.assertEqual("unreadable", api_races.storage_error(b"<html>"))


class FakeAdmin:
    """The settings table as clean() sees it; an update to false can be made not to come back."""

    def __init__(self, table=True, sticky_off=False, rows=1, on=None):
        self.table, self.sticky_off, self.rows, self.guard, self.statements = table, sticky_off, rows, True, []
        self.on = rows if on is None else on

    def run(self, sql, seconds=15, errors=()):
        self.statements.append(sql)
        if sql.startswith("select to_regclass"):
            return ["t" if self.table else "f"]
        if sql.startswith("select count(*)"):
            return [f"{self.on if self.guard else 0} {self.rows}"]
        if "update" in sql:
            assert "where id = true" in sql, "a singleton update needs its WHERE (pg-safeupdate)"
            if "delete_guard_enabled = false" in sql:
                self.guard = False
            elif "delete_guard_enabled = true" in sql and not self.sticky_off:
                self.guard = True
        return []


class CleanGuardTest(unittest.TestCase):

    def clean(self, admin, sweep=None, require_guard=True):
        users = mock.Mock(ids=["u"])
        with mock.patch.object(api_races, "new_sweep", side_effect=sweep), \
                mock.patch.object(api_races.harness, "cleanup", return_value=0), \
                mock.patch.object(api_races, "stored_files", return_value=(0, 0)):
            return api_races.clean(mock.Mock(secret="k"), admin, "p", users, require_guard)

    def test_the_guard_is_on_again_after_the_cleanup(self):
        admin = FakeAdmin()
        self.assertEqual(0, self.clean(admin))
        self.assertTrue(admin.guard)

    def test_the_guard_is_on_again_when_the_sweep_fails(self):
        admin = FakeAdmin()
        self.assertEqual(-1, self.clean(admin, sweep=HarnessError("sweep")))
        self.assertTrue(admin.guard)

    def test_a_guard_left_off_or_not_one_row_fails_the_cleanup(self):
        self.assertEqual(-1, self.clean(FakeAdmin(sticky_off=True)))
        self.assertEqual(-1, self.clean(FakeAdmin(rows=2)))
        self.assertEqual(-1, self.clean(FakeAdmin(rows=2, on=1)))
        self.assertEqual(-1, self.clean(FakeAdmin(rows=0)))

    def test_a_missing_table_is_allowed_before_the_migrations_only(self):
        self.assertEqual(0, self.clean(FakeAdmin(table=False), require_guard=False))
        self.assertEqual(-1, self.clean(FakeAdmin(table=False), require_guard=True))


class FakeAnonApi:
    """The Storage API as the anon phase sees it: the owner's session works, and what a request
    without one gets can be set per call (status, body), each leak switched on."""

    def __init__(self, get=(400, b""), lst=(200, b"[]"), delete=(200, b"[]"), deletes=False, owner_ok=True):
        self.get, self.lst, self.delete, self.deletes, self.owner_ok = get, lst, delete, deletes, owner_ok
        self.secret, self.stored, self.calls = "k", {}, []

    def user(self, users):
        return "u", "t"

    def upload(self, token, path):
        self.stored[path] = api_races.JPEG
        return 200

    def request(self, method, path, body=None, token=None, key=None, headers=None):
        self.calls.append((method, token, key))
        name = next(iter(self.stored), None)
        owner = token == "t" and self.owner_ok
        if method == "GET":
            if key == self.secret or owner:
                return (200, self.stored[name]) if name else (400, b"")
            return self.get if self.get[0] != 200 or not name else (200, self.stored[name])
        if method == "POST":
            if owner:
                return 200, json.dumps([{"name": name.rsplit("/", 1)[1]}]).encode()
            return self.lst
        if self.deletes:
            self.stored.clear()
        return self.delete


class AnonTest(unittest.TestCase):

    def run_anon(self, api):
        results = []
        admin = mock.Mock(run=lambda sql, **_: [str(len(api.stored))])
        api_races.anon(api, admin, mock.Mock(), lambda name, ok: results.append(bool(ok)))
        return results

    def test_no_session_means_no_access(self):
        api = FakeAnonApi()
        self.assertEqual([True, True, True], self.run_anon(api))
        # Only the owner's positive controls carry a session; only the byte check uses the secret key.
        self.assertEqual({None, "t"}, {token for _, token, _ in api.calls})
        self.assertEqual([("GET", None, "k")], [c for c in api.calls if c[2] is not None])
        for denial in ((401, b""), (403, b""), (404, b"")):
            self.assertEqual([True, True, True], self.run_anon(FakeAnonApi(get=denial, lst=denial, delete=denial)))

    def test_each_leak_fails_its_own_check(self):
        self.assertEqual([False, True, True], self.run_anon(FakeAnonApi(get=(200, b""))))
        self.assertEqual([True, False, True], self.run_anon(FakeAnonApi(lst=(200, b'[{"name": "x.jpg"}]'))))
        self.assertEqual([True, True, False], self.run_anon(FakeAnonApi(deletes=True)))
        self.assertEqual([True, True, False], self.run_anon(FakeAnonApi(delete=(200, b'[{"name": "x"}]'))))

    def test_an_unexpected_status_is_not_a_denial(self):
        for odd in ((302, b""), (500, b""), (502, b""), (200, b"not json")):
            self.assertEqual([False, False, False],
                             self.run_anon(FakeAnonApi(get=odd, lst=odd, delete=odd)))

    def test_a_failed_positive_control_fails_the_check(self):
        self.assertEqual([False, False, True], self.run_anon(FakeAnonApi(owner_ok=False)))


class CompareTest(unittest.TestCase):
    LOCAL = {"version": ("84", "compare"), "columns": ("a, b", "compare"), "ext": ("pg_net 0.19", "compare"),
             "types": ("text", "ok")}

    def test_equal_compare_rows_pass_and_ok_rows_are_not_compared(self):
        hosted = dict(self.LOCAL, types=("other", "ok"))
        lines, ok = g2_compare.compare(self.LOCAL, hosted, {})
        self.assertTrue(ok)
        self.assertEqual(["PASS: 3 compare rows equal, 4 local rows, 4 hosted rows"], lines)

    def test_a_difference_a_missing_row_or_a_stop_fails_unless_allowed(self):
        hosted = dict(self.LOCAL, ext=("pg_net 0.20", "compare"))
        self.assertFalse(g2_compare.compare(self.LOCAL, hosted, {})[1])
        pair = {"ext": ("pg_net 0.20", "pg_net 0.19")}
        lines, ok = g2_compare.compare(self.LOCAL, hosted, pair)
        self.assertTrue(ok)
        self.assertIn("ALLOWED value: ext", lines)
        # The entry covers that exact pair only: any other value of the same check still fails.
        other = dict(self.LOCAL, ext=("pg_net 0.18", "compare"))
        self.assertIn("DIFF value: ext", g2_compare.compare(other, hosted, pair)[0])
        missing = {k: v for k, v in self.LOCAL.items() if k != "columns"}
        self.assertIn("DIFF local only: columns", g2_compare.compare(self.LOCAL, missing, pair)[0])
        stopped = dict(self.LOCAL, types=("int", "STOP"))
        self.assertFalse(g2_compare.compare(self.LOCAL, dict(hosted, types=("int", "STOP")), pair)[1])
        self.assertFalse(g2_compare.compare(self.LOCAL, stopped, {"types": ("int", "text")})[1])
        # An allowed pair never covers a STOP or a changed verdict kind.
        self.assertFalse(g2_compare.compare(self.LOCAL, dict(self.LOCAL, version=("84", "ok")),
                                            {"version": ("84", "84")})[1])

    def test_a_row_on_one_side_only_fails_whatever_its_verdict(self):
        for name in ("types", "columns"):
            fewer = {k: v for k, v in self.LOCAL.items() if k != name}
            lines, ok = g2_compare.compare(fewer, self.LOCAL, {})
            self.assertFalse(ok)
            self.assertIn(f"DIFF hosted only: {name}", lines)
            lines, ok = g2_compare.compare(self.LOCAL, fewer, {})
            self.assertFalse(ok)
            self.assertIn(f"DIFF local only: {name}", lines)

    def test_the_files_must_be_check_results_and_reasons_are_required(self):
        with tempfile.TemporaryDirectory() as d:
            good, bad, allow = (os.path.join(d, n) for n in ("g.csv", "b.csv", "a.csv"))
            with open(good, "w", encoding="utf-8") as f:
                f.write('n,check,value,verdict\n1.1,version,84,compare\n')
            with open(bad, "w", encoding="utf-8") as f:
                f.write('a,b\n1,2\n')
            with open(allow, "w", encoding="utf-8") as f:
                f.write('check,hosted,local,reason\nversion,84,85,\n')
            out = io.StringIO()
            with redirect_stdout(out):
                self.assertEqual(2, g2_compare.main(["x", good, bad, allow]))
                self.assertEqual(2, g2_compare.main(["x", good, good, allow]))
            with open(allow, "w", encoding="utf-8") as f:
                f.write('# none\ncheck,hosted,local,reason\n')
            with redirect_stdout(out):
                self.assertEqual(0, g2_compare.main(["x", good, good, allow]))


class VersioningTest(unittest.TestCase):
    HOSTED = os.path.join(os.path.dirname(os.path.abspath(__file__)), "hosted", "g2b-2026-12-18.csv")

    def test_hosted_state_passes_and_each_changed_field_fails(self):
        hosted = g2_compare.read(self.HOSTED)
        self.assertTrue(g2_compare.versioning(hosted, hosted)[1])
        changes = {
            "photo buckets versioning_status": ("gift-photos=ENABLED, profile-avatars=DISABLED", "STOP"),
            "photo buckets with a lifecycle configuration": ("1", "STOP"),
            "photo objects: delete markers / archived / versioned": ("0 / 1 / 0", "STOP"),
            "photo buckets present": ("1", "STOP"),
            "photo buckets public / size limit / mime types": ("gift-photos=true/2097152/[]", "compare"),
            "storage.buckets versioning/lifecycle columns": ("versioning_status", "compare"),
        }
        for name, row in changes.items():
            lines, ok = g2_compare.versioning(dict(hosted, **{name: row}), hosted)
            self.assertFalse(ok, name)
            self.assertIn(f"DIFF versioning: {name}", lines)
        # A right value under a wrong verdict, or a missing row, is not accepted either.
        bad = dict(hosted, **{"photo buckets with a lifecycle configuration": ("0", "compare")})
        self.assertFalse(g2_compare.versioning(bad, hosted)[1])
        missing = {k: v for k, v in hosted.items() if k != "photo buckets versioning_status"}
        self.assertFalse(g2_compare.versioning(missing, hosted)[1])


class PurgeLoopStepTest(unittest.TestCase):

    def test_every_loop_names_its_statements_after_its_phase(self):
        seen = []
        api = mock.Mock(purge=mock.Mock(return_value=(200, {})))
        counts = iter([1, 0])
        admin = mock.Mock(run=lambda sql, **_: [str(next(counts))] if "count" in sql else [])
        step = lambda step_id, call: (seen.append(step_id), call())[1]  # noqa: E731
        api_races.purge_until_empty(api, admin, "t", "u", step=step, label="E")
        self.assertEqual(["E-Q", "E-U", "E-Q"], seen)
        self.assertTrue(set(seen) <= api_races.STEPS and "E-R" in api_races.STEPS)


class TimeoutObserverTest(unittest.TestCase):
    EVIDENCE = r"^EVIDENCE [ -~]{1,240}$"

    def test_the_row_is_reduced_to_fixed_words_and_counts(self):
        parts = harness.classify("active|Lock|transactionid|authenticator,supabase_storage_admin|"
                                 "transactionid:ShareLock:false:1,relation:RowExclusiveLock:true:7|succeeded:1,running:1")
        self.assertEqual(("state active; wait Lock/transactionid; blockers 2 (authenticator 1 supabase_storage_admin 1)",
                          "locks transactionid:ShareLock:waiting:1 relation:RowExclusiveLock:granted:7",
                          "cron jobs started in 60 s succeeded:1 running:1"), parts)
        self.assertEqual(("state gone; wait none/none; blockers 0", "locks none", "cron jobs started in 60 s none"),
                         harness.classify("gone|none|none|||"))

    def test_unknown_words_become_other_and_a_bad_shape_is_refused(self):
        parts = harness.classify("select secret|x@y.example|/tmp/u/p.jpg|alice@example.com|"
                                 "Weird:Mode:true:3|leaked:2")
        self.assertEqual(("state other; wait other/other; blockers 1 (other 1)", "locks other:other:granted:3",
                          "cron jobs started in 60 s other:2"), parts)
        self.assertIsNone(harness.classify("active|Lock"))
        self.assertIsNone(harness.classify("active|Lock|tuple||relation:RowShareLock:true:many|"))
        long = ",".join(f"relation:ShareUpdateExclusiveLock:true:{i}" for i in range(8))
        self.assertLessEqual(len(harness.classify(f"idle|none|none||{long}|")[1]), 200)

    def test_the_observer_is_bounded_and_any_failure_is_unavailable(self):
        row = "active|Lock|tuple|||"
        with mock.patch.object(harness.subprocess, "run", return_value=mock.Mock(returncode=0, stdout=row + "\n")) as run:
            self.assertEqual("state active; wait Lock/tuple; blockers 0", harness.observe("p", 4242)[0])
        self.assertLessEqual(run.call_args.kwargs["timeout"], 4)
        failures = [subprocess.TimeoutExpired("docker", 4), OSError("no docker")]
        for failure in failures:
            with mock.patch.object(harness.subprocess, "run", side_effect=failure):
                self.assertEqual(("unavailable",), harness.observe("p", 4242))
        with mock.patch.object(harness.subprocess, "run", return_value=mock.Mock(returncode=1, stdout="")):
            self.assertEqual(("unavailable",), harness.observe("p", 4242))
        with mock.patch.object(harness.subprocess, "run") as run:
            self.assertEqual(("unavailable",), harness.observe("p", "4242; select 1"))
            run.assert_not_called()

    def test_a_timeout_prints_only_safe_evidence_and_raises_its_own_error(self):
        admin = mock.Mock(timed_out=True, markers_seen=1, pid=4242)
        error = HarnessError("a statement did not finish in time")
        for observed in ({"return_value": ("state active; wait Lock/tuple; blockers 1 (authenticator 1)",)},
                         {"side_effect": RuntimeError("observer broke")}):
            out = io.StringIO()
            with mock.patch.object(harness, "observe", **observed), redirect_stdout(out), \
                    self.assertRaises(HarnessError) as raised:
                api_races.timed("p", admin, "D-U", mock.Mock(side_effect=error))
            self.assertIs(error, raised.exception)
            lines = out.getvalue().splitlines()
            self.assertIn("EVIDENCE timeout D-U: markers seen 1 of 2", lines)
            self.assertTrue(lines[-1].startswith("EVIDENCE step D-U "))
            self.assertTrue(all(re.match(self.EVIDENCE, line) for line in lines))
            self.assertNotIn("4242", out.getvalue())
        self.assertIn("EVIDENCE timeout D-U: unavailable", lines)

    def test_other_errors_and_success_observe_nothing(self):
        out = io.StringIO()
        with mock.patch.object(harness, "observe") as observe, redirect_stdout(out):
            self.assertEqual(3, api_races.timed("p", mock.Mock(timed_out=False), "D-Q", lambda: 3))
            with self.assertRaises(HarnessError):
                api_races.timed("p", mock.Mock(timed_out=False), "D-R", mock.Mock(side_effect=HarnessError("x")))
            with self.assertRaises(ValueError):
                api_races.timed("p", mock.Mock(), "other", lambda: 0)
        observe.assert_not_called()
        self.assertEqual(2, out.getvalue().count("EVIDENCE step "))


if __name__ == "__main__":
    unittest.main()
