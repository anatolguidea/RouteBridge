import {useRef,useState} from 'react'
import {ArrowDown,ArrowUp} from 'lucide-react'
import {Dialog,Failure,SectionTitle} from './components'
import {useLanguage} from './i18n'

export type ManualRoute={vehicle:string;stop_ids:string[]}
type DraftStop={id:string;external_id:string;raw_text?:string;required:boolean}

export function DraftOrder({shifts,stops,initial=[],onClose,onSubmit}:{shifts:{id:string;name:string}[];stops:DraftStop[];
  initial?:ManualRoute[];onClose:()=>void;onSubmit:(routes:ManualRoute[],key:string)=>Promise<void>}) {
  const {l}=useLanguage()
  const [routes,setRoutes]=useState(()=>Object.fromEntries(shifts.map(shift=>[
    shift.id,initial.find(route=>route.vehicle===shift.id)?.stop_ids||[]
  ])))
  const [saving,setSaving]=useState(false)
  const [error,setError]=useState<unknown>()
  const submitted=useRef<{fingerprint:string;key:string}|undefined>(undefined)
  const assigned=new Set(Object.values(routes).flat())
  const remaining=stops.filter(item=>!assigned.has(item.id))
  const stopsById=new Map(stops.map(stop=>[stop.id,stop]))

  function order(vehicle:string,from:number,to:number) {
    setRoutes(old=>{
      const modified=[...old[vehicle]]
      const [item]=modified.splice(from,1)
      modified.splice(to,0,item)
      return {...old,[vehicle]:modified}
    })
  }
  function move(id:string,to:string) {
    setRoutes(old=>Object.fromEntries(Object.entries(old).map(([vehicle,entries])=>[
      vehicle,vehicle===to?[...entries,id]:entries.filter(key=>key!==id)
    ])))
  }
  async function save() {
    const payload=Object.entries(routes).filter(([,ids])=>ids.length).map(([vehicle,stop_ids])=>({vehicle,stop_ids}))
    const fingerprint=JSON.stringify(payload)
    if(submitted.current?.fingerprint!==fingerprint)submitted.current={fingerprint,key:crypto.randomUUID()}
    setSaving(true);setError(undefined)
    try{await onSubmit(payload,submitted.current.key)}catch(error){setError(error)}finally{setSaving(false)}
  }
  function destination(stop:DraftStop,vehicle?:string) {
    return <select aria-label={`${l('Repartizează oprirea','Назначить остановку')} ${stop.external_id}`} value="" disabled={saving}
      onChange={event=>move(stop.id,event.target.value)}>
      <option value="">{vehicle?l('Mută la…','Переместить…'):l('Alege tura…','Выберите смену…')}</option>
      {vehicle&&<option value="unassigned">{l('Lasă nerepartizată','Снять назначение')}</option>}
      {shifts.filter(shift=>shift.id!==vehicle).map(shift=><option key={shift.id} value={shift.id}>{shift.name}</option>)}
    </select>
  }
  return <Dialog title={l('Formează rutele','Составить маршруты')} onClose={()=>{if(!saving)onClose()}} wide>
    <Failure error={error}/>
    <div className="stack compact-stack manual-routes">
      {remaining.length>0&&<section className="panel">
        <SectionTitle title={l('Opriri nerepartizate','Неназначенные остановки')} subtitle={String(remaining.length)}/>
        <ul className="plain-list manual-stops">{remaining.map(stop=><li key={stop.id}>
          <span><strong>{stop.external_id}</strong><small>{stop.raw_text}</small>
            {stop.required&&<small>{l('Obligatorie','Обязательная')}</small>}</span>{destination(stop)}
        </li>)}</ul>
      </section>}
      {shifts.map(shift=><section className="panel" key={shift.id}>
        <SectionTitle title={shift.name} subtitle={String(routes[shift.id].length)}/>
        <ol className="plain-list manual-stops">{routes[shift.id].map((id,index)=>{
          const stop=stopsById.get(id)
          if(!stop)return null
          return <li key={id}>
            <span><strong>{index+1}. {stop.external_id}</strong><small>{stop.raw_text}</small></span>
            <div className="row-actions">
              <button type="button" className="icon-button" aria-label={`${l('Mută mai sus','Выше')} ${stop.external_id}`}
                disabled={index===0||saving} onClick={()=>order(shift.id,index,index-1)}><ArrowUp size={17}/></button>
              <button type="button" className="icon-button" aria-label={`${l('Mută mai jos','Ниже')} ${stop.external_id}`}
                disabled={index===routes[shift.id].length-1||saving} onClick={()=>order(shift.id,index,index+1)}><ArrowDown size={17}/></button>
              {destination(stop,shift.id)}
            </div>
          </li>
        })}</ol>
      </section>)}
    </div>
    <div className="form-actions">
      {remaining.some(stop=>stop.required)&&<p className="hint">{l('Repartizează toate opririle obligatorii.','Назначьте все обязательные остановки.')}</p>}
      <button className="button primary" type="button" disabled={saving||!assigned.size||remaining.some(stop=>stop.required)}
        onClick={()=>void save()}>{l('Validează și salvează','Проверить и сохранить')}</button>
    </div>
  </Dialog>
}
