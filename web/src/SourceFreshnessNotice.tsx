import {useEffect,useState} from 'react'
import {AlertTriangle} from 'lucide-react'
import {useQuery} from './api'
import {useLanguage} from './i18n'

type SourceState='CURRENT'|'AWAITING_SYNC'|'STALE'|'DEGRADED'|'REAUTH_REQUIRED'|'PERMISSION_LOST'|'SUBSCRIPTION_EXPIRED'
type Freshness={items:{id:string;name:string;last_success_at:string|null;state:SourceState}[];
  require_current_crm:boolean;publication_blocked:boolean}
const warningOrder:Record<SourceState,number>={
  PERMISSION_LOST:0,SUBSCRIPTION_EXPIRED:1,REAUTH_REQUIRED:2,STALE:3,DEGRADED:4,AWAITING_SYNC:5,CURRENT:6,
}

export function useSourceFreshness(active:boolean,revision:number) {
  const [poll,setPoll]=useState(0)
  const freshness=useQuery<Freshness>(active?'/v1/source-freshness':null,revision+poll)
  useEffect(()=>{
    if(!active)return
    const refresh=()=>{if(document.visibilityState==='visible')setPoll(value=>value+1)}
    const timer=window.setInterval(refresh,30_000)
    document.addEventListener('visibilitychange',refresh)
    return ()=>{window.clearInterval(timer);document.removeEventListener('visibilitychange',refresh)}
  },[active])
  return freshness
}

export function SourceFreshnessNotice({freshness,timezone,onSources}:{
  freshness:ReturnType<typeof useSourceFreshness>;timezone:string;onSources:()=>void}) {
  const {l,locale}=useLanguage()
  const issues=freshness.data?.items.filter(source=>source.state!=='CURRENT')
    .sort((left,right)=>warningOrder[left.state]-warningOrder[right.state])||[]
  if(!freshness.error&&!issues.length)return null
  const stateText={
    CURRENT:l('La zi','Актуально'),
    AWAITING_SYNC:l('Așteaptă sincronizarea','Ожидает синхронизации'),
    STALE:l('Date învechite','Данные устарели'),
    DEGRADED:l('Sincronizare întreruptă','Синхронизация прервана'),
    REAUTH_REQUIRED:l('Necesită reconectare','Требуется переподключение'),
    PERMISSION_LOST:l('Acces retras','Доступ отозван'),
    SUBSCRIPTION_EXPIRED:l('Abonamentul CRM a expirat','Подписка CRM истекла'),
  }
  const format=new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'short',timeZone:timezone})
  return <section className="notice warn source-notice" role="status">
    <AlertTriangle size={18} aria-hidden="true"/>
    <div>
      <strong>{freshness.data?.publication_blocked?l('Publicarea rutelor așteaptă sincronizarea CRM',
        'Публикация маршрутов ждёт синхронизации CRM'):freshness.error?
        l('Starea CRM nu a putut fi verificată','Не удалось проверить состояние CRM'):
        l('Verifică sincronizarea CRM','Проверьте синхронизацию CRM')}</strong>
      <p>{l('Planificarea folosește livrările deja importate.','В планировании используются уже импортированные доставки.')}</p>
      {!!issues.length&&<ul>{issues.slice(0,3).map(source=><li key={source.id}>
        {source.name} · {stateText[source.state]}{source.last_success_at&&
          ' · '+l('Ultimul succes','Последняя синхронизация')+' '+format.format(new Date(source.last_success_at))}
      </li>)}</ul>}
      {issues.length>3&&<p>{l('Surse suplimentare','Другие источники')} · {issues.length-3}</p>}
    </div>
    <button className="text-button" onClick={onSources}>{l('Deschide sursele CRM','Открыть источники CRM')}</button>
  </section>
}
