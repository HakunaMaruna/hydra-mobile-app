"""Tests for KPI dashboard aggregation (REMEDIATION_PLAN 9.2.2)."""
import os
import sqlite3
import tempfile
import time
import unittest

from hg_panel import kpi
from hg_panel import metrics


class KpiDashboardTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.db_path = os.path.join(self.tmp.name, "metrics.db")
        # Patch module-level DB path.
        self._old_metrics_db = metrics.METRICS_DB
        self._old_kpi_ready = kpi._kpi_ready
        self._old_metrics_ready = metrics._metrics_ready
        metrics.METRICS_DB = self.db_path
        kpi._kpi_ready = False
        metrics._metrics_ready = False
        # kpi module imported METRICS_DB by value; patch its reference too.
        kpi.METRICS_DB = self.db_path
        metrics.metrics_init()
        kpi.kpi_init()

    def tearDown(self):
        metrics.METRICS_DB = self._old_metrics_db
        kpi.METRICS_DB = self._old_metrics_db
        kpi._kpi_ready = self._old_kpi_ready
        metrics._metrics_ready = self._old_metrics_ready
        self.tmp.cleanup()

    def _insert_sample(self, ts_ms, users=10, online=2, mam=100, offline=5):
        conn = sqlite3.connect(self.db_path)
        try:
            conn.execute(
                """INSERT INTO metrics(ts,cpu,memoryPercent,diskPercent,load1,load5,load15,
                   uptimeSeconds,users,online,muc,mamCount,offline,rxBps,txBps)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                (ts_ms, 1.0, 2.0, 3.0, 0.1, 0.2, 0.3, 1000, users, online, 1, mam, offline, 0.0, 0.0),
            )
            conn.commit()
        finally:
            conn.close()

    def test_ingest_rejects_unknown_metric_key(self):
        res = kpi.ingest_client_metrics({
            "schema": 1,
            "metrics": {"omemo_decrypt_ok": 1, "message_body": "oops"},
        })
        self.assertEqual(res.get("error"), "unknown_metric_key")

    def test_ingest_and_summary_omemo(self):
        now = 1_700_000_000_000  # fixed point in time
        res = kpi.ingest_client_metrics({
            "schema": 1,
            "installId": "install-1",
            "appVersion": "1.2.3",
            "build": 42,
            "metrics": {
                "omemo_decrypt_ok": 97,
                "omemo_decrypt_fail": 3,
                "msg_sent": 10,
                "msg_delivered": 9,
                "catalog_open_count": 2,
                "catalog_open_avg_ms": 150,
            },
        }, now_ms=now)
        self.assertTrue(res.get("ok"))
        self.assertEqual(res.get("day"), "2023-11-14")

        summary = kpi.kpi_summary(days=1, now_ms=now)
        self.assertEqual(summary["days"], 1)
        self.assertEqual(summary["omemoToday"]["ok"], 97)
        self.assertEqual(summary["omemoToday"]["fail"], 3)
        self.assertEqual(summary["omemoToday"]["fail_pct"], 3.0)

    def test_messages_per_day_from_metric_deltas(self):
        # Two samples on the same UTC day: messages delta = (120+10) - (100+5) = 25
        day = 1_700_000_000_000  # 2023-11-14T22:13:20Z
        day_start = int(day // 86_400_000) * 86_400_000  # 2023-11-14T00:00:00Z
        self._insert_sample(day_start + 3_600_000, users=50, online=7, mam=100, offline=5)
        self._insert_sample(day_start + 7_200_000, users=50, online=9, mam=120, offline=10)

        summary = kpi.kpi_summary(days=1, now_ms=day_start + 12 * 3_600_000)
        self.assertEqual(summary["messagesToday"], 25)
        self.assertEqual(summary["activeUsers"]["dau_peak_online"], 9)
        self.assertEqual(summary["activeUsers"]["registered_users"], 50)

    def test_schema_validation(self):
        self.assertEqual(kpi.ingest_client_metrics({"schema": 2, "metrics": {"omemo_decrypt_ok": 1}}).get("error"), "unsupported_schema")
        self.assertEqual(kpi.ingest_client_metrics({"schema": 1}).get("error"), "missing_metrics")
        self.assertEqual(kpi.ingest_client_metrics("nope").get("error"), "bad_payload")


if __name__ == "__main__":
    unittest.main()
