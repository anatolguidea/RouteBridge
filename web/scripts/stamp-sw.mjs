import {createHash} from 'node:crypto'
import {readFileSync,readdirSync,writeFileSync} from 'node:fs'

const script=readFileSync('dist/sw.js','utf8')
const assets=readdirSync('dist/assets').filter(name=>/^ibm-plex-sans-(cyrillic|latin|latin-ext)-wght-normal-.*\.woff2$/.test(name)
  || /^MapView-.*\.(js|css)$/.test(name))
  .map(name=>'/assets/'+name)
const hash=createHash('sha256').update(readFileSync('dist/index.html')).update(script).update(JSON.stringify(assets)).digest('hex').slice(0,12)
writeFileSync('dist/sw.js',script.replace('__BUILD__',hash).replace("'__OFFLINE_ASSETS__'",JSON.stringify(assets)))
