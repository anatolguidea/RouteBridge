import {CalendarDays,ChevronDown,ChevronLeft,ChevronRight,Route} from 'lucide-react'
import {addDays} from './api'
import {useLanguage,type Language} from './i18n'

export function Brand({home=false}:{home?:boolean}) {
  const content=<><span className="brand-mark"><Route size={20} strokeWidth={2.15} aria-hidden="true"/></span>
    <span className="brand-name">RouteBridge</span></>
  return home?<a className="brand" href="#overview" aria-label="RouteBridge">{content}</a>:<span className="brand">{content}</span>
}

export function LanguageSelect({value,onChange}:{value:Language;onChange:(lang:Language)=>void}) {
  const {l}=useLanguage()
  return <label className="language"><span className="sr-only">{l('Limbă','Язык')}</span>
    <select value={value} onChange={event=>onChange(event.target.value as Language)}>
      <option value="ro" lang="ro">RO</option><option value="ru" lang="ru">RU</option>
    </select><ChevronDown size={13} aria-hidden="true"/>
  </label>
}

export function DateControl({date,onChange,arrows=false,inputLabel}:{date:string;onChange:(date:string)=>void;arrows?:boolean;inputLabel?:string}) {
  const {l,locale}=useLanguage()
  const text=new Intl.DateTimeFormat(locale,{day:'2-digit',month:'short',year:'numeric',timeZone:'UTC'})
    .format(new Date(date+'T12:00:00Z'))
  return <div className={'day-control '+(arrows?'with-arrows':'')}>
    {arrows&&<button className="icon-button" type="button" aria-label={l('Ziua anterioară','Предыдущий день')}
      onClick={()=>onChange(addDays(date,-1))}><ChevronLeft size={17}/></button>}
    <label className="date-field"><CalendarDays size={17} aria-hidden="true"/>
      <span aria-hidden="true">{text}</span>
      <input type="date" aria-label={inputLabel||l('Zi operațională','Рабочий день')} value={date} min="2000-01-01" max="2100-12-31"
        onChange={event=>{if(event.target.value&&event.target.validity.valid)onChange(event.target.value)}}/>
    </label>
    {arrows&&<button className="icon-button" type="button" aria-label={l('Ziua următoare','Следующий день')}
      onClick={()=>onChange(addDays(date,1))}><ChevronRight size={17}/></button>}
  </div>
}
