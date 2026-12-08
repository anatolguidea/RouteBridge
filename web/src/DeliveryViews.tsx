import {lazy,Suspense,useMemo,useState} from 'react'
import {ChevronRight,Clock3,FileText,FileSpreadsheet,Link2,MapPin,Search,Upload} from 'lucide-react'
import {ApiError,api,money,post,useQuery} from './api'
import {Badge,Dialog,Empty,Failure,formatNumber,Loading} from './components'
import {label,useLanguage,type L} from './i18n'
import type {Accepted,Connection,Delivery,Job,Profile} from './types'
import {DeliveryHistoryDialog} from './DeliveryHistoryDialog'
import {ShipmentDetailDialog} from './ShipmentDetails'
import {SourceOverlapDialog,type SourceMatchesSummary} from './SourceOverlapDialog'
const MapView=lazy(()=>import('./MapView'))

const eligibilityValues=['ready','blocked','excluded','cancelled']
const legacyExecution=['pending','in_progress']
const stages=['ready','allocated','accepted','loaded','en_route','at_stop','pickup_ready','awaiting_pickup','picked_up','delivered','failed','rescheduled']
const sizeValues=['small','large','unknown']
const bulkValues=['oversized','standard','unknown']
type Filters={status:string;execution:string;source:string;size:string;threshold:string;bulk:string}
const emptyFilters:Filters={status:'',execution:'',source:'',size:'',threshold:'30',bulk:''}
const batchLimit=20
type StagedPin={item:Delivery;lat:number;lon:number}

function savedFilters(key:string):Filters {
  try {
    const saved=JSON.parse(localStorage.getItem(key)||'null')
    return {
      status:eligibilityValues.includes(saved?.status)?saved.status:'',
      execution:[...legacyExecution,...stages].includes(saved?.execution)?saved.execution:'',
      source:typeof saved?.source==='string'&&/^[a-f\d]{8}(?:-[a-f\d]{4}){3}-[a-f\d]{12}$/i.test(saved.source)?saved.source:'',
      size:sizeValues.includes(saved?.size)?saved.size:'',
      bulk:bulkValues.includes(saved?.bulk)?saved.bulk:'',
      threshold:Number(saved?.threshold)>=0.001&&Number(saved?.threshold)<=10000?String(saved.threshold):'30'
    }
  }catch{return emptyFilters}
}

