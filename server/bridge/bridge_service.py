#!/usr/bin/env python3
"""hydra-bridge service skeleton.

MVP skeleton: no real Telegram/Matrix/WA sync yet.
Provides:
- local health/status HTTP endpoints (127.0.0.1)
- DB initialization
- login-state placeholders for bot/mini-app control plane

Real provider workers will be added in later stages.
"""
from __future__ import annotations

import json
import os
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

from bridge_db import (
    clear_login_state,
    get_login_state,
    init_db,
    list_accounts,
    set_account_status,
    status_summary,
    upsert_login_state,
)

BIND = os.environ.get("HG_BRIDGE_BIND", "127.0.0.1")
PORT = int(os.environ.get("HG_BRIDGE_PORT", "8790"))
SERVICE_NAME = "hydra-bridge"
VERSION = "0.1.0-skeleton"


def _json(handler: BaseHTTPRequestHandler, code: int, payload: dict) -> None:
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    handler.send_response(code)
    handler.send_header("Content-Type", "application/json; charset=utf-8")
    handler.send_header("Content-Length", str(len(body)))
    handler.end_headers()
    handler.wfile.write(body)


class Handler(BaseHTTPRequestHandler):
    server_version = "hydra-bridge/0.1"

    def log_message(self, fmt, *args):  # quieter; journald captures stdout/stderr if needed
        return

    def do_GET(self):  # noqa: N802
        parsed = urlparse(self.path)
        qs = parse_qs(parsed.query)
        if parsed.path == "/health":
            return _json(self, 200, {"ok": True, "service": SERVICE_NAME, "version": VERSION, "mode": "skeleton"})
        if parsed.path == "/status":
            owner = (qs.get("owner_jid") or [""])[0].strip().lower()
            if not owner:
                return _json(self, 400, {"ok": False, "error": "owner_jid_required"})
            return _json(self, 200, {"ok": True, "status": status_summary(owner), "accounts": list_accounts(owner)})
        return _json(self, 404, {"ok": False, "error": "not_found"})

    def do_POST(self):  # noqa: N802
        parsed = urlparse(self.path)
        length = int(self.headers.get("Content-Length") or "0")
        raw = self.rfile.read(length) if length > 0 else b"{}"
        try:
            data = json.loads(raw.decode("utf-8") or "{}")
        except Exception:
            return _json(self, 400, {"ok": False, "error": "invalid_json"})
        owner = str(data.get("owner_jid") or "").strip().lower()
        provider = str(data.get("provider") or "telegram").strip().lower()

        if parsed.path == "/link/start":
            if not owner:
                return _json(self, 400, {"ok": False, "error": "owner_jid_required"})
            if provider not in ("telegram", "matrix", "whatsapp"):
                return _json(self, 400, {"ok": False, "error": "unsupported_provider"})
            # Skeleton: only Telegram is planned for MVP; others are marked unsupported for now.
            if provider != "telegram":
                upsert_login_state(owner, provider, "unsupported", ttl_sec=300)
                return _json(self, 501, {"ok": False, "error": "provider_not_implemented", "provider": provider})
            upsert_login_state(owner, provider, "awaiting_phone", ttl_sec=600)
            return _json(self, 200, {"ok": True, "provider": provider, "step": "awaiting_phone",
                                     "message": "MVP skeleton: MTProto login not wired yet. Next step: implement phone->code->2FA."})

        if parsed.path == "/link/cancel":
            if not owner:
                return _json(self, 400, {"ok": False, "error": "owner_jid_required"})
            clear_login_state(owner, provider)
            return _json(self, 200, {"ok": True, "provider": provider, "cancelled": True})

        if parsed.path == "/disconnect":
            if not owner:
                return _json(self, 400, {"ok": False, "error": "owner_jid_required"})
            # Skeleton: mark known accounts disabled; real session wipe/logout comes in next stages.
            changed = 0
            for acc in list_accounts(owner):
                if provider and acc.get("provider") != provider:
                    continue
                set_account_status(int(acc["id"]), "disabled")
                changed += 1
            clear_login_state(owner, provider)
            return _json(self, 200, {"ok": True, "provider": provider, "disabled_accounts": changed})

        return _json(self, 404, {"ok": False, "error": "not_found"})


def main() -> None:
    init_db()
    server = ThreadingHTTPServer((BIND, PORT), Handler)
    print(f"[{SERVICE_NAME}] listening on http://{BIND}:{PORT} ({VERSION})", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
