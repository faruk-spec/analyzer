-- Install once in the existing Supabase SQL Editor after wingo.sql and research.sql.
-- Run as the original schedule owner. Reuses the existing job name.
begin;
create table if not exists wingo.forward_models (
    run_id text references wingo.research_runs(run_id),
    room text not null check (room in ('30S','1M','3M','5M')),
    through_period text not null check (through_period ~ '^[0-9]{17}$'),
    uploaded_at timestamptz not null default clock_timestamp(),
    bundle jsonb not null check (jsonb_typeof(bundle)='object' and octet_length(bundle::text)<500000),
    primary key(run_id,room)
);
create or replace view wingo_reports.model_upload as
select run_id, room, through_period, bundle from wingo.forward_models;
grant insert on wingo_reports.model_upload to wingo_research;

create table if not exists wingo.forward_calls (
    target text primary key,
    room text not null,
    scheduled_end timestamptz not null,
    logged_at timestamptz not null default clock_timestamp(),
    run_id text,
    previous_size text,
    probabilities jsonb not null,
    winner text,
    decision text not null check (decision in ('BIG','SMALL','WAIT')),
    reason text not null,
    check (logged_at < scheduled_end - interval '5 seconds')
);
revoke all on wingo.forward_models, wingo.forward_calls from public, anon, authenticated, wingo_research;
create index if not exists forward_calls_time on wingo.forward_calls(logged_at);
create index if not exists forward_models_time on wingo.forward_models(room,uploaded_at desc);

-- Called after all network activity. A missing predecessor gets another chance
-- on the next tick. Never fill past calls from a downloaded history page.
create or replace function wingo.record_forward()
returns void language plpgsql set search_path=pg_catalog,wingo as $$
declare
    r record;
    t timestamptz := clock_timestamp();
    midnight timestamptz := date_trunc('day',t at time zone 'UTC') at time zone 'UTC';
    prefix text;
    seq int;
    cutoff timestamptz;
    target_id text;
    previous_id text;
    last_size text;
    bits text;
    idx int;
    model wingo.forward_models%rowtype;
    probs jsonb;
    selected text;
    p float8;
    action text;
    why text;
begin
    for r in select * from (values ('30S','10005',30),('1M','10001',60),
            ('3M','10002',180),('5M','10003',300)) v(room,code,seconds) loop
        seq := floor(extract(epoch from t-midnight)/r.seconds)::int + 1;
        prefix := to_char(t at time zone 'UTC','YYYYMMDD') || r.code;
        target_id := prefix || lpad(seq::text,4,'0');
        previous_id := prefix || lpad((seq-1)::text,4,'0');
        cutoff := midnight + seq*r.seconds*interval '1 second';
        if seq=1 or clock_timestamp() >= cutoff-interval '5 seconds'
           or exists (select 1 from wingo.forward_calls where target=target_id)
           or exists (select 1 from wingo.results where period_id>=target_id
                      and period_id<=prefix||'9999') then continue; end if;
        select size into last_size from wingo.results where period_id=previous_id and room=r.room;
        if not found then continue; end if;
        select * into model from wingo.forward_models
        where room=r.room order by uploaded_at desc limit 1;
        action := 'WAIT';
        probs := '{}'::jsonb;
        selected := null;
        select string_agg(case when digit>=5 then '1' else '0' end,'' order by period_id)
        into bits from wingo.results where room=r.room
            and period_id between prefix||lpad(greatest(1,seq-12)::text,4,'0') and previous_id;
        if length(bits) is distinct from 12 then
            why := 'incomplete window';
        elsif model.run_id is null or model.bundle='{}'::jsonb then
            why := 'no trained model';
        elsif model.uploaded_at < t-interval '12 hours' or model.through_period >= target_id then
            why := 'expired or invalid model';
        else
            idx := bits::bit(12)::int;
            select jsonb_object_agg(k,arr->idx) into probs
            from jsonb_each(model.bundle->'probabilities') e(k,arr)
            where k in ('RandomForest','XGBoost','LightGBM')
              and jsonb_typeof(arr->idx)='number' and (arr->>idx)::float8 between 0 and 1;
            selected := model.bundle->>'winner';
            p := (probs->>selected)::float8;
            if p is null or not (probs ?& array['RandomForest','XGBoost','LightGBM']) then
                why := 'invalid model';
                probs := '{}'::jsonb;
                selected := null;
            elsif (model.bundle->'approved') is distinct from 'true'::jsonb then
                why := 'historical gate failed';
            elsif p>=0.55 or p<=0.45 then
                action := case when p>=0.55 then 'BIG' else 'SMALL' end;
                why := 'qualified';
            else
                why := 'below threshold';
            end if;
        end if;
        if clock_timestamp() < cutoff-interval '5.1 seconds' then
            insert into wingo.forward_calls(target,room,scheduled_end,run_id,previous_size,
                probabilities,winner,decision,reason)
            values(target_id,r.room,cutoff,model.run_id,last_size,probs,selected,action,why)
            on conflict (target) do nothing;
        end if;
    end loop;
end $$;

-- Request only rooms missing their latest scheduled result. Keep the collector
-- advisory lock and isolate HTTP failures from the forecast transaction.
create or replace function wingo.forward_tick()
returns void language plpgsql set search_path=pg_catalog,wingo as $$
declare
    r record;
    t timestamp := clock_timestamp() at time zone 'UTC';
    finished int;
    expected text;
    response record;
