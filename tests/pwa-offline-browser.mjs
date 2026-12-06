import assert from 'node:assert/strict'
import {randomUUID} from 'node:crypto'
import {mkdtemp,rmdir,unlink,writeFile} from 'node:fs/promises'
import {createServer,request as forwardRequest} from 'node:http'
import {tmpdir} from 'node:os'
import {join} from 'node:path'

const {chromium,webkit,devices,request}=await import(process.env.RB_PLAYWRIGHT_MODULE||'playwright')
const baseURL=process.env.RB_TEST_BASE
if(!baseURL)throw Error('Set RB_TEST_BASE to an isolated RouteBridge demo with the web build')
const upstream=new URL(baseURL)
if(upstream.protocol!=='http:'||!['127.0.0.1','localhost'].includes(upstream.hostname))
  throw Error('Use a loopback HTTP demo for this synthetic browser test')
const engine=process.argv[2]||'webkit'
const browserType={chromium,webkit}[engine]
if(!browserType)throw Error('Select webkit or chromium')
const png=Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aYrkAAAAASUVORK5CYII=','base64')

async function call(client,path,options={},status=200){
  const headers={...options.headers}
  if(options.method==='POST'){
    const response=await client.get('/v1/session/csrf')
    assert.equal(response.status(),200)
    const {header,token}=await response.json()
    headers[header]=token
  }
  const result=await client.fetch(path,{...options,headers})
  assert.equal(result.status(),status,`${options.method||'GET'} ${path}`)
  return status===204?null:result.json()
}

async function job(client,accepted){
  for(let attempt=0;attempt<100;attempt++){
    const result=await call(client,accepted.status_url)
    if(result.state==='DONE')return result
    assert(!['FAILED','CANCELLED','STALE'].includes(result.state),result.error_code)
    await new Promise(resolve=>setTimeout(resolve,250))
  }
  throw Error('The demo job did not finish')
}

async function fixture(operator){
  const id=randomUUID()
  const day=new Date(Date.UTC(2050,0,1)+Number.parseInt(id.slice(0,8),16)%3650*86400000).toISOString().slice(0,10)
  const {api_key}=await call(operator,'/v1/connections',{method:'POST',data:{provider:'API',name:'PWA QA '+id}})
  const response=await operator.post('/v1/import-batches',{
    headers:{Authorization:`Bearer ${api_key}`,'Idempotency-Key':randomUUID()},
    data:{schema_version:'1.0',items:[{source_record_id:id,delivery_key:'main',source_revision:1,
      source_updated_at:new Date().toISOString(),operation:'upsert',mode:'full_snapshot',delivery_date:day,
      source_status:'ready_for_delivery',address:{raw_text:'Oprire sintetică',country_code:'MD'},weight_grams:5000,
      cod:{amount_minor:35000,currency:'MDL'}}]}
  })
  assert.equal(response.status(),202)
  const imported=await job(operator,await response.json())
  const delivery=imported.result.items[0].delivery_id
  assert(delivery)
  await call(operator,`/v1/deliveries/${delivery}/address-confirmations`,{
    method:'POST',data:{lat:47.0225,lon:28.8379},headers:{'If-Match':'1'}
  })
  const fleet=await call(operator,`/v1/fleet?date=${day}`)
  const driver=fleet.drivers.find(item=>item.name==='Mihai Rusu')
  const {id:shift}=await call(operator,'/v1/fleet/shifts',{method:'POST',data:{shift_date:day,driver_id:driver.id,
    vehicle_id:fleet.vehicles[0].id,start_time:'08:00',end_time:'18:00'}})
  return {day,shift}
}

const browser=await browserType.launch({headless:true,executablePath:process.env.RB_BROWSER_EXECUTABLE})
const operator=await request.newContext({baseURL})

