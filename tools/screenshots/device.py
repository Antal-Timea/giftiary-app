"""Captures the seven store screens from the real debug app on a disposable emulator.

Only this machine's adb server is used (no ADB_SERVER_SOCKET / ANDROID_ADB_SERVER_* overrides), and only
an emulator whose AVD is named GiftiaryStoreShots* and that reports itself as an emulator is driven
(pass --serial=emulator-NNNN and --disposable); its identity is checked again before every destructive
step. The APK must be the one `build` recorded for the intended --commit, and its compiled backend
values must equal the running isolated stack's. The capture runs only if the emulator's date is the day
the fixture was seeded for: the tool never changes a device's or this machine's clock.

adb commands are checked by exit code, and install, `pm clear` and `am start` also by their success
output. One kind of failure is retried rather than stopping the run: a UI dump while waiting for an
element, because the screen may still be changing; the wait never scrolls after a failed dump and ends
in an error at its deadline. Before a screen is saved, a fresh dump must show only Giftiary's window,
the screen's own evidence (EVIDENCE) and no text that must not appear (addresses outside example.com,
join links, token-like strings), and the resumed activity must be Giftiary's; the same is checked again
after the screenshot. This reads the accessibility tree and the activity stack, not pixels: every image
still needs a human review. Raw 1080 x 2400 PNGs go to a new out/runs/<time>/raw/<lang>/ (git-ignored),
never edited, and the run is marked complete only when all 14 are saved.
"""
import datetime
import hashlib
import io
import json
import os
import re
import secrets
import subprocess
import time
import xml.etree.ElementTree as ET

from PIL import Image

import build
import fixture
import safety
import seed
import stack

HERE = os.path.dirname(os.path.abspath(__file__))
RES = os.path.join(stack.REPO, "giftiary-android", "app", "src", "main", "res")
RUNS = os.path.join(HERE, "out", "runs")
LANGS = ("hu", "en")
RAW_SIZE = (1080, 2400)
PACKAGE = "app.giftiary"
LOCALE_TAG = {"hu": "hu-HU", "en": "en-US"}

# The string resources the capture navigates by; test_tooling.py checks that each exists in EN and HU.
LABELS = ("onboarding_skip", "auth_sign_in", "nav_home", "people_title", "gifts_title", "nav_lists",
          "person_detail_edit", "shared_wish_getting", "wishlist_sharing", "wishlist_access_members",
          "gift_idea_status", "home_title", "coming_up_title", "gifts_history_title", "gift_detail_more",
          "person_detail_gift_ideas", "gift_idea_eyebrow", "wishlist_access_title")
# The order of the store listing: Remember, Plan, Share first.
SCREENS = ("01-gifts", "02-person", "03-shared-list", "04-home", "05-idea", "06-sharing", "07-gift")

# What each saved screen must show, all from Giftiary's own nodes: ("res", key[, argument]) is a string
# resource, ("fixture", key) a fictional dataset name. Labels shared by several screens (a bottom-bar
# label, a name that also appears on Home) are paired with one only that screen shows. This is
# evidence of the route, not proof of the whole picture: every image is still reviewed by eye.
EVIDENCE = {
    "04-home": (("res", "home_title"), ("res", "coming_up_title"), ("fixture", "Alex")),
    "01-gifts": (("res", "gifts_history_title"), ("fixture", "candle")),
    "07-gift": (("res", "gift_detail_more", "mug"), ("fixture", "mug")),
    "02-person": (("res", "person_detail_edit", "Alex"), ("res", "person_detail_gift_ideas"), ("fixture", "workshop")),
    "05-idea": (("res", "gift_idea_eyebrow", None, "upper"), ("res", "gift_idea_status"), ("fixture", "workshop")),
    "03-shared-list": (("res", "shared_wish_getting"), ("fixture", "alex_list")),
    "06-sharing": (("res", "wishlist_access_title"), ("res", "wishlist_access_members")),
}

_SENSITIVE = (
    re.compile(r"[\w.+-]+@(?!example\.com\b)[\w-]+\.[\w.]+"),  # an address outside example.com
    re.compile(r"#[A-Za-z0-9_-]{16,}"),  # a join link's token fragment
    re.compile(r"\beyJ[A-Za-z0-9_-]{10,}"),  # a JWT
    re.compile(r"\b[A-Za-z0-9_-]{32,}\b"),  # any other long token-like string
)


