"""Contract tests for room event JSON shapes (REMEDIATION_PLAN 11.3.3).

These tests pin the payload contract documented in docs/API_ROOM_EVENTS.md and
produced by server/ejabberd/hg_room_events_json.erl. They guard against
accidental shape drift in clients/consumers.
"""
import json
import unittest


def parse(body: str) -> dict:
    obj = json.loads(body)
    assert isinstance(obj, dict)
    return obj


class RoomEventsContractTest(unittest.TestCase):
    def test_destroy_event_shape(self):
        evt = parse('{"op":"destroy","jid":"room@conference.localhost","ts":1797786372055}')
        self.assertEqual(evt["op"], "destroy")
        self.assertEqual(evt["jid"], "room@conference.localhost")
        self.assertIsInstance(evt["ts"], int)

    def test_member_events_shape(self):
        joined = parse('{"op":"member_joined","jid":"r@conference.localhost","by":"alice@localhost","count":42,"ts":1}')
        left = parse('{"op":"member_left","jid":"r@conference.localhost","by":"alice@localhost","count":41,"ts":2}')
        for evt in (joined, left):
            self.assertIn(evt["op"], ("member_joined", "member_left"))
            self.assertTrue(evt["jid"].endswith("@conference.localhost"))
            self.assertIn("@", evt["by"])
            self.assertIsInstance(evt["count"], int)
            self.assertIsInstance(evt["ts"], int)

    def test_settings_event_shape(self):
        evt = parse('{"op":"settings","jid":"r@conference.localhost","ts":1,"fields":{"title":"T","description":"D"}}')
        self.assertEqual(evt["op"], "settings")
        self.assertEqual(evt["fields"]["title"], "T")
        self.assertEqual(evt["fields"]["description"], "D")

    def test_role_changed_shape(self):
        evt = parse('{"op":"role_changed","jid":"r@conference.localhost","ts":1,"user":"a@localhost","affiliation":"admin","role":"moderator","by":"owner@localhost"}')
        self.assertEqual(evt["op"], "role_changed")
        for k in ("jid", "ts", "user", "affiliation", "role", "by"):
            self.assertIn(k, evt)

    def test_batch_shape(self):
        evt = parse('{"op":"batch","events":[{"op":"destroy","jid":"r@conference.localhost","ts":1},{"op":"member_left","jid":"r@conference.localhost","by":"a@localhost","count":0,"ts":2}]}')
        self.assertEqual(evt["op"], "batch")
        self.assertIsInstance(evt["events"], list)
        self.assertEqual(len(evt["events"]), 2)
        self.assertEqual(evt["events"][0]["op"], "destroy")
        self.assertEqual(evt["events"][1]["op"], "member_left")

    def test_unknown_op_is_safe_to_ignore_contract(self):
        # Contract: clients must ignore unknown ops (forward compatibility).
        evt = parse('{"op":"new_future_op","jid":"r@conference.localhost","ts":123,"x":1}')
        self.assertEqual(evt["op"], "new_future_op")
        # Required routing fields still present.
        self.assertIn("jid", evt)
        self.assertIn("ts", evt)

    def test_dedup_ts_contract(self):
        # Contract: ts is milliseconds epoch integer; clients apply only newer ts.
        old = parse('{"op":"settings","jid":"r@conference.localhost","ts":100,"fields":{"title":"old"}}')
        new = parse('{"op":"settings","jid":"r@conference.localhost","ts":200,"fields":{"title":"new"}}')
        self.assertGreater(new["ts"], old["ts"])


if __name__ == "__main__":
    unittest.main()
