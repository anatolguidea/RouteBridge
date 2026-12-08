import {useEffect,useState,type FormEvent} from 'react'
import {ChevronDown,ExternalLink,Link2,Plus,RefreshCw,Truck,Users} from 'lucide-react'
import {ApiError,api,displayTime,money,post,useQuery} from './api'
import {Badge,Dialog,Empty,Failure,formatNumber,Loading,SectionTitle} from './components'
import {JsonSourceSettings} from './JsonSourceSettings'
import {CrmMappingFields,CrmMappingReview,newMapping,readMapping,type MappingPreview} from './CrmMapping'
import {ImportResult} from './DeliveryViews'
import {PlanComparison} from './PlanComparison'
import {PilotIndicators} from './PilotIndicators'
import {PlanningTimeReport} from './PlanningTimeReport'
import {PunctualityReport} from './PunctualityReport'
import {CashLedger,type CashRow} from './CashLedger'
import {FuelEstimate} from './FuelEstimate'
import {label,useLanguage,type L} from './i18n'
import type {Accepted,Connection,Fleet,Job,Profile,Vehicle} from './types'

type Field={name:string;title:string;type?:string;optional?:boolean;value?:string;values?:[string,string][]}
type OAuthMode='token'|'code'
const usesOAuth=(provider:string)=>provider==='AMOCRM'||provider==='KOMMO'
const bitrixProfiles=(l:L):[string,string][]=>[
  ['bitrix-deal-classic',l('Tranzacții · Classic','Сделки · Classic')],
  ['bitrix-deal-rest-v3',l('Tranzacții · REST 3.0','Сделки · REST 3.0')],
  ['bitrix-lead-rest-v3',l('Lead-uri · REST 3.0','Лиды · REST 3.0')],
  ['bitrix-spa-rest-v3',l('Smart Process · REST 3.0','Смарт-процесс · REST 3.0')],
  ['bitrix-sale-orders',l('Comenzi magazin online · Sale','Заказы интернет-магазина · Sale')],
]
function connectionFields(provider:string,oauth:OAuthMode,l:L):Field[] {
  if(provider==='BITRIX24')return [{name:'webhook',title:l('Credențial inbound (utilizator/secret)','Входящий ключ (пользователь/секрет)'),type:'password'}]
  const required=oauth==='code'
  return [
    ...(required?[{name:'authorization_code',title:l('Cod de autorizare','Код авторизации'),type:'password'}]:[
      {name:'access_token',title:'Access token',type:'password'},{name:'refresh_token',title:'Refresh token',type:'password',optional:true}]),
    {name:'client_id',title:'Client ID',optional:!required},
    {name:'client_secret',title:'Client secret',type:'password',optional:!required},
    {name:'redirect_uri',title:'Redirect URI',type:'url',optional:!required},
  ]
}
function OAuthMethod({value,onChange,disabled}:{value:OAuthMode;onChange:(value:OAuthMode)=>void;disabled:boolean}) {
  const {l}=useLanguage()
  return <label className="field">{l('Metodă de autorizare','Способ авторизации')}
    <select value={value} onChange={event=>onChange(event.target.value as OAuthMode)} disabled={disabled}>
      <option value="token">{l('Token existent','Существующий токен')}</option>
      <option value="code">{l('Cod din integrarea CRM','Код из интеграции CRM')}</option>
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
  const [routingVehicle,setRoutingVehicle]=useState<Vehicle|null>(null)
  const [category,setCategory]=useState<'depots'|'drivers'|'vehicles'|'shifts'>('shifts')
  const [error,setError]=useState<unknown>()
  const [busy,setBusy]=useState(false)
  const list=fleet.data
  const routingProfiles=list?.routing_profiles??['default']
  const routingLabel=(id:string)=>id==='default'?l('Implicit','По умолчанию'):id
  const profileTitle=l('Profil rutier','Дорожный профиль')
  const profileField:Field={name:'routing_profile',title:profileTitle,value:'default',values:routingProfiles.map(id=>[id,routingLabel(id)])}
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
      {name:'cost_per_min_minor',title:l('Tarif pe minut (bani)','Тариф за минуту (баны)'),type:'number',value:'0'},
      ...(routingProfiles.length>1?[profileField]:[]),
    ]},
    shifts:{title:l('Ture','Смены'),single:l('Tură','Смена'),fields:[
      {name:'driver_id',title:l('Curier','Курьер'),values:list?.drivers.filter(d=>d.active&&d.access_active).map(d=>[d.id,d.name])||[]},
      {name:'vehicle_id',title:l('Vehicul','Автомобиль'),values:list?.vehicles.filter(v=>v.active).map(v=>[v.id,v.name+' · '+v.plate])||[]},
      {name:'start_time',title:l('Început','Начало'),type:'time',value:'08:00'},
      {name:'end_time',title:l('Sfârșit','Конец'),type:'time',value:'18:00'},
      {name:'round_label',title:l('Denumirea cursei','Название рейса'),optional:true},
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
  async function updateRouting(e:FormEvent<HTMLFormElement>,vehicle:Vehicle){
    const values=formData(e,[profileField])
    setBusy(true);setError(undefined)
    try{
      await api('/v1/fleet/vehicles/'+vehicle.id+'/routing-profile',{method:'PATCH',
        body:JSON.stringify(values),headers:{'Content-Type':'application/json','If-Match':String(vehicle.version)}})
      setRoutingVehicle(null);refresh()
    }catch(e){setError(e)}finally{setBusy(false)}
  }
  const categories=['shifts','vehicles','drivers','depots'] as const
  return <div className="stack fleet-page">
    <Failure error={fleet.error||(!resource&&!routingVehicle&&error)}/>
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
        const detail='start_time' in row?row.driver_name+(row.round_label?' · '+row.round_label:'')+' · '+row.start_time.slice(0,5)+'–'+row.end_time.slice(0,5):
          'plate' in row?row.plate+' · '+formatNumber(row.capacity_grams/1000,locale,1)+' kg':
          'address' in row?row.address:''
        const vehicle='capacity_grams' in row?row:null
        const canSetRouting=vehicle&&(routingProfiles.length>1||!!vehicle.routing_profile&&vehicle.routing_profile!=='default')
        return <li key={row.id}><span className="vehicle-icon">{type==='drivers'?<Users size={18}/>:<Truck size={18}/>}</span>
          <span><strong>{name}</strong><small>{detail}</small>
            {canSetRouting&&<small>{routingLabel(vehicle.routing_profile??'default')}</small>}
            {('access_active' in row&&!row.access_active||'driver_access' in row&&!row.driver_access)&&
              <small>{l('Accesul curierului este inactiv','Доступ курьера отключён')}</small>}
          </span>
          <div className="fleet-actions">
            {canSetRouting&&<button className="text-button" onClick={()=>{setRoutingVehicle(vehicle);setError(undefined)}}>{profileTitle}</button>}
            <button className="text-button" onClick={()=>void toggle(type,row)}>{row.active?l('Dezactivează','Отключить'):l('Activează','Включить')}</button>
          </div>
        </li>
      })}</ul>:<Empty>{l('Nicio înregistrare.','Нет записей.')}</Empty>}
    </section>)}
    {resource&&<Dialog title={l('Adaugă','Добавить')+' · '+config[resource].single} onClose={()=>{if(!busy){setResource(null);setError(undefined)}}}>
      <Failure error={error}/><form onSubmit={e=>void save(e)}><FormFields fields={config[resource].fields}/>
        <div className="form-actions"><button className="button primary" disabled={busy}>{l('Salvează','Сохранить')}</button></div></form>
    </Dialog>}
    {routingVehicle&&<Dialog title={routingVehicle.name} onClose={()=>{if(!busy){setRoutingVehicle(null);setError(undefined)}}}>
      <Failure error={error}/>
      <form className="stack compact-stack" onSubmit={e=>void updateRouting(e,routingVehicle)}>
        <FormFields fields={[{...profileField,value:routingVehicle.routing_profile}]}/>
        <p className="hint">{l('Profilul stabilește drumurile permise și timpii pentru acest vehicul. Recalculează schițele după schimbare.',
          'Профиль определяет доступные дороги и время в пути для этого транспорта. После изменения пересчитайте черновики.')}</p>
        <div className="form-actions"><button className="button primary" disabled={busy}>{l('Salvează','Сохранить')}</button></div>
      </form>
    </Dialog>}
  </div>
}

