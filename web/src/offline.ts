import type {CollectedPayment,PaymentMethod,Profile,Route,Stop} from './types'
import {api,ApiError,post,signedOutKey} from './api'
export type EventType='DOWNLOADED'|'ACCEPTED'|'LOADED'|'SERVICE_STARTED'|'DELIVERED'|'FAILED'|'RESCHEDULED'
type EventPayload={event_id:string;route_id:string;route_version:number;type:EventType;occurred_at:string;sequence:number;
  stop_id?:string;delivery_id?:string;attempt_id?:string;cash_minor?:number;currency?:string;payment_method?:PaymentMethod;reason?:string}
export type LocalEvent={id:string;scope:string;payload:EventPayload;status:'LOCAL'|'ACCEPTED'|'RECONCILE'|'REJECTED';code?:string;applied?:boolean}
export type ProofKind='PHOTO'|'SIGNATURE'|'DOCUMENT'|'RECEIPT'
type ProofTarget={attempt:string;loadingRoute?:never}|{loadingRoute:string;attempt?:never}
type ProofDetails={id:string;eventId?:string;kind:ProofKind;image:Blob;signerFirstName?:string;signerLastName?:string}
type ProofDraft=ProofTarget&ProofDetails
export type LocalProof=ProofDetails&{attempt?:string;loadingRoute?:string;scope:string;savedAt:number;code?:string}
type StoredProof=LocalProof|(Omit<LocalProof,'image'>&{bytes:ArrayBuffer;mediaType:string})
type Metadata={key:string;profile?:Profile;routes?:Route[];date?:string;until?:number;seq?:number;device?:string}
const routeCacheLifetime=36_000_000
export type RouteCopy={items:Route[];receivedAt:number;cached:boolean}
let opening:Promise<IDBDatabase>|undefined
function database() {
  opening ??=new Promise((resolve,reject)=>{
    // Older tabs must reload before reading the new kinds and route-level proof targets.
    const request=indexedDB.open('routebridge-offline',4)
    let blocked=false
    request.onupgradeneeded=event=>{
      const db=request.result
      if(event.oldVersion<1){
        db.createObjectStore('meta',{keyPath:'key'})
        db.createObjectStore('events',{keyPath:'id'}).createIndex('scope','scope')
      }
      if(event.oldVersion<2)db.createObjectStore('proofs',{keyPath:'id'}).createIndex('scope','scope')
    }
    request.onerror=()=>{if(!blocked)opening=undefined;reject(request.error)}
    request.onsuccess=()=>{
      const db=request.result
      if(blocked){db.close();return}
      db.onversionchange=()=>{db.close();opening=undefined}
      resolve(db)
    }
    request.onblocked=()=>{blocked=true;opening=undefined;reject(new Error('LOCAL_DB_BLOCKED'))}
  })
  return opening
}
function request<T>(query:IDBRequest<T>) {
  return new Promise<T>((resolve,reject)=>{query.onsuccess=()=>resolve(query.result);query.onerror=()=>reject(query.error)})
}
function done(tx:IDBTransaction) {
  return new Promise<void>((resolve,reject)=>{
    tx.oncomplete=()=>resolve()
    tx.onabort=tx.onerror=()=>reject(tx.error||new Error('LOCAL_WRITE_FAILED'))
  })
}
function scope(p:Profile) {return p.tenant_id+':'+p.user.id}
async function meta(key:string) {
  const db=await database()
  return (await request(db.transaction('meta','readonly').objectStore('meta').get(key))) as Metadata|undefined
}
export async function remember(p:Profile) {
  if(p.role!=='DRIVER'){await forgetProfile();return}
  const db=await database()
  const tx=db.transaction('meta','readwrite'),complete=done(tx),store=tx.objectStore('meta')
  const previous=(await request(store.get('active')) as Metadata|undefined)?.profile
  if(!localStorage.getItem(signedOutKey)) {
    if(previous&&scope(previous)!==scope(p))store.delete('routes:'+scope(previous))
    store.put({key:'active',profile:p,until:Date.now()+routeCacheLifetime})
  }
  await complete
}
export async function cachedProfile() {
  const db=await database()
  const tx=db.transaction('meta','readwrite'),complete=done(tx),store=tx.objectStore('meta')
  const row=(await request(store.get('active'))) as Metadata|undefined
  const valid=row?.until!=null&&row.until>Date.now()
  if(row&&!valid) {
    store.delete('active')
    if(row.profile)store.delete('routes:'+scope(row.profile))
  }
  await complete
  return valid?row.profile:undefined
}
export async function forgetProfile(p?:Profile) {
  const db=await database()
  const tx=db.transaction('meta','readwrite'),complete=done(tx),store=tx.objectStore('meta')
  const previous=(await request(store.get('active')) as Metadata|undefined)?.profile
  store.delete('active')
  if(previous)store.delete('routes:'+scope(previous))
  if(p)store.delete('routes:'+scope(p))
  await complete
}
export async function saveRoutes(p:Profile,date:string,routes:Route[],receivedAt:number) {
  const db=await database()
  const tx=db.transaction('meta','readwrite'),complete=done(tx),store=tx.objectStore('meta')
  const active=(await request(store.get('active'))) as Metadata|undefined
  if(active?.profile&&scope(active.profile)===scope(p)) {
    const key='routes:'+scope(p),until=routeCopyExpiresAt(receivedAt)
    const previous=(await request(store.get(key))) as Metadata|undefined
    if(!localStorage.getItem(signedOutKey)) {
      if((previous?.until??0)<=until)store.put({key,date,routes,until})
      if((active.until??0)<until)store.put({...active,until})
    }
  }
  await complete
}
export async function cachedRoutes(p:Profile,date:string):Promise<RouteCopy|'expired'|undefined> {
  const db=await database()
  const tx=db.transaction('meta','readwrite'),complete=done(tx),store=tx.objectStore('meta')
  const key='routes:'+scope(p)
  const row=(await request(store.get(key))) as Metadata|undefined
  const expired=row!=null&&(row.until??0)<=Date.now()
  if(expired)store.delete(key)
  await complete
  if(row?.date!==date)return
  if(expired)return 'expired'
  if(row.routes&&row.until)return {items:row.routes,receivedAt:row.until-routeCacheLifetime,cached:true}
}
export function routeCopyExpiresAt(receivedAt:number) { return receivedAt+routeCacheLifetime }
export function routeCopyExpired(receivedAt:number) { return routeCopyExpiresAt(receivedAt)<=Date.now() }
export async function eventsOf(p:Profile) {
  const db=await database()
  const rows=await request(db.transaction('events','readonly').objectStore('events').index('scope').getAll(scope(p))) as LocalEvent[]
  return rows.sort((a,b)=>a.payload.sequence-b.payload.sequence)
}

