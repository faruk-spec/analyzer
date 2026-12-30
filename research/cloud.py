"""Scheduled offline evaluation. Never publish the input or report in CI logs."""
import csv
import os
import sys
from pathlib import Path
from tempfile import TemporaryDirectory

import psycopg
from psycopg.types.json import Jsonb

from wingo import load, render


def evaluate(conn, run_id, revision):
    # One consistent query. Release the connection transaction before fitting.
    with TemporaryDirectory() as folder:
        path = Path(folder) / "rounds.csv"
        with path.open("w", encoding="utf-8", newline="") as f:
            writer = csv.writer(f)
            writer.writerow(["period_id", "room", "digit", "size"])
            with conn.cursor() as cursor:
                cursor.execute("select period_id, room, digit, size from wingo_reports.history")
                writer.writerows(cursor)
        rooms = load(path)
    if not any(rooms.values()):
        raise ValueError("Empty snapshot")
    latest = {room: max(rows, default=None) for room, rows in rooms.items()}
    report = render(rooms)
    conn.execute(
        "insert into wingo_reports.submissions (run_id, revision, latest_periods, report) "
        "values (%s, %s, %s, %s)", (run_id, revision, Jsonb(latest), report)
    )


def main():
    dsn = os.environ.pop("WINGO_DATABASE_URL", "")
    if not dsn:
        sys.exit("Add WINGO_DATABASE_URL in GitHub Actions secrets.")
    try:
        with psycopg.connect(dsn, autocommit=True, connect_timeout=20,
                             sslmode="verify-full", sslrootcert="system") as conn:
            evaluate(conn, os.environ["GITHUB_RUN_ID"] + "-" + os.environ["GITHUB_RUN_ATTEMPT"],
                     os.environ["GITHUB_SHA"])
    except psycopg.OperationalError:
        sys.exit("Database connection failed. Check pooler host, login, TLS and network access.")
    except psycopg.Error:
        sys.exit("Database query failed. Check research.sql setup and grants.")
    except (ValueError, csv.Error):
        sys.exit("Empty or invalid history. Check collector health and period IDs.")
    print("Research report saved in Supabase.")


if __name__ == "__main__":
    main()
