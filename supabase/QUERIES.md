# WinGo cloud collector · SQL guide

## Phase 6 · Read-only forward diagnostics

Run [research/diagnostics.sql](../research/diagnostics.sql) in the SQL Editor after Phase 5.
It reads seven days of stored probabilities, including WAIT. No installation or scheduler change is needed.
To inspect individual rounds, replace the final SELECT and UNION with
`select * from shadow order by logged_at desc, model limit 150;`.

- **threshold** includes predictions at or above each confidence percentage. A tie predicts BIG.
  Coverage divides qualifying rounds by resolved predictions for that room and model.
  Streaks count consecutive qualifying predictions within each group, skipping other rounds.
- **agreement** counts models predicting the same side, including the model itself.
  A value of 1 means dissent, 2 means majority and 3 means unanimous.
- **calibration** groups confidence into five percentage point bands by lower bound.
  The final band includes 100%. Compare mean confidence with observed accuracy.
- **WAIT** counts all logged waits by reason, including pending ones. Model metrics exclude
  pending and excluded outcomes. A blank accuracy means no qualifying results.

These are exploratory comparisons across model uploads. Repeat and reverse use the same
qualifying rounds. Fix a threshold before evaluating a later, independent time window.
To isolate one upload, filter the logs CTE by run_id.

After the updated worker runs, inspect the size-only model checks separately from
the historical simulation. Older reports lack this section.

```sql
select run_id, created_at, substring(report from position('Forward approval [' in report)) as checks
from wingo.research_runs where position('Forward approval [' in report) > 0
order by created_at desc limit 1;
```

Open your project in Supabase → SQL Editor. Run one block at a time. **For an active collector, start with query 1.** Queries 1–10 only read data. The final section changes the collector.

## 1. Check all four rooms

Run twice about six minutes apart. Each room should have a recent successful check, a blank error and an advancing latest period. A successful request can return an old page. Compare the latest IDs as well as the timestamps.

```sql
WITH rooms(room) AS (VALUES ('30S'), ('1M'), ('3M'), ('5M')),
summary AS (
    SELECT room, count(*) AS rounds, max(period_id) AS latest_period,
           max(collected_at) AS last_new_row
    FROM wingo.results GROUP BY room
)
SELECT rooms.room, coalesce(s.rounds, 0) AS rounds, s.latest_period,
       s.last_new_row, h.checked_at, h.last_success, h.error
FROM rooms
LEFT JOIN summary s USING (room)
LEFT JOIN wingo.health h USING (room);
```

## 2. Inspect collection errors

```sql
SELECT * FROM wingo.health ORDER BY room;
```

An HTTP error indicates a failed feed request. A validation error means the collector rejected that room’s batch. Check the affected room again after the next scheduled run.

## 3. Verify the schedule

Expect one active job. The original schedule runs every two minutes. Phase 5 uses a ten-second interval.

```sql
SELECT jobid, jobname, schedule, active
FROM cron.job WHERE jobname = 'wingo-public-results';
```

## 4. Review the last 20 job runs

A job can finish successfully even when one room fails. Check query 2 for room errors.

```sql
SELECT status, start_time, end_time, return_message
FROM cron.job_run_details
WHERE jobid IN (
    SELECT jobid FROM cron.job WHERE jobname = 'wingo-public-results'
)
ORDER BY start_time DESC LIMIT 20;
```

## 5. View the latest 100 arrivals

```sql
SELECT period_id, room, digit, size, collected_at
FROM wingo.results
ORDER BY collected_at DESC, period_id DESC LIMIT 100;
```

## 6. Inspect one room

Replace 30S with 1M, 3M or 5M as needed.

```sql
SELECT * FROM wingo.results WHERE room = '30S'
ORDER BY period_id DESC LIMIT 100;
```

## 7. Find gaps before testing predictions

Each period contains a date, room code and four-digit sequence. This query finds internal gaps within a room and date. It cannot detect missing days or records outside the observed range. Split sequences at gaps and date boundaries before testing.