export function Connections({revision,refresh,profile}:{revision:number;refresh:()=>void;profile:Profile}) {
  const {l,locale}=useLanguage()
  const data=useQuery<{items:Connection[]}>('/v1/connections',revision)
  const [create,setCreate]=useState(false)
  const [provider,setProvider]=useState('API')
  const [bitrixAdapter,setBitrixAdapter]=useState('bitrix-deal-classic')
  const [selection,setSelection]=useState<Connection|null>(null)
  const [jsonSource,setJsonSource]=useState<Connection|null>(null)
  const [sourceProfile,setSourceProfile]=useState<Connection|null>(null)
  const [keyConnection,setKeyConnection]=useState<Connection|null>(null)
  const [issued,setIssued]=useState<{api_key?:string;callback_path?:string;source_instance_key?:string}|null>(null)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const admin=['OWNER','ADMIN'].includes(profile.role)
  const common:Field[]=[{name:'name',title:l('Denumire conexiune','Название подключения')}]
  const domain:Field[]=[{name:'domain',title:l('Domeniu aprobat','Разрешённый домен')}]
  const [oauth,setOAuth]=useState<OAuthMode>('token')
  const fileFields:Field[]=[
    {name:'source_instance_key',title:l('Identificator stabil al bazei','Постоянный идентификатор базы')},
    {name:'source_origin',title:l('Originea paginii, pentru extensie','Источник страницы для расширения'),type:'url',optional:true},
  ]
  const universal=provider==='generic-json-http-v1'
  const isExchange=universal||provider.startsWith('onec-')&&provider!=='onec-assisted-file'
  const bitrix=provider==='BITRIX24'
  const bitrixOptions=bitrixProfiles(l)
  const spa=bitrix&&bitrixAdapter==='bitrix-spa-rest-v3'
  const entityFields:Field[]=spa?[{name:'entity_type_id',title:l('ID-ul tipului Smart Process','ID типа смарт-процесса'),type:'number'}]:[]
  const fields=isExchange?[...common,fileFields[0]]:provider==='API'?common:provider==='FILE'||provider==='onec-assisted-file'?[...common,...fileFields]:
    [...entityFields,...common,...domain,...connectionFields(provider,oauth,l)]
  async function add(e:FormEvent<HTMLFormElement>) {
    const values=formData(e,fields)
    setBusy(true);setError(undefined)
    try {
      const selected=universal||provider.startsWith('onec-')?{provider:isExchange?'API':'FILE',adapter_profile:provider}:
        bitrix?{provider,adapter_profile:bitrixAdapter}:{provider}
      setIssued(await post('/v1/connections',{...values,...selected}));refresh()
    }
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
        <tbody>{data.data.items.map(c=><tr key={c.id}><td><strong>{c.name}</strong><small>{c.provider} {c.domain||c.source_origin||''}</small>
          {c.provider==='BITRIX24'&&<small>{bitrixOptions.find(([id])=>id===c.adapter_profile)?.[1]}{c.adapter_profile==='bitrix-spa-rest-v3'&&c.entity_type_id&&' · '+c.entity_type_id}</small>}
          {c.source_instance_key&&<small>{c.source_instance_key}</small>}</td>
          <td><Badge value={c.status}/>{c.qualification&&<small>{label(c.qualification,l)}</small>}</td><td>{c.last_success_at?new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'short'}).format(new Date(c.last_success_at)):'–'}</td>
          <td>{c.mapping_version?'v'+c.mapping_version:'–'}</td><td>
          <button className="text-button" onClick={()=>setSourceProfile(c)}>{l('Profil','Профиль')}</button>
          {admin&&c.adapter_profile==='generic-json-http-v1'&&c.status!=='DISABLED'&&<button className="text-button"
            onClick={()=>setJsonSource(c)}>{l('Mapează JSON','Сопоставить JSON')}</button>}{admin&&(c.provider==='BITRIX24'||usesOAuth(c.provider))&&c.status!=='DISABLED'&&
          <button className="text-button" onClick={()=>setSelection(c)}>{l('Configurează','Настроить')}<ExternalLink size={15}/></button>}
          {admin&&c.provider==='API'&&c.status!=='DISABLED'&&<button className="text-button" type="button" onClick={()=>setKeyConnection(c)}>
            {l('Chei API','Ключи API')}</button>}</td></tr>)}</tbody>
      </table></div>:<Empty>{l('Nicio sursă configurată.','Источники не настроены.')}</Empty>}
    </section>
    {create&&<Dialog title={l('Conectează o sursă','Подключить источник')} onClose={()=>{if(!busy){setCreate(false);setIssued(null)}}}>
      <Failure error={error}/>
      {issued?.source_instance_key?<p role="status" className="notice good">{l('Sursa este disponibilă în Importă livrări.','Источник доступен при импорте доставок.')}</p>:
      issued?<div className="stack compact-stack">
        <p>{l('Copiază valoarea pentru configurare. Este afișată o singură dată.','Скопируйте значение для настройки. Оно показано один раз.')}</p>
        <input className="secret-value" readOnly value={issued.api_key||issued.callback_path||''} onFocus={e=>e.target.select()}/>
      </div>:<form onSubmit={e=>void add(e)} className="stack compact-stack"><label className="field">{l('Furnizor','Провайдер')}
        <select value={provider} onChange={e=>setProvider(e.target.value)} disabled={busy}><option value="API">API RouteBridge</option>
          <option value="generic-json-http-v1">{l('HTTP/JSON universal','Универсальный HTTP/JSON')}</option>
          <option value="BITRIX24">Bitrix24</option><option value="AMOCRM">amoCRM</option><option value="KOMMO">Kommo</option>
          <option value="FILE">{l('Fișiere / extensie','Файлы / расширение')}</option>
          <option value="onec-odata3-agent">1C OData 3</option><option value="onec-http-exchange">1C HTTP</option>
          <option value="onec-assisted-file">{l('1C prin export','1С через экспорт')}</option></select></label>
        {provider==='FILE'&&<p className="hint">{l('Folosește litere mici, cifre, puncte, cratime sau linii de subliniere. Pentru extensie, introdu doar originea paginii, fără cale.',
          'Используйте строчные буквы, цифры, точки, дефисы или подчёркивания. Для расширения укажите адрес сайта без пути.')}</p>}
        {bitrix&&<label className="field">{l('Profil Bitrix24','Профиль Bitrix24')}
          <select value={bitrixAdapter} disabled={busy} onChange={e=>{setBitrixAdapter(e.target.value);setError(undefined)}}>
            {bitrixOptions.map(([id,title])=><option key={id} value={id}>{title}</option>)}
          </select>
        </label>}
        {bitrix&&bitrixAdapter==='bitrix-sale-orders'&&<p className="hint">{l(
          'Folosește un webhook Bitrix24 cu acces la Magazin online (sale).',
          'Укажите вебхук Bitrix24 с доступом к интернет-магазину (sale).')}</p>}
        {usesOAuth(provider)&&<OAuthMethod value={oauth} onChange={setOAuth} disabled={busy}/>}
        <FormFields fields={fields}/><div className="form-actions"><button className="button primary" disabled={busy}><Link2 size={17}/>{l('Conectează','Подключить')}</button></div>
      </form>}
    </Dialog>}
    {jsonSource&&<JsonSourceSettings connection={jsonSource} close={()=>setJsonSource(null)} refresh={refresh}/>}
    {sourceProfile&&<SourceProfileDialog connection={sourceProfile} admin={admin} demo={profile.demo}
      onSaved={refresh} onClose={()=>setSourceProfile(null)}/>}
    {keyConnection&&<ApiCredentialsDialog connection={keyConnection} close={()=>setKeyConnection(null)}/>}
    {selection&&<MappingDialog connection={selection} close={()=>setSelection(null)} refresh={refresh}/>}
  </div>
}

