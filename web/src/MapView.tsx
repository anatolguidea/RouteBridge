import {useEffect,useRef,useState} from 'react'
import maplibregl,{type GeoJSONSource,type StyleSpecification} from 'maplibre-gl'
import {LocateFixed,MapPin} from 'lucide-react'
import type {GeoLine} from './types'
import {useLanguage} from './i18n'
import {PIN_COLOR} from './cartography'
import 'maplibre-gl/dist/maplibre-gl.css'

export type MapItem={id:string;lat:number;lon:number;label:string;kind?:'depot'|'stop';color?:string;number?:number}
type Line={geometry:GeoLine;color:string}
const noLines:Line[]=[]
const customStyle=import.meta.env.VITE_MAP_STYLE_URL
const optionalBase:StyleSpecification={
  version:8,
  sources:{city:{type:'geojson',data:'/map/chisinau.geojson',attribution:'© OpenStreetMap contributors · Geofabrik'}},
  layers:[
    {id:'paper',type:'background',paint:{'background-color':'#e8f0fa'}},
    {id:'green',type:'fill',source:'city',filter:['==','kind','park'],paint:{'fill-color':'#d9e8e0','fill-opacity':0.86}},
    {id:'water',type:'fill',source:'city',filter:['==','kind','water'],paint:{'fill-color':'#c7def5','fill-opacity':0.93}},
    {id:'threads',type:'line',source:'city',filter:['==','kind','minor'],
      paint:{'line-color':'#f8fbff','line-width':['interpolate',['linear'],['zoom'],10,0.35,14,2.9]}},
    {id:'road-edge',type:'line',source:'city',filter:['==','kind','major'],
      paint:{'line-color':'#bfcee3','line-width':['interpolate',['linear'],['zoom'],10,1.5,14,7]}},
    {id:'road-fill',type:'line',source:'city',filter:['==','kind','major'],
      paint:{'line-color':'#f4f8ff','line-width':['interpolate',['linear'],['zoom'],10,0.7,14,5.6]}},
  ]
}
const empty:StyleSpecification={version:8,sources:{},layers:[{id:'paper',type:'background',paint:{'background-color':'#e8f0fa'}}]}
function lineData(lines:Line[]) {
  return {type:'FeatureCollection' as const,features:lines.map(line=>({
    type:'Feature' as const,geometry:line.geometry,properties:{color:line.color}
  }))}
}
function fitItems(instance:maplibregl.Map,items:MapItem[],lines:Line[],compact:boolean) {
  const bounds=new maplibregl.LngLatBounds()
  items.forEach(item=>bounds.extend([item.lon,item.lat]))
  lines.forEach(line=>line.geometry.coordinates.forEach(point=>bounds.extend(point)))
  if(bounds.isEmpty())return
  instance.fitBounds(bounds,{padding:compact?42:55,maxZoom:15,duration:0})
}
export default function MapView({items,lines=noLines,onPick,compact=false,demo=false,offline=false}:
  {items:MapItem[];lines?:Line[];onPick?:(lat:number,lon:number)=>void;compact?:boolean;demo?:boolean;offline?:boolean}) {
  const {l,lang}=useLanguage()
  const host=useRef<HTMLDivElement>(null)
  const map=useRef<maplibregl.Map|null>(null)
  const markers=useRef<maplibregl.Marker[]>([])
  const picked=useRef(onPick)
  const framing=useRef({items,lines,compact})
  const [loaded,setLoaded]=useState(false)
  const [failed,setFailed]=useState(false)
  useEffect(()=>{picked.current=onPick},[onPick])
  useEffect(()=>{framing.current={items,lines,compact}},[items,lines,compact])
  useEffect(()=>{
    if (!host.current) return
    setLoaded(false);setFailed(false)
    let instance:maplibregl.Map
    try {
      instance=new maplibregl.Map({container:host.current,style:offline?empty:customStyle|| (demo?optionalBase:empty),
        center:[28.854,47.028],zoom:11.45,maxZoom:19,attributionControl:false,locale:{
          'NavigationControl.ZoomIn':l('Mărește harta','Увеличить масштаб'),
          'NavigationControl.ZoomOut':l('Micșorează harta','Уменьшить масштаб'),
          'AttributionControl.ToggleAttribution':l('Sursele hărții','Источники карты'),
          'Map.Title':l('Hartă interactivă','Интерактивная карта')
        }})
    } catch {setFailed(true);return}
    map.current=instance
    instance.addControl(new maplibregl.NavigationControl({showCompass:false}),'top-right')
    instance.addControl(new maplibregl.AttributionControl({compact:true}),'bottom-right')
    instance.on('click',e=>picked.current?.(Number(e.lngLat.lat.toFixed(6)),Number(e.lngLat.lng.toFixed(6))))
    instance.on('load',()=>{
      instance.addSource('routebridge-lines',{type:'geojson',data:lineData(framing.current.lines)})
      instance.addLayer({id:'routebridge-halo',type:'line',source:'routebridge-lines',layout:{'line-join':'round','line-cap':'round'},
        paint:{'line-color':'#ffffff','line-width':8,'line-opacity':0.9}})
      instance.addLayer({id:'routebridge-line',type:'line',source:'routebridge-lines',layout:{'line-join':'round','line-cap':'round'},
        paint:{'line-color':['get','color'],'line-width':4.5}})
      setLoaded(true)
    })
    const placeLabels: maplibregl.Marker[]=[]
    if(demo&&!customStyle&&!offline)for(const [name,lon,lat] of [
      ['Buiucani',28.8004,47.0390],['Rîșcani',28.8686,47.0592],['Ciocana',28.9049,47.0420],
      ['Centru',28.8411,47.0200],['Botanica',28.8776,47.0029],
    ] as const){
      const element=document.createElement('span')
      element.className='map-place-label'
      element.setAttribute('aria-hidden','true')
      element.textContent=name
      placeLabels.push(new maplibregl.Marker({element}).setLngLat([lon,lat]).addTo(instance))
    }
    instance.on('error',e=>{if (!instance.isStyleLoaded() && !('sourceId' in e)) setFailed(true)})
    let width=host.current.clientWidth
    const observer=new ResizeObserver(([entry])=>{
      const nextWidth=entry.target.clientWidth
      instance.resize()
      if(width!==nextWidth&&markers.current.length){
        fitItems(instance,framing.current.items,framing.current.lines,framing.current.compact)
      }
      width=nextWidth
    })
    observer.observe(host.current)
    return ()=>{observer.disconnect();placeLabels.forEach(marker=>marker.remove());markers.current.forEach(m=>m.remove());markers.current=[];map.current=null;instance.remove()}
  },[demo,lang,offline])
  const center=()=>{
    const instance=map.current
    if(instance)fitItems(instance,items,lines,compact)
  }
  useEffect(()=>{
    const instance=map.current
    if (!instance||!loaded) return
    markers.current.forEach(marker=>marker.remove())
    markers.current=items.map(item=>{
      const button=document.createElement('button')
      button.type='button'
      button.className='map-marker '+(item.kind==='depot'?'depot':'')
      button.style.setProperty('--marker',item.color||PIN_COLOR)
      button.textContent=item.kind==='depot'?'D':item.number?String(item.number):''
      button.title=item.label
      button.setAttribute('aria-label',item.label)
      const content=document.createElement('span')
      content.textContent=item.label
      return new maplibregl.Marker({element:button}).setLngLat([item.lon,item.lat])
        .setPopup(new maplibregl.Popup({offset:16}).setDOMContent(content)).addTo(instance)
    })
    center()
    // Coordinates are updated together with markers.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  },[items,lines,loaded,compact])
  useEffect(()=>{
    const source=loaded?map.current?.getSource<GeoJSONSource>('routebridge-lines'):null
    source?.setData(lineData(lines))
  },[lines,loaded])
  return <div className={'map-frame '+(compact?'compact':'')}>
    <div className="map-canvas" ref={host} aria-label={l('Harta livrărilor','Карта доставок')}/>
    {failed&&<div className="map-fallback"><MapPin size={23}/>{l('Harta nu este disponibilă. Folosește lista de opriri.','Карта недоступна. Используйте список остановок.')}</div>}
    {loaded&&items.length>0&&<button className="map-center icon-button" title={l('Încadrează opririle','Показать остановки')} onClick={center}><LocateFixed size={18}/></button>}
    {(offline||!customStyle)&&<span className="map-note">{offline?l('Traseu descărcat','Загруженный маршрут'):
      demo?l('Chișinău · hartă locală','Кишинёв · локальная карта'):l('Coordonate · fără hartă de fundal','Координаты · без подложки')}</span>}
  </div>
}
