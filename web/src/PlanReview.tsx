import {displayTime,money} from './api'
import {formatNumber,SectionTitle} from './components'
import {label,useLanguage} from './i18n'
import type {Plan,PlanStopLabel} from './types'
import {ROUTE_COLORS} from './cartography'

const COST_SCALE=3000

export function PlanReview({plan,names,labels,timezone}:{plan:Plan;names:Map<string,string>;
  labels:Map<string,PlanStopLabel>;timezone:string}) {
  const {l,locale}=useLanguage()
  if(!plan.result)return null
  const {routes,unassigned}=plan.result
  const stops=new Map(plan.snapshot.stops.map(stop=>[stop.id,stop]))
  const vehicles=new Map(plan.snapshot.vehicles.map(vehicle=>[vehicle.id,vehicle]))
  const zone=plan.snapshot.timezone||timezone
  const start=Date.parse(plan.snapshot.horizon_start_utc)
  const time=(seconds:number)=>displayTime(new Date(start+seconds*1000).toISOString(),locale,zone)
  const kilograms=(grams:number)=>formatNumber(grams/1000,locale,3)
  const weightUnit=l('kg','кг')
  const weight=(grams:number)=>kilograms(grams)+' '+weightUnit
  const volume=(cm3:number)=>formatNumber(cm3/1000000,locale,3)+' m³'
  const distance=(meters:number)=>formatNumber(meters/1000,locale,1)+' '+l('km','км')
  const cost=(scaled:number)=>money(scaled/COST_SCALE,locale)
  function duration(seconds:number) {
    const minutes=Math.round(seconds/60)
    const hours=Math.floor(minutes/60)
    const unit=l('min','мин')
    if(seconds>0&&seconds<60)return '< 1 '+unit
    if(hours)return hours+' '+l('h','ч')+(minutes%60?' '+minutes%60+' '+unit:'')
    return minutes+' '+unit
  }
  const totals=routes.reduce((sum,route)=>({
    stops:sum.stops+route.stops.length,meters:sum.meters+route.distance_meters,
    seconds:sum.seconds+route.duration_seconds,scaled:sum.scaled+route.cost_scaled
  }),{stops:0,meters:0,seconds:0,scaled:0})
  const penalty=plan.result.omission_penalty_scaled||0
  return <>
    {!!routes.length&&<section className="panel">
      <SectionTitle title={l('Verificarea planului','Проверка плана')}
        subtitle={[plan.snapshot.review?.depot_name,zone!==timezone?zone:undefined].filter(Boolean).join(' · ')||undefined}/>
      <dl className="plan-summary">
        <div><dt>{l('Opriri alocate','Назначено остановок')}</dt><dd>{totals.stops} / {plan.snapshot.stops.length}</dd></div>
        <div><dt>{l('Cost estimat','Расчётная стоимость')}</dt><dd>{cost(totals.scaled)}</dd></div>
        <div><dt>{l('Distanță totală','Общее расстояние')}</dt><dd>{distance(totals.meters)}</dd></div>
        <div><dt>{l('Durată cumulată','Суммарное время')}</dt><dd>{duration(totals.seconds)}</dd></div>
      </dl>
      {!!plan.result.schedule_savings_scaled&&<p className="plan-penalty">
        {l('Economie estimată prin reducerea așteptării','Расчётная экономия за счёт сокращения ожидания')} {cost(plan.result.schedule_savings_scaled)}
      </p>}
      {penalty>0&&<p className="plan-penalty">
        {l('Penalizare pentru omisiuni în calcul','Штраф за пропуски в расчёте')} {cost(penalty)}
      </p>}
    </section>}
    {routes.map((route,index)=>{
      const vehicle=vehicles.get(route.vehicle)
      const visits=route.stops.flatMap(visit=>{
        const input=stops.get(visit.id)
        return input?[{visit,input}]:[]
      })
    const loaded=visits.filter(({input})=>!input.activity_type)
    const departureWeight=loaded.reduce((sum,{input})=>sum+input.grams,0)
    const volumeKnown=visits.length===route.stops.length&&loaded.every(({input})=>input.volume_cm3!=null)
    const departureVolume=volumeKnown?loaded.reduce((sum,{input})=>sum+(input.volume_cm3??0),0):null
    let remaining=departureWeight
      return <section className="panel plan-route-review" key={route.vehicle}>
        <SectionTitle title={names.get(route.vehicle)||l('Rută','Маршрут')}
          subtitle={time(route.start)+'–'+time(route.end)+' · '+duration(route.duration_seconds)}>
          <span className="small-label"><i className="map-dot" style={{background:ROUTE_COLORS[index%ROUTE_COLORS.length]}}/>
            {cost(route.cost_scaled)}</span>
        </SectionTitle>
        <dl className="plan-route-details">
          <div><dt>{l('Încărcătură la plecare','Груз при выезде')}</dt>
            <dd>{vehicle?kilograms(departureWeight)+' / '+weight(vehicle.capacity_grams):weight(departureWeight)}</dd></div>
          <div><dt>{l('Volum la plecare','Объём при выезде')}</dt><dd>{departureVolume===null?l('Necunoscut','Не указан'):volume(departureVolume)}
            {vehicle?.capacity_cm3!=null&&' / '+volume(vehicle.capacity_cm3)}</dd></div>
          <div><dt>{l('Încărcare la depozit','Погрузка на складе')}</dt><dd>{duration(vehicle?.loading_seconds??plan.snapshot.depot.loading_seconds)}</dd></div>
          <div><dt>{l('Distanță','Расстояние')}</dt><dd>{distance(route.distance_meters)}</dd></div>
          {!!vehicle?.break_seconds&&<div><dt>{l('Pauză în tură','Перерыв в смене')}</dt>
            <dd>{time(vehicle.break_start)}–{time(vehicle.break_start+vehicle.break_seconds)}</dd></div>}
        </dl>
        <ol className="plan-stop-list">
          {visits.map(({visit,input},position)=>{
            remaining+=(input.activity_type==='pickup'?1:-1)*input.grams
            const reference=labels.get(visit.id)
            const endsInWindow=reference?.window_rule==='service_end'
            const windowEnd=input.latest+(endsInWindow?input.service_seconds:0)
            const windowLabel=endsInWindow?l('Fereastră cu finalizare','Окно с завершением')
              :l('Fereastră de începere','Окно начала обслуживания')
            return <li key={visit.id}>
              <span className="stop-number">{position+1}</span>
              <div className="plan-stop-address">
                <strong>{reference?.raw_text||reference?.external_id||visit.id}</strong>
                {!!reference?.raw_text&&<small>{reference.external_id}</small>}
                {!input.required&&<small>{l('Oprire opțională','Необязательная остановка')}</small>}
              </div>
              <dl>
                <div><dt>{l('Serviciu planificat','Плановое обслуживание')}</dt>
                  <dd>{time(visit.eta)}–{time(visit.service_end)}</dd></div>
                <div><dt>{windowLabel}</dt><dd>{time(input.earliest)}–{time(windowEnd)}</dd></div>
                <div><dt>{l('Rămas după oprire','Остаток груза')}</dt><dd>{weight(remaining)}</dd></div>
              </dl>
            </li>
          })}
        </ol>
      </section>
    })}
    {!!unassigned.length&&<section className="panel"><SectionTitle title={l('Opriri nealocate','Неназначенные остановки')}/>
      <ul className="plain-list plan-unassigned">{unassigned.map(item=>{
        const activity=stops.get(item.id)?.activity_type
        const kind=activity==='pickup'?l('Ridicare','Забор'):activity==='dropoff'?l('Predare','Доставка'):null
        return <li key={item.id}><div className="plan-stop-address"><strong>{labels.get(item.id)?.external_id||item.id}</strong>
          {kind&&<small>{kind}</small>}</div><span>{label(item.reason,l)}</span></li>
      })}</ul>
    </section>}
  </>
}