const capabilityLabels:Record<string,[string,string]>={
  probe:['Verifică accesul','Проверка доступа'],discover_schema:['Detectează schema','Чтение схемы'],
  read_snapshot:['Import complet','Полный импорт'],read_changes:['Import modificări','Импорт изменений'],
  fetch_by_ids:['Citire după ID','Чтение по ID'],read_relations:['Contacte și articole','Контакты и товары'],
  parse_verified_callback:['Primește notificări','Приём уведомлений'],apply_projection:['Publică rezultate','Передача результатов'],
  health:['Starea sincronizării','Состояние синхронизации']
}

function unavailableSourceOperations(profile:string,l:L) {
  if(profile==='bitrix-sale-orders')return l('Profilul Sale citește comenzi și expedieri. Rezultatele livrării rămân în RouteBridge.',
    'Профиль Sale читает заказы и отгрузки. Результаты доставки остаются в RouteBridge.')
  if(profile.endsWith('assisted-file'))return l('Importul folosește fișierul sau selecția extensiei. Citește datele suplimentare în sistemul sursă.',
    'Импорт использует файл или выборку из расширения. Дополнительные данные доступны в системе-источнике.')
  if(profile==='onec-odata3-agent')return l('Agentul local citește baza 1C la intervale. Pentru citire punctuală și notificări folosește interfața aprobată a bazei.',
    'Агент по расписанию читает локальную базу 1С. Для чтения по ID и уведомлений используйте разрешённый интерфейс базы.')
  if(profile==='canonical-api')return l('Sursa trimite loturi prin API. Pentru transmiterea rezultatelor configurează o sursă HTTP/JSON universală.',
    'Источник отправляет пакеты через API. Для передачи результатов настройте универсальный источник HTTP/JSON.')
  return l('Sursa trimite comenzile prin HTTP. Pentru câmpuri suplimentare, actualizează lotul în aplicația sursă.',
    'Источник отправляет заказы через HTTP. Чтобы добавить поля, обновите пакет в приложении-источнике.')
}