export function Deliveries({query,revision,onPin,originalDate,refresh,profile,overlaps}:{query:string;revision:number;
  onPin:(item:Delivery)=>void;originalDate:string;refresh:()=>void;profile:Profile;overlaps?:SourceMatchesSummary}) {
  const {l,locale}=useLanguage()
  const storageKey='rb-delivery-filters:'+profile.tenant_id+':'+profile.user.id
  const [filters,setFilters]=useState(()=>savedFilters(storageKey))
  const [search,setSearch]=useState('')
  const [page,setPage]=useState<{key:string;cursor:string}|null>(null)
  const [item,setItem]=useState<Delivery|null>(null)
  const [rescheduleDate,setRescheduleDate]=useState(originalDate)
  const [error,setError]=useState<unknown>()
  const [busy,setBusy]=useState(false)
  const [historyId,setHistoryId]=useState<string|null>(null)
  const [detailId,setDetailId]=useState<string|null>(null)
  const [sourceReviewId,setSourceReviewId]=useState<string|null>(null)
  const [batch,setBatch]=useState<StagedPin[]>([])
  const [batchMode,setBatchMode]=useState(false)
  const [editingPin,setEditingPin]=useState<Delivery|null>(null)
  const [reviewBatch,setReviewBatch]=useState(false)
  const [batchError,setBatchError]=useState<unknown>()
  const [batchBusy,setBatchBusy]=useState(false)
  const [batchSaved,setBatchSaved]=useState<number|null>(null)
  const connections=useQuery<{items:Connection[]}>('/v1/connections',revision)
  const params=new URLSearchParams(query)
  params.set('limit','100')
  if(filters.status)params.set('status',filters.status)
  if(filters.execution)params.set(legacyExecution.includes(filters.execution)?'execution_state':'stage',filters.execution)
  if(filters.source)params.set('source_id',filters.source)
  if(filters.bulk)params.set('bulk',filters.bulk)
  const grams=Math.round(Number(filters.threshold)*1000)
  const validThreshold=Number.isFinite(grams)&&grams>=1&&grams<=10_000_000
  if(filters.size==='unknown'||filters.size&&validThreshold)params.set('size',filters.size)
  if(validThreshold&&filters.size)params.set('size_threshold_grams',String(grams))
  const key=params.toString()
  const cursor=page?.key===key?page.cursor:''
  if(cursor)params.set('cursor',cursor)
  const data=useQuery<{items:Delivery[];next_cursor:string|null}>('/v1/deliveries?'+params,revision)
  function updateFilters(next:Filters) {
    setFilters(next);setPage(null)
    try{localStorage.setItem(storageKey,JSON.stringify(next))}catch{/* Filters still apply in the current session. */}
  }
  const shown=useMemo(()=>{
    const text=search.toLocaleLowerCase(locale).trim()
    return (data.data?.items||[]).filter(x=>[x.external_id,x.raw_text,x.contact_name||''].some(value=>value.toLocaleLowerCase(locale).includes(text)))
  },[data.data,locale,search])
  async function reschedule() {
    if(!item) return
    setBusy(true);setError(undefined)
    try {await post('/v1/deliveries/'+item.id+'/reschedule',{date:rescheduleDate},undefined,{'If-Match':String(item.version)});setItem(null);refresh()}
    catch(e){setError(e)}finally{setBusy(false)}
  }
  function stagePin(item:Delivery,lat:number,lon:number) {
    setBatch(current=>[...current.filter(pin=>pin.item.id!==item.id),{item,lat,lon}])
    setEditingPin(null)
    setBatchSaved(null)
  }
  async function confirmBatch() {
    setBatchBusy(true);setBatchError(undefined)
    try {
      await post('/v1/deliveries/address-confirmations',{items:batch.map(({item,lat,lon})=>({
        delivery_id:item.id,version:item.version,lat,lon
      }))})
      setBatchSaved(batch.length);setBatch([]);setBatchMode(false);setReviewBatch(false);refresh()
    }catch(cause){setBatchError(cause);refresh()}finally{setBatchBusy(false)}
  }
  const pendingPin=batch.find(pin=>pin.item.id===editingPin?.id)
  const failedDelivery=batchError instanceof ApiError?batchError.details.delivery_id:undefined
  return <section className="panel">
    {!!overlaps?.items.length&&<details className="source-overlap-notice">
      <summary>{l('Posibile suprapuneri între surse','Возможные совпадения между источниками')} · {overlaps.items.length}{overlaps.more?'+':''}</summary>
      <ul className="plain-list">{overlaps.items.map(row=><li key={row.id}>
        <span><strong>{row.external_id}</strong> · {row.source}<br/>{row.raw_text}</span>
        <button className="text-button" onClick={()=>setSourceReviewId(row.id)}>{l('Compară sursele','Сравнить источники')}</button>
      </li>)}</ul>
    </details>}
    <div className="table-toolbar delivery-filters">
      <label className="search"><Search size={17}/><input value={search} onChange={e=>setSearch(e.target.value)}
        placeholder={l('Caută în pagina curentă','Поиск на текущей странице')} aria-label={l('Caută livrări','Найти доставку')}/></label>
      <label className="inline-field"><span>{l('Eligibilitate','Готовность')}</span>
        <select value={filters.status} onChange={e=>updateFilters({...filters,status:e.target.value})}>
          <option value="">{l('Toate','Все')}</option>{eligibilityValues.map(status=><option key={status} value={status}>{label(status,l)}</option>)}
        </select></label>
      <label className="inline-field"><span>{l('Execuție','Исполнение')}</span>
        <select value={filters.execution} onChange={e=>updateFilters({...filters,execution:e.target.value})}>
          <option value="">{l('Toate','Все')}</option>{[...legacyExecution,...stages].map(status=><option key={status} value={status}>{label(status,l)}</option>)}
        </select></label>
      <label className="inline-field"><span>{l('Sursă','Источник')}</span>
        <select value={filters.source} onChange={e=>updateFilters({...filters,source:e.target.value})}>
          <option value="">{l('Toate','Все')}</option>
          {filters.source&&!connections.data?.items.some(item=>item.id===filters.source)&&
            <option value={filters.source}>{l('Sursă selectată','Выбранный источник')}</option>}
          {connections.data?.items.map(source=><option key={source.id} value={source.id}>{source.name}</option>)}
        </select></label>
      <label className="inline-field"><span>{l('Mărime după greutate','Размер по весу')}</span>
        <select value={filters.size} onChange={e=>updateFilters({...filters,size:e.target.value})}>
          <option value="">{l('Toate','Все')}</option>
          <option value="small">{l('Mici','Малые')}</option>
          <option value="large">{l('Mari','Крупные')}</option>
          <option value="unknown">{l('Greutate necunoscută','Вес неизвестен')}</option>
        </select></label>
      {['small','large'].includes(filters.size)&&<label className="inline-field weight-threshold">
        <span>{l('Prag în kg','Порог в кг')}</span>
        <input type="number" value={filters.threshold} min="0.001" max="10000" step="0.001" aria-invalid={!validThreshold}
          onChange={e=>updateFilters({...filters,threshold:e.target.value})} onBlur={()=>{
            if(!validThreshold)updateFilters({...filters,threshold:'30'})
          }}/>
      </label>}
      <label className="inline-field"><span>{l('Volum și gabarit','Объём и габариты')}</span>
        <select value={filters.bulk} onChange={event=>updateFilters({...filters,bulk:event.target.value})}>
          <option value="">{l('Toate','Все')}</option>
          <option value="oversized">{l('Voluminoase','Крупногабаритные')}</option>
          <option value="standard">{l('Standard','Стандартные')}</option>
          <option value="unknown">{l('Gabarit necunoscut','Габариты неизвестны')}</option>
        </select></label>
      {(filters.status||filters.execution||filters.source||filters.size||filters.bulk)&&<button className="text-button" onClick={()=>updateFilters(emptyFilters)}>
        {l('Resetează filtrele','Сбросить фильтры')}</button>}
      <span className="small-label">{shown.length} {l('afișate','показано')}</span>
    </div>
    <div className="delivery-batch-bar">
      {batchMode?<><span>{l('Pinuri pregătite','Подготовлено точек')} {batch.length} / {batchLimit}</span>
        <div className="row-actions">
          <button className="button secondary" disabled={!batch.length} onClick={()=>{setBatchError(undefined);setReviewBatch(true)}}>
            {l('Verifică lotul','Проверить пакет')}</button>
          <button className="text-button" onClick={()=>{setBatch([]);setBatchMode(false)}}>{l('Renunță la lot','Отменить пакет')}</button>
        </div></>:<button className="text-button" onClick={()=>{setBatchMode(true);setBatchSaved(null)}}>
          <MapPin size={16}/>{l('Corectează pinuri în lot','Исправить точки пакетом')}</button>}
      {batchSaved!==null&&<span role="status">{l('Pinuri confirmate','Подтверждено точек')} {batchSaved}</span>}
    </div>
    <Failure error={data.error||connections.error}/>
    {data.loading&&!data.data?<Loading/>:shown.length?<div className="table-scroll"><table className="delivery-table" role="table">
      <thead role="rowgroup"><tr role="row">
        <th scope="col" role="columnheader">{l('Comandă','Заказ')}</th><th scope="col" role="columnheader">{l('Destinație','Адрес')}</th>
        <th scope="col" role="columnheader">{l('Interval','Окно')}</th><th scope="col" role="columnheader">{l('Greutate','Вес')}</th>
        <th scope="col" role="columnheader">{l('Ramburs','Наложенный платёж')}</th><th scope="col" role="columnheader">{l('Stare','Статус')}</th>
        <th scope="col" role="columnheader">{l('Acțiuni','Действия')}</th></tr></thead>
      <tbody role="rowgroup">{shown.map(row=><tr key={row.id} role="row">
        <td role="cell" className="delivery-order"><strong>{row.external_id}</strong><small>{row.source}</small></td>
        <td role="cell" className="delivery-address"><strong>{row.raw_text}</strong><small>{row.contact_name}</small>
          {row.issues.length>0&&<em>{row.issues.map(code=>label(code,l)).join(' · ')}</em>}</td>
        <td role="cell" className="delivery-window"><span className="delivery-value-label" aria-hidden="true">{l('Interval','Окно')}</span>
          {row.window_start.slice(0,5)}–{row.window_end.slice(0,5)}</td>
        <td role="cell" className="delivery-weight"><span className="delivery-value-label" aria-hidden="true">{l('Greutate','Вес')}</span>
          {row.weight_grams===null?'–':formatNumber(row.weight_grams/1000,locale,2)+' kg'}</td>
        <td role="cell" className="delivery-cash"><span className="delivery-value-label" aria-hidden="true">{l('Ramburs','Наложенный платёж')}</span>
          {row.cod_minor===null?'–':money(row.cod_minor,locale,row.currency||'MDL')}</td>
        <td role="cell" className="delivery-status"><Badge value={row.source_primary_id?'SOURCE_LINKED':
          row.stage||(row.execution_state==='pending'?row.eligibility_state:row.execution_state)}/></td>
        <td role="cell" className="delivery-actions"><div className="row-actions">
          {!row.source_primary_id&&(batchMode?<button className="text-button" disabled={batch.length>=batchLimit&&!batch.some(pin=>pin.item.id===row.id)}
            onClick={()=>setEditingPin(row)}><MapPin size={15}/>
            {batch.some(pin=>pin.item.id===row.id)?l('Verifică pinul','Проверить точку'):l('Pregătește pinul','Подготовить точку')}</button>
            :<button type="button" className="text-button" onClick={()=>onPin(row)}><MapPin size={15}/>{l('Pin','Точка')}</button>)}
          {!batchMode&&<button type="button" className="text-button" onClick={()=>setSourceReviewId(row.id)}><Link2 size={15}/>
            {l('Surse','Источники')}</button>}
          <button type="button" className="text-button" onClick={()=>setDetailId(row.id)}><FileText size={15}/>
            {l('Detalii','Сведения')}</button>
          <button type="button" className="text-button" onClick={()=>setHistoryId(row.id)}><Clock3 size={15}/>{l('Istoric','История')}</button>
          {['failed','rescheduled'].includes(row.execution_state)&&<button className="text-button" onClick={()=>{setItem(row);setRescheduleDate(originalDate)}}>
            {l('Reprogramează','Перенести')}</button>}</div></td></tr>)}</tbody>
    </table></div>:data.data&&<Empty>{l('Nu sunt livrări pentru selecția curentă.','Для выбранных условий доставок нет.')}</Empty>}
    {(cursor||data.data?.next_cursor)&&<div className="panel-actions">
      {cursor&&<button className="button secondary" onClick={()=>setPage(null)}>{l('Prima pagină','Первая страница')}</button>}
      {data.data?.next_cursor&&<button className="button secondary" onClick={()=>setPage({key,cursor:data.data?.next_cursor||''})}>{l('Pagina următoare','Следующая страница')}<ChevronRight size={16}/></button>}
    </div>}
    {detailId&&<ShipmentDetailDialog key={detailId} id={detailId} onClose={()=>setDetailId(null)} onHistory={()=>{
      setHistoryId(detailId);setDetailId(null)
    }}/>}
    {historyId&&<DeliveryHistoryDialog key={historyId} id={historyId} timezone={profile.timezone} onClose={()=>setHistoryId(null)}/>}
    {sourceReviewId&&<SourceOverlapDialog key={sourceReviewId} id={sourceReviewId} onClose={()=>setSourceReviewId(null)} onChange={refresh}/>}
    {editingPin&&<PinDialog item={pendingPin?{...editingPin,lat:pendingPin.lat,lon:pendingPin.lon}:editingPin}
      demo={profile.demo} onClose={()=>setEditingPin(null)} onSave={refresh} onStage={(lat,lon)=>stagePin(editingPin,lat,lon)}/>}
    {reviewBatch&&<Dialog title={l('Verifică pinurile din lot','Проверьте точки в пакете')} onClose={()=>{if(!batchBusy)setReviewBatch(false)}}>
      <Failure error={batchError}/>
      <ul className="delivery-history">{batch.map(pin=><li key={pin.item.id}>
        <strong>{pin.item.external_id} · {pin.item.raw_text}</strong>
        <span>{pin.lat.toFixed(5)}, {pin.lon.toFixed(5)}</span>
        {failedDelivery===pin.item.id&&<p className="notice warn">{l('Verifică din nou această livrare.','Проверьте эту доставку ещё раз.')}</p>}
        <button type="button" className="text-button" disabled={batchBusy} onClick={()=>setBatch(current=>current.filter(item=>item.item.id!==pin.item.id))}>
          {l('Elimină din lot','Убрать из пакета')}</button>
      </li>)}</ul>
      <div className="form-actions"><button type="button" className="button primary" onClick={()=>void confirmBatch()} disabled={batchBusy||!batch.length}>
        <MapPin size={16}/>{l('Confirmă lotul','Подтвердить пакет')}</button></div>
    </Dialog>}
    {item&&<Dialog title={l('Reprogramează livrarea','Перенести доставку')} onClose={()=>{if(!busy)setItem(null)}}>
      <Failure error={error}/><label className="field">{l('Ziua nouă','Новый день')}<input type="date" value={rescheduleDate} onChange={e=>setRescheduleDate(e.target.value)}/></label>
      <div className="form-actions"><button className="button primary" onClick={()=>void reschedule()} disabled={busy||!rescheduleDate}>{l('Salvează','Сохранить')}</button></div>
    </Dialog>}
  </section>
}

