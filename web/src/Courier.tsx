import {lazy,Suspense,useCallback,useEffect,useRef,useState} from 'react'
import {Camera,Check,Clock3,CloudOff,Download,LogOut,MapPin,Package,Phone,Radio,RefreshCw,Truck} from 'lucide-react'
import {api,dateToday,displayTime,money,post,safeLinkPhone} from './api'
import {Brand,DateControl,LanguageSelect} from './Brand'
import {Dialog,Empty,Failure,Loading} from './components'
import {label,savedOnPhone,useLanguage,type Language} from './i18n'
import {cachedRoutes,changeLocalProof,enqueue,eventsOf,flush,proofsOf,rememberAppliedEvents,routeCopyExpired,routeCopyExpiresAt,saveRoutes,
  type EventType,type LocalEvent,type LocalProof,type RouteCopy} from './offline'
import type {CollectedPayment,PaymentMethod,Profile,Route,Stop} from './types'
import {ProofButton,proofLabel} from './ProofButton'
import {PaymentMethodField} from './PaymentMethodField'
import {RouteCargo} from './RouteCargo'
import {downloadItinerary} from './routeItinerary'
import {downloadFile} from './download'
import {navigationLinks} from './navigationLinks'
import {NavigationIcon} from './NavigationIcon'
import {ROUTE_COLORS} from './cartography'
const MapView=lazy(()=>import('./MapView'))

const removed=(stop:Stop)=>stop.active===false||(stop.active==null&&stop.exception==='RETURNED')
const canVisit=(route:Route,stop:Stop,event?:LocalEvent)=>route.state!=='completed'&&!removed(stop)&&
  stop.eligibility_state==='ready'&&!stop.attempt_outcome&&!stop.route_issue&&!event

