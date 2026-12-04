import {useState} from 'react'
import {api} from './api'
import {Dialog,Failure} from './components'
import {useLanguage} from './i18n'
import type {Plan,PlanStopLabel} from './types'

export function DraftOrder({plan,names,deliveries,onClose,onSave}:{plan:Plan;names:Map<string,string>;
  deliveries:Map<string,PlanStopLabel>;onClose:()=>void;onSave:()=>void}) {
  const {l}=useLanguage()
  const [routes,setRoutes]=useState(()=>Object.fromEntries(plan.snapshot.vehicles.map(vehicle=>[
    vehicle.id,plan.result?.routes.find(route=>route.vehicle===vehicle.id)?.stops.map(stop=>stop.id)||[]
  ])))
  const [saving,setSaving]=useState(false)
  const [error,setError]=useState<unknown>()
  const order=(vehicle:string,from:number,to:number)=>setRoutes(old=>{
    const modified=[...old[vehicle]]
    const [item]=modified.splice(from,1)
    modified.splice(to,0,item)
    return {...old,[vehicle]:modified}
  })
  const move=(from:string,to:string,id:string)=>setRoutes(old=>({...old,[from]:old[from].filter(key=>key!==id),[to]:[...old[to],id]}))
  async function save() {
    setSaving(true);setError(undefined)
    try {
      await api('/v1/plans/'+plan.id+'/draft',{method:'PUT',
        headers:{'If-Match':String(plan.draft_revision),'Content-Type':'application/json'},
        body:JSON.stringify({routes:Object.entries(routes).filter(([,stops])=>stops.length).map(([vehicle,stop_ids])=>({vehicle,stop_ids}))})})
      onSave()
    }catch(e){setError(e)}finally{setSaving(false)}
  }
  return <Dialog title={l('Ordinea și repartizarea opririlor','Порядок и распределение остановок')} onClose={()=>{if(!saving)onClose()}} wide>
    <Failure error={error}/>
    <p>{l('Sistemul recalculează timpii și verifică toate constrângerile înainte de salvare.','Система пересчитает время и проверит ограничения перед сохранением.')}</p>
    <div className="stack compact-stack">{plan.snapshot.vehicles.map(item=>{
      const stops=routes[item.id]
      return <section className="panel" key={item.id}><header className="section-title"><h2>{names.get(item.id)||item.id}</h2>
        <span className="small-label">{stops.length}</span></header>
        <ol className="plain-list">{stops.map((id,index)=><li key={id}>
          <span>{index+1}</span><strong>{deliveries.get(id)?.external_id||id}</strong>
          <div className="row-actions">
            <button className="text-button" disabled={index===0||saving} onClick={()=>order(item.id,index,index-1)}>{l('În sus','Вверх')}</button>
            <button className="text-button" disabled={index===stops.length-1||saving} onClick={()=>order(item.id,index,index+1)}>{l('În jos','Вниз')}</button>
            <select aria-label={l('Mută oprirea','Переместить остановку')} value="" disabled={saving} onChange={e=>move(item.id,e.target.value,id)}>
              <option value="">{l('Mută la…','Переместить…')}</option>{plan.snapshot.vehicles.filter(v=>v.id!==item.id).map(v=>
                <option key={v.id} value={v.id}>{names.get(v.id)||v.id}</option>)}
            </select>
          </div>
        </li>)}</ol>
      </section>
    })}</div>
    <div className="form-actions"><button className="button primary" disabled={saving} onClick={()=>void save()}>{l('Validează și salvează','Проверить и сохранить')}</button></div>
  </Dialog>
}
