-- The server replaces the marker with the read-only Phase 6 report.
with metrics as (
/* diagnostics */
), eligible as (
 select room, period_id, period_id::bigint - lag(period_id::bigint,12)
 over(partition by room,left(period_id,8) order by period_id) as distance
 from wingo.results where period_id >= to_char((now() at time zone 'UTC')::date-29,'YYYYMMDD')
), progress as (
 select room,count(*) as rounds,count(*) filter(where distance=12) as eligible
 from eligible group by room
), latest as (
 select distinct on (room) room, uploaded_at, bundle->>'winner' as winner,
 (bundle->>'approved')::boolean as approved, run_id
 from wingo.forward_models order by room,uploaded_at desc
), rooms as (
 select s.*,p.rounds,p.eligible,h.error,h.last_success,m.winner,m.approved,m.uploaded_at,
 (select reason from wingo.forward_calls f where f.room=s.room order by logged_at desc limit 1) as reason,
 split_part(split_part(r.report,'Forward approval ['||s.room||']',2),'Forward approval [',1) as checks
 from wingo.forward_summary s left join progress p using(room) left join wingo.health h using(room)
 left join latest m using(room) left join wingo.research_runs r using(run_id)
), history as (
 select room,date_trunc('hour',logged_at) as hour, m.key as model,
 count(*) as n,sum(((m.value::numeric>=.5)=(actual='BIG'))::int) as hits
 from wingo.forward_scores cross join lateral jsonb_each_text(probabilities) m
 where room in ('30S','1M') and logged_at>=now()-interval '24 hours' and outcome in ('wait','hit','miss')
 group by 1,2,3
)
select json_build_object('at',now(),'rooms',(select json_agg(rooms) from rooms),
 'metrics',(select json_agg(metrics) from metrics),
 'history',coalesce((select json_agg(history order by hour) from history),'[]')) as dashboard;
