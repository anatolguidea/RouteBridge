import {useEffect,useState,type FormEvent} from 'react'
import {ExternalLink,Link2,Plus,RefreshCw,Truck,Users} from 'lucide-react'
import {ApiError,api,displayTime,money,post,useQuery} from './api'
import {Badge,Dialog,Empty,Failure,formatNumber,Loading,SectionTitle} from './components'
import {CrmMappingFields,CrmMappingReview,newMapping,readMapping,type MappingPreview} from './CrmMapping'
import {ImportResult} from './DeliveryViews'
import {PlanComparison} from './PlanComparison'
import {PilotIndicators} from './PilotIndicators'
import {PlanningTimeReport} from './PlanningTimeReport'
import {PunctualityReport} from './PunctualityReport'
import {CashLedger,type CashRow} from './CashLedger'
import {FuelEstimate} from './FuelEstimate'
import {label,useLanguage,type L} from './i18n'
import type {Accepted,Connection,Fleet,Job,Profile} from './types'

type Field={name:string;title:string;type?:string;optional?:boolean;value?:string;values?:[string,string][]}
type AmoAuth='token'|'code'
function connectionFields(provider:string,amoAuth:AmoAuth,l:L):Field[] {
  if(provider==='BITRIX24')return [{name:'webhook',title:l('Credențial inbound (utilizator/secret)','Входящий ключ (пользователь/секрет)'),type:'password'}]
  const required=amoAuth==='code'
  return [
    ...(required?[{name:'authorization_code',title:l('Cod de autorizare amoCRM','Код авторизации amoCRM'),type:'password'}]:[
      {name:'access_token',title:'Access token',type:'password'},{name:'refresh_token',title:'Refresh token',type:'password',optional:true}]),
    {name:'client_id',title:'Client ID',optional:!required},
    {name:'client_secret',title:'Client secret',type:'password',optional:!required},
    {name:'redirect_uri',title:'Redirect URI',type:'url',optional:!required},
  ]
}
function AmoMethod({value,onChange,disabled}:{value:AmoAuth;onChange:(value:AmoAuth)=>void;disabled:boolean}) {
  const {l}=useLanguage()
  return <label className="field">{l('Metodă de autorizare','Способ авторизации')}
    <select value={value} onChange={event=>onChange(event.target.value as AmoAuth)} disabled={disabled}>
      <option value="token">{l('Token existent','Существующий токен')}</option>
      <option value="code">{l('Cod din integrarea amoCRM','Код из интеграции amoCRM')}</option>
    </select>
  </label>
}
function FormFields({fields}:{fields:Field[]}) {
  return <div className="form-grid">{fields.map(field=><label className="field" key={field.name}>{field.title}
    {field.values?<select name={field.name} required={!field.optional} defaultValue={field.value||''}><option value=""/>
      {field.values.map(([key,text])=><option key={key} value={key}>{text}</option>)}</select>
      :<input name={field.name} type={field.type==='decimal'?'text':field.type||'text'} inputMode={field.type==='decimal'?'decimal':undefined}
        required={!field.optional} defaultValue={field.value} step={field.type==='number'?'1':undefined} autoComplete={field.type==='password'?'new-password':undefined}/>}
  </label>)}</div>
}
function formData(e:FormEvent<HTMLFormElement>,fields:Field[]) {
  e.preventDefault()
  const form=new FormData(e.currentTarget)
  const values:Record<string,unknown>={}
  for(const field of fields){
    const raw=String(form.get(field.name)||'').trim()
    if(raw==='')continue
    values[field.name]=['number','decimal'].includes(field.type||'')?Number(raw.replace(',','.')):raw
  }
  return values
}
export function FleetPage({date,revision,profile,refresh,onInvite}:{date:string;revision:number;profile:Profile;refresh:()=>void;onInvite:()=>void}) {
  const {l,locale}=useLanguage()
  const fleet=useQuery<Fleet>('/v1/fleet?date='+date,revision)
  const [resource,setResource]=useState<'depots'|'vehicles'|'shifts'|null>(null)
  const [category,setCategory]=useState<'depots'|'drivers'|'vehicles'|'shifts'>('shifts')
  const [error,setError]=useState<unknown>()
  const [busy,setBusy]=useState(false)
  const list=fleet.data
  const config={
    depots:{title:l('Depozite','Склады'),single:l('Depozit','Склад'),fields:[
      {name:'name',title:l('Nume','Название')},{name:'address',title:l('Adresă','Адрес')},
      {name:'lat',title:l('Latitudine','Широта'),type:'decimal'},{name:'lon',title:l('Longitudine','Долгота'),type:'decimal'},
      {name:'loading_seconds',title:l('Încărcare (secunde)','Погрузка (секунды)'),type:'number',value:'420'}
    ]},
    vehicles:{title:l('Vehicule','Транспорт'),single:l('Vehicul','Автомобиль'),fields:[
      {name:'name',title:l('Nume','Название')},{name:'plate',title:l('Număr de înmatriculare','Номер')},
      {name:'capacity_grams',title:l('Capacitate (grame)','Грузоподъёмность (г)'),type:'number'},
      {name:'capacity_cm3',title:l('Volum (cm³), opțional','Объём (см³), необязательно'),type:'number',optional:true},
      {name:'fixed_cost_minor',title:l('Cost fix (bani)','Фикс. стоимость (баны)'),type:'number',value:'0'},
      {name:'cost_per_km_minor',title:l('Tarif pe km (bani)','Тариф за км (баны)'),type:'number',value:'0'},
      {name:'cost_per_min_minor',title:l('Tarif pe minut (bani)','Тариф за минуту (баны)'),type:'number',value:'0'}
    ]},
    shifts:{title:l('Ture','Смены'),single:l('Tură','Смена'),fields:[
      {name:'driver_id',title:l('Curier','Курьер'),values:list?.drivers.filter(d=>d.active&&d.access_active).map(d=>[d.id,d.name])||[]},
      {name:'vehicle_id',title:l('Vehicul','Автомобиль'),values:list?.vehicles.filter(v=>v.active).map(v=>[v.id,v.name+' · '+v.plate])||[]},
      {name:'start_time',title:l('Început','Начало'),type:'time',value:'08:00'},
      {name:'end_time',title:l('Sfârșit','Конец'),type:'time',value:'18:00'},
      {name:'break_start',title:l('Început pauză','Начало перерыва'),type:'time',optional:true},
      {name:'break_seconds',title:l('Pauză (secunde)','Перерыв (секунды)'),type:'number',value:'0'}
    ]},
    drivers:{title:l('Curieri','Курьеры'),single:l('Curier','Курьер'),fields:[]}
  } satisfies Record<string,{title:string;single:string;fields:Field[]}>
  async function save(e:FormEvent<HTMLFormElement>){
    if(!resource)return
    const body=formData(e,config[resource].fields)
    setBusy(true);setError(undefined)
    try {
      await post('/v1/fleet/'+resource,resource==='shifts'?{...body,shift_date:date}:body)
      setResource(null);refresh()
    }catch(e){setError(e)}finally{setBusy(false)}
  }
  async function toggle(type:string,item:{id:string;version:number;active:boolean}){
    setError(undefined)
    try{await api('/v1/fleet/'+type+'/'+item.id+'/availability',{method:'PATCH',
      body:JSON.stringify({active:!item.active}),headers:{'Content-Type':'application/json','If-Match':String(item.version)}});refresh()}
    catch(e){setError(e)}
  }
  const categories=['shifts','vehicles','drivers','depots'] as const
  return <div className="stack">
    <Failure error={fleet.error||(!resource&&error)}/>
    {fleet.loading&&!list&&<Loading/>}
    <div className="settings-switcher" aria-label={l('Resursele flotei','Ресурсы автопарка')}>
      {categories.map(type=><button type="button" key={type} aria-pressed={category===type} onClick={()=>setCategory(type)}>
        {config[type].title}<span className="count">{list?.[type].length??'–'}</span>
      </button>)}
    </div>
    {categories.filter(type=>type===category).map(type=><section className="panel" key={type}><SectionTitle title={config[type].title}>
      {type==='drivers'?(profile.role==='OWNER'&&<button className="button secondary" onClick={onInvite}>
        <Plus size={16}/>{l('Invită un curier','Пригласить курьера')}</button>):
        <button className="button secondary" onClick={()=>{setResource(type);setError(undefined)}}>
          <Plus size={16}/>{l('Adaugă','Добавить')}</button>}
      </SectionTitle>
      {list?.[type].length?<ul className="plain-list fleet-list">{list[type].map(row=>{
        const name='vehicle_name' in row?row.vehicle_name:'name' in row?row.name:''
        const detail='start_time' in row?row.driver_name+' · '+row.start_time.slice(0,5)+'–'+row.end_time.slice(0,5):
          'plate' in row?row.plate+' · '+formatNumber(row.capacity_grams/1000,locale,1)+' kg':
          'address' in row?row.address:''
        return <li key={row.id}><span className="vehicle-icon">{type==='drivers'?<Users size={18}/>:<Truck size={18}/>}</span>
          <span><strong>{name}</strong><small>{detail}</small>
            {('access_active' in row&&!row.access_active||'driver_access' in row&&!row.driver_access)&&
              <small>{l('Accesul curierului este inactiv','Доступ курьера отключён')}</small>}
          </span>
          <button className="text-button" onClick={()=>void toggle(type,row)}>{row.active?l('Dezactivează','Отключить'):l('Activează','Включить')}</button>
        </li>
      })}</ul>:<Empty>{l('Nicio înregistrare.','Нет записей.')}</Empty>}
    </section>)}
    {resource&&<Dialog title={l('Adaugă','Добавить')+' · '+config[resource].single} onClose={()=>{if(!busy){setResource(null);setError(undefined)}}}>
      <Failure error={error}/><form onSubmit={e=>void save(e)}><FormFields fields={config[resource].fields}/>
        <div className="form-actions"><button className="button primary" disabled={busy}>{l('Salvează','Сохранить')}</button></div></form>
    </Dialog>}
  </div>
}

