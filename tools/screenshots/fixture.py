"""The fictional store-screenshot dataset, as plain data plus the API operations that create it.

Everything is invented: names, example.com addresses, example.com links. Dates are relative to the
capture day, so Coming up always shows Alex's birthday about three weeks ahead and Nora's name day
within the window, and there is no Christmas (Play asks for evergreen screenshots).

The operations go through the real REST and RPC API as each user (see seed.py), so row-level
security, the sync ledger and the reservation rules apply exactly as for the app.
"""
import datetime
import uuid

ACCOUNTS = {
    "lena-hu": ("lena.hu@example.com", "Lena"),
    "lena-en": ("lena.en@example.com", "Lena"),
    "alex": ("alex@example.com", "Alex"),
    "sam": ("sam@example.com", "Sam"),
}
LENA = {"hu": "lena-hu", "en": "lena-en"}
CURRENCY = {"hu": "HUF", "en": "EUR"}
BIRTHDAY_AHEAD = 21
NAME_DAY_AHEAD = 9

TEXT = {
    "hu": {
        "friend": "Barát", "sister": "Testvérem",
        "workshop": "Kerámia workshop", "workshop_note": "Szombat délelőtt, kettőnknek",
        "board_game": "Társasjáték", "candle": "Illatgyertya-készlet", "mug": "Kézműves bögre",
        "scarf": "Kötött sál",
        "alex_list": "Szülinapi kívánságok", "lena_list": "Kívánságaim",
        "alex_wishes": ["Akvarellfesték-készlet", "Vezeték nélküli fejhallgató", "Túrakönyv"],
        "lena_wishes": ["Teáskanna", "Futócipő", "Fényképalbum"],
    },
    "en": {
        "friend": "Friend", "sister": "Sister",
        "workshop": "Pottery workshop", "workshop_note": "Saturday morning, for the two of us",
        "board_game": "Board game", "candle": "Scented candle set", "mug": "Handmade mug",
        "scarf": "Knitted scarf",
        "alex_list": "Birthday wishes", "lena_list": "My wishes",
        "alex_wishes": ["Watercolour paint set", "Wireless headphones", "Hiking guidebook"],
        "lena_wishes": ["Teapot", "Running shoes", "Photo album"],
    },
}
# Prices in minor units: HUF has none in the app's usage, EUR has cents.
PRICES = {
    "hu": {"workshop": 18000, "board_game": 12990, "candle": 9500, "alex_wishes": [8990, 24990, 5490], "lena_wishes": [7990, 32990, 6490]},
    "en": {"workshop": 4500, "board_game": 3500, "candle": 2800, "alex_wishes": [2400, 6900, 1800], "lena_wishes": [2200, 8900, 1900]},
}
# Optional owner-approved photos (see photos.py), by these keys.
PHOTO_KEYS = ("alex", "nora", "candle", "mug", "workshop", "alex_wish_0", "alex_wish_1", "alex_wish_2",
              "lena_wish_0", "lena_wish_1", "lena_wish_2")


def ahead(today, days):
    """A day and month `days` after today; 29 February moves to 1 March so every year has it."""
    day = today + datetime.timedelta(days=days)
    if (day.month, day.day) == (2, 29):
        day += datetime.timedelta(days=1)
    return day


def last_occurrence(today, month, day):
    """The most recent past date with this month and day (the gift was given last time)."""
    year = today.year if (month, day) < (today.month, today.day) else today.year - 1
    return datetime.date(year, month, day)


def new_id():
    return str(uuid.uuid4())


def row(**values):
    return {"id": new_id(), "last_mutation_id": new_id(), **values}


