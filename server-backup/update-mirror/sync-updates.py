#!/usr/bin/env python3
"""Synchronize the Hydra Android update mirror on the backup server.

GitHub Actions is the canonical publisher. This script periodically fetches
apk-latest/latest.json, downloads both flavor APKs, verifies their SHA-256
hashes and sizes, then atomically publishes a backup-specific latest.json
whose APK URLs point at backup.h2onetwork.pro.

Only the standard library is used so the job can run from cron on the small
backup host.
"""

import argparse
import copy
import fcntl
import hashlib
import json
import os
import re
import sys
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

DEFAULT_SOURCE = (
    "https://github.com/HakunaMaruna/hydra-mobile-app/releases/"
    "download/apk-latest/latest.json"
)
DEFAULT_PUBLIC_BASE = "https://backup.h2onetwork.pro/updates"
EXPECTED_PACKAGES = {
    "alice": "com.haligali.messenger.alice",
    "bob": "com.haligali.messenger.bob",
    "hydra-beta": "com.haligali.messenger.hydrabeta",
}
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
PUBLIC_RELEASE_API = (
    "https://api.github.com/repos/HakunaMaruna/hydra-mobile-app/releases/latest"
)
SEMVER_RE = re.compile(r"^\d+\.\d+\.\d+$")


def log(message):
    stamp = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
    print(f"[{stamp}] {message}", flush=True)


def fetch_bytes(url, max_bytes, description):
    request = urllib.request.Request(
        url,
        headers={
            "Accept": "application/json, application/vnd.android.package-archive",
            "User-Agent": "hydra-update-mirror/1.0",
        },
    )
    with urllib.request.urlopen(request, timeout=60) as response:
        data = response.read(max_bytes + 1)
    if len(data) > max_bytes:
        raise ValueError(f"{description} exceeds {max_bytes} bytes: {url}")
    return data


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def download_verified(url, destination, expected_sha, expected_size):
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.exists() and destination.stat().st_size == expected_size:
        if sha256_file(destination) == expected_sha:
            log(f"already present: {destination.name}")
            return

    temporary = destination.with_name(destination.name + f".part-{os.getpid()}")
    request = urllib.request.Request(
        url,
        headers={
            "Accept": "application/vnd.android.package-archive",
            "User-Agent": "hydra-update-mirror/1.0",
        },
    )
    digest = hashlib.sha256()
    downloaded = 0
    try:
        with urllib.request.urlopen(request, timeout=120) as response:
            with open(temporary, "wb") as output:
                while True:
                    chunk = response.read(1024 * 1024)
                    if not chunk:
                        break
                    downloaded += len(chunk)
                    if downloaded > expected_size:
                        raise ValueError(f"download exceeded expected size for {destination.name}")
                    digest.update(chunk)
                    output.write(chunk)
                output.flush()
                os.fsync(output.fileno())
        if downloaded != expected_size:
            raise ValueError(
                f"size mismatch for {destination.name}: expected {expected_size}, got {downloaded}"
            )
        if digest.hexdigest() != expected_sha:
            raise ValueError(f"SHA-256 mismatch for {destination.name}")
        os.replace(temporary, destination)
        log(f"downloaded: {destination.name} ({downloaded} bytes)")
    finally:
        try:
            if temporary.exists():
                temporary.unlink()
        except OSError:
            pass


def validate_manifest(manifest, version_code):
    if manifest.get("schema") != 1:
        raise ValueError("unsupported manifest schema")
    if manifest.get("versionCode") != version_code:
        raise ValueError("manifest version does not match requested build")
    flavors = manifest.get("flavors")
    if not isinstance(flavors, dict):
        raise ValueError("manifest has no flavors object")

    for flavor, package_name in EXPECTED_PACKAGES.items():
        entry = flavors.get(flavor)
        if not isinstance(entry, dict):
            if flavor == "hydra-beta":
                continue  # optional until the workflow publishes beta
            raise ValueError(f"manifest missing flavor: {flavor}")
        if entry.get("packageName") != package_name:
            raise ValueError(f"{flavor}: unexpected packageName")
        url = entry.get("apkUrl", "")
        parsed = urllib.parse.urlparse(url)
        expected_name = f"app-{flavor}-{version_code}.apk"
        if parsed.scheme != "https" or parsed.netloc != "github.com":
            raise ValueError(f"{flavor}: canonical APK URL must be on github.com")
        if Path(parsed.path).name != expected_name:
            raise ValueError(f"{flavor}: unexpected APK filename")
        if not SHA256_RE.match(str(entry.get("sha256", ""))):
            raise ValueError(f"{flavor}: invalid SHA-256")
        size = entry.get("sizeBytes")
        if not isinstance(size, int) or size <= 0 or size > 150 * 1024 * 1024:
            raise ValueError(f"{flavor}: invalid sizeBytes")


def atomic_write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(path.name + f".tmp-{os.getpid()}")
    try:
        with open(temporary, "w", encoding="utf-8") as stream:
            json.dump(value, stream, ensure_ascii=False, indent=2)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
    finally:
        try:
            if temporary.exists():
                temporary.unlink()
        except OSError:
            pass


