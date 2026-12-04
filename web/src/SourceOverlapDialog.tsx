import {useState,type FormEvent} from 'react'
import {Link2,Search} from 'lucide-react'
import {money,post,useQuery} from './api'
import {Badge,Dialog,Empty,Failure,formatNumber,Loading} from './components'
import {useLanguage} from './i18n'

export type SourceMatchesSummary={items:{id:string;external_id:string;source:string;raw_text:string}[];more:boolean}
type MatchDelivery={id:string;version:number;delivery_date:string;delivery_key:string;source_primary_id:string|null;
  external_id:string;source:string;raw_text:string;eligibility_state:string;execution_state:string;
  window_start:string;window_end:string;weight_grams:number|null;cod_minor:number|null;currency:string|null;can_link:boolean}
type Candidate=MatchDelivery&{linked:boolean;reviewed_distinct:boolean;same_id:boolean;same_address:boolean}
type Matches={reference:MatchDelivery;primary?:MatchDelivery;items:Candidate[];more:boolean}
type Decision='KEEP_REFERENCE'|'KEEP_CANDIDATE'|'DISTINCT'|'REOPEN'|'UNLINK'

export function SourceOverlapDialog({id,onClose,onChange}:{id:string;onClose:()=>void;onChange:()=>void}) {
  const {l}=useLanguage()
  const [lookup,setLookup]=useState('')
  const [external,setExternal]=useState('')
  const [reviewed,setReviewed]=useState(false)
  const [selectedId,setSelectedId]=useState<string>()
  const [confirm,setConfirm]=useState<Decision>()
  const [status,setStatus]=useState<Decision>()
  const [revision,refresh]=useState(0)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const path='/v1/deliveries/'+id+'/source-matches'
  const params=new URLSearchParams({include_reviewed:String(reviewed)})
  if(external)params.set('external_id',external)
  const result=useQuery<Matches>(path+'?'+params,revision)
  const ref=result.data?.reference
  const candidate=result.data?.items.find(item=>item.id===selectedId)||result.data?.items[0]
  const peer=result.data?.primary||candidate
  const linked=!!result.data?.primary||!!candidate?.linked
  const disabled=busy||result.loading||!!result.error
  const authority=confirm==='KEEP_REFERENCE'?ref:confirm==='KEEP_CANDIDATE'?peer:undefined

  function search(event:FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setExternal(lookup.trim());setSelectedId(undefined);setConfirm(undefined);setStatus(undefined);setError(undefined)
  }

  async function save(decision:Decision) {
    if(!ref||!peer||disabled)return
    setBusy(true);setError(undefined);setStatus(undefined)
    try {
      await post(path,{candidate_id:peer.id,reference_version:ref.version,candidate_version:peer.version,decision})
      setConfirm(undefined)
      setStatus(decision)
      refresh(n=>n+1);onChange()
    }catch(cause){setError(cause);setConfirm(undefined);refresh(n=>n+1)}finally{setBusy(false)}
  }

  return <Dialog title={l('Compară sursele livrării','Сравнить источники доставки')} wide onClose={()=>{if(!busy)onClose()}}>
    <Failure error={error||result.error}/>
    {status&&<p className="notice good" role="status">{status==='DISTINCT'?l('Livrările rămân distincte.','Доставки отмечены как разные.'):
      status==='REOPEN'?l('Comparația a fost redeschisă.','Сравнение снова открыто.'):
      status==='UNLINK'?l('Legătura a fost eliminată.','Связь удалена.'):
      l('Sursa autoritară a fost confirmată.','Основной источник подтверждён.')}</p>}
    {result.loading&&!ref&&<Loading/>}
    {ref&&<div className="stack compact-stack">
      {!result.data?.primary&&<details className="source-overlap-options">
        <summary>{l('Caută în alte surse','Поиск в других источниках')}</summary>
        <form className="source-overlap-search" onSubmit={search}>
          <label className="field">{l('ID extern în altă sursă','Внешний ID в другом источнике')}
            <input value={lookup} maxLength={150} onChange={event=>setLookup(event.target.value)} disabled={busy}/></label>
          <button className="button secondary" disabled={busy}><Search size={16}/>{l('Caută','Найти')}</button>
        </form>
        <label className="check"><input type="checkbox" checked={reviewed} disabled={busy}
          onChange={event=>{setReviewed(event.target.checked);setSelectedId(undefined);setConfirm(undefined)}}/>
          {l('Arată și livrările marcate ca distincte','Показать доставки, отмеченные как разные')}</label>
      </details>}
      {candidate&&result.data!.items.length>1&&<label className="field">{l('Compară cu','Сравнить с')}
        <select disabled={busy} value={candidate.id} onChange={event=>{setSelectedId(event.target.value);setConfirm(undefined);setStatus(undefined);setError(undefined)}}>
          {result.data!.items.map(item=><option key={item.id} value={item.id}>{item.source+' · '+item.external_id+' · '+item.delivery_date}</option>)}
        </select></label>}
      {result.data?.more&&<p className="hint">{l('Sunt și alte rezultate. Caută după ID-ul extern pentru a găsi o livrare anume.',
        'Есть и другие результаты. Найдите нужную доставку по внешнему ID.')}</p>}
      <div className="source-overlap-compare">
        <MatchCard item={ref} heading={linked&&!ref.source_primary_id?l('Sursa autoritară','Основной источник'):l('Livrarea selectată','Выбранная доставка')}/>
        {peer&&<MatchCard item={peer} heading={result.data?.primary?l('Sursa autoritară','Основной источник'):l('Cealaltă sursă','Другой источник')}/>}
      </div>
      {!peer&&!result.loading&&<Empty>{l('Nu am găsit o livrare de comparat. Poți căuta un ID extern din altă sursă.',
        'Подходящих доставок для сравнения нет. Можно искать по внешнему ID в другом источнике.')}</Empty>}
      {peer&&!linked&&!confirm&&<>
        {candidate?.same_id&&<p className="hint">{l('Același ID extern și aceeași cheie de livrare.','Совпадают внешний ID и ключ доставки.')}</p>}
        {candidate?.same_address&&<p className="hint">{l('Adrese similare în aceeași zi.','Похожие адреса в один день.')}</p>}
        {candidate?.reviewed_distinct?<button className="button secondary" disabled={disabled} onClick={()=>void save('REOPEN')}>
          {l('Redeschide comparația','Открыть сравнение снова')}</button>:<>
          {(!peer.can_link||!ref.can_link)&&<p className="hint">{l('O livrare deja alocată, executată sau folosită ca sursă autoritară nu poate fi exclusă prin legare.',
            'Назначенную, выполненную или основную доставку нельзя исключить через привязку.')}</p>}
          <div className="form-actions wrap source-overlap-actions">
            <button className="button secondary" disabled={disabled} onClick={()=>void save('DISTINCT')}>
              {l('Sunt livrări distincte','Это разные доставки')}</button>
            <button className="button secondary" disabled={disabled||!peer.can_link} onClick={()=>setConfirm('KEEP_REFERENCE')}>
              {l('Păstrează livrarea selectată','Оставить выбранную доставку')}</button>
            <button className="button secondary" disabled={disabled||!ref.can_link} onClick={()=>setConfirm('KEEP_CANDIDATE')}>
              {l('Păstrează livrarea din cealaltă sursă','Оставить доставку из другого источника')}</button>
          </div>
        </>}
      </>}
      {peer&&linked&&!confirm&&<div className="form-actions wrap source-overlap-actions">
        <p className="hint">{l('Doar livrarea din sursa autoritară poate intra în planificare.','В планирование попадает только доставка из основного источника.')}</p>
        <button className="button secondary" disabled={disabled} onClick={()=>setConfirm('UNLINK')}>{l('Separă livrările','Разъединить доставки')}</button>
      </div>}
      {confirm&&<>
        <p className="notice warn">{authority?<><Link2 size={16}/><span>
          {l('Adresa, data, rambursul și anularea vor urma sursa','Адрес, дата, наложенный платёж и отмена будут браться из источника')}{' '}
          <strong>{authority.source}</strong>. {l('Cealaltă livrare va fi exclusă din planificare.','Другая доставка будет исключена из планирования.')}
        </span></>:l('După separare, fiecare livrare poate redeveni eligibilă după propriile reguli.',
          'После разъединения каждая доставка может снова попасть в планирование по своим правилам.')}</p>
        <div className="form-actions wrap source-overlap-actions">
          <button className="button secondary" disabled={busy} onClick={()=>setConfirm(undefined)}>{l('Renunță','Отмена')}</button>
          <button className="button primary" disabled={disabled} onClick={()=>void save(confirm)}>{authority?
            l('Confirmă sursa autoritară','Подтвердить основной источник'):l('Confirmă separarea','Подтвердить разъединение')}</button>
        </div>
      </>}
    </div>}
  </Dialog>
}

