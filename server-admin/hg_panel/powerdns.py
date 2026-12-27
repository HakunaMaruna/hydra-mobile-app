"""PowerDNS (authoritative DNS, docker container "powerdns"):
zones, RRsets, health/delegation checklist, DNSSEC hints, history
snapshots+diff+rollback, announce MOTD, rooms maintenance.
Вынесено из api.py дословно (P2). alerts импортирует отсюда лениво."""
import json
import os
import re
import secrets
import time
import urllib.parse
import urllib.request
import urllib.error
from hg_panel.alerts import dns_watcher_status  # noqa: F401
from hg_panel.core import DOMAIN, MUC_SERVICE, ej, ej_result, lines, registered_users  # noqa: F401
from hg_panel.metrics import history  # noqa: F401

# ---------------- PowerDNS (authoritative DNS, docker container "powerdns") ----------------
POWERDNS_API_URL = os.environ.get("POWERDNS_API_URL", "http://127.0.0.1:18081").rstrip("/")
POWERDNS_API_KEY_FILE = os.environ.get("POWERDNS_API_KEY_FILE", "/etc/hg-server-admin/powerdns-api-key").strip()
POWERDNS_API_KEY = os.environ.get("POWERDNS_API_KEY", "").strip()
_PDNS_ZONE_RE = re.compile(r"^([a-z0-9_]([a-z0-9_-]*[a-z0-9_])?\.)+$")
PDNS_RRTYPES = {"A", "AAAA", "CNAME", "MX", "TXT", "NS", "SOA", "SRV", "CAA", "PTR", "DS", "TLSA", "SSHFP", "NAPTR", "SVCB", "HTTPS"}

def _pdns_key():
    global POWERDNS_API_KEY
    if POWERDNS_API_KEY:
        return POWERDNS_API_KEY
    if POWERDNS_API_KEY_FILE:
        try:
            with open(POWERDNS_API_KEY_FILE, "r", encoding="utf-8") as f:
                POWERDNS_API_KEY = f.read().strip()
        except Exception:
            POWERDNS_API_KEY = ""
    return POWERDNS_API_KEY

