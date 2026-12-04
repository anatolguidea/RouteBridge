import {useState,type ReactNode} from 'react'
import {Download} from 'lucide-react'
import {apiResponse} from './api'
import {Failure} from './components'
import {downloadFile} from './download'

export function ScopedDownload({path,name,className,children}:{
  path:string;name:string;className:string;children:ReactNode
}) {
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState<unknown>()
  async function save() {
    setBusy(true)
    setError(undefined)
    try {
      const response=await apiResponse(path)
      const filename=response.headers.get('Content-Disposition')?.match(/\bfilename="?([\w.-]+)"?\s*$/i)?.[1]
      downloadFile(await response.blob(),filename||name)
    }catch(failure){setError(failure)}
    finally{setBusy(false)}
  }
  return <div className="stack compact-stack">
    <button type="button" className={className} disabled={busy} onClick={()=>void save()}>
      <Download size={16} aria-hidden="true"/>{children}
    </button>
    <Failure error={error}/>
  </div>
}