type SourceProfile={profile:string;api_version:string;adapter_version:number;external_account_id:string;mapping_version:number|null;
  qualification:string;qualification_revision:string;qualification_blocker:string|null;qualification_recorded_at:string|null;
  qualification_evidence_sha256:string|null;schema_fingerprint:string|null;source_detected_schema_hash:string|null;
  source_last_heartbeat:string|null;source_agent_queue:number|null;capabilities:Record<string,string>}

function SourceProfileDialog({connection,admin,demo,onSaved,onClose}:{connection:Connection;admin:boolean;demo:boolean;onSaved:()=>void;onClose:()=>void}) {
  const {l,locale}=useLanguage()
  const [revision,refresh]=useState(0)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const [qualification,setQualification]=useState('')
  const [evidence,setEvidence]=useState('')
  const [saved,setSaved]=useState(false)
  const path='/v1/connections/'+connection.id
  const result=useQuery<SourceProfile>(path+'/profile',revision)
  const profile=result.data
  const changed=profile?.source_detected_schema_hash&&profile.source_detected_schema_hash!==profile.schema_fingerprint
  const queued=profile?.source_agent_queue??0
  const waiting=queued>0||(error instanceof ApiError&&error.code==='SOURCE_SCHEMA_QUEUE_PENDING')
  function checkProfile() {
    setError(undefined)
    refresh(value=>value+1)
  }
  async function approve(fingerprint:string) {
    setBusy(true);setError(undefined);setSaved(false)
    try{
      await api(path+'/source-schema',{method:'PUT',headers:{'Content-Type':'application/json'},
        body:JSON.stringify({schema_fingerprint:fingerprint})})
      refresh(revision=>revision+1)
    }catch(cause){setError(cause)}finally{setBusy(false)}
  }
  async function saveQualification(event:FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if(!profile||busy||result.loading||!qualification)return
    setBusy(true);setError(undefined);setSaved(false)
    try {
      await api(path+'/qualification',{method:'PUT',headers:{'Content-Type':'application/json'},body:JSON.stringify({
        revision:profile.qualification_revision,qualification,
        ...(qualification==='unqualified'?{}:{evidence_sha256:evidence.trim().toLowerCase()})
      })})
      setQualification('');setEvidence('');setSaved(true)
      refresh(value=>value+1);onSaved()
    } catch(cause) {
      setError(cause)
      if(cause instanceof ApiError&&cause.status===409){setQualification('');refresh(value=>value+1)}
    } finally {setBusy(false)}
  }
  return <Dialog title={connection.name} onClose={onClose}>
    <Failure error={result.error||error}/>{!profile&&result.loading&&<Loading/>}
    {profile&&<div className="stack compact-stack source-profile">
      <p><strong>{profile.profile}</strong> · API {profile.api_version} · {l('Profil','Профиль')} v{profile.adapter_version}<br/>
        {l('Cont sau bază','Аккаунт или база')} <bdi>{profile.external_account_id}</bdi> · {label(profile.qualification,l)}</p>
      {connection.provider==='FILE'&&connection.status==='READY'&&connection.source_origin&&<label className="field">
        {l('Codul de asociere pentru extensie','Код привязки для расширения')}
        <input readOnly value={connection.id} onFocus={event=>event.target.select()}/>
      </label>}
      {profile.source_last_heartbeat&&<p>{l('Ultimul semnal al agentului','Последний сигнал агента')}{' '}
        {new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'short'}).format(new Date(profile.source_last_heartbeat))}</p>}
      {changed&&<div className="notice warn stack compact-stack">
        <p>{l('Agentul raportează o schemă nouă. Compară amprenta cu rezultatul comenzii de detectare locale.',
          'Агент обнаружил новую схему. Сравните хеш с результатом локальной проверки.')}</p>
        <code className="source-fingerprint">{profile.source_detected_schema_hash}</code>
        {queued>0&&<p role="status">{l('Loturi în coada agentului','Пакеты в очереди агента')} · {formatNumber(queued,locale)}</p>}
        {admin&&<button className="button secondary" type="button" disabled={busy||result.loading}
          onClick={waiting?checkProfile:()=>void approve(profile.source_detected_schema_hash!)}>
          {waiting?l('Verifică starea','Проверить состояние'):l('Aprobă schema','Подтвердить схему')}
        </button>}
      </div>}
      <section className="stack compact-stack" aria-label={l('Calificarea sursei','Проверка источника')}>
        {profile.mapping_version!=null&&<p>{l('Versiunea mapării','Версия сопоставления')} {profile.mapping_version}</p>}
        {profile.qualification_recorded_at&&<>
          <p>{l('Ultima probă consemnată','Последняя запись о проверке')}{' '}
            {new Intl.DateTimeFormat(locale,{dateStyle:'medium',timeStyle:'short'}).format(new Date(profile.qualification_recorded_at))}</p>
          <details>
            <summary>{l('Amprenta raportului · SHA-256','Хеш отчёта · SHA-256')}</summary>
            <code className="source-fingerprint">{profile.qualification_evidence_sha256}</code>
          </details>
        </>}
        {profile.qualification_blocker&&<p>{label(profile.qualification_blocker,l)}</p>}
        {saved&&<p role="status">{l('Starea calificării a fost salvată.','Статус проверки сохранён.')}</p>}
        {admin&&!profile.qualification_blocker&&<form className="stack compact-stack" onSubmit={saveQualification}>
          <label className="field">{l('Consemnează rezultatul probei','Записать результат проверки')}
            <span className="select-with-chevron"><select value={qualification} onChange={event=>setQualification(event.target.value)} disabled={busy||result.loading} required>
              <option value="">{l('Alege rezultatul','Выберите результат')}</option>
              {profile.qualification!=='qualified'&&<option value="fixture_verified">{label('fixture_verified',l)}</option>}
              {!demo&&<option value="qualified">{l('Validat pe sursa reală','Проверен на реальном источнике')}</option>}
              {profile.qualification!=='unqualified'&&<option value="unqualified">{l('Retrage calificarea','Отозвать подтверждение')}</option>}
            </select><ChevronDown size={16} aria-hidden="true"/></span>
          </label>
          {qualification&&qualification!=='unqualified'&&<label className="field">{l('SHA-256 al raportului de probă','SHA-256 отчёта о проверке')}
            <input value={evidence} onChange={event=>setEvidence(event.target.value)} pattern="[0-9A-Fa-f]{64}"
              maxLength={64} spellCheck={false} autoCapitalize="none" autoComplete="off" required disabled={busy}/>
            <small>{l('Introdu cele 64 de caractere ale amprentei raportului verificat.','Введите 64 символа хеша проверенного отчёта.')}</small>
          </label>}
          {qualification&&<div className="form-actions"><button className="button primary" disabled={busy||result.loading}>
            {qualification==='unqualified'?l('Retrage calificarea','Отозвать подтверждение'):l('Salvează rezultatul','Сохранить результат')}
          </button></div>}
        </form>}
      </section>
      <ul className="plain-list">{Object.entries(profile.capabilities).map(([key,value])=><li key={key}>
        <span>{capabilityLabels[key]?l(...capabilityLabels[key]):key}</span><Badge value={value}/></li>)}</ul>
      {Object.values(profile.capabilities).includes('unavailable')&&<p>{unavailableSourceOperations(profile.profile,l)}</p>}
    </div>}
  </Dialog>
}