export function Connections({revision,refresh,profile}:{revision:number;refresh:()=>void;profile:Profile}) {
  const {l,locale}=useLanguage()
  const data=useQuery<{items:Connection[]}>('/v1/connections',revision)
  const [create,setCreate]=useState(false)
  const [provider,setProvider]=useState('API')
  const [selection,setSelection]=useState<Connection|null>(null)
  const [issued,setIssued]=useState<{api_key?:string;callback_path?:string}|null>(null)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const admin=['OWNER','ADMIN'].includes(profile.role)
  const common:Field[]=[{name:'name',title:l('Denumire conexiune','Название подключения')}]
  const domain:Field[]=[{name:'domain',title:l('Domeniu aprobat','Разрешённый домен')}]
  const [amoAuth,setAmoAuth]=useState<AmoAuth>('token')
  const fields=provider==='API'?common:[...common,...domain,...connectionFields(provider,amoAuth,l)]
  async function add(e:FormEvent<HTMLFormElement>) {
    const values=formData(e,fields)
    setBusy(true);setError(undefined)
    try {setIssued(await post('/v1/connections',{...values,provider}));refresh()}
    catch(e){setError(e)}finally{setBusy(false)}
  }
  return <div className="stack">
    <Failure error={data.error}/>
    <section className="panel connections-panel"><SectionTitle title={l('Surse de comenzi','Источники заказов')}
      subtitle={l('Autorizare, mapare și ultima sincronizare','Авторизация, сопоставление и последняя синхронизация')}>
      {admin&&<button className="button primary" onClick={()=>{setCreate(true);setIssued(null);setError(undefined)}}><Plus size={17}/>{l('Conectează o sursă','Подключить источник')}</button>}
    </SectionTitle>
      {data.loading&&!data.data?<Loading/>:data.data?.items.length?<div className="table-scroll"><table>
        <thead><tr><th>{l('Conexiune','Подключение')}</th><th>{l('Stare','Статус')}</th><th>{l('Ultimul succes','Последний успех')}</th><th>{l('Mapare','Сопоставление')}</th><th/></tr></thead>
        <tbody>{data.data.items.map(c=><tr key={c.id}><td><strong>{c.name}</strong><small>{c.provider} {c.domain||''}</small></td>
          <td><Badge value={c.status}/></td><td>{c.last_success_at?new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'short'}).format(new Date(c.last_success_at)):'–'}</td>
          <td>{c.mapping_version?'v'+c.mapping_version:'–'}</td><td>{admin&&['BITRIX24','AMOCRM'].includes(c.provider)&&c.status!=='DISABLED'&&
          <button className="text-button" onClick={()=>setSelection(c)}>{l('Configurează','Настроить')}<ExternalLink size={15}/></button>}</td></tr>)}</tbody>
      </table></div>:<Empty>{l('Nicio sursă configurată.','Источники не настроены.')}</Empty>}
    </section>
    {create&&<Dialog title={l('Conectează o sursă','Подключить источник')} onClose={()=>{if(!busy){setCreate(false);setIssued(null)}}}>
      <Failure error={error}/>
      {issued?<div className="stack compact-stack">
        <p>{l('Copiază valoarea pentru configurare. Este afișată o singură dată.','Скопируйте значение для настройки. Оно показано один раз.')}</p>
        <input className="secret-value" readOnly value={issued.api_key||issued.callback_path||''} onFocus={e=>e.target.select()}/>
      </div>:<form onSubmit={e=>void add(e)} className="stack compact-stack"><label className="field">{l('Furnizor','Провайдер')}
        <select value={provider} onChange={e=>setProvider(e.target.value)} disabled={busy}><option value="API">API RouteBridge</option>
          <option value="BITRIX24">Bitrix24</option><option value="AMOCRM">amoCRM</option></select></label>
        {provider==='AMOCRM'&&<AmoMethod value={amoAuth} onChange={setAmoAuth} disabled={busy}/>}
        <FormFields fields={fields}/><div className="form-actions"><button className="button primary" disabled={busy}><Link2 size={17}/>{l('Conectează','Подключить')}</button></div>
      </form>}
    </Dialog>}
    {selection&&<MappingDialog connection={selection} close={()=>setSelection(null)} refresh={refresh}/>}
  </div>
}

