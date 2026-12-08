import assert from 'node:assert/strict'
import {randomUUID} from 'node:crypto'
import {once} from 'node:events'
import {createServer,request as forwardRequest} from 'node:http'

const {chromium,webkit,devices,request}=await import(process.env.RB_PLAYWRIGHT_MODULE||'playwright')
const baseURL=process.env.RB_TEST_BASE
if(!baseURL)throw Error('Set RB_TEST_BASE to an isolated RouteBridge demo with the web build')
const upstream=new URL(baseURL)
if(upstream.protocol!=='http:'||!['127.0.0.1','localhost'].includes(upstream.hostname))
  throw Error('Use a loopback HTTP demo for this synthetic browser test')
const engine=process.argv[2]||'webkit'
const browserType={chromium,webkit}[engine]
if(!browserType)throw Error('Select webkit or chromium')
const sourceLines=[
  {id:'01',sku:'SKU-QA-01',name:'Profil aluminiu',ordered:'2.75',assigned:'1.25',unit:'m'},
  {id:'02',sku:'SKU-QA-02',name:'Bandă protecție',ordered:'1.50',assigned:'0.75',unit:'kg'}
]
const confirmedItems=sourceLines.map(line=>({line_id:line.id,quantity:line.assigned}))

async function documentPhoto(page,mimeType) {
  const encoded=await page.evaluate(type=>{
    const canvas=document.createElement('canvas')
    canvas.width=3000;canvas.height=2000
    const paint=canvas.getContext('2d')
    paint.fillStyle='white';paint.fillRect(0,0,3000,2000)
    paint.fillStyle='#25456b';paint.fillRect(220,180,2560,250)
    paint.fillStyle='white';paint.font='110px sans-serif';paint.fillText('ACT SINTETIC',350,353)
    paint.fillStyle='#182a3b'
    for(let y=550;y<1700;y+=105)paint.fillRect(270,y,2100-(y%267),16)
    const sample=paint.createImageData(520,300)
    let seed=92371
    for(let i=0;i<sample.data.length;i+=4){
      seed=(Math.imul(seed,1664525)+1013904223)>>>0
      sample.data[i]=seed>>>24;sample.data[i+1]=(seed>>>16)&255;sample.data[i+2]=(seed>>>8)&255;sample.data[i+3]=255
    }
    paint.putImageData(sample,1250,1370)
    return canvas.toDataURL(type,.98).split(',')[1]
  },mimeType)
  return {name:mimeType==='image/png'?'test.png':'test.jpg',mimeType,buffer:Buffer.from(encoded,'base64')}
}

async function call(client,path,options={},status=200){
  const headers={...options.headers}
  if(['POST','PUT'].includes(options.method)&&!headers.Authorization){
    const response=await client.get('/v1/session/csrf')
    assert.equal(response.status(),200)
    const {header,token}=await response.json()
    headers[header]=token
  }
  const result=await client.fetch(path,{...options,headers})
  assert.equal(result.status(),status,`${options.method||'GET'} ${path}`)
  return status===204?null:result.json()
}

async function job(read,accepted){
  for(let attempt=0;attempt<100;attempt++){
    const result=await read(accepted.status_url)
    if(result.state==='DONE')return result
    assert(!['FAILED','CANCELLED','STALE'].includes(result.state),result.error_code)
    await new Promise(resolve=>setTimeout(resolve,250))
  }
  throw Error('The demo job did not finish')
}

async function fixture(operator){
  const id=randomUUID()
  const external='000042-'+id
  const firstDate=Date.UTC(2050,0,1)+Number.parseInt(id.slice(0,8),16)%3650*86400000
  const day=new Date(firstDate).toISOString().slice(0,10)
  const otherDay=new Date(firstDate+86400000).toISOString().slice(0,10)
  const mapping={fields:{source_record_id:'/order/id',source_revision:'/order/revision',source_updated_at:'/order/updated',
    delivery_date:'/order/day',address:'/customer/address',contact_name:'/customer/name',phone:'/customer/phone',
    instructions:'/customer/instructions',weight_grams:'/weight_kg',cod_minor:'/cash_mdl'},
    defaults:{country_code:'MD',currency:'MDL'},multipliers:{weight_grams:1000,cod_minor:100},item_path:'/lines',
    item_fields:{line_id:'/id',sku:'/sku',name:'/name',quantity:'/ordered',allocated_quantity:'/assigned',unit:'/unit'}}

  async function importOrder(label,date,name){
    const instance='pwa-'+label+'-'+id
    const source=await call(operator,'/v1/connections',{method:'POST',data:{provider:'API',name:instance,
      source_instance_key:instance,adapter_profile:'generic-json-http-v1'}})
    const path=`/v1/connections/${source.id}/http-mapping`
    const active=await call(operator,path,{method:'PUT',headers:{'If-Match':'0'},data:{mapping}})
    assert.equal(active.version,1)
    const client=await request.newContext({baseURL})
    sources.push(client)
    const read=(path,options={},status=200)=>call(client,path,{
      ...options,headers:{...options.headers,Authorization:`Bearer ${source.api_key}`}
    },status)
    const payload={schema_version:'mapped-1',mapping_version:active.version,records:[{
      order:{id:external,revision:1,updated:new Date().toISOString(),day:date},
      customer:{name,address:'Oprire sintetică',phone:'+37360000000',instructions:'Predare la recepție'},
      weight_kg:'5',cash_mdl:'350.00',lines:sourceLines
    }]}
    const options={method:'POST',headers:{'Idempotency-Key':randomUUID()},data:payload}
    const accepted=await read('/v1/import-batches',options,202)
    assert.deepEqual(await read('/v1/import-batches',options,202),accepted)
    const imported=(await job(read,accepted)).result.items
    assert.equal(imported.length,1)
    assert.equal(imported[0].result,'created')
    assert.equal(imported[0].source_record_id,external)
    return {read,accepted,delivery:imported[0].delivery_id}
  }

  const first=await importOrder('a',day,'Destinatar planificat')
  const second=await importOrder('b',otherDay,'Destinatar din altă sursă')
  const delivery=first.delivery
  assert(delivery)
  assert.notEqual(delivery,second.delivery)
  await second.read(first.accepted.status_url,{},404)
  const {commercial}=await call(operator,`/v1/deliveries/${delivery}/detail`)
  assert.equal(commercial.external_id,external)
  assert.equal(commercial.recipient.name,'Destinatar planificat')
  assert.deepEqual(commercial.items.map(line=>[line.line_id,line.sku,line.allocated_quantity,line.unit]),
    sourceLines.map(line=>[line.id,line.sku,line.assigned,line.unit]))
  const other=await call(operator,`/v1/deliveries/${second.delivery}/detail`)
  assert.equal(other.commercial.recipient.name,'Destinatar din altă sursă')
  await call(operator,`/v1/deliveries/${delivery}/address-confirmations`,{
    method:'POST',data:{lat:47.0225,lon:28.8379},headers:{'If-Match':'1'}
  })
  const fleet=await call(operator,`/v1/fleet?date=${day}`)
  const driver=fleet.drivers.find(item=>item.name==='Mihai Rusu')
  const {id:shift}=await call(operator,'/v1/fleet/shifts',{method:'POST',data:{shift_date:day,driver_id:driver.id,
    vehicle_id:fleet.vehicles[0].id,start_time:'08:00',end_time:'18:00'}})
  return {day,shift,delivery,external,source:first.read,otherSource:second.read}
}