async function publishManualRoute(day,shift){
  const context=await browser.newContext({baseURL,viewport:{width:1440,height:900}})
  try{
    const page=await context.newPage()
    const button=name=>page.getByRole('button',{name,exact:true})
    await page.goto('/')
    await button('Dispecer').click()
    await page.getByRole('link',{name:'Livrări',exact:true}).click()
    await page.getByLabel('Zi operațională',{exact:true}).fill(day)
    const size=page.getByRole('combobox',{name:'Mărime după greutate',exact:true})
    const stopRow=page.getByRole('row').filter({hasText:'Oprire sintetică'})
    await size.selectOption('small')
    await stopRow.waitFor()
    await size.selectOption('large')
    await stopRow.waitFor({state:'hidden'})
    await page.getByText('Nu sunt livrări pentru selecția curentă.',{exact:true}).waitFor()
    await button('Resetează filtrele').click()
    await page.getByRole('link',{name:'Planificare',exact:true}).click()
    await button('Formează rutele manual').click()
    const modes=page.getByRole('group',{name:'Afișare pe hartă'})
    const stopLegend=page.locator('.map-footer').getByText('Oprire',{exact:true})
    assert.equal(await modes.count(),0)
    await stopLegend.waitFor()
    const manual=page.getByRole('dialog',{name:'Formează rutele'})
    assert(await manual.getByRole('button',{name:'Validează și salvează'}).isDisabled())
    await manual.getByRole('combobox').selectOption(shift)
    if(process.env.RB_PLANNING_SCREENSHOT)await page.screenshot({path:process.env.RB_PLANNING_SCREENSHOT})
    await manual.getByRole('button',{name:'Validează și salvează'}).click()
    await button('Publică planul').waitFor()
    const both=modes.getByRole('button',{name:'Pinuri și rute',exact:true})
    assert.equal(await both.getAttribute('aria-pressed'),'true')
    const pins=modes.getByRole('button',{name:'Pinuri',exact:true})
    await pins.click()
    assert.equal(await pins.getAttribute('aria-pressed'),'true')
    await stopLegend.waitFor()
    const routes=modes.getByRole('button',{name:'Rute',exact:true})
    await routes.click()
    assert.equal(await routes.getAttribute('aria-pressed'),'true')
    await stopLegend.waitFor({state:'hidden'})
    await both.click()
    await stopLegend.waitFor()
    await button('Publică planul').click()
    await page.getByText('Plan publicat.',{exact:true}).waitFor()
    await both.waitFor()
    if(process.env.RB_PUBLISHED_MAP_SCREENSHOT)await page.locator('.planning-grid .map-panel').screenshot({path:process.env.RB_PUBLISHED_MAP_SCREENSHOT})
    await button('Deschide execuția').click()
    await page.getByRole('heading',{name:'Execuție',exact:true}).waitFor()
    await page.getByText('Încărcare în așteptare',{exact:true}).waitFor()
    await page.getByRole('link',{name:'Planificare',exact:true}).click()
    await both.waitFor()
    await button('Opriri de planificat').click()
    await modes.waitFor({state:'hidden'})
    await button('Arată ultimul plan').click()
    await both.waitFor()
    await page.reload()
    await page.getByLabel('Zi operațională',{exact:true}).fill(day)
    await both.waitFor()
    await page.getByText('Plan publicat.',{exact:true}).waitFor()
  }finally{
    await context.close()
  }
}

async function verifyDeliveryHistory(day){
  const context=await browser.newContext({baseURL,storageState:await operator.storageState(),viewport:{width:1440,height:900}})
  try{
    const page=await context.newPage()
    await page.goto('/#deliveries')
    await page.getByLabel('Zi operațională',{exact:true}).fill(day)
    const row=page.getByRole('row').filter({hasText:'Oprire sintetică'})
    await row.getByRole('button',{name:'Istoric',exact:true}).click()
    const history=page.getByRole('dialog')
    for(const status of ['În mașină la curier','În proces de livrare'])
      await history.getByText(status,{exact:true}).waitFor()
  }finally{
    await context.close()
  }
}

