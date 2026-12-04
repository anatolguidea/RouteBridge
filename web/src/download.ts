export function downloadFile(file:Blob,name:string) {
  const url=URL.createObjectURL(file)
  const link=document.createElement('a')
  link.href=url
  link.download=name
  document.body.append(link)
  try { link.click() }
  finally {
    link.remove()
    window.setTimeout(()=>URL.revokeObjectURL(url),1500)
  }
}
