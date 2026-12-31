import test from 'node:test'
import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
import {runInNewContext} from 'node:vm'

test('switches rooms and models without counting shadow hits as official calls', async () => {
  const element = () => ({
    dataset:{}, querySelector(){return null}, setAttribute(){},
    replaceChildren(...items){ this.items=items },
    append(item){ this.items.push(item) }
  })
  const nodes = {}
  const data = {
    at:new Date().toISOString(),history:[],
    rooms:[{room:'30S', winner:'A',scored:0,reason:'historical gate failed'},
      {room:'1M',reason:'no trained model'}],
    metrics:['A','B'].map((model,i)=>({room:'30S',model,section:'threshold',
      bucket:50,n:10,accuracy_pct:60+i*10}))
  }
  runInNewContext(readFileSync(new URL('app.js',import.meta.url),'utf8'),{
    document:{getElementById:id=>nodes[id]??=element(),createElement:element},
    fetch:async()=>({json:async()=>({mode:'Snapshot',data})}),
    setInterval(){}, Option:class {}
  })
  await new Promise(resolve=>setImmediate(resolve))
  assert.match(nodes.threshold.innerHTML,/60%/)
  assert.match(nodes.official.innerHTML,/Accuracy.*—/)
  nodes.model.value='B'
  nodes.model.onchange()
  assert.match(nodes.threshold.innerHTML,/70%/)
  nodes.rooms.items[1].onclick()
  assert.equal(nodes.model.disabled,true)
  assert.match(nodes.threshold.innerHTML,/No observations/)
  assert.match(nodes.official.innerHTML,/no trained model/)
})
