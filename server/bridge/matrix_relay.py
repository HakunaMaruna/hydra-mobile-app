#!/usr/bin/env python3
"""Minimal Matrix -> Hydra relay (one direction) for Hydra Bridge MVP.

Polls Matrix /sync for mapped rooms and mirrors new text messages into the
corresponding Hydra MUC rooms. Hydra -> Matrix direction is not implemented yet
(requires an XMPP client); see TODO.
"""
from __future__ import annotations

import asyncio
import json
import os
import time
from typing import Any

BASE_DIR = os.environ.get("HG_BRIDGE_DIR", "/opt/hydra-bridge")
HOST = os.environ.get("HG_XMPP_HOST", "127.0.0.1")
PORT = int(os.environ.get("HG_XMPP_PORT", "5222"))
DOMAIN = os.environ.get("HG_XMPP_DOMAIN", "localhost")

import sys
sys.path.insert(0, BASE_DIR)
from bridge_db import (
    get_session, init_db, list_active_accounts, list_enabled_mappings_for_active_accounts,
)
from bridge_xmpp import send_groupchat
from matrix_client import MatrixBridgeClient, MatrixBridgeError
from bridge_crypto import decrypt_text
from tg_client import TelegramBridgeClient


def log(*a):
    print("[matrix-relay]", *a, flush=True)


def main():
    init_db()
    # track last sync token per account
    tokens: dict[int, str | None] = {}
    # track seen event ids per room mapping
    seen: set[str] = set()
    while True:
        try:
            accounts = [a for a in list_active_accounts() if str(a.get("provider")) == "matrix"]
            mappings = list_enabled_mappings_for_active_accounts()
            mx_mappings = [m for m in mappings if any(a["id"] == m["account_id"] for a in accounts)]
            acc_by_id = {int(a["id"]): a for a in accounts}
            for acc in accounts:
                aid = int(acc["id"])
                sess = get_session(aid)
                if not sess:
                    continue
                try:
                    sess_dict = json.loads(decrypt_text(sess["enc_blob"], sess["nonce"]))
                except Exception:
                    continue
                client = MatrixBridgeClient(sess_dict)
                since = tokens.get(aid)
                try:
                    data = asyncio.run(client.sync_once(since=since))
                except Exception as e:
                    log("sync error", aid, e)
                    continue
                if not data.get("ok"):
                    continue
                tokens[aid] = data.get("next_batch") or since
                joined = (data.get("rooms") or {}).get("join") or {}
                # map external room id -> mapping
                room_map = {m["external_chat_id"]: m for m in mx_mappings if m["account_id"] == aid}
                for room_id, info in joined.items():
                    if room_id not in room_map:
                        continue
                    m = room_map[room_id]
                    hydra_room = m["room_jid"]
                    tl = (info.get("timeline") or {}).get("events") or []
                    for ev in tl:
                        if not isinstance(ev, dict):
                            continue
                        if ev.get("type") != "m.room.message":
                            continue
                        eid = str(ev.get("event_id") or "")
                        if not eid or eid in seen:
                            continue
                        sender = str(ev.get("sender") or "")
                        if sender == client.user_id:
                            continue
                        content = ev.get("content") if isinstance(ev.get("content"), dict) else {}
                        if content.get("msgtype") != "m.text":
                            continue
                        body = str(content.get("body") or "")
                        if not body:
                            continue
                        seen.add(eid)
                        try:
                            send_groupchat(hydra_room, f"matrix@{DOMAIN}", body)
                            log("mirrored", room_id, "->", hydra_room)
                        except Exception as e:
                            log("send error", e)
        except Exception as e:
            log("loop error", e)
        time.sleep(5)


if __name__ == "__main__":
    main()
PY
echo created