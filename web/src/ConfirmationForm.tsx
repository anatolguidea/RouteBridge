import {useId,useRef,useState,type PointerEvent} from 'react'
import {EvidenceImageEditor,EvidenceImagePicker,SavedDocumentPreview} from './EvidenceImage'
import {Failure} from './components'
import {useLanguage} from './i18n'
import type {EvidencePolicy} from './types'
import type {Confirmation} from './offline'

function imageFromCanvas(canvas:HTMLCanvasElement,type:string,quality?:number):Promise<Blob> {
  return new Promise((resolve,reject)=>canvas.toBlob(image=>image?resolve(image):reject(Error('IMAGE_ENCODING_FAILED')),type,quality))
}

function waivesReceipt(exception:string) {
  return exception==='signature_refused'||exception==='signer_unavailable'
}

export function ConfirmationForm({pickup=false,policy,busy,blocked,onSubmit}:{pickup?:boolean;policy:EvidencePolicy;busy:boolean;blocked:boolean;
  onSubmit:(confirmation?:Confirmation)=>void}) {
  const {l}=useLanguage()
  const exceptionId=useId()
  const pad=useRef<HTMLCanvasElement>(null)
  const pen=useRef<{pointer:number;x:number;y:number}|null>(null)
  const [hasInk,setInk]=useState(false)
  const [sign,setSign]=useState(policy!=='optional')
  const [first,setFirst]=useState('')
  const [last,setLast]=useState('')
  const [scan,setScan]=useState<Blob|null>(null)
  const [scanDraft,setScanDraft]=useState<File>()
  const restoreCaptureFocus=useRef(false)
  const [showScan,setShowScan]=useState(policy==='receipt_and_document')
  const [exception,setException]=useState('')
  const [encoding,setEncoding]=useState(false)
  const [error,setError]=useState<unknown>()
  const receiptNeeded=(sign||policy!=='optional')&&!waivesReceipt(exception)
  const documentNeeded=policy==='receipt_and_document'&&exception!=='document_unavailable'
  const names=[first,last].map(name=>name.trim().normalize('NFC'))
  const validNames=names.every(name=>/^\p{L}[\p{L}\p{M} .'’\-]{0,79}$/u.test(name))

  function point(event:PointerEvent<HTMLCanvasElement>) {
    const target=event.currentTarget,box=target.getBoundingClientRect()
    return {x:(event.clientX-box.left)*target.width/box.width,y:(event.clientY-box.top)*target.height/box.height}
  }
  function draw(event:PointerEvent<HTMLCanvasElement>) {
    const prior=pen.current,context=event.currentTarget.getContext('2d')
    if(!prior||prior.pointer!==event.pointerId||!context)return
    const next=point(event)
    if(prior.x===next.x&&prior.y===next.y)return
    context.beginPath();context.lineWidth=5;context.lineCap='round';context.strokeStyle=getComputedStyle(event.currentTarget).color
    context.moveTo(prior.x,prior.y);context.lineTo(next.x,next.y);context.stroke()
    pen.current={...next,pointer:prior.pointer};setInk(true)
  }
  function clearSignature() {
    pen.current=null
    const canvas=pad.current
    if(canvas)canvas.getContext('2d')?.clearRect(0,0,canvas.width,canvas.height)
    setInk(false)
  }
  async function submit() {
    setError(undefined);setEncoding(true)
    try{
      const files:Confirmation['files']=[]
      if(receiptNeeded&&pad.current)
        files.push({kind:'RECEIPT',image:await imageFromCanvas(pad.current,'image/png'),signerFirstName:names[0],signerLastName:names[1]})
      if(scan)files.push({kind:'DOCUMENT',image:scan})
      onSubmit(files.length||exception?{files,exception:exception||undefined}:undefined)
    }catch(cause){setError(cause)}finally{setEncoding(false)}
  }
  const disabled=busy||encoding
  return <div className="stack compact-stack">
    <Failure error={error}/>
    {policy==='optional'&&<button type="button" className="text-button" aria-expanded={sign} disabled={disabled}
      onClick={()=>{setSign(value=>!value);clearSignature()}}>{pickup?l('Semnătura la ridicare','Подпись при заборе'):l('Semnătura destinatarului','Подпись получателя')}</button>}
    {receiptNeeded&&<div className="stack compact-stack">
      <div className="signature-names">
        <label className="field">{l('Prenumele semnatarului','Имя подписанта')}
          <input required maxLength={80} value={first} onChange={event=>setFirst(event.target.value)} disabled={disabled}/></label>
        <label className="field">{l('Numele semnatarului','Фамилия подписанта')}
          <input required maxLength={80} value={last} onChange={event=>setLast(event.target.value)} disabled={disabled}/></label>
      </div>
      <span>{pickup?l('Persoana care predă coletul semnează aici','Отправитель расписывается здесь'):l('Destinatarul sau reprezentantul semnează aici','Получатель или его представитель подписывает здесь')}</span>
      <div className="signature-area"><canvas ref={pad} width={800} height={360} role="img"
        aria-label={l('Suprafață de semnătură','Поле для подписи')}
        onPointerDown={event=>{
          if(disabled||event.button!==0||!event.isPrimary)return
          event.currentTarget.setPointerCapture(event.pointerId)
          pen.current={...point(event),pointer:event.pointerId}
        }}
        onPointerMove={draw} onPointerUp={()=>{pen.current=null}}
        onPointerCancel={()=>{pen.current=null}} onLostPointerCapture={()=>{pen.current=null}}/></div>
      <button type="button" className="text-button" disabled={!hasInk||disabled} onClick={clearSignature}>
        {l('Șterge semnătura','Очистить подпись')}</button>
    </div>}
    <span className="sr-only" role="status">{receiptNeeded&&hasInk?l('Semnătură capturată','Подпись добавлена'):''}</span>
    {policy!=='receipt_and_document'&&<button type="button" className="text-button" aria-expanded={showScan} disabled={disabled||!!scanDraft}
      onClick={()=>{setShowScan(value=>!value);setScan(null);restoreCaptureFocus.current=false}}>{l('Act de livrare','Документ о доставке')}</button>}
    {showScan&&<div className="stack compact-stack">
      {scanDraft?<EvidenceImageEditor file={scanDraft} kind="DOCUMENT" disabled={disabled}
        onApply={image=>{setScan(image);setScanDraft(undefined)}} onCancel={()=>setScanDraft(undefined)}/>:<>
        {scan&&<SavedDocumentPreview image={scan} onRemove={()=>setScan(null)} disabled={disabled}/>}
        <EvidenceImagePicker kind="DOCUMENT" disabled={disabled} replace={!!scan} restoreFocus={restoreCaptureFocus.current}
          onPick={file=>{restoreCaptureFocus.current=true;setScanDraft(file)}}/>
      </>}
    </div>}
    {policy!=='optional'&&<div className="field">
      <label htmlFor={exceptionId}>{l('Excepție documentară','Исключение по документам')}</label>
      <select id={exceptionId} value={exception} disabled={disabled} onChange={event=>{
        const next=event.target.value
        if(waivesReceipt(next))clearSignature()
        setException(next)
      }}>
        <option value="">{l('Confirmare standard','Стандартное подтверждение')}</option>
        <option value="signature_refused">{l('Destinatarul refuză semnătura','Получатель отказывается подписывать')}</option>
        <option value="signer_unavailable">{l('Semnatarul nu este disponibil','Подписант недоступен')}</option>
        {policy==='receipt_and_document'&&<option value="document_unavailable">{l('Actul nu este disponibil','Документ недоступен')}</option>}
      </select>
    </div>}
    <div className="form-actions"><button className="button primary" type="button" disabled={disabled||blocked||!!scanDraft||
      receiptNeeded&&(!hasInk||!validNames)||documentNeeded&&!scan} onClick={()=>void submit()}>
      {l('Salvează rezultatul','Сохранить результат')}</button></div>
  </div>
}