export async function rememberAppliedEvents(p:Profile,routes:Route[]) {
  const applied=new Set(routes.flatMap(route=>route.stops.map(stop=>stop.reconciled_event_id).filter((id):id is string=>!!id)))
  if(!applied.size)return
  const db=await database(),tx=db.transaction('events','readwrite'),complete=done(tx),store=tx.objectStore('events')
  for(const id of applied){
    const row=await request(store.get(id)) as LocalEvent|undefined
    if(row?.scope===scope(p)&&row.status==='RECONCILE'&&!row.applied)store.put({...row,applied:true})
  }
  await complete
}

export async function proofsOf(p:Profile) {
  const db=await database()
  const rows=await request(db.transaction('proofs','readonly').objectStore('proofs').index('scope').getAll(scope(p))) as StoredProof[]
  return rows.sort((a,b)=>a.savedAt-b.savedAt).map(row=>{
    if('image' in row)return row
    const {bytes,mediaType,...proof}=row
    return {...proof,image:new Blob([bytes],{type:mediaType})}
  })
}

export async function saveProof(p:Profile,draft:ProofDraft) {
  const signed=draft.kind==='SIGNATURE'||draft.kind==='RECEIPT'
  const maxSize=(signed?1:5)*1024**2
  if(!['image/jpeg','image/png'].includes(draft.image.type)||(signed&&draft.image.type!=='image/png'))
    throw new Error('INVALID_PROOF_TYPE')
  if(draft.image.size<8||draft.image.size>maxSize)throw new Error('LOCAL_PROOF_SIZE')
  const {image,...metadata}=draft
  // Copy bytes before the transaction. A browser-managed File can lose its backing data.
  const bytes=await image.arrayBuffer().catch(()=>{throw new Error('LOCAL_PROOF_READ_FAILED')})
  const db=await database(),owner=scope(p)
  const tx=db.transaction(['meta','events','proofs'],'readwrite'),complete=done(tx),store=tx.objectStore('proofs')
  const active=(await request(tx.objectStore('meta').get('active')) as Metadata|undefined)?.profile
  const event=draft.eventId?await request(tx.objectStore('events').get(draft.eventId)) as LocalEvent|undefined:undefined
  const existing=await request(store.index('scope').getAll(owner)) as StoredProof[]
  if(!active||scope(active)!==owner||localStorage.getItem(signedOutKey))throw new Error('OFFLINE_SCOPE_CHANGED')
  if(draft.eventId&&(!event||event.scope!==owner||(draft.loadingRoute
    ?event.payload.route_id!==draft.loadingRoute||event.payload.type!=='LOADED':event.payload.attempt_id!==draft.attempt)))
    throw new Error('LOCAL_PROOF_EVENT_MISSING')
  if(existing.some(item=>item.id===draft.id)){await complete;return}
  if(existing.filter(item=>item.attempt===draft.attempt&&item.loadingRoute===draft.loadingRoute).length>=4)throw new Error('PROOF_LIMIT')
  if(existing.length>=100||existing.reduce((total,item)=>total+('image' in item?item.image.size:item.bytes.byteLength),0)+bytes.byteLength>50*1024**2)
    throw new Error('LOCAL_PROOF_LIMIT')
  store.add({...metadata,bytes,mediaType:image.type,scope:owner,savedAt:Date.now()} satisfies StoredProof)
  try {await complete}
  catch(error) {
    if(error instanceof DOMException&&error.name==='QuotaExceededError')throw new Error('LOCAL_PROOF_LIMIT')
    throw error
  }
}