type Candidate={lat:number;lon:number;label:string;precision:string}

function candidatePrecision(precision:string,l:L) {
  if(precision==='previously_confirmed')return l('Pin confirmat anterior în această firmă','Точка ранее подтверждена в этой компании')
  if(precision==='house_number_match')return l('Numărul imobilului corespunde','Номер дома совпадает')
  return l('Poziție orientativă','Ориентировочное положение')
}
export function PinDialog({item,onClose,onSave,demo,onStage}:{item:Delivery;onClose:()=>void;onSave:()=>void;demo:boolean;
  onStage?:(lat:number,lon:number)=>void}) {
  const {l}=useLanguage()
  const [lat,setLat]=useState(item.lat?.toString()||'')
  const [lon,setLon]=useState(item.lon?.toString()||'')
  const [error,setError]=useState<unknown>()
  const [busy,setBusy]=useState(false)
  const [candidates,setCandidates]=useState<Candidate[]|null>(null)
  const [lookup,setLookup]=useState(false)
  const number=(x:string)=>Number(x.replace(',','.'))
  const valid=!!lat.trim()&&!!lon.trim()&&Math.abs(number(lat))<=90&&Math.abs(number(lon))<=180
  const setPin=(y:number,x:number)=>{setLat(String(y));setLon(String(x))}
  const pins=useMemo(()=>valid?[{id:item.id,lat:number(lat),lon:number(lon),label:item.raw_text}]:[],[valid,lat,lon,item.id,item.raw_text])
  async function save() {
    if(!valid)return
    if(onStage){onStage(number(lat),number(lon));return}
    setBusy(true);setError(undefined)
    try {await post('/v1/deliveries/'+item.id+'/address-confirmations',{lat:number(lat),lon:number(lon)},undefined,{'If-Match':String(item.version)});onSave()}
    catch(e){setError(e)}finally{setBusy(false)}
  }
  async function find() {
    setLookup(true);setError(undefined)
    try {setCandidates(await api<Candidate[]>('/v1/deliveries/'+item.id+'/address-candidates'))}
    catch(e){setError(e)}finally{setLookup(false)}
  }
  return <Dialog title={l('Confirmă adresa de livrare','Подтвердите адрес доставки')} onClose={()=>{if(!busy)onClose()}} wide>
    <div className="stack compact-stack">
      <div className="address-original"><strong>{item.raw_text}</strong><small>{item.external_id} · {item.issues.map(code=>label(code,l)).join(' · ')||label(item.eligibility_state,l)}</small></div>
      <Failure error={error}/>
      <Suspense fallback={<Loading/>}><MapView items={pins} onPick={setPin} demo={demo} compact/></Suspense>
      <div className="form-grid"><label className="field">{l('Latitudine','Широта')}<input inputMode="decimal" value={lat} onChange={e=>setLat(e.target.value)}/></label>
        <label className="field">{l('Longitudine','Долгота')}<input inputMode="decimal" value={lon} onChange={e=>setLon(e.target.value)}/></label></div>
      {candidates?.length?<ul className="plain-list">{candidates.map(c=><li key={c.lat+':'+c.lon}>
        <div><button className="text-button" onClick={()=>setPin(c.lat,c.lon)}>{c.label}</button>
          {c.precision!=='synthetic_demo'&&<small className="hint address-candidate-precision">{candidatePrecision(c.precision,l)}</small>}</div></li>)}</ul>
        :candidates&&<p>{l('Niciun candidat disponibil.','Подходящих адресов нет.')}</p>}
      <div className="form-actions split"><button className="button secondary" onClick={()=>void find()} disabled={lookup}><Search size={17}/>{l('Caută candidați','Найти адреса')}</button>
        <button className="button primary" onClick={()=>void save()} disabled={!valid||busy}><MapPin size={17}/>
          {onStage?l('Adaugă în lot','Добавить в пакет'):l('Confirmă pinul','Подтвердить точку')}</button></div>
    </div>
  </Dialog>
}

