import {useState} from 'react'
import {useQuery} from './api'
import {Empty,Failure,Loading} from './components'
import {label,useLanguage,type L} from './i18n'

type MappingDraft={pipeline:string;ready_statuses:string[];cancel_statuses:string[];fields:Record<string,string>;
  result_field?:string;currency?:string;use_primary_contact?:boolean;verify_stage_catalog?:boolean}
type CrmField={id:string;name:string;writable:boolean}
type CrmCatalog={items:{id:string;name:string}[]}
type StageRule='ignore'|'ready'|'cancel'
type PreviewValue=string|number|boolean|null|(string|number|boolean|null)[]
type SampleField={key:string;source_field:string;source_value:PreviewValue;normalized_value:PreviewValue;transform:string}
type Sample={source_record_id:string;source_pipeline:string;source_status:string;classification:string;issues:string[];
  defaults:Record<string,PreviewValue>;fields:SampleField[];phone_checked_on_sync:boolean}
export type MappingPreview={schema_hash:string;mapping_hash:string;timezone:string;expires_at:string;scope:string;
  counts:Record<string,number>;samples:Sample[]}

const fields:Record<string,[string,string]>={
  address:['Adresă de livrare','Адрес доставки'],date:['Zi de livrare','Дата доставки'],
  weight_grams:['Greutate (g)','Вес (г)'],volume_cm3:['Volum (cm³)','Объём (см³)'],
  locality:['Localitate','Населённый пункт'],street:['Stradă','Улица'],house_number:['Număr','Номер дома'],
  window_start:['Începutul ferestrei','Начало интервала'],window_end:['Sfârșitul ferestrei','Конец интервала'],
  window_rule:['Regula ferestrei','Правило интервала'],service_seconds:['Durata opririi (s)','Время на остановке (с)'],
  contact_name:['Destinatar','Получатель'],phone:['Telefon','Телефон'],instructions:['Instrucțiuni','Инструкции'],
  cod_minor:['Ramburs (unități minore)','Наложенный платёж (мин. ед.)']
}
const classifications:Record<string,[string,string]>={
  mapped:['Câmpuri validate','Поля проверены'],blocked:['De completat','Нужно дополнить'],invalid:['Date respinse','Данные отклонены'],
  excluded:['Exclusă prin regulă','Исключено правилом'],cancelled:['Anulare','Отмена']
}
const transforms:Record<string,[string,string]>={
  DELIVERY_DATE:['Conversie în ziua de livrare','Преобразование в дату доставки'],
  INTEGER:['Conversie în număr întreg','Преобразование в целое число'],LOCAL_TIME:['Oră locală','Местное время'],
  TRIM_TEXT:['Spații marginale eliminate','Удаление пробелов по краям']
}
const localized=(values:Record<string,[string,string]>,key:string,l:L)=>values[key]?l(...values[key]):key
const isRecord=(value:unknown):value is Record<string,unknown>=>value!==null&&typeof value==='object'&&!Array.isArray(value)

export function newMapping(bitrix:boolean):MappingDraft {
  return {pipeline:bitrix?'0':'',ready_statuses:[],cancel_statuses:[],fields:{},currency:'MDL',
    use_primary_contact:false,verify_stage_catalog:true}
}

export function readMapping(text:string):MappingDraft|null {
  try {
    const value:unknown=JSON.parse(text)
    if(!isRecord(value)||typeof value.pipeline!=='string'||!isRecord(value.fields))return null
    if(!Array.isArray(value.ready_statuses)||!Array.isArray(value.cancel_statuses))return null
    if(![...value.ready_statuses,...value.cancel_statuses,...Object.values(value.fields)].every(item=>typeof item==='string'))return null
    if(value.result_field!=null&&typeof value.result_field!=='string'||value.currency!=null&&typeof value.currency!=='string')return null
    if(value.verify_stage_catalog!==undefined&&typeof value.verify_stage_catalog!=='boolean')return null
    return value as MappingDraft
  }catch{return null}
}

