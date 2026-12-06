import {lazy,Suspense,useEffect,useMemo,useState} from 'react'
import {Activity,AlertTriangle,ChevronDown,ChevronRight,CircleCheck,ClipboardList,LayoutGrid,Link2,LogOut,MapPin,
  Menu,Package,RefreshCw,Route as RouteIcon,Settings2,Truck,Upload,Users,Waypoints} from 'lucide-react'
import {dateToday,post,useQuery} from './api'
import {Brand,DateControl,LanguageSelect} from './Brand'
import {Dialog,Empty,Failure,formatNumber,Loading,SectionTitle} from './components'
import {PIN_COLOR,ROUTE_COLORS} from './cartography'
import {label,useLanguage,type Language} from './i18n'
import type {Delivery,Fleet,Overview,Profile,Route,RouteReplacement} from './types'
import type {MapItem} from './MapView'
import {FileImportDialog,Deliveries,PinDialog} from './DeliveryViews'
import {Planning} from './Planning'
import {Dispatch} from './Dispatch'
import {Connections,FleetPage,ReportPage,SyncPage} from './Settings'
import {SourceFreshnessNotice,useSourceFreshness} from './SourceFreshnessNotice'
import {TeamPage} from './TeamPage'
import {CompanySettingsPage} from './CompanySettingsPage'
import type {SourceMatchesSummary} from './SourceOverlapDialog'

const MapView=lazy(()=>import('./MapView'))
const views=['overview','deliveries','planning','dispatch','fleet','team','settings','connections','sync','reports'] as const
type View=typeof views[number]
const isView=(key:string):key is View=>views.some(v=>v===key)
function currentView():View {
  const key=location.hash.slice(1)
  return isView(key)?key:'overview'
}

