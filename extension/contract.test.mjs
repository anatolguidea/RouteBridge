import test from 'node:test'
import assert from 'node:assert/strict'
import {csv,mappedGrid,structuralSignature} from './contract.js'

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