const browser=await browserType.launch({headless:true,executablePath:process.env.RB_BROWSER_EXECUTABLE})
const operator=await request.newContext({baseURL})
const sources=[]

async function verifySessionRecovery(){
  const storageState=await operator.storageState()
  for(const test of [
    {failures:1},{failures:3},{failures:2,transport:true},{failures:3,transport:true},{status:401},{status:503}
  ]){
    const context=await browser.newContext({baseURL,storageState,viewport:{width:320,height:844},serviceWorkers:'block'})
    try{
      if(test.failures===3)await context.addInitScript(()=>localStorage.setItem('rb-language','ru'))
      const page=await context.newPage()
      let attempts=0
      await page.route('**/v1/session',route=>{
        if(route.request().method()!=='GET')return route.continue()
        attempts++
        if(test.status)return route.fulfill({status:test.status,contentType:'application/problem+json',
          body:JSON.stringify({code:test.status===401?'AUTHENTICATION_REQUIRED':'SERVICE_UNAVAILABLE'})})
        if(attempts<=test.failures)return test.transport?route.abort('connectionreset'):
          route.fulfill({status:504,contentType:'text/html',body:'Gateway Timeout'})
        return route.continue()
      })
      await page.goto('/')
      if(test.status){
        await page.getByRole('heading',{name:'Intră în cont',exact:true}).waitFor()
        assert.equal(attempts,1)
        assert.equal(await page.getByRole('button',{name:'Încearcă din nou',exact:true}).count(),0)
        let logins=0
        await page.route('**/v1/session/login',route=>{
          assert.equal(route.request().method(),'POST')
          logins++
          return test.status===503?route.abort('connectionreset'):
            route.fulfill({status:504,contentType:'text/html',body:'Gateway Timeout'})
        })
        await page.getByRole('button',{name:'Dispecer',exact:true}).click()
        await page.getByRole('alert').waitFor()
        assert.equal(logins,1)
        continue
      }
      if(test.failures===3){
        await page.getByRole('heading',{name:'Проверьте сеанс',exact:true}).waitFor()
        assert.equal(attempts,3)
        assert.equal(await page.getByLabel('Пароль',{exact:true}).count(),0)
        assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth))
        if(test.transport&&process.env.RB_SESSION_RECOVERY_SCREENSHOT)
          await page.screenshot({path:process.env.RB_SESSION_RECOVERY_SCREENSHOT})
        await page.getByRole('button',{name:'Повторить попытку',exact:true}).click()
      }
      await page.getByRole('heading',{name:test.failures===3?'Диспетчерская доставок':'Dispecerat livrări',exact:true}).waitFor()
      assert.equal(attempts,test.failures+1)
    }finally{
      await context.close()
    }
  }
  const context=await browser.newContext({baseURL,storageState,serviceWorkers:'block'})
  try{
    const page=await context.newPage()
    await page.route('**/v1/session',route=>route.fulfill({status:403,contentType:'application/problem+json',
      body:JSON.stringify({code:'MFA_REQUIRED'})}))
    let attempts=0
    await page.route('**/v1/session/mfa',route=>{
      assert.equal(route.request().method(),'GET')
      return ++attempts===1?route.abort('connectionreset'):route.fulfill({json:{state:'VERIFY'}})
    })
    await page.goto('/')
    await page.getByRole('heading',{name:'Confirmă accesul',exact:true}).waitFor()
    assert.equal(attempts,2)
  }finally{
    await context.close()
  }
  console.log('Session and MFA reads recovered from gateway errors and transport failures while structured errors and single login writes were preserved')
}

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
    const modes=page.getByRole('group',{name:'Afișare pe hartă'})
    const stopLegend=page.locator('.map-footer').getByText('Oprire',{exact:true})
    await page.locator('label').filter({hasText:'Buget solver'}).getByRole('combobox').selectOption('5')
    await button('Calculează planul').click()
    await button('Publică planul').waitFor()
    await modes.waitFor()
    await button('Opriri de planificat').click()
    const manualOpener=button('Formează rutele manual')
    await manualOpener.focus()
    await page.keyboard.press('Enter')
    const manual=page.getByRole('dialog',{name:'Formează rutele'})
    await manual.waitFor()
    await page.keyboard.press('Escape')
    await manual.waitFor({state:'hidden'})
    assert(await manualOpener.evaluate(node=>node===document.activeElement),'Closing a draft restores keyboard focus')
    await page.keyboard.press('Enter')
    assert.equal(await modes.count(),0)
    await stopLegend.waitFor()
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

