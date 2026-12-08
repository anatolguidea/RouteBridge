import assert from 'node:assert/strict'
import {spawn} from 'node:child_process'
import {once} from 'node:events'
import {mkdtemp,rm,writeFile} from 'node:fs/promises'
import {createServer} from 'node:http'
import {tmpdir} from 'node:os'
import {resolve} from 'node:path'

const app=new URL(process.env.RB_TEST_BASE||'http://127.0.0.1:4179')
assert.equal(app.hostname,'127.0.0.1','Run only against a local test deployment')
const executable=process.env.RB_BROWSER_EXECUTABLE
assert(executable,'Set RB_BROWSER_EXECUTABLE to recent Chrome for Testing')
const profile=await mkdtemp(resolve(tmpdir(),'routebridge-extension-'))
const id='000042-'+Date.now()
const frame='<iframe srcdoc="<table><thead><tr><th>ID</th></tr></thead><tbody><tr><td>iframe-source</td></tr></tbody></table>"></iframe>'
const sourceServer=createServer((request,response)=>{
  response.setHeader('Content-Type','text/html;charset=utf-8')
  if(request.url==='/frames-only'){
    response.end('<!doctype html>'+frame)
    return
  }
  if(request.url==='/grid-orders'){
    response.end(`<!doctype html><html><head><style>
      [role=grid]{display:grid;grid-template-columns:repeat(4,minmax(0,1fr))}
      [role=row]:not([hidden]){display:contents}
    </style></head><body>
      <div role="grid" aria-label="Comenzi din grilă">
        <div role="row" aria-rowindex="1" aria-colindex="1">
          <span role="columnheader">ID</span><span role="columnheader">Adresă</span><span role="columnheader">Dată</span>
          <span role="columnheader">Destinatar</span>
        </div>
        ${['a','b'].map((record,index)=>`<div role="row" aria-rowindex="${index===0?21:42}" aria-colindex="1">
          <span role="gridcell">grid-${record}-${id}</span><span role="gridcell">Adresă grilă ${record}</span>
          <span role="gridcell">2070-08-21</span><span role="gridcell">Destinatar ${record}</span>
        </div>`).join('')}
        <div role="row" aria-rowindex="43" hidden>
          <span role="gridcell">grid-hidden</span><span role="gridcell">Nu se importă</span>
          <span role="gridcell">2070-08-21</span><span role="gridcell">Ascuns</span>
        </div>
      </div>${frame}
    </body></html>`)
    return
  }
  response.end(`<!doctype html><html><body>
    <table aria-rowcount="201"><thead><tr aria-rowindex="1"><th>ID</th><th>Adresă</th><th>Dată</th></tr></thead>
      <tbody><tr aria-rowindex="2"><td>${id}</td><td>Adresă sintetică extensie</td><td>2070-08-21</td></tr>
        <tr hidden><td>not-visible</td><td>Nu se importă</td><td>2070-08-21</td></tr></tbody></table>
    <button id="next" type="button">Pagina următoare</button>
    ${frame}
    <script>
      document.querySelector('#next').addEventListener('click',()=>{
        const second=!location.search
        history.replaceState(null,'',second?'?page=2':'/orders')
        const row=document.querySelector('tbody tr')
        row.setAttribute('aria-rowindex',second?'102':'2')
        row.cells[0].textContent=second?'page-two':'${id}'
      })
    </script>
  </body></html>`)
})
sourceServer.listen(0,'127.0.0.1')
await once(sourceServer,'listening')
const origin='http://127.0.0.1:'+sourceServer.address().port
const browser=spawn(executable,['--headless=new','--remote-debugging-pipe','--enable-unsafe-extension-debugging',
  '--no-first-run','--no-default-browser-check','--user-data-dir='+profile,'about:blank'],
  {stdio:['ignore','ignore','ignore','pipe','pipe']})
