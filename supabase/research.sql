-- Run once after wingo.sql. The final result is a secret. Save it privately.
-- An existing role causes setup to stop without resetting its password.
begin;
create role wingo_research login connection limit 2;
create temp table research_setup_password on commit preserve rows as
select replace(gen_random_uuid()::text || gen_random_uuid()::text, '-', '') as password;
do $$
begin
    execute format('alter role wingo_research password %L',
                   (select password from research_setup_password));
end $$;

create table wingo.research_runs (
    run_id text primary key,
    created_at timestamptz not null default now(),
    revision text not null,
    latest_periods jsonb not null,
    report text not null check (length(report) between 1 and 50000)
);
revoke all on wingo.research_runs from public, anon, authenticated;
-- Keep the worker outside the collector schema. Expose only a rolling view.
create schema wingo_reports;
revoke all on schema wingo_reports from public, anon, authenticated;
create view wingo_reports.history as
select period_id, room, digit, size
from wingo.results
where period_id >= to_char((now() at time zone 'UTC')::date - 29, 'YYYYMMDD')
  and period_id < to_char((now() at time zone 'UTC')::date + 1, 'YYYYMMDD');

create view wingo_reports.submissions as
select run_id, revision, latest_periods, report from wingo.research_runs;
grant usage on schema wingo_reports to wingo_research;
grant select on wingo_reports.history to wingo_research;
grant insert on wingo_reports.submissions to wingo_research;
commit;
select password from research_setup_password;