export function Courier({profile,onLogout,onTenant,language,onLanguage}:{profile:Profile;onLogout:()=>void;onTenant:()=>void;
  language:Language;onLanguage:(value:Language)=>void}) {
  const {l,locale}=useLanguage()
  const [date,setDate]=useState(()=>dateToday(profile.timezone))
  const [routeState,setRouteState]=useState<RouteCopy|'empty'|'expired'|null>(null)
  const copy=typeof routeState==='object'?routeState:null
  const expired=routeState==='expired'||(copy!=null&&routeCopyExpired(copy.receivedAt))
  const routes=expired?[]:copy?.items??(routeState==='empty'?[]:null)
  const [events,setEvents]=useState<LocalEvent[]>([])
  const [proofs,setProofs]=useState<LocalProof[]>([])
  const [showProofQueue,setShowProofQueue]=useState(false)
  const [removeProofId,setRemoveProofId]=useState<string>()
  const [proofError,setProofError]=useState<unknown>()
  const [online,setOnline]=useState(navigator.onLine)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const [outcome,setOutcome]=useState<{route:Route;stop:Stop;type:EventType}|null>(null)
  const [reason,setReason]=useState('')
  const [payment,setPayment]=useState<PaymentMethod|''>('')
  const due=outcome?.type==='DELIVERED'?outcome.stop.cod_minor||0:0
  const current=useRef(0)
  const pending=events.filter(e=>e.status==='LOCAL')
  const reviews=events.filter(e=>!e.applied&&(e.status==='RECONCILE'||e.status==='REJECTED'))
  async function chooseTenant(id:string) {
    setBusy(true);setError(undefined)
    try{await post('/v1/session/tenant',{tenant_id:id});onTenant()}
    catch(error){setError(error)}finally{setBusy(false)}
  }
  const reload=useCallback(async()=>{
    const id=++current.current
    try{
      const [events,stored,files]=await Promise.all([eventsOf(profile),cachedRoutes(profile,date),proofsOf(profile)])
      if(id!==current.current)return
      setEvents(events)
      setProofs(files)
      if(stored)setRouteState(previous=>{
        if(previous&&typeof previous==='object'&&!routeCopyExpired(previous.receivedAt)&&
          (stored==='expired'||previous.receivedAt>=stored.receivedAt))return previous
        return stored
      })
      if(!navigator.onLine){if(!stored)setRouteState(previous=>previous||'empty');return}
      const fresh=await api<{items:Route[]}>('/v1/driver/routes?date='+date,{
        headers:{'X-RouteBridge-Scope':profile.tenant_id+':'+profile.user.id}
      })
      if(id!==current.current)return
      const receivedAt=Date.now()
      setRouteState({items:fresh.items,receivedAt,cached:false})
      await saveRoutes(profile,date,fresh.items,receivedAt)
      await rememberAppliedEvents(profile,fresh.items)
      for(const route of fresh.items)if(!route.downloaded_at&&route.state!=='completed')await enqueue(profile,route,'DOWNLOADED')
      try {await flush(profile)} finally {
        const [updated,files]=await Promise.all([eventsOf(profile),proofsOf(profile)])
        if(id===current.current){setEvents(updated);setProofs(files)}
      }
    }catch(e){if(id===current.current){
      setError(e);setRouteState(old=>old&&typeof old==='object'?{...old,cached:true}:old||'empty')
    }}
  },[profile,date])
  useEffect(()=>{
    void reload()
    const on=()=>{setOnline(true);setError(undefined);void reload()}
    const off=()=>setOnline(false)
    const visible=()=>{if(document.visibilityState==='visible'&&navigator.onLine)void reload()}
    addEventListener('online',on);addEventListener('offline',off)
    document.addEventListener('visibilitychange',visible)
    const tick=setInterval(()=>{if(navigator.onLine&&document.visibilityState==='visible')void reload()},25000)
    return ()=>{current.current++;clearInterval(tick);removeEventListener('online',on);removeEventListener('offline',off);document.removeEventListener('visibilitychange',visible)}
  },[reload])
  useEffect(()=>{
    if(!copy)return
    const expiresAt=routeCopyExpiresAt(copy.receivedAt)
    let timer:number
    const check=()=>{
      clearTimeout(timer)
      const remaining=expiresAt-Date.now()
      if(remaining>0){timer=window.setTimeout(check,remaining);return}
      setRouteState(previous=>previous===copy?'expired':previous)
      setOutcome(null);setReason('');setPayment('')
      void cachedRoutes(profile,date).catch(()=>undefined)
    }
    check()
    document.addEventListener('visibilitychange',check)
    window.addEventListener('pageshow',check)
    return ()=>{
      clearTimeout(timer)
      document.removeEventListener('visibilitychange',check)
      window.removeEventListener('pageshow',check)
    }
  },[copy,date,profile])
  async function action(route:Route,type:EventType,stop?:Stop,reason?:string,collected?:CollectedPayment) {
    if(!copy||routeCopyExpired(copy.receivedAt)){
      setError(new Error('ROUTE_COPY_EXPIRED'));return
    }
    setBusy(true);setError(undefined)
    try{
      await enqueue(profile,route,type,{stop,reason,payment:collected})
      setEvents(await eventsOf(profile))
      setOutcome(null);setReason('');setPayment('')
      if(navigator.onLine){
        await flush(profile)
        await reload()
      }
    }catch(e){setError(e)}finally{setBusy(false)}
  }
  function local(route:Route,type:EventType) {
    return events.some(e=>e.payload.route_id===route.id&&e.payload.route_version===route.version&&e.payload.type===type&&
      ['LOCAL','ACCEPTED'].includes(e.status))
  }
  function stopEvent(route:Route,stop:Stop) {
    return [...events].reverse().find(e=>e.payload.route_id===route.id&&e.payload.route_version===route.version&&
      e.payload.stop_id===stop.id&&e.payload.type!=='SERVICE_STARTED')
  }
  async function exit(){
    const [localEvents,localProofs]=await Promise.all([eventsOf(profile).catch(()=>events),proofsOf(profile).catch(()=>proofs)])
    if((localEvents.some(event=>event.status==='LOCAL')||localProofs.length>0)&&!window.confirm(l(
      'Ai rezultate sau dovezi salvate pe telefon. Pentru a le sincroniza, reintră în același cont și în aceeași firmă când ai conexiune. Ieși acum?',
      'На телефоне есть результаты или подтверждения. Для синхронизации снова войдите в тот же аккаунт и компанию после подключения. Выйти сейчас?')))return
    onLogout()
  }

  async function resolveLocalProof(id:string,action:'REMOVE'|'RETRY') {
    setProofError(undefined)
    try {
      await changeLocalProof(profile,id,action)
      setProofs(await proofsOf(profile));setRemoveProofId(undefined)
      if(action==='RETRY')void reload()
    }catch(error){setProofError(error)}
  }


  function exportRoute(route:Route) {
    setError(undefined)
    if(!copy||routeCopyExpired(copy.receivedAt)) {
      setError(new Error('ROUTE_COPY_EXPIRED'))
      return
    }
    try {downloadItinerary(route,{receivedAt:copy.receivedAt,timezone:route.timezone||profile.timezone,language,locale,l,demo:profile.demo,
      stopDetails:stop=>{
        const event=stopEvent(route,stop)
        const code=(stop.reconciled_event_id?undefined:event?.code)||stop.route_issue
        const status=removed(stop)&&!stop.attempt_outcome?label('STOP_INACTIVE',l):
          code?l('Necesită verificare','Требует проверки')+' · '+label(code,l):
          event?.status==='LOCAL'?label(event.payload.type.toLowerCase(),l)+' · '+l(...savedOnPhone):
          label(stop.attempt_outcome||(event?.status==='ACCEPTED'?event.payload.type.toLowerCase():
            stop.eligibility_state==='ready'?'pending':stop.eligibility_state),l)
        return {status,visit:canVisit(route,stop,event)}
      }})
    }catch(e){setError(e)}
  }

  function stopCard(route:Route,stop:Stop,loaded:boolean,focused:boolean) {
    const localEvent=stopEvent(route,stop)
    const localStart=events.find(e=>e.payload.route_id===route.id&&e.payload.route_version===route.version&&
      e.payload.stop_id===stop.id&&e.payload.type==='SERVICE_STARTED'&&(e.status==='LOCAL'||e.status==='ACCEPTED'))
    const started=stop.service_started_at||localStart?.payload.occurred_at
    const timerZone=route.timezone||profile.timezone
    const applied=!!stop.reconciled_event_id
    const code=(applied?undefined:localEvent?.code)||stop.route_issue
    const open=canVisit(route,stop,localEvent)
    const navigation=open?navigationLinks(stop.lat,stop.lon):null
    const proofAttempt=localEvent?.payload.attempt_id||stop.attempt_id
    return <>
      <div className="stop-heading">
        <span className="stop-number">{stop.position}</span>
        <div><h3>{stop.raw_text}</h3>
          <p>{stop.contact_name||l('Destinatar nespecificat','Получатель не указан')}</p></div>
        <time dateTime={stop.eta}>{displayTime(stop.eta,locale,route.timezone||profile.timezone)}</time>
      </div>
      {!removed(stop)&&stop.instructions&&<p className="stop-instructions">{stop.instructions}</p>}
      {!removed(stop)&&stop.window_start_at&&stop.window_end_at&&<p className="stop-window">
        {stop.window_rule_snapshot==='service_end'?l('Finalizare','Завершение'):l('Început','Начало')}{' '}
        <time dateTime={stop.window_start_at}>{displayTime(stop.window_start_at,locale,timerZone)}</time>
        {' – '}<time dateTime={stop.window_end_at}>{displayTime(stop.window_end_at,locale,timerZone)}</time>
      </p>}
      {started&&<p className="stop-window" role="status"><Clock3 size={16} aria-hidden="true"/>
        {l('Serviciu început la','Обслуживание началось в')}{' '}
        <time dateTime={started}>{displayTime(started,locale,timerZone)}</time>
        {!stop.service_started_at&&localStart?.status==='LOCAL'&&' · '+l(...savedOnPhone)}
      </p>}
      {!removed(stop)&&stop.cod_minor!==null&&stop.cod_minor>0&&<p className="cash-due">{l('Ramburs','Наложенный платёж')} <strong>{money(stop.cod_minor,locale,stop.currency||'MDL')}</strong></p>}
      {(localEvent||stop.attempt_outcome||code||removed(stop))&&<p className={'stop-state '+(code?'needs-review':'')}>
        {stop.cargo_status==='RETURNED'?label('CARGO_RETURNED',l):removed(stop)&&!stop.attempt_outcome?label('STOP_INACTIVE',l):localEvent?.status==='LOCAL'?l(...savedOnPhone):
          applied?label(stop.attempt_outcome||'APPLIED',l):localEvent?.status==='ACCEPTED'?l('Sincronizat','Синхронизировано'):
          code?l('Necesită reconciliere','Требуется сверка'):label(stop.attempt_outcome||'pending',l)}
        {code&&' · '+label(code,l)}
      </p>}
      {stop.cargo_status==='ONBOARD'&&(!open||!!localEvent)&&<p className="cargo-status">{label('CARGO_ONBOARD',l)}</p>}
      {stop.cargo_status==='UNVERIFIED_RELEASE'&&<p className="cargo-status">{label('CARGO_UNVERIFIED_RELEASE',l)}</p>}
      {proofAttempt&&<ProofButton key={proofAttempt} attempt={proofAttempt} online={online}
        capture={{profile,event:localEvent,files:proofs,onSaved:()=>void reload()}}
        allowSignature={localEvent?localEvent.payload.type==='DELIVERED':stop.attempt_outcome==='delivered'}/>}
      {open&&<div className="stop-actions">
        <div className="stop-contact">
          {navigation&&<div className="stop-navigation" role="group" aria-label={l('Navigare către oprire','Навигация к остановке')}>
            <a className={'button '+(focused?'primary':'secondary')} href={navigation.waze} target="_blank" rel="noopener noreferrer">
              <NavigationIcon provider="waze"/>Waze
            </a>
            <a className="button secondary" href={navigation.google} target="_blank" rel="noopener noreferrer">
              <NavigationIcon provider="google"/>Google Maps</a>
          </div>}
          {!navigation&&<p className="hint">{l('Coordonate indisponibile','Координаты недоступны')}</p>}
          {stop.phone&&<a className="button secondary" href={safeLinkPhone(stop.phone)}><Phone size={17}/>{l('Sună','Позвонить')}</a>}
        </div>
        {loaded&&!started&&<button className="button secondary start-service"
          onClick={()=>void action(route,'SERVICE_STARTED',stop)} disabled={busy}>
          <Clock3 size={17}/>{l('Începe serviciul','Начать обслуживание')}
        </button>}
        {loaded&&<div className="stop-outcomes" aria-label={l('Rezultatul opririi','Результат остановки')}>
          <button className="button secondary strong" onClick={()=>setOutcome({route,stop,type:'DELIVERED'})} disabled={busy}><Check size={17}/>{l('Livrat','Доставлено')}</button>
          <button className="button secondary" onClick={()=>setOutcome({route,stop,type:'FAILED'})} disabled={busy}>{l('Eșec','Не доставлено')}</button>
          <button className="text-button" onClick={()=>setOutcome({route,stop,type:'RESCHEDULED'})} disabled={busy}>{l('Amână','Перенести')}</button>
        </div>}
      </div>}
    </>
  }
  return <div className="courier">
    <header className="courier-top"><div className="courier-width"><Brand/>
      <div className="top-actions">
        {profile.demo&&<span className="demo-tag">{l('Demo','Демо')}</span>}
        <LanguageSelect value={language} onChange={onLanguage}/>
        <button className="icon-button" onClick={()=>void exit()} aria-label={l('Ieși din cont','Выйти')}><LogOut size={19}/></button>
      </div></div>
    </header>
    <main className="courier-content courier-width stack">
      <header className="courier-heading"><div><h1>{l('Ruta mea','Мой маршрут')}</h1><p>{profile.user.name}</p></div>
        <DateControl date={date} onChange={value=>{if(value!==date){current.current++;setRouteState(null);setDate(value)}}}/>
      </header>
      {profile.memberships.length>1&&<label className="field">{l('Companie','Компания')}
        <select value={profile.tenant_id} disabled={busy||!online} onChange={event=>void chooseTenant(event.target.value)}>
          {profile.memberships.map(company=><option key={company.id} value={company.id}>{company.name}</option>)}
        </select>
      </label>}
      <div className={'courier-sync '+(online?'online':'offline')} role="status">
        {online?<Radio size={20}/>:<CloudOff size={20}/>}
        <div><strong>{online?(copy?.cached?l('Date descărcate anterior','Предыдущие данные'):l('Conectat','В сети')):l('Offline','Офлайн')}</strong>
          {!!pending.length&&<small>{pending.length} {l(pending.length===1?'salvat pe telefon':'salvate pe telefon','сохранено на устройстве')}</small>}
          {!online&&!pending.length&&!!routes?.length&&<small>{l('Ruta descărcată rămâne disponibilă','Загруженный маршрут доступен')}</small>}
          {!!reviews.length&&<small>{reviews.length} {l('necesită reconciliere',reviews.length===1?'требует сверки':'требуют сверки')}</small>}
        </div>
        <button className="text-button" disabled={!online||busy} onClick={()=>{setError(undefined);void reload()}}><RefreshCw size={16}/>{l('Sincronizează','Синхронизировать')}</button>
      </div>
      <Failure error={error}/>
      {!!proofs.length&&<button className="button secondary courier-proof-queue" onClick={()=>{
        setProofError(undefined);setRemoveProofId(undefined);setShowProofQueue(true)
      }}><Camera size={17}/>{l('Dovezi salvate pe telefon','Подтверждения на телефоне')} · {proofs.length}</button>}
      {expired?<section className="panel"><Empty>{label('ROUTE_COPY_EXPIRED',l)}</Empty></section>:
        routes===null?<Loading/>:routes.length===0?<section className="panel"><Empty>{online?
        l('Nu ai o rută atribuită pentru această zi.','На этот день нет назначенного маршрута.'):
        l('Conectează-te la internet pentru a descărca ruta.','Подключитесь к сети, чтобы загрузить маршрут.')}</Empty></section>:
        routes.map(route=>{
          const accepted=!!route.accepted_at||local(route,'ACCEPTED')
          const loaded=!!route.loaded_at||local(route,'LOADED')
          const loadEvent=route.loaded_at?undefined:events.find(event=>event.payload.route_id===route.id&&
            event.payload.route_version===route.version&&event.payload.type==='LOADED'&&['LOCAL','ACCEPTED'].includes(event.status))
          const completed=route.stops.filter(stop=>{
            const event=stopEvent(route,stop)
            return removed(stop)||!!stop.attempt_outcome||event?.status==='ACCEPTED'||event?.status==='LOCAL'
          }).length
          const next=route.stops.find(stop=>canVisit(route,stop,stopEvent(route,stop)))
          const others=route.stops.filter(stop=>stop.id!==next?.id)
          return <article className="driver-route" key={route.id}>
            <section className="panel driver-route-status">
              <div className="driver-route-head"><span className="vehicle-icon"><Truck size={22}/></span>
                <div><h2>{route.vehicle_name}</h2><p>{route.plate} · v{route.version}
                  {route.timezone&&route.timezone!==profile.timezone?' · '+route.timezone:''}</p></div>
                <span className="route-progress-count">{completed}/{route.stops.length} <small>{l('opriri','остановок')}</small></span>
              </div>
              <progress value={completed} max={Math.max(1,route.stops.length)} aria-label={l('Opriri rezolvate','Остановки с результатом')}/>
              {route.cargo&&<RouteCargo cargo={route.cargo}/>}
              {loaded&&!route.loaded_at&&<p className="cargo-status">
                {l('Inventarul va apărea după sincronizarea încărcării.','Груз появится в списке после синхронизации погрузки.')}
              </p>}
              {route.state==='revision_required'&&<p className="notice warn">{l('Verifică opririle în revizie cu dispecerul.','Уточните изменённые остановки у диспетчера.')}</p>}
              {!accepted&&route.replaces_route_version!=null&&route.state==='published'&&<p className="notice warn">
                {l('Versiune nouă în locul rutei','Новая версия взамен маршрута')} v{route.replaces_route_version}.{' '}
                {l('Verifică opririle, apoi acceptă ruta.','Проверьте остановки и примите маршрут.')}
              </p>}
              {!accepted&&route.state==='published'&&<div className="panel-actions"><button className="button primary" disabled={busy}
                onClick={()=>void action(route,'ACCEPTED')}><Check size={18}/>{l('Acceptă ruta','Принять маршрут')}</button></div>}
              {accepted&&!loaded&&route.state==='published'&&<div className="panel-actions"><button className="button primary" disabled={busy}
                onClick={()=>void action(route,'LOADED')}><Package size={18}/>{l('Confirmă încărcarea','Подтвердить погрузку')}</button></div>}
              <section className="courier-route-map" aria-label={l('Ruta pe hartă','Маршрут на карте')}>
                <Suspense fallback={<Loading/>}>
                  <MapView compact demo={profile.demo} offline={!online}
                    items={route.stops.map(stop=>({id:stop.id,lat:stop.lat,lon:stop.lon,label:stop.raw_text,number:stop.position}))}
                    lines={route.geometry?.coordinates.length?[{geometry:route.geometry,color:ROUTE_COLORS[0]}]:[]}/>
                </Suspense>
              </section>
              {loaded&&<ProofButton loadingRoute={route.id} online={online}
                capture={{profile,event:loadEvent,files:proofs,onSaved:()=>void reload()}}/>}
              <details className="driver-itinerary">
                <summary>{l('Detalii rută','Сведения о маршруте')}</summary>
                <dl><div><dt>{l('ID rută','ID маршрута')}</dt><dd>{route.id}</dd></div>
                  <div><dt>{l('Versiune','Версия')}</dt><dd>{route.version}</dd></div></dl>
                <button className="button secondary" onClick={()=>exportRoute(route)}>
                  <Download size={17}/>{l('Descarcă itinerarul','Скачать маршрут')}</button>
              </details>
            </section>
            {next&&<section className="panel next-stop">
              <header className="stop-section-title"><h2>{l('Următoarea oprire','Следующая остановка')}</h2></header>
              <div className="stop-content">{stopCard(route,next,loaded,true)}</div>
            </section>}
            {!!others.length&&<section className="panel other-stops">
              <header className="stop-section-title"><h2>{next?l('Celelalte opriri','Остальные остановки'):l('Opriri','Остановки')}</h2></header>
              <ol className="courier-stops">{others.map(stop=>{
                const event=stopEvent(route,stop)
                const state=stop.cargo_status==='RETURNED'?label('CARGO_RETURNED',l):
                  stop.reconciled_event_id?label(stop.attempt_outcome||'APPLIED',l):
                  removed(stop)&&!stop.attempt_outcome?label('STOP_INACTIVE',l):event?.status==='LOCAL'?l(...savedOnPhone):
                  event?.status==='ACCEPTED'?l('Sincronizat','Синхронизировано'):
                  stop.route_issue||event?.code?l('Necesită verificare','Требует проверки'):
                  stop.attempt_outcome?label(stop.attempt_outcome,l):displayTime(stop.eta,locale,route.timezone||profile.timezone)
                return <li key={stop.id}><details>
                  <summary><span className="stop-number">{stop.position}</span><strong>{stop.raw_text}</strong><small>{state}</small></summary>
                  <div className="stop-content">{stopCard(route,stop,loaded,false)}</div>
                </details></li>
              })}</ol>
            </section>}
          </article>
        })}
    </main>
    {showProofQueue&&<Dialog title={l('Dovezi salvate pe telefon','Подтверждения на телефоне')} onClose={()=>setShowProofQueue(false)}>
      <Failure error={proofError}/>
      {proofs.length?<ul className="plain-list proof-items">
        {proofs.map(item=><li key={item.id} className="proof-retention-item">
          <div className="proof-file-line"><strong>{proofLabel(item.kind,l)}</strong>
            <time dateTime={new Date(item.savedAt).toISOString()}>
              {new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'short',timeZone:profile.timezone}).format(item.savedAt)}</time></div>
          <span>{item.code?label(item.code,l):l('Așteaptă sincronizarea','Ожидает синхронизации')}</span>
          <div className="proof-file-actions">
            {removeProofId===item.id?<>
              <button className="button secondary" onClick={()=>setRemoveProofId(undefined)}>{l('Renunță','Отмена')}</button>
              <button className="button primary" onClick={()=>void resolveLocalProof(item.id,'REMOVE')}>
                {l('Confirmă eliminarea locală','Подтвердить удаление с телефона')}</button>
            </>:<>
              {item.code&&<button className="text-button" disabled={!online} onClick={()=>void resolveLocalProof(item.id,'RETRY')}>
                {l('Reîncearcă','Повторить')}</button>}
              <button className="text-button" onClick={()=>downloadFile(item.image,'dovada-'+item.id+
                (item.image.type==='image/jpeg'?'.jpg':'.png'))}>{l('Descarcă o copie','Скачать копию')}</button>
              <button className="text-button" onClick={()=>setRemoveProofId(item.id)}>{l('Elimină de pe telefon','Удалить с телефона')}</button>
            </>}
          </div>
        </li>)}
      </ul>:<Empty>{l('Coada de dovezi este goală.','Очередь подтверждений пуста.')}</Empty>}
    </Dialog>}
    {outcome&&!expired&&<Dialog title={outcome.type==='DELIVERED'?l('Confirmă livrarea','Подтвердите доставку'):l('Înregistrează rezultatul','Укажите результат')} onClose={()=>{if(!busy){setOutcome(null);setReason('');setPayment('')}}}>
      <Failure error={error}/><p><MapPin size={17}/> {outcome.stop.raw_text}</p>
      {outcome.type!=='DELIVERED'&&<label className="field">{l('Motiv','Причина')}<textarea value={reason}
        onChange={e=>setReason(e.target.value)} maxLength={400}/></label>}
      {due>0&&<>
        <p className="cash-due">{l('Ramburs de încasat','Сумма к оплате')} <strong>{money(due,locale,outcome.stop.currency||'MDL')}</strong></p>
        <PaymentMethodField value={payment} onChange={setPayment} disabled={busy}/>
      </>}
      <div className="form-actions"><button className="button primary" disabled={busy||
        (outcome.type==='DELIVERED'?due>0&&!payment:!reason.trim())} onClick={()=>void action(outcome.route,outcome.type,
          outcome.stop,reason.trim()||undefined,due>0&&payment?{amount:due,method:payment}:undefined)}>
        {l('Salvează rezultatul','Сохранить результат')}</button></div>
    </Dialog>}
  </div>
}

