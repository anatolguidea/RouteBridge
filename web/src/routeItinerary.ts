import {displayTime,money} from './api'
import {downloadFile} from './download'
import {label,type Language,type L} from './i18n'
import type {Route,Stop} from './types'

const styles=`
  * { box-sizing:border-box }
  body { max-width:46rem;margin:auto;padding:1.25rem;color:#17243a;background:white;
    font:1rem/1.45 system-ui,sans-serif;overflow-wrap:anywhere }
  h1,h2,h3,p,dl,dd { margin:0 }
  h1 { font-size:1.7rem;line-height:1.15 }
  h2 { font-size:1.2rem;margin-top:1.4rem }
  h3 { font-size:1rem }
  header p { margin-top:.38rem }
  dl { display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:.6rem 1.1rem;margin:.9rem 0 }
  dt { color:#44536b;font-size:.85rem }
  dd,time { font-variant-numeric:tabular-nums }
  ol { margin:.35rem 0 0;padding-inline-start:1.65rem }
  li { border-top:1px solid #c7d0df;padding:.64rem 0;break-inside:avoid }
  li::marker { font-weight:650 }
  li header { display:flex;justify-content:space-between;gap:.5rem;align-items:baseline }
  time { flex:none;font-weight:650 }
  li p { margin-top:.2rem }
  .state { font-weight:650 }
  .note { color:#44536b;font-size:.88rem }
  @page { margin:14mm }
  @media print {
    body { max-width:none;padding:0;font-size:10.5pt;color:black }
    h2 { break-after:avoid }
  }
`

type StopDetails={status:string;visit:boolean}

export function downloadItinerary(route:Route,{receivedAt,timezone,language,locale,l,demo,stopDetails}:{
  receivedAt:number;timezone:string;language:Language;locale:string;l:L;demo:boolean;stopDetails:(stop:Stop)=>StopDetails
}) {
  const title=l('Itinerar de rezervă','Резервный маршрут')
  const file=document.implementation.createHTMLDocument(title+' · RouteBridge')
  file.documentElement.lang=language
  const charset=file.createElement('meta')
  charset.setAttribute('charset','utf-8')
  const viewport=file.createElement('meta')
  viewport.name='viewport';viewport.content='width=device-width, initial-scale=1'
  const csp=file.createElement('meta')
  csp.httpEquiv='Content-Security-Policy'
  csp.content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'"
  file.head.prepend(charset,viewport,csp)

  function add<K extends keyof HTMLElementTagNameMap>(parent:HTMLElement,tag:K,text?:string) {
    const element=file.createElement(tag)
    if(text!==undefined)element.textContent=text
    parent.append(element)
    return element
  }

  add(file.head,'style',styles)
  const date=new Intl.DateTimeFormat(locale,{dateStyle:'medium',timeZone:'UTC'}).format(new Date(route.route_date+'T12:00:00Z'))
  const dateTime=new Intl.DateTimeFormat(locale,{dateStyle:'medium',timeStyle:'short',timeZone:timezone})
  const main=add(file.body,'main')
  const header=add(main,'header')
  add(header,'h1',title)
  add(header,'p',date+' · '+route.plate+(demo?' · '+l('Date demonstrative','Демонстрационные данные'):''))
  const metadata=add(header,'dl')
  for(const [name,value] of [
    [l('ID rută','ID маршрута'),route.id],[l('Versiunea rutei','Версия маршрута'),String(route.version)],
    [l('ID plan','ID плана'),route.plan_id],[l('Revizia planului','Редакция плана'),route.plan_revision?.toString()],
    [l('Starea rutei','Статус маршрута'),label(route.state,l)],[l('Fus orar','Часовой пояс'),timezone],
    [l('Date primite','Данные получены'),dateTime.format(receivedAt)]
  ]) {
    if(value===undefined)continue
    const entry=add(metadata,'div')
    add(entry,'dt',name);add(entry,'dd',value)
  }
  add(header,'p',l('Copia folosește ultima rută disponibilă pe acest dispozitiv. Pentru actualizări, verifică ruta în aplicație sau cu dispecerul.',
    'Копия использует последний доступный маршрут с этого устройства. Уточняйте изменения в приложении или у диспетчера.')).className='note'
  add(main,'h2',l('Opriri','Остановки'))
  const stops=add(main,'ol')
  for(const stop of route.stops) {
    const detail=stopDetails(stop)
    const item=add(stops,'li')
    item.value=stop.position
    const heading=add(item,'header')
    add(heading,'h3',stop.raw_text)
    const eta=add(heading,'time',displayTime(stop.eta,locale,timezone))
    eta.dateTime=stop.eta
    add(item,'p',detail.status).className='state'
    if(detail.visit) {
      add(item,'p',stop.lat.toFixed(6)+', '+stop.lon.toFixed(6)).className='note'
      if(stop.contact_name||stop.phone)add(item,'p',[stop.contact_name,stop.phone].filter(Boolean).join(' · '))
      if(stop.instructions)add(item,'p',stop.instructions)
      if(stop.cod_minor!==null&&stop.cod_minor>0)add(item,'p',l('Ramburs','Наложенный платёж')+' '+money(stop.cod_minor,locale,stop.currency||'MDL'))
    }
  }

  const name=`routebridge-${route.route_date}-${route.id}-v${route.version}.html`
  downloadFile(new Blob(['<!doctype html>\n',file.documentElement.outerHTML],{type:'text/html;charset=utf-8'}),name)
}
