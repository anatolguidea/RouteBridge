import {useState,type FormEvent} from 'react'
import {ApiError,money,post} from './api'
import {Dialog,Empty,Failure,SectionTitle} from './components'
import {label,useLanguage} from './i18n'
import type {PaymentMethod,Profile} from './types'
import {ScopedDownload} from './ScopedDownload'

export type CashRow={
  id:string;external_id:string;type:string;currency:string;amount_minor:number;actor:string;reason:string|null;
  payment_method:PaymentMethod|null;due_minor:number|null;due_currency:string|null;ledger_revision:number|null;
  collected_minor:number|null;handed_over_minor:number|null;verified_revision:number|null;verified_at:string|null;
  verified_by:string|null;verification_note:string|null;verified_collected_minor:number|null;verified_handed_over_minor:number|null
}
type Collection=CashRow&{ledger_revision:number;collected_minor:number;handed_over_minor:number}
type Selection={row:Collection;mode:'entry'|'verify'|'details';key:string}

function isCollection(row:CashRow):row is Collection {
  return row.type==='COLLECTED'&&row.ledger_revision!=null&&row.collected_minor!=null&&row.handed_over_minor!=null
}

const acceptsHandover=(row:CashRow)=>row.payment_method!=='CARD'&&row.payment_method!=='TRANSFER'

export function CashLedger({items,query,profile,refresh}:{items:CashRow[];query:string;profile:Profile;refresh:()=>void}) {
  const {l,locale}=useLanguage()
  const [selection,setSelection]=useState<Selection|null>(null)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const canEdit=['OWNER','FINANCE'].includes(profile.role)
  const stale=error instanceof ApiError&&['CASH_LEDGER_CHANGED','CASH_ALREADY_VERIFIED'].includes(error.code)
  const dateTime=new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'short',timeZone:profile.timezone})
  function open(row:Collection,mode:Selection['mode']) {
    setSelection({row,mode,key:crypto.randomUUID()})
    setError(undefined)
  }
  async function save(e:FormEvent<HTMLFormElement>) {
    e.preventDefault()
    if(!selection||busy||stale)return
    const form=new FormData(e.currentTarget)
    const {row,mode,key}=selection
    const note=String(form.get('note')||'').trim()
    if(!note)return
    setBusy(true);setError(undefined)
    try {
      const path='/v1/cash/'+row.id
      if(mode==='verify') {
        await post(path+'/verifications',{ledger_revision:row.ledger_revision,collected_minor:row.collected_minor,
          handed_over_minor:row.handed_over_minor,note},key)
      } else {
        await post(path+'/entries',{type:form.get('type'),amount_minor:Number(form.get('amount_minor')),reason:note},key)
      }
      setSelection(null);refresh()
    }catch(e) {
      setError(e)
      if(e instanceof ApiError&&['CASH_LEDGER_CHANGED','CASH_ALREADY_VERIFIED'].includes(e.code))refresh()
    }finally{setBusy(false)}
  }
  const active=selection?.row
  return <section className="panel"><SectionTitle title={l('Registru ramburs','Реестр наложенных платежей')}>
    <ScopedDownload className="button secondary" path={'/v1/reports/cash.csv'+query} name="routebridge-cash.csv">
      {l('Descarcă CSV','Скачать CSV')}
    </ScopedDownload>
  </SectionTitle>
    {items.length?<ul className="plain-list cash-ledger">{items.map(row=>{
      const collected=isCollection(row)
      const reviewed=collected&&row.verified_revision===row.ledger_revision
      return <li key={row.id}>
        <div><strong>{row.external_id}</strong><small>{row.actor}</small></div>
        <div><small>{label(row.type,l)}</small><strong>{money(row.amount_minor,locale,row.currency)}</strong>
          {row.reason&&<small>{row.reason}</small>}</div>
        <div><strong>{label('PAYMENT_'+(row.payment_method||'UNKNOWN'),l)}</strong>
          {collected&&<small>{reviewed?l('Verificat','Проверено'):row.verified_at?
            l('Modificat după verificare','Изменено после проверки'):l('De verificat','Требуется проверка')}</small>}</div>
        {collected&&<div className="row-actions">
          <button className="text-button" onClick={()=>open(row,reviewed?'details':'verify')}>
            {reviewed?l('Vezi verificarea','Посмотреть проверку'):l('Verifică rambursul','Проверить наложенный платёж')}</button>
          {canEdit&&<button className="text-button" onClick={()=>open(row,'entry')}>{l('Adaugă operație','Добавить операцию')}</button>}
        </div>}
      </li>
    })}</ul>:<Empty>{l('Nu sunt încasări în ziua selectată.','В выбранный день платежей нет.')}</Empty>}
    {selection&&active&&<Dialog title={selection.mode==='entry'?l('Înregistrează operația','Оформить операцию'):
      selection.mode==='verify'?l('Verifică rambursul','Проверить наложенный платёж'):l('Verificarea rambursului','Проверка наложенного платежа')}
      onClose={()=>{if(!busy)setSelection(null)}}>
      <Failure error={error}/>
      <p><strong>{active.external_id}</strong> · {label('PAYMENT_'+(active.payment_method||'UNKNOWN'),l)}</p>
      {selection.mode!=='entry'&&<dl className="reconciliation-cash">
        <dt>{l('Ramburs datorat','Сумма к оплате')}</dt><dd>{active.due_minor===null?'–':money(active.due_minor,locale,active.due_currency||active.currency)}</dd>
        <dt>{l('Încasare în registru','Сумма в реестре')}</dt><dd>{money(active.collected_minor,locale,active.currency)}</dd>
        <dt>{l('Numerar predat','Передано наличными')}</dt><dd>{money(active.handed_over_minor,locale,active.currency)}</dd>
      </dl>}
      {selection.mode==='details'&&active.verified_at&&<div className="notice cash-verification-detail">
        <strong>{active.verified_by} · <time dateTime={active.verified_at}>{dateTime.format(new Date(active.verified_at))}</time></strong>
        <p>{active.verification_note}</p>
      </div>}
      {selection.mode!=='details'&&<form className="stack compact-stack" onSubmit={save}>
        {selection.mode==='entry'&&<div className="form-grid">
          <label className="field">{l('Tip operație','Тип операции')}<select name="type" required disabled={busy}>
            <option value=""/>
            {acceptsHandover(active)&&<option value="HANDED_OVER">{l('Predare','Передача')}</option>}
            <option value="CORRECTION">{l('Corecție','Коррекция')}</option>
          </select></label>
          <label className="field">{l('Sumă în unități minore','Сумма в минорных единицах')}
            <input name="amount_minor" type="number" step="1" required disabled={busy}/></label>
        </div>}
        <label className="field">{selection.mode==='entry'?l('Justificare','Основание'):l('Ce ai verificat','Что проверено')}
          <textarea name="note" required maxLength={300} disabled={busy||stale}/></label>
        <div className="form-actions"><button className="button primary" disabled={busy||stale}>
          {selection.mode==='entry'?l('Salvează','Сохранить'):l('Confirmă verificarea','Подтвердить проверку')}</button></div>
      </form>}
    </Dialog>}
  </section>
}
