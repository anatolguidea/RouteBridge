import {useEffect,useId,useLayoutEffect,useRef,useState} from 'react'
import {Camera,RotateCw,ScanLine} from 'lucide-react'
import {Failure} from './components'
import {useLanguage} from './i18n'

type ImageKind='DOCUMENT'|'PHOTO'
const sides=['top','right','bottom','left'] as const
type Crop=Record<typeof sides[number],number>
const noCrop:Crop={top:0,right:0,bottom:0,left:0}
const maxPixels=64_000_000
const pngSignature=[137,80,78,71,13,10,26,10]

async function validateImage(file:File) {
  if (file.size>20*1024**2) throw new Error('EVIDENCE_IMAGE_SIZE')
  if (!['image/jpeg','image/png'].includes(file.type)) throw new Error('INVALID_DOCUMENT_IMAGE')
  const bytes=new Uint8Array(await file.slice(0,1024**2).arrayBuffer())
  const data=new DataView(bytes.buffer)
  let width=0,height=0
  if (file.type==='image/png' && bytes.length>=33 && pngSignature.every((byte,i)=>byte===bytes[i])
    && data.getUint32(8)===13 && data.getUint32(12)===0x49484452) {
    width=data.getUint32(16);height=data.getUint32(20)
  } else if (file.type==='image/jpeg' && bytes[0]===0xff && bytes[1]===0xd8) {
    for (let position=2;position+4<bytes.length;) {
      if (bytes[position++]!==0xff) break
      while (bytes[position]===0xff) position++
      const marker=bytes[position++]
      if (marker===0xda || marker===0xd9 || position+2>bytes.length) break
      const length=data.getUint16(position)
      if (length<2 || position+length>bytes.length) break
      // JPEG start-of-frame markers carry the raster dimensions before compressed scan data.
      if (marker>=0xc0 && marker<=0xcf && ![0xc4,0xc8,0xcc].includes(marker) && length>=8) {
        height=data.getUint16(position+3);width=data.getUint16(position+5)
        break
      }
      position+=length
    }
  }
  if (!width || !height) throw new Error('INVALID_DOCUMENT_IMAGE')
  if (width*height>maxPixels) throw new Error('EVIDENCE_IMAGE_DIMENSIONS')
}

function drawImage(canvas:HTMLCanvasElement,image:HTMLImageElement,quarterTurns:number,crop:Crop,limit:number) {
  const sourceWidth=image.naturalWidth,sourceHeight=image.naturalHeight
  const sideways=quarterTurns%2===1
  const width=sideways?sourceHeight:sourceWidth,height=sideways?sourceWidth:sourceHeight
  const visibleWidth=width*(100-crop.left-crop.right)/100,visibleHeight=height*(100-crop.top-crop.bottom)/100
  const scale=Math.min(1,limit/Math.max(visibleWidth,visibleHeight))
  canvas.width=Math.max(1,Math.round(visibleWidth*scale));canvas.height=Math.max(1,Math.round(visibleHeight*scale))
  const context=canvas.getContext('2d')
  if (!context) throw new Error('IMAGE_ENCODING_FAILED')
  context.fillStyle='#fff'
  context.fillRect(0,0,canvas.width,canvas.height)
  context.imageSmoothingQuality='high'
  context.scale(canvas.width/visibleWidth,canvas.height/visibleHeight)
  context.translate(width*(.5-crop.left/100),height*(.5-crop.top/100))
  context.rotate(quarterTurns*Math.PI/2)
  context.drawImage(image,-sourceWidth/2,-sourceHeight/2)
}

async function compressImage(source:HTMLImageElement,quarterTurns:number,crop:Crop,kind:ImageKind) {
  const output=document.createElement('canvas')
  drawImage(output,source,quarterTurns,crop,kind==='DOCUMENT'?2200:1920)
  try {
    for (const quality of [.91,.84,.76,.68]) {
      const image=await new Promise<Blob|null>(resolve=>output.toBlob(resolve,'image/jpeg',quality))
      if (image?.type==='image/jpeg' && image.size>=8 && image.size<=5*1024**2) return image
    }
    throw new Error('IMAGE_ENCODING_FAILED')
  } finally {
    output.width=0;output.height=0
  }
}

export function EvidenceImagePicker({kind,onPick,disabled,replace=false,restoreFocus=false}:{kind:ImageKind;onPick:(file:File)=>void;
  disabled:boolean;replace?:boolean;restoreFocus?:boolean}) {
  const {l}=useLanguage()
  const input=useRef<HTMLInputElement>(null)
  const document=kind==='DOCUMENT'
  return <>
    <input ref={input} type="file" accept="image/jpeg,image/png" capture="environment" hidden disabled={disabled}
      aria-label={document?l('Fișier act','Файл документа'):l('Fișier fotografie','Файл фотографии')}
      onChange={event=>{
        const file=event.currentTarget.files?.[0]
        event.currentTarget.value=''
        if(file)onPick(file)
      }}/>
    <button className="button secondary" type="button" disabled={disabled} autoFocus={restoreFocus} onClick={()=>input.current?.click()}>
      {document?<ScanLine size={17}/>:<Camera size={17}/>}
      {document?(replace?l('Înlocuiește actul','Заменить документ'):l('Scanează un act','Сканировать документ')):
        l('Adaugă o fotografie','Добавить фото')}
    </button>
  </>
}

