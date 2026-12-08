import {csv,fields,structuralSignature,mappedGrid,createDraft,readyDraft,DRAFT_KEY} from './contract.js'
import {locale,t,localizeMarkup} from './messages.js'

localizeMarkup()

const scan=document.querySelector('#scan')
const status=document.querySelector('#status')
const selector=document.querySelector('#tables')
const tableField=document.querySelector('#table-field')
const form=document.querySelector('#mapping')
const fieldsHost=document.querySelector('#fields')
const optionalMapping=document.querySelector('#optional-mapping')
const optionalFields=document.querySelector('#optional-fields')
const sample=document.querySelector('#sample')
const warning=document.querySelector('#warning')
const ack=document.querySelector('#ack')
const ackField=document.querySelector('#ack-field')
const destination=document.querySelector('#destination')
const sourceConnection=document.querySelector('#source-connection')
const draftPanel=document.querySelector('#draft')
const draftSummary=document.querySelector('#draft-summary')
const send=document.querySelector('#send')
const open=document.querySelector('#open')
const discard=document.querySelector('#discard')
let items=[],site='',sourceTab=null,selection=null,draft=null

function captureTables() {
  const gridSelector='[role="grid"], [role="table"], [role="treegrid"]'
  const cellSelector='[role="gridcell"], [role="cell"], [role="rowheader"], [role="columnheader"]'
  function shown(element) {
    return element.checkVisibility?element.checkVisibility({checkVisibilityCSS:true,checkOpacity:true}):element.getClientRects().length>0
  }
  function position(element,name) {
    const value=element.getAttribute(name)
    if(value===null)return null
    const number=Number(value)
    return /^[1-9]\d*$/.test(value)&&Number.isSafeInteger(number)?number:NaN
  }
  function readColumns(row,cells) {
    const start=position(row,'aria-colindex')??1
    const specified=cells.map(cell=>position(cell,'aria-colindex'))
    const columns=specified.every(index=>index===null)?cells.map((_,index)=>start+index):specified
    if(columns.some((index,i)=>!Number.isSafeInteger(index)||(i>0&&index<=columns[i-1]))||cells.some(cell=>
      (cell.colSpan??1)!==1||(cell.rowSpan??1)!==1||Number(cell.getAttribute('aria-colspan')??1)!==1||
      Number(cell.getAttribute('aria-rowspan')??1)!==1||cell.querySelector('table, '+gridSelector)))return []
    return cells.flatMap((cell,index)=>shown(cell)?[{cell,column:columns[index]}]:[])
  }
  const gridCells=row=>[...row.querySelectorAll(cellSelector)].filter(cell=>cell.closest('[role="row"]')===row)
  const tables=[...document.querySelectorAll('table')].filter(shown).slice(0,12)
  const grids=[...document.querySelectorAll(gridSelector)].filter(element=>element.tagName!=='TABLE'&&shown(element)).slice(0,12)
  const candidates=[...tables.map((element,index)=>({element,index,native:true})),
    ...grids.map((element,index)=>({element,index,native:false}))]
  const results=[]
  let remaining=2_000_000
  for(const {element,index,native} of candidates){
    const cells=native?row=>[...row.cells]:gridCells
    const gridRows=native?[]:[...element.querySelectorAll('[role="row"]')]
      .filter(row=>row.closest('table, '+gridSelector)===element&&(shown(row)||gridCells(row).some(shown)))
    const headings=native?[...(element.tHead?.rows??[])]:gridRows.filter(row=>cells(row).some(cell=>cell.getAttribute('role')==='columnheader'))
    if(headings.length!==1)continue
    const head=headings[0]
    const heading=readColumns(head,cells(head))
    if(!heading.length||heading.length>75||(!native&&heading.some(({cell})=>cell.getAttribute('role')!=='columnheader')))continue
    const columns=heading.map(({column})=>column)
    const headers=heading.map(({cell})=>cell.innerText.trim())
    if(headers.some(h=>!h||h.length>150))continue
    const allRows=native?[...element.tBodies].flatMap(body=>[...body.rows]).filter(shown):gridRows.filter(row=>row!==head)
    const declaredRows=Number(element.getAttribute('aria-rowcount'))
    const declaredColumns=Number(element.getAttribute('aria-colcount'))
    const partial=declaredRows===-1||declaredRows>allRows.length+1||declaredColumns===-1||declaredColumns>headers.length||
      columns.some((column,i)=>column>i+1)
    const rows=[]
    const rowPositions=[]
    let invalid=false
    for(const row of allRows.slice(0,1000)){
      const rowCells=readColumns(row,cells(row))
      if(rowCells.length!==headers.length||rowCells.some(({column},i)=>column!==columns[i])){invalid=true;break}
      const values=rowCells.map(({cell})=>cell.innerText.trim())
      if(values.some(value=>value.length>2000)){invalid=true;break}
      const size=values.reduce((total,value)=>total+value.length+1,0)
      if(size>remaining)break
      remaining-=size
      rows.push(values)
      rowPositions.push(position(row,'aria-rowindex'))
    }
    if(!invalid&&rows.length)results.push({index,native,headers,columns,rows,rowPositions,
      limited:partial||rows.length<allRows.length||rowPositions.some((row,i)=>row!==null&&row!==i+2),
      title:(native?element.caption?.innerText:element.getAttribute('aria-label'))?.trim().slice(0,60)||''})
  }
  return {items:results,hasFrames:[...document.querySelectorAll('iframe')].some(shown)}
}

