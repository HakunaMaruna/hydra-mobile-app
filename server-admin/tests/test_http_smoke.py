#!/usr/bin/env python3
"""Integration smoke: boot api.py as __main__ on a scratch port, login over
HTTP, hit key read-only endpoints. Catches P2 split regressions that unit
tests miss (module-global visibility, Handler wiring, auth flow)."""
import json, os, subprocess, sys, tempfile, time, urllib.request, urllib.error, http.cookiejar, socket, signal

HERE = os.path.dirname(os.path.abspath(__file__))
API = os.path.join(os.path.dirname(HERE), "api.py")

def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port

tmp = tempfile.mkdtemp(prefix="hg-panel-test-")
pwfile = os.path.join(tmp, "pw.txt")
open(pwfile, "w").write("integration-test-pw\n")

env = dict(os.environ)
env.update({
    "EJABBERD_DOMAIN": "test.example",
    "EJABBERD_MUC": "conference.test.example",
    "EJABBERD_CONTAINER": "test-ejabberd",
    "ADMIN_USERNAME": "admin",
    "ADMIN_PASSWORD_FILE": pwfile,
    "ADMIN_PASSWORD": "",
    "ADMIN_WARM_ENABLED": "0",
    "ADMIN_COOKIE_SECURE": "0",
    "HOST": "127.0.0.1",
    "PORT": str(free_port()),
    "ADMIN_METRICS_DB": os.path.join(tmp, "metrics.db"),
    "ADMIN_AUDIT_DB": os.path.join(tmp, "audit.db"),
    "ADMIN_ACCOUNTS_FILE": os.path.join(tmp, "accounts.json"),
    "ADMIN_BACKUP_DIR": os.path.join(tmp, "backups"),
    "POWERDNS_API_URL": "http://127.0.0.1:18081",
    "POWERDNS_API_KEY": "test",
})
# pythonpath so `import hg_panel` works when run as script from another cwd
env["PYTHONPATH"] = os.path.dirname(API) + os.pathsep + env.get("PYTHONPATH", "")

proc = subprocess.Popen([sys.executable, API], env=env,
                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
base = f"http://127.0.0.1:{env['PORT']}"
fails = []

def check(name, cond, detail=""):
    print(("PASS " if cond else "FAIL ") + name + (f" :: {detail}" if detail and not cond else ""))
    if not cond:
        fails.append(name)

try:
    # wait for health
    ok = False
    for _ in range(60):
        time.sleep(0.5)
        try:
            with urllib.request.urlopen(base + "/api/health", timeout=3) as r:
                if r.status == 200:
                    ok = True
                    break
        except Exception:
            pass
        if proc.poll() is not None:
            break
    check("server boots and /api/health 200", ok)
    if not ok:
        out = proc.stdout.read() if proc.stdout else ""
        print("SERVER OUTPUT:\n", out[-3000:])
        sys.exit(1)

    cj = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))
    csrf = [""]

    def req(method, path, body=None):
        data = json.dumps(body).encode() if body is not None else None
        r = urllib.request.Request(base + path, data=data, method=method,
                                     headers={"Content-Type": "application/json", "X-CSRF-Token": csrf[0]})
        try:
            with opener.open(r, timeout=20) as resp:
                return resp.status, json.loads(resp.read().decode() or "{}")
        except urllib.error.HTTPError as e:
            try:
                return e.code, json.loads(e.read().decode() or "{}")
            except Exception:
                return e.code, {}

    st, d = req("POST", "/api/login", {"username": "admin", "password": "integration-test-pw"})
    check("login with file password", st == 200 and d.get("ok") is True, str(d)[:200])
    csrf[0] = d.get("csrfToken") or ""

    st, d = req("POST", "/api/login", {"username": "admin", "password": "wrong"})
    check("login wrong password rejected", st in (401, 403, 429), f"st={st}")

    for path, key in [("/api/alerts/status", "deliveriesOk"),
                      ("/api/alerts/history?limit=5", "items"),
                      ("/api/powerdns/status", "ok"),
                      ("/api/warm", "runs"),
                      ("/api/certificates", "items")]:
        st, d = req("GET", path)
        check(f"GET {path} 200 with {key}", st == 200 and key in d, f"st={st} body={str(d)[:150]}")

    # unauthenticated fresh opener must be rejected
    anon = urllib.request.build_opener()
    try:
        r = urllib.request.Request(base + "/api/alerts/history")
        with anon.open(r, timeout=10) as resp:
            st = resp.status
    except urllib.error.HTTPError as e:
        st = e.code
    check("history requires auth (anon)", st in (401, 403), f"st={st}")
finally:
    proc.send_signal(signal.SIGTERM)
    try:
        out, _ = proc.communicate(timeout=10)
    except Exception:
        proc.kill()
        out, _ = proc.communicate(timeout=10)
    if fails:
        print("--- server output (tail) ---")
        print("\n".join(out.splitlines()[-25:]))

print(f"\n=== HTTP SMOKE: {len(fails)} failures ===")
sys.exit(1 if fails else 0)
