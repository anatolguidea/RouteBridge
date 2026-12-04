import {useState} from 'react'
import {money} from './api'
import {formatNumber,SectionTitle} from './components'
import {useLanguage} from './i18n'

export function FuelEstimate() {
  const {l,locale}=useLanguage()
  const [values,setValues]=useState(['5','120','22','9','25','15','1190'])
  const fields=[
    {name:l('Curieri activi','Активные курьеры'),max:1000,step:1,min:1},
    {name:l('Km per curier pe zi','Км на курьера в день'),max:2000,step:0.1,min:0.1},
    {name:l('Zile de livrare pe lună','Дней доставки в месяц'),max:31,step:1,min:1},
    {name:l('Consum, L/100 km','Расход, л/100 км'),max:100,step:0.1,min:0.1},
    {name:l('Combustibil, MDL/L','Топливо, MDL/л'),max:200,step:0.01,min:0.01},
    {name:l('Reducerea ipotetică a distanței, %','Предполагаемое сокращение расстояния, %'),max:100,step:0.1,min:0},
    {name:l('Abonament lunar, MDL','Абонемент в месяц, MDL'),max:100000,step:0.01,min:0},
  ]
  const [drivers,km,days,consumption,price,reduction,subscription]=values.map(Number)
  const valid=fields.every(({min,max,step},index)=>{
    const value=Number(values[index])
    return values[index]!==''&&value>=min&&value<=max&&(step!==1||Number.isInteger(value))
  })
  const monthlyDistance=drivers*km*days
  const savedDistance=monthlyDistance*reduction/100
  const fuelBefore=Math.round(monthlyDistance*consumption*price)
  const fuelAfter=Math.round((monthlyDistance-savedDistance)*consumption*price)
  const gross=fuelBefore-fuelAfter
  const net=gross-Math.round(subscription*100)
  const currency=(minor:number)=>money(minor,locale,'MDL')
  return <section className="panel">
    <SectionTitle title={l('Simulare cost combustibil','Расчёт расходов на топливо')}
      subtitle={l('Scenariu orientativ. Ajustează valorile pentru flota firmei.','Пример расчёта. Укажите параметры своего автопарка.')}/>
    <div className="panel-pad stack compact-stack">
      <div className="form-grid">
        {fields.map(({name,min,max,step},index)=><label className="field" key={index}>{name}
          <input type="number" inputMode={step===1?'numeric':'decimal'} min={min} max={max} step={step}
            value={values[index]} onChange={event=>{
              const value=event.currentTarget.value
              setValues(current=>current.map((item,i)=>i===index?value:item))
            }}/>
        </label>)}
      </div>
      <p className="hint">{l('Calculul folosește doar combustibilul și abonamentul. Reducerea distanței se verifică în pilot.',
        'В расчёте учтены только топливо и абонемент. Сокращение расстояния проверяется в пилоте.')}</p>
      {!valid&&<p role="status">{l('Completează toate câmpurile cu valori din limitele afișate la editare.',
        'Заполните все поля значениями из допустимого диапазона.')}</p>}
    </div>
    {valid&&<dl className="report-numbers fuel-estimate-results">
      <div><dt>{l('Distanță economisită lunar','Расстояние, сэкономленное за месяц')}</dt><dd>{formatNumber(savedDistance,locale,1)} {l('km','км')}</dd></div>
      <div><dt>{l('Combustibil înainte și după','Топливо до и после')}</dt><dd>{currency(fuelBefore)} → {currency(fuelAfter)}</dd></div>
      <div><dt>{l('Economie brută lunară','Экономия в месяц до вычета')}</dt><dd>{currency(gross)}</dd></div>
      <div><dt>{l('Rezultat după abonament','Результат после оплаты абонемента')}</dt><dd>{currency(net)} <small>{l('/ lună','/ мес.')}</small></dd>
        <small>{currency(net*12)} {l('/ an','/ год')}</small></div>
    </dl>}
  </section>
}
