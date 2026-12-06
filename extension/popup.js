import {csv,fields,structuralSignature,mappedGrid,createDraft,readyDraft,DRAFT_KEY} from './contract.js'

const scan=document.querySelector('#scan')
const status=document.querySelector('#status')
const selector=document.querySelector('#tables')
const tableField=document.querySelector('#table-field')
const form=document.querySelector('#mapping')
const fieldsHost=document.querySelector('#fields')
const sample=document.querySelector('#sample')
const warning=document.querySelector('#warning')
const ack=document.querySelector('#ack')
const ackField=document.querySelector('#ack-field')
const destination=document.querySelector('#destination')
const draftPanel=document.querySelector('#draft')
const draftSummary=document.querySelector('#draft-summary')
const send=document.querySelector('#send')
const open=document.querySelector('#open')
const discard=document.querySelector('#discard')
let items=[],site='',sourceTab=null,selection=null,draft=null

function captureTables() {
  function shown(element) {
    return element.checkVisibility?element.checkVisibility({checkVisibilityCSS:true,checkOpacity:true}):element.getClientRects().length>0
  }
  const tables=[...document.querySelectorAll('table')].filter(shown).slice(0,12)
  const results=[]
  let remaining=2_000_000
  for(const [index,table] of tables.entries()){
    const headline=table.tHead?.rows
    if (!headline || headline.length!==1)continue
    const heading=[...headline[0].cells].filter(shown)
    if (!heading.length || heading.length>75 || heading.some(cell=>cell.colSpan!==1||cell.rowSpan!==1))continue
    const headers=heading.map(cell=>cell.innerText.trim())
    if(headers.some(h=>!h||h.length>150))continue
    const allRows=[...table.tBodies].flatMap(body=>[...body.rows]).filter(shown)
    const rows=[]
    let invalid=false
    for(const row of allRows.slice(0,1000)){
      const cells=[...row.cells].filter(shown)
      if(cells.length!==headers.length||cells.some(cell=>cell.colSpan!==1||cell.rowSpan!==1)){invalid=true;break}
      const values=cells.map(cell=>cell.innerText.trim())
      if(values.some(value=>value.length>2000)){invalid=true;break}
      const size=values.reduce((total,value)=>total+value.length+1,0)
      if(size>remaining)break
      remaining-=size
      rows.push(values)
    }
    if(!invalid&&rows.length)results.push({index,headers,rows,limited:rows.length<allRows.length,title:table.caption?.innerText.trim().slice(0,60)||''})
  }
  return results
}
function option(title,value) {
  const element=document.createElement('option')
  element.value=String(value);element.textContent=title
  return element
}
function readMapping(){
  return Object.fromEntries([...fieldsHost.querySelectorAll('select')].filter(select=>select.value!=='')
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
  const key='mapping:'+site+':'+item.index
  let remembered
  try {
    remembered=(await chrome.storage.local.get(key))[key]
  }catch(error){
    if(selection===request)status.textContent=error.message
    return
  }
  if(selection!==request)return
  const signature=structuralSignature(item.headers)
  const changed=!!remembered&&remembered.signature!==signature
  warning.hidden=ackField.hidden=!changed
  ack.checked=false
  fieldsHost.replaceChildren()
  for (const [key,title,required] of fields) {
    const container=document.createElement('label')
    container.textContent=title
    const select=document.createElement('select')
    select.name=key;select.required=required
    select.append(option('Selectează', ''))
    item.headers.forEach((name,index)=>select.append(option(name,index)))
    const previous=remembered?.mapping?.[key]
    if(!changed&&Number.isInteger(previous)&&previous<item.headers.length)select.value=String(previous)
    container.append(select);fieldsHost.append(container)
  }
  drawSample(item)
  selection={item,key,signature,changed}
  form.hidden=false
  const coverage=item.limited?'Acoperire parțială':'Acoperire totală necunoscută'
  const count=item.rows.length
  const rows=count===1?'1 rând citit':`${count} rânduri citite`
  status.textContent=`${coverage} · ${rows} din pagina afișată.`
}
scan.addEventListener('click',async()=>{
  scan.disabled=true
  selection=null
  items=[]
  form.hidden=tableField.hidden=true
  status.textContent='Se citesc tabelele vizibile…'
  try {
    const [tab]=await chrome.tabs.query({active:true,currentWindow:true})
    const url=new URL(tab.url||'')
    if(!['http:','https:'].includes(url.protocol)||tab.id===undefined)throw new Error('Deschide pagina cu lista de comenzi.')
    site=url.origin+url.pathname
    sourceTab=tab.id
    const [response]=await chrome.scripting.executeScript({target:{tabId:tab.id},func:captureTables})
    items=response.result||[]
    if(!items.length)throw new Error('Nu am găsit tabele cu antet și rânduri vizibile.')
    selector.replaceChildren(...items.map((item,index)=>option(item.title||'Tabel '+(item.index+1),index)))
    tableField.hidden=false
    await choose()
  }catch(error){status.textContent=error.message}finally{scan.disabled=false}
})
selector.addEventListener('change',()=>void choose())

async function showDraft() {
  const stored=(await chrome.storage.session.get(DRAFT_KEY))[DRAFT_KEY]
  draft=readyDraft(stored)
  if(stored&&!draft)await chrome.storage.session.remove(DRAFT_KEY)
  draftPanel.hidden=!draft
  if(draft)draftSummary.textContent=`${draft.count} ${draft.count===1?'rând pregătit':'rânduri pregătite'} pentru ${draft.origin}.`
}

function attachToImport(origin,source,content) {
  if(location.origin!==origin)return false
  const input=document.querySelector('dialog[open] input[type="file"][data-routebridge-extension-import]:not(:disabled)')
  if(!input)return false
  const data=new DataTransfer()
  data.items.add(new File([content],'routebridge-extensie.csv',{type:'text/csv'}))
  input.files=data.files
  input.dataset.extensionSource=source
  input.dispatchEvent(new Event('change',{bubbles:true}))
  return true
}

showDraft().catch(error=>{status.textContent=error.message})
chrome.storage.local.get('routebridge-origin').then(values=>{
  if(!destination.value)destination.value=values['routebridge-origin']||''
}).catch(error=>{status.textContent=error.message})

open.addEventListener('click',async()=>{
  try {
    if(!readyDraft(draft)){await showDraft();throw new Error('Lotul a expirat. Pregătește-l din nou.')}
    await chrome.tabs.create({url:draft.origin})
  }catch(error){status.textContent=error.message}
})

discard.addEventListener('click',async()=>{
  try {
    await chrome.storage.session.remove(DRAFT_KEY)
    await showDraft()
    status.textContent='Lotul pregătit a fost eliminat.'
  }catch(error){status.textContent=error.message}
})

send.addEventListener('click',async()=>{
  send.disabled=discard.disabled=true
  try {
    const staged=readyDraft(draft)
    if(!staged){await showDraft();throw new Error('Lotul a expirat. Pregătește-l din nou.')}
    const [tab]=await chrome.tabs.query({active:true,currentWindow:true})
    if(tab?.id===undefined||!tab.url||new URL(tab.url).origin!==staged.origin)
      throw new Error('Deschide instalația RouteBridge indicată pentru acest lot.')
    const [response]=await chrome.scripting.executeScript({target:{tabId:tab.id},func:attachToImport,args:[staged.origin,staged.source,staged.content]})
    if(!response?.result)throw new Error('Autentifică-te în firma corectă și deschide „Importă livrări”.')
    await chrome.storage.session.remove(DRAFT_KEY)
    await showDraft()
    status.textContent='Lotul este în fila RouteBridge. Previzualizează și confirmă importul acolo.'
  }catch(error){status.textContent=error.message}finally{send.disabled=discard.disabled=false}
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
    const current=snapshot?.result?.find(table=>table.index===item.index)
    if(!current||structuralSignature(current.headers)!==signature||current.limited!==item.limited||
        JSON.stringify(current.rows)!==JSON.stringify(item.rows)){
      form.hidden=true
      throw new Error('Tabelul s-a schimbat după previzualizare. Citește-l din nou înainte de import.')
    }
    if(event.submitter?.value==='prepare'){
      const next=createDraft(destination.value,site,converted)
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
    status.textContent='CSV descărcat. Încarcă-l în RouteBridge pentru raportul pe rânduri.'
  }catch(error){status.textContent=error.message}finally{
    scan.disabled=selector.disabled=false
    for(const button of buttons)button.disabled=false
  }
})
