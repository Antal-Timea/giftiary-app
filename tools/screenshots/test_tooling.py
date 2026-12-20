"""Static tests of the store screenshot tooling: no stack, emulator or network is started.

    python -I -m unittest discover -s tools/screenshots -p "test_*.py"
"""
import datetime
import hashlib
import http.server
import io
import json
import os
import re
import socket
import subprocess
import tempfile
import threading
import time
import tomllib
import unittest
import zipfile
from unittest import mock

from PIL import Image, ImageDraw

import build
import compose
import device
import fixture
import hostwatch
import photos
import safety
import seed
import stack

MIGRATIONS = os.path.join(stack.REPO, "supabase", "migrations")

# The tests reach no network, even if a guard under test is broken: only loopback test servers and a
# closed loopback port may be connected to, and no other name is resolved.
LOOPBACK_PORTS = {9}
_real_connect, _real_getaddrinfo = socket.socket.connect, socket.getaddrinfo


def _guarded_connect(sock, address):
    if not (isinstance(address, tuple) and address[0] == "127.0.0.1" and address[1] in LOOPBACK_PORTS):
        raise AssertionError(f"the tests tried to connect to {address!r}")
    return _real_connect(sock, address)


def _guarded_getaddrinfo(host, *args, **kwargs):
    if host != "127.0.0.1":
        raise AssertionError(f"the tests tried to resolve {host!r}")
    return _real_getaddrinfo(host, *args, **kwargs)


def setUpModule():
    socket.socket.connect = _guarded_connect
    socket.getaddrinfo = _guarded_getaddrinfo


def tearDownModule():
    socket.socket.connect = _real_connect
    socket.getaddrinfo = _real_getaddrinfo


def git(cwd, *args):
    subprocess.run(["git", "-C", cwd, *args], check=True, capture_output=True)


class SafetyTest(unittest.TestCase):
    def test_the_tests_own_network_guard_is_on(self):
        with self.assertRaises(AssertionError):
            socket.getaddrinfo("example.com", 443)
        with self.assertRaises(AssertionError):
            socket.create_connection(("127.0.0.1", 54321), timeout=1)

    def test_only_the_isolated_local_api_is_accepted(self):
        self.assertEqual(safety.require_local_api("http://127.0.0.1:55621"), "http://127.0.0.1:55621")
        for url in ("http://127.0.0.1:54321", "https://abcdefgh.supabase.co", "http://10.0.2.2:55621", "http://localhost:55621",
                    "http://127.0.0.1:55621/", "http://evil.example:55621", "", None):
            with self.assertRaises(SystemExit, msg=url):
                safety.require_local_api(url)

    def test_requests_to_anything_else_are_refused_before_sending(self):
        # Every way a request could leave is patched to fail the test, so even a broken guard sends nothing.
        with mock.patch.object(seed, "_opener", side_effect=AssertionError("sent")), \
                mock.patch("urllib.request.urlopen", side_effect=AssertionError("sent")), \
                mock.patch("http.client.HTTPConnection.connect", side_effect=AssertionError("sent")), \
                mock.patch("http.client.HTTPSConnection.connect", side_effect=AssertionError("sent")):
            for url in ("https://abcdefgh.supabase.co/rest/v1/people", "http://127.0.0.1:54321/auth/v1/admin/users",
                        "https://example.com/workshop"):
                with self.assertRaises(SystemExit, msg=url):
                    seed.http("GET", url, "key")

    def test_request_urls_must_be_the_exact_origin_and_an_api_path(self):
        safety.require_local_url("http://127.0.0.1:55621/rest/v1/people")
        for url in ("http://user:pw@127.0.0.1:55621/rest/v1/people", "http://127.0.0.1:55621@evil.example/rest/v1/x",
                    "http://127.0.0.1.evil.example:55621/rest/v1/x", "http://127.0.0.1:55621/rest/v1/../../admin",
                    "http://127.0.0.1:55621/", "http://127.0.0.1:55621/other/v1/x", "http://0x7f000001:55621/rest/v1/x",
                    "http://127.0.0.1:055621/rest/v1/x", "https://127.0.0.1:55621/rest/v1/x",
                    "http://127.0.0.1:55621\\@evil.example/rest/v1/x", "http://127.0.0.1:55621/rest/v1/x#frag",
                    "http://[::1]:55621/rest/v1/x", "http://127.0.0.1:99999/rest/v1/x",
                    "http://127.0.0.1:55621/rest/v1/x\\..\\..\\admin"):
            with self.assertRaises(SystemExit, msg=url):
                safety.require_local_url(url)

    def test_destructive_steps_need_the_opt_in(self):
        with self.assertRaises(SystemExit):
            safety.require_opt_in([])
        with self.assertRaises(SystemExit):
            stack.reset([])
        with self.assertRaises(SystemExit):
            stack.stop(["--force"])
        safety.require_opt_in(["--disposable"])

    def test_stack_status_must_be_the_isolated_database(self):
        good = {"API_URL": "http://127.0.0.1:55621", "DB_URL": "postgresql://postgres:postgres@127.0.0.1:55622/postgres"}
        safety.require_stack_status(good)
        for change in ({"DB_URL": "postgresql://postgres:postgres@127.0.0.1:54322/postgres"},
                       {"DB_URL": "postgresql://u:p@db.abcdefgh.supabase.co:5432/postgres"},
                       {"API_URL": "http://127.0.0.1:54321"}):
            with self.assertRaises(SystemExit, msg=change):
                safety.require_stack_status({**good, **change})

    def test_docker_must_be_this_machines_daemon(self):
        with tempfile.TemporaryDirectory() as config:
            def context(name, host):
                folder = os.path.join(config, "contexts", "meta", hashlib.sha256(name.encode()).hexdigest())
                os.makedirs(folder, exist_ok=True)
                with open(os.path.join(folder, "meta.json"), "w", encoding="utf-8") as f:
                    json.dump({"Name": name, "Endpoints": {"docker": {"Host": host}}}, f)
            context("desktop-linux", "npipe:////./pipe/dockerDesktopLinuxEngine")
            context("colima", "unix:///Users/someone/.colima/default/docker.sock")
            context("remote", "tcp://192.0.2.10:2376")
            context("tunnel", "ssh://user@192.0.2.10")
            accepted = [{}, {"DOCKER_HOST": "npipe:////./pipe/docker_engine"}, {"DOCKER_HOST": "unix:///var/run/docker.sock"},
                        {"DOCKER_CONTEXT": "default"}, {"DOCKER_CONTEXT": "desktop-linux"}, {"DOCKER_CONTEXT": "colima"}]
            context("remote-pipe", "npipe:////buildserver/pipe/docker_engine")
            refused = [{"DOCKER_HOST": "tcp://192.0.2.10:2376"}, {"DOCKER_HOST": "ssh://user@192.0.2.10"},
                       {"DOCKER_HOST": "npipe:////buildserver/pipe/docker_engine"}, {"DOCKER_CONTEXT": "remote-pipe"},
                       {"DOCKER_HOST": "unix://buildserver/var/run/docker.sock"}, {"DOCKER_HOST": "docker.sock"},
                       {"DOCKER_HOST": "tcp://127.0.0.1:2375"}, {"DOCKER_CONTEXT": "remote"}, {"DOCKER_CONTEXT": "tunnel"},
                       {"DOCKER_CONTEXT": "unknown"}]
            for env in accepted:
                safety.require_local_docker({"DOCKER_CONFIG": config, **env})
            for env in refused:
                with self.assertRaises(SystemExit, msg=env):
                    safety.require_local_docker({"DOCKER_CONFIG": config, **env})
            with open(os.path.join(config, "config.json"), "w", encoding="utf-8") as f:
                json.dump({"currentContext": "remote"}, f)
            with self.assertRaises(SystemExit):
                safety.require_local_docker({"DOCKER_CONFIG": config})
            with open(os.path.join(config, "config.json"), "w", encoding="utf-8") as f:
                f.write("{not json")
            with self.assertRaises(SystemExit):
                safety.require_local_docker({"DOCKER_CONFIG": config})

    def test_docker_endpoints_must_be_a_local_pipe_or_an_absolute_socket_path(self):
        local = ("npipe:////./pipe/docker_engine", "npipe:////./pipe/dockerDesktopLinuxEngine",
                 "unix:///var/run/docker.sock", "unix:///Users/someone/.colima/default/docker.sock",
                 "unix:///run/user/1000/docker.sock")
        not_local = ("npipe:////server/pipe/docker_engine", "npipe://server/pipe/docker_engine",
                     "npipe:///./pipe/docker_engine", "npipe:////./pipe/", "npipe:////./pipe/a/b", "npipe:////./other/x",
                     "npipe:////./pipe/docker_engine?x=1", "unix://host/var/run/docker.sock", "unix://var/run/docker.sock",
                     "unix:////var/run/docker.sock", "unix:///", "unix:///var/run/", "unix:///var/run/docker.sock?x=1",
                     "unix:///var/run/docker.sock#x", "unix:///var/../tmp/docker.sock", "unix:///var/./docker.sock",
                     "unix:///var/run/docker sock", "tcp://127.0.0.1:2375", "ssh://user@192.0.2.10", "/var/run/docker.sock",
                     "docker.sock", "", None, "NPIPE:////./pipe/docker_engine")
        for endpoint in local:
            self.assertTrue(safety.is_local_docker_endpoint(endpoint), endpoint)
        for endpoint in not_local:
            self.assertFalse(safety.is_local_docker_endpoint(endpoint), endpoint)

    def test_docker_host_and_context_together_are_ambiguous(self):
        with tempfile.TemporaryDirectory() as config:
            for context in ("default", "desktop-linux"):
                with self.assertRaises(SystemExit, msg=context):
                    safety.require_local_docker({"DOCKER_CONFIG": config, "DOCKER_HOST": "npipe:////./pipe/docker_engine",
                                                 "DOCKER_CONTEXT": context})
            for name in ("one", "two"):
                folder = os.path.join(config, "contexts", "meta", name)
                os.makedirs(folder)
                with open(os.path.join(folder, "meta.json"), "w", encoding="utf-8") as f:
                    json.dump({"Name": "twice", "Endpoints": {"docker": {"Host": "npipe:////./pipe/docker_engine"}}}, f)
            with self.assertRaises(SystemExit):
                safety.require_local_docker({"DOCKER_CONFIG": config, "DOCKER_CONTEXT": "twice"})

    def test_adb_must_use_this_machines_server(self):
        safety.require_local_adb({})
        for env in ({"ADB_SERVER_SOCKET": "tcp:192.0.2.10:5037"}, {"ANDROID_ADB_SERVER_ADDRESS": "192.0.2.10"},
                    {"ANDROID_ADB_SERVER_PORT": "5038"}):
            with self.assertRaises(SystemExit, msg=env):
                safety.require_local_adb(env)

    def test_only_a_dedicated_avd_is_driven(self):
        safety.require_disposable_emulator("emulator-5560", "GiftiaryStoreShots_Pixel7")
        for serial, avd in (("emulator-5554", "Pixel_7_API_36"), ("R58M12345", "GiftiaryStoreShots"),
                            ("emulator-5556", ""), ("emulator-5556", "Giftiary_Shots_Pixel7")):
            with self.assertRaises(SystemExit, msg=(serial, avd)):
                safety.require_disposable_emulator(serial, avd)


