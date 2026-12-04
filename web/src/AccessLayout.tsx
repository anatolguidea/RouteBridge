import type {ReactNode} from 'react'
import {MapPin} from 'lucide-react'
import {Brand,LanguageSelect} from './Brand'
import {useLanguage,type Language} from './i18n'

export function AccessLayout({language,onLanguage,children}:{language:Language;onLanguage:(value:Language)=>void;children:ReactNode}) {
  const {l}=useLanguage()
  return <main className="login">
    <section className="login-content" aria-labelledby="login-title">
      <header className="login-header"><Brand/><LanguageSelect value={language} onChange={onLanguage}/></header>
      <div className="login-fields">{children}</div>
    </section>
    <figure className="login-map">
      <img src="/map/access-chisinau.webp" width="880" height="960" alt="" fetchPriority="high"/>
      <figcaption>
        <div><MapPin size={19} aria-hidden="true"/><strong>Chișinău</strong><span>{l('Traseu ilustrativ','Иллюстративный маршрут')}</span></div>
        <a href="https://www.openstreetmap.org/copyright">© OpenStreetMap contributors · Geofabrik</a>
      </figcaption>
    </figure>
  </main>
}