```sql
WITH ordered AS (
    SELECT room, left(period_id, 8) AS draw_date,
           right(period_id, 4)::int AS seq,
           lag(right(period_id, 4)::int) OVER (
               PARTITION BY room, left(period_id, 8) ORDER BY period_id
           ) AS prev
    FROM wingo.results
)
SELECT room, draw_date, prev + 1 AS first_missing, seq - 1 AS last_missing,
       seq - prev - 1 AS missing_count
FROM ordered WHERE seq > prev + 1
ORDER BY draw_date DESC, room, seq;
```

## 8. Check Big/Small distribution

These are observed frequencies. Accuracy requires forecasts recorded before the results.

```sql
SELECT room, count(*) AS total,
       count(*) FILTER (WHERE size = 'BIG') AS big_count,
       count(*) FILTER (WHERE size = 'SMALL') AS small_count,
       round(100 * avg((size = 'BIG')::int), 2) AS big_pct,
       round(100 * avg((size = 'SMALL')::int), 2) AS small_pct
FROM wingo.results GROUP BY room ORDER BY room;
```

## 9. Compare simple next-round baselines

This counts only consecutive pairs. For each room, compare predicting the previous size with predicting the opposite. A small advantage in this table needs confirmation on fresh data.

```sql
WITH pairs AS (
    SELECT room, size, right(period_id, 4)::int AS seq,
           lag(size) OVER w AS prev_size,
           lag(right(period_id, 4)::int) OVER w AS prev_seq
    FROM wingo.results
    WINDOW w AS (PARTITION BY room, left(period_id, 8) ORDER BY period_id)
)
SELECT room, count(*) AS eligible_pairs,
       round(100 * avg((size = prev_size)::int), 2) AS repeat_pct,
       round(100 * avg((size <> prev_size)::int), 2) AS reverse_pct
FROM pairs WHERE seq = prev_seq + 1 GROUP BY room ORDER BY room;
```

## 10. Export for analysis

Run the query and download the results as CSV. Save as **wingo_history.csv**. Keep period_id as text to preserve all 17 digits. Use the original CSV for analysis. The collection timestamp records when the database received each row.

```sql
SELECT period_id, room, digit, size, collected_at
FROM wingo.results ORDER BY room, period_id;
```

Compare the exported row count with query 1. If the editor limits the results, export one room and date at a time. Replace the example date with one present in your period IDs.

```sql
SELECT period_id, room, digit, size, collected_at
FROM wingo.results
WHERE room = '30S' AND left(period_id, 8) = '20261230'
ORDER BY period_id;
```

## Scheduled research