function choices(schema:unknown,bitrix:boolean,l:L):CrmField[] {
  const options=new Map<string,CrmField>()
  function add(id:string,metadata:Record<string,unknown>) {
    const text=[metadata.title,metadata.name,metadata.formLabel,metadata.listLabel].find(n=>typeof n==='string'&&n.trim())
    const writable=['string','text','textarea'].includes(String(metadata.type))&&metadata.isReadOnly!==true&&metadata.isMultiple!==true
    options.set(id,{id,name:typeof text==='string'?text:id,writable:writable&&(!bitrix||id.startsWith('ufCrm'))})
  }
  if(bitrix&&isRecord(schema))for(const [id,info] of Object.entries(schema)){
    if(isRecord(info))add(id,info)
  }
  if(!bitrix&&Array.isArray(schema)){
    options.set('name',{id:'name',name:l('Titlul lead-ului','Название сделки'),writable:false})
    for(const info of schema)if(isRecord(info)&&/^\d+$/.test(String(info.id)))add(String(info.id),info)
  }
  return [...options.values()].sort((a,b)=>a.name.localeCompare(b.name))
}

function CrmStageRules({draft,path,revision,onChange}:{draft:MappingDraft;path:string;revision:number;
  onChange:(value:MappingDraft)=>void}) {
  const {l}=useLanguage()
  const [manual,setManual]=useState(false)
  const [retry,setRetry]=useState(0)
  const pipelines=useQuery<CrmCatalog>(manual?null:path+'/pipelines',revision+retry)
  const options=pipelines.data?.items??[]
  const known=options.some(option=>option.id===draft.pipeline)
  const stages=useQuery<CrmCatalog>(!manual&&known?`${path}/pipelines/${encodeURIComponent(draft.pipeline)}/stages`:null,revision+retry)
  const available=stages.data?.items??[]
  const missing=stages.data?[...new Set([...draft.ready_statuses,...draft.cancel_statuses])]
    .filter(id=>id&&!available.some(stage=>stage.id===id)):[]

  function switchMode(next:boolean) {
    setManual(next)
    onChange({...draft,verify_stage_catalog:next?undefined:true})
  }
  function setPipeline(pipeline:string) {
    if(pipeline===draft.pipeline)return
    onChange({...draft,pipeline,ready_statuses:[],cancel_statuses:[],verify_stage_catalog:manual?undefined:true})
  }
  function setStage(id:string,rule:StageRule) {
    const ready=draft.ready_statuses.filter(stage=>stage!==id)
    const cancel=draft.cancel_statuses.filter(stage=>stage!==id)
    if(rule==='ready')ready.push(id)
    if(rule==='cancel')cancel.push(id)
    onChange({...draft,ready_statuses:ready,cancel_statuses:cancel,verify_stage_catalog:true})
  }

  return <fieldset className="crm-stage-rules stack compact-stack">
    <legend>{l('Flux și etape','Воронка и этапы')}</legend>
    {manual?<div className="form-grid crm-mapping-form">
      <label className="field">{l('ID-ul fluxului CRM','ID воронки CRM')}
        <input value={draft.pipeline} required inputMode="numeric" pattern="0|[1-9][0-9]{0,17}"
          onChange={e=>setPipeline(e.target.value)}/></label>
      <label className="field">{l('Etape eligibile, câte un ID pe linie','Этапы для импорта, по одному ID на строку')}
        <textarea rows={2} required value={draft.ready_statuses.join('\n')}
          onChange={e=>onChange({...draft,ready_statuses:e.target.value.split('\n'),verify_stage_catalog:undefined})}/></label>
      <label className="field">{l('Etape pentru anulare, câte un ID pe linie','Этапы отмены, по одному ID на строку')}
        <textarea rows={2} value={draft.cancel_statuses.join('\n')}
          onChange={e=>onChange({...draft,cancel_statuses:e.target.value.split('\n'),verify_stage_catalog:undefined})}/></label>
    </div>:<>
      <Failure error={pipelines.error||stages.error}/>
      {(pipelines.loading||stages.loading)&&<Loading/>}
      {pipelines.data&&<label className="field">{l('Flux CRM','Воронка CRM')}
        <select value={draft.pipeline} required onChange={e=>setPipeline(e.target.value)}>
          <option value="">{l('Alege fluxul','Выберите воронку')}</option>
          {draft.pipeline&&!known&&<option value={draft.pipeline}>{draft.pipeline} · {l('indisponibil','недоступна')}</option>}
          {options.map(option=><option key={option.id} value={option.id}>{option.name} · {option.id}</option>)}
        </select>
      </label>}
      {pipelines.data&&!options.length&&<p className="hint">
        {l('Contul CRM nu are fluxuri vizibile.','У аккаунта CRM нет доступных воронок.')}</p>}
      {stages.data&&!available.length&&<p className="hint">
        {l('Fluxul selectat nu are etape vizibile.','В выбранной воронке нет доступных этапов.')}</p>}
      {stages.data&&!!(available.length||missing.length)&&<ul className="crm-stage-options">
        {[...available,...missing.map(id=>({id,name:l('Etapă indisponibilă','Этап недоступен')}))].map(stage=>{
          const rule=draft.ready_statuses.includes(stage.id)?'ready':draft.cancel_statuses.includes(stage.id)?'cancel':'ignore'
          return <li key={stage.id}><label className="field crm-stage-option">
            <span><strong>{stage.name}</strong><small>{stage.id}</small></span>
            <select value={rule} onChange={e=>setStage(stage.id,e.target.value as StageRule)}>
              <option value="ignore">{l('Ignoră','Пропустить')}</option>
              <option value="ready">{l('Eligibilă','К доставке')}</option>
              <option value="cancel">{l('Anulează','Отменить')}</option>
            </select>
          </label></li>
        })}
      </ul>}
    </>}
    <div className="crm-stage-actions">
      <button type="button" className="text-button" onClick={()=>switchMode(!manual)}>
        {manual?l('Alege fluxul și etapele din CRM','Выбрать воронку и этапы из CRM'):
          l('Introdu ID-urile manual','Ввести ID вручную')}
      </button>
      {!manual&&(pipelines.error||stages.error)?<button type="button" className="text-button" onClick={()=>setRetry(n=>n+1)}>
        {l('Reîncarcă lista CRM','Обновить список CRM')}</button>:null}
    </div>
  </fieldset>
}