function ApiCredentialsDialog({connection,close}:{connection:Connection;close:()=>void}) {
  const {l,locale}=useLanguage()
  const [revision,refresh]=useState(0)
  const [grace,setGrace]=useState(0)
  const [pendingRevoke,setPendingRevoke]=useState<number>()
  const [issued,setIssued]=useState<string>()
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const path='/v1/connections/'+connection.id+'/api-credentials'
  const keys=useQuery<{items:{generation:number;active:boolean;expires_at:string|null}[]}>(path,revision)
  const clock=new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'short'})
  async function rotate() {
    setBusy(true);setError(undefined)
    try {
      const result=await post<{api_key:string}>(path+'/rotate',{grace_minutes:grace})
      setIssued(result.api_key);setPendingRevoke(undefined);refresh(value=>value+1)
    }catch(failure){setError(failure)}finally{setBusy(false)}
  }
  async function revoke(generation:number) {
    setBusy(true);setError(undefined)
    try {
      await api(path+'/'+generation,{method:'DELETE'})
      setPendingRevoke(undefined);setIssued(undefined);refresh(value=>value+1)
    }catch(failure){setError(failure)}finally{setBusy(false)}
  }
  return <Dialog title={l('Cheile API','Ключи API')+' · '+connection.name} onClose={()=>{if(!busy)close()}}>
    <Failure error={error||keys.error}/>
    {keys.loading&&!keys.data?<Loading/>:keys.data&&<ul className="plain-list">
      {keys.data.items.map(key=><li key={key.generation}>
        <span><strong>{l('Versiunea','Версия')} {key.generation}</strong><small>{key.active?
          key.expires_at?l('Activă până la ','Действует до ')+clock.format(new Date(key.expires_at)):l('Activă','Действует'):
          l('Inactivă','Не действует')}</small></span>
        {key.active&&<button className="text-button" type="button" disabled={busy}
          onClick={()=>setPendingRevoke(key.generation)}>{l('Revocă','Отозвать')}</button>}
      </li>)}
    </ul>}
    {pendingRevoke!==undefined&&<div className="notice warn stack compact-stack">
      <p>{l('După revocare, cererile noi cu această cheie vor fi refuzate.','После отзыва новые запросы с этим ключом будут отклонены.')}</p>
      <div className="form-actions wrap"><button className="button secondary" type="button" disabled={busy}
        onClick={()=>setPendingRevoke(undefined)}>{l('Renunță','Отмена')}</button>
        <button className="button primary" type="button" disabled={busy}
          onClick={()=>void revoke(pendingRevoke)}>{l('Confirmă revocarea','Подтвердить отзыв')}</button></div>
    </div>}
    {issued?<label className="field">{l('Copiază cheia nouă. Este afișată o singură dată.','Скопируйте новый ключ. Он показан один раз.')}
      <input className="secret-value" readOnly value={issued} onFocus={event=>event.target.select()}/></label>:
      <form className="stack compact-stack" onSubmit={event=>{event.preventDefault();void rotate()}}>
        <label className="field">{l('Valabilitatea cheii precedente, în minute','Срок действия прежнего ключа, в минутах')}
          <input type="number" required min={0} max={1440} step={1} value={grace} disabled={busy}
            onChange={event=>setGrace(event.target.valueAsNumber)}/></label>
        <button type="submit" className="button primary" disabled={busy||!Number.isInteger(grace)}>{l('Emite o cheie nouă','Выпустить новый ключ')}</button>
      </form>}
  </Dialog>
}

