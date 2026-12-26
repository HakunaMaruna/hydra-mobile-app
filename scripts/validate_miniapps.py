#!/usr/bin/env python3
"""Validate the public mini-app catalog and its local assets.

The landing catalog is the single source of truth for editorial mini-apps.
This check prevents regressions where an app disappears from catalog.json or
a card points to a screenshot/logo that is not shipped in the repository.

Run from the repository root:
    python3 scripts/validate_miniapps.py
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from typing import Iterable

PUBLIC_BASE = "https://hydrachat.online/"
# Public apps that must stay registered. Removing one intentionally means
# updating this list in the same change (so the removal is explicit in review).
REQUIRED_APP_IDS = (
    "weather_app",
    "currency_app",
    "xytor_vps",
    "botfather_app",
    "bridge",
    "max_web",
    "vpn_indicator",
)


def _local_asset(url: str, root: str) -> str | None:
    """Map a public landing URL to its repository file, or None if external."""
    if not isinstance(url, str) or not url.startswith(PUBLIC_BASE):
        return None
    rel = url[len(PUBLIC_BASE):].split("?", 1)[0].split("#", 1)[0]
    if not rel or rel.startswith("/") or ".." in rel.split("/"):
        return ""
    return os.path.join(root, "landing", rel)


def validate(catalog_path: str, root: str, required_ids: Iterable[str] = REQUIRED_APP_IDS) -> list[str]:
    errors: list[str] = []
    try:
        with open(catalog_path, encoding="utf-8") as f:
            data = json.load(f)
    except Exception as exc:
        return [f"cannot read {catalog_path}: {exc}"]

    apps = data.get("apps") if isinstance(data, dict) else None
    if not isinstance(apps, list):
        return [f"{catalog_path}: top-level 'apps' must be a list"]

    seen: set[str] = set()
    for idx, app in enumerate(apps):
        where = f"apps[{idx}]"
        if not isinstance(app, dict):
            errors.append(f"{where}: must be an object")
            continue
        app_id = app.get("id")
        if not isinstance(app_id, str) or not app_id.strip():
            errors.append(f"{where}: missing id")
            continue
        app_id = app_id.strip()
        where = f"app {app_id!r}"
        if app_id in seen:
            errors.append(f"{where}: duplicate id")
        seen.add(app_id)

        for field in ("title", "type", "url"):
            if not isinstance(app.get(field), str) or not app.get(field).strip():
                errors.append(f"{where}: missing {field}")

        url_fields = [("url", app.get("url")), ("photo", app.get("photo")),
                      ("preview", app.get("preview"))]
        screenshots = app.get("screenshots") or []
        if not isinstance(screenshots, list):
            errors.append(f"{where}: screenshots must be a list")
            screenshots = []
        url_fields.extend((f"screenshots[{i}]", shot) for i, shot in enumerate(screenshots))

        for field, url in url_fields:
            local = _local_asset(url, root)
            if local is None:
                continue
            if not local:
                errors.append(f"{where}: invalid local URL in {field}: {url!r}")
            elif not os.path.isfile(local):
                errors.append(f"{where}: missing asset for {field}: {url} -> {local}")

    for app_id in required_ids:
        if app_id not in seen:
            errors.append(f"required mini app missing from catalog: {app_id}")

    return errors


def validate_widgets(catalog_path: str, root: str) -> list[str]:
    """Validate the widget entity catalog and its widget page assets."""
    errors: list[str] = []
    try:
        with open(catalog_path, encoding="utf-8") as f:
            data = json.load(f)
    except Exception as exc:
        return [f"cannot read {catalog_path}: {exc}"]
    widgets = data.get("widgets") if isinstance(data, dict) else None
    if not isinstance(widgets, list):
        return [f"{catalog_path}: top-level 'widgets' must be a list"]
    seen = set()
    kinds = set()
    allowed_perms = {"network", "storage", "chat", "vpn_status"}
    for idx, w in enumerate(widgets):
        where = f"widgets[{idx}]"
        if not isinstance(w, dict):
            errors.append(f"{where}: must be an object")
            continue
        wid = str(w.get("id") or "").strip()
        if not wid:
            errors.append(f"{where}: missing id")
            continue
        if wid in seen:
            errors.append(f"widget {wid!r}: duplicate id")
        seen.add(wid)
        if not wid.endswith("_widget"):
            errors.append(f"widget {wid!r}: id must end with _widget")
        if w.get("type") != "widget":
            errors.append(f"widget {wid!r}: type must be 'widget'")
        for field in ("title", "url"):
            if not isinstance(w.get(field), str) or not w.get(field).strip():
                errors.append(f"widget {wid!r}: missing {field}")
        if not str(w.get("url") or "").startswith("https://"):
            errors.append(f"widget {wid!r}: url must be https")
        open_url = str(w.get("open_url") or "")
        if open_url and not open_url.startswith("https://"):
            errors.append(f"widget {wid!r}: open_url must be https")
        mid = str(w.get("miniapp_id") or "")
        kind = "miniapp" if mid else "standalone"
        kinds.add(kind)
        if w.get("widget_kind") and w.get("widget_kind") != kind:
            errors.append(f"widget {wid!r}: widget_kind must match miniapp_id")
        perms = w.get("permissions") or []
        if not isinstance(perms, list) or any(str(p) not in allowed_perms for p in perms):
            errors.append(f"widget {wid!r}: invalid permissions")
        for field in ("url", "open_url"):
            local = _local_asset(w.get(field), root)
            if local is not None:
                if not local:
                    errors.append(f"widget {wid!r}: invalid local URL in {field}")
                elif not os.path.isfile(local):
                    errors.append(f"widget {wid!r}: missing asset for {field}: {local}")
    if "standalone" not in kinds:
        errors.append("widget catalog must include a standalone <name>_widget")
    if "miniapp" not in kinds:
        errors.append("widget catalog must include a widget attached to a mini-app")
    for wid in ("vpn_widget", "weather_widget"):
        if wid not in seen:
            errors.append(f"required widget missing from catalog: {wid}")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("catalog", nargs="?", default="landing/miniapps/catalog.json")
    parser.add_argument("--widgets", default="landing/widgets/catalog.json")
    parser.add_argument("--root", default=".")
    args = parser.parse_args()

    errors = validate(args.catalog, args.root)
    if os.path.isfile(os.path.join(args.root, args.widgets.lstrip("/"))):
        errors.extend(validate_widgets(os.path.join(args.root, args.widgets.lstrip("/")), args.root))
    if errors:
        print("Mini-app catalog validation FAILED:", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    with open(args.catalog, encoding="utf-8") as f:
        apps = json.load(f).get("apps", [])
    widgets_count = 0
    wpath = os.path.join(args.root, args.widgets.lstrip("/"))
    if os.path.isfile(wpath):
        with open(wpath, encoding="utf-8") as f:
            widgets_count = len(json.load(f).get("widgets", []))
    print(f"Mini-app catalog OK: {len(apps)} apps, {widgets_count} widgets, required IDs and assets present")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
