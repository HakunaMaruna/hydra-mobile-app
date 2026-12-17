#!/usr/bin/env python3
"""Hydra release announcer bot (lives on the backup server).

Polls the update manifests (backup mirror first, GitHub as fallback). When a
new versionCode appears, it publishes one article post into the news channel
with a small cover image, a short description and download links.

Transport: a short-lived slixmpp session per run (cron friendly). By default
it connects through an SSH tunnel to ejabberd's loopback C2S port on the main
server, so the bot password never crosses the public internet in clear text.

Only the announcements are idempotent: state.json stores the last announced
versionCode and is updated only after a successful send.
"""

import argparse
import asyncio
import html
import json
import os
import ssl
import subprocess
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path

DEFAULT_MANIFESTS = [
    "https://backup.h2onetwork.pro/updates/latest.json",
    "https://github.com/HakunaMaruna/hydra-mobile-app/releases/download/apk-latest/latest.json",
]
DEFAULT_REPO = "https://github.com/HakunaMaruna/hydra-mobile-app"
DEFAULT_COVER = "https://panel.hydrachat.online/uploads/1797426595720.jpg"

def cover_url_for_release(rel):
    """Derive the cover image URL for a release from its APK URL.

    Tries the derived .jpg URL; if it doesn't exist (HTTP 404/HEAD fails),
    falls back to DEFAULT_COVER.
    """
    import urllib.request
    apk_url = str(rel.get("apkUrl") or "")
    if apk_url.endswith(".apk"):
        candidate = apk_url[:-4] + ".jpg"
        try:
            req = urllib.request.Request(candidate, method="HEAD")
            req.add_header("User-Agent", "hydra-release-bot/1.0")
            with urllib.request.urlopen(req, timeout=5) as resp:
                if 200 <= resp.status < 300:
                    return candidate
        except Exception:
            pass
    return DEFAULT_COVER


def log(*args):
    print("[release-bot]", *args, flush=True)


def load_env_file(path):
    values = {}
    try:
        for line in Path(path).read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip().strip('"').strip("'")
    except FileNotFoundError:
        pass
    return values


