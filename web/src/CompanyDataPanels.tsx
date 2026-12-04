import {useState,type FormEvent} from 'react'
import {Download} from 'lucide-react'
import {DateControl} from './Brand'
import {api,ApiError,apiResponse,dateToday,useQuery} from './api'
import {Failure,Loading,SectionTitle} from './components'
import {downloadFile} from './download'
import {useLanguage} from './i18n'

type Policy={days:number|null;version:number;eligible:number;held?:number;pending?:number}

export function CompanyDataPanels({timezone}:{timezone:string}) {
  const {l}=useLanguage()
  const [exporting,setExporting]=useState(false)
  const [failure,setFailure]=useState<unknown>()
  const [from,setFrom]=useState(()=>dateToday(timezone))
  const [through,setThrough]=useState(from)

  async function download(event:FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setExporting(true);setFailure(undefined)
    try{
      const response=await apiResponse('/v1/company/data/export',{method:'POST',headers:{'Content-Type':'application/json'},
        body:JSON.stringify({from,through})})
      downloadFile(await response.blob(),`routebridge-${from}-${through}.json`)
    }catch(error){setFailure(error)}finally{setExporting(false)}
  }

  return <>
    <section className="panel">
      <SectionTitle title={l('Export de date','Экспорт данных')}
        subtitle={l('Livrări, versiuni de rută, tentative și rambursuri. Maximum 31 de zile per fișier.',
          'Доставки, версии маршрутов, попытки и наложенные платежи. До 31 дня на файл.')}/>
      <form className="panel-pad stack compact-stack" onSubmit={event=>void download(event)}>
        <Failure error={failure}/>
        <div className="form-grid export-period">
          <div className="field"><span>{l('De la','С даты')}</span>
            <DateControl date={from} onChange={setFrom} inputLabel={l('De la','С даты')}/></div>
          <div className="field"><span>{l('Până la inclusiv','По дату включительно')}</span>
            <DateControl date={through} onChange={setThrough} inputLabel={l('Până la inclusiv','По дату включительно')}/></div>
        </div>
        <div className="company-settings-actions"><button className="button secondary" disabled={exporting}>
          <Download size={17}/>{exporting?l('Se pregătește…','Подготовка…'):l('Descarcă JSON','Скачать JSON')}</button></div>
      </form>
    </section>
    <RetentionPanel scope="imports"/>
    <RetentionPanel scope="proofs"/>
  </>
}

function RetentionPanel({scope}:{scope:'imports'|'proofs'}) {
  const {l}=useLanguage()
  const proof=scope==='proofs'
  const path=proof?'/v1/company/data/proof-retention':'/v1/company/data/import-retention'
  const [revision,refresh]=useState(0)
  const policy=useQuery<Policy>(path,revision,proof?15000:0)
  return <section className="panel">
    <SectionTitle title={proof?l('Retenția dovezilor de livrare','Хранение подтверждений доставки'):
      l('Retenția importurilor eșuate','Хранение неудачных импортов')}
      subtitle={proof?l('Termenul curge de la încărcare. Dovezile protejate rămân disponibile.','Срок отсчитывается с загрузки. Защищённые подтверждения остаются доступными.'):
        l('Șterge conținutul brut la termen și păstrează jurnalul importului.',
          'Удаляет исходное содержимое по истечении срока и сохраняет журнал импорта.')}/>
    <div className="panel-pad">
      <Failure error={policy.error}/>
      {policy.data?<RetentionPolicy key={policy.data.version} policy={policy.data} path={path} proof={proof}
        refresh={()=>refresh(value=>value+1)}/>:policy.loading&&<Loading/>}
    </div>
  </section>
}

