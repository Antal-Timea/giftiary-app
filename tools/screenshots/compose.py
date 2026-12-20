"""Composes store images from raw captures: a headline band above the real screen, nothing else.

Only a complete capture run whose 14 files still match its manifest is composed. The capture is only
scaled uniformly (and, in the experimental "large" layout, cropped at the bottom); no pixel of the
app UI is retouched. Output: 1080 x 1920 RGB PNG (24-bit, no alpha) in <run>/composed/<layout>/<lang>/,
git-ignored. `compose --compare` also writes thumbnail sheets of both layouts for the reviewer.
Baseline is the default; "large" is experimental and is not approved for export until a human has
checked on the real captures that the cropped bottom holds no content that matters.
"""
import datetime
import hashlib
import json
import os
import re
import sys

from PIL import Image, ImageDraw, ImageFont

import safety
import stack

HERE = os.path.dirname(os.path.abspath(__file__))
RUNS = os.path.join(HERE, "out", "runs")
LANGS = ("hu", "en")
FONT = os.path.join(stack.REPO, "giftiary-android", "app", "src", "main", "res", "font", "lora.ttf")

WIDTH, HEIGHT = 1080, 1920
BAND = 320  # headline band: 16.7% of the image, under Play's 20% tagline guidance
MARGIN = 72
IVORY = (0xFB, 0xF7, 0xEE)
TEAL = (0x17, 0x42, 0x3E)  # 10.42:1 on ivory
BORDER = (0xE6, 0xDF, 0xCF)
HEADLINE_SIZE = 64
MAX_LINES = 2
MAX_BYTES = 8 * 1024 * 1024
ALT_MAX = 140

# scale of the 1080 x 2400 capture, and how many raw pixels to drop from its bottom.
LAYOUTS = {
    "baseline": {"scale": 2 / 3, "crop_bottom": 0},  # the whole screen, 720 px wide
    # Experimental: 864 px wide. The bottom 400 raw px hold the gesture area and the app's bottom bar,
    # and on some screens real content; not for export until checked by eye on the real captures.
    "large": {"scale": 0.8, "crop_bottom": 400, "experimental": True},
}

# Headlines and alt texts (docs/audit/2026-12-11-u3.3-screenshot-plan.md F1/F4). HU #3 follows the
# reviewer's preferred simple benefit; confirm it against the real screen before export.
TEXT = {
    "01-gifts": {"en": ("Remember who gave what", "Giftiary gift diary: gifts given to and received from friends and family, each with a photo"),
                 "hu": ("Emlékezz, ki mit adott", "Giftiary ajándéknapló: barátoknak adott és tőlük kapott ajándékok, mindegyik fotóval")},
    "02-person": {"en": ("Ready for the next birthday", "Alex's page in Giftiary: birthday countdown and saved gift ideas with a Plan gift button"),
                  "hu": ("Készülj a következő születésnapra", "Alex adatlapja a Giftiaryben: visszaszámlálás a születésnapig és elmentett ajándékötletek")},
    "03-shared-list": {"en": ("Reserve a wish, keep the surprise", "A shared birthday wishlist seen by a guest: one wish available, one reserved by them, one by someone else"),
                       "hu": ("A meglepetés megmarad", "Megosztott szülinapi kívánságlista egy meghívott szemével: szabad, általa és más által lefoglalt kívánság")},
    "04-home": {"en": ("Upcoming occasions at a glance", "Giftiary home screen with upcoming birthdays and name days"),
                "hu": ("Közelgő alkalmak egy pillantásra", "A Giftiary kezdőképernyője a közelgő születésnapokkal és névnapokkal")},
    "05-idea": {"en": ("Save your own gift ideas", "A saved gift idea marked Planned, with a photo, an estimated price and a link"),
                "hu": ("Gyűjtsd a saját ajándékötleteidet", "Egy Tervezett állapotú ajándékötlet fotóval, becsült árral és linkkel")},
    "06-sharing": {"en": ("Invite family with a link", "Sharing your own wishlist by link; you won't see what guests reserve"),
                   "hu": ("Hívd meg a családot egy linkkel", "Saját kívánságlista megosztása linkkel; nem látod, mit foglalnak le")},
    "07-gift": {"en": ("Keep the story behind each gift", "A received gift with its photo, who it was from and the occasion"),
                "hu": ("Őrizd meg az ajándékok történetét", "Egy kapott ajándék fotóval, ajándékozóval és alkalommal")},
}


