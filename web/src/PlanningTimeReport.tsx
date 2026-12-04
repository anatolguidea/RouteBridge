import {useQuery} from './api'
import {Empty,Failure,formatNumber,Loading,SectionTitle} from './components'
import {useLanguage} from './i18n'

type PlanningTimeRow={
  plan_id:string;published_at:string;started_at:string|null;timezone:string|null;revision:boolean;duration_ms:number|null
}
type PlanningTime={published_count:number;measured_count:number;average_ms:number|null;items:PlanningTimeRow[]}

export function PlanningTimeReport({query,revision,timezone}:{query:string;revision:number;timezone:string}) {
  const {l,locale}=useLanguage()
  const data=useQuery<PlanningTime>('/v1/reports/planning-time'+query,revision)
  const report=data.data
  const duration=(ms:number|null)=>{
    if(ms===null)return '–'
    const seconds=Math.round(ms/1000)
    if(seconds<60)return formatNumber(ms/1000,locale,1)+' '+l('s','с')
    const hours=Math.floor(seconds/3600)
    const minutes=Math.floor(seconds/60)%60
    return hours>0?hours+' '+l('h','ч')+' '+minutes+' '+l('min','мин'):
      minutes+' '+l('min','мин')+' '+seconds%60+' '+l('s','с')
  }
  const at=(iso:string,zone:string|null)=>new Intl.DateTimeFormat(locale,{dateStyle:'short',timeStyle:'medium',
    timeZone:zone||timezone}).format(new Date(iso))
  return <section className="panel"><SectionTitle title={l('Timp de planificare','Время планирования')}
    subtitle={l('De la începerea măsurării până la publicarea planului.','От начала замера до публикации плана.')}/>
    <Failure error={data.error}/>
    {data.loading&&!report&&<Loading/>}
    {report&&<>
      <dl className="report-numbers planning-time-numbers">
        <div><dt>{l('Durată medie','Среднее время')}</dt><dd>{duration(report.average_ms)}</dd></div>
        <div><dt>{l('Planuri măsurate / publicate','Планов с замером / опубликовано')}</dt>
          <dd>{formatNumber(report.measured_count,locale)} / {formatNumber(report.published_count,locale)}</dd></div>
      </dl>
      {report.items.length?<ul className="plain-list planning-time-list">{report.items.map(item=><li key={item.plan_id}>
        <strong>{item.revision?l('Revizie','Новая версия'):l('Plan','План')}</strong>
        <div><small>{l('Început','Начало')}</small>
          {item.started_at?<time dateTime={item.started_at}>{at(item.started_at,item.timezone)}</time>:l('Nemăsurat','Без замера')}</div>
        <div><small>{l('Publicat','Опубликовано')}</small>
          <time dateTime={item.published_at}>{at(item.published_at,item.timezone)}</time></div>
        <div><small>{l('Durată','Длительность')}</small><strong>{duration(item.duration_ms)}</strong></div>
      </li>)}</ul>:<Empty>{l('Niciun plan publicat în ziua selectată.','На выбранную дату нет опубликованных планов.')}</Empty>}
    </>}
  </section>
}
