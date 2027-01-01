"""Scheduled offline evaluation. Never publish the input or report in CI logs."""
import csv
import os
import sys
from pathlib import Path
from tempfile import TemporaryDirectory

import psycopg
from psycopg.types.json import Jsonb

from wingo import PREDICTION_ROOMS, analyze, load, render

# Public trust anchor documented by Supabase for shared poolers.
# https://supabase-downloads.s3-ap-southeast-1.amazonaws.com/prod/ssl/prod-ca-2021.crt
SUPABASE_CA = Path(__file__).resolve().with_name("prod-ca-2021.crt")


def connection_error(exc):
    # Never print the exception itself. It can contain connection details.
    message = str(exc).lower()
    if "certificate" in message or "ssl error" in message:
        return "TLS verification failed. Check the pooler hostname and Supabase CA."
    if "password authentication" in message or "invalid credentials" in message:
        return "Worker authentication failed. Check the generated research password."
    if "tenant or user not found" in message:
        return "Unknown pooler tenant or user. Check the worker role, project reference and region."
    if "timeout" in message or "timed out" in message:
        return "Database timeout. Check pooler availability and network restrictions."
    return "Database connection failed. Check pooler host, login and network access."


def evaluate(conn, run_id, revision):
    # One consistent query. Release the connection transaction before fitting.
    with TemporaryDirectory() as folder:
        path = Path(folder) / "rounds.csv"
        with path.open("w", encoding="utf-8", newline="") as f:
            writer = csv.writer(f)
            writer.writerow(["period_id", "room", "digit", "size"])
            with conn.cursor() as cursor:
                cursor.execute(
                    "select period_id, room, digit, size from wingo_reports.history "
                    "where room = any(%s::text[])", (list(PREDICTION_ROOMS),)
                )
                writer.writerows(cursor)
        rooms = load(path)
    if not any(rooms.values()):
        raise ValueError("Empty snapshot")
    latest = {room: max(rows, default=None) for room, rows in rooms.items()}
    report = render(rooms)
    with conn.cursor() as cursor:
        cursor.execute("select to_regclass('wingo_reports.model_upload') is not null")
        enabled = cursor.fetchone()[0] is True
    uploads = []
    if enabled:
        for room, records in rooms.items():
            if not records:
                continue
            bundle = {}
            # Preserve the size-only evaluation after the lookup bundle expires.
            # Exclude snapshot lines so historical scoring still sees one series.
            lines = [line for line in analyze(room, records, forward=bundle)
                     if " | Snapshot target=" not in line]
            report += f"\n\nForward approval [{room}]\n" + "\n".join(lines)
            report += f"\nApproved: {bundle.get('approved', False)}"
            uploads.append((run_id, room, latest[room], Jsonb(bundle)))
    with conn.transaction():
        conn.execute(
            "insert into wingo_reports.submissions (run_id, revision, latest_periods, report) "
            "values (%s, %s, %s, %s)", (run_id, revision, Jsonb(latest), report)
        )
        if uploads:
            with conn.cursor() as cursor:
                cursor.executemany(
                    "insert into wingo_reports.model_upload (run_id,room,through_period,bundle) "
                    "values (%s,%s,%s,%s)", uploads)
    if uploads:
        print("Forward model snapshots saved. Rooms below threshold stay on WAIT.")


def main():
    dsn = os.environ.pop("WINGO_DATABASE_URL", "")
    if not dsn:
        sys.exit("Add WINGO_DATABASE_URL in GitHub Actions secrets.")
    try:
        with psycopg.connect(dsn, autocommit=True, connect_timeout=20,
                             sslmode="verify-full", sslrootcert=str(SUPABASE_CA)) as conn:
            evaluate(conn, os.environ["GITHUB_RUN_ID"] + "-" + os.environ["GITHUB_RUN_ATTEMPT"],
                     os.environ["GITHUB_SHA"])
    except psycopg.OperationalError as exc:
        sys.exit(connection_error(exc))
    except psycopg.Error:
        sys.exit("Database query failed. Check research.sql setup and grants.")
    except (ValueError, csv.Error):
        sys.exit("Empty or invalid history. Check collector health and period IDs.")
    print("Research report saved in Supabase.")


if __name__ == "__main__":
    main()
