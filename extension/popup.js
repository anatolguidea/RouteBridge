import {csv,fields,structuralSignature,mappedGrid} from './contract.js'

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
let items=[],site='',selection=null

function captureTables() {
  function shown(element) {
    return element.checkVisibility?element.checkVisibility({checkVisibilityCSS:true,checkOpacity:true}):element.getClientRects().length>0
  }
  const tables=[...document.querySelectorAll('table')].filter(shown).slice(0,12)
  const results=[]
  for(const [index,table] of tables.entries()){
    const headline=table.tHead?.rows
    if (!headline || headline.length!==1)continue
    const heading=[...headline[0].cells].filter(shown)
    if (!heading.length || heading.length>75 || heading.some(cell=>cell.colSpan!==1||cell.rowSpan!==1))continue
    const headers=heading.map(cell=>cell.innerText.trim().slice(0,150))
    if(headers.some(h=>!h))continue
    const allRows=[...table.tBodies].flatMap(body=>[...body.rows]).filter(shown)
    const rows=[]
    let invalid=false
    for(const row of allRows.slice(0,1000)){
      const cells=[...row.cells].filter(shown)
      if(cells.length!==headers.length||cells.some(cell=>cell.colSpan!==1||cell.rowSpan!==1)){invalid=true;break}
      rows.push(cells.map(cell=>cell.innerText.trim().slice(0,500)))
    }
    if(!invalid&&rows.length)results.push({index,headers,rows,limited:allRows.length>1000,title:table.caption?.innerText.trim().slice(0,60)||''})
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
  const coverage=item.limited?'PARTIAL':'UNKNOWN_COVERAGE'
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
    const [response]=await chrome.scripting.executeScript({target:{tabId:tab.id},func:captureTables})
    items=response.result||[]
    if(!items.length)throw new Error('Nu am găsit tabele cu antet și rânduri vizibile.')
    selector.replaceChildren(...items.map((item,index)=>option(item.title||'Tabel '+(item.index+1),index)))
    tableField.hidden=false
    await choose()
  }catch(error){status.textContent=error.message}finally{scan.disabled=false}
})
selector.addEventListener('change',()=>void choose())
form.addEventListener('submit',async event=>{
  event.preventDefault()
  if(form.hidden||selection?.item!==items[Number(selector.value)])return
  const {item,key,signature,changed}=selection
  try {
    if(changed&&!ack.checked)throw new Error('Confirmă maparea modificată.')
    const mapping=readMapping()
    const converted=mappedGrid(item.rows,mapping)
    await chrome.storage.local.set({[key]:{signature,mapping}})
    const url=URL.createObjectURL(new Blob([csv(converted.headers,converted.rows)],{type:'text/csv;charset=utf-8'}))
    const link=document.createElement('a')
    link.href=url;link.download='routebridge-import.csv'
    link.click()
    setTimeout(()=>URL.revokeObjectURL(url),1000)
    status.textContent='CSV descărcat. Încarcă-l în RouteBridge pentru raportul pe rânduri.'
  }catch(error){status.textContent=error.message}
})