// Stop the test origin so the network is unavailable without intercepting WebKit's local File reads.
const gateway=createServer((incoming,outgoing)=>{
  const proxy=forwardRequest({hostname:upstream.hostname,port:upstream.port,method:incoming.method,path:incoming.url,
    headers:{...incoming.headers,host:upstream.host}},response=>{
      outgoing.writeHead(response.statusCode,response.headers)
      response.pipe(outgoing)
    })
  proxy.on('error',()=>outgoing.destroy())
  incoming.pipe(proxy)
})
async function startGateway(port){
  await new Promise((resolve,reject)=>{
    gateway.once('error',reject)
    gateway.listen(port,'127.0.0.1',()=>{
      gateway.off('error',reject)
      resolve()
    })
  })
}
async function stopGateway(){
  if(!gateway.listening)return
  await new Promise((resolve,reject)=>{
    gateway.close(error=>error?reject(error):resolve())
    gateway.closeAllConnections()
  })
}
try{
  await call(operator,'/v1/session/login',{method:'POST',form:{
    username:'dispecer@demo.routebridge.local',password:'RouteBridge!Demo2026'
  }},204)
  assert.equal((await call(operator,'/v1/session')).demo,true)
  const {day,shift}=await fixture(operator)
  await publishManualRoute(day,shift)
  await startGateway(0)
  const port=gateway.address().port
  const context=await browser.newContext({...devices[engine==='webkit'?'iPhone 13':'Pixel 7'],
    baseURL:`http://127.0.0.1:${port}`,viewport:{width:320,height:844}})
  await context.addInitScript(()=>{
    Object.defineProperty(navigator,'onLine',{get:()=>sessionStorage.getItem('test-offline')!=='1'})
  })
  const page=await context.newPage()
  async function network(online){
    if(online)await startGateway(port)
    else await stopGateway()
    await page.evaluate(value=>{
      sessionStorage.setItem('test-offline',value?'0':'1')
      window.dispatchEvent(new Event(value?'online':'offline'))
    },online)
  }
  await page.goto('/')
  const button=name=>page.getByRole('button',{name,exact:true})
  const date=page.getByLabel('Zi operațională',{exact:true})
  await button('Curier 1').click()
  await date.fill(day)
  const routeMap=page.getByRole('region',{name:'Ruta pe hartă',exact:true})
  await routeMap.locator('.map-frame').waitFor()
  await button('Acceptă ruta').click()
  await button('Confirmă încărcarea').click()
  for(const provider of ['Waze','Google Maps'])
    await page.locator('.next-stop').getByRole('link',{name:provider,exact:true}).locator('svg').waitFor()
  await page.waitForFunction(()=>!!navigator.serviceWorker.controller)
  assert(await page.evaluate(async()=>Boolean(await caches.match('/'))))
  await network(false)
  assert(await page.evaluate(()=>fetch('/v1/session/csrf').then(()=>false,()=>true)))
  await routeMap.getByText('Traseu descărcat',{exact:true}).waitFor()
  const temp=await mkdtemp(join(tmpdir(),'routebridge-pwa-photo-'))
  const photo=join(temp,'synthetic.png')
  await writeFile(photo,png)
  try{
    await button('Acte la încărcare').click()
    const loading=page.getByRole('dialog',{name:'Acte la încărcare'})
    await loading.getByLabel('Fișier act',{exact:true}).setInputFiles(photo)
    await loading.getByText('Salvat pe telefon',{exact:true}).waitFor({timeout:8000})
    await loading.getByRole('button',{name:'Închide',exact:true}).click()
  }catch(error){
    await unlink(photo)
    await rmdir(temp)
    throw error
  }
  await button('Începe serviciul').first().click()
  await page.locator('.next-stop').getByRole('button',{name:'Livrat',exact:true}).click()
  await page.getByLabel('Modalitatea de plată').selectOption('CASH')
  await button('Salvează rezultatul').click()
  const saved=page.locator('.courier-stops summary').filter({hasText:'Salvat pe telefon'})
  await saved.click()
  await button('Dovezi').click()
  const proof=page.getByRole('dialog',{name:'Dovezi de livrare'})
  try {
    await proof.getByLabel('Fișier fotografie',{exact:true}).setInputFiles(photo)
    await proof.getByText('Salvat pe telefon',{exact:true}).waitFor({timeout:8000})
    await proof.getByLabel('Fișier act',{exact:true}).setInputFiles(photo)
    await proof.getByText('Act scanat',{exact:true}).waitFor({timeout:8000})
    await proof.getByRole('button',{name:'Semnătură de primire',exact:true}).click()
    await proof.getByLabel('Prenume',{exact:true}).fill('Ana-Maria')
    await proof.getByLabel('Nume de familie',{exact:true}).fill('Țurcanu')
    const pad=proof.getByRole('img',{name:'Zonă de semnare',exact:true})
    await pad.scrollIntoViewIfNeeded()
    const bounds=await pad.boundingBox()
    assert(bounds)
    await page.mouse.move(bounds.x+bounds.width*.2,bounds.y+bounds.height*.6)
    await page.mouse.down()
    await page.mouse.move(bounds.x+bounds.width*.75,bounds.y+bounds.height*.4,{steps:4})
    await page.mouse.up()
    if(process.env.RB_SIGNATURE_SCREENSHOT)await page.screenshot({path:process.env.RB_SIGNATURE_SCREENSHOT})
    await proof.getByRole('button',{name:'Salvează semnătura',exact:true}).click()
    await proof.getByText('Confirmare semnată · Ana-Maria Țurcanu',{exact:true}).waitFor({timeout:8000})
  }catch(error){
    const status=await proof.getByRole('alert').allTextContents()
    throw Error(`Offline evidence did not save${status.length?': '+status.join(' / '):''}`,{cause:error})
  }finally{
    await unlink(photo)
    await rmdir(temp)
  }
  if(process.env.RB_PWA_SCREENSHOT)await page.screenshot({path:process.env.RB_PWA_SCREENSHOT})
  await page.goto('/?offline-reopen=1')
  await date.fill(day)
  await routeMap.getByText('Traseu descărcat',{exact:true}).waitFor()
  await saved.waitFor()
  if(process.env.RB_COURIER_MAP_SCREENSHOT)await routeMap.screenshot({path:process.env.RB_COURIER_MAP_SCREENSHOT})
  await network(true)
  await page.locator('.courier-stops summary').filter({hasText:'Sincronizat'}).waitFor()

  let data
  for(let attempt=0;attempt<40;attempt++){
    data=await call(operator,'/v1/company/data/export',{method:'POST',data:{from:day,through:day}})
    if(data.proofs.length===4)break
    await new Promise(resolve=>setTimeout(resolve,250))
  }
  assert.equal(data.attempts.length,1)
  assert.equal(data.cash.length,1)
  assert.equal(data.proofs.length,4)
  assert.equal(data.proofs.filter(proof=>proof.kind==='DOCUMENT').length,2)
  assert.equal(data.proofs.filter(proof=>proof.loading_route_id).length,1)
  assert.equal(data.proofs.find(proof=>proof.kind==='RECEIPT')?.signer_last_name,'Țurcanu')
  assert.equal(data.proofs.find(proof=>proof.kind==='RECEIPT')?.signer_first_name,'Ana-Maria')
  assert.equal(data.cash[0].amount_minor,35000)
  assert.equal(data.cash[0].payment_method,'CASH')
  assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth))
  await verifyDeliveryHistory(day)
  console.log(`${engine}: size filter, manual planning, plan reopening, visible maps, offline delivery, evidence and history passed`)
}finally{
  await operator.dispose()
  await browser.close()
  await stopGateway()
}
