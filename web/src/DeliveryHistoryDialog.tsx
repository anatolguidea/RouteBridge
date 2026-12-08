import {useState} from 'react'
import {ChevronRight} from 'lucide-react'
import {useQuery} from './api'
import {Dialog,Empty,Failure,Loading} from './components'
import {label,useLanguage} from './i18n'

type Activity={event_id:string;kind:string;registered_at:string;occurred_at:string|null;actor:string|null;
  details:{source_revision?:string;eligibility_state?:string;outcome?:string;reason?:string;date?:string;version?:number|string;vehicle?:string;
    reconciled_by?:string;reconciliation_note?:string;punctuality_status?:string;punctuality_observed_at?:string;
    window_rule?:'service_start'|'service_end'}}
type History={current_source_revision?:string;source:string;external_id:string;items:Activity[];next_cursor:string|null}

export function DeliveryHistoryDialog({id,timezone,route,onClose}:{id:string;timezone:string;route?:string;onClose:()=>void}) {
  const {l,locale}=useLanguage()
  const [cursor,setCursor]=useState('')
  const path='/v1/deliveries/'+id+'/history'
  const query=new URLSearchParams()
  if(route)query.set('route_id',route)
  if(cursor)query.set('cursor',cursor)
  const history=useQuery<History>(query.size?path+'?'+query:path)
  const formatTime=new Intl.DateTimeFormat(locale,{dateStyle:'medium',timeStyle:'short',timeZone:timezone})
  const formatDate=new Intl.DateTimeFormat(locale,{dateStyle:'medium',timeZone:'UTC'})
  return <Dialog title={l('Istoricul livrării','История доставки')} onClose={onClose}>
    <Failure error={history.error}/>
    {history.loading&&<Loading/>}
    {history.data&&<>
      <div className="address-original"><strong>{history.data.external_id}</strong>
        <small>{history.data.source}{history.data.current_source_revision&&<> · {l('Revizie la sursă','Версия в источнике')} {history.data.current_source_revision}</>}</small></div>
      {history.data.items.length?<ol className="delivery-history">
        {history.data.items.map(event=>{
          const {details}=event
          const tags=[
            details.source_revision&&l('Revizie','Версия')+' '+details.source_revision,
            details.eligibility_state&&label(details.eligibility_state,l),
            details.date&&formatDate.format(new Date(details.date+'T12:00:00Z')),
            details.vehicle,
            details.version&&l('Versiune','Версия')+' '+details.version
          ].filter(Boolean).join(' · ')
          const labelText=event.kind==='DELIVERY_ATTEMPT'&&details.outcome?label(details.outcome,l):label(event.kind,l)
          return <li key={event.event_id+event.kind}>
            <strong>{labelText}</strong>
            <span><time dateTime={event.registered_at}>{formatTime.format(new Date(event.registered_at))}</time>
              {event.actor&&' · '+event.actor}</span>
            {event.occurred_at&&<span>{l('Raportată de curier pentru','Время события у курьера')}{' '}
              <time dateTime={event.occurred_at}>{formatTime.format(new Date(event.occurred_at))}</time></span>}
            {tags&&<span>{tags}</span>}
            {details.reason&&<p>{details.reason}</p>}
            {details.punctuality_status&&<span>{label('PUNCTUALITY_'+details.punctuality_status,l)}
              {details.punctuality_observed_at&&<> · {details.window_rule==='service_start'?l('Început','Начало'):l('Finalizare','Завершение')}{' '}
                <time dateTime={details.punctuality_observed_at}>{formatTime.format(new Date(details.punctuality_observed_at))}</time></>}
            </span>}
            {details.reconciled_by&&<span>{l('Confirmat la reconciliere de','Подтверждено при сверке')+' '+details.reconciled_by}</span>}
            {details.reconciliation_note&&<p>{details.reconciliation_note}</p>}
          </li>
        })}
      </ol>:<Empty>{l('Nu există evenimente înregistrate pentru această livrare.','Для этой доставки ещё нет записанных событий.')}</Empty>}
      {(cursor||history.data.next_cursor)&&<div className="form-actions">
        {cursor&&<button className="button secondary" onClick={()=>setCursor('')}>{l('Cele mai recente','Последние события')}</button>}
        {history.data.next_cursor&&<button className="button secondary" onClick={()=>setCursor(history.data?.next_cursor||'')}>
          {l('Evenimente mai vechi','Более ранние события')}<ChevronRight size={16}/></button>}
      </div>}
    </>}
  </Dialog>
}