def strings(lang):
    folder = "values-hu" if lang == "hu" else "values"
    root = ET.parse(os.path.join(RES, folder, "strings.xml")).getroot()
    return {e.get("name"): (e.text or "").replace("\\'", "'") for e in root.iter("string")}


def sensitive_text(texts):
    return [t for t in texts for pattern in _SENSITIVE if pattern.search(t)]


def evidence(screen, t, d):
    """The exact texts a screen must show, in the capture's language."""
    texts = []
    for spec in EVIDENCE[screen]:
        if spec[0] == "fixture":
            texts.append(d.get(spec[1], spec[1]))
            continue
        text = t[spec[1]]
        if len(spec) > 2 and spec[2]:
            text = text.replace("%1$s", d.get(spec[2], spec[2]))
        texts.append(text.upper() if len(spec) > 3 and spec[3] == "upper" else text)
    return texts


def resumed_activities(dumpsys):
    """Components `dumpsys activity activities` reports as resumed; empty if it names none."""
    return re.findall(r"(?:mResumedActivity|topResumedActivity|ResumedActivity)[:=]\s*ActivityRecord\{\S+ \S+ (\S+/\S+)", dumpsys)


class CaptureError(Exception):
    """A step that could not be proven to have worked; the run stops."""


class Device:
    def __init__(self, serial):
        safety.require_local_adb(os.environ)
        self.serial = serial
        self.require_identity()

    def adb(self, *args, check=True):
        result = subprocess.run(["adb", "-s", self.serial, *args], capture_output=True)
        if check and result.returncode != 0:
            # The command's own output is not shown: it may contain screen text.
            raise CaptureError(f"adb {args[0]} {args[1] if len(args) > 1 and args[0] == 'shell' else ''}".strip()
                               + f" failed (exit {result.returncode})")
        return result

    def require_identity(self):
        """Still the disposable emulator: its AVD name and its own emulator flag."""
        avd = self.adb("emu", "avd", "name", check=False)
        name = avd.stdout.decode(errors="replace").splitlines() if avd.returncode == 0 else []
        props = [self.adb("shell", "getprop", p, check=False).stdout.decode(errors="replace").strip()
                 for p in ("ro.kernel.qemu", "ro.boot.qemu")]
        safety.require_disposable_emulator(self.serial, name[0].strip() if name else "", "1" if "1" in props else "0")

    def nodes(self):
        """A fresh dump of the screen's accessibility tree; any doubt is an error, never an empty screen."""
        remote = f"/data/local/tmp/store-shots-{secrets.token_hex(6)}.xml"
        try:
            dump = self.adb("shell", "uiautomator", "dump", remote)
            if b"dumped to" not in dump.stdout:
                raise CaptureError("uiautomator did not report a dump")
            xml = self.adb("exec-out", "cat", remote).stdout.decode("utf-8", "replace")
        finally:
            self.adb("shell", "rm", "-f", remote, check=False)
        return parse_nodes(xml)

    def find(self, label, timeout=20, scroll=False):
        """Waits for a Giftiary element. A failed dump is retried (the screen may still be changing) but never
        followed by a swipe: the tool only scrolls after it has seen the screen and the element was not there."""
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                nodes = self.nodes()
            except CaptureError:
                time.sleep(0.5)
                continue
            for n in nodes:
                if n["package"] == PACKAGE and label in (n["text"], n["desc"]):
                    return n
            if scroll:
                self.swipe(900)
            time.sleep(0.5)
        raise CaptureError(f"an expected element did not appear within {timeout}s")

    def tap(self, label, **kwargs):
        x, y = self.find(label, **kwargs)["centre"]
        self.adb("shell", "input", "tap", str(x), str(y))

    def swipe(self, distance):
        # Slow, fling-free: the list stops where the finger stops.
        self.adb("shell", "input", "swipe", "540", "1800", "540", str(1800 - distance), "1500")

    def type_into(self, index, text):
        fields = [n for n in self.nodes() if n["class"] == "android.widget.EditText"]
        if len(fields) <= index:
            raise CaptureError("the sign-in fields are not on screen")
        x, y = fields[index]["centre"]
        self.adb("shell", "input", "tap", str(x), str(y))
        self.adb("shell", "input", "text", text)

    def back(self):
        self.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(1.5)

    def require_foreground(self):
        resumed = resumed_activities(self.adb("shell", "dumpsys", "activity", "activities").stdout.decode(errors="replace"))
        if not resumed or any(c not in (f"{PACKAGE}/.MainActivity", f"{PACKAGE}/{PACKAGE}.MainActivity") for c in resumed):
            raise CaptureError("Giftiary's activity is not the resumed one, or that cannot be told")

    def shot(self, folder, name, expect):
        """Saves the screen only between two fresh checks that both show it in front and nothing sensitive."""
        require_screen(self.nodes(), expect)
        self.require_foreground()
        png = self.adb("exec-out", "screencap", "-p").stdout
        require_screen(self.nodes(), expect)
        self.require_foreground()
        require_raw_png(png)
        path = os.path.join(folder, name + ".png")
        with open(path, "xb") as f:
            f.write(png)
        return hashlib.sha256(png).hexdigest()

    def clean_status_bar(self):
        self.adb("shell", "settings", "put", "global", "sysui_demo_allowed", "1")
        for command in (["enter"], ["clock", "-e", "hhmm", "0941"],
                        ["network", "-e", "wifi", "show", "-e", "level", "4", "-e", "fully", "true"],
                        ["network", "-e", "mobile", "show", "-e", "level", "4", "-e", "datatype", "none"],
                        ["battery", "-e", "level", "100", "-e", "plugged", "false"],
                        ["notifications", "-e", "visible", "false"]):
            self.adb("shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", *command)


