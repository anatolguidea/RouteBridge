import {Clock3,ExternalLink} from 'lucide-react'
import {useId,useState} from 'react'
import {money,useQuery} from './api'
import {Badge,Dialog,Failure,Loading,formatNumber} from './components'
import {label,useLanguage,type L} from './i18n'
import {ProofButton} from './ProofButton'

export type ShipmentCommercial={order_id:string;external_id:string;delivery_key:string;provider:string;source:string;
  order_number?:string;source_url?:string;package_category?:'standard'|'oversized';dimensions_mm?:{length:number;width:number;height:number};
  commercial_hash?:string|null;recipient:{name:string|null;phone:string|null;instructions:string|null;company?:string;role?:string};
  provenance?:{data_revision?:string|null;data_mapping_version?:number|null;fields?:Record<string,FieldOrigin>|null};
  items:{line_id:string;sku?:string|null;name:string;quantity:string;allocated_quantity:string;unit:string;package_count?:number|null}[]}

export type FieldOrigin={origin:string;reference?:string;unit?:string;multiplier?:number}

const originLabels:Record<string,[string,string]>={
  CANONICAL:['Câmp API','Поле API'],COLUMN:['Coloană din fișier','Столбец файла'],JSON_POINTER:['Câmp JSON','Поле JSON'],
  CRM_FIELD:['Câmp CRM','Поле CRM'],CRM_RELATION:['Relație CRM','Связь CRM'],DEFAULT:['Valoare implicită','Значение по умолчанию'],
  GENERATED:['Generat de RouteBridge','Сформировано RouteBridge'],
}
const fieldLabels:Record<string,[string,string]>={
  '/address/raw_text':['Adresă','Адрес'],'/recipient/name':['Destinatar','Получатель'],'/recipient/phone':['Telefon','Телефон'],
  '/recipient/company':['Compania destinatarului','Компания получателя'],'/recipient/instructions':['Instrucțiuni','Инструкции'],
  '/weight_grams':['Greutate (g)','Вес (г)'],'/volume_cm3':['Volum (cm³)','Объём (см³)'],'/cod/amount_minor':['Ramburs','Наложенный платёж'],
  '/dimensions_mm/length':['Lungimea coletului (mm)','Длина груза (мм)'],
  '/dimensions_mm/width':['Lățimea coletului (mm)','Ширина груза (мм)'],
  '/dimensions_mm/height':['Înălțimea coletului (mm)','Высота груза (мм)'],
  '/cod/currency':['Monedă','Валюта'],'/items':['Articole','Товары'],'/items/*/quantity':['Cantitate comandată','Заказанное количество'],
  '/items/*/allocated_quantity':['Cantitate repartizată','Распределённое количество'],'/items/*/unit':['Unitate','Единица'],
  '/items/*/weight_grams':['Greutatea articolului (g)','Вес товара (г)'],
  '/items/*/volume_cm3':['Volumul articolului (cm³)','Объём товара (см³)'],
  '/items/*/dimensions_mm/length':['Lungimea articolului (mm)','Длина товара (мм)'],
  '/items/*/dimensions_mm/width':['Lățimea articolului (mm)','Ширина товара (мм)'],
  '/items/*/dimensions_mm/height':['Înălțimea articolului (mm)','Высота товара (мм)'],
  '/delivery_date':['Zi de livrare','Дата доставки'],'/order_number':['Numărul comenzii','Номер заказа'],
  '/source_record_id':['ID comandă în sursă','ID заказа в источнике'],'/delivery_key':['Cheia livrării','Ключ доставки'],
  '/source_status':['Stare la sursă','Статус в источнике'],'/source_updated_at':['Actualizare în sursă','Обновление в источнике'],
  '/window/start':['Începutul ferestrei','Начало интервала'],'/window/end':['Sfârșitul ferestrei','Конец интервала'],
  '/required':['Oprire obligatorie','Обязательная остановка'],'/source_url':['Link în sursă','Ссылка в источнике'],
}
const fieldOrder=new Map(Object.keys(fieldLabels).map((key,index)=>[key,index]))
const localized=(labels:Record<string,[string,string]>,key:string,l:L)=>labels[key]?l(...labels[key]):key