type Preview={headers:string[];fields:string[];sheet_names:string[];format:string;total:number;mapping:Record<string,string>;
  samples:{row:number;source:Record<string,string>;normalized:Record<string,unknown>}[]}
type ImportTemplate={id:string;name:string;format:'csv'|'xlsx'}
export function FileImportDialog({onClose,onComplete}:{onClose:()=>void;onComplete:()=>void}) {
  const {l}=useLanguage()
  const [file,setFile]=useState<File|null>(null)
  const [extensionSource,setExtensionSource]=useState('')
  const [extensionConnection,setExtensionConnection]=useState('')
  const [sourceChoice,setSourceChoice]=useState<string>()
  const [delimiter,setDelimiter]=useState('')
  const [sheet,setSheet]=useState(0)
  const [mapping,setMapping]=useState<Record<string,string>>({})
  const [preview,setPreview]=useState<Preview|null>(null)
  const [previewOptions,setPreviewOptions]=useState('')
  const [templateId,setTemplateId]=useState('')
  const [templateRevision,setTemplateRevision]=useState(0)
  const [templateName,setTemplateName]=useState('')
  const [templateSaved,setTemplateSaved]=useState(false)
  const [confirmDelete,setConfirmDelete]=useState(false)
  const [job,setJob]=useState<Accepted|null>(null)
  const [poll,setPoll]=useState(0)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const [requestKey,setKey]=useState(()=>crypto.randomUUID())
  const result=useQuery<Job>(job?.status_url||null,poll)
  const templates=useQuery<{items:ImportTemplate[]}>('/v1/file-imports/templates',templateRevision)
  const sources=useQuery<{items:Connection[]}>('/v1/connections')
  const instances=(sources.data?.items||[]).filter(item=>item.provider==='FILE'&&item.source_instance_key&&
    item.status==='READY'&&(!extensionSource||item.source_origin===extensionSource))
  const selectedSource=extensionSource?extensionConnection:(sourceChoice??'')
  const sourceReady=(!extensionSource||!!selectedSource)&&(!selectedSource||instances.some(item=>item.id===selectedSource))
  const checked=preview&&!job
  const currentOptions=JSON.stringify({delimiter,sheet,mapping,templateId,selectedSource})
  function form(){
    const body=new FormData()
    if(file) body.append('file',file)
    if(extensionSource)body.set('extension_origin',extensionSource)
    if(selectedSource)body.set('source_instance_id',selectedSource)
    if(templateId)body.set('template_id',templateId)
    else{body.set('delimiter',delimiter);body.set('sheet',String(sheet));body.set('mapping',JSON.stringify(mapping))}
    return body
  }
  function selectTemplate(id:string){
    setTemplateId(id);setConfirmDelete(false);setTemplateSaved(false);setError(undefined)
    setPreview(null);setMapping({});setSheet(0);setDelimiter('');setKey(crypto.randomUUID())
  }
  async function saveTemplate(){
    if(!preview||previewOptions!==currentOptions)return
    const effective:Record<string,string>={}
    for(const field of preview.fields){
      const column=mapping[field]||(preview.headers.includes(field)?field:'')
      if(column)effective[field]=column
    }
    const format=preview.sheet_names.length?'xlsx':'csv'
    setBusy(true);setError(undefined);setTemplateSaved(false)
    try{
      await post('/v1/file-imports/templates',{name:templateName,format,mapping:effective,
        ...(format==='xlsx'?{sheet_name:preview.sheet_names[sheet]}:{delimiter:preview.format})})
      setTemplateRevision(value=>value+1);setTemplateName('');setTemplateSaved(true)
    }catch(error){setError(error)}finally{setBusy(false)}
  }
  async function deleteTemplate(){
    setBusy(true);setError(undefined)
    try{
      await api('/v1/file-imports/templates/'+templateId,{method:'DELETE'})
      selectTemplate('');setTemplateRevision(value=>value+1)
    }catch(error){setError(error)}finally{setBusy(false)}
  }
  async function run(commit:boolean) {
    if(!file||!sourceReady)return
    setBusy(true);setError(undefined)
    try {
      if(commit){
        const response=await api<Accepted>('/v1/file-imports',{method:'POST',body:form(),headers:{'Idempotency-Key':requestKey}})
        setJob(response)
      }else {
        setPreview(await api<Preview>('/v1/file-imports/preview',{method:'POST',body:form()}))
        setPreviewOptions(currentOptions)
      }
    }catch(e){setError(e)}finally{setBusy(false)}
  }
  useImportPoll(job,result.data?.state,setPoll,onComplete)
  return <Dialog title={l('Importă livrări','Импорт доставок')} wide onClose={()=>{if(!busy)onClose()}}>
    <Failure error={error||result.error||templates.error||sources.error}/>
    {!job&&<div className="stack compact-stack">
      {extensionSource&&<p className="notice" role="status">{l('Sursa extensiei','Источник расширения')} <bdi>{extensionSource}</bdi></p>}
      {(!!instances.length||!!extensionSource)&&<label className="field">{l('Contul sau baza de origine','Исходный аккаунт или база')}
        <select value={selectedSource} disabled={busy||sources.loading||!!extensionSource} onChange={event=>{
          setSourceChoice(event.target.value);setPreview(null);setError(undefined);setKey(crypto.randomUUID())
        }}><option value="">{extensionSource?l('Sursa asociată este indisponibilă','Привязанный источник недоступен'):
          l('Fișiere CSV / XLSX existente','Существующий импорт CSV / XLSX')}</option>
          {instances.map(item=><option value={item.id} key={item.id}>{item.name} · {item.source_instance_key}</option>)}
        </select></label>}
      {extensionSource&&!sourceReady&&!sources.loading&&
        <p className="notice warn" role="status">{l('Retrimite lotul din extensie folosind codul de asociere al sursei din această firmă.',
          'Отправьте пакет из расширения повторно с кодом привязки источника этой компании.')}</p>}
      {!!templates.data?.items.length&&<div className="stack compact-stack">
        <label className="field">{l('Șablon de import','Шаблон импорта')}
          <select value={templateId} disabled={busy} onChange={event=>selectTemplate(event.target.value)}>
            <option value="">{l('Mapare manuală','Ручное сопоставление')}</option>
            {templates.data.items.map(template=><option value={template.id} key={template.id}>{template.name} · {template.format.toUpperCase()}</option>)}
          </select>
        </label>
        {templateId&&!confirmDelete&&<div className="form-actions"><button className="button secondary" disabled={busy}
          onClick={()=>setConfirmDelete(true)}>{l('Șterge șablonul','Удалить шаблон')}</button></div>}
        {confirmDelete&&<div className="form-actions wrap" role="group" aria-label={l('Confirmă ștergerea','Подтвердите удаление')}>
          <button className="button secondary" disabled={busy} onClick={()=>setConfirmDelete(false)}>{l('Păstrează șablonul','Сохранить шаблон')}</button>
          <button className="button secondary" disabled={busy} onClick={()=>void deleteTemplate()}>{l('Confirmă ștergerea','Подтвердить удаление')}</button>
        </div>}
      </div>}
      <label className="file-picker"><FileSpreadsheet size={24}/><span><strong>{file?.name||l('Fișier CSV sau XLSX','Файл CSV или XLSX')}</strong>
        <small>{l('Până la 10 MiB și 10.000 de rânduri, cu un ID stabil pentru fiecare livrare.','До 10 МиБ и 10 000 строк со стабильным идентификатором доставки.')}</small></span>
        <span className="button secondary" aria-hidden="true">{file?l('Schimbă fișierul','Заменить файл'):l('Alege fișierul','Выбрать файл')}</span>
        <input type="file" className="sr-only" accept=".csv,.xlsx" disabled={busy} data-routebridge-extension-import="scoped"
          aria-label={file?l('Schimbă fișierul','Заменить файл'):l('Alege fișierul','Выбрать файл')}
          onChange={e=>{
            const selected=e.target.files?.[0]||null
            const source=e.target.dataset.extensionSource||''
            setExtensionConnection(e.target.dataset.extensionConnection||'')
            setSourceChoice(undefined)
            delete e.target.dataset.extensionSource
            delete e.target.dataset.extensionConnection
            if(source)selectTemplate('')
            setExtensionSource(source)
            setFile(selected);setError(undefined);setTemplateSaved(false);setPreview(null);setSheet(0);setMapping({});setKey(crypto.randomUUID())
          }}/></label>
      {!templateId&&<div className="form-grid">
        {file?.name.toLowerCase().endsWith('.csv')&&<label className="field">{l('Separator','Разделитель')}<select value={delimiter} disabled={busy}
          onChange={e=>{setDelimiter(e.target.value);setMapping({});setPreview(null);setError(undefined);setKey(crypto.randomUUID())}}>
          <option value="">{l('Detectare automată','Автоопределение')}</option><option value=",">{l('Virgulă','Запятая')}</option>
          <option value=";">{l('Punct și virgulă','Точка с запятой')}</option><option value="tab">{l('Tabulator','Табуляция')}</option>
        </select></label>}
        {!!preview?.sheet_names.length&&<label className="field">{l('Foaie','Лист')}<select value={sheet} disabled={busy}
          onChange={e=>{setSheet(Number(e.target.value));setMapping({});setError(undefined);setKey(crypto.randomUUID())}}>
          {preview.sheet_names.map((name,i)=><option value={i} key={name}>{name}</option>)}</select></label>}
      </div>}
      {checked&&<>{!templateId&&<div className="mapping-grid">{preview.fields.map(field=><label className="field" key={field}>{field}
        <select aria-label={field} value={mapping[field]||''} disabled={busy} onChange={e=>{
          setMapping(old=>{const next={...old};if(e.target.value)next[field]=e.target.value;else delete next[field];return next})
          setKey(crypto.randomUUID())
        }}><option value="">{preview.headers.includes(field)?field:l('Alege coloană','Выберите столбец')}</option>
          {preview.headers.map(column=><option key={column} value={column}>{column}</option>)}</select></label>)}</div>}
        {templateId&&<details><summary>{l('Maparea șablonului','Сопоставление полей шаблона')}</summary>
          <ul>{Object.entries(preview.mapping).map(([field,column])=><li key={field}>{field} → {column}</li>)}</ul></details>}
        <p>{l('Rânduri în fișier','Строк в файле')} <strong>{preview.total}</strong></p>
        <div className="table-scroll"><table><thead><tr><th>#</th>{preview.headers.slice(0,6).map(h=><th key={h}>{h}</th>)}</tr></thead>
          <tbody>{preview.samples.slice(0,5).map(row=><tr key={row.row}><td>{row.row}</td>
            {preview.headers.slice(0,6).map(h=><td key={h}>{row.source[h]}</td>)}</tr>)}</tbody></table></div>
        <details><summary>{l('Exemple normalizate','Нормализованные примеры')}</summary>
          <p className="subtle">{l('Valorile implicite sunt 08:00–18:00 și 300 de secunde de serviciu când lipsesc din fișier.',
            'Если в файле нет данных, применяются 08:00–18:00 и 300 секунд обслуживания.')}</p>
          <pre>{JSON.stringify(preview.samples.slice(0,5).map(row=>row.normalized),null,2)}</pre></details>
        {previewOptions!==currentOptions&&<p className="notice warn">{l('Actualizează previzualizarea după schimbarea mapării.','Обновите предпросмотр после изменения сопоставления.')}</p>}
        {!templateId&&previewOptions===currentOptions&&(mapping.source_record_id||preview.headers.includes('source_record_id'))&&<div className="form-grid">
          <label className="field">{l('Nume șablon','Название шаблона')}
            <input maxLength={80} value={templateName} disabled={busy} onChange={event=>{setTemplateName(event.target.value);setTemplateSaved(false)}}/>
          </label>
          <div className="template-actions"><button className="button secondary" onClick={()=>void saveTemplate()} disabled={busy||!templateName.trim()}>
            {l('Salvează șablonul','Сохранить шаблон')}</button></div>
        </div>}
        {templateSaved&&<p className="notice good" role="status">{l('Șablonul a fost salvat pentru firmă.','Шаблон сохранён для компании.')}</p>}
      </>}
      <div className="form-actions split">
        <button className="button secondary" onClick={()=>void run(false)} disabled={!file||!sourceReady||busy}>{l('Previzualizează','Предпросмотр')}</button>
        {checked&&<button className="button primary" onClick={()=>void run(true)} disabled={busy||!sourceReady||!preview.total||previewOptions!==currentOptions}><Upload size={17}/>{l('Pornește importul','Начать импорт')}</button>}
      </div>
    </div>}
    {job&&!result.data?.result&&<div className="panel-pad"><Badge value={result.data?.state||'QUEUED'}/>{result.data?.error_code&&<p>{label(result.data.error_code,l)}</p>}</div>}
    {result.data?.result&&<ImportResult job={result.data}/>}
  </Dialog>
}

