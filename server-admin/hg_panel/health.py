"""Health/status checks: TLS expiry, DB, ejabberd status snapshot.
Вынесено из api.py дословно (P2); check_alerts импортируется лениво
(alerts зависит от metrics/health-констант)."""
import json
import os
import ssl
import shutil
import subprocess
import time
from hg_panel.core import MUC_SERVICE, backup_metrics, cpu_percent, disk, ej_result, mem, net_rate, run  # noqa: F401

# ---------------- Health / status checks ----------------
PUBLIC_DOMAIN = os.environ.get("ADMIN_PUBLIC_DOMAIN", "panel.hydrachat.online")
TLS_CERT = os.environ.get("ADMIN_TLS_CERT", "")
DB_HOST = os.environ.get("ADMIN_DB_HOST", "127.0.0.1")
DB_PORT = os.environ.get("ADMIN_DB_PORT", "5432")

_tls_cache = {"checked": 0}


def _read_cert_expiry(path):
    if not path or not os.path.isfile(path) or not shutil.which("openssl"):
        return None
    out, err, code = run(["openssl", "x509", "-in", path, "-noout", "-enddate"], timeout=5)
    if code != 0:
        return None
    import re as _re
    from email.utils import parsedate_to_datetime
    m = _re.search(r"notAfter=(.+)", out or "")
    if not m:
        return None
    try:
        return parsedate_to_datetime(m.group(1).strip()).timestamp()
    except Exception:
        return None


def tls_health():
    now = time.time()
    if now - _tls_cache.get("checked", 0) < 300:
        return dict(_tls_cache)
    path = TLS_CERT
    if not path:
        import glob
        pattern = "/var/lib/docker/volumes/hg_caddy_data/_data/caddy/certificates/*/" + PUBLIC_DOMAIN + "/*.crt"
        matches = glob.glob(pattern)
        path = max(matches, key=os.path.getmtime) if matches else ""
    info = {"ok": None, "path": path, "daysLeft": None, "expires": None, "domain": PUBLIC_DOMAIN}
    expires = _read_cert_expiry(path)
    if expires:
        days = (expires - now) / 86400.0
        info.update({"ok": days > 0, "daysLeft": int(days), "expires": int(expires)})
    info["checked"] = now
    _tls_cache.update(info)
    return info


def db_health():
    if not shutil.which("pg_isready"):
        return {"ok": None, "detail": "pg_isready not found"}
    t0 = time.time()
    out, err, code = run(["pg_isready", "-h", DB_HOST, "-p", str(DB_PORT)], timeout=3)
    return {
        "ok": code == 0,
        "latencyMs": int((time.time() - t0) * 1000),
        "detail": (out or err or "")[:200],
    }


def status_snapshot():
    problems = []
    components = {"api": {"ok": True}}

    # ejabberd node
    try:
        out, err, code = ej_result(["status"])
        ej_ok = code == 0 and "started" in (out or "").lower()
        import re as _re
        m = _re.search(r"ejabberd (\S+) is running", out or "")
        components["ejabberd"] = {
            "ok": ej_ok,
            "version": m.group(1) if m else None,
            "detail": ((out or err or "").splitlines() or [""])[0][:200],
        }
    except Exception as e:
        ej_ok = False
        components["ejabberd"] = {"ok": False, "error": str(e)}
    if not ej_ok:
        problems.append({"code": "ejabberd", "title": "Сервер Hydra недоступен", "severity": "critical"})

    # PostgreSQL
    try:
        db = db_health()
    except Exception as e:
        db = {"ok": False, "error": str(e)}
    components["db"] = db
    if db.get("ok") is False:
        problems.append({"code": "db", "title": "База данных недоступна", "severity": "critical"})

    # MUC service (only meaningful when ejabberd itself is up)
    try:
        _mout, _merr, mcode = ej_result(["muc_online_rooms", MUC_SERVICE])
        muc_ok = mcode == 0
    except Exception:
        muc_ok = False
    components["muc"] = {"ok": muc_ok, "service": MUC_SERVICE}
    if not muc_ok and ej_ok:
        problems.append({"code": "muc", "title": "MUC-сервис недоступен", "severity": "critical"})

    # TLS certificate
    try:
        tls = tls_health()
    except Exception as e:
        tls = {"ok": None, "error": str(e)}
    components["tls"] = {k: v for k, v in tls.items() if k != "checked"}
    if tls.get("daysLeft") is not None and tls["daysLeft"] < 14:
        problems.append({"code": "tls", "title": "TLS-сертификат истекает через %d дн." % tls["daysLeft"], "severity": "warning"})

    # Host resources
    try:
        m = mem(); d = disk(); cpu = cpu_percent(); net = net_rate()
    except Exception as e:
        print(json.dumps({"time": int(time.time()*1000), "health_resource_error": str(e)[:200]}), flush=True)
        m = {"percent": 0}; d = {"percent": 0}; cpu = 0; net = {"rxBps":0,"txBps":0}
    components["memory"] = {"ok": m.get("percent", 0) < 90, "percent": m.get("percent", 0)}
    components["disk"] = {"ok": d.get("percent", 0) < 90, "percent": d.get("percent", 0)}
    components["cpu"] = {"ok": cpu < 95, "percent": cpu}
    components["net"] = {"ok": True, "rxBps": net.get("rxBps", 0), "txBps": net.get("txBps", 0)}
    try:
        bkp = backup_metrics()
        components["backup"] = {"ok": bkp.get("count", 0) > 0, "count": bkp.get("count", 0), "lastAgeSec": bkp.get("lastAgeSec"), "totalSize": bkp.get("totalSize")}
    except Exception:
        components["backup"] = {"ok": None}
    if m.get("percent", 0) >= 90:
        problems.append({"code": "memory", "title": "Память: %s%%" % m.get("percent"), "severity": "critical"})
    if d.get("percent", 0) >= 90:
        problems.append({"code": "disk", "title": "Диск: %s%%" % d.get("percent"), "severity": "critical"})
    if cpu >= 95:
        problems.append({"code": "cpu", "title": "CPU: %s%%" % cpu, "severity": "warning"})

    result = {
        "ok": not problems,
        "checkedAt": int(time.time() * 1000),
        "problems": problems,
        "components": components,
    }
    try:
        from hg_panel.alerts import check_alerts
        check_alerts(result)
    except Exception:
        pass
    return result