export function EvidenceImageEditor({file,kind,disabled,onApply,onCancel}:{file:File;kind:ImageKind;disabled:boolean;
  onApply:(image:Blob)=>void|Promise<void>;onCancel:()=>void}) {
  const {l}=useLanguage()
  const editor=useRef<HTMLElement>(null)
  const canvas=useRef<HTMLCanvasElement>(null)
  const active=useRef(false)
  const [image,setImage]=useState<HTMLImageElement>()
  const [rotation,setRotation]=useState(0)
  const [crop,setCrop]=useState<Crop>(noCrop)
  const [processing,setProcessing]=useState(false)
  const [error,setError]=useState<unknown>()
  const headingId=useId()
  const document=kind==='DOCUMENT'
  const locked=disabled||processing
  const margins={top:l('Sus','Сверху'),right:l('Dreapta','Справа'),bottom:l('Jos','Снизу'),left:l('Stânga','Слева')}

  useEffect(()=>{
    active.current=true
    editor.current?.focus()
    let disposed=false
    let url:string|undefined
    void validateImage(file).then(async()=>{
      if(disposed)return
      url=URL.createObjectURL(file)
      const source=new Image()
      source.src=url
      await source.decode().catch(()=>{throw new Error('INVALID_DOCUMENT_IMAGE')})
      if(disposed)return
      if(!source.naturalWidth||!source.naturalHeight||source.naturalWidth*source.naturalHeight>maxPixels)
        throw new Error('EVIDENCE_IMAGE_DIMENSIONS')
      setImage(source)
    }).catch(failure=>{if(!disposed)setError(failure)})
    return ()=>{disposed=true;active.current=false;if(url)URL.revokeObjectURL(url)}
  },[file])

  useLayoutEffect(()=>{
    if(!image||!canvas.current)return
    try {drawImage(canvas.current,image,rotation,crop,960)}
    catch(failure){setImage(undefined);setError(failure)}
  },[image,rotation,crop])

  async function apply() {
    if(!image||locked)return
    setError(undefined);setProcessing(true)
    try {
      const edited=await compressImage(image,rotation,crop,kind)
      if(active.current)await onApply(edited)
    } catch(failure){if(active.current)setError(failure)}
    finally {if(active.current)setProcessing(false)}
  }

  return <section ref={editor} tabIndex={-1} className="document-review" aria-labelledby={headingId} aria-busy={processing}>
    <h3 id={headingId}>{document?l('Verifică actul','Проверьте документ'):l('Verifică fotografia','Проверьте фото')}</h3>
    {image?<div className="document-image"><canvas ref={canvas} role="img"
      aria-label={document?l('Previzualizare act','Предпросмотр документа'):l('Previzualizare fotografie','Предпросмотр фото')}/></div>:
      !error&&<p className="hint" role="status">{l('Se deschide imaginea…','Изображение открывается…')}</p>}
    <Failure error={error}/>
    {image&&<>
      <div className="document-tools">
        <button className="button secondary" type="button" disabled={locked} onClick={()=>{
          setRotation(value=>(value+1)%4)
          setCrop(value=>({top:value.left,right:value.top,bottom:value.right,left:value.bottom}))
        }}><RotateCw size={16}/>{l('Rotește','Повернуть')}</button>
        {(rotation!==0||sides.some(side=>crop[side]!==0))&&<button className="text-button" type="button" disabled={locked}
          onClick={()=>{setRotation(0);setCrop(noCrop)}}>{l('Resetează editarea','Сбросить правки')}</button>}
      </div>
      <details>
        <summary>{l('Decupează marginile','Обрезать поля')}</summary>
        <div className="document-crop">
          {sides.map(side=><label className="field" key={side}><span className="document-crop-label">{margins[side]}
            {crop[side]>0&&<small aria-hidden="true">{crop[side]}%</small>}</span>
            <input type="range" min="0" max="45" step="1" value={crop[side]} aria-valuetext={`${crop[side]}%`} disabled={locked}
              onChange={event=>{const value=event.currentTarget.valueAsNumber;setCrop(previous=>({...previous,[side]:value}))}}/>
          </label>)}
        </div>
      </details>
    </>}
    <div className="document-tools document-actions">
      <button className="button secondary" type="button" disabled={locked} onClick={onCancel}>{l('Renunță','Отменить')}</button>
      {image&&<button className="button primary" type="button" disabled={locked} onClick={()=>void apply()}>
        {processing?l('Se pregătește…','Подготовка…'):document?l('Folosește actul','Использовать документ'):l('Folosește fotografia','Использовать фото')}
      </button>}
    </div>
  </section>
}

export function SavedDocumentPreview({image,onRemove,disabled}:{image:Blob;onRemove:()=>void;disabled:boolean}) {
  const {l}=useLanguage()
  const [url,setUrl]=useState('')
  useEffect(()=>{
    const preview=URL.createObjectURL(image)
    setUrl(preview)
    return ()=>URL.revokeObjectURL(preview)
  },[image])
  return <div className="document-review">
    {url&&<div className="document-image"><img src={url} alt={l('Act atașat','Прикреплённый документ')}/></div>}
    <button className="text-button" type="button" disabled={disabled} onClick={onRemove}>{l('Elimină actul','Удалить документ')}</button>
  </div>
}
