import {lazy,Suspense,useEffect,useMemo,useRef,useState} from 'react'
import {CalendarClock,Check,ChevronRight,Clock3,MapPin,Route as RouteIcon,Truck} from 'lucide-react'
import {api,ApiError,displayTime,post,useQuery} from './api'
import {Badge,Dialog,Empty,Failure,formatNumber,Loading,SectionTitle} from './components'
import {label,useLanguage} from './i18n'
import type {ShiftLabel,Accepted,Delivery,Fleet,Plan,PlanningInputs,PlanStopLabel,Profile,RouteReplacement} from './types'
import type {MapItem} from './MapView'
import {DraftOrder,type DraftOrderData,type ManualRoute} from './DraftOrder'
import {PlanReview} from './PlanReview'
import {ROUTE_COLORS as COLORS} from './cartography'
function shiftLabel(shift:ShiftLabel) {
  const time=shift.start_time&&shift.end_time?shift.start_time.slice(0,5)+'–'+shift.end_time.slice(0,5):''
  return [shift.vehicle_name,shift.driver_name,shift.round_label,time].filter(Boolean).join(' · ')
}

const MapView=lazy(()=>import('./MapView'))
type PlanHistoryItem={id:string;state:string;published_at:string|null;created_at:string;outcome:string|null;replaces_route_id:string|null}
type Editor={mode:'manual';depotId:string;inputsToken:string;data:DraftOrderData}|{mode:'edit';planId:string;revision:number;data:DraftOrderData}

function backlogConflict(error:unknown) {
  return error instanceof ApiError&&['NEW_DELIVERIES_IN_BACKLOG','PLAN_BACKLOG_CHANGED'].includes(error.code)
}

function inputsChanged(changes:Plan['changes']) {
  return !!(changes?.settings_changed||changes?.fleet_changed||changes?.route_changed||changes?.routing_changed||changes?.changed_deliveries.length)
}

