"""Unit tests for the bot catalog generator's pure logic (stdlib only)."""
import importlib.util
import os
import unittest

_spec = importlib.util.spec_from_file_location(
    "gen_bot_catalog", os.path.join(os.path.dirname(__file__), "generate_bot_catalog.py"))
gen = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gen)


class RatingMathTest(unittest.TestCase):
    def test_bayesian_single_five_star_is_not_five(self):
        # 1x5★ with prior 3.5 weight 10 -> 40/11 ~= 3.64, never a fake 5.0.
        self.assertAlmostEqual(gen.bayesian_avg(5, 1), 40.0 / 11.0)

    def test_bayesian_zero_count_is_prior(self):
        self.assertEqual(gen.bayesian_avg(0, 0), 3.5)

    def test_owner_and_bot_votes_excluded(self):
        votes = {"alice@localhost": 5, "bob@localhost": 4, "echo_bot@localhost": 5}
        rating, raters = gen.rating_block(votes, "alice@localhost", "echo_bot@localhost")
        self.assertEqual(rating["count"], 1)
        self.assertEqual(rating["sum"], 4)
        self.assertEqual(raters, {"bob@localhost"})

    def test_rank_score_grows_with_installs_logarithmically(self):
        self.assertGreater(gen.rank_score(100, 3.5), gen.rank_score(10, 3.5))
        self.assertGreater(gen.rank_score(10, 3.5), gen.rank_score(1, 3.5))
        self.assertAlmostEqual(gen.rank_score(10, 3.5) - gen.rank_score(1, 3.5), 8.0)


class CatalogBuildTest(unittest.TestCase):
    def _bots(self):
        return [
            {"name": "echo_bot", "jid": "echo_bot@localhost", "owner": "alice@localhost",
             "system": True, "featured": False, "public": True, "description": "test"},
            {"name": "secret_bot", "jid": "secret_bot@localhost", "owner": "alice@localhost",
             "public": False},
            {"name": "hydra_updates_bot", "jid": "hydra_updates_bot@localhost",
             "owner": "alice@localhost", "system": True, "public": True},
            # Legacy record (pre private-by-default): no "public" key at all.
            # Fail-closed: this must NOT enter the catalog even though a
            # stale "system" flag is present.
            {"name": "legacy_updates_bot", "jid": "legacy_updates_bot@localhost",
             "owner": "alice@localhost", "system": True},
        ]

    def test_private_defensively_dropped_and_user_bots_not_system(self):
        cat = gen.build_catalog(self._bots(), {}, {}, {})
        names = [b["name"] for b in cat["bots"]]
        self.assertNotIn("secret_bot", names)
        by_name = {b["name"]: b for b in cat["bots"]}
        # Run under alice's account -> not a "service/system" bot.
        self.assertFalse(by_name["hydra_updates_bot"]["system"])
        self.assertNotIn("score", by_name["echo_bot"])
        self.assertNotIn("messagesSent", by_name["echo_bot"]["stats"])
        # Missing "public" key = private, never public-by-default.
        self.assertNotIn("legacy_updates_bot", names)

    def test_installs_union_excludes_owner(self):
        users = gen.installs_union({"bob@localhost", "alice@localhost"},
                                   {"carol@localhost"}, {"dave@localhost"},
                                   "alice@localhost", "echo_bot@localhost")
        self.assertEqual(users, {"bob@localhost", "carol@localhost", "dave@localhost"})

    def test_support_entry_added_when_missing(self):
        cat = gen.build_catalog(self._bots(), {}, {}, {})
        self.assertIn("support", [b["name"] for b in cat["bots"]])

    def test_secret_fields_abort(self):
        bad = [dict(self._bots()[0], token="nope")]
        with self.assertRaises(ValueError):
            gen.build_catalog(bad, {}, {}, {})


if __name__ == "__main__":
    unittest.main()
