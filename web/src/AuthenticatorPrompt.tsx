import {useEffect,useRef,useState,type FormEvent} from 'react'
import {ApiError,post} from './api'
import {Failure} from './components'
import {useLanguage} from './i18n'

export type AuthenticatorStep='ENROLL'|'VERIFY'
type Provision={secret:string;qr_image:string}

export function AuthenticatorPrompt({step,onVerified,onCancel}:{step:AuthenticatorStep;onVerified:()=>Promise<void>;onCancel:()=>void}) {
  const {l}=useLanguage()
  const [provision,setProvision]=useState<Provision>()
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const title=useRef<HTMLHeadingElement>(null)
  const enterTicket=step==='ENROLL'&&!provision
  const passwordExpired=error instanceof ApiError&&error.code==='MFA_PASSWORD_REQUIRED'
  useEffect(()=>{title.current?.focus()},[step,enterTicket])

  async function submit(event:FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const form=event.currentTarget
    const fields=new FormData(form)
    setError(undefined)
    setBusy(true)
    try {
      if(enterTicket){
        setProvision(await post<Provision>('/v1/session/mfa/setup',{ticket:fields.get('ticket')}))
      }else{
        await post('/v1/session/mfa/verify',{code:fields.get('code')})
        await onVerified()
      }
      form.reset()
    }catch(error){
      if(error instanceof ApiError&&['MFA_SETUP_REQUIRED','MFA_PASSWORD_REQUIRED'].includes(error.code))setProvision(undefined)
      setError(error)
    }finally{setBusy(false)}
  }

  return <>
    <div className="login-copy"><h1 id="login-title" ref={title} tabIndex={-1}>{step==='ENROLL'?
      l('Activează autentificarea în doi pași','Настройте двухэтапную проверку'):
      l('Confirmă accesul','Подтвердите вход')}</h1>
      <p>{enterTicket?l('Introdu tichetul primit de la administrator.','Введите код настройки, полученный от администратора.'):
        provision?l('Scanează codul QR în aplicația de autentificare, apoi introdu cele șase cifre.',
          'Отсканируйте QR-код в приложении-аутентификаторе, затем введите шесть цифр.'):
        l('Introdu cele șase cifre din aplicația de autentificare.','Введите шесть цифр из приложения-аутентификатора.')}</p>
    </div>
    {provision&&!passwordExpired&&<div className="mfa-provision">
      <img src={provision.qr_image} width="160" height="160" alt={l('Cod QR pentru aplicația de autentificare','QR-код для приложения-аутентификатора')}/>
      <details><summary>{l('Cheie pentru configurare manuală','Ключ для ручной настройки')}</summary>
        <code>{provision.secret}</code>
      </details>
    </div>}
    <Failure error={error}/>
    {!passwordExpired&&<form key={enterTicket?'ticket':'code'} className="stack compact-stack" onSubmit={event=>void submit(event)}>
      {enterTicket?<label className="field">{l('Tichet de configurare','Код настройки')}
        <input name="ticket" type="password" autoComplete="off" spellCheck={false} maxLength={43} required/>
      </label>:<label className="field">{l('Cod din aplicație','Код из приложения')}
        <input name="code" inputMode="numeric" autoComplete="one-time-code" pattern="[0-9]{6}" maxLength={6} required/>
      </label>}
      <button className="button primary" disabled={busy}>{busy?l('Se verifică…','Проверка…'):enterTicket?
        l('Afișează codul QR','Показать QR-код'):l('Confirmă codul','Подтвердить код')}</button>
    </form>}
    <button className="text-button mfa-cancel" onClick={onCancel} disabled={busy}>
      {l('Înapoi la autentificare','Вернуться ко входу')}
    </button>
  </>
}
