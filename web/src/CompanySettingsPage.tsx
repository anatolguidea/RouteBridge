import {useState,type FormEvent} from 'react'
import {Check,ChevronDown} from 'lucide-react'
import {api,ApiError,useQuery} from './api'
import {Failure,Loading,SectionTitle} from './components'
import {useLanguage,type Language} from './i18n'
import type {EvidencePolicy} from './types'
import {CompanyDataPanels} from './CompanyDataPanels'

type Settings={timezone:string;language:Language;allow_optional_omissions:boolean;require_current_crm:boolean;
  evidence_policy:EvidencePolicy;pickup_evidence_policy:EvidencePolicy|null;version:number}
type Configuration={settings:Settings;timezones:string[]}

export function CompanySettingsPage({revision,onReload,onSaved,owner,timezone}:{revision:number;onReload:()=>void;onSaved:()=>void;
  owner:boolean;timezone:string}) {
  const {l}=useLanguage()
  const configuration=useQuery<Configuration>('/v1/company/settings',revision)
  const [busy,setBusy]=useState(false)
  const [saved,setSaved]=useState(false)
  const [error,setError]=useState<unknown>()
  const values=configuration.data?.settings
  const evidenceOptions=[
    {value:'optional',label:l('Dovezi opționale','Подтверждения по желанию')},
    {value:'signed_receipt',label:l('Confirmare semnată','Подписанное подтверждение')},
    {value:'receipt_and_document',label:l('Confirmare semnată și act','Подпись и документ')},
  ].map(({value,label})=><option key={value} value={value}>{label}</option>)

  async function save(event:FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if(!values)return
    const fields=new FormData(event.currentTarget)
    setBusy(true);setSaved(false);setError(undefined)
    try{
      await api<Settings>('/v1/company/settings',{method:'PUT',
        headers:{'Content-Type':'application/json','If-Match':String(values.version)},
        body:JSON.stringify({timezone:String(fields.get('timezone')).trim(),language:fields.get('language'),
          allow_optional_omissions:fields.has('optional'),require_current_crm:fields.has('crm'),
          evidence_policy:fields.get('evidence'),pickup_evidence_policy:fields.get('pickupEvidence')||null})})
      setSaved(true)
      onSaved()
    }catch(error){setError(error)}finally{setBusy(false)}
  }

  return <div className="stack">
    <Failure error={error||configuration.error}/>
    {error instanceof ApiError&&error.status===412&&<button className="button secondary" onClick={()=>{setError(undefined);onReload()}}>
      {l('Reîncarcă setările','Обновить настройки')}
    </button>}
    {saved&&<p className="notice good" role="status"><Check size={17}/>{l('Setările au fost salvate.','Настройки сохранены.')}</p>}
    {configuration.loading&&!values&&<Loading/>}
    {values&&<form className="stack" key={values.version} onSubmit={event=>void save(event)}>
      <section className="panel">
        <SectionTitle title={l('Localizare','Локализация')}/>
        <div className="panel-pad form-grid">
          <label className="field">{l('Fus orar operațional','Рабочий часовой пояс')}
            <input name="timezone" list="company-timezones" defaultValue={values.timezone} spellCheck={false} autoComplete="off" required/>
            <datalist id="company-timezones">{configuration.data?.timezones.map(zone=><option value={zone} key={zone}/>)}</datalist>
          </label>
          <label className="field">{l('Limba implicită','Язык по умолчанию')}
            <select name="language" defaultValue={values.language}>
              <option value="ro">Română</option><option value="ru">Русский</option>
            </select>
          </label>
        </div>
      </section>
      <section className="panel">
        <SectionTitle title={l('Reguli de planificare și publicare','Правила планирования и публикации')}/>
        <div className="panel-pad stack compact-stack company-rules">
          <label className="check"><input type="checkbox" name="optional" defaultChecked={values.allow_optional_omissions}/>
            <span><strong>{l('Permite omiterea opririlor opționale','Разрешить пропуск необязательных остановок')}</strong>
              <small>{l('Dispecerul aprobă omisiunile la publicare. Cu regula dezactivată, toate opririle sunt obligatorii.',
                'Диспетчер подтверждает пропуски при публикации. При отключении правила все остановки обязательны.')}</small>
            </span>
          </label>
          <label className="check"><input type="checkbox" name="crm" defaultChecked={values.require_current_crm}/>
            <span><strong>{l('Cere sincronizare CRM la zi pentru publicare','Требовать актуальную синхронизацию CRM при публикации')}</strong>
              <small>{l('Poți calcula o propunere din livrările importate. Publicarea așteaptă sincronizarea surselor CRM configurate.',
                'Расчёт доступен по импортированным доставкам. Публикация ждёт синхронизации настроенных источников CRM.')}</small>
            </span>
          </label>
        </div>
      </section>
      <section className="panel">
        <SectionTitle title={l('Dovezi la predare și ridicare','Подтверждения при доставке и заборе')}/>
        <div className="panel-pad stack compact-stack">
          <div className="form-grid">
            <label className="field">{l('Predare către client','Доставка получателю')}
              <span className="select-with-chevron">
                <select name="evidence" defaultValue={values.evidence_policy||'optional'} aria-describedby="evidence-publication">
                  {evidenceOptions}
                </select>
                <ChevronDown size={16} aria-hidden="true"/>
              </span>
            </label>
            <label className="field">{l('Ridicare de la client','Забор у отправителя')}
              <span className="select-with-chevron">
                <select name="pickupEvidence" defaultValue={values.pickup_evidence_policy??''} aria-describedby="evidence-publication">
                  <option value="">{l('Aceeași regulă ca la predare','Как при доставке')}</option>
                  {evidenceOptions}
                </select>
                <ChevronDown size={16} aria-hidden="true"/>
              </span>
            </label>
          </div>
          <small id="evidence-publication">{l('Regulile se aplică rutelor publicate după salvare.',
            'Правила действуют для маршрутов, опубликованных после сохранения.')}</small>
        </div>
      </section>
      <div className="company-settings-actions"><button className="button primary" disabled={busy||configuration.loading}>
        {busy?l('Se salvează…','Сохранение…'):l('Salvează setările','Сохранить настройки')}</button></div>
    </form>}
    {owner&&<CompanyDataPanels timezone={timezone}/>}
  </div>
}