The [workflow](../.github/workflows/wingo-research.yml) runs at 00:17, 06:17, 12:17 and 18:17 UTC. GitHub can delay scheduled runs or disable them after 60 days of inactivity in a public repo. See [GitHub scheduling](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#schedule).

### One-time setup

1. The research workflow must be on the default branch. The Android release workflow ignores pushes limited to the research files, this guide and the two workflow files. Keep Android development separate.
2. In the same Supabase project as the collector, run [research.sql](research.sql) **once** in SQL Editor. Save the generated worker password privately. The script creates a restricted login and two views. It leaves the existing schedule in place.
3. In Supabase, open **Connect → Session pooler**. Copy the [pooler host and project reference](https://supabase.com/docs/guides/database/connecting-to-postgres). Use the worker login below and the generated password. Replace all three uppercase placeholders. Never paste the real connection string in this document, chat, source code or Actions variables.

   ```text
   postgresql://wingo_research.PROJECT_REF:WORKER_PASSWORD@POOLER_HOST:5432/postgres
   ```

4. In GitHub **Settings → Secrets and variables → Actions → Secrets**, create a repository secret named `WINGO_DATABASE_URL` containing that connection string. Use the **Variables** tab to create `WINGO_RESEARCH_ENABLED` with the value `true`. Keep the password out of Variables.
5. Open **Actions → WinGo research → Run workflow** on the default branch. Check for a successful run, then run the query below. A skipped job usually means the enable variable is missing or the wrong branch was selected.

### Read the latest reports

```sql
select created_at, run_id, revision, latest_periods, report
from wingo.research_runs
order by created_at desc limit 5;
```

Compare latest_periods with query 1 to spot stale feeds. Each run evaluates up to 30 UTC calendar days including today, independently per room. WAIT is expected until at least 2,000 eligible rounds and sufficient evidence exist. The report describes a historical simulation. A snapshot target is unsuitable for live use. The worker stores reports only. It does not publish predictions to Android.

Set `WINGO_RESEARCH_ENABLED` to `false` to pause future jobs. This leaves Supabase collection running. To revoke the worker login, run the following as administrator.

```sql
alter role wingo_research nologin;
```

### Check training progress and time-filtered calls

Run this read-only query in Supabase SQL Editor. It calculates current eligibility from 30 UTC calendar days, using the same 12 consecutive prior periods as the engine. Zero remaining means the next scheduled run has enough rows to try training. A model can still return WAIT.

The score uses all stored reports. It counts only the first BIG or SMALL snapshot per target, requires the next period after the stored snapshot and ignores WAIT. It excludes reports outside the target interval, within five seconds of its estimated end, or saved after the result arrived. Unmatched calls have no result yet. A blank percentage means zero scored calls.

Timing assumes period 0001 starts at UTC midnight and uses the database insert timestamp. The five-second margin is a research choice. The feed does not supply a verified publication timestamp, so these estimates cannot prove a forecast preceded publication. The three-hour schedule targets eight runs per day. GitHub may delay or skip runs.

```sql
WITH rooms(room, code, seconds) AS (
    VALUES ('30S','10005',30), ('1M','10001',60)
), history AS (
    SELECT room, period_id,
           lag(period_id,12) OVER (
               PARTITION BY room, left(period_id,8) ORDER BY period_id
           ) AS prior
    FROM wingo.results
    WHERE period_id >= to_char((now() AT TIME ZONE 'UTC')::date - 29,'YYYYMMDD')
      AND period_id < to_char((now() AT TIME ZONE 'UTC')::date + 1,'YYYYMMDD')
), progress AS (
    SELECT room, count(*) AS rounds,
           count(*) FILTER (WHERE period_id::bigint - prior::bigint = 12) AS eligible
    FROM history GROUP BY room
), parsed AS (
    SELECT r.room, r.seconds, s.created_at, s.run_id, m[1] AS prediction, m[2] AS target,
           to_date(left(m[2],8),'YYYYMMDD')::timestamp AT TIME ZONE 'UTC'
             + right(m[2],4)::int * r.seconds * interval '1 second' AS scheduled_end
    FROM wingo.research_runs s
    CROSS JOIN LATERAL regexp_matches(s.report,
        '^(BIG|SMALL) [|] Snapshot target=([0-9]{17}) ', 'gn') AS m
    JOIN rooms r ON substring(m[2],9,5) = r.code
    WHERE (s.latest_periods ->> r.room)::bigint + 1 = m[2]::bigint
      AND right(m[2],4)::int BETWEEN 1 AND 86400 / r.seconds
), first_call AS (
    SELECT DISTINCT ON (room,target) *
    FROM parsed ORDER BY room,target,created_at,run_id
), checked AS (
    SELECT f.room, f.prediction, d.size,
           f.created_at >= f.scheduled_end - f.seconds * interval '1 second'
           AND f.created_at < f.scheduled_end - interval '5 seconds'
           AND (d.collected_at IS NULL OR f.created_at < d.collected_at) AS timely
    FROM first_call f
    LEFT JOIN wingo.results d ON d.room=f.room AND d.period_id=f.target
), scores AS (
    SELECT room,
           count(*) FILTER (WHERE NOT timely) AS excluded,
           count(*) FILTER (WHERE timely AND size IS NULL) AS unmatched,
           count(size) FILTER (WHERE timely) AS scored,
           count(*) FILTER (WHERE timely AND prediction=size) AS hits
    FROM checked GROUP BY room
)
SELECT r.room, coalesce(p.rounds,0) AS rounds_30d, coalesce(p.eligible,0) AS eligible,
       greatest(2000-coalesce(p.eligible,0),0) AS needed_for_training,
       coalesce(s.excluded,0) AS excluded, coalesce(s.unmatched,0) AS unmatched,
       coalesce(s.scored,0) AS scored, coalesce(s.hits,0) AS hits,
       round(100.0*s.hits/nullif(s.scored,0),2) AS estimated_forward_pct
FROM rooms r LEFT JOIN progress p USING (room) LEFT JOIN scores s USING (room)
ORDER BY r.seconds;
```

## Phase 5 forward testing

Only 30S and 1M have active forecasts and model uploads. Query 1 checks collection for all four rooms. Earlier 3M and 5M calls remain in the ledger.

Open [forward.sql](../research/forward.sql) and run the whole file in Supabase SQL Editor as the original job owner. This assumes the collector and research login already exist. Do not rerun either initial setup. The transaction replaces the two-minute schedule with a [ten-second cron job](https://supabase.com/docs/guides/cron/quickstart) under the same name. If setup fails, roll back the transaction and check query 3.

The job requests only rooms missing the last scheduled result. This can generate 8,640 job runs per day, about 5,088 feed requests per day plus retries, and extra database storage. Monitor database size, cron history, feed errors and plan usage. The existing collector controls below can restore the two-minute schedule without deleting the data.

After one minute run queries 2 and 3. A health entry named forward means the prediction step failed. An awaiting status indicates that the newest result was missing. Refresh after a few ticks. A 5M room may need a full round. The three-hour GitHub workflow automatically detects the new upload view on its next run. The SQL job logs WAIT until models arrive.

### Check upload freshness

Training is scheduled at minute 17 every three hours UTC. One missed run leaves
six hours between on-time uploads. If the newest upload is six hours old, check
the WinGo research workflow in Actions. If no run is active, use Run workflow
on the default branch and verify the new run ID below. Models still expire
after 12 hours. A recent upload can be empty while a room gathers training data.

```sql
with rooms(room) as (values ('30S'),('1M'))
select r.room, m.run_id, m.uploaded_at,
       m.uploaded_at + interval '12 hours' as expires_at,
       case when m.uploaded_at is null then 'missing upload'
            when m.uploaded_at < now() - interval '12 hours' then 'expired'
            when m.uploaded_at <= now() - interval '6 hours' then 'check workflow'
            else 'recent' end as upload_status,
       coalesce(m.bundle->>'winner','no trained model') as model
from rooms r left join lateral (
    select run_id, uploaded_at, bundle from wingo.forward_models
    where room=r.room order by uploaded_at desc limit 1
) m on true order by r.room;
```

### Review live decisions

```sql
select * from wingo.forward_summary order by room;
```

The summary covers seven days. Call percentage measures BIG or SMALL among logged decisions. Hit percentage excludes WAIT, pending and excluded calls. A blank percentage means no eligible denominator. Unlogged counts collected results without a forecast since that room's first log in this window. Pending includes unresolved WAIT rows. Missing feed results cannot be counted by this summary.

```sql
select room, target, logged_at, scheduled_end, run_id, winner,
       decision, reason, actual, outcome
from wingo.forward_scores where room in ('30S','1M') order by logged_at desc limit 50;
```

### Compare the models

```sql
select * from wingo.forward_comparison order by room, brier;
```

The forward models use the last 12 sizes in chronological order. GitHub calculates calibrated probabilities for all 4,096 possible patterns and all three models. The original digit-based research report stays separate. A forecast requires a complete same-day window, a snapshot less than 12 hours old, the historical evidence checks and a probability outside the 45–55% middle band. Snapshots are retained for two days. The ledger keeps each model's probabilities.

The comparison forces a side at 50% even for WAIT and compares against repeat and reverse on the same resolved rounds. It measures experimental model behavior separately from the actual decisions. Timing assumes a UTC midnight start. The job records only the current target with more than five seconds remaining and never backfills calls. The log timestamp records insertion, not commit or verified public release time. Network delays, scheduling and feed errors may cause missed opportunities. No calls are sent to Android.

### Resume forward testing after a pause

```sql
select cron.schedule('wingo-public-results','10 seconds','select wingo.forward_tick()');
```

## Collector controls

### Run once manually

This requests all four feeds and inserts new results. Check query 1 afterward.

```sql
SELECT wingo.collect();
```

### Stop the schedule and keep stored results

```sql
SELECT cron.unschedule('wingo-public-results');
```

### Restart the two-minute schedule

Run as the original job owner and verify with query 3.

```sql
SELECT cron.schedule('wingo-public-results', '*/2 * * * *', 'SELECT wingo.collect()');
```

### Full setup for a new project

The original script is [wingo.sql](wingo.sql). The copy below creates the schema, functions, job and initial collection. Running it again replaces the functions and schedule. Use the read-only checks above for routine monitoring.

```sql
-- Run once in a dedicated Supabase project. Re-running replaces the named job.
begin;
create extension if not exists pg_cron;
create extension if not exists http with schema extensions;
create schema if not exists wingo;
revoke all on schema wingo from public, anon, authenticated;

create table if not exists wingo.results (
    period_id text primary key,
    room text not null,
    digit smallint not null check (digit between 0 and 9),
    size text generated always as (case when digit >= 5 then 'BIG' else 'SMALL' end) stored,
    collected_at timestamptz not null default clock_timestamp()
);
create table if not exists wingo.health (
    room text primary key,
    checked_at timestamptz not null,
    last_success timestamptz,
    error text
);

create or replace function wingo.ingest(room_name text, payload jsonb)
returns void language plpgsql as $$
declare
    prefix text := case room_name when '30S' then '10005' when '1M' then '10001'
                  when '3M' then '10002' when '5M' then '10003' end;
    entry jsonb;
    period text;
    value smallint;
    expected text;
begin
    if prefix is null or coalesce(jsonb_array_length(payload #> '{data,list}'), 0) = 0 then
        raise exception 'Unknown room or empty history';
    end if;
    for entry in select jsonb_array_elements(payload #> '{data,list}') loop
        period := entry->>'issueNumber';
        if coalesce(period,'') !~ ('^[0-9]{8}' || prefix || '[0-9]{4}$')
           or coalesce(entry->>'number','') !~ '^[0-9]$' then
            raise exception 'Invalid period or digit';
        end if;
        value := (entry->>'number')::smallint;
        expected := case when value % 2 = 0 then 'red' else 'green' end
                 || case when value in (0,5) then ',violet' else '' end;
        if replace(lower(entry->>'color'),' ','') is distinct from expected then
            raise exception 'Colour mismatch for %', period;
        end if;
        insert into wingo.results(period_id,room,digit) values(period,room_name,value)
            on conflict (period_id) do nothing;
        if not found and exists (select 1 from wingo.results where period_id=period and digit<>value) then
            raise exception 'Conflicting result for %', period;
        end if;
    end loop;
end;
$$;

create or replace function wingo.collect()
returns void language plpgsql as $$
declare
    target text;
    response record;
begin
    if not pg_try_advisory_xact_lock(87340021) then return; end if;
    foreach target in array array['30S','1M','3M','5M'] loop
        begin
            select status, content into response from extensions.http_get(
                'https://draw.ar-lottery06.com/WinGo/WinGo_' || target ||
                '/GetHistoryIssuePage.json?_t=' || floor(extract(epoch from clock_timestamp())*1000)::text
            );
            if response.status is distinct from 200 then
                raise exception 'HTTP %', response.status;
            end if;
            perform wingo.ingest(target,response.content::jsonb);
            insert into wingo.health values(target,now(),now(),null)
                on conflict (room) do update set checked_at=now(),last_success=now(),error=null;
        exception when others then
            insert into wingo.health values(target,now(),null,sqlerrm)
                on conflict (room) do update set checked_at=now(),error=sqlerrm;
        end;
    end loop;
end;
$$;

select cron.schedule('wingo-public-results','*/2 * * * *','select wingo.collect()');
commit;
select wingo.collect();
select h.*, count(r.period_id) as rounds, max(r.period_id) as latest
from wingo.health h left join wingo.results r using(room) group by h.room;
```
