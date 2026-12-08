import {useId,useRef,useState,type PointerEvent} from 'react'
import {Camera,PenLine,ScanLine,Shield} from 'lucide-react'
import {api,post,useQuery} from './api'
import {Dialog,Empty,Failure,Loading} from './components'
import {label,savedOnPhone,useLanguage,type L} from './i18n'
import {saveProof,type LocalEvent,type LocalProof,type ProofKind} from './offline'
import type {Profile} from './types'
import {ScopedDownload} from './ScopedDownload'
import {EvidenceImageEditor,EvidenceImagePicker} from './EvidenceImage'

type ProofFile={id:string;image:Blob}
type ImageDraft={id:string;file:File;kind:'PHOTO'|'DOCUMENT'}
type Point={x:number;y:number}
type Capture={profile:Profile;event?:LocalEvent;files:LocalProof[];onSaved:()=>void}
type ProofRow={id:string;kind:ProofKind;size_bytes:number;held:boolean;signer_first_name?:string;signer_last_name?:string}

export function proofLabel(kind:ProofKind,l:L,warehouseLoading=false) {
  if(kind==='DOCUMENT')return l('Act scanat','Скан документа')
  if(kind==='HANDOVER')return warehouseLoading?l('Predare la încărcare','Выдача груза при погрузке'):l('Primire la depozit','Приём на складе')
  if(kind==='RECEIPT')return l('Confirmare semnată','Подписанное подтверждение')
  if(kind==='SIGNATURE')return l('Semnătură','Подпись')
  return l('Fotografie','Фото')
}

function canvasPoint(event:PointerEvent<HTMLCanvasElement>):Point {
  const canvas=event.currentTarget
  const bounds=canvas.getBoundingClientRect()
  return {x:(event.clientX-bounds.left)*canvas.width/bounds.width,
    y:(event.clientY-bounds.top)*canvas.height/bounds.height}
}

