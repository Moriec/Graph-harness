// Node 22+. Run node export.cjs --write after an intentional tokens.css change.
const fs=require('node:fs'),path=require('node:path')
const read=file=>fs.readFileSync(path.join(__dirname,file),'utf8')
const chunks=read('tokens.css').split('@media')
const values=css=>Object.fromEntries([...css.matchAll(/(--[\w-]+):\s*([^;]+);/g)].map(([,k,v])=>[k,v.trim()]))
const tokens={theme:'C',default:values(chunks[0]),reducedMotion:values(chunks[1].split('}')[0])}
const json=JSON.stringify(tokens,null,2)+'\n'
if(process.argv.includes('--write'))fs.writeFileSync(path.join(__dirname,'tokens.json'),json)
if(JSON.stringify(JSON.parse(read('tokens.json')))!==JSON.stringify(tokens))throw Error('Refresh tokens.json with --write')
const failures=[]
for(const file of fs.readdirSync(__dirname)){
 if(!/\.(md|html|css)$/.test(file))continue
 const source=read(file)
 for(const [,link] of source.matchAll(/(?:\]\(|(?:href|src)=")([^")#?]+)/g)){
  if(/^(?:https?:|data:)|[+'$]/.test(link))continue
  if(!fs.existsSync(path.resolve(__dirname,link)))failures.push(file+' -> '+link)
 }
 if(file.endsWith('.css'))for(const [,key] of source.matchAll(/var\((--[\w-]+)/g)){
  if(!(key in tokens.default)&&!source.includes(key+':'))failures.push(file+' -> '+key)
 }
}
console.log(Object.keys(tokens.default).length+' tokens, '+Object.keys(tokens.reducedMotion).length+' overrides')
if(failures.length){console.error([...new Set(failures)]);process.exitCode=1}
else console.log('Local references and CSS variables OK')