export async function changeLocalProof(p:Profile,id:string,action:'REMOVE'|'RETRY'|'BLOCK',code?:string) {
  const db=await database(),tx=db.transaction('proofs','readwrite'),complete=done(tx),store=tx.objectStore('proofs')
  const entry=await request(store.get(id)) as StoredProof|undefined
  if(entry?.scope===scope(p)) {
    if(action==='REMOVE')store.delete(id)
    else store.put({...entry,code:action==='BLOCK'?code:undefined})
  }
  await complete
}
export async function enqueue(p:Profile,route:Route,type:EventType,extra:{stop?:Stop;reason?:string;payment?:CollectedPayment}={}) {
  const current=await database()
  const tx=current.transaction(['meta','events'],'readwrite'),complete=done(tx)
  const store=tx.objectStore('meta'),events=tx.objectStore('events')
  const foreign=scope(p),nextKey='device:'+foreign
  const active=(await request(store.get('active')) as Metadata|undefined)?.profile
  const existing=await request(store.get(nextKey)) as Metadata|undefined
  if(type==='DOWNLOADED'){
    const prior=await request(events.index('scope').getAll(foreign)) as LocalEvent[]
    if(prior.some(e=>e.payload.route_id===route.id&&e.payload.route_version===route.version&&e.payload.type===type)){
      await complete;return
    }
  }
  const device=existing?.device||crypto.randomUUID()
  const seq=(existing?.seq||0)+1
  const id=crypto.randomUUID()
  const payload:EventPayload={event_id:id,route_id:route.id,route_version:route.version,type,sequence:seq,occurred_at:new Date().toISOString()}
  if(extra.stop) {
    payload.stop_id=extra.stop.id
    payload.delivery_id=extra.stop.delivery_id
    if(type!=='SERVICE_STARTED')payload.attempt_id=crypto.randomUUID()
  }
  if(extra.reason)payload.reason=extra.reason
  if(extra.payment) {
    payload.cash_minor=extra.payment.amount
    payload.currency=extra.stop?.currency||'MDL'
    payload.payment_method=extra.payment.method
  }
  if(!active||scope(active)!==foreign||localStorage.getItem(signedOutKey))throw new Error('OFFLINE_SCOPE_CHANGED')
  store.put({key:nextKey,device,seq})
  events.put({id,scope:foreign,payload,status:'LOCAL'} satisfies LocalEvent)
  await complete
}
const syncing=new Map<string,Promise<number>>()
export function flush(p:Profile) {
  const id=scope(p), prior=syncing.get(id)
  if(prior)return prior
  const process=flushQueue(p).finally(()=>syncing.delete(id))
  syncing.set(id,process)
  return process
}
async function flushQueue(p:Profile) {
  if(!navigator.onLine||localStorage.getItem(signedOutKey))return 0
  const headers={'X-RouteBridge-Scope':scope(p)}
  const pending=(await eventsOf(p)).filter(row=>row.status==='LOCAL')
  const device=pending.length?(await meta('device:'+scope(p)))?.device:undefined
  if(pending.length&&!device)throw new Error('LOCAL_DEVICE_MISSING')
  const count=50
  for(let i=0;i<pending.length;i+=count){
    if(localStorage.getItem(signedOutKey))return i
    const batch=pending.slice(i,i+count)
    const result=await post<{items:{event_id:string;status:LocalEvent['status'];code?:string}[]}>('/v1/driver/event-batches',
      {device_id:device,events:batch.map(row=>row.payload)},crypto.randomUUID(),headers)
    const db=await database()
    const tx=db.transaction('events','readwrite'),complete=done(tx)
    const store=tx.objectStore('events')
    for (const row of result.items) {
      const entry=batch.find(item=>item.id===row.event_id)
      if(entry&&['ACCEPTED','RECONCILE','REJECTED'].includes(row.status))store.put({...entry,status:row.status,code:row.code})
    }
    await complete
  }
  await sendProofs(p,headers)
  return pending.length
}

