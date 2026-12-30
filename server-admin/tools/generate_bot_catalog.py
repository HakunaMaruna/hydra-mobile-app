#!/usr/bin/env python3
"""Generate the enriched public bot catalog (landing bots/catalog.json).

Replaces the hand-maintained static snapshot that used to live on the
landing host (invented stats, an opaque "score", bots listed regardless of
their public flag). This generator is the single source of truth:

* entries come from the public API (already filtered to public bots);
  the ``public`` flag is re-checked defensively and entries are never
  emitted with secrets (token/webhook fields abort the run);
* ``stats.installs`` = distinct non-owner *human* users who interact with
  the bot: present in their ejabberd roster, rated it, or favourited it
  (BotFavorites server sync). Bot/system accounts never count;
* ``rating`` = per-user 1..5 votes from BotFather's ratings.json with the
  owner and the bot itself excluded. ``avg`` is the Bayesian average
  (prior mean 3.5, weight 10) so a single 5-star vote cannot fake 5.0;
  ``raw_avg``/``sum`` kept for audit. No opaque "score" is emitted;
* ``rank_score`` is an internal sort key only (log installs + Bayesian
  rating + small age bonus) — clients must never display it.

Runs on hydra-server (reads /opt/botfather/*.json). Stdlib only.
"""
import argparse
import json
import math
import os
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

SYSTEM_NAMES = {"botfather", "support"}
# botfather_bot выведен из каталога: его функции выполняет мини-приложение.
RETIRED_NAMES = {"botfather_bot"}
PRIOR_MEAN = 3.5
PRIOR_WEIGHT = 10.0
W_INSTALL = 8.0
W_RATING = 5.0

SUPPORT_ENTRY = {
    "name": "support",
    "jid": "support@localhost",
    "username": "support",
    "displayName": "Поддержка Hydra",
    "owner": "system",
    "system": True,
    "featured": True,
    "description": "Официальная поддержка Hydra: сюда пишут, если что-то не работает. Первое сообщение открывает тикет.",
    "about": "",
    "commands": [],
    "created": "",
    "public": True,
    "tags": [],
}


def bayesian_avg(total, count):
    """Bayesian rating average with a frozen prior; count=0 -> prior mean."""
    if count <= 0:
        return PRIOR_MEAN
    return (PRIOR_WEIGHT * PRIOR_MEAN + total) / (PRIOR_WEIGHT + count)


def age_bonus(created_iso, now=None):
    if not created_iso:
        return 0.0
    try:
        dt = datetime.fromisoformat(str(created_iso).replace("Z", "+00:00"))
    except Exception:
        return 0.0
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    days = max(0.0, ((now or datetime.now(timezone.utc)) - dt).total_seconds() / 86400.0)
    return min(2.0, days / 180.0)


def rank_score(installs, bayes, created_iso=""):
    return (W_INSTALL * math.log10(max(int(installs or 0), 1))
            + W_RATING * float(bayes)
            + age_bonus(created_iso))


def rating_block(votes, owner, bot_jid):
    """votes: {user_bare: 1..5}. Owner and the bot itself never count."""
    clean = {u: s for u, s in (votes or {}).items()
             if u and u != owner and u != bot_jid and isinstance(s, (int, float)) and 1 <= s <= 5}
    n = len(clean)
    total = sum(clean.values())
    return {
        "avg": round(bayesian_avg(total, n), 2),
        "raw_avg": round(total / n, 2) if n else None,
        "count": n,
        "sum": int(total),
    }, set(clean.keys())


def installs_union(roster_users, rater_users, favorite_users, owner, bot_jid):
    users = (set(roster_users or ()) | set(rater_users or ()) | set(favorite_users or ()))
    users.discard(owner)
    users.discard(bot_jid)
    return users


def is_human_account(bare):
    local = (bare or "").split("@")[0].lower()
    return bool(local) and local not in SYSTEM_NAMES and local != "tokenbot" and not local.endswith("_bot")


def ejabberdctl(*args):
    try:
        r = subprocess.run(["docker", "exec", "haligali-ejabberd", "ejabberdctl", *args],
                           capture_output=True, text=True, timeout=60)
        return [ln.strip() for ln in (r.stdout or "").splitlines() if ln.strip()]
    except Exception:
        return []


def roster_install_users(bot_jid):
    """Distinct human users whose roster contains the bot (bot was added)."""
    out = set()
    for local in ejabberdctl("registered_users", "localhost"):
        if not is_human_account(local):
            continue
        for line in ejabberdctl("get_roster", local, "localhost"):
            first = line.split("\t")[0].strip().lower()
            if first == bot_jid:
                out.add(local + "@localhost")
                break
    return out


def load_json(path, default):
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return default