def parse_nodes(xml):
    """Nodes of a uiautomator dump; refuses anything that is not a complete, non-empty hierarchy."""
    if "<hierarchy" not in xml:
        raise CaptureError("the UI dump is missing or incomplete")
    try:
        root = ET.fromstring(xml[xml.index("<"):])
    except ET.ParseError:
        raise CaptureError("the UI dump cannot be parsed")
    if root.tag != "hierarchy":
        raise CaptureError("the UI dump is not a window hierarchy")
    found = []
    for n in root.iter("node"):
        bounds = re.findall(r"\d+", n.get("bounds") or "")
        if len(bounds) != 4:
            raise CaptureError("the UI dump has a node without bounds")
        x1, y1, x2, y2 = (int(v) for v in bounds)
        found.append({"text": n.get("text") or "", "desc": n.get("content-desc") or "", "class": n.get("class"),
                      "package": n.get("package") or "", "centre": ((x1 + x2) // 2, (y1 + y2) // 2)})
    if not found:
        raise CaptureError("the UI dump is empty")
    return found


def require_screen(nodes, expect):
    """Only Giftiary's window is dumped, every piece of the screen's evidence is a Giftiary node, and
    nothing must-not-publish is visible."""
    if any(n["package"] != PACKAGE for n in nodes):
        raise CaptureError("something other than Giftiary is on screen")
    for text in expect:
        if not any(text in (n["text"], n["desc"]) for n in nodes):
            raise CaptureError("the screen is not the expected one")
    if sensitive_text([v for n in nodes for v in (n["text"], n["desc"])]):
        raise CaptureError("the screen shows text that must not be published; nothing saved")


def require_raw_png(data):
    if not data.startswith(b"\x89PNG\r\n\x1a\n"):
        raise CaptureError("the screenshot is not a PNG")
    try:
        with Image.open(io.BytesIO(data)) as image:
            image.load()
            size = image.size
    except Exception:
        raise CaptureError("the screenshot cannot be decoded")
    if size != RAW_SIZE:
        raise CaptureError(f"the screenshot is {size}, expected {RAW_SIZE}")


def new_run():
    """A fresh run folder; earlier runs are never written to or mixed in."""
    run = os.path.join(RUNS, datetime.datetime.now().strftime("%Y%m%d-%H%M%S"))
    os.makedirs(os.path.join(run, "raw"))  # fails if it exists
    return run


def capture(argv):
    safety.require_opt_in(argv)
    serial = next((a.split("=", 1)[1] for a in argv if a.startswith("--serial=")), None)
    commit = next((a.split("=", 1)[1] for a in argv if a.startswith("--commit=")), None)
    if not serial:
        raise SystemExit("Pass --serial=emulator-NNNN of the disposable GiftiaryStoreShots AVD.")
    settings = stack.status()
    apk, provenance = build.verified_apk(commit, settings["publishable"])
    device = Device(serial)
    with open(seed.MANIFEST, encoding="utf-8") as f:
        seeded = json.load(f)
    device_day = device.adb("shell", "date", "+%F").stdout.decode().strip()
    if device_day != seeded["today"]:
        raise SystemExit(f"The emulator's date is {device_day}, the fixture was seeded for {seeded['today']}. "
                         "Re-seed on the capture day; the tool does not change clocks.")
    run = new_run()
    shots = {}
    try:
        device.require_identity()
        if b"Success" not in device.adb("install", "-r", apk).stdout:
            raise CaptureError("the APK was not installed")
        users = seed.http("GET", f"{settings['url']}/auth/v1/admin/users?per_page=1000", settings["secret"])["users"]
        user_ids = {u["email"]: u["id"] for u in users}
        for lang in LANGS:
            shots[lang] = capture_language(device, settings, user_ids, lang, os.path.join(run, "raw", lang))
    except CaptureError as error:
        raise SystemExit(f"Capture stopped: {error}. The run {run} is incomplete and will not be composed.")
    manifest = {"complete": True, "commit": provenance["commit"], "apk_sha256": provenance["apk_sha256"],
                "backend": provenance["backend"], "fixture_day": seeded["today"], "photos": seeded["photos"],
                "serial": serial, "locales": {lang: LOCALE_TAG[lang] for lang in LANGS}, "shots": shots}
    with open(os.path.join(run, "capture.json"), "x", encoding="utf-8") as f:
        json.dump(manifest, f, indent=2)
    print(f"Captured {len(SCREENS)} screens in HU and EN to {run}. Review every image by eye before use.")


def capture_language(device, settings, user_ids, lang, folder):
    t, d = strings(lang), fixture.TEXT[lang]
    email = fixture.ACCOUNTS[fixture.LENA[lang]][0]
    password = secrets.token_urlsafe(24)
    seed.http("PUT", f"{settings['url']}/auth/v1/admin/users/{user_ids[email]}", settings["secret"], {"password": password})
    os.makedirs(folder)
    shots = {}

    device.require_identity()
    if b"Success" not in device.adb("shell", "pm", "clear", PACKAGE).stdout:
        raise CaptureError("the app data was not cleared")
    device.adb("shell", "cmd", "locale", "set-app-locales", PACKAGE, "--locales", LOCALE_TAG[lang])
    started = device.adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity").stdout
    if b"Status: ok" not in started or b"Error" in started:
        raise CaptureError("the app did not start")
    device.tap(t["onboarding_skip"])
    device.find(t["auth_sign_in"])
    device.type_into(0, email)
    device.type_into(1, password)
    device.tap(t["auth_sign_in"])
    device.find("Alex", timeout=60)
    device.clean_status_bar()
    time.sleep(4)
    shots["04-home"] = device.shot(folder, "04-home", evidence("04-home", t, d))

    device.tap(t["gifts_title"])
    device.find(d["candle"])
    time.sleep(2)
    shots["01-gifts"] = device.shot(folder, "01-gifts", evidence("01-gifts", t, d))
    device.tap(d["mug"])
    time.sleep(2.5)
    shots["07-gift"] = device.shot(folder, "07-gift", evidence("07-gift", t, d))
    device.back()

    device.tap(t["people_title"])
    device.tap("Alex")
    edit = t["person_detail_edit"].replace("%1$s", "Alex")
    device.find(edit)
    device.swipe(300)
    time.sleep(2)
    shots["02-person"] = device.shot(folder, "02-person", evidence("02-person", t, d))
    device.tap(d["workshop"], scroll=True)
    device.find(t["gift_idea_status"])
    time.sleep(2)
    shots["05-idea"] = device.shot(folder, "05-idea", evidence("05-idea", t, d))
    device.back()

    device.tap(t["nav_lists"])
    device.tap(d["alex_list"], scroll=True)
    # The guest view is computed by the server; it is ready once Lena's own reservation shows.
    device.find(t["shared_wish_getting"], timeout=30)
    time.sleep(2)
    shots["03-shared-list"] = device.shot(folder, "03-shared-list", evidence("03-shared-list", t, d))
    device.back()

    device.tap(d["lena_list"], scroll=True)
    # The owner's sharing screen: members and open invites, never a token. "Share link" is not tapped.
    device.tap(t["wishlist_sharing"])
    device.find(t["wishlist_access_members"], timeout=30)
    time.sleep(2)
    shots["06-sharing"] = device.shot(folder, "06-sharing", evidence("06-sharing", t, d))
    if set(shots) != set(SCREENS):
        raise CaptureError("not every screen was captured")
    return shots
