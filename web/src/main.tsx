import {lazy,Suspense,useEffect,useRef,useState,type FormEvent} from 'react'
import {createRoot} from 'react-dom/client'
import {AccessLayout} from './AccessLayout'
import {AuthenticatorPrompt,type AuthenticatorStep} from './AuthenticatorPrompt'
import {api,ApiError,authenticate,finishPendingLogout,setSessionScope,signedOutKey,signOut} from './api'
import {Failure,Loading} from './components'
import {LanguageContext,useLanguage,type Language} from './i18n'
import {cachedProfile,forgetProfile,remember} from './offline'
import {Courier} from './Courier'
import {InvitationFlow} from './InvitationFlow'
import type {Profile} from './types'
import '@fontsource-variable/ibm-plex-sans/wght.css'
import './styles.css'

const Workspace=lazy(()=>import('./Workspace').then(module=>({default:module.Workspace})))
const getLanguage=():Language=>localStorage.getItem('rb-language')==='ru'?'ru':'ro'
const allowDemo=import.meta.env.DEV||import.meta.env.VITE_DEMO_LOGIN==='true'
const invitationFromHash=()=>new URLSearchParams(location.hash.slice(1)).get('invite')

function App() {
  const [language,setLanguage]=useState<Language>(getLanguage)
  const [profile,setProfile]=useState<Profile|null|undefined>()
  const [mfa,setMfa]=useState<AuthenticatorStep|null>(null)
  const [invite,setInvite]=useState(invitationFromHash)
  const [error,setError]=useState<unknown>()
  const restoration=useRef(0)
  const restorationRequest=useRef<AbortController|null>(null)
  function showProfile(next:Profile|null) {
    setSessionScope(next?next.tenant_id+':'+next.user.id:null)
    if(!localStorage.getItem('rb-language')){
      setLanguage(next?.memberships.find(company=>company.id===next.tenant_id)?.language||'ro')
    }
    setProfile(next)
  }
  async function apply(next:Profile,current:()=>boolean) {
    if(!current())return
    await remember(next).catch(()=>undefined)
    if(current()){setMfa(null);setError(undefined);showProfile(next)}
  }
  async function restore() {
    const generation=++restoration.current
    restorationRequest.current?.abort()
    const request=new AbortController()
    restorationRequest.current=request
    const {signal}=request
    const current=()=>generation===restoration.current&&!localStorage.getItem(signedOutKey)
    if(localStorage.getItem(signedOutKey)){
      setMfa(null);showProfile(null)
      await forgetProfile().catch(()=>undefined)
      await finishPendingLogout().catch(()=>undefined)
      return
    }
    if(!navigator.onLine){
      const existing=await cachedProfile().catch(()=>undefined)
      if(current())showProfile(existing||null)
      return
    }
    try {await apply(await api<Profile>('/v1/session',{signal}),current)}
    catch(e){
      if(!current())return
      if(e instanceof ApiError&&[401,403].includes(e.status)){
        await forgetProfile().catch(()=>undefined)
        if(!current())return
        setMfa(null)
        setError(e.code==='TEAM_ACCESS_CHANGED'?e:undefined)
        if(e.code==='MFA_REQUIRED'){
          try{
            const challenge=await api<{state:string}>('/v1/session/mfa',{signal})
            if(!current())return
            if(challenge.state==='ENROLL'||challenge.state==='VERIFY')setMfa(challenge.state)
            else if(challenge.state==='READY'){await apply(await api<Profile>('/v1/session',{signal}),current);return}
            else setError(new ApiError(401,'MFA_PASSWORD_REQUIRED'))
          }catch(failure){if(current())setError(failure)}
        }
        if(current())showProfile(null)
        return
      }
      const existing=await cachedProfile().catch(()=>undefined)
      if(!current())return
      if(existing)showProfile(existing)
      else{setError(e);showProfile(null)}
    }
  }
  useEffect(()=>{
    document.documentElement.lang=language
  },[language])
  function chooseLanguage(value:Language) {
    localStorage.setItem('rb-language',value)
    setLanguage(value)
  }
  useEffect(()=>{
    const unauthorized=()=>void restore()
    const changedScope=()=>{setSessionScope(null);setProfile(undefined);void restore()}
    const changed=(event:StorageEvent)=>{
      if(event.key===signedOutKey&&(!event.newValue||!event.oldValue))void restore()
    }
    const reconnected=()=>void finishPendingLogout().catch(()=>undefined)
    const visible=()=>{if(document.visibilityState==='visible')reconnected()}
    const restored=(event:PageTransitionEvent)=>{if(event.persisted)void restore()}
    addEventListener('routebridge:unauthorized',unauthorized)
    addEventListener('routebridge:scope-changed',changedScope)
    addEventListener('storage',changed)
    addEventListener('online',reconnected)
    addEventListener('pageshow',restored)
    document.addEventListener('visibilitychange',visible)
    void restore()
    return ()=>{
      restoration.current++
      restorationRequest.current?.abort()
      removeEventListener('routebridge:unauthorized',unauthorized)
      removeEventListener('routebridge:scope-changed',changedScope)
      removeEventListener('storage',changed)
      removeEventListener('online',reconnected)
      removeEventListener('pageshow',restored)
      document.removeEventListener('visibilitychange',visible)
    }
  },[])
  useEffect(()=>{
    const read=()=>{
      const token=invitationFromHash()
      if(token){
        setInvite(token)
        history.replaceState(history.state,'',location.pathname+location.search)
      }
    }
    read()
    addEventListener('hashchange',read)
    return ()=>removeEventListener('hashchange',read)
  },[])
  async function login(email:string,password:string) {
    setError(undefined)
    await authenticate(email,password)
    await restore()
  }
  async function logout() {
    const remote=signOut().catch(()=>undefined)
    restoration.current++
    restorationRequest.current?.abort()
    setError(undefined);setMfa(null);showProfile(null)
    await forgetProfile(profile||undefined).catch(()=>undefined)
    await remote
  }
  function finishInvitation() {
    setInvite(null)
    setError(undefined)
    setSessionScope(null)
    setProfile(undefined)
    void restore()
  }
  const retrySession=()=>{
    setError(undefined)
    setProfile(undefined)
    void restore()
  }
  return <LanguageContext.Provider value={language}>{invite?
    <InvitationFlow key={invite} token={invite} language={language} onLanguage={chooseLanguage}
      onExit={()=>{setInvite(null);void restore()}} onFinished={finishInvitation}/>:
    profile===undefined?<div className="standalone-loading"><Loading/></div>:
    profile===null?<Login error={error} onLogin={login} language={language} onLanguage={chooseLanguage}
      mfa={mfa} onVerified={restore} onRetrySession={retrySession} onCancel={()=>void logout()}/>:
    profile.role==='DRIVER'?<Courier key={profile.tenant_id+profile.user.id} profile={profile} language={language}
      onLanguage={chooseLanguage} onLogout={()=>void logout()} onTenant={()=>void restore()}/>:
    <Suspense fallback={<Loading/>}><Workspace key={profile.tenant_id} profile={profile} language={language} onLanguage={chooseLanguage}
      onLogout={()=>void logout()} onProfileChange={()=>void restore()}/></Suspense>}</LanguageContext.Provider>
}

