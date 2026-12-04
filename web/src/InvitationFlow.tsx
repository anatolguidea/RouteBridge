import {useEffect,useState,type FormEvent} from 'react'
import {AccessLayout} from './AccessLayout'
import {AuthenticatorPrompt} from './AuthenticatorPrompt'
import {api,ApiError,authenticate,finishPendingLogout,post,signOut} from './api'
import {Failure,Loading} from './components'
import {label,useLanguage,type Language} from './i18n'
import {forgetProfile} from './offline'
import type {Role} from './types'

type Invitation={company:string;email:string;role:Role;
  state:'REGISTER'|'SIGN_IN'|'JOIN'|'SWITCH_ACCOUNT'|'MFA_ENROLL'|'MFA_VERIFY'}

export function InvitationFlow({token,language,onLanguage,onExit,onFinished}:{token:string;language:Language;
  onLanguage:(language:Language)=>void;onExit:()=>void;onFinished:()=>void}) {
  const {l}=useLanguage()
  const [invitation,setInvitation]=useState<Invitation>()
  const [loading,setLoading]=useState(true)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const [attempt,setAttempt]=useState(0)

  useEffect(()=>{
    const controller=new AbortController()
    setLoading(true)
    finishPendingLogout().then(()=>api<Invitation>('/v1/invitations/preview',{method:'POST',body:JSON.stringify({token}),
      headers:{'Content-Type':'application/json'},signal:controller.signal}))
      .then(result=>{if(!controller.signal.aborted)setInvitation(result)})
      .catch(error=>{if(!controller.signal.aborted){setInvitation(undefined);setError(error)}})
      .finally(()=>{if(!controller.signal.aborted)setLoading(false)})
    return ()=>controller.abort()
  },[token,attempt])

  function reload(){
    setError(undefined)
    setAttempt(value=>value+1)
  }

  async function submit(event:FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if(!invitation)return
    const fields=new FormData(event.currentTarget)
    const password=String(fields.get('password')||'')
    setBusy(true);setError(undefined)
    try{
      if(invitation.state==='SIGN_IN'){
        await authenticate(invitation.email,password)
        reload()
      }else{
        await post('/v1/invitations/accept',invitation.state==='REGISTER'?
          {token,name:fields.get('name'),password}:{token})
        if(invitation.state==='REGISTER')await authenticate(invitation.email,password)
        onFinished()
      }
    }catch(error){
      if(error instanceof ApiError&&error.code==='INVITATION_SIGN_IN_REQUIRED')setAttempt(value=>value+1)
      setError(error)
    }finally{setBusy(false)}
  }

  async function switchAccount(){
    setBusy(true);setError(undefined)
    try{
      await Promise.all([signOut(),forgetProfile().catch(()=>undefined)])
      reload()
    }catch(error){setError(error)}finally{setBusy(false)}
  }

  return <AccessLayout language={language} onLanguage={onLanguage}>
    {!loading&&(invitation?.state==='MFA_ENROLL'||invitation?.state==='MFA_VERIFY')?
      <AuthenticatorPrompt step={invitation.state==='MFA_ENROLL'?'ENROLL':'VERIFY'}
        onVerified={async()=>reload()} onCancel={()=>void switchAccount()}/>:
    <>
      <div className="login-copy"><h1 id="login-title">{l('Invitație în echipă','Приглашение в команду')}</h1>
        {invitation&&<p><strong>{invitation.company}</strong> · {label(invitation.role,l)}</p>}
      </div>
      {loading?<Loading/>:<>
        <Failure error={error}/>
        {invitation?.state==='SWITCH_ACCOUNT'?
          <div className="stack compact-stack">
            <p>{l('Deconectează contul actual pentru a crea contul invitat.',
              'Выйдите из текущего аккаунта, чтобы создать приглашённый аккаунт.')}</p>
            <button className="button primary" type="button" disabled={busy} onClick={()=>void switchAccount()}>
              {l('Deconectează contul actual','Выйти из текущего аккаунта')}
            </button>
          </div>:
          invitation&&<form className="stack compact-stack" onSubmit={event=>void submit(event)}>
            <div className="field"><span>{l('E-mail','Эл. почта')}</span>
              <span className="invited-address">{invitation.email}</span>
            </div>
            {invitation.state==='REGISTER'&&<label className="field">{l('Nume complet','Полное имя')}
              <input name="name" autoComplete="name" maxLength={100} required/></label>}
            {(invitation.state==='REGISTER'||invitation.state==='SIGN_IN')&&<label className="field">{l('Parolă','Пароль')}
              <input name="password" type="password" autoComplete={invitation.state==='REGISTER'?'new-password':'current-password'}
                minLength={invitation.state==='REGISTER'?12:undefined} required/>
            </label>}
            {invitation.state==='REGISTER'&&<small>{l('Folosește cel puțin 12 caractere.',
              'Используйте не менее 12 символов.')}</small>}
            <button className="button primary" disabled={busy}>{invitation.state==='SIGN_IN'?
              l('Autentifică-te','Войти'):l('Acceptă invitația','Принять приглашение')}</button>
          </form>
        }
        <button className="text-button mfa-cancel" type="button" onClick={onExit} disabled={busy}>
          {l('Închide invitația','Закрыть приглашение')}</button>
      </>}
    </>}
  </AccessLayout>
}