async function verifyDeliveryHistory(day,external){
  const context=await browser.newContext({baseURL,storageState:await operator.storageState(),viewport:{width:1440,height:900}})
  try{
    const page=await context.newPage()
    await page.goto('/#deliveries')
    await page.getByLabel('Zi operațională',{exact:true}).fill(day)
    const row=page.getByRole('row').filter({hasText:'Oprire sintetică'})
    await row.getByRole('button',{name:'Istoric',exact:true}).click()
    const history=page.getByRole('dialog')
    for(const status of ['În mașină la curier','Plecare spre oprire','Începutul serviciului la oprire'])
      await history.getByText(status,{exact:true}).waitFor()
    await history.getByRole('button',{name:'Închide',exact:true}).click()
    await row.getByRole('button',{name:'Detalii',exact:true}).click()
    const detail=page.getByRole('dialog',{name:'Detalii livrare'})
    for(const value of [external,'Predare la recepție',...sourceLines.map(line=>line.sku)])
      await detail.getByText(value,{exact:true}).waitFor()
    const recipient=detail.locator('dd').filter({hasText:'Destinatar planificat'})
    await recipient.getByText('+37360000000',{exact:true}).waitFor()
    await detail.getByText('Originea câmpurilor',{exact:true}).click()
    const origin=detail.locator('.shipment-origins')
    await origin.getByText('/customer/address',{exact:true}).waitFor()
    const version=origin.getByRole('combobox',{name:'Date verificate',exact:true})
    await version.selectOption('published')
    await origin.getByText('/customer/address',{exact:true}).waitFor()
    await detail.getByRole('button',{name:'Închide',exact:true}).click()
    await page.getByRole('link',{name:'Execuție',exact:true}).click()
    await page.getByRole('button',{name:'Dovezi la încărcare',exact:true}).click()
    const warehouse=page.getByRole('dialog',{name:'Dovezi la încărcare',exact:true})
    const signer=warehouse.getByText('Victor Morar',{exact:true})
    await signer.waitFor()
    await warehouse.getByText(/Predare la încărcare/).waitFor()
    assert.equal(await signer.evaluate(element=>getComputedStyle(element).display),'block')
    if(process.env.RB_WAREHOUSE_DISPATCH_SCREENSHOT)await page.screenshot({path:process.env.RB_WAREHOUSE_DISPATCH_SCREENSHOT})
    const [download]=await Promise.all([page.waitForEvent('download'),warehouse.getByRole('button',{name:'Descarcă',exact:true}).click()])
    assert.match(download.suggestedFilename(),/^signature-.*\.png$/)
  }finally{
    await context.close()
  }
}

async function consumeProjection(source,otherSource,external,revision,stage,documentation){
  let items=[]
  for(let attempt=0;attempt<30;attempt++){
    const feed=await source('/v1/exchange/projections')
    items=feed.items
    if(items.length)break
    await new Promise(resolve=>setTimeout(resolve,100))
  }
  assert.equal(items.length,1,`Expected one source projection for ${stage}`)
  const [item]=items
  assert.equal(item.external_id,external)
  assert.equal(item.revision,revision)
  assert.equal(item.payload.stage,stage)
  assert.equal(item.payload.version,'1')
  assert.deepEqual(Object.keys(item.payload).sort(),documentation?['history','shipments','stage','version']:
    ['shipments','stage','version'])
  assert.equal(item.payload.shipments.length,1)
  const [shipment]=item.payload.shipments
  assert.deepEqual(Object.keys(shipment).sort(),['custody','key','stage'])
  assert.equal(shipment.stage,stage)
  assert.deepEqual((await source('/v1/exchange/projections?limit=1')).items,[item])
  if(documentation){
    assert.equal(shipment.custody,'recipient')
    assert.equal(item.payload.history.length,1)
    const attempt=item.payload.history[0]
    assert.equal(attempt.shipment,shipment.key)
    assert.equal(attempt.documentation,documentation)
    assert.equal(attempt.outcome,'delivered')
    assert.deepEqual(Object.keys(attempt).sort(),['documentation','occurred_at','outcome','shipment'])
  }else assert.equal(item.payload.history,undefined)
  const ack=`/v1/exchange/projections/${item.id}/ack`
  assert.deepEqual((await otherSource('/v1/exchange/projections')).items,[])
  await otherSource(ack,{method:'PUT'},404)
  assert.deepEqual(await source(ack,{method:'PUT'}),{acknowledged:true})
  assert.deepEqual(await source(ack,{method:'PUT'}),{acknowledged:true})
}

