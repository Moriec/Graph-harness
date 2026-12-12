// Shared behaviour for the file-based studies. The desktop shell owns this in production.
(()=>{
 const nav=document.querySelector('#shell>nav'),main=document.querySelector('#shell>main')
 if(!nav||!main)return
 let overlay=false,origin
 const triggers='button[data-act=side],button[data-act=nav],button[data-a=nav],button[data-action=nav]'
 const sync=()=>{
   const next=!nav.hidden&&getComputedStyle(nav).position==='fixed'
   if(next===overlay)return
   overlay=next
   main.inert=next
   if(next){
     if(!nav.contains(document.activeElement))nav.querySelector(triggers)?.focus({preventScroll:true})
   }else if(!document.querySelector('dialog[open]')&&document.activeElement===document.body){
     main.querySelector(triggers)?.focus({preventScroll:true})
   }
 }
 new MutationObserver(sync).observe(nav,{attributes:true,attributeFilter:['hidden']})
 window.addEventListener('resize',sync)
 document.addEventListener('keydown',e=>{
   if(!overlay||document.querySelector('dialog[open]'))return
   if(e.key==='Escape'){
     e.stopImmediatePropagation()
     nav.querySelector(triggers)?.click()
   }
 },true)
 const dialog=document.querySelector('dialog')
 if(dialog){
   document.addEventListener('click',e=>{
     if(!dialog.open&&e.target.closest('button'))origin=e.target.closest('button')
   },true)
   dialog.addEventListener('close',()=>{
     if(!dialog.open&&origin?.isConnected&&document.activeElement===document.body)origin.focus({preventScroll:true})
     if(!dialog.open)origin=null
   })
 }
 sync()
})()
