"""Minimal XMPP/ejabberd helpers for bridge MVP.

Uses ejabberdctl locally (same host as ejabberd). Best-effort: failures are
returned to caller, never crash the service.
"""
from __future__ import annotations

import os
import subprocess
from typing import Any

EJABBERDCTL = os.environ.get("EJABBERDCTL", "sudo -n docker exec haligali-ejabberd ejabberdctl")
DOMAIN = os.environ.get("HG_XMPP_DOMAIN", "localhost")
MUC_SERVICE = os.environ.get("HG_MUC_SERVICE", f"conference.{DOMAIN}")
BOT_JID = os.environ.get("HG_BRIDGE_BOT_JID", f"bridgebot@{DOMAIN}").strip().lower()


def _run(args: list[str], timeout: int = 15) -> dict[str, Any]:
    cmd = EJABBERDCTL.split() + args
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
        out = (p.stdout or "") + (("\n" + p.stderr) if p.stderr else "")
        return {"ok": p.returncode == 0, "code": p.returncode, "out": out.strip()}
    except Exception as e:
        return {"ok": False, "error": str(e)}


def ensure_muc_room(room_jid: str, owner_jid: str, title: str = "") -> dict[str, Any]:
    """Create/persist MUC room if missing. room_jid is full room@conference.domain."""
    if "@" in room_jid:
        name, service = room_jid.split("@", 1)
    else:
        name, service = room_jid, MUC_SERVICE
    # Fast path: delegate whole setup to msc helper in one SSH call.
    # Mock/test runs must not shell out to a remote host.
    _mock = any(
        (os.environ.get(k) or "").strip().lower() in ("1", "true", "yes", "on")
        for k in ("BRIDGE_TG_MOCK", "BRIDGE_MX_MOCK")
    )
    _helper_on = (os.environ.get("HG_ROOM_HELPER", "1") or "1").strip().lower() not in ("0", "false", "no", "off")
    if _helper_on and not _mock:
        import base64 as _b64, json as _json, subprocess as _sp
        payload = _json.dumps({
            "room_jid": room_jid,
            "owner_jid": owner_jid,
            "title": title,
            "bot_jid": BOT_JID,
            "domain": DOMAIN,
            "muc_service": MUC_SERVICE,
        })
        b64 = _b64.b64encode(payload.encode("utf-8")).decode("ascii")
        helper = "/opt/haligali-server-admin/hg_panel/bridge_room_helper.py"
        remote = ("tmp=$(mktemp /tmp/br.XXXXXX); printf %s " + b64 +
                  " | base64 -d > $tmp; sudo -n python3 " + helper +
                  " < $tmp; rc=$?; rm -f $tmp; exit $rc")
        try:
            proc = _sp.run(
                ["ssh", "-n", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10", "msc", remote],
                capture_output=True, text=True, timeout=30,
            )
            if proc.returncode == 0 and proc.stdout.strip():
                return {"ok": True, "code": 0, "out": "helper"}
        except Exception:
            pass
    # Fallback: individual ejabberdctl calls.
    # create_room Name Service Host; existing room is fine (idempotent sync).
    res = _run(["create_room", name, service, DOMAIN])
    out_low = str(res.get("out") or "").lower()
    if not res.get("ok") and ("already exists" in out_low or "conflict" in out_low):
        res = {"ok": True, "code": 0, "out": res.get("out", "")}
    # set options (best-effort)
    if title:
        _run(["change_room_option", name, service, "title", title])
    _run(["change_room_option", name, service, "persistent", "true"])
    _run(["change_room_option", name, service, "members_only", "true"])
    _run(["change_room_option", name, service, "mam", "true"])
    # Bridge rooms are imported Telegram chats (DM/group), not Hydra channels.
    # moderated=true makes Hydra client treat room as read-only channel with
    # post comments UI, which breaks normal chat writing for imported dialogs.
    _run(["change_room_option", name, service, "moderated", "false"])
    _run(["change_room_option", name, service, "members_by_default", "true"])
    # Telegram bridge rooms are private: never list them in the public MUC
    # directory or expose the participant list to non-members.
    _run(["change_room_option", name, service, "public", "false"])
    _run(["change_room_option", name, service, "public_list", "false"])
    _run(["change_room_option", name, service, "allow_subscription", "false"])
    # Affiliate owner and bridge bot. В ejabberd 24.12+ ejabberdctl ждёт
    # отдельные аргументы user и host, а не полный JID одной строкой.
    for jid, aff in ((owner_jid.split("/")[0], "owner"), (BOT_JID, "owner")):
        jid = (jid or "").strip().lower()
        if not jid:
            continue
        local, _, host = jid.partition("@")
        if not host:
            host = DOMAIN
        _run(["set_room_affiliation", name, service, local, host, aff])
    return res


def send_groupchat(room_jid: str, from_jid: str, body: str) -> dict[str, Any]:
    """Send a groupchat message via ejabberdctl send_message."""
    if "@" in room_jid:
        name, service = room_jid.split("@", 1)
    else:
        name, service = room_jid, MUC_SERVICE
    # ejabberdctl send_message type from to subject body
    return _run(["send_message", "groupchat", from_jid, f"{name}@{service}", "", body])