export function Workspace({profile,language,onLanguage,onLogout,onProfileChange}:{profile:Profile;language:Language;
  onLanguage:(language:Language)=>void;onLogout:()=>void;onProfileChange:()=>void}) {
  const {l}=useLanguage()
  const [view,setView]=useState(currentView)
  const [date,setDate]=useState(()=>dateToday(profile.timezone))
  const [revision,setRevision]=useState(0)
  const [importing,setImporting]=useState(false)
  const [selected,setSelected]=useState<Delivery|null>(null)
  const [routeRevision,setRouteRevision]=useState<(RouteReplacement&{day:string})|null>(null)
  const [working,setWorking]=useState(false)
  const [tenantError,setTenantError]=useState<unknown>()
  const [menu,setMenu]=useState(false)
  const refresh=()=>setRevision(r=>r+1)
  useEffect(()=>{
    const handler=()=>setView(currentView())
    addEventListener('hashchange',handler)
    return ()=>removeEventListener('hashchange',handler)
  },[])
  const go=(next:View)=>{location.hash=next;setView(next);setMenu(false)}
  const replacement=routeRevision?.day===date?routeRevision:undefined
  function finishRevision(){
    setRouteRevision(null);refresh();go('dispatch')
  }
  const groups=[
    {title:l('Operațiuni','Операции'),links:[
      ['overview',l('Dispecerat','Диспетчерская'),LayoutGrid],['deliveries',l('Livrări','Доставки'),Package],
      ['planning',l('Planificare','Планирование'),RouteIcon],['dispatch',l('Execuție','Исполнение'),Activity],
      ['fleet',l('Flotă și ture','Автопарк и смены'),Truck]
    ] as const},
    {title:l('Administrare','Управление'),links:[
      ['team',l('Echipă','Команда'),Users],['settings',l('Setări firmă','Настройки компании'),Settings2],
      ['connections',l('Conexiuni','Подключения'),Link2],['sync',l('Sincronizare','Синхронизация'),RefreshCw],
      ['reports',l('Rapoarte','Отчёты'),ClipboardList]
    ] as const}]
  const query='?date='+date
  const canManageCompany=profile.role==='OWNER'||profile.role==='ADMIN'
  const allowed=(candidate:View)=>(candidate!=='team'||profile.role==='OWNER')&&(candidate!=='settings'||canManageCompany)
  const actual=profile.role==='FINANCE'?'reports':allowed(view)?view:'overview'
  const showFreshness=actual==='overview'||actual==='planning'
  const freshness=useSourceFreshness(showFreshness,revision)
  const overlaps=useQuery<SourceMatchesSummary>(actual==='deliveries'||actual==='planning'?'/v1/deliveries/source-matches'+query:null,revision)
  const organization=profile.memberships.find(row=>row.id===profile.tenant_id)?.name||'RouteBridge'
  const title=groups.flatMap(group=>[...group.links]).find(item=>item[0]===actual)?.[1]
  const name=profile.user.name
  const initials=name.split(' ').filter(Boolean).slice(0,2).map(x=>x[0]).join('')
  const role=label(profile.role,l)
  const chooseTenant=async(id:string)=>{
    setWorking(true);setTenantError(undefined)
    try {await post('/v1/session/tenant',{tenant_id:id});onProfileChange();setMenu(false)}
    catch(error){setTenantError(error)}
    finally{setWorking(false)}
  }
  const companyPicker=profile.memberships.length>1?<label className="company-select"><span className="sr-only">{l('Companie','Компания')}</span>
    <select value={profile.tenant_id} disabled={working} onChange={e=>void chooseTenant(e.target.value)}>
      {profile.memberships.map(m=><option value={m.id} key={m.id}>{m.name}</option>)}
    </select><ChevronDown size={14}/></label>:null
  const navigation=<nav aria-label={l('Navigare principală','Основное меню')}>
    {groups.map(group=>{
      const links=group.links.filter(link=>(profile.role!=='FINANCE'||link[0]==='reports')&&allowed(link[0]))
      return links.length>0&&<div className="nav-group" key={group.title}><p>{group.title}</p>{
        links.map(([id,text,Icon])=><a href={'#'+id} onClick={()=>go(id)} key={id} aria-current={actual===id?'page':undefined}>
          <Icon size={19} aria-hidden="true"/><span>{text}</span></a>)
      }</div>
    })}
  </nav>
  return <div className="workspace">
    <a className="skip-link" href="#routebridge-main" onClick={event=>{event.preventDefault();document.getElementById('routebridge-main')?.focus()}}>{l('Sari la conținut','Перейти к содержимому')}</a>
    <header className="masthead">
      <div className="masthead-identity">
        <button className="icon-button mobile-menu-button" type="button" onClick={()=>setMenu(true)} aria-expanded={menu}
          aria-label={l('Deschide meniul','Открыть меню')}><Menu size={21}/></button>
        <Brand home/>
      </div>
      <div className="masthead-company">
        <Waypoints size={16} aria-hidden="true"/>
        {companyPicker||<span>{organization}</span>}
        {profile.demo&&<span className="demo-tag">{l('Demo','Демо')}</span>}
      </div>
      <div className="top-actions">
        {profile.demo&&<span className="demo-tag mobile-demo">{l('Demo','Демо')}</span>}
        <button className="icon-button desktop-refresh" type="button" aria-label={l('Actualizează datele','Обновить данные')} onClick={refresh}>
          <RefreshCw size={18}/>
        </button>
        <LanguageSelect value={language} onChange={onLanguage}/>
        <button className="icon-button" type="button" onClick={onLogout} aria-label={l('Ieși din cont','Выйти')}><LogOut size={18}/></button>
      </div>
    </header>
    <aside className="sidebar">
      {navigation}
      <div className="account"><span className="avatar">{initials}</span><span><strong>{name}</strong><small>{role}</small></span></div>
    </aside>
    <main id="routebridge-main" tabIndex={-1} className="workspace-content">
      <Failure error={tenantError}/>
      <header className="page-title">
        <div>
          <h1>{actual==='overview'?l('Dispecerat livrări','Диспетчерская доставок'):title}</h1>
          {actual==='overview'&&<p>{l('Pregătirea și urmărirea livrărilor zilnice','Подготовка и контроль ежедневных доставок')}</p>}
        </div>
        <div className="page-actions">
          {!['connections','sync','team','settings'].includes(actual)&&<DateControl date={date} onChange={setDate} arrows/>}
          {(actual==='overview'||actual==='deliveries')&&<button className="button secondary" onClick={()=>setImporting(true)}><Upload size={17}/>{l('Importă livrări','Импорт')}</button>}
          {actual==='overview'&&<button className="button primary" onClick={()=>go('planning')}><RouteIcon size={17}/>{l('Planifică rutele','Планировать')}</button>}
        </div>
      </header>
      {showFreshness&&<SourceFreshnessNotice freshness={freshness}
        timezone={profile.timezone} onSources={()=>go('connections')}/>}
      {actual==='planning'&&!!overlaps.data?.items.length&&<div className="notice warn source-overlap-planning">
        <Link2 size={17}/><span>{l('Unele livrări au același ID în surse diferite. Compară-le înainte de publicare.',
          'У некоторых доставок совпадают ID в разных источниках. Сравните их перед публикацией.')}</span>
        <button className="text-button" onClick={()=>go('deliveries')}>{l('Deschide livrările','Открыть доставки')}</button>
      </div>}
      {actual==='overview'&&<Dashboard query={query} revision={revision} profile={profile} go={go} openPin={setSelected}/>}
      {actual==='deliveries'&&<Deliveries key={profile.user.id+date} query={query} revision={revision} onPin={setSelected}
        originalDate={date} refresh={refresh} profile={profile} overlaps={overlaps.data}/>}
      {actual==='planning'&&<Planning key={date+(replacement?.route_id||'')} date={date} revision={revision} profile={profile}
        replacement={replacement} onOpenDispatch={finishRevision}
        crmBlocked={!!freshness.data?.publication_blocked} onPublished={replacement?finishRevision:refresh}/>}
      {actual==='dispatch'&&<Dispatch key={date} query={query} profile={profile} revision={revision} refresh={refresh}
        onRevise={route=>{setRouteRevision({route_id:route.id,route_version:route.version,day:date});go('planning')}}/>}
      {actual==='fleet'&&<FleetPage date={date} revision={revision} refresh={refresh} profile={profile} onInvite={()=>go('team')}/>}
      {actual==='team'&&<TeamPage profile={profile} revision={revision} refresh={refresh}/>}
      {actual==='settings'&&<CompanySettingsPage revision={revision} onReload={refresh}
        onSaved={()=>{refresh();onProfileChange()}} owner={profile.role==='OWNER'} timezone={profile.timezone}/>}
      {actual==='connections'&&<Connections revision={revision} refresh={refresh} profile={profile}/>}
      {actual==='sync'&&<SyncPage revision={revision} profile={profile}/>}
      {actual==='reports'&&<ReportPage query={query} revision={revision} profile={profile} refresh={refresh}/>}
    </main>
    {menu&&<Dialog title={l('Navigare','Навигация')} onClose={()=>setMenu(false)} variant="menu">
      <Failure error={tenantError}/>
      {companyPicker||<p className="menu-company">{organization}</p>}{navigation}
      <div className="account"><span className="avatar">{initials}</span><span><strong>{name}</strong><small>{role}</small></span></div>
      <button className="button secondary" onClick={()=>{refresh();setMenu(false)}}><RefreshCw size={17}/>{l('Actualizează datele','Обновить данные')}</button>
    </Dialog>}
    {importing&&<FileImportDialog onClose={()=>setImporting(false)} onComplete={refresh}/>}
    {selected&&<PinDialog item={selected} demo={profile.demo} onClose={()=>setSelected(null)} onSave={()=>{setSelected(null);refresh()}}/>}
  </div>
}

