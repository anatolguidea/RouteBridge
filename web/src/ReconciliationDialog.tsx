import {useState,type FormEvent} from 'react'
import {ChevronDown} from 'lucide-react'
import {displayTime,money,post,useQuery} from './api'
import {Badge,Dialog,Failure,Loading} from './components'
import {label,useLanguage} from './i18n'
import {PaymentMethodField} from './PaymentMethodField'
import type {PaymentMethod} from './types'

type Review={event_type:string;event_code:string;received_at:string;occurred_at:string|null;reported_reason:string|null;
  delivery_version:number|null;address:string|null;delivery_state:string|null;due_minor:number|null;due_currency:string|null;
  reported_cash_minor:number|null;reported_currency:string|null;cash_confirmation_required:boolean;block_code:string|null;
  disposition:string|null;note:string|null;confirmed_cash_minor:number|null;confirmed_currency:string|null;
  reported_payment_method:PaymentMethod|null;confirmed_payment_method:PaymentMethod|null}

function minorUnits(value:string) {
  const amount=value.trim().match(/^(\d{1,10})(?:[.,](\d{1,2}))?$/)
  if(!amount)return null
  const total=Number(amount[1])*100+Number((amount[2]||'').padEnd(2,'0'))
  return total<=100_000_000_000?total:null
}

