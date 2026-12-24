# Bots: BotFather + Bot API gateway (deployed on 201.8.90.241)

Sources live here in git; runtime copies live on the server:
- `botfather/botfather.py` → `/opt/botfather/botfather.py` (systemd `hg-botfather`)
- `supportbot/supportbot.py` → `/opt/supportbot/supportbot.py` (systemd `hg-supportbot`)
- `botapi/botapi.py` → `/opt/botapi/botapi.py` (systemd `hg-bot-api`, binds 172.17.0.1:8789)
- `media_server.py` → `/opt/haligali/media_server.py` (docker `haligali-media`, port 8081)

Deploy: copy the file, `python3 -m py_compile`, restart the service.
Backups on the server use the suffix `.bak-YYYYMMDD`.

## BotFather (XMPP account `botfather_bot@localhost`)
Speaks the app ECDH protocol (HGKEY1:/HGENC1:). Owner-gated
(`BOTFATHER_OWNERS` env, default `alice@localhost`):
- `/newbot` — guided: BotFather asks for the name in the next message
  (must end with `_bot`; a bad name gets the reason and a re-ask).
  One-line `/newbot <name>` still works. Creates the bot XMPP account,
  token = its password; nothing is created if the token cannot be sent
  encrypted (no secure chat yet).
- `/mybots` — list your bots (tokens masked)
- `/show [name]` — show the full token (encrypted chat only)
- `/token [name]` (alias `/newtoken`) — rotate token (old one stops working)
- Guided dialogue: any management command sent without its arguments asks
  for the bot (number or @name; skipped when you own exactly one) and then
  for the value in the next message. `/revoke` without a name asks for
  confirmation («да»). `/cancel` aborts; state expires after
  `BOTFATHER_PENDING_TTL_SEC` (600 s) and is kept per account in memory
  (module-level, survives XMPP reconnects, lost on service restart).
  One-line forms (what the app sends) are unchanged.
- Message format: bot texts are HTML for the app (`<b>`, `<code>`, links;
  newlines go out as `<br>`). Tokens and the server address are sent inside
  `<code>`: the app makes monospace text tap-to-copy (clip flagged sensitive
  on Android 13+). Plain strings go through `send_text` (escaped), formatted
  ones through `send_html`/`send_secret`; any user-controlled value in markup
  must use `esc()`.
- Tokens moved here from TokenBot; the TokenBot service was decommissioned
  (2026-12-15): `hg-tokenbot` disabled, source kept in git for reference.
  All former TokenBot commands live in BotFather (`/mybots`, `/show`, `/token`).
- Tests: `python3 -m unittest server/botfather/test_botfather_dialog.py`
  (needs slixmpp + cryptography).
- `/setdescription <name> <text>` / `/setabouttext <name> <text>`
- `/setcommands <name>` — following lines are `/command description`
- `/revoke <name>` / `/deletebot <name>` — unregister bot, token dies

State files (never commit): `/opt/botfather/bots.json` (bot records incl.
tokens, chmod 600), `keys.json` (ECDH keys), `creds.txt` (botfather password).

## SupportBot (XMPP account `support@localhost`)
- `/start` and `/help` show the welcome/help text only — they do **not**
  create a ticket or notify admins.
- The first real user message (text, photo or document) creates/reopens
  the user's ticket, forwards it to `SUPPORT_ADMINS`, and replies with
  the ticket number. Unknown slash commands show guidance only.
- `/close` closes the user's currently open ticket.
- State: `/opt/supportbot/state.json`; credentials in
  `/opt/supportbot/bot.env` (never commit).

## Bot API gateway (Telegram-style HTTP)
`https://xmpp.h2onetwork.pro/bot<TOKEN>/<method>` (Caddy → 172.17.0.1:8789).
Token auth by SHA-256 digest against bots.json. Methods:
getMe, getUpdates, setWebhook, deleteWebhook, getWebhookInfo,
getMyCommands, setMyCommands, deleteMyCommands,
sendMessage (inline keyboards via `reply_markup.inline_keyboard` → HGBTN1:),
sendPhoto, sendDocument (encrypted media upload), deleteMessage (HGDEL1:),
forwardMessage, answerCallbackQuery (callbacks arrive as `callback_query`
updates from client `HGCB1:` messages), sendChatAction (XEP-0085 chatstates).

SSRF guard: webhook/file URLs must resolve only to globally-routable
addresses (`_assert_public_url`), redirects re-validated.

Not implemented yet: editMessageText/Media (needs a client edit protocol),
sendVideo/Audio/Voice/Sticker/Location/Poll, getFile, group-chat bot actions.

## Per-account management, catalog visibility, creation quota (2026-12-15)

- Admin API (modular: main script + `hg_panel/` package; deploy BOTH
  runtime copies `/usr/local/bin/hg_panel/` and
  `/opt/haligali-server-admin/hg_panel/` together — the service imports
  from its script dir first):
  - `GET /api/public/bots` — sanitized catalog; honours per-bot `public`
    (default true) and carries `tags`. No tokens/webhook secrets, ever.
  - `GET /api/me/bots` — caller's own bots incl. unpublished.
    Auth: HTTP Basic with the account's own credentials, verified via
    ejabberdctl `check_password`, throttled per user+ip, never logged.
  - `GET|POST /api/me/bots/favorites` — per-account personal shelf
    (`/var/lib/hg-server-admin/bot_favorites.json`, flocked, 0600).
- BotFather: `/newbot` is open to every signed-in user within quota
  (`BOT_QUOTA_PER_OWNER`=5, `BOT_CREATE_MAX_PER_WINDOW`=3 per
  `BOT_CREATE_WINDOW_SEC`=86400). Management commands enforce per-bot
  ownership (`_owned_bot`) rather than an admin list. Owner commands:
  `/public <name> on|off`, `/transfer <name> @user`, `/settags <name> <tags>`.
  Tokens still leave only encrypted (`send_secret`, no plaintext fallback).
- Mobile updates: alice/bob/hydra-beta ride the dev build manifest
  (`hydra-beta` flavor entry, beta versionCode = -Pvc); the public hydra
  flavor updates from GitHub releases (semver) — cut a `vX.Y.Z` release
  with `hydra-<version>.apk` asset for every public update. Manifest
  flavor entries may carry their own versionCode/versionName.