export function CrmMappingFields({draft,schema,bitrix,path,revision,onChange}:{draft:MappingDraft;schema:unknown;bitrix:boolean;
  path:string;revision:number;
  onChange:(value:MappingDraft)=>void}) {
  const {l}=useLanguage()
  const options=choices(schema,bitrix,l)
  function selector(key:string,required=false) {
    const current=draft.fields[key]||''
    return <label className="field" key={key}>{localized(fields,key,l)}
      <select value={current} required={required} onChange={event=>{
        const next={...draft.fields}
        if(event.target.value)next[key]=event.target.value
        else delete next[key]
        onChange({...draft,fields:next})
      }}>
        <option value="">{required?l('Alege câmpul','Выберите поле'):l('Nemapat','Не сопоставлено')}</option>
        {current&&!options.some(item=>item.id===current)&&<option value={current}>{current} · {l('indisponibil','недоступно')}</option>}
        {options.map(item=><option value={item.id} key={item.id}>{item.name===item.id?item.id:`${item.name} · ${item.id}`}</option>)}
      </select>
    </label>
  }
  const writable=options.filter(item=>item.writable)
  return <>
    <CrmStageRules draft={draft} path={path} revision={revision} onChange={onChange}/>
    <div className="form-grid crm-mapping-form">
      {selector('address',true)}{selector('date',true)}{selector('weight_grams')}
    </div>
    <details className="crm-mapping-extra"><summary>{l('Câmpuri suplimentare și scriere în CRM','Дополнительные поля и запись в CRM')}</summary>
      <div className="form-grid crm-mapping-form">
        {Object.keys(fields).filter(key=>!['address','date','weight_grams','window_rule'].includes(key)).map(key=>selector(key))}
        <label className="field">{l('Câmp logistic pentru rezultatul din CRM','Поле для результата доставки в CRM')}
          <select value={draft.result_field||''} onChange={e=>onChange({...draft,result_field:e.target.value||undefined})}>
            <option value="">{l('Scriere dezactivată','Запись отключена')}</option>
            {draft.result_field&&!writable.some(item=>item.id===draft.result_field)&&<option value={draft.result_field}>
              {draft.result_field} · {l('indisponibil','недоступно')}</option>}
            {writable.map(item=><option key={item.id} value={item.id}>{item.name===item.id?item.id:`${item.name} · ${item.id}`}</option>)}
          </select>
        </label>
        <label className="field">{l('Moneda rambursului','Валюта наложенного платежа')}
          <input value={draft.currency??'MDL'} pattern="[A-Z]{3}" maxLength={3}
            onChange={e=>onChange({...draft,currency:e.target.value.toUpperCase()})}/></label>
      </div>
      <label className="check"><input type="checkbox" checked={draft.use_primary_contact===true}
        onChange={e=>onChange({...draft,use_primary_contact:e.target.checked})}/>
        {l('Folosește telefonul contactului principal când lipsește pe comandă','Брать телефон основного контакта, если его нет в сделке')}
      </label>
    </details>
  </>
}