type Details={raw_text:string;stage?:string;custody?:string;address_state:string;eligibility_state:string;execution_state:string;weight_grams:number|null;volume_cm3:number|null;
  cod_minor:number|null;currency:string|null;commercial:ShipmentCommercial;
  allocation?:{route_id:string;stop_id:string;returned_at?:string|null;documentation_status?:'pending'|'complete'|'exception'|null;documentation_exception?:string|null;courier:string;route_version:number;attempt_id?:string|null;loaded_at?:string|null;commercial_snapshot?:ShipmentCommercial|null}|null}

export function OrderReference({order,allowLink=true}:{order:ShipmentCommercial;allowLink?:boolean}) {
  const {l}=useLanguage()
  return <div className="order-reference">
    <span>{order.provider} · {order.source}</span>
    <strong>{order.order_number||order.external_id}</strong>
    {order.order_number&&order.order_number!==order.external_id&&<span>{l('ID sursă','ID источника')} <bdi>{order.external_id}</bdi></span>}
    {allowLink&&order.source_url&&/^https:\/\//i.test(order.source_url)&&<a href={order.source_url} className="text-button"
      rel="noopener noreferrer" target="_blank"><ExternalLink size={15} aria-hidden="true"/>{l('Deschide în sursă','Открыть в источнике')}</a>}
  </div>
}

export function ShipmentItems({order,compact=false}:{order:ShipmentCommercial;compact?:boolean}) {
  const {l,locale}=useLanguage()
  return <details className="shipment-items" open={!compact||undefined}>
    <summary>{l('Articole','Товары')} · {order.items.length}</summary>
    {order.items.length?<ul className="plain-list">{order.items.map(line=><li key={line.line_id}>
      <span><strong>{line.name}</strong><small>{line.sku||line.line_id}</small></span>
      <span><strong>{formatNumber(Number(line.allocated_quantity),locale,6)} {line.unit}</strong>
        {line.allocated_quantity!==line.quantity&&<small>{l('Comandat','Заказано')} {formatNumber(Number(line.quantity),locale,6)}</small>}
        {line.package_count!=null&&<small>{line.package_count} {l('ambalaje','упаковок')}</small>}</span>
    </li>)}</ul>:<p className="hint">{l('Sursa nu a transmis articole pentru această livrare.','Источник не передал товары для этой доставки.')}</p>}
  </details>
}

export function ShipmentOrigins({current,published}:{current:ShipmentCommercial['provenance'];published?:ShipmentCommercial['provenance']}) {
  const {l,locale}=useLanguage()
  const [usePublished,setPublished]=useState(false)
  const versionLabel=useId()
  const provenance=usePublished&&published?.fields?published:current?.fields?current:published
  if(!provenance?.fields||!Object.keys(provenance.fields).length)return null
  const entries=Object.entries(provenance.fields).sort(([a],[b])=>
    (fieldOrder.get(a)??fieldOrder.size)-(fieldOrder.get(b)??fieldOrder.size)||a.localeCompare(b))
  return <details className="shipment-items shipment-origins">
    <summary>{l('Originea câmpurilor','Источники полей')}</summary>
    {current?.fields&&published?.fields&&<label className="field"><span id={versionLabel}>{l('Date verificate','Проверяемые данные')}</span>
      <select aria-labelledby={versionLabel} value={usePublished?'published':'current'} onChange={event=>setPublished(event.target.value==='published')}>
        <option value="current">{l('Date curente','Текущие данные')}</option>
        <option value="published">{l('Date din ruta publicată','Данные опубликованного маршрута')}</option>
      </select>
    </label>}
    {provenance.data_revision&&<p className="hint">{l('Revizia importului','Ревизия импорта')} <bdi>{provenance.data_revision}</bdi>
      {provenance.data_mapping_version!=null&&` · ${l('Mapare','Сопоставление')} v${provenance.data_mapping_version}`}</p>}
    <dl className="shipment-details-grid">
      {entries.map(([key,value])=>{
        const name=localized(fieldLabels,key,l)
        return <div key={key}>
          <dt>{name}</dt>
          <dd>{localized(originLabels,value.origin,l)}
            {value.reference&&value.reference!==name&&<small><bdi>{value.reference}</bdi></small>}
            {(value.unit||value.multiplier)&&<small>{value.unit}{value.multiplier&&` × ${formatNumber(value.multiplier,locale)}`}</small>}
          </dd>
        </div>
      })}
    </dl>
  </details>
}