function selectionSignature(item) {
  const headers=structuralSignature(item.headers)
  return item.native&&item.columns.every((column,i)=>column===i+1)?headers:JSON.stringify([headers,item.columns])
}
function option(title,value) {
  const element=document.createElement('option')
  element.value=String(value);element.textContent=title
  return element
}
function readMapping(){
  return Object.fromEntries([...form.querySelectorAll('select')].filter(select=>select.value!=='')
    .map(select=>[select.name,Number(select.value)]))
}
function drawSample(tableData){
  sample.replaceChildren()
  const table=document.createElement('table')
  const header=table.createTHead().insertRow()
  const body=table.createTBody()
  for(const key of tableData.headers){
    const cell=document.createElement('th')
    cell.scope='col'
    cell.textContent=key
    header.append(cell)
  }
  for(const row of tableData.rows.slice(0,5)){
    const record=body.insertRow()
    for(const cell of row)record.insertCell().textContent=cell
  }
  sample.append(table)
}
async function choose() {
  form.hidden=true
  const item=items[Number(selector.value)]
  if(!item)return
  const request={item}
  selection=request
  const key='mapping:'+site+':'+(item.native?'':'grid:')+item.index
  let remembered
  try {
    remembered=(await chrome.storage.local.get(key))[key]
  }catch(error){
    if(selection===request)status.textContent=t(error.message)
    return
  }
  if(selection!==request)return
  const signature=selectionSignature(item)
  const changed=!!remembered&&remembered.signature!==signature
  warning.hidden=ackField.hidden=!changed
  ack.checked=false
  fieldsHost.replaceChildren()
  optionalFields.replaceChildren()
  optionalMapping.open=false
  for (const [key,title,required] of fields) {
    const container=document.createElement('label')
    container.textContent=t(title)
    const select=document.createElement('select')
    select.name=key;select.required=required
    select.append(option(t('Selectează'), ''))
    item.headers.forEach((name,index)=>select.append(option(name,index)))
    const previous=remembered?.mapping?.[key]
    if(!changed&&Number.isInteger(previous)&&previous<item.headers.length){
      select.value=String(previous)
      if(!required&&select.value!=='')optionalMapping.open=true
    }
    container.append(select)
    const group=required?fieldsHost:optionalFields
    group.append(container)
  }
  drawSample(item)
  selection={item,key,signature,changed}
  form.hidden=false
  const coverage=item.limited?'Acoperire parțială':'Acoperire totală necunoscută'
  const count=item.rows.length
  const rows=count===1?'1 rând citit':`${count} rânduri citite`
  status.textContent=locale==='ru'?`${t(coverage)} · ${count} строк на открытой странице.`:`${coverage} · ${rows} din pagina afișată.`
}
scan.addEventListener('click',async()=>{
  scan.disabled=true
  selection=null
  items=[]
  form.hidden=tableField.hidden=true
  status.textContent=t('Se citesc tabelele vizibile…')
  try {
    const [tab]=await chrome.tabs.query({active:true,currentWindow:true})
    const url=new URL(tab.url||'')
    if(!['http:','https:'].includes(url.protocol)||tab.id===undefined)throw new Error('Deschide pagina cu lista de comenzi.')
    site=url.origin+url.pathname
    sourceTab=tab.id
    const [response]=await chrome.scripting.executeScript({target:{tabId:tab.id},func:captureTables})
    items=response?.result?.items||[]
    if(!items.length)throw new Error(response?.result?.hasFrames?
      'Pagina conține cadre încorporate. Deschide lista direct sau folosește exportul CRM.':
      'Nu am găsit tabele sau grile cu antet și rânduri aliniate.')
    selector.replaceChildren(...items.map((item,index)=>option(item.title||t(item.native?'Tabel':'Grilă')+' '+(item.index+1),index)))
    tableField.hidden=false
    await choose()
  }catch(error){status.textContent=t(error.message)}finally{scan.disabled=false}
})
selector.addEventListener('change',()=>void choose())

