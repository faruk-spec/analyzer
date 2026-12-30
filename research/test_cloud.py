import unittest
from unittest.mock import MagicMock

from cloud import evaluate


class CloudTests(unittest.TestCase):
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

    def test_reject_bad_snapshot(self):
        for rows in ([], [("20261230100050001", "30S", 8, "SMALL")]):
            conn = self.connection(rows)
            with self.assertRaises(ValueError):
                evaluate(conn, "1-1", "revision")
            conn.execute.assert_not_called()


if __name__ == "__main__":
    unittest.main()