export function ShipmentDetailDialog({id,onClose,onHistory}:{id:string;onClose:()=>void;onHistory:()=>void}) {
  const {l,locale}=useLanguage()
  const query=useQuery<Details>('/v1/deliveries/'+id+'/detail')
  const payload=query.data
  const order=payload?.commercial
  const allocation=payload?.allocation
  return <Dialog title={l('Detalii livrare','Сведения о доставке')} wide onClose={onClose}>
    <Failure error={query.error}/>
    {query.loading&&!payload&&<Loading/>}
    {payload&&order&&<>
      <div className="shipment-details-heading"><OrderReference order={order}/>
        <Badge value={payload.stage||(payload.execution_state==='pending'?payload.eligibility_state:payload.execution_state)}/></div>
      <dl className="shipment-details-grid">
        <div><dt>{l('Adresă','Адрес')}</dt><dd>{payload.raw_text}</dd></div>
        <div><dt>{l('Destinatar','Получатель')}</dt><dd>{order.recipient.name||l('Destinatar nespecificat','Получатель не указан')}
          {order.recipient.company&&<small>{order.recipient.company}</small>}
          {order.recipient.phone&&<small><bdi>{order.recipient.phone}</bdi></small>}</dd></div>
        <div><dt>{l('Curier','Курьер')}</dt><dd>{allocation?`${allocation.courier} · v${allocation.route_version}`:
          l('Încă nerepartizată','Ещё не назначена')}</dd></div>
        {payload.cod_minor!=null&&<div><dt>{l('Ramburs','Наложенный платёж')}</dt><dd>{money(payload.cod_minor,locale,payload.currency||'MDL')}</dd></div>}
        {order.recipient.instructions&&<div><dt>{l('Instrucțiuni','Инструкции')}</dt><dd>{order.recipient.instructions}</dd></div>}
        <div><dt>{l('Dimensiuni','Габариты')}</dt><dd>{order.dimensions_mm?
          `${order.dimensions_mm.length} × ${order.dimensions_mm.width} × ${order.dimensions_mm.height} mm`:
          l('Necunoscute','Неизвестны')}</dd></div>
      </dl>
      {allocation?.commercial_snapshot&&allocation.commercial_snapshot.commercial_hash!==order.commercial_hash&&<p className="notice warn">
        {l('Datele comenzii s-au schimbat după publicare. Curierul păstrează copia rutei publicate.',
          'Данные заказа изменились после публикации. У курьера осталась опубликованная копия маршрута.')}</p>}
      {allocation?.documentation_status&&<p className="notice" role="status">
        {label('DOCUMENTATION_'+allocation.documentation_status,l)}
        {allocation.documentation_exception&&' · '+label(allocation.documentation_exception,l)}
      </p>}
      <ShipmentItems order={order}/>
      <ShipmentOrigins current={order.provenance} published={allocation?.commercial_snapshot?.provenance}/>
      <div className="form-actions wrap"><button type="button" className="text-button" onClick={onHistory}><Clock3 size={16}/>{l('Istoric','История')}</button>
        {allocation?.loaded_at&&<ProofButton loadingStop={allocation.stop_id}/>}
        {allocation?.returned_at&&<ProofButton handoverStop={allocation.stop_id}/>}
        {allocation?.attempt_id&&<ProofButton attempt={allocation.attempt_id}/>}
      </div>
    </>}
  </Dialog>
}