async function showDraft() {
  const stored=(await chrome.storage.session.get(DRAFT_KEY))[DRAFT_KEY]
  draft=readyDraft(stored)
  if(stored&&!draft){
    await chrome.storage.session.remove(DRAFT_KEY)
    status.textContent=t(stored.sourceConnection?'Lotul a expirat. Pregătește-l din nou.':
      'Pregătește lotul din nou folosind codul de asociere al sursei.')
  }
  draftPanel.hidden=!draft
  if(draft)draftSummary.textContent=locale==='ru'?
    `${draft.count} строк из ${draft.source} для ${draft.origin}.`:`${draft.count} ${draft.count===1?'rând pregătit':'rânduri pregătite'} din ${draft.source} pentru ${draft.origin}.`
}

async function verifyImportTarget(origin,source,connection,handoff) {
  if(location.origin!==origin)return 'missing'
  const selector='dialog[open] input[type="file"][data-routebridge-extension-import="scoped"]:not(:disabled)'
  const input=document.querySelector(selector)
  if(!input)return 'missing'
  if(input.files.length)return 'occupied'
  const signal=AbortSignal.timeout(5000)
  try {
    const response=await fetch('/v1/connections',{cache:'no-store',signal})
    if(response.status===401||response.status===403)return 'wrong-source'
    if(!response.ok)return 'unavailable'
    const {items}=await response.json()
    if(!items.some(item=>item.id===connection&&item.provider==='FILE'&&item.status==='READY'&&item.source_origin===source))
      return 'wrong-source'
    if(document.querySelector(selector)!==input)return 'missing'
    if(input.files.length)return 'occupied'
    // The next injection must use this picker even if the dialog reopens in the same document.
    input.dataset.routebridgeHandoff=handoff
    return 'ready'
  }catch{return signal.aborted?'timeout':'unavailable'}
}

function attachToImport(origin,source,content,connection,handoff,expires) {
  if(Date.now()>=expires)return 'expired'
  if(location.origin!==origin)return 'missing'
  const input=document.querySelector('dialog[open] input[type="file"][data-routebridge-extension-import="scoped"]:not(:disabled)')
  if(!input||input.dataset.routebridgeHandoff!==handoff)return 'missing'
  delete input.dataset.routebridgeHandoff
  if(input.files.length)return 'occupied'
  const data=new DataTransfer()
  data.items.add(new File([content],'routebridge-extensie.csv',{type:'text/csv'}))
  input.files=data.files
  input.dataset.extensionSource=source
  input.dataset.extensionConnection=connection
  input.dispatchEvent(new Event('change',{bubbles:true}))
  return 'attached'
}

const handoffErrors={
  missing:'Deschide „Importă livrări” în firma corectă și încearcă din nou.',
  occupied:'Dialogul are deja un fișier. Deschide un import nou pentru lotul din extensie.',
  expired:'Lotul a expirat. Pregătește-l din nou.',
  timeout:'RouteBridge nu a răspuns la timp. Lotul rămâne pregătit. Încearcă din nou.',
  unavailable:'Nu am putut verifica sursa. Încearcă din nou.',
  'wrong-source':'Sursa asociată nu este activă în firma curentă. Alege firma corectă sau verifică sursa în Conexiuni.',
}

showDraft().catch(error=>{status.textContent=t(error.message)})
chrome.storage.local.get('routebridge-origin').then(values=>{
  if(!destination.value)destination.value=values['routebridge-origin']||''
}).catch(error=>{status.textContent=t(error.message)})

open.addEventListener('click',async()=>{
  try {
    if(!readyDraft(draft)){await showDraft();throw new Error('Lotul a expirat. Pregătește-l din nou.')}
    await chrome.tabs.create({url:draft.origin})
  }catch(error){status.textContent=t(error.message)}
})

discard.addEventListener('click',async()=>{
  try {
    await chrome.storage.session.remove(DRAFT_KEY)
    await showDraft()
    status.textContent=t('Lotul pregătit a fost eliminat.')
  }catch(error){status.textContent=t(error.message)}
})

