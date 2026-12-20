"""ejabberd backups: create (docker cp), retention prune.
Вынесено из api.py дословно (P2). restore_ejabberd_backup остался
в core.py (вызывается из snapshot-контекста)."""
import json
import os
import time
from hg_panel.core import CONTAINER, ej_result, ensure_backup_dir, run  # noqa: F401
from hg_panel.audit import BACKUP_DIR  # noqa: F401

def create_ejabberd_backup():
    ensure_backup_dir()
    ts = time.strftime("%Y%m%d-%H%M%S")
    name = "ejabberd-%s.backup" % ts
    host_path = os.path.join(BACKUP_DIR, name)
    # copy into container, run backup, copy back
    container_tmp = "/tmp/" + name
    out, err, code = ej_result(["backup", container_tmp], timeout=120)
    if code != 0:
        return None, (err or out or "backup_failed")
    cp_out, cp_err, cp_code = run(["docker", "cp", CONTAINER + ":" + container_tmp, host_path], timeout=60)
    run(["docker", "exec", CONTAINER, "rm", "-f", container_tmp], timeout=10)
    if cp_code != 0:
        return None, (cp_err or cp_out or "copy_failed")
    try: os.chmod(host_path, 0o600)
    except OSError: pass
    try:
        pruned = prune_ejabberd_backups()
        if pruned:
            print(json.dumps({"time": int(time.time() * 1000), "backup_pruned": pruned}, ensure_ascii=False), flush=True)
    except Exception:
        pass
    return name, None

def prune_ejabberd_backups():
    """Retention for panel-made ejabberd-*.backup files only (JSON exports and
    room backups are never touched): keep the newest ADMIN_BACKUP_KEEP files
    and drop copies older than ADMIN_BACKUP_MAX_AGE_DAYS (always keep >=1)."""
    try:
        keep = max(1, int(os.environ.get("ADMIN_BACKUP_KEEP", "14")))
    except Exception:
        keep = 14
    try:
        max_age_days = max(1, int(os.environ.get("ADMIN_BACKUP_MAX_AGE_DAYS", "30")))
    except Exception:
        max_age_days = 30
    ensure_backup_dir()
    now = time.time()
    files = []
    for name in os.listdir(BACKUP_DIR):
        if not (name.startswith("ejabberd-") and name.endswith(".backup")):
            continue
        p = os.path.join(BACKUP_DIR, name)
        try:
            files.append((os.stat(p).st_mtime, p))
        except OSError:
            continue
    files.sort(reverse=True)
    pruned = 0
    for idx, (mtime, p) in enumerate(files):
        too_many = idx >= keep
        too_old = idx > 0 and (now - mtime) > max_age_days * 86400
        if too_many or too_old:
            try:
                os.unlink(p); pruned += 1
            except OSError:
                pass
    return pruned
