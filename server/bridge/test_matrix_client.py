import asyncio
import os
import unittest

from matrix_client import MatrixBridgeClient


class MatrixBridgeClientTests(unittest.TestCase):
    def setUp(self):
        self._saved_env = {
            k: os.environ.pop(k)
            for k in ("MATRIX_MOCK", "BRIDGE_MX_MOCK", "BRIDGE_MATRIX_MOCK")
            if k in os.environ
        }
        self.client = MatrixBridgeClient({
            "homeserver": "https://matrix.example",
            "user_id": "@me:matrix.example",
            "access_token": "tok",
        })

    def tearDown(self):
        os.environ.update(self._saved_env)

    def test_get_room_state_parses_metadata_and_encryption(self):
        events = [
            {"type": "m.room.create", "content": {"type": "m.space"}},
            {"type": "m.room.name", "content": {"name": "Room"}},
            {"type": "m.room.avatar", "content": {"url": "mxc://h/id"}},
            {"type": "m.room.encryption", "content": {"algorithm": "m.megolm.v1.aes-sha2"}},
            {"type": "m.room.member", "state_key": "@a:h", "content": {
                "membership": "join", "displayname": "Alice"}},
        ]
        # _request wraps non-dict JSON lists in {"data": [...]}.
        self.client._request = lambda method, path, **kw: ({"data": events}, 200)
        res = asyncio.run(self.client.get_room_state("!r:example"))
        self.assertTrue(res["ok"])
        self.assertEqual(res["title"], "Room")
        self.assertEqual(res["avatar_url"], "mxc://h/id")
        self.assertTrue(res["is_space"])
        self.assertTrue(res["encrypted"])
        self.assertEqual(res["member_names"], {"@a:h": "Alice"})

    def test_get_room_messages_filters_and_orders(self):
        chunk = [
            {"type": "m.room.message", "event_id": "$2", "sender": "@b:h",
             "origin_server_ts": 200000, "content": {"msgtype": "m.text", "body": "two"}},
            {"type": "m.room.message", "event_id": "$3", "sender": "@b:h",
             "origin_server_ts": 300000, "content": {"msgtype": "m.text", "body": "*edit",
             "m.relates_to": {"rel_type": "m.replace"}}},
            {"type": "m.room.encrypted", "event_id": "$4", "sender": "@b:h"},
            {"type": "m.room.message", "event_id": "$1", "sender": "@a:h",
             "origin_server_ts": 100000, "content": {"msgtype": "m.text", "body": "one"}},
        ]
        self.client._request = lambda method, path, **kw: (
            {"chunk": chunk, "end": "t2"}, 200)
        res = asyncio.run(self.client.get_room_messages("!r:example", limit=20))
        self.assertTrue(res["ok"])
        self.assertEqual([m["body"] for m in res["messages"]], ["one", "two"])
        self.assertEqual(res["messages"][0]["ts"], 100)

    def test_download_mxc_tries_thumbnail_fallbacks(self):
        calls = []

        def fake_bytes(path, **kw):
            calls.append(path)
            if "/thumbnail/" not in path:
                return b"x" * 50000, "image/jpeg", 200
            if path.startswith("/_matrix/client/v1/media/thumbnail/"):
                return b"", "", 404
            return b"small", "image/jpeg", 200

        self.client._request_bytes = fake_bytes
        res = asyncio.run(self.client.download_mxc("mxc://srv/media", thumbnail=True))
        self.assertTrue(res["ok"])
        self.assertEqual(res["data"], b"small")
        self.assertTrue(any(
            p.startswith("/_matrix/media/v3/thumbnail/") for p in calls))
        self.assertFalse(any("/download/" in p for p in calls))

    def test_send_text_returns_event_id(self):
        self.client._request = lambda method, path, **kw: ({"event_id": "$e"}, 200)
        res = asyncio.run(self.client.send_text("!r:example", "hello"))
        self.assertTrue(res["ok"])
        self.assertEqual(res["event_id"], "$e")


if __name__ == "__main__":
    unittest.main()
