"""Optional, externally supplied photos for the fictional dataset.

Nothing here ships and no photo is committed. A folder is used only if its photos.json says the
owner approved these exact files for Play screenshots:

    {"approved_for_play": true, "approval": "who and when", "files": {"alex": "alex.jpg", "candle": "candle.jpg"}}

Keys are fixture.PHOTO_KEYS; any key left out shows the app's own fallback (monogram or gift glyph).
Each file is decoded, checked and re-encoded as a plain JPEG, which drops EXIF and other metadata.
"""
import io
import json
import os

from PIL import Image

import fixture

MAX_BYTES = 10 * 1024 * 1024
MIN_SIDE = 400
MAX_SIDE = 2048


def load(folder):
    with open(os.path.join(folder, "photos.json"), encoding="utf-8") as f:
        manifest = json.load(f)
    if manifest.get("approved_for_play") is not True or not str(manifest.get("approval", "")).strip():
        raise SystemExit("photos.json does not record the owner's approval of these photos for Play.")
    files = manifest.get("files", {})
    unknown = sorted(set(files) - set(fixture.PHOTO_KEYS))
    if unknown:
        raise SystemExit(f"photos.json names unknown photos: {', '.join(unknown)}")
    return {key: clean(os.path.join(folder, name), folder) for key, name in files.items()}


def clean(path, folder):
    real = os.path.realpath(path)
    if os.path.dirname(real) != os.path.realpath(folder):
        raise SystemExit(f"{path} is not directly inside {folder}")
    if os.path.getsize(real) > MAX_BYTES:
        raise SystemExit(f"{path} is larger than {MAX_BYTES // (1024 * 1024)} MB")
    with Image.open(real) as image:
        if image.format not in ("JPEG", "PNG"):
            raise SystemExit(f"{path} is {image.format}, not JPEG or PNG")
        image.load()
        if min(image.size) < MIN_SIDE:
            raise SystemExit(f"{path} is smaller than {MIN_SIDE} px on a side")
        picture = image.convert("RGB")
    picture.thumbnail((MAX_SIDE, MAX_SIDE))
    out = io.BytesIO()
    picture.save(out, "JPEG", quality=90)
    return out.getvalue()