function Dashboard({query,revision,profile,go,openPin}:{query:string;revision:number;profile:Profile;
  go:(view:View)=>void;openPin:(item:Delivery)=>void}) {
  const {l,locale}=useLanguage()
  const summary=useQuery<Overview>('/v1/overview'+query,revision)
  const deliveries=useQuery<{items:Delivery[]}>('/v1/deliveries'+query+'&limit=200',revision)
  const routes=useQuery<{items:Route[]}>('/v1/dispatch/routes'+query,revision)
  const fleet=useQuery<Fleet>('/v1/fleet'+query,revision)
  const [rail,setRail]=useState<'review'|'routes'>('review')
  const [focusedRoute,setFocused]=useState<string|null>(null)
  const issues=deliveries.data?.items.filter(item=>item.eligibility_state==='blocked').slice(0,6)||[]
  const activeRoute=routes.data?.items.some(route=>route.id===focusedRoute)?focusedRoute:null
  const items=useMemo(()=>{
    const points:MapItem[]=[]
    fleet.data?.depots.filter(d=>d.active).forEach(d=>points.push({...d,label:d.name,kind:'depot'}))
    const mapped=new Set<string>()
    routes.data?.items.forEach((route,index)=>{
      if(activeRoute&&activeRoute!==route.id)return
      route.stops.forEach(stop=>{
        points.push({id:stop.id,lat:stop.lat,lon:stop.lon,label:stop.raw_text,number:stop.position,color:ROUTE_COLORS[index%ROUTE_COLORS.length]})
        mapped.add(stop.delivery_id)
      })
    })
    if(!activeRoute)deliveries.data?.items.forEach(item=>{
      if(item.lat!==null&&item.lon!==null&&!mapped.has(item.id)&&
        (item.address_state==='confirmed_pin'||item.address_state==='building_match'))points.push({
        id:item.id,lat:item.lat,lon:item.lon,label:item.raw_text,color:PIN_COLOR
      })
    })
    return points
  },[deliveries.data,routes.data,fleet.data,activeRoute])
  const lines=useMemo(()=>routes.data?.items.flatMap((route,index)=>route.geometry&&(!activeRoute||route.id===activeRoute)?
    [{geometry:route.geometry,color:ROUTE_COLORS[index%ROUTE_COLORS.length],demo:route.estimate.demo}]:[])||[],[routes.data,activeRoute])
  const confirmedCount=items.filter(item=>item.kind!=='depot').length
  const demoRoutes=lines.filter(line=>line.demo).length
  const routeLegend=demoRoutes===lines.length?l('Rute simulate','Моделируемые маршруты'):
    demoRoutes>0?l('Include rute simulate','Включая моделируемые маршруты'):l('Rute publicate','Опубликованные маршруты')
  const data=summary.data
  const number=(x?:number)=>x===undefined?'–':formatNumber(x,locale)
  const metrics=[
    {icon:Package,title:l('Livrări','Доставки'),value:number(data?.deliveries.total)},
    {icon:CircleCheck,title:l('Gata de planificare','Готовы к планированию'),value:number(data?.deliveries.ready)},
    {icon:AlertTriangle,title:l('De verificat','На проверку'),value:number(data?.deliveries.blocked),alert:!!data?.deliveries.blocked},
    {icon:RouteIcon,title:l('Rute publicate','Опубликованные маршруты'),value:number(data?.routes.routes)}
  ]
  const chooseRail=(next:'review'|'routes')=>{
    setRail(next)
    if(next==='review')setFocused(null)
  }
  return <>
    <Failure error={summary.error||deliveries.error||routes.error||fleet.error}/>
    <dl className="metrics" aria-label={l('Indicatorii zilei','Показатели дня')}>
      {metrics.map(({icon:Icon,title,value,alert})=><div className={'metric'+(alert?' requires-action':'')} key={title}>
        <dt><Icon size={17} aria-hidden="true"/>{title}</dt><dd>{value}</dd>
      </div>)}
    </dl>
    {!!data?.sync.pending&&<div className="notice warn"><AlertTriangle size={17}/><span>{data.sync.pending} {l('actualizări CRM în așteptare','обновлений CRM в очереди')}</span>
      <button className="text-button" onClick={()=>go('sync')}>{l('Deschide sincronizarea','Открыть журнал')}</button></div>}
    <div className="dashboard-grid dashboard-board">
      <section className="panel exceptions-panel">
        <SectionTitle title={l('Starea operațiunilor','Статус операций')}/>
        <div className="switcher" aria-label={l('Conținutul panoului','Раздел панели')}>
          <button type="button" aria-pressed={rail==='review'} onClick={()=>chooseRail('review')}>{l('De verificat','На проверку')}
            <span className="count">{number(data?.deliveries.blocked)}</span></button>
          <button type="button" aria-pressed={rail==='routes'} onClick={()=>chooseRail('routes')}>{l('Rute','Маршруты')}
            <span className="count">{number(data?.routes.routes)}</span></button>
        </div>
        {rail==='review'?<>
          {issues.length?<ul className="exceptions-list">{issues.map(item=><li key={item.id}><button onClick={()=>openPin(item)}>
            <span className="exception-icon"><MapPin size={18}/></span>
            <span><strong>{item.raw_text}</strong><small>{item.external_id}</small><em>{label(item.issues[0]||'blocked',l)}</em></span>
            <ChevronRight size={16} aria-hidden="true"/>
          </button></li>)}</ul>:deliveries.loading?<Loading/>:<Empty>{l('Toate destinațiile sunt verificate.','Все адреса проверены.')}</Empty>}
          <div className="rail-footer"><button className="text-button" onClick={()=>go('deliveries')}>{l('Toate livrările','Все доставки')}</button></div>
        </>:<>
          {routes.data?.items.length?<ul className="exceptions-list route-switch">{routes.data.items.map((route,index)=><li key={route.id}>
            <button aria-pressed={activeRoute===route.id} onClick={()=>setFocused(activeRoute===route.id?null:route.id)}>
              <span className="route-line-key" style={{backgroundColor:ROUTE_COLORS[index%ROUTE_COLORS.length]}}/>
              <span><strong>{route.vehicle_name}</strong><small>{route.driver_name} · {route.stops.length} {l('opriri','остановок')}</small></span>
              <ChevronRight size={16} aria-hidden="true"/>
            </button></li>)}</ul>:routes.loading?<Loading/>:<Empty>{l('Publică un plan ca să apară rutele zilei.','Опубликуйте план, чтобы увидеть маршруты.')}</Empty>}
          <div className="rail-footer"><button className="text-button" onClick={()=>go('dispatch')}>{l('Urmărește execuția','Следить за исполнением')}</button></div>
        </>}
      </section>
      <section className="panel map-panel">
        <SectionTitle title={l('Harta livrărilor','Карта доставок')}>
          {activeRoute?<button className="button secondary compact-button" onClick={()=>setFocused(null)}>{l('Arată toate rutele','Показать все маршруты')}</button>:
            <span className="small-label">{confirmedCount} {l('destinații confirmate','подтверждённых адресов')}</span>}
        </SectionTitle>
        <Suspense fallback={<Loading/>}><MapView items={items} lines={lines} demo={profile.demo}/></Suspense>
        <div className="map-footer"><span><i className="map-dot depot-dot"/>{l('Depozit','Склад')}</span>
          <span><i className="map-dot"/>{l('Destinație confirmată','Подтверждённый адрес')}</span>
          {lines.length>0&&<span><i className="map-line" style={activeRoute?{background:lines[0].color}:undefined}/>{routeLegend}</span>}
        </div>
      </section>
    </div>
    <section className="panel fleet-summary">
      <SectionTitle title={l('Turele zilei','Смены на день')}>
        <button className="text-button" onClick={()=>go('fleet')}>{l('Gestionează flota','Управление автопарком')}</button>
      </SectionTitle>
      {fleet.data?.shifts.length?<div className="shift-summary">{fleet.data.shifts.map(shift=><div key={shift.id}>
        <span className="vehicle-icon"><Truck size={19}/></span>
        <div><strong>{shift.vehicle_name}</strong><small>{shift.driver_name}</small></div>
        <span className="shift-time">{shift.start_time.slice(0,5)}–{shift.end_time.slice(0,5)}</span>
      </div>)}</div>:fleet.loading?<Loading/>:<Empty>{l('Adaugă o tură pentru această zi.','Добавьте смену на этот день.')}</Empty>}
    </section>
  </>
}