function displayValue(value:PreviewValue,l:L):string {
  if(Array.isArray(value))return value.length?value.map(item=>displayValue(item,l)).join(' · '):'—'
  if(value==='service_start')return l('Începutul serviciului','Начало обслуживания')
  return value===null||value===''?'—':String(value)
}

export function CrmMappingReview({preview}:{preview:MappingPreview}) {
  const {l,locale}=useLanguage()
  const [index,setIndex]=useState(0)
  const sample=preview.samples[index]
  const countFormatter=new Intl.NumberFormat(locale)
  return <section className="crm-review stack compact-stack">
    <h3>{l('Rezultatul testului','Результат проверки')}</h3>
    <p className="hint">{l('Fusul firmei','Часовой пояс компании')} {preview.timezone} · {preview.scope==='SELECTED_IDS'
      ?l('Comenzi selectate','Выбранные заказы'):l('Eșantion din flux','Выборка из воронки')}</p>
    {!sample?<Empty>{l('Fluxul nu are comenzi vizibile pentru acest test.','В этой воронке нет доступных заказов для проверки.')}</Empty>:<>
      <ul className="crm-review-counts" aria-label={l('Rezultate pe stări','Результаты по статусам')}>
        {Object.entries(preview.counts).map(([status,count])=><li key={status}>
          <strong>{countFormatter.format(count)}</strong> {localized(classifications,status,l)}</li>)}
      </ul>
      <label className="field">{l('Comandă din eșantion','Заказ из выборки')}
        <select value={index} onChange={e=>setIndex(Number(e.target.value))}>
          {preview.samples.map((item,i)=><option key={i} value={i}>
            {item.source_record_id||l('Fără ID','Без ID')} · {localized(classifications,item.classification,l)}
          </option>)}
        </select>
      </label>
      {sample.source_status&&<p className="hint">{l('Etapă CRM','Этап CRM')} {sample.source_status}
        {sample.source_pipeline&&` · ${l('Flux','Воронка')} ${sample.source_pipeline}`}</p>}
      {!!sample.issues.length&&<ul className="crm-review-issues notice warn" aria-label={l('Probleme din eșantion','Проблемы в выборке')}>
        {sample.issues.map(issue=><li key={issue}>{label(issue,l)}</li>)}
      </ul>}
      {sample.phone_checked_on_sync&&<p className="hint">{l('Telefonul contactului principal va fi verificat la sincronizare.',
        'Телефон основного контакта будет проверен при синхронизации.')}</p>}
      {!!sample.fields.length&&<dl className="crm-review-fields">
        {sample.fields.map(field=><div key={field.key}>
          <dt><strong>{localized(fields,field.key,l)}</strong><small>{field.source_field}</small></dt>
          <dd><small>{l('Valoare în CRM','Значение в CRM')}</small><span>{displayValue(field.source_value,l)}</span></dd>
          <dd><small>{l('Valoare pentru import','Значение для импорта')}</small><span>{displayValue(field.normalized_value,l)}</span></dd>
          <dd><small>{localized(transforms,field.transform,l)}</small></dd>
        </div>)}
      </dl>}
      {!!Object.keys(sample.defaults).length&&<div>
        <h4>{l('Valori implicite pentru import','Значения по умолчанию при импорте')}</h4>
        <dl className="crm-review-defaults">{Object.entries(sample.defaults).map(([key,value])=><div key={key}>
          <dt>{localized(fields,key,l)}</dt><dd>{displayValue(value,l)}</dd>
        </div>)}</dl>
      </div>}
    </>}
  </section>
}
