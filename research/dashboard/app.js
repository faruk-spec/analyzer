const $ = id => document.getElementById(id)
const esc = x => String(x ?? '—').replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;')
const num = x => x == null ? '—' : Number(x).toLocaleString('en-US')
const pct = x => x == null ? '—' : num(x) + '%'
const time = (x,full=false) => x ? new Date(x).toLocaleString('en-GB',{
  timeZone:'Asia/Kolkata',hour:'2-digit',minute:'2-digit',second:'2-digit',
  ...(full ? {day:'numeric',month:'short',year:'numeric'} : {})
}) : '—'
const tag = (s,warn) => '<span class="tag '+(warn?'warn':'')+'">'+esc(s)+'</span>'
let data, room='30S', model
function table(id,headers,rows){
  $(id).innerHTML = rows.length ? '<div class="scroll"><table><thead><tr>'+headers.map(h=>'<th>'+h+'</th>').join('')+
    '</tr></thead><tbody>'+rows.map(row=>'<tr>'+row.map(v=>'<td>'+esc(v)+'</td>').join('')+'</tr>').join('')+
    '</tbody></table></div>' : '<p>No observations yet.</p>'
}
function render(){
  const expanded = $('official').querySelector('details')?.open && $('official').dataset.room===room
  $('official').dataset.room=room
  $('detail').hidden=false
  const r=data.rooms.find(x=>x.room===room)
  $('rooms').replaceChildren()
  for(const x of data.rooms){
    const btn=document.createElement('button')
    const late=!x.last_success || Date.parse(data.at)-Date.parse(x.last_success)>1000*({ '30S':30,'1M':60,'3M':180,'5M':300 }[x.room]+30)
    btn.setAttribute('aria-pressed',x===r)
    btn.innerHTML='<span class="line"><strong>'+esc(x.room)+'</strong>'+tag(x.error?'Error':late?'Delayed':'Healthy',late||x.error)+'</span>'+
      '<span class="bar"><i style="width:'+Math.min(100,(x.eligible||0)/20)+'%"></i></span>'+
      '<span class="line"><b>'+num(x.eligible||0)+' eligible</b><small>'+(x.eligible>=2000?'Ready':num(2000-(x.eligible||0))+' left')+'</small></span>'+
      '<small>Last success · '+time(x.last_success)+'</small>'
    btn.onclick=()=>{room=x.room;model=null;render()}
    $('rooms').append(btn)
  }
  const metrics=(data.metrics||[]).filter(x=>x.room===room)
  const models=[...new Set(metrics.map(x=>x.model).filter(Boolean))]
  if(!models.includes(model)) model=models.includes(r.winner)?r.winner:models[0]
  $('model').replaceChildren(...(models.length?models:['No model data']).map(x=>new Option(x,x,x===model,x===model)))
  $('model').disabled=!models.length
  $('title').textContent=room+'  /  '+num(r.rounds||0)+' rounds in 30 days'
  const stat=(name,value)=>'<div><small>'+name+'</small><div class="stat">'+value+'</div></div>'
  $('official').innerHTML='<div class="line"><h2>Official calls</h2>'+tag(r.approved?'Approved':'Unapproved',!r.approved)+'</div>'+
    '<small>Last 7 days · '+num(r.logged)+' decisions</small><div class="stats">'+stat('Scored',num(r.scored))+stat('Accuracy',pct(r.hit_pct))+stat('WAIT',num(r.waits))+'</div>'+
    '<b>Latest log · '+esc(r.reason)+'</b><p>Selected model · '+esc(r.winner)+'</p>'+
    '<p>'+num(r.pending)+' pending · '+num(r.excluded)+' excluded · '+num(r.unlogged)+' unlogged</p>'+
    (r.error?'<p>'+esc(r.error)+'</p>':'')+(r.checks?'<details><summary>Training checks · '+time(r.uploaded_at,true)+'</summary><pre>'+esc(r.checks.trim())+'</pre></details>':'')
  if(expanded && r.checks) $('official').querySelector('details').open=true
  const rows=key=>metrics.filter(x=>x.model===model&&x.section===key).sort((a,b)=>a.bucket-b.bucket)
  const cuts=rows('threshold')
  const history=data.history.filter(x=>x.room===room&&x.model===model)
  $('chart').innerHTML=history.map((x,i)=>{
    const value=100*x.hits/x.n, label=time(x.hour).slice(0,5)
    return '<div class="col" title="'+label+' IST · '+x.hits+'/'+x.n+' correct"><i style="height:'+value+'%"></i>'+
      (history.length<=9?'<b style="bottom:'+Math.min(92,value+1)+'%">'+value.toFixed(1)+'%</b>':'')+
      '<small>'+(i%Math.ceil(history.length/5)===0?label:'')+'</small></div>'
  }).join('')||'<p>No resolved shadow predictions in this window.</p>'
  $('caption').textContent=cuts.length?'7 days · '+pct(cuts[0].accuracy_pct)+' on '+num(cuts[0].n)+' forced predictions · Repeat '+pct(cuts[0].repeat_pct)+' · Reverse '+pct(cuts[0].reverse_pct):'Shadow predictions include WAIT rounds when probabilities exist.'
  table('threshold',['Minimum','Rounds','Coverage','Accuracy','Repeat','Reverse','Brier','Best win streak','Longest loss'],cuts.map(x=>[pct(x.bucket),num(x.n),pct(x.coverage_pct),pct(x.accuracy_pct),pct(x.repeat_pct),pct(x.reverse_pct),x.brier,x.longest_win??(x.n?0:null),x.longest_loss??(x.n?0:null)]))
  table('agreement',['Same side','Rounds','Accuracy','Coverage'],rows('agreement').map(x=>[x.bucket+' of 3',num(x.n),pct(x.accuracy_pct),pct(x.coverage_pct)]))
  table('wait',['Reason','Logged'],metrics.filter(x=>x.section.startsWith('WAIT: ')).map(x=>[x.section.slice(6),num(x.n)]))
  table('calibration',['Confidence band','Rounds','Mean confidence','Accuracy'],rows('calibration').map(x=>[x.bucket+'–'+(x.bucket+5)+'%',num(x.n),pct(x.mean_confidence_pct),pct(x.accuracy_pct)]))
}
async function refresh(){
  if($('refresh').disabled)return
  $('refresh').disabled=true
  try{
    const result=await (await fetch('/data')).json()
    if(!result.data)throw Error()
    const changed=data?.at!==result.data.at
    data=result.data
    $('stamp').textContent=result.mode+' · '+time(data.at,true)+' IST'
    $('message').textContent=result.mode==='Refresh failed'?'Showing saved results. Check the server connection.':''
    if(changed)render()
  }catch{
    $('stamp').textContent='Offline'
    $('message').textContent=data?'Refresh failed. Showing results from '+time(data.at,true)+' IST.':'No data. Configure the server or supply a local snapshot as described in the dashboard guide.'
  }finally{$('refresh').disabled=false}
}
$('model').onchange=()=>{model=$('model').value;render()}
$('refresh').onclick=refresh
refresh()
setInterval(refresh,30000)
