import {useEffect,useState} from 'react'
export class ApiError extends Error {
  constructor(public status:number,public code:string,public details:Record<string,unknown> = {}) { super(code) }
}
let csrf:Promise<{header:string;token:string}>|undefined
let sessionScope:string|null=null
export function setSessionScope(scope:string|null) { sessionScope=scope }

export async function withRequestTimeout<T>(send:(signal:AbortSignal)=>Promise<T>,milliseconds=15000,signal?:AbortSignal|null):Promise<T> {
  const controller=new AbortController()
  const abort=()=>controller.abort()
  if(signal?.aborted)abort()
  signal?.addEventListener('abort',abort,{once:true})
  const timer=window.setTimeout(()=>controller.abort(),milliseconds)
  try{return await send(controller.signal)}
  catch(error){
    if(controller.signal.aborted&&!signal?.aborted)throw new ApiError(504,'REQUEST_TIMED_OUT')
    throw error
  }finally{
    window.clearTimeout(timer)
    signal?.removeEventListener('abort',abort)
  }
}

function token() {
  csrf ??= withRequestTimeout(signal=>fetch('/v1/session/csrf',{cache:'no-store',signal}).then(async res=>{
    if (!res.ok) throw new ApiError(res.status,'CSRF_UNAVAILABLE')
    return res.json()
  }),12000).catch(error=>{csrf=undefined;throw error})
  return csrf
}

function sessionGatewayFailure(response:Response) {
  const type=response.headers.get('content-type')||''
  return [502,503,504].includes(response.status)&&!/[+/]json(?:\s*;|$)/i.test(type)
}

async function retrySessionRead(send:(signal:AbortSignal)=>Promise<Response>,signal:AbortSignal) {
  const retryDelays=[250,500]
  for(let attempt=0;;attempt++){
    const delay=retryDelays[attempt]
    let response:Response|undefined
    try{response=await send(signal)}
    catch(error){
      if(signal.aborted||!(error instanceof TypeError))throw error
      if(delay===undefined)throw new ApiError(503,'SESSION_UNAVAILABLE')
    }
    if(response){
      if(delay===undefined||!sessionGatewayFailure(response))return response
      void response.body?.cancel().catch(()=>undefined)
    }
    await new Promise<void>((resolve,reject)=>{
      if(signal.aborted){reject(signal.reason);return}
      const abort=()=>{window.clearTimeout(timer);reject(signal.reason)}
      const timer=window.setTimeout(()=>{signal.removeEventListener('abort',abort);resolve()},delay)
      signal.addEventListener('abort',abort,{once:true})
    })
  }
}

