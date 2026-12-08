import {useEffect,useState} from 'react'
import {CircleCheck,Clock3,Download,RefreshCw,Truck} from 'lucide-react'
import {displayTime,money,post,useQuery} from './api'
import {Badge,Dialog,Empty,Failure,formatNumber,Loading,SectionTitle} from './components'
import {label,useLanguage} from './i18n'
import type {Profile,Route} from './types'
import {ProofButton} from './ProofButton'
import {Measurement} from './Measurement'
import {RouteCargo} from './RouteCargo'
import {ReconciliationDialog} from './ReconciliationDialog'

type ExecutionSnapshot={checked_at:string;items:(Route&{last_courier_event_at:string|null})[];
  reconciliation:{event_id:string;route_id:string;name:string;reason:string;event_type:string;received_at:string;disposition:string|null;proof_count:number}[]}

export function Dispatch({query,profile,revision,refresh,onRevise}:{query:string;profile:Profile;revision:number;
  refresh:()=>void;onRevise:(route:Route)=>void}) {
  const {l,locale}=useLanguage()
  const snapshot=useQuery<ExecutionSnapshot>('/v1/dispatch/execution'+query,revision,15000)
  const checkedAt=snapshot.data?.checked_at
  const [expiredAt,setExpiredAt]=useState<string>()
  const [disconnectedAt,setDisconnectedAt]=useState<string>()
  const [offline,setOffline]=useState(()=>!navigator.onLine)
  const [error,setError]=useState<unknown>()
  const [pending,setPending]=useState<{url:string;reason:boolean}|null>(null)
  const [reason,setReason]=useState('')
  const [review,setReview]=useState<string|null>(null)
  const [busy,setBusy]=useState(false)
  useEffect(()=>{
    if(!checkedAt)return
    const timer=setTimeout(()=>setExpiredAt(checkedAt),45000)
    return ()=>clearTimeout(timer)
  },[checkedAt])
  useEffect(()=>{
    const connectivity=()=>{
      const unavailable=!navigator.onLine
      setOffline(unavailable)
      if(unavailable)setDisconnectedAt(checkedAt)
    }
    window.addEventListener('offline',connectivity)
    window.addEventListener('online',connectivity)
    return ()=>{
      window.removeEventListener('offline',connectivity)
      window.removeEventListener('online',connectivity)
    }
  },[checkedAt])
  const outdated=!!checkedAt&&(offline||!!snapshot.error||expiredAt===checkedAt||disconnectedAt===checkedAt)
  const canChange=!!checkedAt&&!outdated
  const formatTimestamp=new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'medium',timeZone:profile.timezone})
  async function act() {
    if (!pending||!canChange) return
    setBusy(true);setError(undefined)
    try {await post(pending.url,pending.reason?{reason}:{});setPending(null);setReason('');refresh()}
    catch(e){setError(e)}finally{setBusy(false)}
  }
  return <div className="stack">
    <div className={'panel dispatch-freshness'+(outdated||offline?' is-outdated':'')}>
      <Clock3 size={19} aria-hidden="true"/>
      <div>
        <strong>{checkedAt?l('Ultima verificare','Последняя проверка'):l('Starea actualizării','Состояние обновления')}</strong>
        {checkedAt&&<time dateTime={checkedAt}>{formatTimestamp.format(new Date(checkedAt))}</time>}
        {outdated&&<p role="status">{l('Datele afișate pot fi vechi. Actualizează înainte de a face modificări.',
          'Данные могли устареть. Обновите их перед внесением изменений.')}</p>}
        {offline&&<p role="status">{l('Fără conexiune.','Нет подключения.')}</p>}
      </div>
      <button className="button secondary" disabled={offline||snapshot.loading} onClick={refresh}>
        <RefreshCw size={16} aria-hidden="true"/>{l('Actualizează','Обновить')}
      </button>
    </div>
    <Failure error={(!offline&&snapshot.error)||(!pending&&error)}/>
    {snapshot.data?.items.map(route=><article className="panel" key={route.id}>
        <SectionTitle title={route.vehicle_name+' · '+route.plate} subtitle={route.driver_name+' · v'+route.version+(route.round_label?' · '+route.round_label:'')+
          (route.round_start&&route.round_end?' · '+route.round_start.slice(0,5)+'–'+route.round_end.slice(0,5):'')+
          (route.timezone&&route.timezone!==profile.timezone?' · '+route.timezone:'')}>
          <Badge value={route.state}/>
        </SectionTitle>
        {route.state!=='completed'&&!route.driver_access&&<p className="notice warn">
          {l('Curierul nu mai are acces la această rută. Verifică alocarea și starea încărcării.',
            'Курьер больше не имеет доступа к маршруту. Проверьте назначение и состояние погрузки.')}
        </p>}
        <div className="dispatch-states"><span><Download size={17}/>{route.downloaded_at?l('Descărcată','Загружен'):l('Descărcare în așteptare','Ожидает загрузки')}</span>
          <span><CircleCheck size={17}/>{route.accepted_at?l('Acceptată','Принят'):l('Acceptare în așteptare','Ожидает принятия')}</span>
          <span><Truck size={17}/>{route.loaded_at?l('Încărcată','Загружен товар'):l('Încărcare în așteptare','Ожидает погрузки')}</span>
          <span>{formatNumber(route.estimate.distance_meters/1000,locale,1)} km · {money(route.estimate.cost_scaled/route.estimate.cost_scale,locale)}</span>
        </div>
        <p className="dispatch-courier-time">
          {route.last_courier_event_at?<>
            {l('Ultimul eveniment primit de la curier','Последнее событие от курьера')}{' '}
            <time dateTime={route.last_courier_event_at}>{formatTimestamp.format(new Date(route.last_courier_event_at))}</time>
          </>:l('În așteptarea primului eveniment de la curier','Ожидается первое событие от курьера')}
        </p>
        {route.cargo&&<RouteCargo cargo={route.cargo}/>}
        {route.loaded_at&&<ProofButton loadingRoute={route.id} manage={profile.role==='OWNER'&&canChange}/>}
        <div className="table-scroll"><table className="dispatch-stops" role="table"><thead role="rowgroup"><tr role="row">
          <th scope="col" role="columnheader">{l('Oprire','Остановка')}</th><th scope="col" role="columnheader">{l('Oră estimată','Плановое время')}</th>
          <th scope="col" role="columnheader">{l('Destinație','Адрес')}</th><th scope="col" role="columnheader">{l('Stare','Статус')}</th>
          <th scope="col" role="columnheader">{l('Acțiuni','Действия')}</th></tr></thead>
          <tbody role="rowgroup">{route.stops.map(stop=><tr key={stop.id} role="row">
            <td role="cell" className="dispatch-stop-position">{stop.position}</td>
            <td role="cell" className="dispatch-stop-eta">{displayTime(stop.eta,locale,route.timezone||profile.timezone)}</td>
            <td role="cell" className="dispatch-stop-address"><strong>{stop.raw_text}</strong><small>{stop.contact_name}</small>
              {stop.route_issue&&<em>{label(stop.route_issue,l)}</em>}
              {stop.attempt_reason&&<em>{stop.attempt_reason}</em>}
            </td>
            <td role="cell" className="dispatch-stop-status">
              <Badge value={stop.attempt_outcome||(stop.active===false?'STOP_INACTIVE':(stop.stage||stop.eligibility_state))}/>
              {stop.cargo_status&&stop.cargo_status!=='DELIVERED'&&<small className="cargo-status">{label('CARGO_'+stop.cargo_status,l)}</small>}
            </td>
            <td role="cell" className="dispatch-stop-actions"><div className="row-actions">
              {stop.attempt_id&&<ProofButton attempt={stop.attempt_id} manage={profile.role==='OWNER'&&canChange}/>}
              {stop.cargo_status==='ONBOARD'&&
              <button className="text-button" disabled={!canChange} onClick={()=>setPending({url:'/v1/dispatch/routes/'+route.id+'/stops/'+stop.id+'/return',reason:true})}>
                {l('Înregistrează retur','Оформить возврат')}</button>}
            </div></td>
          </tr>)}</tbody></table></div>
        {route.state==='completed'&&<div className="panel-actions"><Measurement route={route} refresh={refresh} disabled={!canChange}/></div>}
        {route.state!=='completed'&&<div className="panel-actions">
          {!!route.cargo?.onboard_stops&&<span className="cargo-close-note">{l('Închiderea cere confirmarea livrărilor sau retururilor rămase.',
            'Для закрытия нужны подтверждения оставшихся доставок или возвратов.')}</span>}
          <button className="button secondary" disabled={!canChange||!!route.cargo?.onboard_stops}
            onClick={()=>setPending({url:'/v1/dispatch/routes/'+route.id+(route.loaded_at?'/close':'/withdraw'),reason:false})}>
            {route.loaded_at?l('Închide ruta','Закрыть маршрут'):l('Retrage ruta','Отозвать маршрут')}</button>
          {route.state==='revision_required'&&!route.loaded_at&&
            <button className="button primary" disabled={!canChange} onClick={()=>onRevise(route)}>
              {l('Pregătește revizia','Подготовить новую версию')}
            </button>}</div>}
      </article>)}
      {snapshot.loading&&!snapshot.data&&<Loading/>}
      {snapshot.data&&!snapshot.data.items.length&&<section className="panel"><Empty>{l('Nu sunt rute publicate în această zi.','На этот день маршрутов нет.')}</Empty></section>}
      {snapshot.data&&<article className="panel"><SectionTitle title={l('Evenimente de reconciliat','События для сверки')}/>
        {snapshot.data.reconciliation.length?<ul className="plain-list">{snapshot.data.reconciliation.map(item=><li key={item.event_id}>
          <strong>{item.name} · {label(item.event_type.toLowerCase(),l)}</strong><span>{label(item.reason,l)} · {displayTime(item.received_at,locale,profile.timezone)}</span>
          <div className="row-actions">
          {item.proof_count>0&&<ProofButton reconciliation={item.event_id} manage={profile.role==='OWNER'&&canChange}/>}
          {item.disposition&&<span className="small-label">{label(item.disposition,l)}</span>}
          <button className="text-button" disabled={offline} onClick={()=>setReview(item.event_id)}>
            {item.disposition&&item.disposition!=='ESCALATED'?l('Vezi rezoluția','Посмотреть решение'):
              l('Revizuiește','Проверить')}</button></div></li>)}</ul>
          :<Empty>{l('Niciun eveniment de reconciliat.','Событий для сверки нет.')}</Empty>}
      </article>}
    {review&&<ReconciliationDialog key={review} id={review} timezone={profile.timezone} canChange={canChange}
      onClose={()=>setReview(null)} onSaved={()=>{setReview(null);refresh()}}/>}
    {pending&&<Dialog title={pending.reason?l('Confirmă returul fizic','Подтвердите возврат товара'):l('Confirmă modificarea rutei','Подтвердите изменение маршрута')}
      onClose={()=>{if(!busy){setPending(null);setReason('');setError(undefined)}}}>
      <Failure error={error}/>
      {pending.reason&&<label className="field">{l('Motiv','Причина')}<textarea value={reason} onChange={e=>setReason(e.target.value)} maxLength={400}/></label>}
      <div className="form-actions"><button className="button primary" disabled={busy||!canChange||(pending.reason&&!reason.trim())} onClick={()=>void act()}>
        {l('Confirmă','Подтвердить')}</button></div>
    </Dialog>}
  </div>
}