def sync_public_release(destination_dir, public_base, rewritten, keep_names):
    """Mirror the public Hydra release (flavor "hydra") into latest.json.

    The test-channel manifest has no hydra entry, so installed release
    builds found no usable source on the mirror. The version release
    carries its own latest.json asset; fetch it, download the APK here,
    and inject a rewritten hydra flavor. Any failure is only a warning —
    the test mirror must keep publishing regardless.
    """
    try:
        api = json.loads(fetch_bytes(PUBLIC_RELEASE_API, 1024 * 1024, "release api").decode("utf-8"))
        tag = str(api.get("tag_name", "")).lstrip("v")
        if not SEMVER_RE.match(tag):
            log(f"public release: unexpected tag {tag!r}; skipped")
            return
        assets = {a.get("name"): a for a in api.get("assets", []) if isinstance(a, dict)}
        manifest_asset = assets.get("latest.json")
        if not manifest_asset:
            log("public release: no latest.json asset; skipped")
            return
        manifest = json.loads(
            fetch_bytes(manifest_asset["browser_download_url"], 1024 * 1024, "release manifest").decode("utf-8")
        )
        entry = (manifest.get("flavors") or {}).get("hydra") or {}
        if entry.get("packageName") != "com.haligali.messenger.hydra":
            log("public release: latest.json has no hydra flavor; skipped")
            return
        if not SHA256_RE.match(str(entry.get("sha256", ""))):
            log("public release: invalid sha256; skipped")
            return
        size = entry.get("sizeBytes")
        vc = entry.get("versionCode")
        if not isinstance(size, int) or size <= 0 or not isinstance(vc, int) or vc <= 0:
            log("public release: invalid size/versionCode; skipped")
            return
        filename = f"app-hydra-{vc}.apk"
        download_verified(entry["apkUrl"], destination_dir / filename, entry["sha256"], size)
        mirrored = dict(entry)
        mirrored["apkUrl"] = public_base.rstrip("/") + "/" + urllib.parse.quote(filename)
        rewritten.setdefault("flavors", {})["hydra"] = mirrored
        keep_names.add(filename)
        log(f"public release mirrored: hydra {entry.get('versionName')} (vc {vc})")
    except Exception as exc:
        log(f"WARNING public release sync skipped: {exc}")


def prune_old_apks(destination_dir, keep_names):
    for path in destination_dir.glob("app-*.apk"):
        if path.name not in keep_names:
            log(f"pruning old APK: {path.name}")
            path.unlink()


def main():
    script_dir = Path(__file__).resolve().parent
    parser = argparse.ArgumentParser(description="Synchronize the Hydra update mirror")
    parser.add_argument("--source", default=DEFAULT_SOURCE, help="canonical GitHub latest.json URL")
    parser.add_argument("--public-base", default=DEFAULT_PUBLIC_BASE, help="public mirror base URL")
    parser.add_argument("--dest-dir", default="/srv/updates", help="web-served updates directory")
    parser.add_argument(
        "--state-file",
        default=str(script_dir / "state.json"),
        help="local sync state file, outside the web root",
    )
    args = parser.parse_args()

    destination_dir = Path(args.dest_dir)
    state_file = Path(args.state_file)
    state_file.parent.mkdir(parents=True, exist_ok=True)
    lock_file = open(state_file.with_suffix(".lock"), "a+", encoding="utf-8")
    try:
        try:
            fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            log("another sync is already running; exiting")
            return 0

        raw = fetch_bytes(args.source, 1024 * 1024, "manifest")
        manifest = json.loads(raw.decode("utf-8"))
        version_code = manifest.get("versionCode")
        if not isinstance(version_code, int) or version_code <= 0:
            raise ValueError("manifest has no positive integer versionCode")
        validate_manifest(manifest, version_code)

        try:
            current_vc = json.loads((destination_dir / "latest.json").read_text(encoding="utf-8")).get("versionCode") or 0
        except Exception:
            current_vc = 0
        if isinstance(current_vc, int) and version_code < current_vc:
            log(f"skip downgrade: remote {version_code} < local {current_vc}")
            return 0

        rewritten = copy.deepcopy(manifest)
        keep_names = set()
        state_files = {}
        for flavor in EXPECTED_PACKAGES:
            if flavor not in manifest["flavors"]:
                continue
            entry = manifest["flavors"][flavor]
            filename = f"app-{flavor}-{version_code}.apk"
            keep_names.add(filename)
            destination = destination_dir / filename
            download_verified(
                entry["apkUrl"],
                destination,
                entry["sha256"],
                entry["sizeBytes"],
            )
            rewritten["flavors"][flavor]["apkUrl"] = (
                args.public_base.rstrip("/") + "/" + urllib.parse.quote(filename)
            )
            state_files[flavor] = {
                "file": filename,
                "sha256": entry["sha256"],
                "sizeBytes": entry["sizeBytes"],
            }

        sync_public_release(destination_dir, args.public_base, rewritten, keep_names)

        atomic_write_json(destination_dir / "latest.json", rewritten)
        prune_old_apks(destination_dir, keep_names)
        atomic_write_json(
            state_file,
            {
                "versionCode": version_code,
                "syncedAt": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
                "source": args.source,
                "files": state_files,
            },
        )
        log(f"mirror is at version {version_code}")
        return 0
    except Exception as exc:  # cron should report the failure in its log
        log(f"ERROR: {exc}")
        return 1
    finally:
        lock_file.close()


if __name__ == "__main__":
    sys.exit(main())