def font(size=HEADLINE_SIZE):
    face = ImageFont.truetype(FONT, size)
    face.set_variation_by_name("SemiBold")
    return face


def wrap(text, face, width=WIDTH - 2 * MARGIN):
    """Greedy word wrap; raises if the headline needs more than MAX_LINES lines."""
    lines, line = [], ""
    for word in text.split():
        candidate = f"{line} {word}".strip()
        if face.getlength(candidate) <= width:
            line = candidate
        else:
            if not line:
                raise SystemExit(f"{word!r} is wider than the headline area")
            lines.append(line)
            line = word
    lines.append(line)
    if len(lines) > MAX_LINES:
        raise SystemExit(f"Headline {text!r} needs {len(lines)} lines; at most {MAX_LINES} fit the band")
    return lines


def compose(raw, headline, layout="baseline"):
    spec = LAYOUTS[layout]
    if raw.size != (1080, 2400):
        raise SystemExit(f"Raw capture is {raw.size}, expected 1080 x 2400 from the GiftiaryStoreShots AVD")
    screen = raw.convert("RGB").crop((0, 0, 1080, 2400 - spec["crop_bottom"]))
    size = (round(screen.width * spec["scale"]), round(screen.height * spec["scale"]))
    screen = screen.resize(size, Image.LANCZOS)
    if screen.height > HEIGHT - BAND:
        raise SystemExit(f"Layout {layout!r} does not fit below the band")
    canvas = Image.new("RGB", (WIDTH, HEIGHT), IVORY)
    x, y = (WIDTH - screen.width) // 2, HEIGHT - screen.height
    canvas.paste(screen, (x, y))
    draw = ImageDraw.Draw(canvas)
    draw.rectangle((x - 2, y - 2, x + screen.width + 1, HEIGHT), outline=BORDER, width=2)
    face = font()
    lines = wrap(headline, face)
    line_height = round(HEADLINE_SIZE * 1.25)
    top = (BAND - line_height * len(lines)) // 2
    for i, line in enumerate(lines):
        draw.text((MARGIN, top + i * line_height), line, font=face, fill=TEAL)
    return canvas


# What device.capture records; composition refuses a manifest that does not say exactly this.
LOCALES = {"hu": "hu-HU", "en": "en-US"}


def require_provenance(manifest):
    """The capture manifest names a real build, the isolated backend, a fixture day and the two locales.

    Hashes guard against accidental mixing or corruption, not against someone forging a run: the
    human review of every image remains mandatory."""
    checks = {
        "commit": lambda v: isinstance(v, str) and re.fullmatch(r"[0-9a-f]{40}", v),
        "apk_sha256": lambda v: isinstance(v, str) and re.fullmatch(r"[0-9a-f]{64}", v),
        "backend": lambda v: v == safety.EMULATOR_API,
        "fixture_day": lambda v: isinstance(v, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}", v)
                                 and datetime.date.fromisoformat(v),
        "locales": lambda v: v == LOCALES,
        "serial": lambda v: isinstance(v, str) and re.fullmatch(r"emulator-\d+", v),
    }
    for field, valid in checks.items():
        try:
            ok = valid(manifest.get(field))
        except ValueError:
            ok = False
        if not ok:
            raise SystemExit(f"The capture manifest's {field} is missing or not what a capture records.")


