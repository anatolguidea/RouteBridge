import {useState} from 'react'
import {api,post,useQuery} from './api'
import {Dialog,Failure,Loading} from './components'
import {label,useLanguage} from './i18n'
import {ShipmentOrigins,type FieldOrigin} from './ShipmentDetails'
import type {Connection} from './types'

const sampleMapping={
  fields:{source_record_id:'/document/Number',source_revision:'/document/Revision',source_updated_at:'/document/ChangedAt',
    delivery_date:'/document/DeliveryDate',address:'/customer/Address',contact_name:'/customer/Name',weight_grams:'/shipment/WeightKg'},
  multipliers:{weight_grams:1000},item_path:'/lines',
  item_fields:{line_id:'/key',name:'/name',quantity:'/ordered',allocated_quantity:'/assigned',unit:'/uom'}
}
const sampleRecords=[{
  document:{Number:'00042',Revision:1,ChangedAt:'2026-12-06T09:00:00Z',DeliveryDate:'2026-12-07'},
  customer:{Name:'Ana Ceban',Address:'Chișinău'},shipment:{WeightKg:1.25},
  lines:[{key:'01',name:'Profil',ordered:'2.75',assigned:'1.25',uom:'m'}]
}]
type Mapping={version:number;mapping?:unknown;schema_fingerprint?:string}
type Preview={samples:{record:unknown;classification:string;issues:string[];field_provenance?:Record<string,FieldOrigin>}[]}

export function JsonSourceSettings({connection,close,refresh}:{connection:Connection;close:()=>void;refresh:()=>void}) {
  const {l}=useLanguage()
  const path='/v1/connections/'+connection.id+'/http-mapping'
  const [revision,setRevision]=useState(0)
  const current=useQuery<Mapping>(path,revision)
  const [draft,setDraft]=useState<string>()
  const [records,setRecords]=useState(JSON.stringify(sampleRecords,null,2))
  const [preview,setPreview]=useState<Preview>()
  const [saved,setSaved]=useState<number>()
  const [error,setError]=useState<unknown>()
  const [pending,setPending]=useState(false)
  const text=draft??JSON.stringify(current.data?.mapping??sampleMapping,null,2)

  async function run(save:boolean) {
    if(!current.data)return
    setPending(true);setError(undefined);setSaved(undefined)
    try{
      const mapping=JSON.parse(text)
      if(save){
        const result=await api<Mapping>(path,{method:'PUT',headers:{'Content-Type':'application/json','If-Match':String(current.data.version)},
          body:JSON.stringify({mapping})})
        setSaved(result.version);setPreview(undefined);setRevision(value=>value+1);refresh()
      }else{
        setPreview(undefined)
        setPreview(await post<Preview>(path+'/preview',{mapping,records:JSON.parse(records)}))
      }
    }catch(cause){setError(cause instanceof SyntaxError?new Error('INVALID_JSON'):cause)}
    finally{setPending(false)}
  }

  return <Dialog title={l('Mapare HTTP/JSON','Сопоставление HTTP/JSON')+' · '+connection.name} onClose={()=>{if(!pending)close()}} wide>
    <Failure error={error||current.error}/>
    {current.loading&&!current.data&&<Loading/>}
    {current.data&&<div className="stack compact-stack">
      <p>{l('Leagă câmpurile sursei prin căi JSON Pointer. Verifică o comandă de probă înainte să activezi versiunea.',
        'Свяжите поля источника через JSON Pointer. Проверьте пример заказа перед активацией версии.')}</p>
      <div className="form-grid crm-mapping-form">
        <label className="field">{l('Mapare JSON','Сопоставление JSON')}
          <textarea rows={11} spellCheck={false} value={text} disabled={pending} onChange={event=>{
            setDraft(event.target.value);setPreview(undefined);setSaved(undefined)
          }}/></label>
        <label className="field">{l('Înregistrări de probă','Примеры записей')}
          <textarea rows={11} spellCheck={false} value={records} disabled={pending} onChange={event=>{
            setRecords(event.target.value);setPreview(undefined)
          }}/></label>
      </div>
      <div className="form-actions wrap">
        <button type="button" className="button secondary" disabled={pending} onClick={()=>void run(false)}>
          {l('Verifică maparea','Проверить сопоставление')}</button>
        {preview&&<button type="button" className="button primary" disabled={pending||!preview.samples.some(sample=>sample.classification!=='invalid')}
          onClick={()=>void run(true)}>{l('Activează maparea','Активировать сопоставление')}</button>}
      </div>
      {preview&&<ol className="plain-list http-mapping-preview">{preview.samples.map((sample,index)=><li key={index}>
        <strong>{label(sample.classification,l)}</strong>
        {!!sample.issues.length&&<p>{sample.issues.map(issue=>label(issue,l)).join(' · ')}</p>}
        <pre className="source-sample">{JSON.stringify(sample.record,null,2)}</pre>
        <ShipmentOrigins current={{fields:sample.field_provenance}}/>
      </li>)}</ol>}
      {saved!==undefined&&<p className="notice good" role="status">{l('Versiunea activată','Активированная версия')} {saved}</p>}
      {!!current.data.version&&<div className="stack compact-stack">
        <p>{l('Trimite loturile cu cheia sursei și o cheie de idempotență proprie lotului.','Отправляйте пакеты с ключом источника и собственным ключом идемпотентности.')}</p>
        <code>POST /v1/import-batches</code>
        <p>{l('Exemplul folosește câmpurile din maparea de probă.','В примере используются поля из демонстрационного сопоставления.')}</p>
        <pre className="source-sample">{JSON.stringify({schema_version:'mapped-1',mapping_version:current.data.version,records:sampleRecords},null,2)}</pre>
      </div>}
    </div>}
  </Dialog>
}