function MappingDialog({connection,close,refresh}:{connection:Connection;close:()=>void;refresh:()=>void}) {
  const {l,locale}=useLanguage()
  const [schemaRevision,setSchemaRevision]=useState(0)
  const path='/v1/connections/'+connection.id
  const bitrixSale=connection.adapter_profile==='bitrix-sale-orders'
  const schema=useQuery<{fields:unknown;mapping:unknown;can_read_changes?:boolean;can_request_projection?:boolean;
    sale_shipment_mode_locked?:boolean}>(path+'/schema',schemaRevision)
  const [value,setValue]=useState<string|null>(null)
  const [sampleIds,setSampleIds]=useState('')
  const [preview,setPreview]=useState<MappingPreview|null>(null)
  const [version,setVersion]=useState(connection.mapping_version||0)
  const [feedback,setFeedback]=useState('')
  const [error,setError]=useState<unknown>()
  const [busy,setBusy]=useState(false)
  const [callbackReady,setCallbackReady]=useState(!!connection.callback_ready)
  const [callbackPath,setCallbackPath]=useState('')
  const [oauth,setOAuth]=useState<OAuthMode>('token')
  const secrets=connectionFields(connection.provider,oauth,l)
  const config=value??JSON.stringify(schema.data?.mapping||newMapping(connection.provider==='BITRIX24',bitrixSale),null,2)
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
          <CrmMappingFields draft={draft} schema={schema.data.fields} bitrix={connection.provider==='BITRIX24'}
            bitrixRestV3={connection.provider==='BITRIX24'&&connection.adapter_profile?.endsWith('-rest-v3')===true}
            bitrixSale={bitrixSale} canWrite={schema.data.can_request_projection??!bitrixSale}
            saleShipmentModeLocked={schema.data.sale_shipment_mode_locked===true}
            canReadChanges={schema.data.can_read_changes??(connection.provider==='BITRIX24')} path={path} revision={schemaRevision}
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
          {usesOAuth(connection.provider)&&<OAuthMethod value={oauth} onChange={setOAuth} disabled={busy}/>}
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
          {detail.data.result?.projection_truncated&&<p className="notice">{l(
            'Câmpul CRM conține un rezumat. Detaliile complete sunt disponibile în RouteBridge.',
            'В поле CRM записаны краткие сведения. Полные данные доступны в RouteBridge.')}</p>}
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