class TempRepoCase(unittest.TestCase):
    """A real temporary repository with a linked worktree."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.main = os.path.join(self.tmp.name, "main")
        os.makedirs(os.path.join(self.main, "giftiary-android", "app", "src", "main"))
        with open(os.path.join(self.main, "giftiary-android", "app", "src", "main", "keep.txt"), "w") as f:
            f.write("x")
        git(self.main, "init", "-q")
        git(self.main, "-c", "user.email=t@example.com", "-c", "user.name=t", "add", ".")
        git(self.main, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-qm", "init")
        self.linked = os.path.join(self.tmp.name, "linked")
        git(self.main, "worktree", "add", "-q", self.linked)

    def tearDown(self):
        self.tmp.cleanup()


class WorktreeTest(TempRepoCase):
    def test_a_clean_linked_worktree_is_accepted(self):
        self.assertEqual(safety.require_disposable_worktree(self.linked, self.main), os.path.abspath(self.linked))

    def test_the_primary_checkout_is_refused(self):
        with self.assertRaises(SystemExit):
            safety.require_disposable_worktree(self.main, self.main)

    def test_local_properties_debug_overlay_or_changes_are_refused(self):
        for relative in ("giftiary-android/local.properties", "giftiary-android/app/src/debug/x.xml"):
            path = os.path.join(self.linked, *relative.split("/"))
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w") as f:
                f.write("x")
            with self.assertRaises(SystemExit, msg=relative):
                safety.require_disposable_worktree(self.linked, self.main)
            os.remove(path)

    def test_a_worktree_of_another_repository_is_refused(self):
        with self.assertRaises(SystemExit):
            safety.require_disposable_worktree(self.linked, stack.REPO)


class StackConfigTest(unittest.TestCase):
    def setUp(self):
        with open(os.path.join(stack.SOURCE, "config.toml"), encoding="utf-8") as f:
            self.original = f.read()
        self.config = tomllib.loads(stack.isolated_config(self.original))

    def test_own_project_id_and_ports(self):
        self.assertEqual(self.config["project_id"], safety.PROJECT_ID)
        self.assertEqual(self.config["api"]["port"], safety.API_PORT)
        self.assertEqual(self.config["db"]["port"], safety.DB_PORT)
        rewritten = stack.isolated_config(self.original)
        for port in re.findall(r"(?m)^(?:port|shadow_port|inspector_port) = (\d+)$", rewritten):
            self.assertIn(int(port), safety.PORTS.values())
        self.assertNotRegex(rewritten, r"(?m)^[a-z_]*port = (543\d\d|8083)$")

    def test_unused_services_and_seed_file_are_off_and_the_rest_unchanged(self):
        for section in ("studio", "analytics", "edge_runtime", "realtime"):
            self.assertFalse(self.config[section]["enabled"], section)
        self.assertFalse(self.config["db"]["seed"]["enabled"])
        for section in ("api", "storage", "auth"):
            self.assertTrue(self.config[section]["enabled"], section)
        self.assertEqual(self.config["db"]["migrations"]["enabled"], True)
        original = tomllib.loads(self.original)
        self.assertEqual(self.config["auth"]["site_url"], original["auth"]["site_url"])
        self.assertEqual(self.config["storage"], original["storage"])

    def test_the_repository_config_is_not_modified(self):
        with open(os.path.join(stack.SOURCE, "config.toml"), encoding="utf-8") as f:
            self.assertEqual(f.read(), self.original)
        self.assertEqual(tomllib.loads(self.original)["project_id"], "Giftiary")


def table_columns():
    """Column names per table from the migrations: create table bodies plus `add column`."""
    columns = {}
    for name in sorted(os.listdir(MIGRATIONS)):
        with open(os.path.join(MIGRATIONS, name), encoding="utf-8") as f:
            sql = f.read()
        for table, body in re.findall(r"create table public\.(\w+) \((.*?)\n\);", sql, re.S):
            columns.setdefault(table, set()).update(re.findall(r"(?m)^\s{4}(\w+)\s+(?!key\b)\w", body))
        for table, column in re.findall(r"alter table public\.(\w+)\s+add column (?:if not exists )?(\w+)", sql):
            columns.setdefault(table, set()).add(column)
    return columns


class FixtureTest(unittest.TestCase):
    DAYS = [datetime.date(2026, 12, 11), datetime.date(2027, 2, 8), datetime.date(2028, 2, 8),
            datetime.date(2026, 11, 30), datetime.date(2026, 12, 31), datetime.date(2027, 6, 15)]

    def test_dates_are_relative_valid_and_evergreen(self):
        for today in self.DAYS:
            ops = fixture.plan(today)
            occasions = [p for _, kind, table, p in ops if table == "occasions"]
            self.assertNotIn("CHRISTMAS", {o["type"] for o in occasions})
            for o in occasions:
                nxt = datetime.date(today.year, o["month"], o["day"])
                if nxt < today:
                    nxt = datetime.date(today.year + 1, o["month"], o["day"])
                self.assertLessEqual((nxt - today).days, 60, (today, o))
                self.assertNotEqual((o["month"], o["day"]), (2, 29))
            birthdays = [o for o in occasions if o["type"] == "BIRTHDAY"]
            for o in birthdays:
                self.assertIn((datetime.date(today.year + (o["month"] < today.month), o["month"], o["day"]) - today).days, (21, 22))
            for _, _, table, p in ops:
                if table == "gifts":
                    self.assertLessEqual(datetime.date.fromisoformat(p["given_at"]), today)

    def test_only_fictional_example_identities_and_links(self):
        for email, _ in fixture.ACCOUNTS.values():
            self.assertTrue(email.endswith("@example.com"), email)
        for _, _, _, payload in fixture.plan(self.DAYS[0]):
            for value in payload.values():
                if isinstance(value, str) and "://" in value:
                    self.assertTrue(value.startswith("https://example.com/"), value)

    def test_rows_use_real_columns_and_no_email_invites(self):
        columns = table_columns()
        for account, kind, target, payload in fixture.plan(self.DAYS[0]):
            self.assertIn(account, fixture.ACCOUNTS)
            if kind == "insert":
                fields = set(payload) - {"photo"}
                self.assertLessEqual(fields, columns[target], (target, fields - columns[target]))
                self.assertNotIn("owner_user_id", payload)
                self.assertIn(payload.get("photo"), (None, *fixture.PHOTO_KEYS))
            else:
                self.assertIn(target, ("create_wishlist_invite", "redeem_wishlist_invite", "reserve_wish"))

    def test_rpcs_exist_in_the_migrations(self):
        sql = ""
        for name in os.listdir(MIGRATIONS):
            with open(os.path.join(MIGRATIONS, name), encoding="utf-8") as f:
                sql += f.read()
        for name in ("create_wishlist_invite", "redeem_wishlist_invite", "reserve_wish"):
            self.assertRegex(sql, rf"function public\.{name}\(")

    def test_the_guest_sees_all_three_states_and_tokens_flow_in_order(self):
        ops = fixture.plan(self.DAYS[0])
        for lang in ("hu", "en"):
            lena = fixture.LENA[lang]
            lists = {p["name"]: p["id"] for a, k, t, p in ops if t == "wishlists"}
            alex_list = lists[fixture.TEXT[lang]["alex_list"]]
            wishes = [p["id"] for a, k, t, p in ops if t == "wishes" and p["wishlist_id"] == alex_list]
            reserved = {p["p_wish_id"]: a for a, k, t, p in ops if t == "reserve_wish" and p["p_wish_id"] in wishes}
            self.assertEqual(reserved, {wishes[1]: lena, wishes[2]: "sam"})
            lena_list = lists[fixture.TEXT[lang]["lena_list"]]
            self.assertFalse([p for a, k, t, p in ops if t == "reserve_wish" and p["p_wish_id"] in
                              {q["id"] for _, _, tt, q in ops if tt == "wishes" and q["wishlist_id"] == lena_list}])
        for previous, current in zip(ops, ops[1:]):
            if current[2] == "redeem_wishlist_invite":
                self.assertEqual(previous[2], "create_wishlist_invite")

    def test_both_languages_tell_the_same_story(self):
        self.assertEqual(set(fixture.TEXT["hu"]), set(fixture.TEXT["en"]))
        self.assertEqual(set(fixture.PRICES["hu"]), set(fixture.PRICES["en"]))
        currencies = {p.get("estimated_price_currency_code") for _, _, _, p in fixture.plan(self.DAYS[0])} - {None}
        self.assertEqual(currencies, {"HUF", "EUR"})


class LabelTest(unittest.TestCase):
    def test_every_navigation_label_exists_in_both_languages(self):
        for lang in ("en", "hu"):
            texts = device.strings(lang)
            for key in device.LABELS:
                self.assertTrue(texts.get(key), (lang, key))

    def test_every_screen_has_route_evidence_in_both_languages(self):
        self.assertEqual(set(device.EVIDENCE), set(device.SCREENS))
        self.assertEqual(compose.LOCALES, device.LOCALE_TAG)
        for lang in ("en", "hu"):
            for screen in device.SCREENS:
                texts = device.evidence(screen, device.strings(lang), fixture.TEXT[lang])
                self.assertGreaterEqual(len(texts), 2, screen)
                self.assertTrue(all(t and "%" not in t for t in texts), (lang, screen, texts))
        self.assertIn(fixture.TEXT["en"]["mug"], device.evidence("07-gift", device.strings("en"), fixture.TEXT["en"])[0])

    def test_sensitive_text_is_caught(self):
        flagged = ["someone@gmail.com", "https://giftiary.app/join#AbCdEfGhIjKlMnOpQrSt",
                   "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9", "a1e00000-0000-4000-8000-0000000000a1"]
        for text in flagged:
            self.assertTrue(device.sensitive_text([text]), text)
        for text in ("sam@example.com", "Lena", "12 990 Ft", "Szülinapi kívánságok", "Created 11 Dec · works until 18 Dec"):
            self.assertFalse(device.sensitive_text([text]), text)


def test_pattern():
    """A clearly labelled test pattern standing in for a capture; it is not app UI and never exported."""
    image = Image.new("RGB", (1080, 2400), (200, 200, 200))
    draw = ImageDraw.Draw(image)
    for y in range(0, 2400, 200):
        draw.line((0, y, 1080, y), fill=(120, 120, 120), width=4)
    draw.text((40, 1100), "TEST PATTERN - NOT APP UI", fill=(0, 0, 0))
    return image


class ComposeTest(unittest.TestCase):
    def test_both_layouts_give_valid_store_images(self):
        with tempfile.TemporaryDirectory() as tmp:
            for layout in compose.LAYOUTS:
                image = compose.compose(test_pattern(), "Remember who gave what", layout)
                path = os.path.join(tmp, f"{layout}.png")
                image.save(path, "PNG")
                self.assertEqual(compose.problems(path), [], layout)
                self.assertEqual(image.getpixel((5, 5)), compose.IVORY)

    def test_the_capture_is_only_scaled_never_stretched(self):
        for layout, spec in compose.LAYOUTS.items():
            height = (2400 - spec["crop_bottom"]) * spec["scale"]
            self.assertAlmostEqual(1080 * spec["scale"] / height, 1080 / (2400 - spec["crop_bottom"]), places=6)
            self.assertLessEqual(round(height), compose.HEIGHT - compose.BAND)

    def test_band_is_under_a_fifth_and_headlines_fit(self):
        self.assertLessEqual(compose.BAND / compose.HEIGHT, 0.20)
        face = compose.font()
        for name, texts in compose.TEXT.items():
            for lang, (headline, alt) in texts.items():
                self.assertLessEqual(len(compose.wrap(headline, face)), compose.MAX_LINES, (name, lang))
                self.assertLessEqual(len(alt), compose.ALT_MAX, (name, lang))
        self.assertEqual(set(compose.TEXT), set(device.SCREENS))

    def test_wrong_raw_sizes_and_alpha_outputs_are_rejected(self):
        with self.assertRaises(SystemExit):
            compose.compose(Image.new("RGB", (1080, 1920)), "x")
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "alpha.png")
            Image.new("RGBA", (1080, 1920)).save(path)
            self.assertTrue(compose.problems(path))


class PhotosTest(unittest.TestCase):
    def write(self, folder, manifest, files):
        with open(os.path.join(folder, "photos.json"), "w", encoding="utf-8") as f:
            json.dump(manifest, f)
        for name, image in files.items():
            image.save(os.path.join(folder, name))

    def test_only_owner_approved_known_photos_are_loaded_and_metadata_is_dropped(self):
        with tempfile.TemporaryDirectory() as tmp:
            exif = Image.Exif()
            exif[0x010F] = "SomeCamera"
            image = Image.new("RGB", (800, 600), (10, 120, 110))
            image.save(os.path.join(tmp, "alex.jpg"), exif=exif)
            with open(os.path.join(tmp, "photos.json"), "w", encoding="utf-8") as f:
                json.dump({"approved_for_play": True, "approval": "owner, test", "files": {"alex": "alex.jpg"}}, f)
            loaded = photos.load(tmp)
            with Image.open(io.BytesIO(loaded["alex"])) as out:
                self.assertEqual(out.format, "JPEG")
                self.assertEqual(dict(out.getexif()), {})

    def test_unapproved_unknown_small_or_outside_files_are_refused(self):
        cases = [
            ({"files": {"alex": "a.jpg"}}, {"a.jpg": Image.new("RGB", (800, 800))}),
            ({"approved_for_play": False, "approval": "x", "files": {"alex": "a.jpg"}}, {"a.jpg": Image.new("RGB", (800, 800))}),
            ({"approved_for_play": True, "approval": " ", "files": {"alex": "a.jpg"}}, {"a.jpg": Image.new("RGB", (800, 800))}),
            ({"approved_for_play": True, "approval": "x", "files": {"stranger": "a.jpg"}}, {"a.jpg": Image.new("RGB", (800, 800))}),
            ({"approved_for_play": True, "approval": "x", "files": {"alex": "a.jpg"}}, {"a.jpg": Image.new("RGB", (100, 800))}),
            ({"approved_for_play": True, "approval": "x", "files": {"alex": "../a.jpg"}}, {}),
        ]
        for manifest, files in cases:
            with tempfile.TemporaryDirectory() as tmp:
                folder = os.path.join(tmp, "photos")
                os.makedirs(folder)
                Image.new("RGB", (800, 800)).save(os.path.join(tmp, "a.jpg"))
                self.write(folder, manifest, files)
                with self.assertRaises((SystemExit, FileNotFoundError), msg=manifest):
                    photos.load(folder)


def completed(returncode=0, stdout=b"", text=False):
    out = stdout.decode() if text and isinstance(stdout, bytes) else stdout
    return subprocess.CompletedProcess([], returncode, stdout=out, stderr="" if text else b"")


REAL_RUN = subprocess.run


def no_subprocess(*args, **kwargs):
    """Fails the test if any command but a read-only git query runs."""
    if args and args[0][:1] == ["git"]:
        return REAL_RUN(*args, **kwargs)
    raise AssertionError(f"a command ran: {args[0] if args else kwargs}")


class StackGuardTest(unittest.TestCase):
    """The workdir and the stack's identity are proven before any Supabase CLI or Docker side effect."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        base = os.path.realpath(self.tmp.name)
        self.workdir = os.path.join(base, "stack")
        docker_config = os.path.join(base, "docker-config")
        os.makedirs(docker_config)
        clean = {k: v for k, v in os.environ.items() if k not in ("DOCKER_HOST", "DOCKER_CONTEXT")}
        clean["DOCKER_CONFIG"] = docker_config
        for patch in (mock.patch.object(stack, "HERE", base), mock.patch.object(stack, "WORKDIR", self.workdir),
                      mock.patch.object(stack.shutil, "which", return_value="npx"),
                      mock.patch.dict(os.environ, clean, clear=True)):
            patch.start()
            self.addCleanup(patch.stop)
        with mock.patch("builtins.print"):
            stack.init()
        self.config = os.path.join(self.workdir, "supabase", "config.toml")

    def tearDown(self):
        self.tmp.cleanup()

    def all_commands_refused(self):
        with mock.patch.object(stack.subprocess, "run", side_effect=no_subprocess):
            for call in (stack.status, stack.start, lambda: stack.reset(["--disposable"]), lambda: stack.stop(["--disposable"])):
                with self.assertRaises(SystemExit):
                    call()

    def edit(self, old, new):
        with open(self.config, encoding="utf-8") as f:
            text = f.read()
        self.assertIn(old, text)
        with open(self.config, "w", encoding="utf-8", newline="\n") as f:
            f.write(text.replace(old, new, 1))

    def test_the_prepared_copy_is_accepted(self):
        self.assertEqual(stack.require_isolated_workdir(), self.workdir)

    def test_an_edited_project_id_or_port_is_refused_before_any_command(self):
        for old, new in (('project_id = "giftiary-store-shots"', 'project_id = "Giftiary"'),
                         ("port = 55621", "port = 54321"), ("port = 55622", "port = 54322"),
                         ("shadow_port = 55620", "shadow_port = 54320"),
                         ("during a db reset.\nenabled = false", "during a db reset.\nenabled = true")):
            with self.subTest(old):
                self.edit(old, new)
                self.all_commands_refused()
                self.edit(new, old)

    def test_remote_linkage_or_env_files_are_refused(self):
        for relative in (os.path.join(".temp", "project-ref"), ".env", ".env.local"):
            path = os.path.join(self.workdir, "supabase", relative)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w") as f:
                f.write("abcdefghijklmnopqrst")
            self.all_commands_refused()
            os.remove(path)
        self.edit("[api]", "[remotes.prod]\nproject_id = \"x\"\n\n[api]")
        self.all_commands_refused()

    def test_a_linked_workdir_or_config_is_refused(self):
        elsewhere = os.path.join(os.path.dirname(self.workdir), "elsewhere")
        os.rename(self.workdir, elsewhere)
        try:
            os.symlink(elsewhere, self.workdir, target_is_directory=True)
            can_symlink = True
        except OSError:
            # Without the symlink privilege, a directory junction (no admin needed) stands in.
            if os.name != "nt":
                raise
            REAL_RUN(["cmd", "/c", "mklink", "/J", self.workdir, elsewhere], check=True, capture_output=True)
            can_symlink = False
        self.all_commands_refused()
        if can_symlink:
            os.remove(self.workdir)
        else:
            os.rmdir(self.workdir)
        os.rename(elsewhere, self.workdir)
        self.assertEqual(stack.require_isolated_workdir(), self.workdir)
        if os.name == "nt":
            migrations = os.path.join(self.workdir, "supabase", "migrations")
            os.rename(migrations, elsewhere)
            REAL_RUN(["cmd", "/c", "mklink", "/J", migrations, elsewhere], check=True, capture_output=True)
            self.all_commands_refused()
            os.rmdir(migrations)
            os.rename(elsewhere, migrations)
        if not can_symlink:
            self.skipTest("a symlinked config file needs the symlink privilege; the junction case passed")
        os.rename(self.config, self.config + ".real")
        os.symlink(self.config + ".real", self.config)
        self.all_commands_refused()

    def test_stop_without_a_prepared_workdir_is_refused_before_any_command(self):
        import shutil
        shutil.rmtree(self.workdir)
        self.all_commands_refused()

    def fake(self, status_code=0, owners="giftiary-store-shots\n"):
        calls = []

        def run(args, **kwargs):
            calls.append(args)
            self.assertNotIn("shell", kwargs)
            if args[0] == "docker":
                return completed(0, owners, text=True)
            self.assertEqual(args[-2:], ["--workdir", self.workdir])
            if "status" in args:
                env = 'API_URL="http://127.0.0.1:55621"\nDB_URL="postgresql://postgres:postgres@127.0.0.1:55622/postgres"\n' \
                      'PUBLISHABLE_KEY="local-publishable"\nSECRET_KEY="local-secret"\n'
                return completed(status_code, env, text=True)
            return completed(0, "", text=True)
        return run, calls

    def test_status_needs_a_successful_status_and_the_project_label(self):
        run, _ = self.fake()
        with mock.patch.object(stack.subprocess, "run", side_effect=run):
            self.assertEqual(stack.status()["url"], safety.LOCAL_API)
        for status_code, owners in ((1, "giftiary-store-shots\n"), (0, "Giftiary\n"), (0, ""),
                                    (0, "giftiary-store-shots\n\n")):
            run, _ = self.fake(status_code, owners)
            with mock.patch.object(stack.subprocess, "run", side_effect=run):
                with self.assertRaises(SystemExit, msg=(status_code, owners)):
                    stack.status()

    def test_start_refuses_ports_held_by_another_project_before_starting(self):
        run, calls = self.fake(owners="Giftiary\n")
        with mock.patch.object(stack.subprocess, "run", side_effect=run):
            with self.assertRaises(SystemExit):
                stack.start()
        self.assertFalse([c for c in calls if c[0] != "docker"])

    def test_stop_names_the_isolated_project_and_reset_checks_identity_first(self):
        run, calls = self.fake(owners="")
        with mock.patch.object(stack.subprocess, "run", side_effect=run), mock.patch("builtins.print"):
            stack.stop(["--disposable"])
            with self.assertRaises(SystemExit):
                stack.reset(["--disposable"])
        cli = [c for c in calls if c[0] != "docker"]
        self.assertIn("--project-id", cli[0])
        self.assertEqual(cli[0][cli[0].index("--project-id") + 1], safety.PROJECT_ID)
        self.assertFalse([c for c in cli if "reset" in c])
        run, calls = self.fake(owners="Giftiary\n")
        with mock.patch.object(stack.subprocess, "run", side_effect=run):
            with self.assertRaises(SystemExit):
                stack.stop(["--disposable"])
        self.assertFalse([c for c in calls if c[0] != "docker"])

    def test_a_non_local_docker_endpoint_is_refused_before_any_command(self):
        for env in ({"DOCKER_HOST": "tcp://192.0.2.10:2376"}, {"DOCKER_HOST": "ssh://user@192.0.2.10"}):
            with self.subTest(env), mock.patch.dict(os.environ, env):
                self.all_commands_refused()

    def test_supabase_environment_overrides_are_not_passed_on(self):
        run, _ = self.fake()
        seen = {}

        def capture_env(args, **kwargs):
            if args[0] != "docker":
                seen.update(kwargs["env"])
            return run(args, **kwargs)
        with mock.patch.dict(os.environ, {"SUPABASE_DB_PORT": "54322", "SUPABASE_PROJECT_ID": "Giftiary"}), \
                mock.patch.object(stack.subprocess, "run", side_effect=capture_env):
            stack.status()
        self.assertFalse([k for k in seen if k.upper().startswith("SUPABASE_")])


