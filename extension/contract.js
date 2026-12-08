export const fields=[
  ['source_record_id','Identificator stabil',true],['delivery_key','Cheia livrării',false],['address','Adresă de livrare',true],
  ['delivery_date','Data (AAAA-LL-ZZ)',true],['weight_grams','Greutate în grame',false],
  ['contact_name','Destinatar',false],['phone','Telefon',false],['window_start','Început interval',false],
  ['window_end','Sfârșit interval',false],['cod_minor','Ramburs în unități minore',false],
]
export function csv(headers,rows,{spreadsheet=true}={}){
  const cell=value=>{
    let str=String(value??'')
    if (spreadsheet && (/^[\s\uFEFF]*[=+\-@]/u.test(str) || /^[\t\r\n]/u.test(str)))str="'"+str
    return '"'+str.replaceAll('"','""')+'"'
  }
  return [headers,...rows].map(row=>row.map(cell).join(',')).join('\r\n')+'\r\n'
}
export function structuralSignature(headers) {
  return JSON.stringify(headers.map(x=>x.normalize('NFKC').trim().replace(/\s+/g,' ').toLocaleLowerCase('ro')))
}
export function mappedGrid(rows,mapping) {
  const selected=fields.map(([key,,required])=>({key,required,index:mapping[key]}))
  for(const {required,index} of selected){
    if(required&&index===undefined)throw new Error('Selectează toate câmpurile obligatorii.')
    if(index!==undefined&&(!Number.isInteger(index)||index<0||rows.some(row=>index>=row.length)))
      throw new Error('Maparea indică o coloană care nu mai există. Citește tabelul din nou.')
  }
  const columns=selected.filter(field=>Number.isInteger(field.index))
  if(new Set(columns.map(field=>field.index)).size!==columns.length)
    throw new Error('Alege coloane diferite pentru câmpurile mapate.')
  const ids=new Set()
  for(const row of rows){
    const id=String(row[mapping.source_record_id]??'').trim()
    const key=String(row[mapping.delivery_key]??'').trim()||'main'
    const identity=JSON.stringify([id,key])
    if(!id||id.length>150||key.length>120||ids.has(identity))
      throw new Error('Verifică ID-urile și cheile de livrare. Fiecare pereche trebuie să fie completă, validă și unică.')
    ids.add(identity)
  }
  return {headers:columns.map(field=>field.key),rows:rows.map(row=>columns.map(field=>row[field.index]||''))}
}

export const DRAFT_KEY='import-draft'
export const DRAFT_TTL=15*60*1000
export const DRAFT_LIMIT=5*1024*1024
const CONNECTION_ID=/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/

export function routeBridgeOrigin(value) {
  const invalid='Introdu adresa HTTPS a instalației RouteBridge, fără cale sau parametri.'
  let url
  try { url=new URL(value.trim()) } catch { throw new Error(invalid) }
  const loopback=['127.0.0.1','[::1]','localhost'].includes(url.hostname)
  if((url.protocol!=='https:'&&!(url.protocol==='http:'&&loopback))||url.username||url.password||
      url.pathname!=='/'||url.search||url.hash)throw new Error(invalid)
  return url.origin
}

export function validateSourceConnection(value) {
  const id=value.trim().toLowerCase()
  if(!CONNECTION_ID.test(id))throw new Error('Copiază codul de asociere din profilul sursei, în Conexiuni.')
  return id
}

export function createDraft(origin,source,mapped,sourceConnection,now=Date.now()) {
  const content=csv(mapped.headers,mapped.rows,{spreadsheet:false})
  if(new TextEncoder().encode(content).length>DRAFT_LIMIT)
    throw new Error('Selecția depășește 5 MiB. Împarte importul în loturi mai mici.')
  return {origin:routeBridgeOrigin(origin),source:new URL(source).origin,content,count:mapped.rows.length,expires:now+DRAFT_TTL,
    sourceConnection:validateSourceConnection(sourceConnection)}
}

export function readyDraft(draft,now=Date.now()) {
  return draft&&CONNECTION_ID.test(draft.sourceConnection)&&Number.isFinite(draft.expires)&&draft.expires>now?draft:null
}
