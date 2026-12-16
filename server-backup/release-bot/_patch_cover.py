p = "server-backup/release-bot/announce_updates.py"
s = open(p, encoding="utf-8").read()

s = s.replace(
    "def post_to_telegram(token, chat_id, text, photo_path=None, reply_markup=None):",
    "def post_to_telegram(token, chat_id, text, photo_path=None, photo_url=None, reply_markup=None):")

old_branch = """    if photo_path:
        url = "https://api.telegram.org/bot%s/sendPhoto" % token
        # Build multipart/form-data manually (no external deps)"""
new_branch = """    if photo_url:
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
        # Build multipart/form-data manually (no external deps)"""
assert old_branch in s, "branch not found"
s = s.replace(old_branch, new_branch)

old_call = """            cover_path = here / "assets" / "hydra-update-cover.jpg"
            post_to_telegram(telegram_token, telegram_channel, tg_text,
                             photo_path=cover_path if cover_path.exists() else None,
                             reply_markup=tg_keyboard)"""
new_call = """            post_to_telegram(telegram_token, telegram_channel, tg_text,
                             photo_url=args.cover,
                             reply_markup=tg_keyboard)"""
assert old_call in s, "call not found"
s = s.replace(old_call, new_call)

open(p, "w", encoding="utf-8").write(s)
print("patched OK")
