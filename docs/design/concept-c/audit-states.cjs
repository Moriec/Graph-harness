const {chromium}=require(require.resolve('playwright-core',{paths:[process.cwd()]})),axe=require.resolve('axe-core/axe.min.js',{paths:[process.cwd()]})
const {pathToFileURL}=require('node:url'),path=require('node:path')
;(async()=>{const browser=await chromium.launch({channel:process.env.BROWSER_CHANNEL||'msedge'})
let issues=0;try{
const p=await browser.newPage({viewport:{width:1024,height:768}})
p.setDefaultTimeout(2200);p.on('pageerror',e=>{issues++;console.error(e.message)})
const cases={
'chat':['act:search','act:demo','act:info','act:new'],
'editor':['#search','[data-node="8"]','#add'],
'work':['act:new','act:review:47','act:review:48','act:budget','act:demo','act:tab:1','act:task:46'],
'agents':['a:add','a:tab:2','a:tab:3','a:more'],
'settings':['action:add','action:connection:0','action:page:interface','action:page:memory','action:page:service'],
'states':['a:node:1','a:menu','a:demo:offline','a:demo:empty']}
for(let [n,actions] of Object.entries(cases))for(let action of actions){
 await p.goto(pathToFileURL(path.join(process.env.GH_OUT||__dirname,n+'.html')).href)
 let sel=action.replace(/^(\w+):(.+)$/,'[data-$1="$2"]')
 await p.locator(sel+':visible').first().click()
 await p.waitForTimeout(240);await p.addScriptTag({path:axe})
 const result=await p.evaluate(async()=> (await axe.run(document,{runOnly:{type:'tag',values:['wcag2a','wcag2aa','wcag21a','wcag21aa','best-practice']}})).violations.map(v=>[v.id,v.nodes.length,v.nodes[0].target.join(' ')]))
 if(result.length){issues+=result.length;console.log(n,action,JSON.stringify(result))}
}
}finally{await browser.close()}
console.log('Issues:',issues);if(issues)process.exitCode=1})()
