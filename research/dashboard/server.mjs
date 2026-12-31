import { createServer } from 'node:http'
import { readFileSync } from 'node:fs'

const read = file => readFileSync(new URL(file, import.meta.url), 'utf8')
const sql = read('summary.sql').replace('/* diagnostics */', read('../diagnostics.sql').trim().replace(/;$/, ''))
const { SUPABASE_ACCESS_TOKEN: token, WINGO_PROJECT_REF: ref } = process.env
const host = '127.0.0.1:8787'
let last, pending, checked = 0
async function update() {
  if (!last || !token || !ref) {
    try { last = JSON.parse(read('../../build/wingo-dashboard.json')) } catch (e) {
      if (e.code !== 'ENOENT') throw e
    }
  }
  if (!token || !ref) return { mode: 'Snapshot', data: last }
  if (!/^[a-z0-9]{20}$/.test(ref)) throw Error('Invalid project reference')
  const response = await fetch('https://api.supabase.com/v1/projects/' + ref + '/database/query/read-only', {
    method: 'POST', redirect: 'error', signal: AbortSignal.timeout(20000),
    headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
    body: JSON.stringify({ query: sql })
  })
  if (!response.ok) throw Error('Query failed')
  const data = (await response.json())[0]?.dashboard
  if (!data?.rooms?.length) throw Error('No room data')
  last = data
  return { mode: 'Live', data }
}
createServer(async (req, res) => {
  res.setHeader('Cache-Control', 'no-store')
  res.setHeader('Content-Security-Policy', "default-src 'self'; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'")
  res.setHeader('X-Content-Type-Options', 'nosniff')
  if (req.headers.host !== host || req.method !== 'GET' || req.headers['sec-fetch-site'] === 'cross-site') {
    return res.writeHead(403).end()
  }
  if (req.url === '/data') {
    if (!token || !ref || Date.now() - checked > 25000) {
      checked = Date.now()
      pending = update().catch(() => ({ mode: 'Refresh failed', data: last }))
    }
    res.setHeader('Content-Type', 'application/json')
    return res.end(JSON.stringify(await pending))
  }
  const file = new Map([['/', ['index.html','text/html']], ['/app.js',['app.js','text/javascript']]]).get(req.url)
  if (!file) return res.writeHead(404).end()
  res.setHeader('Content-Type', file[1] + '; charset=utf-8')
  res.end(read(file[0]))
}).listen(8787, '127.0.0.1', () => console.log('WinGo research http://' + host))
