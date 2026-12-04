import {useState,type FormEvent} from 'react'
import {addDays,money,useQuery} from './api'
import {Empty,Failure,formatNumber,Loading,SectionTitle} from './components'
import {useLanguage} from './i18n'
import {ScopedDownload} from './ScopedDownload'

type IndicatorRow={
  days:number;published_days:number;used_days:number;published_plans:number;loaded_routes:number;
  planned_stops:number;planned_routes:number;planned_meters_per_stop:number|null;attempts:number;successful_attempts:number;
  success_ratio:number|null;distance_routes:number;distance_delivered:number;measured_meters_per_delivery:number|null;
  cost_routes:number;cost_delivered:number;cost_minor_per_delivery:number|null
}
type IndicatorReport={currency:string;from:string;through:string;totals:IndicatorRow;days:(IndicatorRow&{date:string})[]}

export function PilotIndicators({date,revision}:{date:string;revision:number}) {
  const {l,locale}=useLanguage()
  const [from,setFrom]=useState(()=>addDays(date,-13))
  const [through,setThrough]=useState(date)
  const [selected,setSelected]=useState(()=>({from:addDays(date,-13),through:date}))
  const query='?'+new URLSearchParams(selected)
  const data=useQuery<IndicatorReport>('/v1/reports/pilot-indicators'+query,revision)
  const report=data.data
  const metrics=report?.totals
  const liveDays=report?.days.filter(day=>day.published_plans>0||day.loaded_routes>0)
  const number=(value:number)=>formatNumber(value,locale)
  const km=(meters:number|null)=>meters===null?'–':formatNumber(meters/1000,locale,2)+' '+l('km','км')
  const dateFormat=new Intl.DateTimeFormat(locale,{dateStyle:'medium',timeZone:'UTC'})
  const dateValue=(value:string)=>new Date(value+'T12:00:00Z')

  function apply(event:FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setSelected({from,through})
  }

  return <div className="stack">
    <section className="panel"><SectionTitle title={l('Indicatori pe perioadă','Показатели за период')}>
      {report&&<ScopedDownload className="button secondary" path={'/v1/reports/pilot-indicators.csv'+query} name="routebridge-indicatori.csv">
        {l('Descarcă CSV','Скачать CSV')}
      </ScopedDownload>}
    </SectionTitle>
      <form className="panel-pad pilot-period-form" onSubmit={apply}>
        <label className="field">{l('Prima zi','Начальная дата')}
          <input type="date" value={from} onChange={event=>setFrom(event.target.value)} required/>
        </label>
        <label className="field">{l('Ultima zi inclusă','Последняя дата включительно')}
          <input type="date" value={through} min={from||undefined} max={from?addDays(from,30):undefined}
            onChange={event=>setThrough(event.target.value)} required/>
        </label>
        <button className="button primary" disabled={data.loading}>{l('Aplică perioada','Применить период')}</button>
      </form>
      <Failure error={data.error}/>
      {data.loading&&<Loading/>}
      {report&&metrics&&<>
        <p className="panel-pad hint pilot-range-label">{l('Perioada afișată','Показанный период')} ·{' '}
          {dateFormat.formatRange(dateValue(report.from),dateValue(report.through))}</p>
        <dl className="report-numbers pilot-indicator-numbers">
          <div><dt>{l('Zile cu publicări','Дней с публикациями')}</dt><dd>{number(metrics.published_days)} / {number(metrics.days)}</dd></div>
          <div><dt>{l('Zile cu rute încărcate','Дни с погрузкой')}</dt><dd>{number(metrics.used_days)} / {number(metrics.days)}</dd></div>
          <div><dt>{l('Rată de reușită','Доля успешных попыток')}</dt><dd>{metrics.success_ratio===null?'–':
            new Intl.NumberFormat(locale,{style:'percent',maximumFractionDigits:1}).format(metrics.success_ratio)}</dd>
            <small>{number(metrics.successful_attempts)} / {number(metrics.attempts)} {l('tentative','попыток')}</small></div>
        </dl>
      </>}
    </section>
    {report&&metrics&&<>
      <section className="panel"><SectionTitle title={l('Cost și distanță per livrare','Стоимость и расстояние на доставку')}/>
        <dl className="report-numbers pilot-indicator-numbers">
          <div><dt>{l('Cost observat / livrare reușită','Фактическая стоимость / успешная доставка')}</dt>
            <dd>{metrics.cost_minor_per_delivery===null?'–':money(metrics.cost_minor_per_delivery,locale,report.currency)}</dd>
            <small>{l('Livrări','Доставки')} {number(metrics.cost_delivered)} · {l('Rute cu cost','Маршруты с расходами')} {number(metrics.cost_routes)}</small></div>
          <div><dt>{l('Distanță observată / livrare reușită','Фактическое расстояние / успешная доставка')}</dt>
            <dd>{km(metrics.measured_meters_per_delivery)}</dd>
            <small>{l('Livrări','Доставки')} {number(metrics.distance_delivered)} · {l('Rute măsurate','Измеренные маршруты')} {number(metrics.distance_routes)}</small></div>
          <div><dt>{l('Distanță estimată / oprire planificată','Расчётное расстояние / плановая остановка')}</dt>
            <dd>{km(metrics.planned_meters_per_stop)}</dd>
            <small>{l('Opriri','Остановки')} {number(metrics.planned_stops)} · {l('Rute','Маршруты')} {number(metrics.planned_routes)}</small></div>
        </dl>
      </section>
      <section className="panel"><SectionTitle title={l('Activitate pe zile','Активность по дням')}/>
        {liveDays?.length?<ul className="plain-list pilot-days">{liveDays.map(day=><li key={day.date}>
          <strong><time dateTime={day.date}>{dateFormat.format(dateValue(day.date))}</time></strong>
          <div><small>{l('Planuri publicate','Опубликованные планы')}</small><span>{number(day.published_plans)}</span></div>
          <div><small>{l('Rute încărcate','Маршруты с погрузкой')}</small><span>{number(day.loaded_routes)}</span></div>
          <div><small>{l('Reușite / tentative','Успешные / попытки')}</small>
            <span>{number(day.successful_attempts)} / {number(day.attempts)}</span></div>
        </li>)}</ul>:<Empty>{l('Nicio publicare în perioada selectată.','За выбранный период публикаций нет.')}</Empty>}
      </section>
    </>}
  </div>
}