async function sendProofs(p:Profile,headers:Record<string,string>) {
  const queue=(await proofsOf(p)).filter(item=>!item.code)
  if(!queue.length)return
  const events=new Map((await eventsOf(p)).map(event=>[event.id,event]))
  for(const proof of queue){
    if(!navigator.onLine||localStorage.getItem(signedOutKey))return
    const event=proof.eventId?events.get(proof.eventId):undefined
    if(event?.status==='LOCAL')continue
    if((proof.eventId&&!event)||event?.status==='REJECTED'||proof.loadingRoute&&event?.status==='RECONCILE') {
      await changeLocalProof(p,proof.id,'BLOCK',event?.code||'LOCAL_PROOF_EVENT_MISSING')
      continue
    }
    const target=proof.loadingRoute?{loading_route_id:proof.loadingRoute}:
      event?.status==='RECONCILE'?{reconciliation_event_id:event.id}:{attempt_id:proof.attempt}
    try {
      const intent=await post<{upload_url:string}>('/v1/proofs/upload-intents',{
        ...target,proof_id:proof.id,kind:proof.kind,media_type:proof.image.type,size_bytes:proof.image.size,
        ...(proof.kind==='RECEIPT'&&{signer_first_name:proof.signerFirstName,signer_last_name:proof.signerLastName})
      },undefined,headers)
      if(localStorage.getItem(signedOutKey))return
      await api(intent.upload_url,{method:'PUT',headers:{...headers,'Content-Type':proof.image.type},body:proof.image})
      await changeLocalProof(p,proof.id,'REMOVE')
    }catch(error){
      if(error instanceof ApiError&&error.code==='PROOF_ERASURE_QUEUED')await changeLocalProof(p,proof.id,'REMOVE')
      else if(error instanceof ApiError&&error.status<500&&![401,403,408,425,429].includes(error.status)&&
         !['OFFLINE_SCOPE_CHANGED','UPLOAD_INTENT_EXPIRED'].includes(error.code))await changeLocalProof(p,proof.id,'BLOCK',error.code)
      else throw error
    }
  }
}