function MappingDialog({connection,close,refresh}:{connection:Connection;close:()=>void;refresh:()=>void}) {
  const {l,locale}=useLanguage()
  const [schemaRevision,setSchemaRevision]=useState(0)
  const path='/v1/connections/'+connection.id
  const schema=useQuery<{fields:unknown;mapping:unknown}>(path+'/schema',schemaRevision)
  const [value,setValue]=useState<string|null>(null)
  const [sampleIds,setSampleIds]=useState('')
  const [preview,setPreview]=useState<MappingPreview|null>(null)
  const [version,setVersion]=useState(connection.mapping_version||0)
  const [feedback,setFeedback]=useState('')
  const [error,setError]=useState<unknown>()
  const [busy,setBusy]=useState(false)
  const [callbackReady,setCallbackReady]=useState(!!connection.callback_ready)
  const [callbackPath,setCallbackPath]=useState('')
  const [amoAuth,setAmoAuth]=useState<AmoAuth>('token')
  const secrets=connectionFields(connection.provider,amoAuth,l)
  const config=value??JSON.stringify(schema.data?.mapping||newMapping(connection.provider==='BITRIX24'),null,2)
  const draft=readMapping(config)
  function setDraft(next:string) {
    setValue(next);setPreview(null);setError(undefined);setFeedback('')
  }
  async function action(mode:'preview'|'activate'|'sync') {
    setBusy(true);setError(undefined);setFeedback('')
    if(mode==='preview')setPreview(null)
    try {
      if(mode==='sync'){
        const job=await post<Accepted>(path+'/sync-jobs',{},crypto.randomUUID())
        setFeedback(l('Sincronizare pornită','Синхронизация запущена')+' · '+job.job_id)
      } else {
        if(!draft)throw new ApiError(400,'INVALID_MAPPING')
        const mapping={...draft,ready_statuses:draft.ready_statuses.map(s=>s.trim()).filter(Boolean),
          cancel_statuses:draft.cancel_statuses.map(s=>s.trim()).filter(Boolean)}
        if(mode==='preview'){
          setPreview(await post<MappingPreview>(path+'/mapping-tests',{mapping,sample_ids:sampleIds.split(/[\s,]+/).filter(Boolean)}))
        }else if(preview){
          const result=await post<{version:number}>(path+'/mappings',{mapping,mapping_hash:preview.mapping_hash,schema_hash:preview.schema_hash},
            undefined,{'If-Match':String(version)})
          setVersion(result.version);setFeedback(l('Mapare activată','Сопоставление активировано'));setPreview(null)
        }
      }
      refresh()
    }catch(e){
      if(e instanceof ApiError&&(e.code==='MAPPING_PREVIEW_REQUIRED'||e.code==='CRM_MAPPING_STAGE_MISSING'||e.status===412))setPreview(null)
      if(e instanceof ApiError&&e.code==='CRM_MAPPING_STAGE_MISSING')setSchemaRevision(revision=>revision+1)
      setError(e instanceof ApiError&&e.status===412?new ApiError(412,'CRM_MAPPING_VERSION_CHANGED'):e)
    }finally{setBusy(false)}
  }
  async function reconnect(e:FormEvent<HTMLFormElement>){
    const form=e.currentTarget
    const values=formData(e,secrets)
    setBusy(true);setError(undefined)
    try {
      await post(path+'/reauthorize',values)
      form.reset()
      setPreview(null);setSchemaRevision(revision=>revision+1)
      setFeedback(l('Conexiune reautorizată','Доступ восстановлен'));refresh()
    }
    catch(e){setError(e)}finally{setBusy(false)}
  }
  async function changeCallback(values:{rotate?:boolean;application_token?:string}) {
    setBusy(true);setError(undefined);setFeedback('')
    try {
      const response=await api<{callback_path?:string;callback_ready:boolean}>(path+'/callback',{method:'PATCH',
        headers:{'Content-Type':'application/json'},body:JSON.stringify(values)})
      if(response.callback_path)setCallbackPath(response.callback_path)
      setCallbackReady(response.callback_ready)
      setFeedback(l('Notificările CRM au fost configurate.','Настройки уведомлений CRM сохранены.'))
      refresh()
      return true
    }catch(e){setError(e);return false}finally{setBusy(false)}
  }
  return <Dialog title={connection.name} onClose={()=>{if(!busy)close()}} wide>
    <div className="stack compact-stack"><Failure error={error||schema.error}/>
      {feedback&&<p className="notice good" role="status">{feedback}</p>}
      <form className="stack compact-stack" onSubmit={event=>{event.preventDefault();void action('preview')}}>
        <h3>{l('Maparea comenzilor','Сопоставление заказов')}</h3>
        {schema.loading&&!schema.data&&<Loading/>}
        {schema.data&&draft&&<fieldset className="crm-mapping-section stack compact-stack" disabled={busy}>
          <CrmMappingFields draft={draft} schema={schema.data.fields} bitrix={connection.provider==='BITRIX24'} path={path} revision={schemaRevision}
            onChange={next=>setDraft(JSON.stringify(next,null,2))}/>
        </fieldset>}
        <details className="crm-mapping-extra"><summary>{l('Opțiuni de test și JSON','Параметры проверки и JSON')}</summary>
          <label className="field">{l('ID-uri de test separate prin spațiu sau virgulă (opțional)','ID для проверки через пробел или запятую (необязательно)')}
            <input value={sampleIds} maxLength={240} disabled={busy} onChange={e=>{setSampleIds(e.target.value);setPreview(null)}}/>
          </label>
          <label className="field">{l('Mapare JSON','Сопоставление JSON')}
            <textarea spellCheck={false} rows={10} value={config} disabled={busy} onChange={e=>setDraft(e.target.value)}/>
          </label>
        </details>
        <div className="form-actions wrap crm-mapping-actions">
          <button className="button primary" disabled={busy||!draft?.ready_statuses.some(stage=>stage.trim())}>
            {l('Testează maparea','Проверить сопоставление')}</button>
          <button type="button" className="button secondary" onClick={()=>void action('sync')} disabled={busy||!version}>
            <RefreshCw size={16}/>{l('Sincronizează','Синхронизировать')}</button>
        </div>
      </form>
      {preview&&<>
        <CrmMappingReview preview={preview}/>
        <div className="form-actions wrap crm-mapping-actions">
          <small className="hint">{l('Test valabil până la','Проверка действует до')} {new Intl.DateTimeFormat(locale,{hour:'2-digit',minute:'2-digit'}).format(new Date(preview.expires_at))}</small>
          <button className="button primary" onClick={()=>void action('activate')} disabled={busy}>{l('Activează maparea','Активировать сопоставление')}</button>
        </div>
      </>}
      <details><summary>{l('Reautorizează conexiunea','Повторная авторизация')}</summary>
        <form className="stack compact-stack" onSubmit={e=>void reconnect(e)}>
          {connection.provider==='AMOCRM'&&<AmoMethod value={amoAuth} onChange={setAmoAuth} disabled={busy}/>}
          <FormFields fields={secrets}/>
          <div className="form-actions"><button className="button secondary" disabled={busy}>{l('Reautorizează','Подключить повторно')}</button></div></form>
      </details>
      <details><summary>{l('Notificări CRM','Уведомления CRM')}</summary>
        <div className="stack compact-stack">
          {connection.provider==='BITRIX24'&&<form onSubmit={e=>{
            e.preventDefault()
            const form=e.currentTarget
            const data=new FormData(form)
            const application_token=String(data.get('application_token')||'').trim()
            if(application_token)void changeCallback({application_token}).then(saved=>{if(saved)form.reset()})
          }}>
            <label className="field">{l('Tokenul webhookului de ieșire','Токен исходящего вебхука')}
              <input name="application_token" type="password" autoComplete="off" maxLength={240} required/></label>
            <div className="form-actions"><button className="button secondary" disabled={busy}>{l('Salvează tokenul','Сохранить токен')}</button></div>
          </form>}
          <p className="small-label">{callbackReady?l('Autentificarea notificărilor este configurată.','Авторизация уведомлений настроена.'):
            l('Notificările așteaptă configurarea autentificării.','Для уведомлений требуется настройка авторизации.')}</p>
          <button type="button" className="text-button" disabled={busy} onClick={()=>{
            if(window.confirm(l('Schimbi adresa callback? Actualizeaz-o în CRM după rotire.',
              'Заменить адрес вебхука? Обновите его в CRM после замены.')))void changeCallback({rotate:true})
          }}>{l('Schimbă adresa callback','Заменить адрес вебхука')}</button>
          {callbackPath&&<label className="field">{l('Calea callback nouă','Новый путь вебхука')}
            <input className="secret-value" readOnly value={callbackPath} onFocus={e=>e.target.select()}/></label>}
        </div>
      </details>
      <button className="text-button danger" disabled={busy} onClick={async()=>{
        if(!window.confirm(l('Dezactivezi această conexiune?','Отключить это подключение?')))return
        setBusy(true)
        try{await api(path+'/disable',{method:'PATCH'});refresh();close()}catch(e){setError(e)}finally{setBusy(false)}
      }}>{l('Dezactivează conexiunea','Отключить подключение')}</button>
    </div>
  </Dialog>
}