export function ProofButton({attempt,reconciliation,loadingRoute,loadingStop,handoverStop,capture,allowSignature=false,online=true,manage=false}: {
  attempt?:string;reconciliation?:string;loadingRoute?:string;loadingStop?:string;handoverStop?:string;capture?:Capture;allowSignature?:boolean;online?:boolean;manage?:boolean
}) {
  const {l}=useLanguage()
  const [open,setOpen]=useState(false)
  const [revision,setRevision]=useState(0)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  const [showPad,setShowPad]=useState(false)
  const [hasInk,setHasInk]=useState(false)
  const [firstName,setFirstName]=useState('')
  const [lastName,setLastName]=useState('')
  const [removing,setRemoving]=useState<string>()
  const [eraseReason,setEraseReason]=useState('')
  const [erasureQueued,setErasureQueued]=useState(false)
  const [imageDraft,setImageDraft]=useState<ImageDraft>()
  const restoreCaptureFocus=useRef<ImageDraft['kind']|undefined>(undefined)
  const signatureId=useId()
  const canvas=useRef<HTMLCanvasElement>(null)
  const stroke=useRef<{id:number;point:Point;context:CanvasRenderingContext2D}|null>(null)
  const signatureFile=useRef<ProofFile|null>(null)
  const event=capture?.event
  const eventId=reconciliation||(event?.status==='RECONCILE'?event.id:undefined)
  const isLoading=!!(loadingRoute||loadingStop)
  const title=loadingRoute?l('Dovezi la încărcare','Подтверждения погрузки'):loadingStop?l('Acte la încărcare','Документы при погрузке'):
    handoverStop?l('Primire la depozit','Приём на складе'):l('Dovezi de livrare','Подтверждения доставки')
  const target=loadingStop?'loading_stop_id='+loadingStop:handoverStop?'handover_stop_id='+handoverStop:loadingRoute?'loading_route_id='+loadingRoute:eventId?'reconciliation_event_id='+eventId:attempt?'attempt_id='+attempt:null
  const serverReadable=online&&(!event||event.status==='ACCEPTED'||event.status==='RECONCILE')
  const files=capture?.files.filter(item=>loadingStop?item.loadingStop===loadingStop:handoverStop?item.handoverStop===handoverStop:
    loadingRoute?item.loadingRoute===loadingRoute:item.attempt===attempt&&item.eventId===event?.id)||[]
  const data=useQuery<{items:ProofRow[]}>(
    open&&target&&serverReadable?'/v1/proofs?'+target:null,revision+files.length)
  const hasLoadingHandover=!!loadingRoute&&(files.some(item=>item.kind==='HANDOVER')||
    (serverReadable&&!!data.data?.items.some(item=>item.kind==='HANDOVER')))

  function clearSignature() {
    const pad=canvas.current
    if(pad)pad.getContext('2d')?.clearRect(0,0,pad.width,pad.height)
    stroke.current=null
    signatureFile.current=null
    setHasInk(false)
  }
  function beginStroke(event:PointerEvent<HTMLCanvasElement>) {
    if(busy||stroke.current||event.button!==0||!event.isPrimary)return
    const context=event.currentTarget.getContext('2d')
    if(!context)return
    context.strokeStyle=getComputedStyle(event.currentTarget).color
    context.lineWidth=5
    context.lineCap='round'
    event.currentTarget.setPointerCapture(event.pointerId)
    stroke.current={id:event.pointerId,point:canvasPoint(event),context}
  }
  function drawStroke(event:PointerEvent<HTMLCanvasElement>) {
    const active=stroke.current
    if(busy||active?.id!==event.pointerId)return
    const point=canvasPoint(event)
    if(point.x===active.point.x&&point.y===active.point.y)return
    const {context}=active
    context.beginPath()
    context.moveTo(active.point.x,active.point.y)
    context.lineTo(point.x,point.y)
    context.stroke()
    active.point=point
    signatureFile.current=null
    if(!hasInk)setHasInk(true)
  }
  function endStroke(event:PointerEvent<HTMLCanvasElement>) {
    if(stroke.current?.id===event.pointerId)stroke.current=null
  }
  async function signatureImage():Promise<ProofFile> {
    if(signatureFile.current)return signatureFile.current
    const pad=canvas.current
    if(!pad)throw Error('SIGNATURE_ENCODING_FAILED')
    const image=await new Promise<Blob|null>(resolve=>pad.toBlob(resolve,'image/png'))
    if(!image)throw Error('SIGNATURE_ENCODING_FAILED')
    const draft={id:crypto.randomUUID(),image}
    signatureFile.current=draft
    return draft
  }
  async function send(kind:ProofKind,prepare:()=>ProofFile|Promise<ProofFile>) {
    const target=loadingStop?{loadingStop}:handoverStop?{handoverStop}:loadingRoute?{loadingRoute}:attempt?{attempt}:null
    if(!capture||!target||busy)return false
    setBusy(true);setError(undefined)
    try {
      const first=firstName.trim().normalize('NFC'),last=lastName.trim().normalize('NFC')
      const validName=/^\p{L}[\p{L}\p{M} .'’\-]{0,79}$/u
      const named=['RECEIPT','HANDOVER'].includes(kind)
      if(named&&(!validName.test(first)||!validName.test(last)))throw Error('INVALID_RECEIPT_SIGNER')
      const {id,image}=await prepare()
      await saveProof(capture.profile,{...target,id,eventId:event?.id,routeId:event?.payload.route_id,kind,image,
        ...(named&&{signerFirstName:first,signerLastName:last})})
      if(named){clearSignature();setShowPad(false);setFirstName('');setLastName('')}
      setRevision(n=>n+1)
      capture.onSaved()
      return true
    }catch(failure){
      setError(failure)
      return false
    }finally{setBusy(false)}
  }
  function pickImage(file:File,kind:ImageDraft['kind']) {
    setError(undefined)
    restoreCaptureFocus.current=kind
    setImageDraft({id:crypto.randomUUID(),file,kind})
  }
  function close() {
    if(busy)return
    clearSignature()
    setShowPad(false)
    setFirstName('');setLastName('')
    setRemoving(undefined);setEraseReason('');setErasureQueued(false)
    setImageDraft(undefined)
    restoreCaptureFocus.current=undefined
    setOpen(false)
  }
  async function updateRetention(id:string,hold?:boolean) {
    if(!manage||busy)return
    setError(undefined);setErasureQueued(false);setBusy(true)
    try {
      if(hold===undefined){
        await post('/v1/proofs/'+id+'/erasure',{reason:eraseReason})
        setRemoving(undefined);setEraseReason('');setErasureQueued(true)
      }else{
        await api('/v1/proofs/'+id+'/retention-hold',{method:'PUT',headers:{'Content-Type':'application/json'},body:JSON.stringify({hold})})
      }
      setRevision(n=>n+1)
    }catch(error){setError(error)}finally{setBusy(false)}
  }
  return <>
    <button type="button" className="text-button" disabled={!online&&!capture} onClick={()=>{
      setOpen(true);setError(undefined)
    }}>{isLoading?<ScanLine size={16}/>:<Camera size={16}/>}{isLoading||handoverStop?title:l('Dovezi','Подтверждения')}</button>
    {capture&&allowSignature&&!loadingRoute&&<button type="button" className="text-button" onClick={()=>{
      setOpen(true);setShowPad(true);setError(undefined)
    }}><PenLine size={16}/>{handoverStop?l('Semnează la depozit','Подписать на складе'):l('Semnează primirea','Подписать получение')}</button>}
    {open&&<Dialog title={eventId?l('Dovezi pentru reconciliere','Подтверждения для сверки'):title} onClose={close}>
      <Failure error={error||(!showPad&&data.error)}/>
      {capture&&!serverReadable&&<p className="notice warn" role="status">{showPad?
        l('Semnătura se salvează pe telefon până la sincronizare.','Подпись сохранится на телефоне до синхронизации.'):
        l('Dovezile se salvează pe telefon. Trimiterea urmează după sincronizarea rezultatului.',
          'Подтверждения сохраняются на телефоне и отправляются после синхронизации результата.')}</p>}
      {busy&&<p className="notice" role="status">{capture?l('Se salvează dovada…','Подтверждение сохраняется…'):
        l('Se actualizează dovada…','Подтверждение обновляется…')}</p>}
      {erasureQueued&&<p className="notice good" role="status">{l('Acces retras. Fișierul va fi șters.','Доступ закрыт. Файл будет удалён.')}</p>}
      {!showPad&&!!files.length&&<ul className="plain-list proof-items" aria-label={l('Dovezi pe telefon','Подтверждения на телефоне')}>
        {files.map(item=><li key={item.id}><strong>{proofLabel(item.kind,l,!!loadingRoute)}
          {item.signerFirstName&&` · ${item.signerFirstName} ${item.signerLastName}`}</strong>
          <span>{item.code?label(item.code,l):l(...savedOnPhone)}</span></li>)}
      </ul>}
      {!showPad&&(serverReadable&&data.loading&&!data.data?<Loading/>:serverReadable&&data.data?.items.length?<ul className="plain-list proof-items">
        {data.data.items.map(item=><li key={item.id} className={manage?'proof-retention-item':undefined}>
          <div className="proof-file-line"><span>{proofLabel(item.kind,l,!!loadingRoute)} · {Math.ceil(item.size_bytes/1024)} {l('KiB','КиБ')}
            {item.signer_first_name&&<small className="proof-signer">{item.signer_first_name} {item.signer_last_name}</small>}
            {manage&&item.held&&<small className="proof-hold"><Shield size={14}/>{l('Protejată','Защищено')}</small>}</span>
            <ScopedDownload className="text-button" path={'/v1/proofs/'+item.id+'/content'} name={'proof-'+item.id}>
              {l('Descarcă','Скачать')}
            </ScopedDownload></div>
          {manage&&removing!==item.id&&<div className="proof-file-actions">
            <button className="text-button" type="button" disabled={busy||data.loading} onClick={()=>void updateRetention(item.id,!item.held)}>
              {item.held?l('Ridică protecția','Снять защиту'):l('Protejează dovada','Защитить подтверждение')}</button>
            {!item.held&&<button className="text-button" type="button" disabled={busy||data.loading}
              onClick={()=>{setRemoving(item.id);setEraseReason('');setError(undefined)}}>{l('Elimină dovada','Удалить подтверждение')}</button>}
          </div>}
          {manage&&removing===item.id&&<div className="stack compact-stack">
            <p className="notice warn">{eventId?l('Accesul la fișier va fi retras imediat. Evenimentul rămâne în jurnalul de reconciliere.',
              'Доступ к файлу будет закрыт сразу. Событие останется в журнале сверки.'):
              l('Accesul la fișier va fi retras imediat. Tentativa rămâne în istoric.',
                'Доступ к файлу будет закрыт сразу. Попытка останется в истории.')}</p>
            <label className="field">{l('Motivul eliminării','Причина удаления')}
              <select value={eraseReason} onChange={event=>setEraseReason(event.target.value)} disabled={busy}>
                <option value="">{l('Alege motivul','Выберите причину')}</option>
                <option value="DATA_REQUEST">{l('Cerere privind datele personale','Запрос о персональных данных')}</option>
                <option value="DUPLICATE">{l('Dovadă duplicată','Дубликат подтверждения')}</option>
                <option value="WRONG_ATTACHMENT">{l('Fișier atașat din greșeală','Файл прикреплён по ошибке')}</option>
                <option value="OTHER">{l('Alt motiv','Другая причина')}</option>
              </select></label>
            <div className="proof-file-actions">
              <button className="button secondary" type="button" disabled={busy} onClick={()=>setRemoving(undefined)}>{l('Renunță','Отмена')}</button>
              <button className="button primary" type="button" disabled={!eraseReason||busy}
                onClick={()=>void updateRetention(item.id)}>{l('Confirmă eliminarea','Подтвердить удаление')}</button>
            </div>
          </div>}
        </li>)}</ul>
        :serverReadable&&!files.length&&<Empty>{l('Nicio dovadă încărcată.','Подтверждений пока нет.')}</Empty>)}
      {capture&&allowSignature&&(showPad||!hasLoadingHandover)&&<div className="signature-pad">
        <button type="button" className="text-button" aria-expanded={showPad} aria-controls={signatureId}
          disabled={busy||!!imageDraft||(!showPad&&!!loadingRoute&&serverReadable&&data.loading&&!data.data)}
          onClick={()=>setShowPad(value=>!value)}><PenLine size={16}/>{showPad?l('Înapoi la dovezi','К подтверждениям'):
          loadingRoute?l('Semnează predarea lotului','Подписать выдачу груза'):l('Semnătură de primire','Подпись получателя')}</button>
        <div id={signatureId} className="stack compact-stack" hidden={!showPad}>
          <div className="signature-names">
            <label className="field">{l('Prenume','Имя')}<input autoComplete="off" maxLength={80} value={firstName}
              onChange={event=>setFirstName(event.target.value)} disabled={busy}/></label>
            <label className="field">{l('Nume de familie','Фамилия')}<input autoComplete="off" maxLength={80} value={lastName}
              onChange={event=>setLastName(event.target.value)} disabled={busy}/></label>
          </div>
          <p className="hint">{loadingRoute?l('Depozitarul semnează pentru marfa predată curierului pe această rută.',
            'Кладовщик подписывает выдачу груза курьеру по этому маршруту.'):
            handoverStop?l('Persoana care preia marfa la depozit semnează aici.','Ответственный за приём на складе подписывает здесь.'):
            l('Semnând în chenar, destinatarul confirmă primirea livrării.','Подписываясь в поле, получатель подтверждает получение доставки.')}</p>
          <div className="signature-area"><canvas ref={canvas} width={800} height={360} role="img"
            aria-label={l('Zonă de semnare','Поле для подписи')} onPointerDown={beginStroke}
            onPointerMove={drawStroke} onPointerUp={endStroke} onPointerCancel={endStroke} onLostPointerCapture={endStroke}/></div>
          <div className="form-actions wrap">
            <button type="button" className="button secondary" disabled={busy||!hasInk} onClick={clearSignature}>{l('Șterge','Очистить')}</button>
            <button type="button" className="button primary" disabled={busy||!hasInk||!firstName.trim()||!lastName.trim()}
              onClick={()=>void send(loadingRoute||handoverStop?'HANDOVER':'RECEIPT',signatureImage)}>{l('Salvează semnătura','Сохранить подпись')}</button>
          </div>
        </div>
      </div>}
      {capture&&!showPad&&!handoverStop&&(imageDraft?<EvidenceImageEditor kind={imageDraft.kind} file={imageDraft.file} disabled={busy}
        onApply={async image=>{if(await send(imageDraft.kind,()=>({id:imageDraft.id,image})))setImageDraft(undefined)}}
        onCancel={()=>{setImageDraft(undefined);setError(undefined)}}/>:<div className="proof-photo">
        {!isLoading&&<EvidenceImagePicker kind="PHOTO" onPick={file=>pickImage(file,'PHOTO')} disabled={busy}
          restoreFocus={restoreCaptureFocus.current==='PHOTO'}/>}
        <EvidenceImagePicker kind="DOCUMENT" onPick={file=>pickImage(file,'DOCUMENT')} disabled={busy}
          restoreFocus={restoreCaptureFocus.current==='DOCUMENT'}/>
        <small className="hint">{l('JPEG sau PNG, până la 20 MiB înainte de compresie','JPEG или PNG, до 20 МиБ до сжатия')}</small>
      </div>)}
    </Dialog>}
  </>
}
