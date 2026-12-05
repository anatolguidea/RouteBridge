import test from 'node:test'
import assert from 'node:assert/strict'
import {csv,mappedGrid,structuralSignature,createDraft,routeBridgeOrigin,readyDraft,DRAFT_TTL} from './contract.js'

test('normalizes headings and detects changed columns',()=>{
  assert.equal(structuralSignature([' ID ','Data']),structuralSignature(['id','data']))
  assert.notEqual(structuralSignature(['ID','Data']),structuralSignature(['Adresă','Data']))
})
test('requires an explicit mapping and stable distinct identities',()=>{
  assert.throws(()=>mappedGrid([['1','A']],{source_record_id:0,address:1}))
  const mapping={source_record_id:0,address:1,delivery_date:2}
  assert.throws(()=>mappedGrid([['1','A','2026-12-03'],['1','B','2026-12-03']],mapping))
  assert.equal(mappedGrid([['0001','A','2026-12-03']],mapping).rows[0][0],'0001')
})
test('exports quoted UTF-8 cells and neutralizes formula starters',()=>{
  assert.equal(csv(['text'],[['Șir "a"'],['=date'],['+37300000000']]),'"text"\r\n"Șir ""a"""\r\n"\'=date"\r\n"\'+37300000000"\r\n')
})

test('keeps multiple deliveries for the same order distinct and rejects invalid mappings',()=>{
  const rows=[['001','A','2026-12-03','one'],['001','B','2026-12-03','two']]
  const mapping={source_record_id:0,address:1,delivery_date:2,delivery_key:3}
  assert.equal(mappedGrid(rows,mapping).rows.length,2)
  assert.throws(()=>mappedGrid(rows,{...mapping,address:-1}),/coloană/)
  assert.throws(()=>mappedGrid(rows,{...mapping,address:0}),/diferite/)
  assert.throws(()=>mappedGrid([rows[0],rows[0]],mapping),/unică/)
})

test('bounds the browser handoff to an exact app origin and preserves raw input for validation',()=>{
  assert.throws(()=>routeBridgeOrigin('http://bridge.example'),/HTTPS/)
  assert.throws(()=>routeBridgeOrigin('https://bridge.example/import'),/cale/)
  assert.throws(()=>routeBridgeOrigin('https://name@bridge.example'),/HTTPS/)
  assert.equal(routeBridgeOrigin('http://127.0.0.1:4173/'),'http://127.0.0.1:4173')
  const draft=createDraft('https://bridge.example/','https://crm.example/list',{headers:['phone'],rows:[['+37300000000']]},1_000)
  assert.equal(draft.source,'https://crm.example')
  assert.equal(draft.content,'"phone"\r\n"+37300000000"\r\n')
  assert.equal(readyDraft(draft,1000+DRAFT_TTL-1),draft)
  assert.equal(readyDraft(draft,1000+DRAFT_TTL),null)
})