function Login({error:initialError,onLogin,language,onLanguage,mfa,onVerified,onRetrySession,onCancel}:{error:unknown;
  onLogin:(e:string,p:string)=>Promise<void>;language:Language;onLanguage:(x:Language)=>void;
  mfa:AuthenticatorStep|null;onVerified:()=>Promise<void>;onRetrySession:()=>void;onCancel:()=>void}) {
  const {l}=useLanguage()
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  async function run(email:string,password:string) {
    setError(undefined);setBusy(true)
    try{await onLogin(email,password)}catch(e){setError(e)}finally{setBusy(false)}
  }
  function submit(e:FormEvent<HTMLFormElement>) {
    e.preventDefault()
    const form=new FormData(e.currentTarget)
    void run(String(form.get('email')),String(form.get('password')))
  }
  const retry=initialError instanceof ApiError&&['SESSION_UNAVAILABLE','REQUEST_TIMED_OUT'].includes(initialError.code)
  return <AccessLayout language={language} onLanguage={onLanguage}>
        {mfa?<AuthenticatorPrompt key={mfa} step={mfa} onVerified={onVerified} onCancel={onCancel}/>:retry?<>
        <div className="login-copy"><h1 id="login-title">{l('Verifică sesiunea','Проверьте сеанс')}</h1></div>
        <Failure error={initialError}/>
        <button type="button" className="button primary" onClick={onRetrySession}>{l('Încearcă din nou','Повторить попытку')}</button>
        </>:<>
        <div className="login-copy"><h1 id="login-title">{l('Intră în cont','Войти в систему')}</h1>
          <p>{l('Accesează livrările și rutele firmei tale.','Откройте доставки и маршруты вашей компании.')}</p>
        </div>
        <Failure error={error||initialError}/>
        <form onSubmit={submit} className="stack compact-stack">
          <label className="field">{l('E-mail','Эл. почта')}<input name="email" type="email" autoComplete="username" required/></label>
          <label className="field">{l('Parolă','Пароль')}<input name="password" type="password" autoComplete="current-password" required/></label>
          <button className="button primary" disabled={busy}>{busy?l('Se conectează…','Выполняется вход…'):l('Autentifică-te','Войти')}</button>
        </form>
        {allowDemo&&<details className="demo-accounts" open><summary>{l('Conturi demonstrative','Демо-аккаунты')}</summary>
          <div className="pill-row"><button className="button secondary" disabled={busy} onClick={()=>void run('dispecer@demo.routebridge.local','RouteBridge!Demo2026')}>
            {l('Dispecer','Диспетчер')}</button>
            {[1,2,3].map(i=><button className="button secondary" key={i} disabled={busy} onClick={()=>void run('curier'+i+'@demo.routebridge.local','RouteBridge!Demo2026')}>
              {l('Curier','Курьер')} {i}</button>)}</div></details>}
        </>}
  </AccessLayout>
}

if(import.meta.env.PROD&&'serviceWorker' in navigator)window.addEventListener('load',()=>{
  void navigator.serviceWorker.register('/sw.js').catch(()=>undefined)
})
createRoot(document.getElementById('root')!).render(<App/>)
