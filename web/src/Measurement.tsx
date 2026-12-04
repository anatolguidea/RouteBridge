import {useState,type FormEvent} from 'react'
import {Ruler} from 'lucide-react'
import {api} from './api'
import {Dialog,Failure} from './components'
import {useLanguage} from './i18n'
import type {Route} from './types'

export function Measurement({route,refresh,disabled=false}:{route:Route;refresh:()=>void;disabled?:boolean}) {
  const {l}=useLanguage()
  const [draft,setDraft]=useState<{measurement:Route['measurement']}|null>(null)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const saved=draft?.measurement
  async function save(event:FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if(!draft||disabled||busy)return
    const form=new FormData(event.currentTarget)
    const value=String(form.get('cost')||'')
    setBusy(true);setError(undefined)
    try {
      await api('/v1/dispatch/routes/'+route.id+'/measurement',{method:'PUT',headers:{
        'Content-Type':'application/json','If-Match':String(saved?.version||0)
      },body:JSON.stringify({
        distance_meters:Math.round(Number(form.get('km'))*1000),duration_seconds:Math.round(Number(form.get('minutes'))*60),
        cost_minor:value?Math.round(Number(value)*100):null,source:form.get('source'),reference:form.get('reference')
      })})
      setDraft(null);refresh()
    }catch(e){setError(e)}finally{setBusy(false)}
  }
  return <>
    <button className="button secondary" disabled={disabled} onClick={()=>{setDraft({measurement:route.measurement});setError(undefined)}}>
      <Ruler size={17}/>{l('Date observate','Фактические данные')}</button>
    {draft&&<Dialog title={l('Înregistrează date observate','Внести фактические данные')} onClose={()=>{if(!busy)setDraft(null)}}>
      <Failure error={error}/>
      <form onSubmit={e=>void save(e)} className="stack compact-stack">
        <div className="form-grid">
          <label className="field">{l('Distanță (km)','Расстояние (км)')}<input type="number" name="km" min="0" step=".001" required defaultValue={saved? saved.distance_meters/1000:undefined}/></label>
          <label className="field">{l('Durată (minute)','Время (минуты)')}<input type="number" name="minutes" min="0" step=".1" required defaultValue={saved?Math.round(saved.duration_seconds/6)/10:undefined}/></label>
          <label className="field">{l('Cost (MDL), opțional','Стоимость (MDL), необязательно')}<input type="number" name="cost" min="0" step=".01" defaultValue={saved?.cost_minor!=null?saved.cost_minor/100:undefined}/></label>
          <label className="field">{l('Sursa','Источник')}<select name="source" defaultValue={saved?.source||'ODOMETER'}>
            <option value="ODOMETER">{l('Odometru','Одометр')}</option><option value="TELEMATICS">{l('Telematică','Телематика')}</option>
            <option value="MANUAL_LOG">{l('Registru manual','Ручной журнал')}</option></select></label>
        </div>
        <label className="field">{l('Referință măsurare','Ссылка на замер')}<input name="reference" defaultValue={saved?.reference} required maxLength={300}/></label>
        <div className="form-actions"><button className="button primary" disabled={busy||disabled}>{l('Salvează','Сохранить')}</button></div>
      </form>
    </Dialog>}
  </>
}