export function Planning({date,revision,profile,crmBlocked,replacement,onOpenDispatch,onPublished}:{date:string;revision:number;profile:Profile;
  crmBlocked:boolean;replacement?:RouteReplacement;onOpenDispatch:()=>void;onPublished:()=>void}) {
  const {l,locale}=useLanguage()
  const query='?date='+date
  const routeQuery=replacement?'&replaces_route_id='+replacement.route_id:''
  const [local,setLocal]=useState(0)
  const inputs=useQuery<PlanningInputs>('/v1/planning-inputs'+query+routeQuery+
    (replacement?'&replaces_route_version='+replacement.route_version:''),revision+local)
  const history=useQuery<{items:PlanHistoryItem[]}>('/v1/planning-jobs'+query+routeQuery,revision+local)
  const [selection,setJob]=useState<string|null>()
  const latestPlan=history.data?.items.find(item=>(replacement||!item.replaces_route_id)&&
    (item.state==='QUEUED'||item.state==='RUNNING'||item.state==='DONE'&&['FEASIBLE','FEASIBLE_TIME_LIMIT'].includes(item.outcome||'')))
  const chosenJob=selection===undefined?latestPlan?.id:selection
  const [chosenDepot,setDepot]=useState('')
  const [budget,setBudget]=useState(30)
  const [locks,setLocks]=useState<Record<string,string>>({})
  const [approvedBacklog,setApprovedBacklog]=useState<string|null>(null)
  const [optional,setOptional]=useState(false)
  const [unloaded,setUnloaded]=useState(false)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const [poll,setPoll]=useState(0)
  const started=useRef<{fingerprint:string;key:string}|undefined>(undefined)
  const [timeKey,setTimeKey]=useState(()=>crypto.randomUUID())
  const [editing,setEditing]=useState<Editor|null>(null)
  const [mapMode,setMapMode]=useState<'pins'|'routes'|'both'>('both')
  const [publishKey,setPublishKey]=useState(()=>crypto.randomUUID())
  const depots=inputs.data?.depots||[]
  const inputsToken=inputs.data?.inputs_token
  const depot=depots.find(d=>d.id===chosenDepot)?.id||depots[0]?.id||''
  const ready=inputs.data?.stops||[]
  const shifts=inputs.data?.shifts||[]
  const stopCount=inputs.data?.stop_count??0
  const shiftCount=inputs.data?.shift_count??0
  const timing=inputs.data?.planning_time
  const timeFormat=new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'medium',timeZone:profile.timezone})
  const job=useQuery<Plan>(chosenJob?'/v1/planning-jobs/'+chosenJob:null,poll+revision)
  const state=job.data?.state
  const terminal=!!state&&['DONE','FAILED','STALE','CANCELLED'].includes(state)
  useEffect(()=>{
    if(!chosenJob||terminal||job.loading)return
    const timer=setTimeout(()=>setPoll(n=>n+1),1000)
    return ()=>clearTimeout(timer)
  },[chosenJob,terminal,job.loading,poll])
  useEffect(()=>{
    if(chosenJob&&terminal)setLocal(n=>n+1)
  },[chosenJob,terminal])
  function showPlan(id:string|null) {
    setJob(id);setPoll(n=>n+1);setError(undefined);setApprovedBacklog(null);setOptional(false);setUnloaded(false)
    setPublishKey(crypto.randomUUID());setMapMode('both')
  }
  function proposal(depotId:string,token:string,manual?:ManualRoute[]) {
    return {date,depot_id:depotId,inputs_token:token,
      ...(manual?{manual_routes:manual}:{search_budget_seconds:budget,locks}),
      ...(replacement&&{replacement:{route_id:replacement.route_id,route_version:replacement.route_version}})}
  }
  async function createProposal(body:ReturnType<typeof proposal>,key:string) {
    setError(undefined)
    try {
      const result=await post<Accepted>('/v1/planning-jobs',body,key)
      showPlan(result.job_id);setLocal(n=>n+1);started.current=undefined
    }catch(cause){
      if(cause instanceof ApiError&&cause.status===409)setLocal(n=>n+1)
      throw cause
    }
  }
  const start=async()=>{
    if(!depot||!inputsToken)return
    const body=proposal(depot,inputsToken)
    const fingerprint=JSON.stringify(body)
    if(started.current?.fingerprint!==fingerprint)started.current={fingerprint,key:crypto.randomUUID()}
    setBusy(true);setError(undefined)
    try {await createProposal(body,started.current.key)}
    catch(e){setError(e)}finally{setBusy(false)}
  }
  async function publish() {
    if(!chosenJob)return
    setBusy(true);setError(undefined)
    try {
      await post('/v1/plans/'+chosenJob+'/publish',{approve_optional_omissions:optional,draft_revision:job.data?.draft_revision,
        ...(leaveNew&&{leave_new_in_backlog:true,backlog_hash:approvedBacklog}),
        ...(job.data?.snapshot.replacement&&{confirm_unloaded:unloaded})},publishKey)
      setPoll(n=>n+1)
      onPublished()
    }catch(e){
      if(backlogConflict(e))setApprovedBacklog(null)
      setError(e);setPoll(n=>n+1)
    }finally{setBusy(false)}
  }
  const cancel=async()=>{
    if(!chosenJob)return
    setBusy(true);setError(undefined)
    try {await api('/v1/planning-jobs/'+chosenJob,{method:'DELETE'})}
    catch(e){setError(e)}finally{setPoll(n=>n+1);setBusy(false)}
  }
  async function changeTiming() {
    setBusy(true);setError(undefined)
    try {
      if(timing)await api('/v1/planning-time/'+timing.id,{method:'DELETE'})
      else {
        await post('/v1/planning-time',{date,...(replacement&&{replaces_route_id:replacement.route_id})},timeKey)
      }
      setTimeKey(crypto.randomUUID())
    }catch(e){setError(e)}finally{setLocal(n=>n+1);setBusy(false)}
  }
  const legacy=!!job.data?.result&&!job.data.snapshot.review
  const legacyFleet=useQuery<Fleet>(legacy?'/v1/fleet'+query:null,revision)
  const legacyDeliveries=useQuery<{items:Delivery[]}>(legacy?'/v1/deliveries'+query+'&limit=200':null,revision)
  const known=useMemo(()=>{
    const current=job.data?.snapshot
    if(current?.review)return new Map<string,PlanStopLabel>(Object.entries(current.review.stops))
    const versions=new Map(current?.stops.map(stop=>[stop.id,stop.version]))
    return new Map<string,PlanStopLabel>(legacyDeliveries.data?.items.map(row=>[
      row.id,{external_id:row.external_id,raw_text:versions.get(row.id)===row.version?row.raw_text:undefined}
    ]))
  },[job.data?.snapshot,legacyDeliveries.data])
  const points=useMemo(()=>{
    const current=job.data
    const stops:MapItem[]=[]
    const selected=inputs.data?.depots.find(item=>item.id===depot)
    if(!current?.result){
      if(selected)stops.push({...selected,label:selected.name,kind:'depot'})
      inputs.data?.stops.forEach(item=>stops.push({...item,label:item.raw_text}))
      return stops
    }
    const frozenDepot=current.snapshot.depot
    if(frozenDepot)stops.push({...frozenDepot,kind:'depot',
      label:current.snapshot.review?.depot_name||inputs.data?.depots.find(item=>item.id===frozenDepot.id)?.name||frozenDepot.id})
    if(mapMode==='routes'&&current.result.routes.length)return stops
    if(mapMode==='pins'||!current.result.routes.length) {
      current.snapshot.stops.forEach(item=>stops.push({...item,label:known.get(item.id)?.raw_text||known.get(item.id)?.external_id||item.id}))
      return stops
    }
    const byId=new Map(current.snapshot.stops.map(item=>[item.id,item]))
    current.result.routes.forEach((route,i)=>route.stops.forEach((visit,index)=>{
      const point=byId.get(visit.id)
      if(point)stops.push({...point,label:known.get(visit.id)?.raw_text||known.get(visit.id)?.external_id||visit.id,
        color:COLORS[i%COLORS.length],number:index+1})
      byId.delete(visit.id)
    }))
    byId.forEach(item=>stops.push({...item,label:known.get(item.id)?.raw_text||known.get(item.id)?.external_id||item.id}))
    return stops
  },[job.data,inputs.data,known,depot,mapMode])
  const lines=useMemo(()=>mapMode==='pins'?[]:job.data?.result?.routes.filter(r=>r.geometry)
    .map((r,i)=>({geometry:r.geometry,color:COLORS[i%COLORS.length]}))||[],[job.data,mapMode])
  const result=job.data?.result
  const routingLabel=result?.matrix_version==='demo-graph-1'?l('Traseu schematic','Схематический маршрут'):
    result?.matrix_version?l('Rețea rutieră OSRM','Дорожная сеть OSRM'):undefined
  const changes=job.data?.changes
  const leaveNew=approvedBacklog!==null&&approvedBacklog===changes?.backlog_hash
  const reviewBacklog=backlogConflict(error)
  const stale=inputsChanged(changes)
  const routeChanges=inputs.data?.replacement?.changes||[]
  const blockers=routeChanges.some(item=>item.state==='blocked')
  const preparedReplacement=job.data?.snapshot.replacement
  const running=!!chosenJob&&!terminal
  const failure=job.data?.error_code
  let progress=''
  if (running) {
    const status=state==='RUNNING'?(job.data?.phase||'RUNNING'):failure?'PLAN_RETRY_QUEUED':'PLAN_QUEUED'
    progress=label(status,l)
  } else if (state==='FAILED'||state==='CANCELLED') {
    progress=label(state==='FAILED'?'PLAN_FAILED':'PLAN_CANCELLED',l)
  }
  const feasible=!!result?.routes.length&&['FEASIBLE','FEASIBLE_TIME_LIMIT'].includes(result.status)
  const shiftNames=new Map((legacyFleet.data?.shifts||shifts).map(x=>[x.id,shiftLabel(x)]))
  Object.entries(job.data?.snapshot.review?.shifts||{}).forEach(([id,shift])=>shiftNames.set(id,shiftLabel(shift)))
  const stopLimit=inputs.data?.max_stops??200
  const shiftLimit=inputs.data?.max_shifts??10
  const limitCode=stopCount>stopLimit?'STOP_LIMIT_200':shiftCount>shiftLimit?'VEHICLE_LIMIT_10':null
  const unavailableLocks=Object.entries(locks).filter(([stop,shift])=>!ready.some(row=>row.id===stop)||!shifts.some(row=>row.id===shift))
  const canStart=!!inputsToken&&!inputs.loading&&!inputs.error&&!busy&&!running&&!!depot&&!!stopCount&&!!shiftCount&&!limitCode&&!blockers
  function openManual() {
    if(!inputsToken)return
    setEditing({mode:'manual',depotId:depot,inputsToken,data:{shifts:shifts.map(shift=>({id:shift.id,name:shiftLabel(shift)})),
      stops:ready.map(stop=>({...stop,required:!inputs.data?.allow_optional_omissions||stop.required}))}})
  }
  function openDraft(plan:Plan) {
    const review=plan.snapshot.review
    setEditing({mode:'edit',planId:plan.id,revision:plan.draft_revision,data:{
      shifts:plan.snapshot.vehicles.map(shift=>{
        const entry=review?.shifts?.[shift.id]
        return {id:shift.id,name:entry?shiftLabel(entry):shiftNames.get(shift.id)||shift.id}
      }),
      stops:plan.snapshot.stops.map(stop=>{
        const entry=review?.stops?.[stop.id]||known.get(stop.id)
        return {id:stop.id,required:stop.required,external_id:entry?.external_id||stop.id,raw_text:entry?.raw_text}
      }),
      initial:plan.result?.routes.map(route=>({vehicle:route.vehicle,stop_ids:route.stops.map(stop=>stop.id)})),
    }})
  }
  async function openLatestDraft(planId:string) {
    const latest=await api<Plan>('/v1/planning-jobs/'+planId)
    setPoll(n=>n+1)
    if(latest.state!=='DONE'||latest.published_at||!latest.result?.routes.length)throw new ApiError(409,'PLAN_NOT_EDITABLE')
    if(inputsChanged(latest.changes))throw new ApiError(409,'PLAN_STALE')
    openDraft(latest)
  }
  async function saveDraft(editor:Editor,routes:ManualRoute[],key:string) {
    if(editor.mode==='manual')await createProposal(proposal(editor.depotId,editor.inputsToken,routes),key)
    else {
      try {
        await api('/v1/plans/'+editor.planId+'/draft',{method:'PUT',
          headers:{'If-Match':String(editor.revision),'Content-Type':'application/json'},body:JSON.stringify({routes})})
      }catch(cause){
        if(cause instanceof ApiError&&[409,412].includes(cause.status))setPoll(n=>n+1)
        throw cause
      }
      setPublishKey(crypto.randomUUID());setPoll(n=>n+1)
    }
    setEditing(null)
  }
  return <div className="stack">
    <Failure error={(reviewBacklog?undefined:error)||job.error||inputs.error}/>
    <div className="dashboard-grid planning-grid">
      <section className="panel planning-settings">
        <SectionTitle title={replacement?l('Revizia rutei','Новая версия маршрута'):l('Setări de planificare','Параметры планирования')}
          subtitle={replacement?'v'+replacement.route_version:undefined}/>
        <div className="panel-pad stack compact-stack">
          {replacement&&<button className="text-button" onClick={onOpenDispatch}>
            {l('Înapoi în Execuție','Вернуться к исполнению')}
          </button>}
          {inputs.data&&<div className="planning-timer">
            <div role="status">
              {timing?<p><Clock3 size={16} aria-hidden="true"/><strong>{l('Măsurare începută','Замер начат')}</strong>
                <time dateTime={timing.started_at}>{timeFormat.format(new Date(timing.started_at))}</time></p>:
                <p>{l('Pornește când începi să organizezi livrările.','Запустите замер, когда начнёте организовывать доставки.')}</p>}
              {timing&&job.data&&!job.data.published_at&&job.data.planning_time_session_id!==timing.id&&
                <p className="hint">{l('Măsurarea se aplică următorului calcul.','Замер будет связан со следующим расчётом.')}</p>}
            </div>
            <button type="button" className={timing?'text-button':'button secondary'} disabled={busy||inputs.loading||!!inputs.error}
              onClick={()=>void changeTiming()}>
              {!timing&&<Clock3 size={17} aria-hidden="true"/>}
              {timing?l('Renunță la măsurare','Отменить замер'):l('Începe măsurarea','Начать замер')}
            </button>
          </div>}
          <label className="field">{l('Depozit','Склад')}<select value={depot} onChange={e=>setDepot(e.target.value)}>
            <option value="">{l('Selectează depozitul','Выберите склад')}</option>
            {depots.map(d=><option key={d.id} value={d.id}>{d.name}</option>)}
          </select></label>
          {inputs.data&&<div className="planning-counts"><span><MapPin size={17}/>{stopCount} {l('opriri disponibile','доступных остановок')}</span>
            <span><Truck size={17}/>{shiftCount} {l('ture disponibile','доступных смен')}</span></div>}
          {limitCode&&<p className="notice warn">{label(limitCode,l)}</p>}
          {blockers&&<p className="notice warn">{label('ROUTE_REVISION_ADDRESSES_PENDING',l)}</p>}
          {!!routeChanges.length&&<ul className="plain-list revision-changes">{routeChanges.map(item=><li key={item.id}>
            <div><strong>{item.external_id}</strong><small>{item.raw_text}</small></div><Badge value={item.state}/>
          </li>)}</ul>}
          {!!unavailableLocks.length&&inputs.data&&<button className="button secondary" onClick={()=>{
            setLocks(Object.fromEntries(Object.entries(locks).filter(([id])=>!unavailableLocks.some(([missing])=>missing===id))))
          }}>{l('Elimină fixările indisponibile','Удалить недоступные назначения')}</button>}
          <label className="field">{l('Buget solver','Лимит решателя')}<select value={budget} onChange={e=>setBudget(Number(e.target.value))}>
            <option value="5">5 s</option><option value="15">15 s</option><option value="30">30 s</option><option value="60">60 s</option>
          </select></label>
          {!!ready.length&&!!shifts.length&&!limitCode&&<details className="locks"><summary>{l('Fixează opriri pe o tură','Закрепить остановки за сменой')}</summary>
            {ready.map(item=><label className="field" key={item.id}>{item.external_id}
              <select value={locks[item.id]||''} onChange={e=>{const value=e.target.value;setLocks(old=>{
                const next={...old};if(value)next[item.id]=value;else delete next[item.id];return next})}}>
                <option value="">{l('Orice tură compatibilă','Любая подходящая смена')}</option>
                {shifts.map(s=><option key={s.id} value={s.id}>{shiftLabel(s)}</option>)}</select></label>)}</details>}
          <button className="button primary" onClick={()=>void start()}
            disabled={!canStart||!!unavailableLocks.length}>
            <RouteIcon size={18}/>{l('Calculează planul','Рассчитать план')}</button>
          <button className="button secondary" type="button" onClick={openManual}
            disabled={!canStart}>
            {l('Formează rutele manual','Составить маршруты вручную')}</button>
          <div role="status" aria-live="polite" aria-atomic="true" hidden={!progress}>
            {progress&&<div className={'notice planning-progress'+(state==='FAILED'?' error':failure?' warn':'')}>
              <Clock3 size={18} aria-hidden="true"/><div><strong>{progress}</strong>
                {failure&&<p>{label(failure,l)}</p>}</div>
            </div>}
          </div>
          {running&&<button className="button secondary" onClick={()=>void cancel()} disabled={busy}>{l('Anulează calculul','Отменить расчёт')}</button>}
          {reviewBacklog&&<Failure error={error}/>}
          {reviewBacklog&&!job.loading&&!job.error&&changes?.new_deliveries.length===0&&<p className="hint">
            {l('0 livrări noi în așteptare.','0 новых доставок в ожидании.')}</p>}
          {changes&&!!changes.new_deliveries.length&&<label className="check">
            <input type="checkbox" checked={leaveNew} disabled={busy||job.loading||!!job.error} onChange={e=>{
              setApprovedBacklog(e.target.checked?changes.backlog_hash:null);setError(undefined);setPublishKey(crypto.randomUUID())
            }}/>
            {l('Las în așteptare livrările noi','Оставить новые доставки в ожидании')} ({changes.new_deliveries.length})</label>}
          {feasible&&!!result?.unassigned.length&&<label className="check"><input type="checkbox" checked={optional}
            onChange={e=>{setOptional(e.target.checked);setPublishKey(crypto.randomUUID())}}/>
            {l('Aprob omiterea opririlor opționale','Разрешить пропуск необязательных остановок')}</label>}
          {job.data&&feasible&&state==='DONE'&&!job.data.published_at&&<button className="button secondary"
            disabled={stale||busy||job.loading||!!job.error} onClick={()=>job.data&&openDraft(job.data)}>
            {l('Editează opririle','Изменить остановки')}</button>}
          {preparedReplacement&&feasible&&state==='DONE'&&!job.data?.published_at&&<label className="check">
            <input type="checkbox" checked={unloaded} onChange={e=>{setUnloaded(e.target.checked);setPublishKey(crypto.randomUUID())}}/>
            {l('Confirm că marfa rutei vechi a rămas neîncărcată.','Подтверждаю, что груз прежнего маршрута ещё не загружен.')}
          </label>}
          {feasible&&state==='DONE'&&!job.data?.published_at&&<button className="button secondary strong" onClick={()=>void publish()}
            disabled={busy||job.loading||!!job.error||crmBlocked||stale||!!preparedReplacement&&!unloaded||
              !!changes?.new_deliveries.length&&!leaveNew||!!result?.unassigned.length&&!optional}>
            <Check size={18}/>{preparedReplacement?l('Publică revizia','Опубликовать новую версию'):l('Publică planul','Опубликовать план')}</button>}
          {job.data?.published_at&&<div className="notice good"><span>{l('Plan publicat.','План опубликован.')}</span>
            <button className="text-button" type="button" onClick={onOpenDispatch}>{l('Deschide execuția','Открыть исполнение')}</button></div>}
          {stale&&<p className="notice warn">{label(changes?.routing_changed?'PLAN_ROUTING_CHANGED':changes?.route_changed?'ROUTE_REVISION_CHANGED':
            changes?.settings_changed?'PLAN_SETTINGS_CHANGED':'PLAN_STALE',l)}</p>}
        </div>
      </section>
      <section className="panel map-panel"><SectionTitle title={l('Planul de traseu','План маршрутов')}
        subtitle={result?[label(result.status,l),routingLabel].filter(Boolean).join(' · '):
          l('Opririle pregătite pentru repartizare','Остановки, готовые к назначению')}>
          {!!state&& <Badge value={state}/>}</SectionTitle>
        {!!result?.routes.length&&<div className="planning-map-modes" role="group" aria-label={l('Afișare pe hartă','Отображение на карте')}>
          {(['pins','routes','both'] as const).map(mode=><button key={mode} type="button" className="button secondary"
            aria-pressed={mapMode===mode} onClick={()=>setMapMode(mode)}>{mode==='pins'?l('Pinuri','Точки'):
              mode==='routes'?l('Rute','Маршруты'):l('Pinuri și rute','Точки и маршруты')}</button>)}
        </div>}
        <Suspense fallback={<Loading/>}><MapView items={points} lines={lines} demo={profile.demo}/></Suspense>
        <div className="map-footer"><span><i className="map-dot depot-dot"/>{l('Depozit','Склад')}</span>
          {(!result?.routes.length||mapMode!=='routes')&&<span><i className="map-dot"/>{l('Oprire','Остановка')}</span>}
          {result&&(result.solver_version==='manual-1'?<span>{l('Plan manual','Ручной план')}</span>:
            <span><Clock3 size={15}/>{l('Solver','Решатель')} {formatNumber(result.solver_ms/1000,locale,1)} s</span>)}
          {chosenJob?<button className="text-button" type="button" onClick={()=>showPlan(null)} disabled={busy||running}>
            {l('Opriri de planificat','Остановки для планирования')}</button>:latestPlan&&
            <button className="text-button" type="button" onClick={()=>showPlan(latestPlan.id)} disabled={busy}>
              {l('Arată ultimul plan','Показать последний план')}</button>}</div>
      </section>
    </div>
    {job.data&&<PlanReview plan={job.data} names={shiftNames} labels={known} timezone={profile.timezone}/>}
    <section className="panel"><SectionTitle title={l('Calculele zilei','Расчёты за день')}/>
      {history.data?.items.length?<ul className="plain-list history">{history.data.items.map(item=>{
        const current=item.id===chosenJob?job.data:undefined
        const published=current?.published_at||item.published_at
        const status=published?'published':current?.result?.status||item.outcome||current?.state||item.state
        return <li key={item.id}><button className="text-button"
          onClick={()=>showPlan(item.id)}>
          <CalendarClock size={17}/>{displayTime(item.created_at,locale,profile.timezone)}<ChevronRight size={16}/></button><Badge value={status}/></li>
      })}</ul>
        :history.loading?<Loading/>:<Empty>{l('Niciun calcul pentru ziua aleasă.','На этот день расчётов нет.')}</Empty>}
    </section>
    {editing&&<DraftOrder key={editing.mode==='edit'?`${editing.planId}/${editing.revision}`:'manual'} {...editing.data}
      onClose={()=>setEditing(null)} onSubmit={(routes,key)=>saveDraft(editing,routes,key)}
      onOpenLatest={editing.mode==='edit'?()=>openLatestDraft(editing.planId):undefined}/>}
  </div>
}