function MatchCard({item,heading}:{item:MatchDelivery;heading:string}) {
  const {l,locale}=useLanguage()
  const day=new Intl.DateTimeFormat(locale,{dateStyle:'medium',timeZone:'UTC'}).format(new Date(item.delivery_date+'T12:00:00Z'))
  return <section className="source-overlap-card">
    <div className="source-overlap-card-head"><div><h3>{heading}</h3><strong>{item.source}</strong></div>
      <Badge value={item.source_primary_id?'SOURCE_LINKED':item.execution_state==='pending'?item.eligibility_state:item.execution_state}/></div>
    <small>{item.external_id} · {item.delivery_key}</small>
    <p>{item.raw_text}</p>
    <dl>
      <dt>{l('Zi și interval','Дата и окно')}</dt><dd><time dateTime={item.delivery_date}>{day}</time>
        <span className="source-overlap-window">{item.window_start.slice(0,5)}–{item.window_end.slice(0,5)}</span></dd>
      <dt>{l('Greutate','Вес')}</dt><dd>{item.weight_grams===null?'–':formatNumber(item.weight_grams/1000,locale,2)+' kg'}</dd>
      <dt>{l('Ramburs','Наложенный платёж')}</dt><dd>{item.cod_minor===null?'–':money(item.cod_minor,locale,item.currency||'MDL')}</dd>
    </dl>
  </section>
}