const write=browser.stdio[3],read=browser.stdio[4]
const pending=new Map()
const pausedRequests=new Map()
let sequence=0,buffer=''
read.setEncoding('utf8')
read.on('data',chunk=>{
  buffer+=chunk
  let boundary
  while((boundary=buffer.indexOf('\x00'))>=0){
    const packet=JSON.parse(buffer.slice(0,boundary))
    buffer=buffer.slice(boundary+1)
    if(packet.method==='Fetch.requestPaused'){
      pausedRequests.get(packet.sessionId)?.push(packet.params.requestId)
      continue
    }
    const reply=pending.get(packet.id)
    if(!reply)continue
    pending.delete(packet.id)
    clearTimeout(reply.timeout)
    if(packet.error)reply.reject(Error(reply.method+' '+packet.error.message))
    else reply.resolve(packet.result)
  }
})
function call(method,params={},sessionId) {
  return new Promise((resolve,reject)=>{
    const id=++sequence
    const timeout=setTimeout(()=>{pending.delete(id);reject(Error(method+' timed out'))},12000)
    pending.set(id,{resolve,reject,method,timeout})
    write.write(JSON.stringify({id,method,params,sessionId})+'\x00')
  })
}
async function evaluation(session,expression) {
  const result=await call('Runtime.evaluate',{expression,returnByValue:true,awaitPromise:true},session)
  if(result.exceptionDetails)throw Error(result.exceptionDetails.exception?.description||result.exceptionDetails.text)
  return result.result.value
}
async function waitFor(attempt,description) {
  for(let index=0;index<90;index++){
    const value=await attempt()
    if(value)return value
    await new Promise(resolve=>setTimeout(resolve,100))
  }
  throw Error('Timed out waiting for '+description)
}
async function byUrl(url,type='page') {
  return waitFor(async()=>{
    const result=await call('Target.getTargets',{filter:[{type}]})
    return result.targetInfos.find(target=>target.url===url)
  },url)
}
const attach=async target=>(await call('Target.attachToTarget',{targetId:target.targetId,flatten:true})).sessionId
const click=(session,text)=>evaluation(session,`Array.from(document.querySelectorAll('button')).find(button=>button.textContent.trim()===${JSON.stringify(text)})?.click()`)

