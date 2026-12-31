import unittest
import ssl
import hashlib
from unittest.mock import MagicMock

from cloud import SUPABASE_CA, connection_error, evaluate


class CloudTests(unittest.TestCase):
    def test_public_pooler_root(self):
        ctx = ssl.create_default_context(cafile=str(SUPABASE_CA))
        roots = ctx.get_ca_certs(binary_form=True)
        self.assertEqual(len(roots), 1)
        self.assertEqual(hashlib.sha256(roots[0]).hexdigest(),
                         "807025ad50d4ed219d2c9c7d299c004f824eb00cf7f65afef607d07b72e6cafa")

    def test_safe_diagnostics(self):
        for reason in ("certificate verify failed", "password authentication failed",
                       "tenant or user not found", "timeout", "unknown"):
            self.assertNotIn("sensitive", connection_error(Exception(reason + " sensitive")))

    def connection(self, rows):
        conn = MagicMock()
        conn.cursor.return_value.__enter__.return_value.__iter__.return_value = rows
        return conn

    def test_snapshot(self):
        conn = self.connection([("20261230100050001", "30S", 8, "BIG")])
        evaluate(conn, "1-1", "revision")
        sql, params = conn.execute.call_args.args
        self.assertIn("wingo_reports.submissions", sql)
        self.assertEqual(params[:2], ("1-1", "revision"))
        self.assertEqual(params[2].obj["30S"], "20261230100050001")
        self.assertIsNone(params[2].obj["1M"])
        self.assertEqual(params[3].count("WAIT"), 4)

    def test_forward_report_is_separate(self):
        conn = self.connection([("20261230100050001", "30S", 8, "BIG")])
        cursor = conn.cursor.return_value.__enter__.return_value
        cursor.fetchone.return_value = (True,)
        evaluate(conn, "1-1", "revision")
        report = conn.execute.call_args.args[1][3]
        self.assertIn("Forward approval [30S]", report)
        self.assertIn("WAIT | Need 2000 more eligible rounds", report)
        self.assertIn("Approved: False", report)
        self.assertEqual(cursor.executemany.call_args.args[1][0][-1].obj, {})

    def test_reject_bad_snapshot(self):
        for rows in ([], [("20261230100050001", "30S", 8, "SMALL")]):
            conn = self.connection(rows)
            with self.assertRaises(ValueError):
                evaluate(conn, "1-1", "revision")
            conn.execute.assert_not_called()


if __name__ == "__main__":
    unittest.main()
