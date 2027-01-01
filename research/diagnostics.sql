-- Read-only Phase 6 report. Change the time filter for a separate validation window.
with cutoffs(t) as (values (50),(51),(52),(53),(55),(60)),
logs as (
    select * from wingo.forward_scores
    where room in ('30S','1M') and logged_at >= now() - interval '7 days'
), predictions as (
    select room, target, run_id, logged_at, decision, reason, actual, previous_size,
           m.key as model, m.value::numeric as p
    from logs cross join lateral jsonb_each_text(probabilities) m
    where outcome in ('wait','hit','miss')
), shadow as (
    select *, case when p >= .5 then 'BIG' else 'SMALL' end as predicted,
           greatest(p, 1-p) * 100 as confidence,
           (p >= .5) = (actual = 'BIG') as hit,
           count(*) over (partition by room,target,p >= .5) as votes
    from predictions
), samples as (
    select s.*, g.section, g.bucket
    from shadow s cross join lateral (
        select 'threshold' as section, t as bucket
        from cutoffs
        where s.confidence >= t
        union all select 'agreement', s.votes::int
        union all select 'calibration', least(95, floor(s.confidence/5)::int*5)
    ) g
), runs as (
    select *, row_number() over (partition by room,model,section,bucket order by target)
            - row_number() over (partition by room,model,section,bucket,hit order by target) as streak
    from samples
), scored as (
    select *, count(*) over (partition by room,model,section,bucket,hit,streak) as length
    from runs
), totals as (
    select room,model,count(*) as resolved from shadow group by room,model
), groups as (
    select distinct room,model,section,bucket from samples
    union
    select room,model,'threshold',t from totals
    cross join cutoffs
), metrics as (
    select room, model, section, bucket, resolved, count(target) as n,
           round(100.0*count(target)/resolved,2) as coverage_pct,
           count(*) filter(where hit) as hits,
           round(100*avg(hit::int),2) as accuracy_pct,
           round(avg(confidence),2) as mean_confidence_pct,
           round(avg(power(p-(actual='BIG')::int,2)),5) as brier,
           round(100*avg((actual=previous_size)::int),2) as repeat_pct,
           round(100*avg((actual<>previous_size)::int),2) as reverse_pct,
           max(length) filter(where hit) as longest_win,
           max(length) filter(where not hit) as longest_loss
    from groups join totals using(room,model)
    left join scored using(room,model,section,bucket)
    group by room,model,section,bucket,resolved
), waits as (
    select room,reason,count(*) as n from logs where decision='WAIT' group by room,reason
)
select * from metrics
union all
select room,null,'WAIT: '||reason,null,null,n,null,null,null,null,null,null,null,null,null from waits
order by room, model nulls first, section, bucket;