def fetch_json(url, timeout=30):
    req = urllib.request.Request(url, headers={"User-Agent": "hydra-release-bot/1.0", "Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read(1024 * 1024).decode("utf-8"))


def fetch_release(manifest_urls):
    """Return (manifest, is_from_backup) for the highest valid version, or (None, False)."""
    best = None
    best_from_backup = False
    for index, url in enumerate(manifest_urls):
        try:
            data = fetch_json(url)
        except Exception as e:
            log("manifest failed", url, repr(e))
            continue
        try:
            code = int(data.get("versionCode") or 0)
            flavors = data.get("flavors") or {}
            if code <= 0 or "alice" not in flavors or "bob" not in flavors:
                continue
        except Exception:
            continue
        if best is None or code > int(best.get("versionCode") or 0):
            best = data
            best_from_backup = index == 0
        log("manifest source", url, "version", code)
    return best, best_from_backup


def backup_apk_url(apk_url):
    name = Path(urllib.parse.urlparse(apk_url).path).name
    return "https://backup.h2onetwork.pro/updates/" + urllib.parse.quote(name)


def sanitize_notes(notes):
    """Manifest notes usually carry a raw commit subject; make them readable."""
    import re
    text = (notes or "").strip()
    lines = []
    for line in text.splitlines():
        low = line.strip().lower()
        if low.startswith(("co-authored-by:", "signed-off-by:")):
            continue
        lines.append(line.rstrip())
    text = "\n".join(lines).strip()
    text = re.sub(r"^[A-Za-z][\w-]*(\([^)]*\))?!?:\s*", "", text)
    text = re.sub(r"\s+", " ", text).strip()
    return text


def clean_release_notes(body):
    import re
    text = body or ""
    text = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", text)
    lines = []
    for line in text.splitlines():
        t = line.strip().lstrip("#>*- ").strip().strip("`*_")
        t = re.sub(r"\s+", " ", t).strip()
        if t:
            lines.append(t)
    return "\n".join(lines)[:900]


def post_to_telegram(token, chat_id, text, photo_path=None, photo_url=None, reply_markup=None):
    """Send a message (optionally with a photo) to a Telegram channel via Bot API.

    Supports optional inline keyboard (reply_markup) for download buttons.
    Returns True on success, False on failure (never raises).
    """
    if not token or not chat_id:
        log("telegram: token or chat_id not configured, skipping")
        return False

    if photo_url:
        url = "https://api.telegram.org/bot%s/sendPhoto" % token
        payload = {
            "chat_id": chat_id,
            "photo": photo_url,
            "caption": text,
            "parse_mode": "HTML",
        }
        if reply_markup is not None:
            payload["reply_markup"] = reply_markup
        data = json.dumps(payload).encode("utf-8")
        try:
            req = urllib.request.Request(url, data=data, headers={
                "Content-Type": "application/json",
                "User-Agent": "hydra-release-bot/1.0",
            })
            with urllib.request.urlopen(req, timeout=30) as resp:
                result = json.loads(resp.read().decode("utf-8"))
            if result.get("ok"):
                log("telegram: photo message sent to channel %s" % chat_id)
                return True
            else:
                log("telegram: API error:", result.get("description"))
                return False
        except Exception as e:
            log("telegram: send photo failed:", repr(e))
            return False

    if photo_path:
        url = "https://api.telegram.org/bot%s/sendPhoto" % token
        # Build multipart/form-data manually (no external deps)
        boundary = "----HydraBoundary%s" % (abs(hash((token, chat_id, text))) % (10 ** 8))
        parts = []

        def add_field(name, value):
            parts.append(("--%s\r\n" % boundary).encode("utf-8"))
            parts.append(('Content-Disposition: form-data; name="%s"\r\n' % name).encode("utf-8"))
            parts.append(b"\r\n")
            parts.append(value.encode("utf-8"))
            parts.append(b"\r\n")

        add_field("chat_id", chat_id)
        add_field("caption", text)
        add_field("parse_mode", "HTML")
        if reply_markup is not None:
            add_field("reply_markup", reply_markup)

        parts.append(("--%s\r\n" % boundary).encode("utf-8"))
        parts.append(b'Content-Disposition: form-data; name="photo"; filename="cover.jpg"\r\n')
        parts.append(b"Content-Type: image/jpeg\r\n")
        parts.append(b"\r\n")
        with open(photo_path, "rb") as f:
            parts.append(f.read())
        parts.append(b"\r\n")
        parts.append(("--%s--\r\n" % boundary).encode("utf-8"))

        body = b"".join(parts)
        headers = {
            "Content-Type": "multipart/form-data; boundary=%s" % boundary,
            "User-Agent": "hydra-release-bot/1.0",
        }
        try:
            req = urllib.request.Request(url, data=body, headers=headers)
            with urllib.request.urlopen(req, timeout=30) as resp:
                result = json.loads(resp.read().decode("utf-8"))
            if result.get("ok"):
                log("telegram: photo message sent to channel %s" % chat_id)
                return True
            else:
                log("telegram: API error:", result.get("description"))
                return False
        except Exception as e:
            log("telegram: send photo failed:", repr(e))
            return False
    else:
        url = "https://api.telegram.org/bot%s/sendMessage" % token
        payload = {
            "chat_id": chat_id,
            "text": text,
            "disable_web_page_preview": False,
            "parse_mode": "HTML",
        }
        if reply_markup is not None:
            payload["reply_markup"] = reply_markup
        data = json.dumps(payload).encode("utf-8")
        try:
            req = urllib.request.Request(url, data=data, headers={
                "Content-Type": "application/json",
                "User-Agent": "hydra-release-bot/1.0",
            })
            with urllib.request.urlopen(req, timeout=30) as resp:
                result = json.loads(resp.read().decode("utf-8"))
            if result.get("ok"):
                log("telegram: message sent to channel %s" % chat_id)
                return True
            else:
                log("telegram: API error:", result.get("description"))
                return False
        except Exception as e:
            log("telegram: send failed:", repr(e))
            return False


def build_telegram_post(manifest, repo_url):
    """Build a beautiful HTML message for Telegram channel release announcement.

    Only official releases (vX.Y.Z) reach this function — dev/test builds
    are filtered out earlier by fetch_github_release.
    """
    import html as _html

    tag = str(manifest.get("tag") or "")
    version_name = str(manifest.get("versionName") or tag.lstrip("v"))
    notes = str(manifest.get("notes") or "").strip()
    apk_url = str(manifest.get("apkUrl") or "")

    # Short notes for Telegram (under 400 chars, clean HTML-safe text)
    short_notes = sanitize_notes(notes)[:400] or "Свежая версия мессенджера Hydra."

    # Download link — prefer direct GitHub asset
    dl_label = "Скачать APK (%s)" % version_name
    dl_url = apk_url if apk_url else "%s/releases/latest" % repo_url.rstrip("/")

    # Inline keyboard: one row with two buttons — Скачать APK and Канал Hydra
    keyboard = {
        "inline_keyboard": [
            [
                {"text": "⬇ Скачать APK", "url": dl_url},
                {"text": "📢 Канал Hydra", "url": "https://t.me/hydrachat_online"},
            ],
            [
                {"text": "🌐 Сайт hydrachat.online", "url": "https://hydrachat.online"},
            ],
        ]
    }

    text = (
        "<b>🚀 Hydra %s уже доступна</b>\n\n"
        "<b>Что нового:</b>\n%s\n\n"
        "<a href=\"%s\">Скачать последнюю версию</a>\n"
        "<a href=\"https://t.me/hydrachat_online\">Канал Hydra в Telegram</a>\n"
        "<a href=\"https://hydrachat.online\">Сайт hydrachat.online</a>"
    ) % (
        _html.escape(version_name),
        _html.escape(short_notes),
        _html.escape(dl_url),
    )

    return text, keyboard


def fetch_github_release(repo_url):
    """Latest public GitHub release (tag vX.Y.Z with a hydra-*.apk asset)."""
    import re
    m = re.match(r"https?://github\.com/([^/]+)/([^/]+?)(?:\.git)?/?$", (repo_url or "").rstrip("/"))
    if not m:
        return None
    api = "https://api.github.com/repos/%s/%s/releases/latest" % (m.group(1), m.group(2))
    try:
        req = urllib.request.Request(api, headers={
            "User-Agent": "hydra-release-bot/1.0", "Accept": "application/vnd.github+json"})
        with urllib.request.urlopen(req, timeout=30) as resp:
            data = json.loads(resp.read(1024 * 1024).decode("utf-8"))
    except Exception as e:
        log("github release fetch failed", repr(e))
        return None
    tag = str(data.get("tag_name") or "")
    if not re.fullmatch(r"v\d+\.\d+\.\d+", tag):
        log("github release tag not a version:", tag)
        return None
    apk = None
    for a in data.get("assets") or []:
        nm = str(a.get("name") or "")
        if nm.startswith("hydra-") and nm.endswith(".apk"):
            apk = a
            break
    if apk is None:
        log("github release has no hydra-*.apk asset:", tag)
        return None
    return {
        "tag": tag,
        "versionName": tag[1:],
        "apkUrl": apk.get("browser_download_url") or "",
        "notes": clean_release_notes(data.get("body") or ""),
    }


def build_post(manifest, from_backup, cover_url, repo_url):
    code = int(manifest.get("versionCode") or 0)
    version_name = str(manifest.get("versionName") or ("1.0-%d" % code))
    notes = str(manifest.get("notes") or "").strip()
    flavors = manifest.get("flavors") or {}

    # The canonical public APK is the alice flavor file
    # (bob is an internal test flavor, not announced here).
    entry = flavors.get("alice") or {}
    github = str(entry.get("apkUrl") or "")
    download_parts = []
    if github:
        # Manifests from the backup mirror already rewrite apkUrl to the
        # backup host, so the bare entry URL is NOT the GitHub link even
        # though it was labelled as such. Rebuild the canonical GitHub
        # release URL from the build number when it comes from backup.
        github_url = github
        if from_backup:
            github_url = "%s/releases/download/build-%d/app-alice-%d.apk" % (
                repo_url.rstrip("/"), code, code)
        download_parts.append('<a href="%s">GitHub</a>' % html.escape(github_url, quote=True))
    if from_backup and github:
        download_parts.append('<a href="%s">скачать с сервера</a>' % html.escape(backup_apk_url(github), quote=True))
    download_line = " · ".join(download_parts) if download_parts else "—"

    # Download buttons rendered by the client under the article card
    # (hg-btn anchors). Primary button = the manifest's own APK URL (the
    # working direct download); second button = canonical GitHub asset
    # when it differs (backup manifests rewrite apkUrl to the mirror).
    button_parts = []
    if github:
        button_parts.append(
            '<a class="hg-btn" href="%s" data-color="#3A5BFF">⬇ Скачать APK</a>'
            % html.escape(github, quote=True))
    if github and github_url != github:
        button_parts.append(
            '<a class="hg-btn" href="%s" data-color="#2E9B5F">GitHub</a>'
            % html.escape(github_url, quote=True))

    # Layout notes (Android Html.fromHtml LEGACY in the client):
    # a </blockquote> span also covers the newlines the parser appends
    # after the quote, and the client's quote plate is drawn per line —
    # a heading + <br> inside one blockquote renders with the plate lines
    # overlapping/stepping over each other. So "Что нового" is plain
    # paragraphs (bold heading + notes), no blockquote at all.
    notes_html = html.escape(sanitize_notes(notes)[:600] or "Свежая сборка мессенджера Hydra.")
    notes_html = notes_html.replace("\r\n", "\n").replace("\n", "<br>")
    body_parts = []
    if cover_url:
        body_parts.append('<p><img src="%s"></p>' % html.escape(cover_url, quote=True))
    body_parts.append("<p><b>Свежая сборка мессенджера Hydra.</b></p>")
    body_parts.append("<p><b>Что нового</b></p>")
    body_parts.append("<p>%s</p>" % notes_html)
    if button_parts:
        body_parts.append("<p>%s</p>" % "  ".join(button_parts))
    body_parts.append("<p><b>Скачать приложение:</b> %s</p>" % download_line)
    body_parts.append(
        "<p>Приложение само найдёт обновление: <b>Настройки → Обновления → "
        "Проверить обновления</b>.</p>"
    )
    body_parts.append(
        "<p><a href=\"https://t.me/hydrachat_online\">📢 Канал Hydra в Telegram</a> · "
        "<a href=\"https://hydrachat.online\">🌐 Сайт hydrachat.online</a></p>"
    )
    if manifest.get("releaseTag"):
        body_parts.append(
            '<p><a href="%s/releases/tag/%s">Страница релиза на GitHub</a></p>'
            % (html.escape(repo_url.rstrip("/"), quote=True),
               html.escape(str(manifest["releaseTag"]), quote=True))
        )
    else:
        body_parts.append(
            '<p><a href="%s/releases/tag/build-%d">Страница релиза на GitHub</a></p>'
            % (html.escape(repo_url.rstrip("/"), quote=True), code)
        )
    title = "Hydra %s уже доступна" % version_name
    article = "HGART1\n%s\n%s" % (title, "".join(body_parts))
    return title, article


class Poster:
    """Short-lived slixmpp poster (filled in run_post; kept import-light for --dry-run)."""

    def __init__(self, jid, password, host, port, channel_jid, nick, post_text, check_only):
        import slixmpp

        self._slixmpp = slixmpp
        self.channel_jid = channel_jid
        self.nick = nick
        self.post_text = post_text
        self.check_only = check_only
        self.done = False
        self.error = None

        parent = self

        class Bot(slixmpp.ClientXMPP):
            def __init__(self):
                super().__init__(jid, password,
                                 plugin_config={'feature_mechanisms': {'unencrypted_plain': True}})
                self.ssl_context = ssl._create_unverified_context()
                self.register_plugin('xep_0045')
                self.register_plugin('xep_0199')
                self.add_event_handler('session_start', self.on_start)

            def on_start(self, event):
                self.send_presence()
                try:
                    self.get_roster()
                except Exception:
                    pass
                log("xmpp session started, joining", parent.channel_jid)

                def _joined(_presence):
                    log("joined channel")
                    if parent.check_only:
                        log("check-xmpp ok (no post sent)")
                        parent.done = True
                        self.disconnect()
                        return
                    msg = self.make_message(mto=parent.channel_jid, mbody=parent.post_text, mtype='groupchat')
                    msg.send()
                    log("post sent")
                    parent.done = True
                    self.disconnect()

                def _failed(result):
                    parent.error = "MUC join failed: %r" % (result,)
                    log(parent.error)
                    parent.done = True
                    self.disconnect()

                try:
                    fut = self.plugin['xep_0045'].join_muc(parent.channel_jid, parent.nick)
                    fut.add_done_callback(lambda f: _joined(None) if not f.exception() else _failed(f.exception()))
                except Exception as e:
                    _failed(e)

        self.bot = Bot()
        self.host = host
        self.port = int(port)

    def run(self, timeout=60):
        try:
            self.bot.connect((self.host, self.port))
            self.bot.process(forever=False, timeout=timeout)
        except Exception as e:
            self.error = repr(e)
        if self.error and not self.done:
            raise RuntimeError(self.error)
        return self.done


def wait_for_port(host, port, timeout=20):
    import socket
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            with socket.create_connection((host, port), timeout=2):
                return True
        except OSError:
            time.sleep(0.5)
    return False


def main():
    here = Path(__file__).resolve().parent
    parser = argparse.ArgumentParser(description="Post Hydra update articles to the news channel")
    parser.add_argument("--env", default=str(here / "bot.env"))
    parser.add_argument("--state", default=str(here / "state.json"))
    parser.add_argument("--channel", default=os.environ.get("HYDRA_NEWS_CHANNEL", "hydranews@conference.localhost"))
    parser.add_argument("--host", default=os.environ.get("XMPP_HOST", "127.0.0.1"))
    parser.add_argument("--port", type=int, default=int(os.environ.get("XMPP_PORT", "5223")))
    parser.add_argument("--ssh-tunnel", default=os.environ.get("SSH_TUNNEL", ""), help="e.g. root@201.8.90.241 (via ~/.ssh/id_ed25519_pull_main)")
    parser.add_argument("--ssh-key", default=os.environ.get("SSH_KEY", os.path.expanduser("~/.ssh/id_ed25519_xmpp_tunnel")))
    parser.add_argument("--cover", default=DEFAULT_COVER)
    parser.add_argument("--repo", default=DEFAULT_REPO)
    parser.add_argument("--manifest", action="append", dest="manifests", help="repeatable; defaults to backup then GitHub")
    parser.add_argument("--telegram-token", default=os.environ.get("TELEGRAM_BOT_TOKEN", ""), help="Telegram bot token (also TELEGRAM_BOT_TOKEN env)")
    parser.add_argument("--telegram-channel", default=os.environ.get("TELEGRAM_CHANNEL_ID", ""), help="Telegram channel ID (also TELEGRAM_CHANNEL_ID env)")
    parser.add_argument("--dry-run", action="store_true", help="print the post, do not connect or write state")
    parser.add_argument("--seed-current", action="store_true", help="record the current version as announced and exit")
    parser.add_argument("--check-xmpp", action="store_true", help="connect and join the channel, but do not post")
    args = parser.parse_args()

    env = load_env_file(args.env)
    def cfg(name, default=""):
        return os.environ.get(name) or env.get(name) or default

    jid = cfg("XMPP_JID", "hydra_updates_bot@localhost")
    password = cfg("BOT_TOKEN") or cfg("XMPP_PASSWORD")
    channel = cfg("HYDRA_NEWS_CHANNEL", args.channel)
    telegram_token = args.telegram_token or cfg("TELEGRAM_BOT_TOKEN")
    telegram_channel = args.telegram_channel or cfg("TELEGRAM_CHANNEL_ID")
    manifests = args.manifests or [cfg("MANIFEST_BACKUP", DEFAULT_MANIFESTS[0]), cfg("MANIFEST_GITHUB", DEFAULT_MANIFESTS[1])]

    # Releases only: announce public GitHub releases (vX.Y.Z), never dev builds.
    rel = fetch_github_release(args.repo)
    if rel is None:
        log("no usable github release")
        return 1
    manifest = {
        "versionCode": 0,
        "versionName": rel["versionName"],
        "notes": rel["notes"],
        "releaseTag": rel["tag"],
        "flavors": {"alice": {"apkUrl": rel["apkUrl"]}, "bob": {}},
    }
    from_backup = False
    code = 0
    cover = cover_url_for_release(rel)
    title, article = build_post(manifest, from_backup, cover, args.repo)

    state_path = Path(args.state)
    state = {}
    try:
        state = json.loads(state_path.read_text(encoding="utf-8"))
    except Exception:
        state = {}
    last_tag = str(state.get("lastReleaseTag") or "")

    def _semver(t):
        try:
            return tuple(int(x) for x in t.lstrip("v").split("."))
        except Exception:
            return (0, 0, 0)

    is_new = rel["tag"] != last_tag and (not last_tag or _semver(rel["tag"]) > _semver(last_tag))

    if args.seed_current:
        state.update({"lastReleaseTag": rel["tag"], "seededAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())})
        state_path.write_text(json.dumps(state, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        log("seeded state at release", rel["tag"])
        return 0

    if args.dry_run:
        print("TITLE:", title)
        print("RELEASE_TAG:", rel["tag"])
        print(article)
        log("dry-run: last=%s current=%s would_post=%s" % (last_tag or "-", rel["tag"], is_new))
        return 0

    if not args.check_xmpp and not is_new:
        log("up to date: last=%s current=%s" % (last_tag or "-", rel["tag"]))
        return 0
    if not password:
        log("missing bot password (BOT_TOKEN in env file)")
        return 1

    tunnel = None
    try:
        if args.ssh_tunnel:
            cmd = ["ssh", "-N", "-o", "BatchMode=yes", "-o", "ExitOnForwardFailure=yes",
                   "-L", "%d:127.0.0.1:%d" % (args.port, 5222)]
            if args.ssh_key and Path(args.ssh_key).exists():
                cmd += ["-i", args.ssh_key]
            cmd.append(args.ssh_tunnel)
            log("opening ssh tunnel", args.ssh_tunnel, "->", args.host, args.port)
            tunnel = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            if not wait_for_port(args.host, args.port, timeout=20):
                log("ssh tunnel port did not open")
                return 1

        nick = jid.split("@")[0]
        poster = Poster(jid, password, args.host, args.port, channel, nick,
                        None if args.check_xmpp else article, args.check_xmpp)
        ok = poster.run(timeout=20)
        if not ok:
            log("xmpp poster did not complete")
            return 1
        if args.check_xmpp:
            return 0
        state.update({
            "lastReleaseTag": rel["tag"],
            "lastPostedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "lastTitle": title,
            "channel": channel,
        })
        state_path.write_text(json.dumps(state, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        log("announced release", rel["tag"], "to", channel)

        # Also post to Telegram channel if configured (official releases only)
        if telegram_token and telegram_channel:
            tg_text, tg_keyboard = build_telegram_post(rel, args.repo)
            # Use local cover path for Telegram (photo_url branch may fail
            # if Telegram can't fetch the remote HTTP URL). Fall back to
            # URL only if local file doesn't exist.
            cover_path = cover
            if not cover_path.startswith("http") and Path(cover_path).exists():
                post_to_telegram(telegram_token, telegram_channel, tg_text,
                                 photo_path=cover_path,
                                 reply_markup=tg_keyboard)
            else:
                post_to_telegram(telegram_token, telegram_channel, tg_text,
                                 photo_url=cover,
                                 reply_markup=tg_keyboard)

        return 0
    finally:
        if tunnel is not None:
            tunnel.terminate()
            try:
                tunnel.wait(timeout=5)
            except Exception:
                tunnel.kill()


if __name__ == "__main__":
    sys.exit(main())