function syncJobState(job:Job) {
  return job.outbox_state&&job.outbox_state!=='PENDING'?job.outbox_state:job.state
}

export function SyncPage({revision,profile}:{revision:number;profile:Profile}) {
  const {l,locale}=useLanguage()
  const [poll,setPoll]=useState(0)
  const [job,setJob]=useState<Job|null>(null)
  const [retryError,setRetryError]=useState<unknown>()
  const data=useQuery<{items:Job[]}>('/v1/sync-jobs',revision+poll)
  const detail=useQuery<Job>(job?(job.kind==='IMPORT'?'/v1/import-batches/':'/v1/sync-jobs/')+job.id:null,poll)
  useEffect(()=>{const id=setInterval(()=>setPoll(n=>n+1),8000);return ()=>clearInterval(id)},[])
  return <section className="panel"><SectionTitle title={l('Jurnalul sincronizării','Журнал синхронизации')}/>
    <Failure error={data.error||retryError}/>
    {data.loading&&!data.data?<Loading/>:!data.data?.items.length?<Empty>{l('Niciun import sau sincronizare.','Импортов и синхронизаций нет.')}</Empty>:
      <div className="table-scroll"><table><thead><tr><th>{l('Operație','Операция')}</th><th>{l('Pornire','Начало')}</th><th>{l('Stare','Статус')}</th><th>{l('Rânduri','Строки')}</th><th/></tr></thead>
        <tbody>{data.data.items.map(item=><tr key={item.id}><td>{item.kind==='IMPORT'?l('Import','Импорт'):item.kind==='CRM_WRITE'?l('Scriere CRM','Запись CRM'):l('Citire CRM','Чтение CRM')}</td>
          <td>{new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'short'}).format(new Date(item.created_at))}</td>
          <td><Badge value={syncJobState(item)}/>{item.error_code&&syncJobState(item)===item.state&&<em>{label(item.error_code,l)}</em>}</td>
          <td>{item.total||'–'}</td><td><div className="row-actions">
            <button className="text-button" onClick={()=>setJob(item)}>{l('Detalii','Подробности')}</button>
            {item.payload_purged_at&&<small>{l('Conținut brut eliminat','Исходные данные удалены')}</small>}
            {syncJobState(item)==='FAILED'&&!item.payload_purged_at&&(item.kind==='IMPORT'||['OWNER','ADMIN'].includes(profile.role))&&<button type="button" className="text-button" onClick={async()=>{
              setRetryError(undefined)
              try {await post('/v1/sync-jobs/'+item.id+'/retry',{});setPoll(n=>n+1)}catch(error){setRetryError(error)}
            }}>{l('Reia','Повторить')}</button>}</div></td></tr>)}</tbody></table></div>}
    {job&&<Dialog title={job.kind==='CRM_WRITE'?l('Scriere CRM','Запись CRM'):l('Detalii procesare','Подробности обработки')}
      wide={job.kind!=='CRM_WRITE'} onClose={()=>setJob(null)}>
      <Failure error={detail.error}/>{detail.data?detail.data.kind==='CRM_WRITE'?
        <div className="stack compact-stack"><div className="pill-row"><Badge value={syncJobState(detail.data)}/></div>
          {detail.data.error_code&&syncJobState(detail.data)===detail.data.state&&<p>{label(detail.data.error_code,l)}</p>}
          <p>{l('Încercări','Попытки')} · {detail.data.attempts??0}</p>
        </div>:<ImportResult job={detail.data}/>:<Loading/>}</Dialog>}
  </section>
}