import {useEffect,useRef} from 'react'
function useImportPoll(job:Accepted|null,state:string|undefined,setPoll:React.Dispatch<React.SetStateAction<number>>,onComplete:()=>void) {
  const callback=useRef(onComplete)
  const completed=useRef(false)
  useEffect(()=>{callback.current=onComplete},[onComplete])
  useEffect(()=>{
    if(!job)return
    if(state==='DONE'&&!completed.current){completed.current=true;callback.current()}
    if(state==='DONE'||state==='FAILED'||state==='CANCELLED')return
    const timer=setInterval(()=>setPoll(n=>n+1),850)
    return ()=>clearInterval(timer)
  },[job,state,setPoll])
}
export function ImportResult({job}:{job:Job}) {
  const {l}=useLanguage()
  const data=job.result
  if(!data)return <Badge value={job.state}/>
  return <div className="stack compact-stack">
    <p><strong>{data.total}</strong> {l('rânduri contabilizate','учтённых строк')}</p>
    <div className="pill-row">{Object.entries(data.results).map(([key,total])=><span className="small-label" key={key}>{label(key,l)} · {total}</span>)}</div>
    <div className="table-scroll scroll-tall"><table><thead><tr><th>{l('ID / rând','ID / строка')}</th><th>{l('Rezultat','Результат')}</th><th>{l('Clasificare','Категория')}</th></tr></thead>
      <tbody>{data.items.map((row,i)=><tr key={i}><td>{row.source_record_id||row.row||'–'}</td>
        <td>{label(row.result,l)}</td><td>{label(row.code||row.classification,l)}</td></tr>)}</tbody></table></div>
  </div>
}

