export function navigationLinks(lat:number,lon:number) {
  if(!Number.isFinite(lat)||!Number.isFinite(lon)||Math.abs(lat)>90||Math.abs(lon)>180)return null
  const coordinates=`${lat},${lon}`
  const waze=new URLSearchParams({ll:coordinates,navigate:'yes'})
  const google=new URLSearchParams({api:'1',destination:coordinates,travelmode:'driving',dir_action:'navigate'})
  return {waze:`https://waze.com/ul?${waze}`,google:`https://www.google.com/maps/dir/?${google}`}
}