type Report={estimated:{distance_meters:number;duration_seconds:number;scaled_cost:number;cost_scale:number;currency:string;routes:number;source:string|null};
  execution:{attempts:number;delivered:number;failed:number;rescheduled:number};observed:{routes:number;distance_meters:number|null;duration_seconds:number|null;cost_minor:number|null;routes_with_cost:number;matched_estimated_meters:number|null};cash:CashRow[]}
type Usage={plan_name:string|null;subscription_status:'PILOT'|'ACTIVE'|'SCHEDULED'|'EXPIRED'|'INACTIVE';month:string;
  invoice_reference:string|null;starts_on:string|null;expires_on:string|null;vehicles_used:number;deliveries_used:number;
  active_vehicles:number|null;monthly_deliveries:number|null}
type TechnicalUsage={resource:string;used:number;limit:number;reset_at:string}

function SubscriptionUsage({usage}:{usage:Usage}) {
  const {l,locale}=useLanguage()
  const month=new Intl.DateTimeFormat(locale,{month:'long',year:'numeric',timeZone:'UTC'}).format(new Date(usage.month+'-01T00:00:00Z'))
  const dates=new Intl.DateTimeFormat(locale,{dateStyle:'medium',timeZone:'UTC'})
  const value=(used:number,limit:number|null)=>formatNumber(used,locale)+(limit==null?'':' / '+formatNumber(limit,locale))
  const blocked=['SCHEDULED','EXPIRED','INACTIVE'].includes(usage.subscription_status)
  const atLimit=(usage.active_vehicles!=null&&usage.vehicles_used>=usage.active_vehicles)||
    (usage.monthly_deliveries!=null&&usage.deliveries_used>=usage.monthly_deliveries)
  return <section className="panel">
    <SectionTitle title={l('Abonament și consum','Подписка и использование')} subtitle={usage.plan_name||undefined}>
      {usage.subscription_status!=='PILOT'&&<Badge value={'SUBSCRIPTION_'+usage.subscription_status}/>}
    </SectionTitle>
    <div className="panel-pad stack compact-stack subscription-usage">
      {usage.starts_on&&usage.expires_on&&<dl className="subscription-period">
        <div><dt>{l('Perioada abonamentului','Период подписки')}</dt>
          <dd>{dates.formatRange(new Date(usage.starts_on+'T00:00:00Z'),new Date(usage.expires_on+'T00:00:00Z'))}</dd></div>
        {usage.invoice_reference&&<div><dt>{l('Referință factură','Номер счёта')}</dt><dd>{usage.invoice_reference}</dd></div>}
      </dl>}
      <dl className="report-numbers">
        <div><dt>{l('Vehicule active','Активный транспорт')}</dt><dd>{value(usage.vehicles_used,usage.active_vehicles)}</dd></div>
        <div><dt>{l('Livrări distincte publicate','Уникальные доставки в маршрутах')}</dt>
          <dd>{value(usage.deliveries_used,usage.monthly_deliveries)}</dd><small>{month}</small></div>
      </dl>
      {blocked?<p className="notice warn">{l('Publicarea rutelor noi cere un abonament activ. Contactează operatorul pentru activare sau reînnoire.',
        'Для публикации новых маршрутов нужна активная подписка. Обратитесь к оператору для активации или продления.')}</p>
        :atLimit&&<p className="notice warn">{l('Ai atins un plafon. Contactează operatorul pentru a ajusta abonamentul.',
          'Достигнут один из лимитов. Обратитесь к оператору для изменения тарифа.')}</p>}
    </div>
  </section>
}