function RetentionPolicy({policy,refresh,path,proof}:{policy:Policy;refresh:()=>void;path:string;proof:boolean}) {
  const {l}=useLanguage()
  const [enabled,setEnabled]=useState(policy.days!==null)
  const [days,setDays]=useState(String(policy.days??30))
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const [preview,setPreview]=useState<number|null>(null)
  const [purged,setPurged]=useState<number|null>(null)
  const [confirm,setConfirm]=useState(false)
  const maxDays=proof?3650:365
  const valid=Number.isInteger(Number(days))&&Number(days)>=7&&Number(days)<=maxDays
  const unchanged=(enabled?Number(days):null)===policy.days
  const canPurge=unchanged&&policy.days!==null&&policy.eligible>0

  async function update(action:'save'|'purge'|'preview') {
    const headers={'Content-Type':'application/json','If-Match':String(policy.version)}
    setBusy(true);setError(undefined)
    try{
      switch(action){
        case 'save':
          await api(path,{method:'PUT',headers,body:JSON.stringify({days:enabled?Number(days):null})})
          refresh()
          break
        case 'preview':
          setPreview((await api<Policy>(path+'?days='+Number(days))).eligible)
          break
        case 'purge':
          const result=await api<{purged?:number;queued?:number}>(path+'/purge',{method:'POST',headers})
          setPurged(result.queued??result.purged??0)
          setConfirm(false);refresh()
          break
      }
    }catch(error){setError(error)}finally{setBusy(false)}
  }

  return <div className="stack compact-stack">
    <Failure error={error}/>
    {error instanceof ApiError&&error.status===412&&<button className="button secondary" onClick={()=>{setError(undefined);refresh()}}>
      {l('Reîncarcă politica','Обновить настройки хранения')}</button>}
    <label className="check"><input type="checkbox" checked={enabled} disabled={busy}
      onChange={event=>{setEnabled(event.target.checked);setPreview(null);setConfirm(false)}}/>
      {proof?l('Elimină automat dovezile expirate','Автоматически удалять просроченные подтверждения'):
        l('Elimină automat conținutul brut expirat','Автоматически удалять просроченные исходные данные')}</label>
    {enabled&&<div className="form-grid">
      <label className="field">{l('Durata de păstrare în zile','Срок хранения в днях')}
        <input type="number" min="7" max={maxDays} value={days} disabled={busy}
          onChange={event=>{setDays(event.target.value);setPreview(null);setConfirm(false)}}/></label>
      <div className="template-actions"><button className="button secondary" disabled={!valid||busy}
        onClick={()=>void update('preview')}>{proof?l('Verifică numărul de dovezi','Проверить число подтверждений'):
          l('Verifică numărul de importuri','Проверить число импортов')}</button></div>
    </div>}
    {preview!==null&&<p role="status">{proof?l('Dovezi eligibile pentru durata aleasă','Подтверждений к удалению при выбранном сроке'):
      l('Importuri eligibile pentru durata aleasă','Импортов к удалению при выбранном сроке')} <strong>{preview}</strong></p>}
    {purged!==null&&<p className="notice good" role="status">{proof?l('Dovezi trimise spre eliminare','Подтверждений поставлено в очередь на удаление'):
      l('Conținut brut eliminat din importuri','Исходные данные удалены из импортов')} <strong>{purged}</strong></p>}
    {policy.days!==null&&unchanged&&<p>{proof?l('Dovezi eligibile conform politicii salvate','Подтверждений к удалению по сохранённым настройкам'):
      l('Importuri eligibile conform politicii salvate','Импортов к удалению по сохранённым настройкам')} <strong>{policy.eligible}</strong></p>}
    {proof&&!!policy.held&&<p>{l('Dovezi protejate','Защищённых подтверждений')} <strong>{policy.held}</strong></p>}
    {proof&&!!policy.pending&&<p role="status">{l('Fișiere în așteptarea ștergerii','Файлов в очереди на удаление')} <strong>{policy.pending}</strong></p>}
    {proof&&confirm&&canPurge&&<p className="notice warn">{l('Accesul la dovezile din acest lot va fi retras imediat.','Доступ к подтверждениям из этой партии будет закрыт сразу.')}</p>}
    {(canPurge||!unchanged)&&<div className="form-actions wrap">
      {canPurge&&!confirm&&<button className="button secondary" disabled={busy}
        onClick={()=>setConfirm(true)}>{proof?l('Elimină dovezile expirate','Удалить просроченные подтверждения'):l('Elimină acum','Удалить сейчас')}</button>}
      {confirm&&canPurge&&<><button className="button secondary" onClick={()=>setConfirm(false)} disabled={busy}>{l('Renunță','Отмена')}</button>
        <button className="button primary" disabled={busy} onClick={()=>void update('purge')}>{proof?
          l('Confirmă eliminarea dovezilor','Подтвердить удаление подтверждений'):
          l('Confirmă eliminarea conținutului brut','Удалить исходные данные')}</button></>}
      {!unchanged&&<button className="button primary" disabled={busy||(enabled&&!valid)} onClick={()=>void update('save')}>
        {l('Salvează politica','Сохранить настройки хранения')}</button>}
    </div>}
  </div>
}