def pdns_request(method, path, body=None):
    key = _pdns_key()
    if not key:
        return 0, {"error": "powerdns_not_configured"}
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(POWERDNS_API_URL + path, data=data, method=method,
                                 headers={"X-API-Key": key, "Content-Type": "application/json",
                                          "Accept": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            raw = resp.read().decode("utf-8", "replace")
            return resp.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = {"error": raw[:300]}
        return e.code, parsed
    except Exception as e:
        return 0, {"error": str(e)[:300]}

def _pdns_zone_id(name):
    z = str(name or "").strip().lower().rstrip(".") + "."
    if len(z) > 254 or ".." in z or not _PDNS_ZONE_RE.match(z):
        raise ValueError("bad_zone")
    return z

def _pdns_fqdn(name, zone_id):
    n = str(name or "").strip().lower()
    if n in ("", "@"):
        return zone_id
    if n.endswith("."):
        return n
    if n == zone_id.rstrip(".") or n.endswith("." + zone_id.rstrip(".")):
        return n + "."
    return n.rstrip(".") + "." + zone_id

def pdns_status():
    st, data = pdns_request("GET", "/api/v1/servers/localhost")
    return {"ok": st == 200, "configured": bool(_pdns_key()), "apiUrl": POWERDNS_API_URL,
            "version": (data or {}).get("version") if isinstance(data, dict) else None,
            "daemonType": (data or {}).get("daemon_type") if isinstance(data, dict) else None,
            "error": None if st == 200 else ((data or {}).get("error") if isinstance(data, dict) else str(data))}

def pdns_zones():
    st, data = pdns_request("GET", "/api/v1/servers/localhost/zones")
    if st != 200:
        return st, data
    items = [{"id": z.get("id"), "name": z.get("name"), "kind": z.get("kind"),
              "serial": z.get("serial"), "dnssec": bool(z.get("dnssec"))} for z in (data or [])]
    items.sort(key=lambda z: z.get("name") or "")
    return 200, {"items": items, "total": len(items)}

def pdns_zone(name):
    zid = _pdns_zone_id(name)
    return pdns_request("GET", "/api/v1/servers/localhost/zones/" + urllib.parse.quote(zid, safe=""))

def pdns_patch_rrsets(zone_id, rrsets):
    return pdns_request("PATCH", "/api/v1/servers/localhost/zones/" + urllib.parse.quote(zone_id, safe=""), {"rrsets": rrsets})

def _pdns_rrset_from_body(body, zone_id, require_contents=True):
    name = _pdns_fqdn(body.get("name") or "", zone_id)
    if len(name) > 254 or ".." in name or not _PDNS_ZONE_RE.match(name):
        raise ValueError("bad_record_name")
    rtype = str(body.get("type") or "").strip().upper()
    if rtype not in PDNS_RRTYPES:
        raise ValueError("bad_record_type")
    if rtype == "SOA":
        raise ValueError("protected_type")
    try:
        ttl = int(body.get("ttl") or 3600)
    except Exception:
        raise ValueError("bad_ttl")
    if ttl < 60 or ttl > 604800:
        raise ValueError("bad_ttl")
    contents = body.get("contents")
    if contents is None and body.get("content") is not None:
        contents = body.get("content")
    if isinstance(contents, str):
        contents = [c.strip() for c in contents.replace(";", "\n").splitlines()]
    if contents is None and not require_contents:
        contents = []
    if not isinstance(contents, list):
        raise ValueError("bad_contents")
    contents = [str(c).strip() for c in contents if str(c).strip()]
    if rtype == "TXT":
        # PowerDNS API wants TXT character-strings quoted; panel users type plain text.
        contents = [c if (len(c) >= 2 and c[0] == '"' and c[-1] == '"') else '"' + c.replace("\\", "\\\\").replace('"', '\\"') + '"' for c in contents]
    if len(contents) > 100 or any(len(c) > 1024 or "\n" in c or "\r" in c for c in contents) or (require_contents and not contents):
        raise ValueError("bad_contents")
    return name, rtype, ttl, contents

# External per-name links: <user>.member.hydrachat.online, <room>.channel.hydrachat.online
DNS_EXTERNAL_ZONES = {"member": "member.hydrachat.online.", "channel": "channel.hydrachat.online.",
                      "bot": "bot.hydrachat.online.", "app": "app.hydrachat.online."}
DNS_EXTERNAL_IP = os.environ.get("POWERDNS_EXTERNAL_IP", "201.8.90.241")
DNS_SKIP_LABELS = {"www", "panel", "ns1", "ns2", "mail", "autoconfig", "api", "bot", "bots", "test", "tmpcheck"}
_DNS_LABEL_RE = re.compile(r"^[a-z0-9]([a-z0-9._-]*[a-z0-9])?$")

def _dns_label_ok(name):
    n = str(name or "").strip().lower()
    if not n or len(n) > 100 or ".." in n or n in DNS_SKIP_LABELS:
        return False
    if any(len(part) > 63 for part in n.split(".")):
        return False
    return bool(_DNS_LABEL_RE.match(n))

def _caddy_ask_ok(domain):
    """On-demand TLS gate for Caddy: allow only external-link names that
    actually exist as A-records in PowerDNS (created by the watcher above)."""
    d = str(domain or "").strip().lower().rstrip(".")
    for zone in DNS_EXTERNAL_ZONES.values():
        z = zone.rstrip(".")
        suffix = "." + z
        if d.endswith(suffix):
            name = d[: -len(suffix)]
            if not _dns_label_ok(name):
                return False
            st, data = pdns_zone(zone)
            if st != 200 or not isinstance(data, dict):
                return False
            fqdn = name + "." + zone
            return any(rr.get("name") == fqdn and rr.get("type") == "A" for rr in (data.get("rrsets") or []))
    return False

def pdns_health():
    """Per-zone delegation/DNSSEC health for the panel checklist.

    Delegation is verified locally when the parent zone is also hosted here
    (e.g. member.hydrachat.online inside hydrachat.online); for top zones the
    parent is a registrar/external DNS, so we only list the expected NS
    records to publish there."""
    st, data = pdns_zones()
    if st != 200:
        return {"ok": False, "error": "powerdns_request_failed", "items": [], "watcher": dns_watcher_status()}
    full = {}
    for z in data.get("items") or []:
        zid = z.get("id") or z.get("name") or ""
        zst, zdata = pdns_zone(zid)
        if zst == 200 and isinstance(zdata, dict):
            full[zid] = zdata
    zone_ids = set(full.keys())
    def ns_rrset(zdata):
        for rr in zdata.get("rrsets") or []:
            if rr.get("type") == "NS" and (rr.get("name") or "").lower() == (zdata.get("name") or "").lower():
                vals = [str(r.get("content") or "").strip().lower() for r in (rr.get("records") or []) if r.get("content")]
                return vals, rr.get("ttl")
        return [], None
    def parent_of(zid):
        labels = zid.rstrip(".").split(".")
        for i in range(1, len(labels)):
            cand = ".".join(labels[i:]) + "."
            if cand in zone_ids:
                return cand
        return None
    items = []
    for z in sorted(data.get("items") or [], key=lambda x: x.get("name") or ""):
        zid = z.get("id") or z.get("name") or ""
        zdata = full.get(zid) or {}
        ns_vals, ns_ttl = ns_rrset(zdata)
        parent = parent_of(zid)
        delegated = None
        delegation = "external"
        if parent:
            delegation = "parent"
            parent_ns = []
            for rr in (full.get(parent) or {}).get("rrsets") or []:
                if rr.get("type") == "NS" and (rr.get("name") or "").lower() == zid.lower():
                    parent_ns = [str(r.get("content") or "").strip().lower() for r in (rr.get("records") or []) if r.get("content")]
            delegated = bool(parent_ns) and (not ns_vals or set(parent_ns) == set(ns_vals))
        expected = ["%s %s IN NS %s" % (zid, int(ns_ttl or 3600), v) for v in ns_vals]
        items.append({
            "name": zid, "kind": z.get("kind"), "serial": z.get("serial"),
            "dnssec": bool(z.get("dnssec")), "rrsets": len(zdata.get("rrsets") or []),
            "parent": parent, "delegation": delegation, "delegated": delegated,
            "nameservers": ns_vals, "expectedRecords": expected,
        })
    return {
        "ok": True,
        "items": items,
        "total": len(items),
        "notDelegated": [i["name"] for i in items if i["delegated"] is False],
        "delegatedCount": sum(1 for i in items if i["delegated"] is True),
        "dnssecOn": [i["name"] for i in items if i["dnssec"]],
        "watcher": dns_watcher_status(),
    }

def announce_motd():
    out, err, code = ej_result(["announce_motd_get", DOMAIN], timeout=15)
    if code != 0:
        return {"ok": False, "host": DOMAIN, "raw": "", "error": (err or out or "motd_failed")[:300]}
    return {"ok": True, "host": DOMAIN, "raw": (out or "").strip()[:4000]}

def rooms_maintenance(days=90):
    try:
        days = int(days or 90)
    except Exception:
        days = 90
    days = max(7, min(3650, days))
    empty_raw = lines(ej(["rooms_empty_list", MUC_SERVICE], timeout=20))
    unused_raw = lines(ej(["rooms_unused_list", MUC_SERVICE, str(days)], timeout=20))
    def clean(rows):
        return [str(r).strip() for r in (rows or []) if str(r).strip()]
    empty, unused = clean(empty_raw), clean(unused_raw)
    return {
        "service": MUC_SERVICE, "unusedDays": days,
        "empty": empty[:200], "emptyCount": len(empty),
        "unused": unused[:200], "unusedCount": len(unused),
    }

DNS_HISTORY_DIR = os.environ.get("ADMIN_DNS_HISTORY_DIR", "/var/lib/hg-server-admin/dns-history")
_DNS_SNAP_RE = re.compile(r"^\d+-[a-z0-9]+$")

def _dns_history_dir(zone_id):
    safe = re.sub(r"[^a-z0-9.\-]", "_", (zone_id or "").lower())
    return os.path.join(DNS_HISTORY_DIR, safe)

def dns_history_snapshot(zone_id, actor, action):
    """Save current zone state (called BEFORE a change) for diff/rollback."""
    try:
        st, data = pdns_zone(zone_id)
        if st != 200 or not isinstance(data, dict):
            return None
        snap = {
            "zone": data.get("name") or zone_id,
            "ts": int(time.time() * 1000),
            "actor": str(actor or "")[:64],
            "action": str(action or "")[:64],
            "kind": data.get("kind") or "Native",
            "serial": data.get("serial"),
            "rrsets": [{"name": r.get("name"), "type": r.get("type"), "ttl": r.get("ttl"),
                        "records": [{"content": rec.get("content") or "", "disabled": bool(rec.get("disabled"))}
                                    for rec in (r.get("records") or [])]}
                       for r in (data.get("rrsets") or [])],
        }
        d = _dns_history_dir(zone_id)
        os.makedirs(d, mode=0o700, exist_ok=True)
        sid = "%d-%s" % (snap["ts"], secrets.token_hex(3))
        path = os.path.join(d, sid + ".json")
        with open(path, "w", encoding="utf-8") as f:
            json.dump(snap, f, ensure_ascii=False)
        try: os.chmod(path, 0o600)
        except OSError: pass
        try:
            names = sorted(n for n in os.listdir(d) if n.endswith(".json"))
            for old in names[:-50]:
                try: os.unlink(os.path.join(d, old))
                except OSError: pass
        except Exception:
            pass
        return sid
    except Exception:
        return None

def dns_history_list(zone_id):
    d = _dns_history_dir(zone_id)
    items = []
    try:
        names = sorted(os.listdir(d), reverse=True)
    except OSError:
        return {"items": [], "count": 0}
    for n in names:
        if not n.endswith(".json"):
            continue
        sid = n[:-5]
        try:
            with open(os.path.join(d, n), encoding="utf-8") as f:
                s = json.load(f)
            items.append({"id": sid, "ts": s.get("ts"), "actor": s.get("actor"),
                          "action": s.get("action"), "serial": s.get("serial"),
                          "rrsets": len(s.get("rrsets") or [])})
        except Exception:
            continue
        if len(items) >= 100:
            break
    return {"items": items, "count": len(items)}

def dns_history_load(zone_id, snap_id):
    if not _DNS_SNAP_RE.match(str(snap_id or "")):
        return None
    p = os.path.join(_dns_history_dir(zone_id), snap_id + ".json")
    if not os.path.isfile(p):
        return None
    try:
        with open(p, encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return None

def _rrset_key(r):
    return ((r.get("name") or "").lower(), (r.get("type") or "").upper())

def _rrset_contents(r):
    return sorted(str(rec.get("content") or "") for rec in (r.get("records") or []))

def dns_history_diff(zone_id, snap):
    st, data = pdns_zone(zone_id)
    cur = {}
    if st == 200 and isinstance(data, dict):
        for r in data.get("rrsets") or []:
            cur[_rrset_key(r)] = r
    old = {_rrset_key(r): r for r in (snap.get("rrsets") or [])}
    added, removed, changed = [], [], []
    for k in sorted(set(cur) - set(old)):
        r = cur[k]
        added.append({"name": r.get("name"), "type": r.get("type"), "ttl": r.get("ttl"), "contents": _rrset_contents(r)})
    for k in sorted(set(old) - set(cur)):
        r = old[k]
        removed.append({"name": r.get("name"), "type": r.get("type"), "ttl": r.get("ttl"), "contents": _rrset_contents(r)})
    for k in sorted(set(old) & set(cur)):
        o, c = old[k], cur[k]
        if _rrset_contents(o) != _rrset_contents(c) or (o.get("ttl") or 0) != (c.get("ttl") or 0):
            changed.append({"name": c.get("name"), "type": c.get("type"),
                            "beforeTtl": o.get("ttl"), "afterTtl": c.get("ttl"),
                            "before": _rrset_contents(o), "after": _rrset_contents(c)})
    return {"zoneExists": st == 200, "added": added[:200], "removed": removed[:200],
            "changed": changed[:200], "addedCount": len(added), "removedCount": len(removed),
            "changedCount": len(changed)}

def dns_history_rollback(zone_id, snap_id, actor):
    snap = dns_history_load(zone_id, snap_id)
    if not snap:
        return None, "snapshot_not_found"
    st, cur = pdns_zone(zone_id)
    if st == 200:
        dns_history_snapshot(zone_id, actor, "pre-rollback")
        cur_keys = {_rrset_key(r) for r in (cur.get("rrsets") or [])}
    elif st == 404:
        ns_vals = []
        for r in snap.get("rrsets") or []:
            if (r.get("type") or "").upper() == "NS" and (r.get("name") or "").lower() == zone_id.lower():
                ns_vals = _rrset_contents(r)
        cst, cdata = pdns_request("POST", "/api/v1/servers/localhost/zones",
                                  {"name": zone_id, "kind": snap.get("kind") or "Native",
                                   "nameservers": ns_vals or ["ns1.h2onetwork.pro.", "ns2.h2onetwork.pro."]})
        if cst not in (200, 201, 204):
            return None, "zone_recreate_failed: %s" % str((cdata or {}).get("error", ""))[:200]
        cur_keys = set()
    else:
        return None, "powerdns_request_failed"
    snap_keys = set()
    changes = []
    for r in snap.get("rrsets") or []:
        snap_keys.add(_rrset_key(r))
        changes.append({"name": r.get("name"), "type": r.get("type"), "ttl": r.get("ttl") or 3600,
                        "changetype": "REPLACE",
                        "records": [{"content": rec.get("content") or "", "disabled": bool(rec.get("disabled"))}
                                    for rec in (r.get("records") or [])]})
    for name, rtype in sorted(cur_keys - snap_keys):
        if rtype == "SOA":
            continue
        changes.append({"name": name, "type": rtype, "changetype": "DELETE", "records": []})
    pst, pdata = pdns_patch_rrsets(zone_id, changes)
    if pst not in (200, 204):
        return None, "rollback_patch_failed: %s" % str((pdata or {}).get("error", ""))[:200]
    return {"applied": len(changes), "deleted": len(cur_keys - snap_keys)}, None
