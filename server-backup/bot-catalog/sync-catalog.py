#!/usr/bin/env python3
"""Mirror the public bot catalog from the main server to the backup host.

Source of truth: GET https://xmpp.h2onetwork.pro/api/public/bots
(server-admin API, sanitized: no tokens/webhook secrets).
Destination: https://backup.h2onetwork.pro/bots/catalog.json
The mobile app tries the backup copy first, then the main endpoint.
"""

import argparse
import json
import os
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

DEFAULT_SOURCE = "https://xmpp.h2onetwork.pro/api/public/bots"
DEFAULT_DEST = "/srv/bots/catalog.json"


def log(message):
    stamp = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
    print(f"[{stamp}] {message}", flush=True)


def main():
    parser = argparse.ArgumentParser(description="Mirror the public bot catalog")
    parser.add_argument("--source", default=DEFAULT_SOURCE)
    parser.add_argument("--dest", default=DEFAULT_DEST)
    args = parser.parse_args()

    req = urllib.request.Request(args.source, headers={"User-Agent": "hydra-bot-catalog-mirror/1.0", "Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as resp:
        raw = resp.read(1024 * 1024)
    data = json.loads(raw.decode("utf-8"))
    bots = data.get("bots")
    if not isinstance(bots, list) or not bots:
        raise ValueError("catalog has no bots list")
    for bot in bots:
        if not isinstance(bot, dict) or not bot.get("name") or not bot.get("jid"):
            raise ValueError("catalog contains a malformed bot entry")
        if "token" in bot or "webhook_url" in bot or "webhook_secret" in bot:
            raise ValueError("refusing to mirror a catalog with secrets")

    # Fail-closed mirror: never propagate a private bot even if the source
    # regresses. Only explicit public=true or true system bots pass.
    bots = [b for b in bots
            if b.get("public") is True
            or b.get("name") in ("botfather", "support")
            or b.get("owner") == "system"]
    if not bots:
        raise ValueError("catalog has no public bots after filtering")
    raw = (json.dumps({"bots": bots}, ensure_ascii=False, indent=1) + "\n").encode("utf-8")

    dest = Path(args.dest)
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(dest.name + f".tmp-{os.getpid()}")
    try:
        with open(tmp, "wb") as f:
            f.write(raw)
            if not raw.endswith(b"\n"):
                f.write(b"\n")
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, dest)
    finally:
        try:
            if tmp.exists():
                tmp.unlink()
        except OSError:
            pass
    log(f"catalog mirrored: {len(bots)} bots -> {dest}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as exc:
        log(f"ERROR: {exc}")
        sys.exit(1)