// Stop the test origin so the network is unavailable without intercepting WebKit's local File reads.
let uploadFault,releasedWorker,releaseMapRenderer,mapRendererRequested=false
const mapRendererPaused=new Promise(resolve=>{releaseMapRenderer=resolve})
const gateway=createServer((incoming,outgoing)=>{
  if(incoming.method==='GET'&&incoming.url?.split('?')[0]==='/sw.js'&&releasedWorker){
    outgoing.writeHead(200,{'Content-Type':'application/javascript','Cache-Control':'no-cache'})
    return outgoing.end(releasedWorker)
  }
  const fault=incoming.method==='PUT'&&uploadFault?.path===incoming.url?uploadFault:undefined
  const proxy=forwardRequest({hostname:upstream.hostname,port:upstream.port,method:incoming.method,path:incoming.url,
    headers:{...incoming.headers,host:upstream.host}},response=>{
      if(fault?.mode==='hold'&&response.statusCode===204){
        // Deliver the full file and consume the backend acknowledgment without sending it to the PWA.
        fault.commits++
        response.resume()
        return
      }
      const forward=()=>{
        if(outgoing.destroyed){response.destroy();return}
        outgoing.writeHead(response.statusCode,response.headers)
        response.pipe(outgoing)
      }
      if(response.statusCode===200&&/^\/assets\/mapRenderer-[^/?]+\.js$/.test(incoming.url?.split('?')[0]||'')){
        mapRendererRequested=true
        gateway.emit('map-renderer-requested')
        void mapRendererPaused.then(forward)
      }else forward()
    })
  proxy.on('error',()=>outgoing.destroy())
  outgoing.on('close',()=>{if(!outgoing.writableEnded)proxy.destroy()})
  if(fault?.mode==='cut'){
    incoming.once('data',chunk=>{
      const prefix=chunk.subarray(0,32)
      proxy.write(prefix,()=>{
        fault.forwardedBytes=prefix.length
        proxy.destroy()
        outgoing.destroy()
      })
    })
    return
  }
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
  await verifySessionRecovery()
  const {day,shift,delivery:deliveryId,external,source,otherSource}=await fixture(operator)
  const settingsPath='/v1/company/settings'
  const {settings}=await call(operator,settingsPath)
  const required=await call(operator,settingsPath,{method:'PUT',headers:{'If-Match':String(settings.version)},
    data:{...settings,evidence_policy:'receipt_and_document'}})
  try{
    await publishManualRoute(day,shift)
  }finally{
    await call(operator,settingsPath,{method:'PUT',headers:{'If-Match':String(required.version)},data:settings})
  }
  const {items:[publishedRoute]}=await call(operator,`/v1/dispatch/routes?date=${day}`)
  assert(publishedRoute.geometry?.coordinates.length>1)
  await consumeProjection(source,otherSource,external,1,'allocated')
  await startGateway(0)
  const port=gateway.address().port
  const context=await browser.newContext({...devices[engine==='webkit'?'iPhone 13':'Pixel 7'],
    baseURL:`http://127.0.0.1:${port}`,viewport:{width:Number(process.env.RB_VIEWPORT||320),height:844},hasTouch:true})
  await context.addInitScript(()=>{
    Object.defineProperty(navigator,'onLine',{get:()=>sessionStorage.getItem('test-offline')!=='1'})
    const getContext=HTMLCanvasElement.prototype.getContext
    HTMLCanvasElement.prototype.getContext=function(type,...args){
      if(!navigator.onLine&&type.includes('webgl'))return null
      return getContext.call(this,type,...args)
    }
  })
  let page=await context.newPage()
  async function network(online){
    if(online)await startGateway(port)
    else await stopGateway()
    await page.evaluate(value=>{
      sessionStorage.setItem('test-offline',value?'0':'1')
      window.dispatchEvent(new Event(value?'online':'offline'))
    },online)
  }
  async function drawSignature(pad){
    await pad.scrollIntoViewIfNeeded()
    const bounds=await pad.boundingBox()
    assert(bounds)
    const start={x:Math.round(bounds.x+bounds.width*.2),y:Math.round(bounds.y+bounds.height*.6)}
    const end={x:Math.round(bounds.x+bounds.width*.75),y:Math.round(bounds.y+bounds.height*.4)}
    if(engine==='chromium'){
      const touch=await context.newCDPSession(page)
      const midway={x:Math.round((start.x+end.x)/2),y:Math.round((start.y+end.y)/2)}
      await touch.send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[start]})
      await touch.send('Input.dispatchTouchEvent',{type:'touchMove',touchPoints:[midway]})
      await touch.send('Input.dispatchTouchEvent',{type:'touchMove',touchPoints:[end]})
      await touch.send('Input.dispatchTouchEvent',{type:'touchEnd',touchPoints:[]})
      await touch.detach()
    }else{
      await page.mouse.move(start.x,start.y);await page.mouse.down()
      await page.mouse.move(end.x,end.y,{steps:4});await page.mouse.up()
    }
  }
  await page.goto('/')
  const button=name=>page.getByRole('button',{name,exact:true})
  const date=page.getByLabel('Zi operațională',{exact:true})
  await button('Curier 1').click()
  await date.fill(day)
  const routeMap=page.getByRole('region',{name:'Ruta pe hartă',exact:true})
  async function verifyDrawnRoute(offline){
    const preview=routeMap.getByRole('img',{name:'Traseul și opririle',exact:true})
    await preview.waitFor({timeout:8000})
    await page.waitForFunction(({canvas,offline})=>{
      const {width,height}=canvas
      const {data}=canvas.getContext('2d').getImageData(0,0,width,height)
      let minX=width,maxX=0,minY=height,maxY=0
      for(let i=0;i<data.length;i+=4){
        if(data[i]!==40||data[i+1]!==77||data[i+2]!==221||data[i+3]!==255)continue
        const pixel=i/4,x=pixel%width,y=Math.floor(pixel/width)
        minX=Math.min(x,minX);maxX=Math.max(x,maxX);minY=Math.min(y,minY);maxY=Math.max(y,maxY)
      }
      const density=width/canvas.clientWidth
      const frame=canvas.getBoundingClientRect()
      const note=canvas.parentElement.querySelector('.map-note')?.getBoundingClientRect()
      const noteCleared=!offline||note&&(frame.top+minY/density>note.bottom+2||frame.top+maxY/density<note.top-2)
      return Math.max(maxX-minX,maxY-minY)>45*density&&noteCleared
    },{canvas:await preview.elementHandle(),offline},{timeout:8000})
  }
  async function verifyOfflineMap(){
    await verifyDrawnRoute(true)
    const geometry=await page.evaluate(({date,id})=>new Promise((resolve,reject)=>{
      const open=indexedDB.open('routebridge-offline')
      open.onerror=()=>reject(open.error)
      open.onsuccess=()=>{
        const db=open.result
        const rows=db.transaction('meta','readonly').objectStore('meta').getAll()
        rows.onerror=()=>{db.close();reject(rows.error)}
        rows.onsuccess=()=>{
          const route=rows.result.find(row=>row.key.startsWith('routes:')&&row.date===date)?.routes.find(route=>route.id===id)
          db.close()
          resolve(route?.geometry)
        }
      }
    }),{date:day,id:publishedRoute.id})
    assert.deepEqual(geometry,publishedRoute.geometry)
  }
  await verifyDrawnRoute(false)
  if(!mapRendererRequested)await once(gateway,'map-renderer-requested',{signal:AbortSignal.timeout(8000)})
  await page.waitForFunction(()=>!!navigator.serviceWorker.controller)
  releaseMapRenderer()
  console.log('Drew the route and installed the offline shell before the interactive map script completed')
  await button('Acceptă ruta').click()
  await consumeProjection(source,otherSource,external,2,'accepted')
  await page.waitForFunction(()=>!!navigator.serviceWorker.controller)
  assert(await page.evaluate(async()=>Boolean(await caches.match('/'))))
  if(engine==='chromium'&&process.env.RB_TEST_MAP_INTERACTION==='1'){
    await routeMap.locator('.map-center').waitFor()
    const marker=routeMap.getByRole('button',{name:'Oprire sintetică',exact:true})
    const popup=routeMap.locator('.maplibregl-popup')
    const closePopup=popup.locator('.maplibregl-popup-close-button')
    await marker.click()
    await popup.getByText('Oprire sintetică',{exact:true}).waitFor()
    await closePopup.click()
    await popup.waitFor({state:'hidden'})
    await marker.press('Enter')
    await popup.waitFor()
    assert.equal(await marker.getAttribute('aria-expanded'),'true')
    await closePopup.press('Enter')
    await popup.waitFor({state:'hidden'})
    await marker.press('Space')
    await popup.waitFor()
    assert.equal(await marker.getAttribute('aria-expanded'),'true')
    const contextLost=await routeMap.locator('canvas.maplibregl-canvas').evaluate(canvas=>{
      const lose=canvas.getContext('webgl2')?.getExtension('WEBGL_lose_context')
      if(!lose)return false
      window.restoreTestMapContext=()=>lose.restoreContext()
      lose.loseContext()
      return true
    })
    assert(contextLost,'Chromium must provide WEBGL_lose_context for this probe')
    await verifyDrawnRoute(false)
    await page.evaluate(()=>window.restoreTestMapContext())
    await routeMap.locator('.map-center').waitFor()
    await routeMap.getByRole('img',{name:'Traseul și opririle',exact:true}).waitFor({state:'hidden'})
    console.log('Opened the interactive marker with Enter and Space and recovered after actual WebGL context loss')
  }
  await network(false)
  assert(await page.evaluate(()=>fetch('/v1/session/csrf').then(()=>false,()=>true)))
  await routeMap.getByText('Traseu descărcat',{exact:true}).waitFor()
  await verifyOfflineMap()
  await button('Confirmă încărcarea').click()
  await page.locator('.next-stop').getByText('Destinatar planificat',{exact:true}).waitFor()
  for(const [provider,origin,key] of [['Waze','https://waze.com','ll'],['Google Maps','https://www.google.com','destination']]){
    const link=page.locator('.next-stop').getByRole('link',{name:provider,exact:true})
    await link.locator('svg').waitFor()
    const target=new URL(await link.getAttribute('href'))
    assert.equal(target.origin,origin)
    assert.equal(target.searchParams.get(key),'47.0225,28.8379')
  }
  assert.deepEqual((await source('/v1/exchange/projections')).items,[])
  const png=await documentPhoto(page,'image/png')
  const jpeg=await documentPhoto(page,'image/jpeg')
  const russian=process.env.RB_DOCUMENT_LANGUAGE==='ru'
  const documentText=(ro,ru)=>russian?ru:ro
  if(russian)await page.getByRole('combobox',{name:'Limbă',exact:true}).selectOption('ru')
  const warehouseTitle=documentText('Dovezi la încărcare','Подтверждения погрузки')
  await button(warehouseTitle).click()
  const warehouse=page.getByRole('dialog',{name:warehouseTitle})
  const handoverAction=warehouse.getByRole('button',{name:documentText('Semnează predarea lotului','Подписать выдачу груза'),exact:true})
  await handoverAction.focus()
  await handoverAction.press('Enter')
  const saveWarehouse=warehouse.getByRole('button',{name:documentText('Salvează semnătura','Сохранить подпись'),exact:true})
  assert(await saveWarehouse.isDisabled())
  await warehouse.getByLabel(documentText('Prenume','Имя'),{exact:true}).fill('Victor')
  await warehouse.getByLabel(documentText('Nume de familie','Фамилия'),{exact:true}).fill('Morar')
  const warehousePad=warehouse.getByRole('img',{name:documentText('Zonă de semnare','Поле для подписи'),exact:true})
  await drawSignature(warehousePad)
  assert(await warehouse.evaluate(dialog=>dialog.scrollWidth<=dialog.clientWidth+1))
  if(process.env.RB_WAREHOUSE_SIGNATURE_SCREENSHOT)await page.screenshot({path:process.env.RB_WAREHOUSE_SIGNATURE_SCREENSHOT})
  await saveWarehouse.click()
  await warehouse.getByText(documentText('Salvat pe telefon','Сохранено на телефоне'),{exact:true}).waitFor()
  await warehouse.getByText(/Victor Morar/).waitFor()
  assert.equal(await handoverAction.count(),0)
  await warehouse.getByRole('button',{name:documentText('Închide','Закрыть'),exact:true}).click()
  const loadingTitle=documentText('Acte la încărcare','Документы при погрузке')
  await page.locator('.next-stop').getByRole('button',{name:loadingTitle,exact:true}).click()
  const loading=page.getByRole('dialog',{name:loadingTitle})
  const loadingInput=loading.getByLabel(documentText('Fișier act','Файл документа'),{exact:true})
  await loadingInput.setInputFiles({name:'invalid.jpg',mimeType:'image/jpeg',buffer:Buffer.from('not a photo')})
  await loading.getByRole('alert').getByText(documentText('Alege o imagine JPEG sau PNG lizibilă.',
    'Выберите читаемое изображение в формате JPEG или PNG.'),{exact:true}).waitFor()
  await loading.locator('.document-review').getByRole('button',{name:documentText('Renunță','Отменить'),exact:true}).click()
  const localStatus=loading.getByText(documentText('Salvat pe telefon','Сохранено на телефоне'),{exact:true})
  await loadingInput.setInputFiles(png)
  await loading.getByRole('img',{name:documentText('Previzualizare act','Предпросмотр документа'),exact:true}).waitFor()
  assert.equal(await localStatus.count(),0)
  await loading.getByRole('button',{name:documentText('Rotește','Повернуть'),exact:true}).click()
  await loading.getByText(documentText('Decupează marginile','Обрезать поля'),{exact:true}).click()
  const left=loading.getByRole('slider',{name:documentText('Stânga','Слева'),exact:true})
  for(let index=0;index<10;index++)await left.press('ArrowRight')
  await page.waitForFunction(()=>{
    const preview=document.querySelector('.document-review canvas')
    return preview?.width===576&&preview.height===960
  })
  const headerColor=await loading.locator('.document-review canvas').evaluate(preview=>
    Array.from(preview.getContext('2d').getImageData(480,700,1,1).data))
  assert(headerColor[0]<55&&headerColor[1]<90&&headerColor[2]>95&&headerColor[2]<130)
  if(process.env.RB_DOCUMENT_SCREENSHOT){
    await loading.locator('.document-review').scrollIntoViewIfNeeded()
    await page.screenshot({path:process.env.RB_DOCUMENT_SCREENSHOT})
  }
  assert(await loading.evaluate(dialog=>dialog.scrollWidth<=dialog.clientWidth+1))
  await loading.getByRole('button',{name:documentText('Folosește actul','Использовать документ'),exact:true}).click()
  await localStatus.waitFor({timeout:8000})
  await loading.getByRole('button',{name:documentText('Închide','Закрыть'),exact:true}).click()
  if(russian)await page.getByRole('combobox',{name:'Язык',exact:true}).selectOption('ro')
  await button('Pleacă spre oprire').first().click()
  await button('Începe serviciul').first().click()
  await page.locator('.next-stop').getByRole('button',{name:'Livrat',exact:true}).click()
  const confirm=page.getByRole('dialog',{name:'Confirmă livrarea'})
  const save=confirm.getByRole('button',{name:'Salvează rezultatul',exact:true})
  for(const line of sourceLines)await confirm.getByText(line.sku,{exact:true}).waitFor()
  await page.getByLabel('Modalitatea de plată').selectOption('CASH')
  assert(await save.isDisabled())
  await confirm.getByLabel('Prenumele semnatarului',{exact:true}).fill('Ana-Maria')
  await confirm.getByLabel('Numele semnatarului',{exact:true}).fill('Țurcanu')
  assert(await confirm.locator('.signature-names input').evaluateAll(async fields=>{
    await document.fonts.ready
    const [first,last]=fields.map(field=>field.getBoundingClientRect())
    return Math.abs(first.x-last.x)<1||Math.abs(first.y-last.y)<1&&Math.abs(first.height-last.height)<1
  }),'Signer fields align when their labels wrap on different lines')
  const pad=confirm.getByRole('img',{name:'Suprafață de semnătură',exact:true})
  await drawSignature(pad)
  if(engine==='chromium')console.log('Warehouse and delivery signatures drawn with Chromium touch events')
  if(process.env.RB_SIGNATURE_SCREENSHOT)await page.screenshot({path:process.env.RB_SIGNATURE_SCREENSHOT})
  assert(await save.isDisabled())
  const exception=confirm.getByLabel('Excepție documentară',{exact:true})
  const signedCanvas=await pad.evaluate(canvas=>canvas.toDataURL())
  await exception.selectOption('document_unavailable')
  assert.equal(await pad.evaluate(canvas=>canvas.toDataURL()),signedCanvas,'A missing act preserves the signature')
  assert(await save.isEnabled(),'The signed confirmation can be saved with a missing act')
  await confirm.getByRole('status').getByText('Semnătură capturată',{exact:true}).waitFor({state:'attached'})
  await exception.selectOption('')
  assert.equal(await pad.evaluate(canvas=>canvas.toDataURL()),signedCanvas)
  assert(await save.isDisabled(),'Returning to the standard policy requires the act')
  const deliveryInput=confirm.getByLabel('Fișier act',{exact:true})
  await deliveryInput.setInputFiles(jpeg)
  await confirm.getByRole('img',{name:'Previzualizare act',exact:true}).waitFor()
  assert(await save.isDisabled())
  await confirm.getByRole('button',{name:'Rotește',exact:true}).click()
  await confirm.getByRole('button',{name:'Folosește actul',exact:true}).click()
  await confirm.getByRole('img',{name:'Act atașat',exact:true}).waitFor()
  await deliveryInput.setInputFiles(png)
  await confirm.getByRole('img',{name:'Previzualizare act',exact:true}).waitFor()
  await confirm.locator('.document-review').getByRole('button',{name:'Renunță',exact:true}).click()
  await confirm.getByRole('img',{name:'Act atașat',exact:true}).waitFor()
  const queueCounts=()=>page.evaluate(()=>new Promise((resolve,reject)=>{
    const open=indexedDB.open('routebridge-offline')
    open.onerror=()=>reject(open.error)
    open.onsuccess=()=>{
      const db=open.result
      const tx=db.transaction(['events','proofs','meta'],'readonly')
      const events=tx.objectStore('events').count()
      const proofs=tx.objectStore('proofs').count()
      const meta=tx.objectStore('meta').getAll()
      tx.oncomplete=()=>{
        db.close()
        resolve({events:events.result,proofs:proofs.result,sequences:meta.result.filter(row=>row.device).map(row=>row.seq)})
      }
      tx.onabort=()=>{db.close();reject(tx.error)}
    }
  }))
  const beforeFullStorage=await queueCounts()
  await page.evaluate(()=>{
    const original=IDBObjectStore.prototype.add
    window.proofWriteAttempts=0
    window.restoreProofWrites=()=>{IDBObjectStore.prototype.add=original}
    IDBObjectStore.prototype.add=function(...args){
      if(this.name==='proofs'&&args[0]?.attempt&&++window.proofWriteAttempts===2)
        throw new DOMException('Synthetic storage quota on the second proof','QuotaExceededError')
      return original.apply(this,args)
    }
  })
  await save.click()
  const quotaMessage='Spațiul alocat dovezilor în așteptare a fost atins.'
  await confirm.getByRole('alert').getByText(quotaMessage,{exact:false}).waitFor()
  assert.equal(await page.getByRole('alert').getByText(quotaMessage,{exact:false}).count(),1)
  assert(await confirm.isVisible())
  assert.equal(await page.evaluate(()=>{window.restoreProofWrites();return window.proofWriteAttempts}),2)
  assert.deepEqual(await queueCounts(),beforeFullStorage)
  console.log('Rolled back offline evidence, event and device sequence when storage filled during confirmation')
  await save.click()
  await confirm.waitFor({state:'hidden'})
  const saved=page.locator('.courier-stops summary').filter({hasText:'Salvat pe telefon'})
  await saved.waitFor()
  const atomicallySaved=await page.evaluate(()=>new Promise((resolve,reject)=>{
    const open=indexedDB.open('routebridge-offline')
    open.onerror=()=>reject(open.error)
    open.onsuccess=()=>{
      const db=open.result
      const tx=db.transaction(['events','proofs'],'readonly')
      const events=tx.objectStore('events').getAll()
      const proofs=tx.objectStore('proofs').getAll()
      tx.oncomplete=async()=>{
        const event=events.result.find(row=>row.payload.type==='DELIVERED'&&row.status==='LOCAL')
        const files=proofs.result.filter(row=>row.eventId===event?.id)
        db.close()
        try{
          const inspect=async file=>{
            const image=new Image()
            const url=URL.createObjectURL(new Blob([file.bytes],{type:file.mediaType}))
            try {
              image.src=url
              await image.decode()
              return {width:image.naturalWidth,height:image.naturalHeight,type:file.mediaType,bytes:file.bytes.byteLength}
            }finally{URL.revokeObjectURL(url)}
          }
          const loading=proofs.result.find(file=>file.loadingStop&&file.kind==='DOCUMENT')
          const delivery=files.find(file=>file.kind==='DOCUMENT')
          const receipt=files.find(file=>file.kind==='RECEIPT')
          const manifest=event?.payload.confirmation.files.find(file=>file.proof_id===delivery?.id)
          const signerProof=event?.payload.confirmation.files.find(file=>file.proof_id===receipt?.id)?.signer_commitment
          const digest=await crypto.subtle.digest('SHA-256',delivery.bytes)
          const matches=Array.from(new Uint8Array(digest),byte=>byte.toString(16).padStart(2,'0')).join('')===manifest?.sha256
          const signerInput=new TextEncoder().encode(`routebridge-receipt-signer-v1\n${receipt.signerNonce}\n${receipt.signerFirstName}\n${receipt.signerLastName}`)
          const signerDigest=await crypto.subtle.digest('SHA-256',signerInput)
          const signerMatches=Array.from(new Uint8Array(signerDigest),byte=>byte.toString(16).padStart(2,'0')).join('')===signerProof
          const eventText=JSON.stringify(event?.payload)
          const signerDataPrivate=[receipt.signerNonce,receipt.signerFirstName,receipt.signerLastName].every(value=>!eventText.includes(value))
          resolve({atomic:event?.payload.confirmation.files.length===2&&files.length===2,hashMatches:matches,
            signerMatches,signerDataPrivate,quantities:event?.payload.confirmed_items,
            loading:await inspect(loading),delivery:{id:delivery.id,...await inspect(delivery)}})
        }catch(error){reject(error)}
      }
    }
  }))
  assert(atomicallySaved.atomic&&atomicallySaved.hashMatches&&atomicallySaved.signerMatches&&atomicallySaved.signerDataPrivate)
  assert.deepEqual(atomicallySaved.quantities,confirmedItems)
  assert.deepEqual((await source('/v1/exchange/projections')).items,[])
  assert.equal(atomicallySaved.loading.type,'image/jpeg')
  assert.deepEqual([atomicallySaved.loading.width,atomicallySaved.loading.height],[1320,2200])
  assert(atomicallySaved.loading.bytes<png.buffer.length)
  assert.equal(atomicallySaved.delivery.type,'image/jpeg')
  assert.deepEqual([atomicallySaved.delivery.width,atomicallySaved.delivery.height],[1467,2200])
  assert(atomicallySaved.delivery.bytes<jpeg.buffer.length)
  assert(await page.getByRole('button',{name:/^Dovezi salvate pe telefon · 4$/}).isVisible())
  if(process.env.RB_PWA_SCREENSHOT)await page.screenshot({path:process.env.RB_PWA_SCREENSHOT})
  await page.goto('/?offline-reopen=1')
  await date.fill(day)
  await routeMap.getByText('Traseu descărcat',{exact:true}).waitFor()
  await verifyOfflineMap()
  console.log('Rendered the saved route without connectivity or WebGL, including after an offline reload')
  await saved.waitFor()
  if(process.env.RB_COURIER_MAP_SCREENSHOT)await routeMap.screenshot({path:process.env.RB_COURIER_MAP_SCREENSHOT})
  const documentId=atomicallySaved.delivery.id
  uploadFault={path:'/v1/proofs/'+documentId+'/content',mode:'cut',forwardedBytes:0,commits:0}
  const readDocument=()=>page.evaluate(id=>new Promise((resolve,reject)=>{
    const open=indexedDB.open('routebridge-offline')
    open.onerror=()=>reject(open.error)
    open.onsuccess=()=>{
      const db=open.result
      const query=db.transaction('proofs','readonly').objectStore('proofs').get(id)
      query.onsuccess=()=>{
        const file=query.result
        resolve(file?{size:file.bytes.byteLength,blocked:!!file.code}:null)
        db.close()
      }
      query.onerror=()=>{reject(query.error);db.close()}
    }
  }),documentId)
  const exportDay=()=>call(operator,'/v1/company/data/export',{method:'POST',data:{from:day,through:day}})
  const readDelivery=()=>call(operator,'/v1/deliveries/'+deliveryId+'/detail')
  const intact={size:atomicallySaved.delivery.bytes,blocked:false}
  const originalCache=await page.evaluate(async()=>(await caches.keys()).find(key=>key.startsWith('routebridge-shell-')))
  const workerResponse=await operator.get('/sw.js')
  assert(workerResponse.ok())
  const workerScript=await workerResponse.text()
  assert(originalCache&&workerScript.includes(originalCache))
  const newCache=originalCache+'-update-fixture'
  releasedWorker=workerScript.replace(originalCache,newCache)
  await context.clearCookies({name:'RB_SESSION'})
  await page.close()
  await startGateway(port)
  page=await context.newPage()
  await page.goto('/?reauthentication=1')
  await button('Curier 1').waitFor()
  await page.evaluate(async()=>{const registration=await navigator.serviceWorker.ready;await registration.update()})
  await page.waitForFunction(async keys=>{
    const current=await caches.keys()
    return current.includes(keys.next)&&!current.includes(keys.previous)&&!!navigator.serviceWorker.controller
  },{next:newCache,previous:originalCache})
  assert.deepEqual(await readDocument(),intact)
  assert.equal((await exportDay()).attempts.length,0)
  await button('Curier 1').click()
  await page.getByLabel('Zi operațională',{exact:true}).fill(day)
  const retry=page.getByRole('button',{name:'Sincronizează',exact:true})
  console.log('Preserved the pending confirmation across a service worker update and same-account reauthentication')
  const synchronized=page.locator('.courier-stops summary').filter({hasText:'Sincronizat'})
  await synchronized.click()
  await page.locator('.courier-stops').getByText('Dovezi în curs de sincronizare',{exact:true}).waitFor()
  await page.getByRole('alert').getByText('Conexiunea nu este disponibilă.',{exact:true}).waitFor()
  assert(uploadFault.forwardedBytes>0&&uploadFault.forwardedBytes<atomicallySaved.delivery.bytes)
  const partial=await exportDay()
  assert.equal(partial.attempts.length,1)
  assert.equal(partial.cash.length,1)
  assert.equal(partial.proofs.filter(proof=>proof.id===documentId).length,0)
  assert.equal((await readDelivery()).allocation.documentation_status,'pending')
  assert.deepEqual(await readDocument(),intact)
  for(const [revision,stage] of [[3,'loaded'],[4,'en_route'],[5,'at_stop']])
    await consumeProjection(source,otherSource,external,revision,stage)
  await consumeProjection(source,otherSource,external,6,'delivered','pending')

  uploadFault.mode='hold'
  await retry.click()
  for(let attempt=0;attempt<50&&!uploadFault.commits;attempt++)await new Promise(resolve=>setTimeout(resolve,100))
  assert(uploadFault.commits>0,'The server never acknowledged the retried file')
  assert.equal((await exportDay()).proofs.filter(proof=>proof.id===documentId).length,1)
  assert.deepEqual(await readDocument(),intact)
  await page.getByRole('alert').getByText('Serverul răspunde prea lent. Încearcă din nou.',{exact:true}).waitFor({timeout:45000})
  assert.deepEqual(await readDocument(),intact)
  uploadFault.mode='pass'
  await retry.click()
  await page.getByRole('button',{name:/^Dovezi salvate pe telefon ·/}).waitFor({state:'hidden'})
  await page.locator('.courier-stops').getByText('Dovezi complete',{exact:true}).waitFor({timeout:8000})
  assert.equal(await readDocument(),null)
  assert.equal((await readDelivery()).allocation.documentation_status,'complete')
  await consumeProjection(source,otherSource,external,7,'delivered','complete')
  assert.deepEqual((await source('/v1/exchange/projections')).items,[])
  console.log('Recovered from an interrupted request body and a committed upload without a client acknowledgment')

  let data
  for(let attempt=0;attempt<40;attempt++){
    data=await exportDay()
    if(data.proofs.length===4)break
    await new Promise(resolve=>setTimeout(resolve,250))
  }
  assert.equal(data.attempts.length,1)
  assert.equal(data.cash.length,1)
  assert.equal(data.proofs.length,4)
  assert.equal(data.proofs.filter(proof=>proof.id===documentId).length,1)
  assert.equal(data.proofs.filter(proof=>proof.kind==='DOCUMENT').length,2)
  assert.equal(data.proofs.filter(proof=>proof.loading_stop_id).length,1)
  const warehouseProofs=data.proofs.filter(proof=>proof.kind==='HANDOVER')
  assert.equal(warehouseProofs.length,1)
  assert(warehouseProofs[0].loading_route_id)
  assert.equal(warehouseProofs[0].signer_role,'warehouse_sender')
  assert.equal(warehouseProofs[0].signer_first_name,'Victor')
  assert.equal(warehouseProofs[0].signer_last_name,'Morar')
  assert.equal(data.proofs.find(proof=>proof.kind==='RECEIPT')?.signer_last_name,'Țurcanu')
  assert.equal(data.proofs.find(proof=>proof.kind==='RECEIPT')?.signer_first_name,'Ana-Maria')
  assert.equal(data.cash[0].amount_minor,35000)
  assert.equal(data.cash[0].payment_method,'CASH')
  assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth))
  await verifyDeliveryHistory(day,external)
  await page.getByRole('combobox',{name:'Limbă',exact:true}).selectOption('ru')
  await page.getByRole('heading',{name:'Мой маршрут',exact:true}).waitFor()
  assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth))
  console.log(`${engine}: mapped order, automatic and manual planning, offline signature and quantities, and ordered source revisions passed`)
}finally{
  for(const client of sources)await client.dispose()
  await operator.dispose()
  await browser.close()
  await stopGateway()
}