class _Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        if self.path.startswith("/rest/v1/redirect"):
            self.send_response(302)
            # A closed loopback port: even if a redirect were followed, nothing would leave this machine.
            self.send_header("Location", "http://127.0.0.1:9/rest/v1/x")
            self.end_headers()
        elif self.path.startswith("/rest/v1/error"):
            body = json.dumps({"code": "42501", "message": "token eyJhbGciOiJIUzI1NiJ9.secret for lena.hu@example.com"})
            self.send_response(403)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(body.encode())
        else:
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"ok": true}')


class HttpTest(unittest.TestCase):
    """seed.http against a loopback test server standing in for the stack: nothing leaves this machine."""

    def setUp(self):
        self.server = http.server.HTTPServer(("127.0.0.1", 0), _Handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        port = self.server.server_address[1]
        LOOPBACK_PORTS.add(port)
        self.addCleanup(LOOPBACK_PORTS.discard, port)
        self.base = f"http://127.0.0.1:{port}"
        patch = mock.patch.object(safety, "API_PORT", port)
        patch.start()
        self.addCleanup(patch.stop)

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def test_a_plain_request_works(self):
        self.assertEqual(seed.http("GET", f"{self.base}/rest/v1/people", "k"), {"ok": True})

    def test_redirects_are_never_followed(self):
        with self.assertRaises(SystemExit) as raised:
            seed.http("GET", f"{self.base}/rest/v1/redirect", "k")
        self.assertIn("answered with a redirect", str(raised.exception))

    def test_proxy_settings_are_ignored(self):
        with mock.patch.dict(os.environ, {"HTTP_PROXY": "http://127.0.0.1:9", "http_proxy": "http://127.0.0.1:9",
                                          "NO_PROXY": "", "no_proxy": ""}):
            self.assertEqual(seed.http("GET", f"{self.base}/rest/v1/people", "k"), {"ok": True})

    def test_errors_show_status_and_code_but_no_body(self):
        with self.assertRaises(SystemExit) as raised:
            seed.http("GET", f"{self.base}/rest/v1/error?select=secret_column", "k")
        message = str(raised.exception)
        self.assertIn("403", message)
        self.assertIn("42501", message)
        for leak in ("eyJ", "example.com", "secret"):
            self.assertNotIn(leak, message)

    def test_labels_hide_ids(self):
        self.assertEqual(seed.label("POST", "http://127.0.0.1:55621/storage/v1/object/gift-photos/"
                                            "a1e00000-0000-4000-8000-0000000000a1/b2e00000-0000-4000-8000-0000000000b2.jpg?x=1"),
                         "POST /storage/v1/object/gift-photos/…/…")


def png(size=(1080, 2400)):
    data = io.BytesIO()
    Image.new("RGB", size, (200, 200, 200)).save(data, "PNG")
    return data.getvalue()


DUMP = ('<?xml version="1.0"?><hierarchy rotation="0"><node text="{text}" content-desc="" class="android.widget.TextView" '
        'package="{package}" bounds="[0,0][100,100]" /></hierarchy>')


class FakeAdb:
    """Answers adb like the disposable emulator would; each test changes one answer."""

    RESUMED = ("  topResumedActivity=ActivityRecord{1a2b3c u0 app.giftiary/.MainActivity t12}\n"
               "    mResumedActivity: ActivityRecord{1a2b3c u0 app.giftiary/.MainActivity t12}\n")

    def __init__(self, avd="GiftiaryStoreShots_Pixel7", qemu="1", dump_ok=True, xml=None, screencap=None,
                 screencap_code=0, fail=(), resumed=RESUMED, clear=b"Success\n"):
        self.avd, self.qemu, self.dump_ok, self.screencap, self.screencap_code = avd, qemu, dump_ok, screencap, screencap_code
        self.resumed, self.clear = resumed, clear
        self.xml = DUMP.format(text="Alex", package="app.giftiary") if xml is None else xml
        self.fail, self.calls = fail, []

    def __call__(self, args, **kwargs):
        command = args[3:]
        self.calls.append(command)
        if command[:3] == ["emu", "avd", "name"]:
            return completed(0, f"{self.avd}\r\nOK\r\n".encode())
        if command[:2] == ["shell", "getprop"]:
            return completed(0, (self.qemu + "\n").encode())
        if any(word in command for word in self.fail):
            return completed(1)
        if command[:3] == ["shell", "uiautomator", "dump"]:
            return completed(0, b"UI hierchary dumped to: x" if self.dump_ok else b"ERROR: could not get idle state.")
        if command[:2] == ["exec-out", "cat"]:
            xml = self.xml.pop(0) if isinstance(self.xml, list) and len(self.xml) > 1 else \
                (self.xml[0] if isinstance(self.xml, list) else self.xml)
            return completed(0, xml.encode())
        if command[:2] == ["exec-out", "screencap"]:
            return completed(self.screencap_code, png() if self.screencap is None else self.screencap)
        if command[:3] == ["shell", "dumpsys", "activity"]:
            return completed(0, self.resumed.encode())
        if command[:3] == ["shell", "pm", "clear"]:
            return completed(0, self.clear)
        return completed(0)


class DeviceTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()

    def tearDown(self):
        self.tmp.cleanup()

    def device(self, adb):
        patch = mock.patch.object(device.subprocess, "run", side_effect=adb)
        patch.start()
        self.addCleanup(patch.stop)
        return device.Device("emulator-5560")

    def test_another_avd_or_a_non_emulator_is_refused_before_anything_else(self):
        for adb in (FakeAdb(avd="Pixel_7_API_36"), FakeAdb(qemu="0"), FakeAdb(avd="")):
            with mock.patch.object(device.subprocess, "run", side_effect=adb):
                with self.assertRaises(SystemExit):
                    device.Device("emulator-5560")
            self.assertFalse([c for c in adb.calls if c[:1] != ["emu"] and c[:2] != ["shell", "getprop"]])

    def test_missing_stale_or_empty_dumps_are_errors_not_empty_screens(self):
        for xml in ("", "ERROR: null root node returned by UiTestAutomationBridge.", "<?xml version='1.0'?><hierarchy",
                    "<?xml version='1.0'?><hierarchy rotation='0'></hierarchy>", "<html/>"):
            with self.assertRaises(device.CaptureError, msg=xml):
                device.parse_nodes(xml)
        with self.assertRaises(device.CaptureError):
            self.device(FakeAdb(dump_ok=False)).nodes()

    def test_the_dump_file_is_removed_from_the_device(self):
        adb = FakeAdb()
        self.device(adb).nodes()
        removed = [c for c in adb.calls if c[:3] == ["shell", "rm", "-f"]]
        dumped = [c for c in adb.calls if c[:3] == ["shell", "uiautomator", "dump"]]
        self.assertEqual([c[3] for c in removed], [c[3] for c in dumped])

    def shot(self, adb, expect=("Alex",)):
        return self.device(adb).shot(self.tmp.name, "04-home", list(expect))

    def test_a_good_screen_is_saved_with_its_hash(self):
        digest = self.shot(FakeAdb())
        with open(os.path.join(self.tmp.name, "04-home.png"), "rb") as f:
            self.assertEqual(hashlib.sha256(f.read()).hexdigest(), digest)

    def test_nothing_is_saved_when_the_screen_cannot_be_proven(self):
        cases = {
            "dump failed": FakeAdb(dump_ok=False),
            "other app in front": FakeAdb(xml=DUMP.format(text="Alex", package="com.android.launcher3")),
            "overlay of another app": FakeAdb(xml=DUMP.replace("</hierarchy>", '<node text="Alex" content-desc="" class="x" '
                                              'package="com.example.overlay" bounds="[0,0][9,9]" /></hierarchy>').format(text="Alex", package="app.giftiary")),
            "wrong route": FakeAdb(xml=DUMP.format(text="Alex", package="app.giftiary")),
            "another activity resumed": FakeAdb(resumed="  topResumedActivity=ActivityRecord{9f u0 com.android.chrome/.Main t3}\n"),
            "resumed activity unknown": FakeAdb(resumed="nothing useful here\n"),
            "expected element missing": FakeAdb(xml=DUMP.format(text="Somewhere else", package="app.giftiary")),
            "sensitive text": FakeAdb(xml=DUMP.format(text="Alex someone@gmail.com", package="app.giftiary")),
            "changed during the screenshot": FakeAdb(xml=[DUMP.format(text="Alex", package="app.giftiary"),
                                                          DUMP.format(text="Alex someone@gmail.com", package="app.giftiary")]),
            "screencap failed": FakeAdb(screencap_code=1),
            "not a png": FakeAdb(screencap=b"not an image"),
            "wrong size": FakeAdb(screencap=png((1080, 2340))),
            "truncated png": FakeAdb(screencap=png()[:200]),
        }
        for name, adb in cases.items():
            with self.subTest(name):
                with self.assertRaises(device.CaptureError):
                    self.shot(adb, expect=("Alex", "Coming up") if name == "wrong route" else ("Alex",))
                self.assertFalse(os.path.exists(os.path.join(self.tmp.name, "04-home.png")))

    def test_no_screenshot_is_taken_while_another_activity_is_resumed(self):
        adb = FakeAdb(resumed="  topResumedActivity=ActivityRecord{9f u0 com.android.chrome/.Main t3}\n")
        with self.assertRaises(device.CaptureError):
            self.shot(adb)
        self.assertFalse([c for c in adb.calls if c[:2] == ["exec-out", "screencap"]])

    def test_an_existing_raw_file_is_never_overwritten(self):
        with open(os.path.join(self.tmp.name, "04-home.png"), "wb") as f:
            f.write(b"earlier")
        with self.assertRaises(FileExistsError):
            self.shot(FakeAdb())

    def test_failed_commands_stop_the_run(self):
        d = self.device(FakeAdb(fail=("clear",)))
        with self.assertRaises(device.CaptureError):
            d.adb("shell", "pm", "clear", "app.giftiary")

    def test_dumps_must_be_hierarchies_and_waiting_never_scrolls_blind(self):
        with self.assertRaises(device.CaptureError):
            device.parse_nodes('<!-- <hierarchy --><other><node text="x" package="app.giftiary" bounds="[0,0][1,1]"/></other>')
        adb = FakeAdb(dump_ok=False)
        d = self.device(adb)
        with mock.patch.object(device.time, "sleep"), mock.patch.object(device.time, "time", side_effect=[0, 1, 2, 3, 99]):
            with self.assertRaises(device.CaptureError):
                d.find("Alex", scroll=True)
        self.assertFalse([c for c in adb.calls if c[:3] == ["shell", "input", "swipe"]])

    def test_a_label_of_another_package_is_not_found(self):
        adb = FakeAdb(xml=DUMP.format(text="Alex", package="com.android.systemui"))
        d = self.device(adb)
        with mock.patch.object(device.time, "sleep"), mock.patch.object(device.time, "time", side_effect=[0, 1, 99]):
            with self.assertRaises(device.CaptureError):
                d.find("Alex")

    def test_adb_server_overrides_are_refused_before_any_adb_command(self):
        adb = FakeAdb()
        with mock.patch.dict(os.environ, {"ANDROID_ADB_SERVER_ADDRESS": "192.0.2.10"}), \
                mock.patch.object(device.subprocess, "run", side_effect=adb):
            with self.assertRaises(SystemExit):
                device.Device("emulator-5560")
        self.assertEqual(adb.calls, [])

    def test_capture_needs_the_opt_in_and_a_verified_build(self):
        settings = {"url": safety.LOCAL_API, "secret": "s", "publishable": "p"}
        with mock.patch.object(device.subprocess, "run", side_effect=no_subprocess), \
                mock.patch.object(stack, "status", return_value=settings):
            with self.assertRaises(SystemExit):
                device.capture(["--serial=emulator-5560", f"--commit={'a' * 40}"])
            with mock.patch.object(build, "PROVENANCE", os.path.join(self.tmp.name, "missing.json")):
                with self.assertRaises(SystemExit):
                    device.capture(["--disposable", "--serial=emulator-5560", f"--commit={'a' * 40}"])


def fake_apk(path, dex=b"code without hosted addresses"):
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr("classes.dex", dex)
        archive.writestr("classes2.dex", b"other")


SMALI = """.class public final Lapp/giftiary/BuildConfig;
.super Ljava/lang/Object;
.source "BuildConfig.java"

# static fields
.field public static final APPLICATION_ID:Ljava/lang/String; = "app.giftiary"

.field public static final SUPABASE_PUBLISHABLE_KEY:Ljava/lang/String; = "{key}"

.field public static final SUPABASE_URL:Ljava/lang/String; = "{url}"
"""
MANIFEST_TREE = """N: android=http://schemas.android.com/apk/res/android (line=2)
  E: manifest (line=2)
    A: package="app.giftiary" (Raw: "app.giftiary")
      E: application (line=20)
        A: http://schemas.android.com/apk/res/android:debuggable(0x0101000f)=true
        A: http://schemas.android.com/apk/res/android:networkSecurityConfig(0x01010527)=@0x7f130004{extra}
        E: activity (line=30)
          A: http://schemas.android.com/apk/res/android:name(0x01010003)="app.giftiary.MainActivity" (Raw: "app.giftiary.MainActivity")
"""
RESOURCES = """  type xml id=13 entryCount=5
    resource 0x7f130004 xml/{name}
      () (file) res/xml/{name}.xml type=XML
    resource 0x7f130005 xml/other
      () (file) res/xml/other.xml type=XML
"""
CONFIG_TREE = """E: network-security-config (line=2)
  E: domain-config (line=3)
    A: cleartextTrafficPermitted=true
      E: domain (line=4)
        A: includeSubdomains={sub}
          T: '10.0.2.2'{more}
"""


class FakeSdk:
    """Synthetic apkanalyzer and aapt2 output in the real tools' format (checked against real APKs, values redacted)."""

    def __init__(self, url=safety.EMULATOR_API, key="local-publishable", extra="", name="store_shots_local_backend",
                 sub="false", more="", fail=None):
        self.smali = SMALI.format(url=url, key=key)
        self.manifest, self.resources = MANIFEST_TREE.format(extra=extra), RESOURCES.format(name=name)
        self.config, self.fail = CONFIG_TREE.format(sub=sub, more=more), fail

    def __call__(self, args):
        if self.fail and self.fail in args:
            raise safety.SafetyError("tool failed")
        if args[0] == "apkanalyzer":
            return self.smali
        if args[1:3] == ["dump", "resources"]:
            return self.resources
        return self.manifest if "AndroidManifest.xml" in args else self.config


class CompiledBackendTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.apk = os.path.join(self.tmp.name, "app.apk")
        fake_apk(self.apk)
        patch = mock.patch.object(build, "sdk_tools", return_value=("apkanalyzer", "aapt2"))
        patch.start()
        self.addCleanup(patch.stop)

    def tearDown(self):
        self.tmp.cleanup()

    def problems(self, sdk, key="local-publishable"):
        with mock.patch.object(build, "_tool", side_effect=sdk):
            return build.compiled_backend_problems(self.apk, key)

    def test_exact_compiled_values_are_accepted(self):
        self.assertEqual(self.problems(FakeSdk()), [])

    def test_any_other_compiled_backend_or_network_config_is_refused(self):
        cases = {
            "hosted url": FakeSdk(url="https://abcdefghijklmnopqrst.supabase.co"),
            "owner local url": FakeSdk(url="http://10.0.2.2:54321"),
            "url with suffix": FakeSdk(url=safety.EMULATOR_API + "/"),
            "other key": FakeSdk(key="another-key"),
            "other config resource": FakeSdk(name="u13_local_cleartext"),
            "subdomains": FakeSdk(sub="true"),
            "extra domain": FakeSdk(more="\n      E: domain (line=5)\n          T: 'example.com'"),
        }
        for name, sdk in cases.items():
            with self.subTest(name):
                self.assertTrue(self.problems(sdk))
        self.assertTrue(self.problems(FakeSdk(), key=""))

    def test_unreadable_evidence_fails_closed(self):
        cases = {
            "cleartext everywhere": FakeSdk(extra="\n        A: http://schemas.android.com/apk/res/android:usesCleartextTraffic(0x010104ec)=true"),
            "escaped value": FakeSdk(key='abc\\u0022def'),
            "no network config": FakeSdk(extra="").__class__(),
            "tool failure": FakeSdk(fail="apkanalyzer"),
        }
        cases["no network config"].manifest = MANIFEST_TREE.format(extra="").replace("networkSecurityConfig", "theme")
        for name, sdk in cases.items():
            with self.subTest(name):
                with self.assertRaises(SystemExit):
                    self.problems(sdk)
        with mock.patch.object(build, "sdk_tools", side_effect=safety.SafetyError("missing")):
            with self.assertRaises(SystemExit):
                build.compiled_backend_problems(self.apk, "k")

    def test_a_hosted_address_anywhere_in_the_code_is_still_refused(self):
        fake_apk(self.apk, b"... https://abcdefghijklmnopqrst.supabase.co ...")
        self.assertTrue(self.problems(FakeSdk()))


class SdkToolsTest(unittest.TestCase):
    def test_tools_come_from_the_named_sdk_and_the_newest_build_tools(self):
        windows = os.name == "nt"
        with tempfile.TemporaryDirectory() as sdk:
            with self.assertRaises(SystemExit):
                build.sdk_tools({})
            with self.assertRaises(SystemExit):
                build.sdk_tools({"ANDROID_HOME": sdk})
            bin_dir = os.path.join(sdk, "cmdline-tools", "latest", "bin")
            os.makedirs(bin_dir)
            open(os.path.join(bin_dir, "apkanalyzer" + (".bat" if windows else "")), "w").close()
            for version in ("34.0.0", "36.1.0", "36.0.0"):
                folder = os.path.join(sdk, "build-tools", version)
                os.makedirs(folder)
                open(os.path.join(folder, "aapt2" + (".exe" if windows else "")), "w").close()
            apkanalyzer, aapt2 = build.sdk_tools({"ANDROID_SDK_ROOT": sdk})
            self.assertEqual(os.path.basename(os.path.dirname(aapt2)), "36.1.0")


class BuildProvenanceTest(unittest.TestCase):
    COMMIT = "0123456789abcdef0123456789abcdef01234567"

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        out = os.path.join(self.tmp.name, "build")
        os.makedirs(out)
        self.apk = os.path.join(out, "app-debug.apk")
        self.provenance = os.path.join(out, "build.json")
        for patch in (mock.patch.object(build, "BUILD_OUT", out), mock.patch.object(build, "APK_COPY", self.apk),
                      mock.patch.object(build, "PROVENANCE", self.provenance),
                      mock.patch.object(build, "sdk_tools", return_value=("apkanalyzer", "aapt2")),
                      mock.patch.object(build, "_tool", side_effect=FakeSdk())):
            patch.start()
            self.addCleanup(patch.stop)

    def tearDown(self):
        self.tmp.cleanup()

    def record(self, **changes):
        provenance = {"commit": self.COMMIT, "apk_sha256": build.sha256(self.apk), "backend": safety.EMULATOR_API, **changes}
        with open(self.provenance, "w", encoding="utf-8") as f:
            json.dump(provenance, f)

    def test_the_recorded_apk_is_accepted(self):
        fake_apk(self.apk)
        self.record()
        self.assertEqual(build.verified_apk(self.COMMIT, "local-publishable")[0], self.apk)

    def test_tampered_stale_or_foreign_builds_are_refused(self):
        fake_apk(self.apk)
        self.record()
        for commit in ("", "0123456", "f" * 40):
            with self.assertRaises(SystemExit, msg=commit):
                build.verified_apk(commit, "local-publishable")
        with self.assertRaises(SystemExit):
            build.verified_apk(self.COMMIT, "a-key-from-another-stack")
        self.record(backend="https://abcdefghijklmnopqrst.supabase.co")
        with self.assertRaises(SystemExit):
            build.verified_apk(self.COMMIT, "local-publishable")
        self.record()
        with open(self.apk, "ab") as f:
            f.write(b"tampered")
        with self.assertRaises(SystemExit):
            build.verified_apk(self.COMMIT, "local-publishable")

    def test_a_url_merely_present_in_the_code_is_not_enough(self):
        fake_apk(self.apk, b"... http://10.0.2.2:55621 ...")
        self.record()
        with mock.patch.object(build, "_tool", side_effect=FakeSdk(url="https://abcdefghijklmnopqrst.supabase.co")):
            with self.assertRaises(SystemExit):
                build.verified_apk(self.COMMIT, "local-publishable")


class BuildOverlayTest(TempRepoCase):
    """The temporary debug overlay: opt-in, never over something it did not create, always removed."""

    def setUp(self):
        super().setUp()
        self.home = os.path.join(self.tmp.name, "gradle-home")
        os.makedirs(self.home)
        self.debug = os.path.join(self.linked, "giftiary-android", "app", "src", "debug")
        out = os.path.join(self.tmp.name, "out")
        for patch in (mock.patch.object(stack, "REPO", self.main),
                      mock.patch.object(stack, "status", return_value={"url": safety.LOCAL_API, "secret": "s", "publishable": "p"}),
                      mock.patch.object(build, "BUILD_OUT", out), mock.patch.object(build, "PROVENANCE", os.path.join(out, "build.json")),
                      mock.patch.object(build, "APK_COPY", os.path.join(out, "app-debug.apk")),
                      mock.patch.dict(os.environ, {"GRADLE_USER_HOME": self.home})):
            patch.start()
            self.addCleanup(patch.stop)

    def test_build_needs_the_opt_in(self):
        with mock.patch.object(build.subprocess, "run", side_effect=no_subprocess):
            with self.assertRaises(SystemExit):
                build.build([f"--worktree={self.linked}"])

    def test_supabase_settings_from_other_sources_are_refused_before_writing(self):
        with open(os.path.join(self.home, "gradle.properties"), "w") as f:
            f.write("supabase.url=https://abcdefghijklmnopqrst.supabase.co\n")
        with mock.patch.object(build.subprocess, "run", side_effect=no_subprocess):
            with self.assertRaises(SystemExit):
                build.build(["--disposable", f"--worktree={self.linked}"])
        self.assertFalse(os.path.lexists(self.debug))
        os.remove(os.path.join(self.home, "gradle.properties"))
        with mock.patch.dict(os.environ, {"ORG_GRADLE_PROJECT_supabase.url": "https://abcdefghijklmnopqrst.supabase.co"}), \
                mock.patch.object(build.subprocess, "run", side_effect=no_subprocess):
            with self.assertRaises(SystemExit):
                build.build(["--disposable", f"--worktree={self.linked}"])

    def test_a_directory_that_appeared_meanwhile_is_left_alone(self):
        real_mkdir = os.mkdir

        def raced(path, *args):
            real_mkdir(path)
            with open(os.path.join(path, "someone-elses.txt"), "w") as f:
                f.write("keep")
            raise FileExistsError(path)
        with mock.patch.object(build.os, "mkdir", side_effect=raced), \
                mock.patch.object(build.subprocess, "run", side_effect=no_subprocess):
            with self.assertRaises(FileExistsError):
                build.build(["--disposable", f"--worktree={self.linked}"])
        self.assertTrue(os.path.exists(os.path.join(self.debug, "someone-elses.txt")))

    def test_the_overlay_is_removed_after_a_failed_build_and_gradle_gets_only_local_settings(self):
        seen = {}

        def gradle(args, **kwargs):
            if args[0] == "git":
                return REAL_RUN(args, **kwargs)
            seen["args"], seen["env"] = args, kwargs["env"]
            self.assertTrue(os.path.isfile(os.path.join(self.debug, "res", "xml", "store_shots_local_backend.xml")))
            return completed(1)
        with mock.patch.object(build.subprocess, "run", side_effect=gradle):
            with self.assertRaises(SystemExit):
                build.build(["--disposable", f"--worktree={self.linked}"])
        self.assertFalse(os.path.lexists(self.debug))
        self.assertEqual(safety.git(self.linked, "status", "--porcelain"), "")
        self.assertIn(f"-Psupabase.url={safety.EMULATOR_API}", seen["args"])
        self.assertIn("-Psupabase.publishableKey=p", seen["args"])


class BuildArgumentsTest(BuildOverlayTest):
    """The build's command line: exact, fixed, and refused before anything happens when it is not."""

    def gradle_args(self, argv, low=False):
        seen = {}

        def gradle(args, **kwargs):
            if args[0] == "git":
                return REAL_RUN(args, **kwargs)
            seen["args"] = args
            return completed(1)

        def watched(args, cwd, env, log):
            seen["args"] = args
            return {"returncode": 1, "kinds": []}
        with mock.patch.object(build.subprocess, "run", side_effect=gradle), \
                mock.patch.object(hostwatch, "require_supported"), \
                mock.patch.object(hostwatch, "available_mb", return_value=5000), \
                mock.patch.object(hostwatch, "run_watched", side_effect=watched) as run_watched:
            with self.assertRaises(SystemExit):
                build.build(argv)
        self.assertEqual(run_watched.called, low)
        return seen["args"][1:]

    def test_the_default_invocation_is_unchanged(self):
        self.assertEqual(self.gradle_args(["--disposable", f"--worktree={self.linked}"]),
                         ["--no-daemon", ":app:assembleDebug", f"-Psupabase.url={safety.EMULATOR_API}",
                          "-Psupabase.publishableKey=p"])

    def test_low_memory_adds_exactly_the_fixed_bounded_options(self):
        self.assertEqual(self.gradle_args(["--low-memory", "--disposable", f"--worktree={self.linked}"], low=True),
                         ["--no-daemon", ":app:assembleDebug", "--max-workers=1", "--no-parallel",
                          "-Dorg.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8",
                          "-Pkotlin.compiler.execution.strategy=in-process",
                          f"-Psupabase.url={safety.EMULATOR_API}", "-Psupabase.publishableKey=p"])
        self.assertFalse(os.path.lexists(self.debug))

    def test_unknown_repeated_or_empty_arguments_are_refused_before_anything_runs(self):
        worktree = f"--worktree={self.linked}"
        for argv in (["--disposable", worktree, "--low-memory=2048"], ["--disposable", worktree, "--max-workers=4"],
                     ["--disposable", "--disposable", worktree], ["--disposable", worktree, "--low-memory", "--low-memory"],
                     ["--disposable", worktree, worktree], ["--disposable", "--worktree="],
                     ["--disposable", worktree, "-Dorg.gradle.jvmargs=-Xmx8g"], ["--disposable", worktree, ""]):
            with self.subTest(argv=argv), mock.patch.object(build.subprocess, "run", side_effect=no_subprocess), \
                    mock.patch.object(stack, "status", side_effect=AssertionError("the stack was asked")), \
                    mock.patch.object(hostwatch, "available_mb", side_effect=AssertionError("memory was read")):
                with self.assertRaises(SystemExit):
                    build.build(argv)
                self.assertFalse(os.path.lexists(self.debug))

    def test_the_memory_gate_refuses_before_the_overlay_or_gradle(self):
        with mock.patch.object(build.subprocess, "run", side_effect=no_subprocess), \
                mock.patch.object(hostwatch, "require_supported"), \
                mock.patch.object(hostwatch, "available_mb", return_value=build.LOW_MEMORY_GATE_MB - 1), \
                mock.patch.object(hostwatch, "run_watched", side_effect=AssertionError("Gradle ran")):
            with self.assertRaises(SystemExit) as raised:
                build.build(["--disposable", f"--worktree={self.linked}", "--low-memory"])
        self.assertIn("gate", str(raised.exception))
        self.assertFalse(os.path.lexists(self.debug))

    def test_low_memory_keeps_the_override_refusal(self):
        with open(os.path.join(self.home, "gradle.properties"), "w") as f:
            f.write("supabase.url=https://abcdefghijklmnopqrst.supabase.co\n")
        with mock.patch.object(build.subprocess, "run", side_effect=no_subprocess), \
                mock.patch.object(hostwatch, "run_watched", side_effect=AssertionError("Gradle ran")):
            with self.assertRaises(SystemExit):
                build.build(["--disposable", f"--worktree={self.linked}", "--low-memory"])
        self.assertFalse(os.path.lexists(self.debug))

    def test_jvm_options_from_the_environment_are_refused_before_anything_runs(self):
        for name in hostwatch.JVM_ENVIRONMENT:
            with self.subTest(name=name), mock.patch.dict(os.environ, {name: "-Xmx4g"}), \
                    mock.patch.object(build.subprocess, "run", side_effect=no_subprocess), \
                    mock.patch.object(hostwatch, "require_supported"), \
                    mock.patch.object(hostwatch, "available_mb", side_effect=AssertionError("memory was read")), \
                    mock.patch.object(hostwatch, "run_watched", side_effect=AssertionError("Gradle ran")):
                with self.assertRaises(SystemExit):
                    build.build(["--disposable", f"--worktree={self.linked}", "--low-memory"])
                self.assertFalse(os.path.lexists(self.debug))

    def test_an_unproven_bounded_build_is_refused(self):
        with self.assertRaises(safety.SafetyError):
            build.require_bounded_build({"kinds": [{"kind": "gradle-client"}]})
        build.require_bounded_build({"kinds": [{"kind": "tool"}, {"kind": "gradle-client"},
                                               {"kind": "gradle-daemon", "bounded": True}, {"kind": "tool"}]})


M = hostwatch.Member
JAVA = "C:\\jdk\\bin\\java.exe"
CLIENT_ARGV = [JAVA, "-Xmx64m", "-Xms64m", "-Dorg.gradle.appname=gradlew", "-classpath", "gradle-wrapper.jar",
               "org.gradle.wrapper.GradleWrapperMain", "--no-daemon", ":app:assembleDebug",
               "-Dorg.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m", "-Psupabase.publishableKey=secret"]
DAEMON_ARGV = [JAVA, "-XX:MaxMetaspaceSize=512m", "-Xmx1536m", "-Dfile.encoding=UTF-8", "-cp", "gradle-daemon-main.jar",
               "org.gradle.launcher.daemon.bootstrap.GradleDaemon", "9.4"]


class JvmProofTest(unittest.TestCase):
    """What ran in the build's job, read from real argv: the wrapper never counts as the build JVM."""

    def kinds(self, *members):
        return [hostwatch.classify(m) for m in members]

    def test_the_bounded_daemon_with_its_wrapper_and_tools_is_proof(self):
        kinds = self.kinds(M("cmd.exe", ["cmd"]), M("java.exe", CLIENT_ARGV), M("java.exe", DAEMON_ARGV), M("aapt2.exe", ["aapt2"]))
        self.assertEqual(hostwatch.bounded_build_problems(kinds), [])
        self.assertNotIn("secret", repr(kinds))

    def test_the_wrapper_carrying_the_jvmargs_text_is_not_a_bounded_jvm(self):
        kinds = self.kinds(M("java.exe", CLIENT_ARGV))
        self.assertEqual(kinds, [{"kind": "gradle-client"}])
        self.assertTrue(hostwatch.bounded_build_problems(kinds))

    def test_conflicting_or_missing_caps_are_refused(self):
        main = DAEMON_ARGV.index("org.gradle.launcher.daemon.bootstrap.GradleDaemon")
        variants = {
            "later -Xmx4g": DAEMON_ARGV[:main - 2] + ["-Xmx4g"] + DAEMON_ARGV[main - 2:],
            "MaxHeapSize": DAEMON_ARGV[:main - 2] + ["-XX:MaxHeapSize=4g"] + DAEMON_ARGV[main - 2:],
            "MaxRAMPercentage": DAEMON_ARGV[:main - 2] + ["-XX:MaxRAMPercentage=50"] + DAEMON_ARGV[main - 2:],
            "no metaspace": [a for a in DAEMON_ARGV if not a.startswith("-XX:MaxMetaspaceSize")],
            "other metaspace": [a.replace("512m", "1g") for a in DAEMON_ARGV],
            "no heap": [a for a in DAEMON_ARGV if not a.startswith("-Xmx")],
            "caps only as program arguments": [JAVA, "-cp", "x.jar", "org.gradle.launcher.daemon.bootstrap.GradleDaemon",
                                               "-Xmx1536m", "-XX:MaxMetaspaceSize=512m"],
        }
        for name, argv in variants.items():
            with self.subTest(name):
                self.assertTrue(hostwatch.bounded_build_problems(self.kinds(M("java.exe", argv))))

    def test_kotlin_daemons_other_jvms_argfiles_unknown_and_two_daemons_are_refused(self):
        bounded = M("java.exe", DAEMON_ARGV)
        for extra in (M("java.exe", [JAVA, "-Xmx2g", "-cp", "k.jar", "org.jetbrains.kotlin.daemon.KotlinCompileDaemon"]),
                      M("java.exe", [JAVA, "-cp", "k.jar", "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler"]),
                      M("java.exe", [JAVA, "@options.txt"]), M("java.exe", [JAVA, "-jar", "tool.jar"]),
                      M("node.exe", ["node"]), None, bounded):
            with self.subTest(extra=extra):
                self.assertTrue(hostwatch.bounded_build_problems(self.kinds(bounded, extra)))


class WatchTest(unittest.TestCase):
    def test_thresholds(self):
        watch = hostwatch.Watch(0)
        self.assertEqual(watch.judge(0, 3000, 0), "ok")
        self.assertEqual(watch.judge(1, 999, 0), "pause")
        self.assertEqual(watch.judge(2, 699, 0), "critical")  # at once, no waiting period
        self.assertEqual(watch.judge(2, None, 0), "critical")  # unreadable memory
        self.assertEqual(watch.judge(3, 3000, 900), "ok")
        self.assertEqual(watch.judge(32, 3000, 900), "ok")
        self.assertEqual(watch.judge(33, 3000, 900), "paging")
        self.assertEqual(watch.judge(34, 3000, 100), "ok")
        self.assertEqual(watch.judge(35, 3000, 900), "ok")  # a calm sample restarts the window

    def test_a_missing_paging_counter_is_tolerated_only_during_warm_up(self):
        watch = hostwatch.Watch(100)
        self.assertEqual(watch.judge(100 + hostwatch.COUNTER_WARMUP_SECONDS, 3000, None), "ok")
        self.assertEqual(watch.judge(101 + hostwatch.COUNTER_WARMUP_SECONDS, 3000, None), "counter")
        self.assertEqual(hostwatch.ABORTS["counter"], 5)


class FakeJob:
    """Scripted job: each poll takes the next (active, total, pids) state; the last one repeats."""

    def __init__(self, states, members, exits_after=1, terminate_result=None, start_error=None):
        self.states, self.members, self.calls = states, members, 0
        self.exits_after, self.terminate_result, self.start_error = exits_after, terminate_result, start_error
        self.terminated = self.closed = False
        job = self

        class Process:
            returncode = None

            def poll(self):
                if job.calls > job.exits_after:
                    self.returncode = 0
                return self.returncode
        self.process = Process()

    def start(self, args, cwd, env):
        if self.start_error:
            raise self.start_error
        return self.process

    def state(self):
        return self.states[min(self.calls, len(self.states) - 1)]

    def counts(self):
        state = self.state()
        if isinstance(state, BaseException):
            raise state
        self.calls += 1
        return state[0], state[1]

    def pids(self):
        return self.states[min(self.calls - 1, len(self.states) - 1)][2]

    def describe(self, pid):
        return self.members.get(pid)

    def terminate(self):
        self.terminated = True
        return self.terminate_result

    def close(self):
        self.closed = True


class FakeHost:
    def __init__(self, job, memory=5000, pages=0.0):
        self.fake_job, self.memory, self.page_rate, self.t = job, memory, pages, 0.0

    def job(self):
        return self.fake_job

    def now(self):
        self.t += 0.25
        return self.t

    def available_mb(self):
        return self.memory(self.fake_job.calls) if callable(self.memory) else self.memory

    def pages(self):
        return self.page_rate

    def sleep(self, seconds):
        pass


class RunWatchedTest(unittest.TestCase):
    MEMBERS = {10: M("cmd.exe", ["cmd"]), 11: M("java.exe", CLIENT_ARGV), 12: M("java.exe", DAEMON_ARGV)}
    RUNNING = (3, 3, [10, 11, 12])

    def run_job(self, job, exit_wait=120, **host):
        log = io.StringIO()
        try:
            return hostwatch.run_watched(["gradlew"], "cwd", {}, log, exit_wait=exit_wait, host=FakeHost(job, **host))
        finally:
            self.assertNotIn("secret", log.getvalue())
            self.assertTrue(job.closed)

    def test_a_clean_build_reports_what_ran_and_needs_no_termination(self):
        job = FakeJob([self.RUNNING, self.RUNNING, (0, 3, [])], self.MEMBERS)
        summary = self.run_job(job)
        self.assertEqual(summary["returncode"], 0)
        self.assertEqual(hostwatch.bounded_build_problems(summary["kinds"]), [])
        self.assertFalse(job.terminated)

    def test_a_process_that_exited_before_it_was_identified_fails_closed(self):
        job = FakeJob([(2, 2, [10, 11]), (2, 4, [10, 12]), (0, 4, [])], self.MEMBERS)
        with self.assertRaises(safety.SafetyError) as raised:
            self.run_job(job)
        self.assertIn("before they could be identified", str(raised.exception))

    def test_critical_memory_terminates_the_job_at_once(self):
        job = FakeJob([self.RUNNING], self.MEMBERS, exits_after=99)
        with self.assertRaises(hostwatch.WatchAbort):
            self.run_job(job, memory=lambda calls: 600 if calls >= 2 else 5000)
        self.assertTrue(job.terminated)

    def test_a_missing_paging_counter_after_warm_up_aborts(self):
        job = FakeJob([self.RUNNING], self.MEMBERS, exits_after=10_000)
        with self.assertRaises(hostwatch.WatchAbort) as raised:
            self.run_job(job, pages=None)
        self.assertIn("counter", str(raised.exception))
        self.assertTrue(job.terminated)

    def test_an_unreadable_job_is_not_proof_of_exit(self):
        job = FakeJob([self.RUNNING, safety.SafetyError("the build's job cannot be queried")], self.MEMBERS, exits_after=0)
        with self.assertRaises(safety.SafetyError):
            self.run_job(job)
        self.assertTrue(job.terminated)

    def test_processes_outliving_the_build_are_terminated_and_the_build_stops(self):
        job = FakeJob([self.RUNNING], self.MEMBERS, exits_after=0)
        with self.assertRaises(safety.SafetyError) as raised:
            self.run_job(job, exit_wait=1)
        self.assertIn("still ran", str(raised.exception))
        self.assertTrue(job.terminated)

    def test_a_failed_termination_is_reported_not_claimed(self):
        job = FakeJob([self.RUNNING], self.MEMBERS, exits_after=99, terminate_result="2 process(es) still active")
        with self.assertRaises(safety.SafetyError) as raised:
            self.run_job(job, memory=600)
        self.assertIn("NOT confirmed ended: 2 process(es) still active", str(raised.exception))

    def test_a_failure_right_after_start_still_cleans_the_job(self):
        job = FakeJob([self.RUNNING], self.MEMBERS, start_error=safety.SafetyError("Gradle cannot be put into the job"))
        with self.assertRaises(safety.SafetyError):
            self.run_job(job)
        self.assertTrue(job.terminated)

    def test_an_interrupt_terminates_the_job(self):
        job = FakeJob([self.RUNNING], self.MEMBERS, exits_after=99)
        host = FakeHost(job)
        host.sleep = mock.Mock(side_effect=KeyboardInterrupt)
        with self.assertRaises(KeyboardInterrupt):
            hostwatch.run_watched(["gradlew"], "cwd", {}, io.StringIO(), host=host)
        self.assertTrue(job.terminated and job.closed)


@unittest.skipUnless(os.name == "nt", "a real Windows job object")
class RealJobTest(unittest.TestCase):
    """One harmless real process tree in a real job: membership, identification and exit."""

    def test_a_short_process_tree_is_owned_identified_and_exits(self):
        log = io.StringIO()
        summary = hostwatch.run_watched(["cmd", "/c", "ping", "-n", "3", "127.0.0.1"], ".", dict(os.environ), log, exit_wait=20)
        self.assertEqual(summary["returncode"], 0)
        self.assertEqual(sorted(k["kind"] for k in summary["kinds"]), ["tool", "unknown"])  # cmd, PING.EXE

    def test_an_abort_ends_the_whole_tree_and_the_kernel_confirms_it(self):
        jobs = []

        class Host(hostwatch._WindowsHost):
            def job(self):
                jobs.append(hostwatch.Job())
                real_close = jobs[-1].close
                jobs[-1].close = lambda: jobs[-1].confirmed.append(jobs[-1].counts()[0]) or real_close()
                jobs[-1].confirmed = []
                return jobs[-1]

            @staticmethod
            def available_mb():
                return 600 if len(jobs) and jobs[0].counts()[1] >= 2 else 5000
        started = time.monotonic()
        with self.assertRaises(hostwatch.WatchAbort):
            hostwatch.run_watched(["cmd", "/c", "ping", "-n", "30", "127.0.0.1"], ".", dict(os.environ), io.StringIO(),
                                  host=Host())
        self.assertLess(time.monotonic() - started, 20)
        self.assertEqual(jobs[0].confirmed, [0])  # nothing of the tree was left when the job was closed


class MonitorTest(unittest.TestCase):
    def test_unknown_repeated_empty_or_mixed_arguments_are_refused_before_sampling(self):
        for argv in ([], ["--gate=7000", "--gate=7000"], ["--gate=7000", "--log=x.csv"], ["--kill=1"], ["--gate=abc"],
                     ["--log=x.csv", "--interval=0.1"], ["--log=x.csv", "--interval=abc"], ["--log="],
                     ["--gate=7000", "--interval=2"], ["--check=x.csv", "--log=y.csv"]):
            with self.subTest(argv=argv), mock.patch.object(hostwatch, "available_mb", side_effect=AssertionError), \
                    mock.patch.object(hostwatch, "PagingCounter", side_effect=AssertionError):
                with self.assertRaises(SystemExit) as raised:
                    hostwatch.monitor(argv)
                self.assertIsInstance(raised.exception.code, str)

    def test_the_gate_check_passes_or_fails_on_the_measured_value(self):
        with mock.patch.object(hostwatch, "available_mb", return_value=6800), mock.patch("builtins.print"):
            with self.assertRaises(SystemExit) as passed:
                hostwatch.monitor(["--gate=6800"])
            with self.assertRaises(SystemExit) as failed:
                hostwatch.monitor(["--gate=6801"])
        self.assertEqual((passed.exception.code, failed.exception.code), (0, 1))

    def test_check_needs_a_fresh_log_whose_last_verdict_is_ok(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "m.csv")
            self.assertIn("cannot be read", hostwatch.check(path))
            with open(path, "w") as f:
                f.write("seconds,available_mb,pages_input_per_s,verdict\n0,4000,0,ok\n")
            now = os.path.getmtime(path)
            self.assertIsNone(hostwatch.check(path, now=now + 5))
            self.assertIn("not running", hostwatch.check(path, now=now + 11))
            with open(path, "a") as f:
                f.write("2,900,0,pause\n")
            self.assertIn("'pause'", hostwatch.check(path, now=os.path.getmtime(path)))

    def test_the_log_is_never_overwritten_and_its_folder_is_created(self):
        with tempfile.TemporaryDirectory() as tmp:
            existing = os.path.join(tmp, "m.csv")
            with open(existing, "w") as f:
                f.write("keep")
            with mock.patch.object(hostwatch, "PagingCounter", side_effect=AssertionError("sampling started")):
                with self.assertRaises(SystemExit):
                    hostwatch.monitor([f"--log={existing}"])
            with open(existing) as f:
                self.assertEqual(f.read(), "keep")
            nested = os.path.join(tmp, "new", "folder", "m.csv")
            counter = mock.Mock()
            counter.return_value.read.return_value = 0.0
            with mock.patch.object(hostwatch, "PagingCounter", counter), \
                    mock.patch.object(hostwatch._WindowsHost, "available_mb", side_effect=[4000, 600]), \
                    mock.patch.object(hostwatch.time, "sleep"), mock.patch("builtins.print"):
                with self.assertRaises(SystemExit) as raised:
                    hostwatch.monitor([f"--log={nested}"])
            self.assertEqual(raised.exception.code, 3)
            with open(nested) as f:
                self.assertEqual([line.split(",")[3] for line in f.read().splitlines()[1:]], ["ok", "critical"])


class ComposeRunTest(unittest.TestCase):
    """Only a complete capture run, unchanged since capture, is composed."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.runs = os.path.realpath(self.tmp.name)
        patch = mock.patch.object(compose, "RUNS", self.runs)
        patch.start()
        self.addCleanup(patch.stop)
        self.run_dir = os.path.join(self.runs, "20261211-120000")
        shots = {}
        image = io.BytesIO()
        test_pattern().save(image, "PNG")
        for lang in compose.LANGS:
            folder = os.path.join(self.run_dir, "raw", lang)
            os.makedirs(folder)
            shots[lang] = {}
            for name in compose.TEXT:
                with open(os.path.join(folder, name + ".png"), "wb") as f:
                    f.write(image.getvalue())
                shots[lang][name] = hashlib.sha256(image.getvalue()).hexdigest()
        self.manifest = {"complete": True, "commit": "0123456789abcdef0123456789abcdef01234567", "apk_sha256": "a" * 64,
                         "backend": safety.EMULATOR_API, "fixture_day": "2026-12-11", "photos": [],
                         "serial": "emulator-5560", "locales": {"hu": "hu-HU", "en": "en-US"}, "shots": shots}
        self.write()

    def tearDown(self):
        self.tmp.cleanup()

    def write(self):
        with open(os.path.join(self.run_dir, "capture.json"), "w", encoding="utf-8") as f:
            json.dump(self.manifest, f)

    def test_a_complete_run_is_composed_once(self):
        with mock.patch("builtins.print"):
            compose.run(["--run=20261211-120000"])
        out = os.path.join(self.run_dir, "composed", "baseline")
        self.assertEqual(sorted(os.listdir(os.path.join(out, "hu"))), sorted(f"play-phone-{n}-hu.png" for n in compose.TEXT))
        with self.assertRaises(SystemExit):
            compose.run(["--run=20261211-120000"])

    def test_the_large_layout_is_kept_apart_as_experimental(self):
        self.assertTrue(compose.LAYOUTS["large"].get("experimental"))
        self.assertFalse(compose.LAYOUTS["baseline"].get("experimental"))
        with mock.patch.object(compose, "TEXT", {"01-gifts": compose.TEXT["01-gifts"]}):
            for lang in compose.LANGS:
                self.manifest["shots"][lang] = {"01-gifts": self.manifest["shots"][lang]["01-gifts"]}
                for name in os.listdir(os.path.join(self.run_dir, "raw", lang)):
                    if name != "01-gifts.png":
                        os.remove(os.path.join(self.run_dir, "raw", lang, name))
            self.write()
            with mock.patch("builtins.print"):
                compose.run(["--run=20261211-120000", "--layout=large"])
        self.assertTrue(os.path.isdir(os.path.join(self.run_dir, "composed", "experimental-large")))

    def test_incomplete_partial_changed_or_mixed_runs_are_refused(self):
        def refused(argv=("--run=20261211-120000",)):
            with self.assertRaises(SystemExit):
                compose.run(list(argv))
        refused(())
        for name in (f"../{os.path.basename(self.runs)}/20261211-120000", ".", "..", "20261211-12000",
                     "20261211-120000/", "x20261211-120000", "latest"):
            refused((f"--run={name}",))
        manual = os.path.join(self.runs, "manual-run")
        os.rename(self.run_dir, manual)
        refused(("--run=manual-run",))
        os.rename(manual, self.run_dir)
        for field, bad in (("commit", "abc"), ("apk_sha256", None), ("backend", "https://abcdefghijklmnopqrst.supabase.co"),
                           ("fixture_day", "2026-02-30"), ("fixture_day", None), ("locales", {"hu": "hu-HU"}),
                           ("serial", "R58M12345")):
            original = self.manifest.get(field)
            self.manifest[field] = bad
            self.write()
            refused()
            self.manifest[field] = original
            self.write()
        self.manifest["complete"] = False
        self.write()
        refused()
        self.manifest["complete"] = True
        del self.manifest["shots"]["en"]["07-gift"]
        self.write()
        refused()
        self.manifest["shots"]["en"]["07-gift"] = self.manifest["shots"]["hu"]["07-gift"]
        self.write()
        with open(os.path.join(self.run_dir, "raw", "en", "stale-from-earlier.png"), "wb") as f:
            f.write(b"x")
        refused()
        os.remove(os.path.join(self.run_dir, "raw", "en", "stale-from-earlier.png"))
        with open(os.path.join(self.run_dir, "raw", "hu", "03-shared-list.png"), "ab") as f:
            f.write(b"edited")
        refused()
        with open(os.path.join(self.run_dir, "raw", "hu", "03-shared-list.png"), "rb") as f:
            edited = f.read()
        self.manifest["shots"]["hu"]["03-shared-list"] = hashlib.sha256(edited).hexdigest()
        self.write()
        raw = os.path.join(self.run_dir, "raw")
        os.rename(raw, raw + "-real")
        if os.name == "nt":
            REAL_RUN(["cmd", "/c", "mklink", "/J", raw, raw + "-real"], check=True, capture_output=True)
        else:
            os.symlink(raw + "-real", raw)
        refused()
        if os.name == "nt":
            os.rmdir(raw)
        else:
            os.remove(raw)
        os.rename(raw + "-real", raw)
        os.remove(os.path.join(self.run_dir, "capture.json"))
        refused()
        self.assertFalse(os.path.exists(os.path.join(self.run_dir, "composed")))


if __name__ == "__main__":
    unittest.main()