begin
    if not pg_try_advisory_xact_lock(87340021) then return; end if;
    for r in select * from (values ('30S','10005',30),('1M','10001',60),
            ('3M','10002',180),('5M','10003',300)) v(room,code,seconds) loop
        finished := floor(extract(epoch from t::time)/r.seconds)::int;
        expected := to_char(t-r.seconds*interval '1 second','YYYYMMDD') || r.code
            || lpad((case when finished=0 then 86400/r.seconds else finished end)::text,4,'0');
        if exists (select 1 from wingo.results where period_id=expected) then continue; end if;
        begin
            select status,content into response from extensions.http_get(
                'https://draw.ar-lottery06.com/WinGo/WinGo_' || r.room ||
                '/GetHistoryIssuePage.json?_t=' || floor(extract(epoch from clock_timestamp())*1000)::text);
            if response.status is distinct from 200 then raise exception 'HTTP %',response.status; end if;
            perform wingo.ingest(r.room,response.content::jsonb);
            if not exists (select 1 from wingo.results where period_id=expected) then
                insert into wingo.health values(r.room,clock_timestamp(),null,'Awaiting latest period')
                on conflict(room) do update set checked_at=excluded.checked_at,error=excluded.error;
            else
                insert into wingo.health values(r.room,clock_timestamp(),clock_timestamp(),null)
                on conflict(room) do update set checked_at=excluded.checked_at,
                    last_success=excluded.last_success,error=null;
            end if;
        exception when others then
            insert into wingo.health values(r.room,clock_timestamp(),null,sqlerrm)
            on conflict(room) do update set checked_at=excluded.checked_at,error=excluded.error;
        end;
    end loop;
    begin
        perform wingo.record_forward();
    exception when others then
        insert into wingo.health values('forward',clock_timestamp(),null,sqlerrm)
        on conflict(room) do update set checked_at=excluded.checked_at,error=excluded.error;
        return;
    end;
    delete from wingo.health where room='forward';
    delete from wingo.forward_models where uploaded_at < now()-interval '2 days';
end $$;
revoke execute on function wingo.record_forward(), wingo.forward_tick() from public, anon, authenticated, wingo_research;

-- Joining the final digit by immutable period ID scores each call as soon as it arrives.
create or replace view wingo.forward_scores as
select f.*, d.size as actual,
       case when d.collected_at<=f.logged_at then 'excluded'
            when d.period_id is null then 'pending'
            when f.decision='WAIT' then 'wait'
            when f.decision=d.size then 'hit' else 'miss' end as outcome
from wingo.forward_calls f left join wingo.results d on d.period_id=f.target and d.room=f.room;
revoke all on wingo.forward_scores from public, anon, authenticated, wingo_research;
-- Rolling operational summary. Missed periods include results without a log,
-- including days before installation, so start at each room's first log.
create or replace view wingo.forward_summary as
with rooms(room) as (values ('30S'),('1M'),('3M'),('5M')),
counts as (
    select room, min(target) as first_target, max(logged_at) as last_log,
           count(*) as logged, count(*) filter(where decision='WAIT') as waits,
           count(*) filter(where outcome='pending') as pending,
           count(*) filter(where outcome='excluded') as excluded,
           count(*) filter(where outcome in ('hit','miss')) as scored,
           count(*) filter(where outcome='hit') as hits
    from wingo.forward_scores
    where logged_at >= now()-interval '7 days' group by room
)
select r.room,c.last_log,coalesce(c.logged,0) as logged,coalesce(c.waits,0) as waits,
       coalesce(c.pending,0) as pending,coalesce(c.excluded,0) as excluded,
       coalesce(c.scored,0) as scored,coalesce(c.hits,0) as hits,
       round(100.0*(c.logged-c.waits)/nullif(c.logged,0),2) as call_pct,
       round(100.0*c.hits/nullif(c.scored,0),2) as hit_pct,
       (select count(*) from wingo.results d where d.room=r.room and d.period_id>=c.first_target
        and not exists(select from wingo.forward_calls f where f.target=d.period_id)) as unlogged
from rooms r left join counts c using(room);

-- Compare shadow predictions even when the stricter decision is WAIT.
create or replace view wingo.forward_comparison as
with predictions as (
    select f.room,f.actual,f.previous_size,m.key as model,m.value::float8 as p
    from wingo.forward_scores f
    cross join lateral jsonb_each_text(f.probabilities) m
    where f.logged_at >= now()-interval '7 days' and f.outcome not in ('pending','excluded')
)
select room,model,count(*) as rounds,
       round(100*avg(((p>=0.5)=(actual='BIG'))::int),2) as forced_hit_pct,
       round(avg(power(p-(actual='BIG')::int,2))::numeric,5) as brier,
       round(100*avg((actual=previous_size)::int),2) as repeat_pct,
       round(100*avg((actual<>previous_size)::int),2) as reverse_pct
from predictions group by room,model;
revoke all on wingo.forward_summary,wingo.forward_comparison from public, anon, authenticated, wingo_research;
select cron.schedule('wingo-public-results','10 seconds','select wingo.forward_tick()');
commit;
