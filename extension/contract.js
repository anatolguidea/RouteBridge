export const fields=[
  ['source_record_id','Identificator stabil',true],['address','Adresă de livrare',true],
  ['delivery_date','Data (AAAA-LL-ZZ)',true],['weight_grams','Greutate în grame',false],
  ['contact_name','Destinatar',false],['phone','Telefon',false],['window_start','Început interval',false],
  ['window_end','Sfârșit interval',false],['cod_minor','Ramburs în unități minore',false],
]
export function csv(headers,rows){
  const cell=value=>{
    let str=String(value??'')
    if (/^[\s\uFEFF]*[=+\-@]/u.test(str) || /^[\t\r\n]/u.test(str))str="'"+str
    return '"'+str.replaceAll('"','""')+'"'
  }
  return [headers,...rows].map(row=>row.map(cell).join(',')).join('\r\n')+'\r\n'
}
export function structuralSignature(headers) {
  return JSON.stringify(headers.map(x=>x.normalize('NFKC').trim().replace(/\s+/g,' ').toLocaleLowerCase('ro')))
}
export function mappedGrid(rows,mapping) {
  const selected=fields.map(([key,,required])=>({key,required,index:mapping[key]}))
  for(const field of selected)if(field.required&&!Number.isInteger(field.index))throw new Error('Selectează toate câmpurile obligatorii.')
  const columns=selected.filter(field=>Number.isInteger(field.index))
  const ids=new Set()
  const idIndex=mapping.source_record_id
  for(const row of rows){
    const id=String(row[idIndex]||'').trim()
    if(!id||ids.has(id))throw new Error('ID-urile din selecție trebuie să fie unice și completate.')
    ids.add(id)
  }
  return {headers:columns.map(field=>field.key),rows:rows.map(row=>columns.map(field=>row[field.index]||''))}
}
