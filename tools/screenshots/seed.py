"""Creates the fictional accounts and dataset on the isolated stack through its real API.

Accounts are made with the local Auth admin API (example.com, confirmed, a fresh random password
that is never printed or stored). Every row is then inserted, and every invite, join and reservation
made, as that account's own user through REST and RPC, so RLS and the backend rules apply.
"""
import datetime
import json
import os
import re
import secrets
import urllib.error
import urllib.parse
import urllib.request

import fixture
import photos
import safety
import stack

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "out")
MANIFEST = os.path.join(OUT, "fixture.json")


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise safety.SafetyError(f"the local API answered with a redirect ({code}); nothing follows it")


def _opener():
    # No proxy from the environment or the system, no redirect: a request reaches the checked origin or fails.
    return urllib.request.build_opener(urllib.request.ProxyHandler({}), _NoRedirect)


def label(method, url):
    """A safe name for a request in messages: no query, no ids, no keys."""
    path = urllib.parse.urlsplit(url).path
    return f"{method} " + re.sub(r"/[0-9a-f-]{32,}(\.jpg)?", "/…", path)


def http(method, url, key, body=None, token=None, content_type="application/json", extra=None):
    """The only way the tooling talks HTTP: to the isolated stack's API, nowhere else."""
    safety.require_local_url(url)
    data = body if isinstance(body, bytes) or body is None else json.dumps(body).encode()
    headers = {"apikey": key, "Authorization": f"Bearer {token or key}", "Content-Type": content_type, **(extra or {})}
    request = urllib.request.Request(url, method=method, data=data, headers=headers)
    try:
        with _opener().open(request, timeout=30) as response:
            if response.geturl() != url:
                raise safety.SafetyError("the response came from another URL")
            text = response.read().decode() or "null"
            return json.loads(text) if response.headers.get_content_type() == "application/json" else text
    except urllib.error.HTTPError as error:
        # Only the status and a short error code: response bodies can echo tokens or account data.
        try:
            code = json.loads(error.read().decode()).get("code")
        except (ValueError, AttributeError):
            code = None
        detail = f" ({code})" if isinstance(code, str) and re.fullmatch(r"[A-Za-z0-9_]{1,24}", code) else ""
        raise SystemExit(f"{label(method, url)} failed: HTTP {error.code}{detail}")
    except urllib.error.URLError:
        raise SystemExit(f"{label(method, url)} failed: the isolated stack did not answer")


def sign_in(url, publishable, email, password):
    session = http("POST", f"{url}/auth/v1/token?grant_type=password", publishable, {"email": email, "password": password})
    return session["access_token"], session["user"]["id"]


def create_accounts(url, secret, publishable):
    existing = http("GET", f"{url}/auth/v1/admin/users?per_page=1000", secret)
    taken = {u["email"] for u in existing.get("users", [])}
    clash = sorted(taken & {email for email, _ in fixture.ACCOUNTS.values()})
    if clash:
        raise SystemExit(f"The screenshot accounts already exist ({', '.join(clash)}). "
                         f"Reset the isolated stack first: `stack-reset {safety.OPT_IN}`.")
    sessions = {}
    for account, (email, name) in fixture.ACCOUNTS.items():
        password = secrets.token_urlsafe(24)
        http("POST", f"{url}/auth/v1/admin/users", secret,
             {"email": email, "password": password, "email_confirm": True, "user_metadata": {"display_name": name}})
        sessions[account] = sign_in(url, publishable, email, password)
    return sessions


def seed(argv):
    photo_dir = next((a.split("=", 1)[1] for a in argv if a.startswith("--photos=")), None)
    approved = photos.load(photo_dir) if photo_dir else {}
    # Provenance before any admin write: the verified isolated workdir, its status and container labels.
    settings = stack.status()
    url, publishable = settings["url"], settings["publishable"]
    safety.require_local_api(url)
    today = datetime.date.today()
    sessions = create_accounts(url, settings["secret"], publishable)

    token = None
    for account, kind, target, payload in fixture.plan(today):
        access, user_id = sessions[account]
        if kind == "insert":
            values = dict(payload)
            photo = values.pop("photo", None)
            values["owner_user_id"] = user_id
            if photo in approved:
                values["photo_path"] = f"{user_id}/{fixture.new_id()}.jpg"
                http("POST", f"{url}/storage/v1/object/gift-photos/{values['photo_path']}", publishable,
                     approved[photo], token=access, content_type="image/jpeg")
            http("POST", f"{url}/rest/v1/{target}", publishable, values, token=access,
                 extra={"Prefer": "return=minimal"})
        else:
            args = dict(payload)
            if args.get("p_token") == "<from previous>":
                args["p_token"], token = token, None
            result = http("POST", f"{url}/rest/v1/rpc/{target}", publishable, args, token=access)
            if target == "create_wishlist_invite":
                token = result["token"]
    os.makedirs(OUT, exist_ok=True)
    with open(MANIFEST, "w", encoding="utf-8") as f:
        json.dump({"today": today.isoformat(), "photos": sorted(approved)}, f)
    print(f"Seeded the fictional dataset for {today.isoformat()} "
          f"({len(approved)} approved photos, {len(fixture.PHOTO_KEYS) - len(approved)} fallbacks).")