send.addEventListener('click',async()=>{
  send.disabled=discard.disabled=true
  try {
    const staged=readyDraft(draft)
    if(!staged){await showDraft();throw new Error(handoffErrors.expired)}
    const [tab]=await chrome.tabs.query({active:true,currentWindow:true})
    if(tab?.id===undefined||!tab.url||new URL(tab.url).origin!==staged.origin)
      throw new Error('Deschide instalația RouteBridge indicată pentru acest lot.')
    const handoff=crypto.randomUUID()
    status.textContent=t('Se verifică sursa în RouteBridge…')
    const [target]=await chrome.scripting.executeScript({target:{tabId:tab.id},func:verifyImportTarget,
      args:[staged.origin,staged.source,staged.sourceConnection,handoff]})
    if(!readyDraft(staged)){await showDraft();throw new Error(handoffErrors.expired)}
    if(target?.result!=='ready'||!target.documentId)throw new Error(handoffErrors[target?.result]||handoffErrors.missing)
    const [response]=await chrome.scripting.executeScript({target:{tabId:tab.id,documentIds:[target.documentId]},func:attachToImport,
      args:[staged.origin,staged.source,staged.content,staged.sourceConnection,handoff,staged.expires]})
    if(response?.result==='expired')await showDraft()
    if(response?.result!=='attached')throw new Error(handoffErrors[response?.result]||handoffErrors.missing)
    await chrome.storage.session.remove(DRAFT_KEY)
    await showDraft()
    status.textContent=t('Lotul este în fila RouteBridge. Previzualizează și confirmă importul acolo.')
  }catch(error){status.textContent=t(error.message)}finally{send.disabled=discard.disabled=false}
})

form.addEventListener('submit',async event=>{
  event.preventDefault()
  if(form.hidden||selection?.item!==items[Number(selector.value)])return
  const {item,key,signature,changed}=selection
  const buttons=[...form.querySelectorAll('button[type="submit"]')]
  for(const button of buttons)button.disabled=true
  scan.disabled=selector.disabled=true
  try {
    if(changed&&!ack.checked)throw new Error('Confirmă maparea modificată.')
    const mapping=readMapping()
    const converted=mappedGrid(item.rows,mapping)
    const [active]=await chrome.tabs.query({active:true,currentWindow:true})
    const currentUrl=new URL(active?.url||'about:blank')
    if(active?.id!==sourceTab||currentUrl.origin+currentUrl.pathname!==site)
      throw new Error('Pagina sursă s-a schimbat. Citește tabelul din nou.')
    const [snapshot]=await chrome.scripting.executeScript({target:{tabId:sourceTab},func:captureTables})
    const current=snapshot?.result?.items?.find(table=>table.index===item.index&&table.native===item.native)
    if(!current||selectionSignature(current)!==signature||current.limited!==item.limited||
        JSON.stringify(current.columns)!==JSON.stringify(item.columns)||
        JSON.stringify(current.rowPositions)!==JSON.stringify(item.rowPositions)||JSON.stringify(current.rows)!==JSON.stringify(item.rows)){
      form.hidden=true
      throw new Error('Tabelul s-a schimbat după previzualizare. Citește-l din nou înainte de import.')
    }
    if(event.submitter?.value==='prepare'){
      const next=createDraft(destination.value,site,converted,sourceConnection.value)
      if(readyDraft(draft))throw new Error('Trimite sau elimină lotul pregătit înainte de a crea altul.')
      await chrome.storage.local.set({[key]:{signature,mapping},'routebridge-origin':next.origin})
      await chrome.storage.session.set({[DRAFT_KEY]:next})
      await showDraft()
      form.hidden=tableField.hidden=true
      status.textContent=''
      send.focus()
      return
    }
    await chrome.storage.local.set({[key]:{signature,mapping}})
    const url=URL.createObjectURL(new Blob([csv(converted.headers,converted.rows)],{type:'text/csv;charset=utf-8'}))
    const link=document.createElement('a')
    link.href=url;link.download='routebridge-import.csv'
    link.click()
    setTimeout(()=>URL.revokeObjectURL(url),1000)
    status.textContent=t('CSV descărcat. Încarcă-l în RouteBridge pentru raportul pe rânduri.')
  }catch(error){status.textContent=t(error.message)}finally{
    scan.disabled=selector.disabled=false
    for(const button of buttons)button.disabled=false
  }
})