def plan(today):
    """The operations, in order, as (account, kind, target, payload) tuples.

    kind is "insert" (REST insert into a table) or "rpc"; payload values may reference earlier rows
    by their ids. Invite tokens are never part of the plan: seed.py passes them from one call to the
    next in memory only.
    """
    birthday = ahead(today, BIRTHDAY_AHEAD)
    name_day = ahead(today, NAME_DAY_AHEAD)
    ops = []
    for lang in ("hu", "en"):
        t, p, cur, lena = TEXT[lang], PRICES[lang], CURRENCY[lang], LENA[lang]
        alex = row(name="Alex", relationship=t["friend"], photo="alex")
        nora = row(name="Nora", relationship=t["sister"], photo="nora")
        alex_birthday = row(person_id=alex["id"], type="BIRTHDAY", title=None, day=birthday.day,
                            month=birthday.month, year=None, repeats_yearly=True)
        nora_name_day = row(person_id=nora["id"], type="NAME_DAY", title=None, day=name_day.day,
                            month=name_day.month, year=None, repeats_yearly=True)
        ops += [(lena, "insert", "people", alex), (lena, "insert", "people", nora),
                (lena, "insert", "occasions", alex_birthday), (lena, "insert", "occasions", nora_name_day)]
        ops += [
            (lena, "insert", "gift_ideas", row(
                recipient_person_id=alex["id"], occasion_id=alex_birthday["id"], name=t["workshop"], status="PLANNED",
                estimated_price_amount_minor=p["workshop"], estimated_price_currency_code=cur,
                product_url="https://example.com/workshop", note=t["workshop_note"], photo="workshop")),
            (lena, "insert", "gift_ideas", row(
                recipient_person_id=alex["id"], occasion_id=None, name=t["board_game"], status="IDEA",
                estimated_price_amount_minor=p["board_game"], estimated_price_currency_code=cur)),
            (lena, "insert", "gifts", row(
                direction="GIVEN", giver_person_id=None, recipient_person_id=alex["id"], occasion_id=alex_birthday["id"],
                name=t["candle"], given_at=last_occurrence(today, birthday.month, birthday.day).isoformat(),
                price_amount_minor=p["candle"], price_currency_code=cur, photo="candle")),
            (lena, "insert", "gifts", row(
                direction="RECEIVED", giver_person_id=nora["id"], recipient_person_id=None, occasion_id=None,
                name=t["mug"], given_at=(today - datetime.timedelta(days=75)).isoformat(), photo="mug")),
            (lena, "insert", "gifts", row(
                direction="GIVEN", giver_person_id=None, recipient_person_id=nora["id"], occasion_id=nora_name_day["id"],
                name=t["scarf"], given_at=last_occurrence(today, name_day.month, name_day.day).isoformat())),
        ]

        # Alex's own list in this language, shared with Lena and Sam through real invites. Lena reserves
        # one wish, Sam another, one stays available: Lena's guest view shows all three states.
        alex_list = row(person_id=None, name=t["alex_list"])
        alex_wishes = [row(wishlist_id=alex_list["id"], name=name, estimated_price_amount_minor=price,
                           estimated_price_currency_code=cur, photo=f"alex_wish_{i}")
                       for i, (name, price) in enumerate(zip(t["alex_wishes"], p["alex_wishes"]))]
        ops.append(("alex", "insert", "wishlists", alex_list))
        ops += [("alex", "insert", "wishes", w) for w in alex_wishes]
        ops += [("alex", "rpc", "create_wishlist_invite", {"p_wishlist_id": alex_list["id"]}),
                (lena, "rpc", "redeem_wishlist_invite", {"p_token": "<from previous>"}),
                (lena, "rpc", "reserve_wish", {"p_wish_id": alex_wishes[1]["id"]}),
                ("alex", "rpc", "create_wishlist_invite", {"p_wishlist_id": alex_list["id"]}),
                ("sam", "rpc", "redeem_wishlist_invite", {"p_token": "<from previous>"}),
                ("sam", "rpc", "reserve_wish", {"p_wish_id": alex_wishes[2]["id"]})]

        # Lena's own list: Sam joined through a link, and one more link is open. Nobody reserves on it,
        # and the owner would not be told anyway. No email invites: they would queue a real email.
        lena_list = row(person_id=None, name=t["lena_list"])
        ops.append((lena, "insert", "wishlists", lena_list))
        ops += [(lena, "insert", "wishes", row(wishlist_id=lena_list["id"], name=name, estimated_price_amount_minor=price,
                                               estimated_price_currency_code=cur, photo=f"lena_wish_{i}"))
                for i, (name, price) in enumerate(zip(t["lena_wishes"], p["lena_wishes"]))]
        ops += [(lena, "rpc", "create_wishlist_invite", {"p_wishlist_id": lena_list["id"]}),
                ("sam", "rpc", "redeem_wishlist_invite", {"p_token": "<from previous>"}),
                (lena, "rpc", "create_wishlist_invite", {"p_wishlist_id": lena_list["id"]})]
    return ops