try{
  const version=await call('Browser.getVersion')
  const extension=(await call('Extensions.loadUnpacked',{path:resolve('extension')})).id
  const popupURL='chrome-extension://'+extension+'/popup.html'
  const popupReady='document.readyState==="complete" && !!document.querySelector("#scan")'
  async function popupFor(url) {
    const tab=await byUrl(url,'tab')
    await call('Target.activateTarget',{targetId:tab.targetId})
    await call('Extensions.triggerAction',{id:extension,targetId:tab.targetId})
    const popup=await attach(await byUrl(popupURL))
    await waitFor(()=>evaluation(popup,popupReady),'popup')
    return popup
  }
  const application=app.origin+'/'
  await call('Target.createTarget',{url:application})
  const appPage=await attach(await byUrl(application))
  await waitFor(()=>evaluation(appPage,'[...document.querySelectorAll("button")].some(button=>button.textContent.trim()==="Dispecer")'),'demo login')
  await click(appPage,'Dispecer')
  await waitFor(()=>evaluation(appPage,'!!document.querySelector("a[href=\\"#deliveries\\"]")'),'dispecer')
  const name='browser-'+id.toLowerCase()
  const createSource=()=>evaluation(appPage,`(async()=>{
    const csrf=await (await fetch('/v1/session/csrf')).json()
    const response=await fetch('/v1/connections',{method:'POST',headers:{'Content-Type':'application/json',[csrf.header]:csrf.token},
      body:JSON.stringify({provider:'FILE',name:${JSON.stringify(name)},source_instance_key:${JSON.stringify(name)},source_origin:${JSON.stringify(origin)}})})
    return {status:response.status,data:await response.json()}
  })()`)
  const profileResponse=await createSource()
  assert.equal(profileResponse.status,200)
  assert.equal(profileResponse.data.source_instance_key,name)
  await evaluation(appPage,'document.querySelector(\'a[href="#connections"]\').click()')
  const selectedRow=`Array.from(document.querySelectorAll('tr')).find(row=>row.querySelector('strong')?.textContent===${JSON.stringify(name)})`
  await waitFor(()=>evaluation(appPage,`!!(${selectedRow})`),'configured connection')
  await evaluation(appPage,`(${selectedRow}).querySelector('button').click()`)
  const pairingField=`Array.from(document.querySelectorAll('dialog[open] label')).find(label=>label.textContent.includes('Codul de asociere pentru extensie'))?.querySelector('input')`
  await waitFor(()=>evaluation(appPage,`!!(${pairingField})`),'pairing code in the source profile')
  const pairingCode=await evaluation(appPage,`(()=>{
    const input=${pairingField}
    input.focus()
    return {value:input.value,readOnly:input.readOnly,selected:input.selectionEnd-input.selectionStart}
  })()`)
  assert.deepEqual(pairingCode,{value:profileResponse.data.id,readOnly:true,selected:36})
  await call('Emulation.setDeviceMetricsOverride',{width:320,height:800,deviceScaleFactor:1,mobile:true},appPage)
  assert.equal(await evaluation(appPage,'document.querySelector("dialog[open]").getBoundingClientRect().width<=320'),true)
  await call('Emulation.clearDeviceMetricsOverride',{},appPage)
  await evaluation(appPage,'document.querySelector(\'dialog[open] button[aria-label="Închide"]\').click()')

  const sourceUrl=origin+'/orders'
  await call('Target.createTarget',{url:sourceUrl})
  const sourcePage=await attach(await byUrl(sourceUrl))
  await waitFor(()=>evaluation(sourcePage,'!!document.querySelector("tbody tr")'),'source table rows')
  const capture=await popupFor(sourceUrl)
  async function scan(popup=capture){
    await evaluation(popup,'document.querySelector("#scan").click()')
    await waitFor(()=>evaluation(popup,'!document.querySelector("#mapping").hidden'),'captured source table')
  }
  await scan()
  assert.match(await evaluation(capture,'document.querySelector("#status").textContent'),/Acoperire parțială.*1 rând citit/)
  assert.equal(await evaluation(capture,'document.querySelector("#sample tbody").textContent.includes("iframe-source")'),false)
  const prepare=(popup=capture)=>evaluation(popup,`(()=>{
    document.querySelector('select[name="source_record_id"]').value='0'
    document.querySelector('select[name="address"]').value='1'
    document.querySelector('select[name="delivery_date"]').value='2'
    document.querySelector('#source-connection').value=${JSON.stringify(profileResponse.data.id)}
    document.querySelector('#destination').value=${JSON.stringify(app.origin)}
    document.querySelector('button[value="prepare"]').click()
  })()`)
  await evaluation(sourcePage,'document.querySelector("#next").click()')
  await prepare()
  await waitFor(()=>evaluation(capture,'document.querySelector("#status").textContent.includes("Tabelul s-a schimbat")'),'stale page preview refused')
  await scan()
  assert.match(await evaluation(capture,'document.querySelector("#sample tbody").textContent'),/page-two/)
  await evaluation(sourcePage,'document.querySelector("#next").click()')
  await waitFor(()=>evaluation(sourcePage,`document.querySelector('tbody tr td')?.textContent===${JSON.stringify(id)}&&!location.search`),'original page restored')
  await scan()
  await prepare()
  await waitFor(()=>evaluation(capture,'!document.querySelector("#draft").hidden'),'saved session draft')
  const staged=await evaluation(capture,'chrome.storage.session.get("import-draft").then(values=>values["import-draft"])')

  async function openImport(){
    await evaluation(appPage,'document.querySelector(\'a[href="#deliveries"]\').click()')
    await waitFor(()=>evaluation(appPage,'[...document.querySelectorAll("button")].some(button=>button.textContent.trim()==="Importă livrări")'),'import action')
    await click(appPage,'Importă livrări')
    await waitFor(()=>evaluation(appPage,'!!document.querySelector("dialog[open] [data-routebridge-extension-import]")'),'import dialog')
  }

  async function signOut(){
    const status=await evaluation(appPage,`(async()=>{
      const csrf=await (await fetch('/v1/session/csrf')).json()
      return (await fetch('/v1/session/logout',{method:'POST',headers:{[csrf.header]:csrf.token}})).status
    })()`)
    assert.equal(status,204)
    await call('Page.reload',{},appPage)
    await waitFor(()=>evaluation(appPage,'[...document.querySelectorAll("button")].some(button=>button.textContent.trim()==="Dispecer")'),'signed out')
  }

  if(process.env.RB_SECOND_OWNER&&process.env.RB_SECOND_PASSWORD){
    await signOut()
    const status=await evaluation(appPage,`(async()=>{
      const csrf=await (await fetch('/v1/session/csrf')).json()
      return (await fetch('/v1/session/login',{method:'POST',headers:{[csrf.header]:csrf.token},body:new URLSearchParams({
        username:${JSON.stringify(process.env.RB_SECOND_OWNER)},password:${JSON.stringify(process.env.RB_SECOND_PASSWORD)}
      })})).status
    })()`)
    assert.equal(status,204)
    await call('Page.reload',{},appPage)
    await waitFor(()=>evaluation(appPage,'!!document.querySelector("a[href=\\"#deliveries\\"]")'),'second company')
    const conflictingSource=await createSource()
    assert.equal(conflictingSource.status,200)
    assert.equal(conflictingSource.data.source_instance_key,name)
    assert.notEqual(conflictingSource.data.id,profileResponse.data.id)
    await openImport()
    const rejected=await popupFor(await evaluation(appPage,'location.href'))
    await waitFor(()=>evaluation(rejected,'!document.querySelector("#draft").hidden'),'draft available in second company')
    await evaluation(rejected,'document.querySelector("#send").click()')
    await waitFor(()=>evaluation(rejected,'document.querySelector("#status").textContent.includes("firma curentă")'),'wrong company rejected')
    assert.equal(await evaluation(appPage,'document.querySelector("[data-routebridge-extension-import]").files.length'),0)
    assert.equal(await evaluation(rejected,'document.querySelector("#draft").hidden'),false)
    await signOut()
    await click(appPage,'Dispecer')
    await waitFor(()=>evaluation(appPage,'!!document.querySelector("a[href=\\"#deliveries\\"]")'),'original company')
    console.log('MV3 blocked a second company with the same source key and retained the draft')
  }

  await openImport()
  const handoff=await popupFor(await evaluation(appPage,'location.href'))
  await waitFor(()=>evaluation(handoff,'!document.querySelector("#draft").hidden'),'draft visible in app tab')
  await call('Network.enable',{},appPage)
  await call('Network.emulateNetworkConditions',{offline:true,latency:0,downloadThroughput:0,uploadThroughput:0},appPage)
  await evaluation(handoff,'document.querySelector("#send").click()')
  await waitFor(()=>evaluation(handoff,'document.querySelector("#status").textContent.includes("Nu am putut verifica sursa")'),'unavailable source check')
  assert.equal(await evaluation(appPage,'document.querySelector("[data-routebridge-extension-import]").files.length'),0)
  assert.equal(await evaluation(handoff,'document.querySelector("#draft").hidden'),false)
  await call('Network.emulateNetworkConditions',{offline:false,latency:0,downloadThroughput:-1,uploadThroughput:-1},appPage)

  const importInput='document.querySelector("dialog[open] [data-routebridge-extension-import]")'
  const hasPairingOption=()=>evaluation(appPage,`!!document.querySelector('dialog[open] option[value="${profileResponse.data.id}"]')`)
  async function pauseHandoff(){
    await waitFor(hasPairingOption,'active company import source loaded')
    const queue=[]
    pausedRequests.set(appPage,queue)
    await call('Fetch.enable',{patterns:[{urlPattern:application+'v1/connections'}]},appPage)
    await evaluation(handoff,'document.querySelector("#send").click()')
    return waitFor(()=>queue.shift(),'paused source verification request')
  }
  async function finishPausing(){
    await call('Fetch.disable',{},appPage)
    pausedRequests.delete(appPage)
  }
  const awaitHandoffStatus=phrase=>waitFor(()=>evaluation(handoff,`document.querySelector('#status').textContent.includes(${JSON.stringify(phrase)})`),phrase)
  async function reloadDraft(draft){
    const previous=await evaluation(handoff,'performance.timeOrigin')
    await evaluation(handoff,`chrome.storage.session.set({'import-draft':${JSON.stringify(draft)}})`)
    await call('Page.reload',{},handoff)
    await waitFor(()=>evaluation(handoff,`performance.timeOrigin!==${previous}&&!!document.querySelector('#draft')`)
      .catch(()=>false),'new extension popup document')
  }

  const started=performance.now()
  await pauseHandoff()
  await awaitHandoffStatus('Se verifică sursa în RouteBridge')
  assert.equal(await evaluation(handoff,'document.querySelector("#send").disabled'),true)
  await awaitHandoffStatus('RouteBridge nu a răspuns la timp')
  assert(performance.now()-started>=4500,'The request must stay pending until the verification deadline')
  assert.equal(await evaluation(appPage,`${importInput}.files.length`),0)
  assert.deepEqual(await evaluation(handoff,'chrome.storage.session.get("import-draft").then(values=>values["import-draft"])'),staged)
  assert.equal(await evaluation(handoff,'document.querySelector("#send").disabled'),false)
  assert(await evaluation(handoff,'document.documentElement.scrollWidth<=innerWidth'))
  if(process.env.RB_EXTENSION_HANDOFF_SCREENSHOT){
    const {data}=await call('Page.captureScreenshot',{format:'png'},handoff)
    await writeFile(process.env.RB_EXTENSION_HANDOFF_SCREENSHOT,Buffer.from(data,'base64'))
  }
  await finishPausing()

  const whenSelecting=await pauseHandoff()
  await evaluation(appPage,`(()=>{
    const input=${importInput}
    const transfer=new DataTransfer()
    transfer.items.add(new File(['source_record_id\\nmanual-file\\n'],'manual.csv',{type:'text/csv'}))
    input.files=transfer.files
    input.dispatchEvent(new Event('change',{bubbles:true}))
  })()`)
  await call('Fetch.continueRequest',{requestId:whenSelecting},appPage)
  await awaitHandoffStatus('Dialogul are deja un fișier')
  assert.equal(await evaluation(appPage,`${importInput}.files[0].name`),'manual.csv')
  assert.equal(await evaluation(handoff,'document.querySelector("#draft").hidden'),false)
  await finishPausing()

  await evaluation(appPage,'document.querySelector(\'dialog[open] button[aria-label="Închide"]\').click()')
  await openImport()
  const whenReplacing=await pauseHandoff()
  await evaluation(appPage,'document.querySelector(\'dialog[open] button[aria-label="Închide"]\').click()')
  await openImport()
  await call('Fetch.continueRequest',{requestId:whenReplacing},appPage)
  await awaitHandoffStatus('Deschide „Importă livrări” în firma corectă')
  assert.equal(await evaluation(appPage,`${importInput}.files.length`),0)
  assert.equal(await evaluation(handoff,'document.querySelector("#draft").hidden'),false)
  await finishPausing()

  await evaluation(appPage,`(()=>{
    const input=${importInput}
    const observer=new MutationObserver(()=>{
      observer.disconnect()
      input.removeAttribute('data-routebridge-handoff')
      input.dataset.replacedHandoff='true'
    })
    observer.observe(input,{attributes:true,attributeFilter:['data-routebridge-handoff']})
  })()`)
  const beforeAttaching=await pauseHandoff()
  await call('Fetch.continueRequest',{requestId:beforeAttaching},appPage)
  await awaitHandoffStatus('Deschide „Importă livrări” în firma corectă')
  assert.equal(await evaluation(appPage,`${importInput}.dataset.replacedHandoff`),'true')
  assert.equal(await evaluation(appPage,`${importInput}.files.length`),0)
  assert.equal(await evaluation(handoff,'document.querySelector("#draft").hidden'),false)
  await finishPausing()

  const expires=Date.now()+4000
  await reloadDraft({...staged,expires})
  await waitFor(()=>evaluation(handoff,'document.querySelector("#draft")?.hidden===false'),'briefly valid draft')
  const whenExpiring=await pauseHandoff()
  await new Promise(resolve=>setTimeout(resolve,Math.max(0,expires-Date.now()+50)))
  await call('Fetch.continueRequest',{requestId:whenExpiring},appPage)
  await awaitHandoffStatus('Lotul a expirat')
  assert.equal(await evaluation(appPage,`${importInput}.files.length`),0)
  assert.equal(await evaluation(handoff,'chrome.storage.session.get("import-draft").then(values=>Object.hasOwn(values,"import-draft"))'),false)
  await finishPausing()

  console.log('MV3 retained the lot at timeout, preserved the selected file, rejected a replacement dialog, and cleared a lot that expired in flight')
  await reloadDraft(staged)
  await waitFor(()=>evaluation(handoff,'document.querySelector("#draft")?.hidden===false'),'valid draft restored for import')
  await evaluation(handoff,'document.querySelector("#send").click()')
  await waitFor(()=>evaluation(appPage,'document.querySelector("[data-routebridge-extension-import]").files.length===1'),'handoff file')
  assert.equal(await evaluation(appPage,'document.querySelector("dialog[open] select option:checked").value'),profileResponse.data.id)
  assert.equal(await evaluation(appPage,'document.querySelector("dialog[open] select").disabled'),true)
  async function commitImport(result){
    await click(appPage,'Previzualizează')
    await waitFor(()=>evaluation(appPage,`[...document.querySelectorAll('dialog[open] button')]
      .some(button=>button.textContent.trim()==='Pornește importul'&&!button.disabled)`),'enabled import after preview')
    await click(appPage,'Pornește importul')
    await waitFor(()=>evaluation(appPage,`document.querySelector('dialog[open]')?.textContent.includes(${JSON.stringify(result)})`),'import result '+result)
  }
  const readDeliveries=()=>evaluation(appPage,`fetch('/v1/deliveries?date=2070-08-21&source_id=${profileResponse.data.id}').then(response=>response.json())`)
  await commitImport('Create · 1')
  const rows=await readDeliveries()
  assert.equal(rows.items.filter(item=>item.external_id===id).length,1)
  assert.equal(rows.items.some(item=>item.external_id==='not-visible'),false)
  assert.equal(rows.items.some(item=>item.external_id==='iframe-source'),false)
  assert.equal(await evaluation(handoff,'document.querySelector("#draft").hidden'),true)
  await evaluation(appPage,'document.querySelector(\'dialog[open] button[aria-label="Închide"]\').click()')
  await openImport()
  await reloadDraft(staged)
  await waitFor(()=>evaluation(handoff,'document.querySelector("#draft")?.hidden===false'),'replayed draft')
  await evaluation(handoff,'document.querySelector("#send").click()')
  await waitFor(()=>evaluation(appPage,'document.querySelector("[data-routebridge-extension-import]").files.length===1'),'replayed handoff')
  await commitImport('Neschimbate · 1')
  assert.deepEqual((await readDeliveries()).items.map(row=>row.id),rows.items.map(row=>row.id))
  await reloadDraft({...staged,expires:1})
  await waitFor(()=>evaluation(handoff,'document.querySelector("#status")?.textContent.includes("Lotul a expirat")'),'expired draft cleared on popup load')
  assert.equal(await evaluation(handoff,'chrome.storage.session.get("import-draft").then(values=>Object.hasOwn(values,"import-draft"))'),false)
  console.log(version.product+' installed MV3 popup, pairing at 320 px, activeTab, partial coverage, pagination, interruption recovery, expiry, preview, import and replay passed')

  const gridUrl=origin+'/grid-orders'
  await call('Target.createTarget',{url:gridUrl})
  const gridPage=await attach(await byUrl(gridUrl))
  await waitFor(()=>evaluation(gridPage,'!!document.querySelector(\'[role="grid"] [aria-rowindex="42"]\')'),'source grid rows')
  const gridPopup=await popupFor(gridUrl)
  await scan(gridPopup)
  assert.match(await evaluation(gridPopup,'document.querySelector("#status").textContent'),/Acoperire parțială.*2 rânduri citite/)
  const preview=()=>evaluation(gridPopup,`Array.from(document.querySelectorAll('#sample tbody tr'),row=>row.cells[0].textContent)`)
  assert.deepEqual(await preview(),['grid-a-'+id,'grid-b-'+id])
  await evaluation(gridPage,'document.querySelector(\'[aria-rowindex="21"]\').setAttribute("aria-colindex","2")')
  await prepare(gridPopup)
  await waitFor(()=>evaluation(gridPopup,'document.querySelector("#status").textContent.includes("Tabelul s-a schimbat")'),'stale grid column refused')
  assert.equal(await evaluation(gridPopup,'document.querySelector("#draft").hidden'),true)
  await evaluation(gridPage,`Array.from(document.querySelectorAll('[role="row"]:not([hidden])'),row=>{
    Array.from(row.children,(cell,index)=>cell.setAttribute('aria-colindex',[1,2,4,5][index]))
  })`)
  await scan(gridPopup)
  assert.deepEqual(await preview(),['grid-a-'+id,'grid-b-'+id])
  await evaluation(gridPopup,`(()=>{
    const summary=document.querySelector('#optional-mapping summary')
    summary.click()
    document.querySelector('select[name="contact_name"]').value='3'
    summary.click()
  })()`)
  assert.equal(await evaluation(gridPopup,'document.querySelector("#optional-mapping").open'),false)
  await prepare(gridPopup)
  await waitFor(()=>evaluation(gridPopup,'!document.querySelector("#draft").hidden'),'grid draft')
  await evaluation(appPage,'document.querySelector(\'dialog[open] button[aria-label="Închide"]\').click()')
  await openImport()
  const gridHandoff=await popupFor(await evaluation(appPage,'location.href'))
  await waitFor(()=>evaluation(gridHandoff,'!document.querySelector("#draft").hidden'),'grid draft visible in app tab')
  await evaluation(gridHandoff,'document.querySelector("#send").click()')
  await waitFor(()=>evaluation(appPage,'document.querySelector("[data-routebridge-extension-import]").files.length===1'),'grid handoff file')
  await commitImport('Create · 2')
  const allDeliveries=(await readDeliveries()).items
  assert.deepEqual(allDeliveries.map(row=>row.external_id).sort(),[id,'grid-a-'+id,'grid-b-'+id].sort())
  assert.equal(allDeliveries.find(row=>row.external_id==='grid-b-'+id).contact_name,'Destinatar b')

  const frameUrl=origin+'/frames-only'
  await call('Target.createTarget',{url:frameUrl})
  const framePage=await attach(await byUrl(frameUrl))
  await waitFor(()=>evaluation(framePage,'!!document.querySelector("iframe")'),'source iframe')
  const framePopup=await popupFor(frameUrl)
  await evaluation(framePopup,'document.querySelector("#scan").click()')
  await waitFor(()=>evaluation(framePopup,'document.querySelector("#status").textContent.includes("cadre încorporate")'),'iframe guidance')
  assert.equal(await evaluation(framePopup,'document.querySelector("#mapping").hidden'),true)

  // Chrome's action popup does not support CDP viewport overrides. Open the same
  // installed page in a background tab and leave the authorized grid tab active.
  await call('Target.activateTarget',{targetId:(await byUrl(gridUrl,'tab')).targetId})
  const layoutPage=await attach(await call('Target.createTarget',{url:popupURL,background:true}))
  await call('Emulation.setDeviceMetricsOverride',{width:320,height:800,deviceScaleFactor:1,mobile:false},layoutPage)
  await waitFor(()=>evaluation(layoutPage,popupReady),'popup layout page')
  await scan(layoutPage)
  const restored=await evaluation(layoutPage,`({
    open:document.querySelector('#optional-mapping').open,
    value:document.querySelector('select[name="contact_name"]').value
  })`)
  assert.deepEqual(restored,{open:true,value:'3'},'The saved optional mapping is expanded')
  await evaluation(layoutPage,'document.querySelector("#optional-mapping summary").click()')
  await evaluation(layoutPage,'document.fonts.ready.then(()=>true)')
  const layout=await evaluation(layoutPage,`(()=>{
    const prepare=document.querySelector('button[value="prepare"]')
    const bounds=prepare.getBoundingClientRect()
    const hit=document.elementFromPoint(bounds.x+bounds.width/2,bounds.y+bounds.height/2)
    return {
      viewportWidth:innerWidth,
      viewportHeight:innerHeight,
      documentWidth:document.documentElement.scrollWidth,
      summaryHeight:document.querySelector('#optional-mapping summary').getBoundingClientRect().height,
      prepareBottom:bounds.bottom,
      prepareReachable:prepare.contains(hit)
    }
  })()`)
  assert.equal(layout.viewportWidth,320)
  assert(layout.documentWidth<=layout.viewportWidth,`The popup exceeds the viewport width (${layout.documentWidth}px)`)
  assert(layout.summaryHeight>=44,`The optional mapping touch target is ${layout.summaryHeight}px high`)
  assert(layout.prepareBottom<=layout.viewportHeight,`The prepare button ends at ${layout.prepareBottom}px in a ${layout.viewportHeight}px viewport`)
  assert.equal(layout.prepareReachable,true,'The prepare button is reachable without scrolling')
  if(process.env.RB_EXTENSION_SCREENSHOT){
    const {data}=await call('Page.captureScreenshot',{format:'png'},layoutPage)
    await writeFile(process.env.RB_EXTENSION_SCREENSHOT,Buffer.from(data,'base64'))
  }
  console.log('MV3 grid, partial rows, changed columns, two imported records, iframe guidance and popup layout at 320 px passed')
}finally{
  if(browser.exitCode===null&&browser.signalCode===null){
    const exited=once(browser,'exit')
    browser.kill()
    await exited
  }
  sourceServer.close()
  await rm(profile,{recursive:true,force:true})
}
