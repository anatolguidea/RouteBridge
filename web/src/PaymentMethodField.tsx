import {label,useLanguage} from './i18n'
import type {PaymentMethod} from './types'

const methods:PaymentMethod[]=['CASH','CARD','TRANSFER']

export function PaymentMethodField({value,onChange,disabled}:{value:PaymentMethod|'';
  onChange:(value:PaymentMethod|'')=>void;disabled?:boolean}) {
  const {l}=useLanguage()
  return <label className="field">{l('Modalitatea de plată','Способ оплаты')}
    <select value={value} onChange={e=>onChange(e.target.value as PaymentMethod|'')} disabled={disabled}>
      <option value="">{l('Alege modalitatea','Выберите способ')}</option>
      {methods.map(method=><option key={method} value={method}>{label('PAYMENT_'+method,l)}</option>)}
    </select>
  </label>
}