export function ReconciliationDialog({id,timezone,canChange,onClose,onSaved}:{id:string;timezone:string;canChange:boolean;
  onClose:()=>void;onSaved:()=>void}) {
  const {l,locale}=useLanguage()
  const [decision,setDecision]=useState('')
  const [note,setNote]=useState('')
  const [confirmResult,setConfirmResult]=useState(false)
  const [cash,setCash]=useState('')
  const [currency,setCurrency]=useState('')
  const [method,setMethod]=useState<PaymentMethod|''>('')
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const [revision,refresh]=useState(0)
  const path='/v1/dispatch/reconciliation/'+id+'/review'
  const details=useQuery<Review>(path,revision)
  const event=details.data
  const canApply=!!event&&!event.block_code
  const needsCash=decision==='APPLIED'&&!!event?.cash_confirmation_required
  const actual=minorUnits(cash)
  const actualCurrency=currency.trim().toUpperCase()
  const terminal=!!event?.disposition&&(event.disposition!=='ESCALATED'||!canApply)
  const valid=!terminal&&!!event&&!details.loading&&!details.error&&!!decision&&!!note.trim()&&
    (decision!=='APPLIED'||(canApply&&confirmResult&&(!needsCash||
      (actual!==null&&(actual===0||!!method&&/^[A-Z]{3}$/.test(actualCurrency))))))
  const timestamp=new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'short',timeZone:timezone})
  async function save(submit:FormEvent<HTMLFormElement>) {
    submit.preventDefault()
    if(!valid||!canChange||busy||!event)return
    setBusy(true);setError(undefined)
    try {
      await post(path,{disposition:decision,note:note.trim(),...(decision==='APPLIED'?
        {delivery_version:event.delivery_version,confirm_result:confirmResult,...(needsCash?{cash_minor:actual,
          ...(actual!==null&&actual>0?{currency:actualCurrency,payment_method:method}:{})}:{})}:{})})
      onSaved()
    }catch(error){setError(error);setConfirmResult(false);refresh(n=>n+1)}finally{setBusy(false)}
  }
  return <Dialog title={l('Revizuiește evenimentul','Проверить событие')} onClose={()=>{if(!busy)onClose()}}>
    <Failure error={error||details.error}/>
    {details.loading&&!event&&<Loading/>}
    {event&&<>
      <div className="reconciliation-context">
        <div className="proof-file-line"><strong>{label(event.event_type.toLowerCase(),l)}</strong>
          {event.disposition&&<Badge value={event.disposition}/>}</div>
        {event.address&&<p>{event.address}</p>}
        <p className="hint">{label(event.event_code,l)}</p>
        {event.occurred_at&&<p className="hint">{l('Ora curierului','Время у курьера')} · {timestamp.format(new Date(event.occurred_at))}</p>}
        <p className="hint">{l('Primit în sistem','Получено системой')} · {displayTime(event.received_at,locale,timezone)}</p>
        {event.reported_reason&&<p>{event.reported_reason}</p>}
        {(event.reported_cash_minor!==null||event.due_minor!==null||event.confirmed_cash_minor!==null)&&
          <dl className="reconciliation-cash">
            <dt>{l('Ramburs datorat','Сумма к оплате')}</dt><dd>{event.due_minor===null?'–':money(event.due_minor,locale,event.due_currency||'MDL')}</dd>
            <dt>{l('Declarat de curier','Указано курьером')}</dt><dd>{event.reported_cash_minor===null?'–':money(event.reported_cash_minor,locale,event.reported_currency||event.due_currency||'MDL')}</dd>
            {event.reported_payment_method&&<><dt>{l('Modalitate declarată','Указанный способ')}</dt>
              <dd>{label('PAYMENT_'+event.reported_payment_method,l)}</dd></>}
            {event.confirmed_cash_minor!==null&&<><dt>{l('Încasare verificată','Проверено и получено')}</dt>
              <dd>{money(event.confirmed_cash_minor,locale,event.confirmed_currency||event.due_currency||'MDL')}</dd></>}
            {event.confirmed_payment_method&&<><dt>{l('Modalitate verificată','Проверенный способ')}</dt>
              <dd>{label('PAYMENT_'+event.confirmed_payment_method,l)}</dd></>}
          </dl>}
      </div>
      {event.note&&<p className="notice">{event.note}</p>}
      {!terminal&&<form className="stack compact-stack" onSubmit={save}>
        <label className="field">{l('Rezoluție','Решение')}
          <span className="select-with-chevron">
            <select value={decision} disabled={busy} aria-describedby={event.block_code?'reconciliation-block':undefined}
              onChange={e=>{setDecision(e.target.value);setConfirmResult(false)}}>
              <option value="">{l('Alege rezoluția','Выберите решение')}</option>
              {!event.disposition&&['DOCUMENTED','DUPLICATE','ESCALATED'].map(value=><option key={value} value={value}>{label(value,l)}</option>)}
              {canApply&&<option value="APPLIED">{l('Aplică rezultatul verificat','Применить проверенный результат')}</option>}
            </select>
            <ChevronDown size={16} aria-hidden="true"/>
          </span>
        </label>
        {event.block_code&&<p className="hint" id="reconciliation-block">{event.block_code==='PICKUP_REQUIRED'
          ?l('Verifică și aplică mai întâi ridicarea.','Сначала проверьте и подтвердите забор отправления.')
          :label(event.block_code,l)}</p>}
        {decision==='APPLIED'&&<>
          <label className="check"><input type="checkbox" checked={confirmResult} onChange={e=>setConfirmResult(e.target.checked)} disabled={busy}/>
            {l('Am verificat rezultatul raportat la această oprire.','Я проверил результат по этой остановке.')}</label>
          {needsCash&&<div className="reconciliation-payment">
            <label className="field">{l('Sumă încasată verificată','Проверенная полученная сумма')}
              <input inputMode="decimal" autoComplete="off" value={cash} onChange={e=>setCash(e.target.value)} maxLength={13} disabled={busy}/></label>
            <label className="field">{l('Monedă','Валюта')}
              <input value={currency} onChange={e=>setCurrency(e.target.value.toUpperCase())} maxLength={3}
                placeholder={event.due_currency||event.reported_currency||'MDL'} disabled={busy||actual===0}/></label>
            {actual!==null&&actual>0&&<PaymentMethodField value={method} onChange={setMethod} disabled={busy}/>}
            <p className="hint">{l('Introdu 0 dacă ai verificat că nu s-a încasat nimic.','Введите 0, если проверили, что оплаты не было.')}</p>
          </div>}
        </>}
        <label className="field">{l('Observație','Примечание')}<textarea value={note} maxLength={500} disabled={busy} onChange={e=>setNote(e.target.value)}/></label>
        <div className="form-actions"><button className="button primary" disabled={busy||!canChange||!valid}>
          {decision==='APPLIED'?l('Confirmă rezultatul','Подтвердить результат'):l('Salvează rezoluția','Сохранить решение')}</button></div>
      </form>}
    </>}
  </Dialog>
}
