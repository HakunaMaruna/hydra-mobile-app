"""File manager for panel: upload/list/delete files in a dedicated uploads folder.
Files are served directly by Caddy from /opt/haligali-server-admin/uploads/ at
https://panel.hydrachat.online/uploads/<name>.
"""
import os
import re
import time
import mimetypes

UPLOADS_DIR = os.environ.get("PANEL_UPLOADS_DIR", "/opt/haligali-server-admin/uploads")
MAX_UPLOAD_SIZE = 25 * 1024 * 1024  # 25 MB
ALLOWED_EXT = {
    "jpg", "jpeg", "png", "webp", "gif",
    "pdf", "txt", "md", "json", "csv",
    "zip", "7z", "tar", "gz",
    "mp4", "webm", "mp3", "ogg", "wav",
    "apk",
}
# SVG intentionally excluded: active content can cause stored XSS on same origin.
IMAGE_EXT = {"jpg", "jpeg", "png", "webp", "gif"}

_SAFE_NAME_RE = re.compile(r"[^a-zA-Z0-9._-]+")


def ensure_uploads_dir():
    os.makedirs(UPLOADS_DIR, exist_ok=True)
    return UPLOADS_DIR


def safe_filename(name: str) -> str:
    """Sanitize filename: keep basename, replace unsafe chars, prevent empty/dot names."""
    name = os.path.basename((name or "").strip())
    name = name.replace("\x00", "")
    name = _SAFE_NAME_RE.sub("_", name).strip("._")
    if not name:
        name = "file"
    # limit length
    if len(name) > 180:
        stem, dot, ext = name.rpartition(".")
        if dot and stem:
            name = stem[:180 - len(ext) - 1] + "." + ext
        else:
            name = name[:180]
    return name


def _ext(name: str) -> str:
    return name.rsplit(".", 1)[-1].lower() if "." in name else ""


def allowed_filename(name: str) -> bool:
    ext = _ext(name)
    return ext in ALLOWED_EXT


def unique_name(name: str) -> str:
    """Avoid overwriting: add -2, -3, ... if file exists."""
    ensure_uploads_dir()
    base = name
    stem, dot, ext = base.rpartition(".")
    if not dot:
        stem, ext = base, ""
    candidate = base
    n = 2
    while os.path.exists(os.path.join(UPLOADS_DIR, candidate)):
        suffix = f"-{n}"
        if ext:
            candidate = f"{stem}{suffix}.{ext}"
        else:
            candidate = f"{stem}{suffix}"
        n += 1
        if n > 9999:
            candidate = f"{stem}-{int(time.time())}.{ext}" if ext else f"{stem}-{int(time.time())}"
            break
    return candidate


def save_upload(name: str, data: bytes) -> dict:
    ensure_uploads_dir()
    if not isinstance(data, (bytes, bytearray)):
        raise ValueError("bad_data")
    if len(data) > MAX_UPLOAD_SIZE:
        raise ValueError("too_large")
    if len(data) == 0:
        raise ValueError("empty")
    name = safe_filename(name)
    if not allowed_filename(name):
        raise ValueError("bad_ext")
    name = unique_name(name)
    path = os.path.join(UPLOADS_DIR, name)
    # final safety: ensure path is inside UPLOADS_DIR
    real_dir = os.path.realpath(UPLOADS_DIR)
    real_path = os.path.realpath(path)
    if not real_path.startswith(real_dir + os.sep) and real_path != real_dir:
        raise ValueError("bad_path")
    tmp = path + ".tmp"
    with open(tmp, "wb") as f:
        f.write(data)
    os.replace(tmp, path)
    st = os.stat(path)
    return {
        "ok": True,
        "name": name,
        "size": st.st_size,
        "mtime": int(st.st_mtime * 1000),
        "url": "/uploads/" + name,
        "is_image": _ext(name) in IMAGE_EXT,
    }


def list_files() -> dict:
    ensure_uploads_dir()
    items = []
    try:
        for name in os.listdir(UPLOADS_DIR):
            if name.startswith("."):
                continue
            path = os.path.join(UPLOADS_DIR, name)
            if not os.path.isfile(path):
                continue
            try:
                st = os.stat(path)
            except OSError:
                continue
            ext = _ext(name)
            items.append({
                "name": name,
                "size": st.st_size,
                "mtime": int(st.st_mtime * 1000),
                "url": "/uploads/" + name,
                "is_image": ext in IMAGE_EXT,
                "ext": ext,
            })
    except OSError:
        pass
    items.sort(key=lambda x: x.get("mtime") or 0, reverse=True)
    total_size = sum(int(x.get("size") or 0) for x in items)
    return {"items": items, "total": len(items), "totalSize": total_size}


def delete_file(name: str) -> bool:
    ensure_uploads_dir()
    name = safe_filename(name)
    if not name or name in (".", ".."):
        return False
    path = os.path.join(UPLOADS_DIR, name)
    real_dir = os.path.realpath(UPLOADS_DIR)
    real_path = os.path.realpath(path)
    if not real_path.startswith(real_dir + os.sep):
        return False
    if not os.path.isfile(path):
        return False
    os.remove(path)
    return True
