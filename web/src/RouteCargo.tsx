import {Package} from 'lucide-react'
import {formatNumber} from './components'
import {useLanguage} from './i18n'
import type {Cargo} from './types'

export function RouteCargo({cargo}:{cargo:Cargo}) {
  const {l,locale}=useLanguage()
  const count=formatNumber(cargo.onboard_stops,locale)
  const known=cargo.onboard_stops-cargo.unknown_weight_stops
  return <div className="route-cargo">
    <Package size={18} aria-hidden="true"/>
    <div>
      <strong>{l('Livrări în vehicul','Доставки в автомобиле')} {count}</strong>
      {(known>0||cargo.unknown_weight_stops===0)&&<small>
        {l('Greutate planificată','Плановый вес')} {formatNumber(cargo.known_weight_grams/1000,locale,3)} {l('kg','кг')}
      </small>}
      {!!cargo.unknown_weight_stops&&<small>
        {cargo.unknown_weight_stops} {l('fără greutate cunoscută','без указанного веса')}
      </small>}
      {!!cargo.unverified_release_stops&&<small>
        {l('Scoatere istorică fără confirmare','Историческое исключение без подтверждения')} {cargo.unverified_release_stops}
      </small>}
    </div>
  </div>
}
