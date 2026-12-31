# WinGo research dashboard

Run `node research/dashboard/server.mjs` with Node 22 or later and open
[the local dashboard](http://127.0.0.1:8787/). Stop the process with Ctrl+C.
No packages, migrations or changes to the collector are needed.

For live updates, provide WINGO_PROJECT_REF and SUPABASE_ACCESS_TOKEN through the
server process environment before starting it. Use a token authorized for the
[Supabase read-only query endpoint](https://supabase.com/docs/reference/api/v1-read-only-query).
Keep it outside the repository and browser. The server only accepts loopback requests
and runs a fixed query. The page checks every 30 seconds while open.

For offline use, replace the marker in summary.sql with ../diagnostics.sql minus
its final semicolon. Run the combined query in the Supabase SQL editor or plugin.
Save the dashboard JSON object from the first row as build/wingo-dashboard.json
under the repository root. This ignored file is reloaded on Refresh. With no credentials
the page shows Snapshot and the database timestamp. Health is relative to that timestamp.

Official hit rates exclude WAIT, excluded and pending rows. Shadow metrics include
resolved WAIT predictions and combine uploads by model name over seven days. Each
hourly bar covers available predictions in that hour, including partial hours.
Hours without predictions are omitted. Hover for counts. The training check report
belongs to the most recent upload. Progress uses 30 UTC dates and consecutive windows.
Threshold comparisons are exploratory. Validate separately on fresh data.