def verified_run(argv):
    """A capture run that finished, with every one of its 14 raw files unchanged since capture."""
    name = next((a.split("=", 1)[1] for a in argv if a.startswith("--run=")), None)
    if not name or not re.fullmatch(r"\d{8}-\d{6}", name):
        raise SystemExit("Pass --run=<YYYYMMDD-HHMMSS>, the folder name of a complete capture under out/runs.")
    run = os.path.join(RUNS, name)
    if not os.path.isdir(run):
        raise SystemExit(f"{run} does not exist.")
    try:
        with open(os.path.join(run, "capture.json"), encoding="utf-8") as f:
            manifest = json.load(f)
    except (OSError, ValueError):
        raise SystemExit(f"{run} has no readable capture manifest; it is not a complete run.")
    shots = manifest.get("shots", {})
    if manifest.get("complete") is not True or set(shots) != set(LANGS):
        raise SystemExit(f"{run} is not a complete capture.")
    require_provenance(manifest)
    for lang in LANGS:
        if set(shots[lang]) != set(TEXT):
            raise SystemExit(f"{run} lacks some {lang} screens.")
        folder = os.path.join(run, "raw", lang)
        if sorted(os.listdir(folder)) != sorted(f"{n}.png" for n in TEXT):
            raise SystemExit(f"{folder} holds files that are not part of the capture.")
        for name_, digest in shots[lang].items():
            path = os.path.join(folder, name_ + ".png")
            safety.require_real_path(path)  # covers the run and raw folders above it too
            with open(path, "rb") as f:
                if hashlib.sha256(f.read()).hexdigest() != digest:
                    raise SystemExit(f"{lang}/{name_}.png changed after the capture.")
    return run


def run(argv):
    layout = next((a.split("=", 1)[1] for a in argv if a.startswith("--layout=")), "baseline")
    if layout not in LAYOUTS:
        raise SystemExit(f"Unknown layout {layout!r}; one of {', '.join(LAYOUTS)}")
    capture = verified_run(argv)
    target = os.path.join(capture, "composed", ("experimental-" if LAYOUTS[layout].get("experimental") else "") + layout)
    if os.path.lexists(target):
        raise SystemExit(f"{target} exists; delete it to compose again.")
    for lang in LANGS:
        folder = os.path.join(target, lang)
        os.makedirs(folder)
        for name, texts in TEXT.items():
            with Image.open(os.path.join(capture, "raw", lang, name + ".png")) as raw:
                image = compose(raw, texts[lang][0], layout)
            image.save(os.path.join(folder, f"play-phone-{name}-{lang}.png"), "PNG")
    if "--compare" in argv:
        compare_sheets(capture)
    check(target)
    if LAYOUTS[layout].get("experimental"):
        print("The large layout is experimental: not for export until its cropped bottom is reviewed by eye.")


def compare_sheets(capture):
    """Both layouts side by side at about Play thumbnail width (270 px), for the reviewer."""
    for lang in LANGS:
        sheet = Image.new("RGB", (len(TEXT) * 290, 2 * 500), IVORY)
        for row, layout in enumerate(LAYOUTS):
            for col, name in enumerate(TEXT):
                with Image.open(os.path.join(capture, "raw", lang, name + ".png")) as raw:
                    small = compose(raw, TEXT[name][lang][0], layout).resize((270, 480), Image.LANCZOS)
                sheet.paste(small, (10 + col * 290, 10 + row * 500))
        sheet.save(os.path.join(capture, "composed", f"compare-{lang}.png"), "PNG")


def problems(path):
    """What makes a composed file unfit for Play's phone screenshot requirements, if anything."""
    found = []
    with Image.open(path) as image:
        if image.format != "PNG" or image.mode != "RGB":
            found.append(f"{image.format} {image.mode}, expected PNG RGB (24-bit, no alpha)")
        if image.size != (WIDTH, HEIGHT):
            found.append(f"{image.size}, expected {WIDTH} x {HEIGHT}")
        if max(image.size) > 2.3 * min(image.size) or not 320 <= min(image.size) <= max(image.size) <= 3840:
            found.append("outside Play's 320-3840 px or 2.3:1 limits")
    if os.path.getsize(path) > MAX_BYTES:
        found.append("larger than 8 MB")
    return found


def check(folder):
    bad = {}
    for root, _, files in os.walk(folder):
        for name in files:
            if name.endswith(".png"):
                path = os.path.join(root, name)
                if problems(path):
                    bad[path] = problems(path)
    for name, texts in TEXT.items():
        for lang, (_, alt) in texts.items():
            if len(alt) > ALT_MAX:
                bad[f"alt {name} {lang}"] = [f"{len(alt)} characters, over {ALT_MAX}"]
    for path, issues in bad.items():
        print(f"{path}: {'; '.join(issues)}", file=sys.stderr)
    if bad:
        raise SystemExit("Some outputs do not meet the requirements.")
    print(f"All composed images in {folder} meet the format checks; alt texts are within {ALT_MAX}.")