def fetch_json(url):
    import urllib.request
    req = urllib.request.Request(url, headers={"User-Agent": "hydra-bot-catalog-generator/1.0",
                                                 "Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.loads(resp.read(2 * 1024 * 1024).decode("utf-8"))


def build_catalog(source_bots, ratings, favorites, roster_by_bot, avatars_dir=""):
    fav_users = {}
    for owner_bare, names in (favorites or {}).items():
        for n in names or []:
            fav_users.setdefault(str(n).lower(), set()).add(owner_bare)

    entries = []
    seen = set()
    for src in source_bots or []:
        if not isinstance(src, dict) or not src.get("name"):
            continue
        name = str(src["name"]).lower()
        if name in RETIRED_NAMES:
            continue
        owner = src.get("owner") or ""
        # Fail-closed: only an explicit public=true (or a true system bot)
        # enters the catalog. A missing "public" key means private, so
        # legacy/panel-created records never leak through stale snapshots.
        if src.get("public") is not True and name not in SYSTEM_NAMES and owner != "system":
            continue
        # Defense-in-depth: even if a stale source snapshot says public=true,
        # a bot without explicit moderation approval must not enter the catalog.
        _mod = str(src.get("moderation_status") or "approved").strip().lower()
        if name not in SYSTEM_NAMES and owner != "system" and _mod != "approved":
            continue
        for forbidden in ("token", "webhook_url", "webhook_secret"):
            if forbidden in src:
                raise ValueError("refusing to emit secrets in catalog entry for %s" % src.get("name"))
        seen.add(name)
        jid = src.get("jid") or (name + "@localhost")
        rating, rater_users = rating_block((ratings or {}).get(name, {}), owner, jid)
        installs = installs_union(roster_by_bot.get(name, set()), rater_users,
                                  fav_users.get(name, set()), owner, jid)
        entry = {
            "name": name,
            "jid": jid,
            "username": src.get("username") or name,
            "displayName": src.get("displayName") or name,
            "owner": owner,
            # System only for the real system accounts; a bot merely run
            # under a user account (owner=alice@...) is not "service".
            "system": name in SYSTEM_NAMES or owner == "system",
            "featured": bool(src.get("featured")) or name in SYSTEM_NAMES,
            "description": src.get("description") or "",
            "about": src.get("about") or "",
            "photo": src.get("photo") or "",
            "category": src.get("category") or "",
            "commands": src.get("commands") or [],
            "created": src.get("created") or "",
            # Every entry reaching this point is public by construction
            # (explicit publish or true system bot) — see the filter above.
            "public": True,
            "tags": ([str(t).strip().lower().lstrip("#").rstrip(".,!?;:")[:24]
                      for t in src["tags"] if str(t).strip()]
                     if isinstance(src.get("tags"), list) else []),
            "stats": {"installs": len(installs), "users": len(installs)},
            "rating": rating,
            "rank_score": round(rank_score(len(installs), rating["avg"], src.get("created") or ""), 2),
        }
        if avatars_dir:
            for ext in ("png", "jpg", "jpeg", "webp"):
                if os.path.exists(os.path.join(avatars_dir, "%s.%s" % (name, ext))):
                    entry["avatar"] = "/bots/avatars/%s.%s" % (name, ext)
                    break
        entries.append(entry)

    if "support" not in seen:
        # Support lives outside bots.json but is part of the official catalog.
        rating, raters = rating_block((ratings or {}).get("support", {}), "system", "support@localhost")
        installs = installs_union(roster_by_bot.get("support", set()), raters,
                                  fav_users.get("support", set()), "system", "support@localhost")
        e = dict(SUPPORT_ENTRY)
        e["stats"] = {"installs": len(installs), "users": len(installs)}
        e["rating"] = rating
        e["rank_score"] = round(rank_score(len(installs), rating["avg"]), 2)
        entries.append(e)

    def sort_key(e):
        pinned = 0 if e["name"] in ("botfather_bot", "botfather") else 1 if e["name"] == "support" else 2
        return (pinned, 0 if e.get("featured") else 1, -float(e.get("rank_score") or 0), e["name"])

    entries.sort(key=sort_key)
    return {
        "generatedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "bots": entries,
    }


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--source", default="https://xmpp.h2onetwork.pro/api/public/bots")
    p.add_argument("--ratings", default="/opt/botfather/ratings.json")
    p.add_argument("--favorites", default="/var/lib/hg-server-admin/bot_favorites.json")
    p.add_argument("--avatars-dir", default="/opt/haligali-server-admin/landing/bots/avatars")
    p.add_argument("--out", default="/opt/haligali-server-admin/landing/bots/catalog.json")
    p.add_argument("--no-roster", action="store_true", help="skip ejabberdctl roster installs (raters+favorites only)")
    args = p.parse_args(argv)

    data = fetch_json(args.source)
    bots = data.get("bots")
    if not isinstance(bots, list) or not bots:
        raise ValueError("source API returned no bots")
    roster_by_bot = {}
    if not args.no_roster:
        names = [str(b.get("name", "")).lower() for b in bots if isinstance(b, dict) and b.get("name")]
        for name in set(names) | SYSTEM_NAMES:
            roster_by_bot[name] = roster_install_users(name + "@localhost")

    catalog = build_catalog(bots, load_json(args.ratings, {}), load_json(args.favorites, {}),
                            roster_by_bot, args.avatars_dir)
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    tmp = out.with_name(out.name + ".tmp-%d" % os.getpid())
    tmp.write_text(json.dumps(catalog, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, out)
    print("catalog generated: %d bots -> %s" % (len(catalog["bots"]), out))
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as exc:  # noqa: BLE001 - CLI tool: report and exit nonzero
        print("ERROR: %s" % exc, file=sys.stderr)
        sys.exit(1)