export async function apiResponse(path:string, init:RequestInit={}):Promise<Response> {
  const headers = new Headers(init.headers)
  if(sessionScope&&path.startsWith('/v1/')&&!path.startsWith('/v1/session')&&!path.startsWith('/v1/invitations/')
    &&!headers.has('X-RouteBridge-Scope'))headers.set('X-RouteBridge-Scope',sessionScope)
  const method=init.method?.toUpperCase()||'GET'
  if (!['GET','HEAD'].includes(method)) {
    const current = await token()
    headers.set(current.header,current.token)
  }
  const send=(signal?:AbortSignal|null)=>fetch(path,{...init,headers,cache:'no-store',credentials:'same-origin',signal})
  const sessionRead=method==='GET'&&(path==='/v1/session'||path==='/v1/session/mfa')
  const response=sessionRead?await withRequestTimeout(signal=>retrySessionRead(send,signal),6500,init.signal):await send(init.signal)
  if (!response.ok) {
    const problem=await response.json().catch(()=>({}))
    const code=problem.code || (sessionRead&&sessionGatewayFailure(response)?'SESSION_UNAVAILABLE':'HTTP_'+response.status)
    if (response.status===401 || response.status===403) csrf=undefined
    if(code==='OFFLINE_SCOPE_CHANGED')window.dispatchEvent(new Event('routebridge:scope-changed'))
    else if ((response.status===401&&code!=='CRM_REAUTH_REQUIRED'||['MFA_REQUIRED','TEAM_ACCESS_CHANGED'].includes(code))&&!path.startsWith('/v1/session'))
      window.dispatchEvent(new Event('routebridge:unauthorized'))
    throw new ApiError(response.status,code,problem.details)
  }
  return response
}
export async function api<T>(path:string, init:RequestInit={}):Promise<T> {
  const response=await apiResponse(path,init)
  return response.status===204 ? undefined as T : response.json()
}
export function post<T>(path:string,body:unknown,key?:string,extra?:HeadersInit,signal?:AbortSignal) {
  const headers=new Headers(extra)
  headers.set('Content-Type','application/json')
  if (key) headers.set('Idempotency-Key',key)
  return api<T>(path,{method:'POST',headers,body:JSON.stringify(body),signal})
}
export const signedOutKey='rb-signed-out'
const logoutComplete='complete'
let sessionOperation=Promise.resolve()
function withSession(action:()=>Promise<void>) {
  const result=sessionOperation.then(async()=>{
    if(navigator.locks)await navigator.locks.request('routebridge-session',action)
    else await action()
  })
  sessionOperation=result.then(()=>undefined,()=>undefined)
  return result
}
export function authenticate(username:string,password:string) {
  const signedOut=localStorage.getItem(signedOutKey)
  return withSession(async()=>{
    csrf=undefined
    await api('/v1/session/login',{method:'POST',body:new URLSearchParams({username,password})})
    csrf=undefined
    const current=localStorage.getItem(signedOutKey)
    if(current===signedOut||current===logoutComplete)localStorage.removeItem(signedOutKey)
  })
}
export function finishPendingLogout():Promise<void> {
  const pending=localStorage.getItem(signedOutKey)
  if(!navigator.onLine||!pending||pending===logoutComplete)return Promise.resolve()
  return withSession(async()=>{
    if(localStorage.getItem(signedOutKey)!==pending)return
    csrf=undefined
    try {
      await api('/v1/session/logout',{method:'POST'})
      if(localStorage.getItem(signedOutKey)===pending)localStorage.setItem(signedOutKey,logoutComplete)
    } finally {csrf=undefined}
  })
}
export function signOut() {
  localStorage.setItem(signedOutKey,crypto.randomUUID())
  return finishPendingLogout()
}
export function useQuery<T>(path:string|null,revision=0,pollMs=0) {
  const [state,set]=useState<{path:string|null;data?:T;error?:unknown;loading:boolean}>({path:null,loading:true})
  const [poll,setPoll]=useState(0)
  useEffect(()=>{
    if (!path) return
    const controller=new AbortController()
    const timeout=pollMs?window.setTimeout(()=>{
      controller.abort()
      set(old=>({...old,loading:false,error:new ApiError(504,'REQUEST_TIMED_OUT')}))
    },10000):undefined
    set(old=>old.path===path?{...old,loading:true,error:pollMs?old.error:undefined}:{path,loading:true})
    api<T>(path,{signal:controller.signal}).then(data=>{
      if (!controller.signal.aborted) set({path,data,loading:false})
    }).catch(error=>{
      if (!controller.signal.aborted) set(old=>({path,data:old.path===path?old.data:undefined,error,loading:false}))
    }).finally(()=>clearTimeout(timeout))
    return ()=>{
      clearTimeout(timeout)
      controller.abort()
    }
  },[path,revision,pollMs,poll])
  useEffect(()=>{
    if (!path||!pollMs||state.path!==path||state.loading) return
    const check=()=>{
      if (navigator.onLine&&document.visibilityState==='visible') setPoll(value=>value+1)
    }
    const timer=setTimeout(check,pollMs)
    window.addEventListener('online',check)
    document.addEventListener('visibilitychange',check)
    return ()=>{
      clearTimeout(timer)
      window.removeEventListener('online',check)
      document.removeEventListener('visibilitychange',check)
    }
  },[path,pollMs,poll,revision,state.path,state.loading])
  return path===state.path?state:{data:undefined,error:undefined,loading:!!path}
}
export function dateToday(zone='Europe/Chisinau') {
  const parts=new Intl.DateTimeFormat('en-CA',{timeZone:zone,year:'numeric',month:'2-digit',day:'2-digit'}).formatToParts()
  const get=(name:string)=>parts.find(p=>p.type===name)?.value
  return [get('year'),get('month'),get('day')].join('-')
}
export function addDays(date:string, days:number) {
  const value=new Date(date+'T12:00:00Z')
  value.setUTCDate(value.getUTCDate()+days)
  return value.toISOString().slice(0,10)
}
export function displayTime(value:string, locale:string, zone:string) {
  return new Intl.DateTimeFormat(locale,{hour:'2-digit',minute:'2-digit',timeZone:zone,hourCycle:'h23'}).format(new Date(value))
}
export const money=(minor:number,lang:string,currency='MDL')=>new Intl.NumberFormat(lang,{style:'currency',currency,currencyDisplay:'code'}).format(minor/100)
export function safeLinkPhone(phone:string) { return 'tel:'+phone.replace(/[^+0-9]/g,'') }

