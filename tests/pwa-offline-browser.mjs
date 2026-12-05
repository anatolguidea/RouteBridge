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
  await call(operator,'/v1/fleet/shifts',{method:'POST',data:{shift_date:day,driver_id:driver.id,
    vehicle_id:fleet.vehicles[0].id,start_time:'08:00',end_time:'18:00'}})
  const plan=await job(operator,await call(operator,'/v1/planning-jobs',{
    method:'POST',headers:{'Idempotency-Key':randomUUID()},
    data:{date:day,depot_id:fleet.depots[0].id,search_budget_seconds:1}
  },202))
  await call(operator,`/v1/plans/${plan.id}/publish`,{
    method:'POST',headers:{'Idempotency-Key':randomUUID()},data:{draft_revision:plan.draft_revision}
  })
  return day
}

const browser=await browserType.launch({headless:true,executablePath:process.env.RB_BROWSER_EXECUTABLE})
const operator=await request.newContext({baseURL})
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
  const day=await fixture(operator)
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
  await button('Acceptă ruta').click()
  await button('Confirmă încărcarea').click()
  await page.locator('.next-stop').getByRole('link',{name:'Waze'}).waitFor()
  await page.waitForFunction(()=>!!navigator.serviceWorker.controller)
  assert(await page.evaluate(async()=>Boolean(await caches.match('/'))))
  await network(false)
  assert(await page.evaluate(()=>fetch('/v1/session/csrf').then(()=>false,()=>true)))
  await button('Începe serviciul').first().click()
  await page.locator('.next-stop').getByRole('button',{name:'Livrat',exact:true}).click()
  await page.getByLabel('Modalitatea de plată').selectOption('CASH')
  await button('Salvează rezultatul').click()
  const saved=page.locator('.courier-stops summary').filter({hasText:'Salvat pe telefon'})
  await saved.click()
  await button('Dovezi').click()
  const proof=page.getByRole('dialog',{name:'Dovezi de livrare'})
  const temp=await mkdtemp(join(tmpdir(),'routebridge-pwa-photo-'))
  const photo=join(temp,'synthetic.png')
  try {
    await writeFile(photo,png)
    await proof.locator('input[type=file]').setInputFiles(photo)
    await proof.getByText('Salvat pe telefon',{exact:true}).waitFor({timeout:8000})
  }catch(error){
    const status=await proof.getByRole('alert').allTextContents()
    throw Error(`Offline photo did not save${status.length?': '+status.join(' / '):''}`,{cause:error})
  }finally{
    await unlink(photo)
    await rmdir(temp)
  }
  if(process.env.RB_PWA_SCREENSHOT)await page.screenshot({path:process.env.RB_PWA_SCREENSHOT})
  await page.goto('/?offline-reopen=1')
  await date.fill(day)
  await saved.waitFor()
  await network(true)
  await page.locator('.courier-stops summary').filter({hasText:'Sincronizat'}).waitFor()

  let data
  for(let attempt=0;attempt<40;attempt++){
    data=await call(operator,'/v1/company/data/export',{method:'POST',data:{from:day,through:day}})
    if(data.proofs.length)break
    await new Promise(resolve=>setTimeout(resolve,250))
  }
  assert.equal(data.attempts.length,1)
  assert.equal(data.cash.length,1)
  assert.equal(data.proofs.length,1)
  assert.equal(data.cash[0].amount_minor,35000)
  assert.equal(data.cash[0].payment_method,'CASH')
  assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth))
  console.log(`${engine}: offline reload and synchronized delivery, cash and photo passed`)
}finally{
  await operator.dispose()
  await browser.close()
  await stopGateway()
}