export function ReportPage({query,revision,profile,refresh}:{query:string;revision:number;profile:Profile;refresh:()=>void}) {
  const {l,locale}=useLanguage()
  const [reportView,setReportView]=useState<'summary'|'pilot'|'comparison'|'fuel'|'cash'>('summary')
  const data=useQuery<Report>(reportView==='summary'||reportView==='cash'?'/v1/reports/delivery-costs'+query:null,revision)
  const usage=useQuery<Usage>(
    ['OWNER','ADMIN','FINANCE'].includes(profile.role)?'/v1/usage?month='+query.slice(6,13):null,revision)
  const technical=useQuery<{items:TechnicalUsage[]}>(
    reportView==='summary'&&['OWNER','ADMIN','DISPATCHER'].includes(profile.role)?'/v1/technical-usage':null,revision)
  const report=data.data
  return <div className="stack report-page">
    <Failure error={data.error||usage.error||technical.error}/>
    {usage.data&&<SubscriptionUsage usage={usage.data}/>}
      <div className="settings-switcher" aria-label={l('Rapoarte disponibile','Доступные отчёты')}>
        <button type="button" aria-pressed={reportView==='summary'} onClick={()=>setReportView('summary')}>{l('Costuri și execuție','Расходы и исполнение')}</button>
        <button type="button" aria-pressed={reportView==='pilot'} onClick={()=>setReportView('pilot')}>{l('Indicatori pe perioadă','Показатели за период')}</button>
        <button type="button" aria-pressed={reportView==='comparison'} onClick={()=>setReportView('comparison')}>{l('Comparație planuri','Сравнение планов')}</button>
        <button type="button" aria-pressed={reportView==='fuel'} onClick={()=>setReportView('fuel')}>{l('Simulare combustibil','Расчёт топлива')}</button>
        <button type="button" aria-pressed={reportView==='cash'} onClick={()=>setReportView('cash')}>{l('Ramburs','Наложенный платёж')}</button>
      </div>
    {!report&&data.loading&&<Loading/>}
      {reportView==='summary'&&report&&<>
      <section className="panel"><SectionTitle title={l('Costuri planificate','Плановые расходы')}
        subtitle={l('Valorile provin din rutele publicate.','Данные опубликованных маршрутов.')}/>
        <dl className="report-numbers">
          <div><dt>{l('Distanță estimată','Расчётное расстояние')}</dt><dd>{formatNumber(report.estimated.distance_meters/1000,locale,1)} km</dd></div>
          <div><dt>{l('Durată estimată','Расчётное время')}</dt><dd>{formatNumber(report.estimated.duration_seconds/60,locale,0)} min</dd></div>
          <div><dt>{l('Cost estimat','Расчётная стоимость')}</dt><dd>{money(report.estimated.scaled_cost/report.estimated.cost_scale,locale,report.estimated.currency)}</dd></div>
          <div><dt>{l('Livrări reușite / încercări','Успешные доставки / попытки')}</dt><dd>{report.execution.delivered} / {report.execution.attempts}</dd></div>
        </dl>
      </section>
      <section className="panel"><SectionTitle title={l('Valori observate','Фактические показатели')}
        subtitle={report.observed.routes+' / '+report.estimated.routes+' '+l('rute măsurate','маршрутов измерено')}/>
        <dl className="report-numbers">
          <div><dt>{l('Distanță măsurată','Измеренное расстояние')}</dt><dd>{report.observed.distance_meters===null?'–':formatNumber(report.observed.distance_meters/1000,locale,1)+' km'}</dd></div>
          <div><dt>{l('Estimat pentru rutele măsurate','Оценка измеренных маршрутов')}</dt><dd>{report.observed.matched_estimated_meters===null?'–':formatNumber(report.observed.matched_estimated_meters/1000,locale,1)+' km'}</dd></div>
          <div><dt>{l('Durată măsurată','Измеренное время')}</dt><dd>{report.observed.duration_seconds===null?'–':formatNumber(report.observed.duration_seconds/60,locale)+' min'}</dd></div>
          <div><dt>{l('Cost înregistrat','Внесённая стоимость')}</dt><dd>{report.observed.cost_minor===null?'–':money(report.observed.cost_minor,locale)} </dd><small>{report.observed.routes_with_cost} {l('rute cu cost','маршрутов с расходами')}</small></div>
        </dl>
      </section>
      <PlanningTimeReport query={query} revision={revision} timezone={profile.timezone}/>
      <PunctualityReport query={query} revision={revision}/>
      {technical.data&&<section className="panel"><SectionTitle title={l('Limite tehnice','Технические лимиты')}
        subtitle={l('Un calcul acceptă maximum 200 de opriri și 10 ture.','Один расчёт включает до 200 остановок и 10 смен.')}/>
        <dl className="report-numbers">{technical.data.items.map(item=><div key={item.resource}>
          <dt>{label(item.resource,l)}</dt><dd>{formatNumber(item.used,locale)} / {formatNumber(item.limit,locale)}</dd>
          <small>{l('Resetare la','Сброс в')} {displayTime(item.reset_at,locale,profile.timezone)}</small>
        </div>)}</dl>
      </section>}
      </>}
      {reportView==='pilot'&&<PilotIndicators key={query} date={query.slice(6)} revision={revision}/>}
      {reportView==='comparison'&&<PlanComparison query={query} revision={revision}/>}
      {reportView==='fuel'&&<FuelEstimate/>}
      {reportView==='cash'&&report&&<CashLedger items={report.cash} query={query} profile={profile} refresh={refresh}/>}
  </div>
}
