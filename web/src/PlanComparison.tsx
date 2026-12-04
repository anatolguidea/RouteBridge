import {useState} from 'react'
import {useQuery,money} from './api'
import {Failure,SectionTitle,formatNumber} from './components'
import {useLanguage} from './i18n'

type PlanOption={id:string;created_at:string;published_at:string|null;routes:number}
type Summary={distance_meters:number;duration_seconds:number;stops:number;cost_scaled:number}
type Compared={baseline:Summary;proposal:Summary;distance_difference_meters:number;distance_difference_percent:number|null;
  cost_difference_scaled:number;cost_scale:number;currency:string}

export function PlanComparison({query,revision}:{query:string;revision:number}) {
  const {l,locale}=useLanguage()
  const plans=useQuery<{items:PlanOption[]}>('/v1/reports/comparable-plans'+query,revision)
  const [baseline,setBaseline]=useState('')
  const [proposal,setProposal]=useState('')
  const choices=plans.data?.items||[]
  const result=useQuery<Compared>(baseline&&proposal&&baseline!==proposal&&choices.some(p=>p.id===baseline)&&choices.some(p=>p.id===proposal)
    ? '/v1/reports/plan-comparison?baseline='+baseline+'&proposal='+proposal : null,revision)
  const describe=(item:PlanOption)=>new Intl.DateTimeFormat(locale,{hour:'2-digit',minute:'2-digit'}).format(new Date(item.created_at))
    +' · '+item.id.slice(0,8)+' · '+item.routes+' '+l('rute','маршрутов')
  const number=(meters:number)=>formatNumber(meters/1000,locale,2)+' km'
  return <section className="panel">
    <SectionTitle title={l('Compară planuri','Сравнение планов')} subtitle={l('Aceeași flotă, aceleași opriri și aceeași matrice rutieră.','Тот же автопарк, те же остановки и та же дорожная матрица.')}/>
    <div className="panel-pad stack compact-stack">
      <Failure error={plans.error||result.error}/>
      {choices.length<2?<p className="subtle">{l('Sunt necesare două calcule fezabile pentru ziua selectată.','Для выбранного дня нужны два допустимых плана.')}</p>:
        <div className="form-grid">
          <label className="field">{l('Plan de referință','Базовый план')}<select value={baseline} onChange={e=>setBaseline(e.target.value)}>
            <option value="">{l('Selectează','Выберите')}</option>
            {choices.filter(item=>item.id!==proposal).map(item=><option key={item.id} value={item.id}>{describe(item)}</option>)}
          </select></label>
          <label className="field">{l('Propunere','Предложение')}<select value={proposal} onChange={e=>setProposal(e.target.value)}>
            <option value="">{l('Selectează','Выберите')}</option>
            {choices.filter(item=>item.id!==baseline).map(item=><option key={item.id} value={item.id}>{describe(item)}</option>)}
          </select></label>
        </div>}
      {result.data&&<div className="table-scroll"><table><thead>
        <tr><th>{l('Indicator planificat','Плановый показатель')}</th><th>{l('Referință','Базовый')}</th><th>{l('Propunere','Предложение')}</th><th>{l('Diferență','Разница')}</th></tr>
      </thead><tbody>
        <tr><th scope="row">{l('Distanță','Расстояние')}</th><td>{number(result.data.baseline.distance_meters)}</td>
          <td>{number(result.data.proposal.distance_meters)}</td><td>{number(result.data.distance_difference_meters)}
            {result.data.distance_difference_percent!==null?' ('+formatNumber(result.data.distance_difference_percent,locale,2)+'%)':''}</td></tr>
        <tr><th scope="row">{l('Cost','Стоимость')}</th><td>{money(result.data.baseline.cost_scaled/result.data.cost_scale,locale,result.data.currency)}</td>
          <td>{money(result.data.proposal.cost_scaled/result.data.cost_scale,locale,result.data.currency)}</td>
          <td>{money(result.data.cost_difference_scaled/result.data.cost_scale,locale,result.data.currency)}</td></tr>
      </tbody></table></div>}
    </div>
  </section>
}
