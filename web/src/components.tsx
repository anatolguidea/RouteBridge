import {useId,useLayoutEffect,useRef,type ReactNode} from 'react'
import {AlertCircle,Box,X} from 'lucide-react'
import {describe,label,useLanguage} from './i18n'

export function Badge({value}:{value:string}) {
  const {l}=useLanguage()
  const color=['ready','delivered','READY','DONE','SENT','FEASIBLE','completed','TEAM_ACTIVE','INVITE_ACCEPTED','SUBSCRIPTION_ACTIVE'].includes(value)?'good'
    :['blocked','revision_required','REAUTH_REQUIRED','DEGRADED','STALE','RUNNING','INVITE_PENDING','SUBSCRIPTION_EXPIRED','SUBSCRIPTION_INACTIVE'].includes(value)?'warn'
    :['failed','FAILED','cancelled','PERMISSION_LOST'].includes(value)?'bad':'neutral'
  return <span className={'badge '+color}><i/>{label(value,l)}</span>
}
export function Loading() {
  const {l}=useLanguage()
  return <div className="loading-state" role="status"><span className="sr-only">{l('Se încarcă…','Загрузка…')}</span><div aria-hidden="true"/><div aria-hidden="true"/><div aria-hidden="true"/></div>
}
export function Failure({error}:{error:unknown}) {
  const {l}=useLanguage()
  return error ? <div className="notice error" role="alert"><AlertCircle size={18}/><span>{describe(error,l)}</span></div> : null
}
export function Empty({children}:{children:ReactNode}) {
  return <div className="empty"><Box size={21}/><span>{children}</span></div>
}
export function Dialog({title,onClose,children,wide=false,variant}:{title:string;onClose:()=>void;children:ReactNode;wide?:boolean;variant?:'menu'}) {
  const ref=useRef<HTMLDialogElement>(null)
  const titleId=useId()
  const {l}=useLanguage()
  useLayoutEffect(()=>{
    const dialog=ref.current
    if (!dialog) return
    if (!dialog.open) dialog.showModal()
    return ()=>{if(dialog.open)dialog.close()}
  },[])
  return <dialog ref={ref} className={['dialog',wide?'wide':'',variant||''].filter(Boolean).join(' ')} onCancel={event=>{event.preventDefault();onClose()}}
    aria-labelledby={titleId}>
    <header><h2 id={titleId}>{title}</h2><button className="icon-button" onClick={onClose} aria-label={l('Închide','Закрыть')}><X size={20}/></button></header>
    <div className="dialog-content">{children}</div>
  </dialog>
}
export function SectionTitle({title,subtitle,children}:{title:string;subtitle?:string;children?:ReactNode}) {
  return <header className="section-title"><div><h2>{title}</h2>{subtitle&&<p>{subtitle}</p>}</div>{children}</header>
}
export function formatNumber(value:number,locale:string,digits=0) {
  return new Intl.NumberFormat(locale,{maximumFractionDigits:digits}).format(value)
}

