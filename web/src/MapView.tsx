import {useEffect,useRef,useState} from 'react'
import type {GeoJSONSource,Map as InteractiveMap,Marker,StyleSpecification} from 'maplibre-gl'
import {LocateFixed,MapPin} from 'lucide-react'
import type {GeoLine} from './types'
import {useLanguage} from './i18n'
import {PIN_COLOR} from './cartography'

export type MapItem={id:string;lat:number;lon:number;label:string;kind?:'depot'|'stop';color?:string;number?:number}
type Line={geometry:GeoLine;color:string}
type Bounds=[[west:number,south:number],[east:number,north:number]]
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
function routeBounds(items:MapItem[],lines:Line[]):Bounds|null {
  let west=Infinity,south=Infinity,east=-Infinity,north=-Infinity
  function extend(lon:number,lat:number) {
    west=Math.min(west,lon);south=Math.min(south,lat)
    east=Math.max(east,lon);north=Math.max(north,lat)
  }
  items.forEach(({lon,lat})=>extend(lon,lat))
  lines.forEach(({geometry})=>geometry.coordinates.forEach(([lon,lat])=>extend(lon,lat)))
  return Number.isFinite(west)?[[west,south],[east,north]]:null
}
function fitItems(instance:InteractiveMap,items:MapItem[],lines:Line[],compact:boolean) {
  const bounds=routeBounds(items,lines)
  if(bounds)instance.fitBounds(bounds,{padding:compact?42:55,maxZoom:15,duration:0})
}

function RoutePreview({items,lines,label}:{items:MapItem[];lines:Line[];label:string}) {
  const host=useRef<HTMLCanvasElement>(null)
  useEffect(()=>{
    const canvas=host.current
    const paint=canvas?.getContext('2d')
    const bounds=routeBounds(items,lines)
    if(!canvas||!paint||!bounds)return
    const [[west,south],[east,north]]=bounds
    const centerLon=(west+east)/2,centerLat=(south+north)/2
    const longitudeScale=Math.cos(centerLat*Math.PI/180)
    const theme=getComputedStyle(canvas)
    const surface=theme.getPropertyValue('--surface').trim()||'#fff'
    const padding={horizontal:32,vertical:52}
    const density=Math.min(window.devicePixelRatio||1,2)
    const draw=()=>{
      const width=canvas.clientWidth,height=canvas.clientHeight
      if(width<=padding.horizontal*2||height<=padding.vertical*2)return
      const pixelWidth=Math.round(width*density),pixelHeight=Math.round(height*density)
      if(canvas.width!==pixelWidth)canvas.width=pixelWidth
      if(canvas.height!==pixelHeight)canvas.height=pixelHeight
      paint.setTransform(density,0,0,density,0,0)
      paint.clearRect(0,0,width,height)
      const scale=Math.min((width-padding.horizontal*2)/Math.max((east-west)*longitudeScale,.00001),
        (height-padding.vertical*2)/Math.max(north-south,.00001))
      const project=(lon:number,lat:number):[number,number]=>[
        width/2+(lon-centerLon)*longitudeScale*scale,height/2-(lat-centerLat)*scale]
      paint.lineJoin='round';paint.lineCap='round'
      for(const {geometry:{coordinates},color} of lines){
        if(coordinates.length<2)continue
        paint.beginPath();paint.moveTo(...project(...coordinates[0]))
        for(let index=1;index<coordinates.length;index++)paint.lineTo(...project(...coordinates[index]))
        paint.strokeStyle=surface;paint.lineWidth=8;paint.stroke()
        paint.strokeStyle=color;paint.lineWidth=4.5;paint.stroke()
      }
      paint.font='650 12px '+theme.fontFamily
      paint.textAlign='center';paint.textBaseline='middle'
      for(const item of items){
        const [x,y]=project(item.lon,item.lat)
        paint.beginPath();paint.arc(x,y,item.number?11:5,0,Math.PI*2)
        paint.fillStyle=item.color||PIN_COLOR;paint.fill()
        paint.strokeStyle=surface;paint.lineWidth=2;paint.stroke()
        if(item.number){paint.fillStyle=surface;paint.fillText(String(item.number),x,y)}
      }
    }
    draw()
    const observer=new ResizeObserver(draw)
    observer.observe(canvas)
    return ()=>observer.disconnect()
  },[items,lines])
  return <canvas className="map-canvas" ref={host} role="img" aria-label={label}/>
}

