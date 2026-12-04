import {useQuery} from './api'
import {Empty,Failure,formatNumber,Loading,SectionTitle} from './components'
import {label,useLanguage} from './i18n'

type Punctuality={
  delivered_count:number;measured_count:number;on_time_count:number;early_count:number;late_count:number;
  missing_start_count:number;missing_window_count:number;unreliable_time_count:number
}

export function PunctualityReport({query,revision}:{query:string;revision:number}) {
  const {l,locale}=useLanguage()
  const data=useQuery<Punctuality>('/v1/reports/punctuality'+query,revision)
  const report=data.data
  const percent=report?.measured_count?new Intl.NumberFormat(locale,{style:'percent',maximumFractionDigits:1})
    .format(report.on_time_count/report.measured_count):'–'
  const unavailable=report?([
    ['MISSING_START',report.missing_start_count],['MISSING_WINDOW',report.missing_window_count],
    ['UNRELIABLE_TIME',report.unreliable_time_count]
  ] as const).filter(([,count])=>count>0):[]

  return <section className="panel">
    <SectionTitle title={l('Punctualitate','Своевременность')}
      subtitle={l('Orele declarate de curier, comparate cu fereastra din ruta publicată.',
        'Время по отметкам курьера в сравнении с интервалом опубликованного маршрута.')}/>
    <Failure error={data.error}/>
    {data.loading&&!report&&<Loading/>}
    {report&&(report.delivered_count===0?<Empty>{l('Nicio livrare finalizată în ziua selectată.',
      'На выбранную дату нет завершённых доставок.')}</Empty>:<>
      <dl className="report-numbers">
        <div><dt>{label('PUNCTUALITY_ON_TIME',l)}</dt><dd>{percent}</dd>
          {report.measured_count>0&&<small>{formatNumber(report.on_time_count,locale)} / {formatNumber(report.measured_count,locale)}</small>}</div>
        <div><dt>{l('Livrări măsurate / finalizate','Замерено / доставлено')}</dt>
          <dd>{formatNumber(report.measured_count,locale)} / {formatNumber(report.delivered_count,locale)}</dd></div>
        <div><dt>{label('PUNCTUALITY_EARLY',l)}</dt><dd>{formatNumber(report.early_count,locale)}</dd></div>
        <div><dt>{label('PUNCTUALITY_LATE',l)}</dt><dd>{formatNumber(report.late_count,locale)}</dd></div>
      </dl>
      {!!unavailable.length&&<ul className="plain-list punctuality-unavailable">{unavailable.map(([reason,count])=>
        <li key={reason}><span>{label('PUNCTUALITY_'+reason,l)}</span><strong>{formatNumber(count,locale)}</strong></li>)}</ul>}
    </>)}
  </section>
}
