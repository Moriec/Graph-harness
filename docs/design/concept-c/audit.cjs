// Run from the folder containing playwright-core and axe-core. No network used.
const {chromium}=require(require.resolve('playwright-core',{paths:[process.cwd()]}))
const axe=require.resolve('axe-core/axe.min.js',{paths:[process.cwd()]})
const fs=require('node:fs'),path=require('node:path'),{pathToFileURL}=require('node:url')
const dir=process.env.GH_OUT||__dirname
;(async()=>{
 const browser=await chromium.launch({channel:process.env.BROWSER_CHANNEL||'msedge'})
 let failures=0
 try{
 for(const name of fs.readdirSync(dir).filter(n=>n.endsWith('.html'))){
 const p=await browser.newPage({deviceScaleFactor:1})
 p.on('pageerror',err=>{failures++;console.error(name,err.message)})
 for(const width of [1440,1024,768,390]){
 await p.setViewportSize({width,height:width===1440?900:800})
 await p.goto(pathToFileURL(path.join(dir,name)).href)
 await p.waitForTimeout(140)
 const overflow=await p.evaluate(()=>[...document.querySelectorAll('body,header,main,#page,.wrap,footer,nav,#composer,#bar')].filter(e=>e.clientWidth>0&&e.scrollWidth-e.clientWidth>3).map(e=>(e.id||e.tagName)+'+'+(e.scrollWidth-e.clientWidth)))
 if(overflow.length){failures++;console.log(name,width,'overflow',overflow.join(','))}
 if(process.env.SHOTS)await p.screenshot({path:name+width+'.png'})
 if(width===1440||width===390){
 await p.addScriptTag({path:axe})
 const violations=await p.evaluate(async()=> (await axe.run(document,{runOnly:{type:'tag',values:['wcag2a','wcag2aa','wcag21a','wcag21aa','best-practice']}})).violations.map(v=>[v.id,v.nodes.length,v.nodes[0].target.join(' '),v.nodes[0].failureSummary.slice(-150)]))
 if(violations.length){failures+=violations.length;console.log(name,width,JSON.stringify(violations))}
 }
 }
 await p.close()
 }
 }finally{await browser.close()}
 console.log('Issues:',failures);if(failures)process.exitCode=1
})()