export default function MapView({items,lines=noLines,onPick,compact=false,demo=false,offline=false,routePreview=false}:
  {items:MapItem[];lines?:Line[];onPick?:(lat:number,lon:number)=>void;compact?:boolean;demo?:boolean;offline?:boolean;routePreview?:boolean}) {
  const {l,lang}=useLanguage()
  const host=useRef<HTMLDivElement>(null)
  const map=useRef<InteractiveMap|null>(null)
  const markers=useRef<Marker[]>([])
  const picked=useRef(onPick)
  const framing=useRef({items,lines,compact})
  const [renderer,setRenderer]=useState<typeof import('./mapRenderer').default>()
  const [loaded,setLoaded]=useState(false)
  const [failed,setFailed]=useState(false)
  useEffect(()=>{picked.current=onPick},[onPick])
  useEffect(()=>{framing.current={items,lines,compact}},[items,lines,compact])
  useEffect(()=>{
    if(renderer||offline&&routePreview)return
    let active=true
    setFailed(false)
    void import('./mapRenderer').then(module=>{
      if(active)setRenderer(module.default)
    },()=>{
      if(active)setFailed(true)
    })
    return ()=>{active=false}
  },[renderer,offline,routePreview])
  useEffect(()=>{
    if (!host.current||!renderer) return
    setLoaded(false);setFailed(false)
    let instance:InteractiveMap
    try {
      instance=new renderer.Map({container:host.current,style:offline?empty:customStyle|| (demo?optionalBase:empty),
        center:[28.854,47.028],zoom:11.45,maxZoom:19,attributionControl:false,locale:{
          'NavigationControl.ZoomIn':l('Mărește harta','Увеличить масштаб'),
          'NavigationControl.ZoomOut':l('Micșorează harta','Уменьшить масштаб'),
          'AttributionControl.ToggleAttribution':l('Sursele hărții','Источники карты'),
          'Map.Title':l('Hartă interactivă','Интерактивная карта')
        }})
    } catch {setFailed(true);return}
    map.current=instance
    instance.addControl(new renderer.NavigationControl({showCompass:false}),'top-right')
    instance.addControl(new renderer.AttributionControl({compact:true}),'bottom-right')
    instance.on('click',e=>picked.current?.(Number(e.lngLat.lat.toFixed(6)),Number(e.lngLat.lng.toFixed(6))))
    instance.on('load',()=>{
      instance.addSource('routebridge-lines',{type:'geojson',data:lineData(framing.current.lines)})
      instance.addLayer({id:'routebridge-halo',type:'line',source:'routebridge-lines',layout:{'line-join':'round','line-cap':'round'},
        paint:{'line-color':'#ffffff','line-width':8,'line-opacity':0.9}})
      instance.addLayer({id:'routebridge-line',type:'line',source:'routebridge-lines',layout:{'line-join':'round','line-cap':'round'},
        paint:{'line-color':['get','color'],'line-width':4.5}})
      setLoaded(true)
      setFailed(false)
    })
    instance.on('webglcontextlost',()=>{setLoaded(false);setFailed(true)})
    instance.on('webglcontextrestored',()=>instance.once('idle',()=>{setLoaded(true);setFailed(false)}))
    const placeLabels:Marker[]=[]
    if(demo&&!customStyle&&!offline)for(const [name,lon,lat] of [
      ['Buiucani',28.8004,47.0390],['Rîșcani',28.8686,47.0592],['Ciocana',28.9049,47.0420],
      ['Centru',28.8411,47.0200],['Botanica',28.8776,47.0029],
    ] as const){
      const element=document.createElement('span')
      element.className='map-place-label'
      element.setAttribute('aria-hidden','true')
      element.textContent=name
      placeLabels.push(new renderer.Marker({element}).setLngLat([lon,lat]).addTo(instance))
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
  },[renderer,demo,lang,offline])
  const center=()=>{
    const instance=map.current
    if(instance)fitItems(instance,items,lines,compact)
  }
  useEffect(()=>{
    const instance=map.current
    if (!instance||!loaded||!renderer) return
    markers.current.forEach(marker=>marker.remove())
    markers.current=items.map(item=>{
      const button=document.createElement('button')
      button.type='button'
      button.className='map-marker '+(item.kind==='depot'?'depot':'')
      button.style.setProperty('--marker',item.color||PIN_COLOR)
      button.textContent=item.kind==='depot'?'D':item.number?String(item.number):''
      button.title=item.label
      button.setAttribute('aria-label',item.label)
      button.setAttribute('aria-expanded','false')
      // Native buttons already dispatch a keyboard click. MapLibre also toggles on keypress.
      button.addEventListener('keypress',event=>{
        if(event.key==='Enter'||event.key===' ')event.stopImmediatePropagation()
      })
      const content=document.createElement('span')
      content.textContent=item.label
      const popup=new renderer.Popup({offset:16}).setDOMContent(content)
      popup.on('open',()=>button.setAttribute('aria-expanded','true'))
      popup.on('close',()=>button.setAttribute('aria-expanded','false'))
      const marker=new renderer.Marker({element:button}).setLngLat([item.lon,item.lat]).setPopup(popup).addTo(instance)
      button.addEventListener('click',event=>{
        if(event.detail!==0)return
        event.stopPropagation()
        marker.togglePopup()
      })
      return marker
    })
    center()
    // Coordinates are updated together with markers.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  },[items,lines,loaded,compact,renderer])
  useEffect(()=>{
    const source=loaded?map.current?.getSource<GeoJSONSource>('routebridge-lines'):null
    source?.setData(lineData(lines))
  },[lines,loaded])
  const showPreview=routePreview&&(!loaded||failed)&&(items.length>0||lines.some(line=>line.geometry.coordinates.length>0))
  const note=offline?l('Traseu descărcat','Загруженный маршрут'):
    showPreview?l('Traseu fără hartă de fundal','Маршрут без подложки'):
    !customStyle?(demo?l('Chișinău · hartă locală','Кишинёв · локальная карта'):
      l('Coordonate · fără hartă de fundal','Координаты · без подложки')):null
  return <div className={'map-frame '+(compact?'compact':'')}>
    <div className="map-canvas" ref={host} inert={showPreview} aria-label={l('Harta livrărilor','Карта доставок')}/>
    {showPreview&&<RoutePreview items={items} lines={lines} label={l('Traseul și opririle','Маршрут и остановки')}/>}
    {!loaded&&!showPreview&&<div className="map-fallback" role="status"><MapPin size={23} aria-hidden="true"/>
      {failed?l('Harta nu este disponibilă. Folosește lista de opriri.','Карта недоступна. Используйте список остановок.'):
        l('Se încarcă harta…','Карта загружается…')}</div>}
    {loaded&&!showPreview&&items.length>0&&<button className="map-center icon-button" title={l('Încadrează opririle','Показать остановки')} onClick={center}><LocateFixed size={18}/></button>}
    {note&&<span className="map-note">{note}</span>}
  </div>
}
