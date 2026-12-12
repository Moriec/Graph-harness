// Standalone prototype. All events are local fixtures.
const $=s=>document.querySelector(s), I=k=>icons[k]||icons.CircleDot
const esc=s=>String(s).replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;')
const b=(a,t,c='',extra='')=>`<button type="button" class="${c}" data-a="${a}" ${extra}>${t}</button>`
const icon=(a,i,t,c='')=>b(a,I(i),'icon '+c,`title="${t}" aria-label="${t}"`)
const nav=$('nav'), wrap=$('.wrap'), panel=$('#inspector'), shade=$('.shade'), menu=$('#menu'), dialog=$('dialog')
const small=matchMedia('(max-width:999px)'), vertical=matchMedia('(max-width:680px)'), os=matchMedia('(prefers-reduced-motion: reduce)')
const scenarios={
 handoff:['GitBranch','Передача задачи'],loading:['LoaderCircle','Загрузка'],empty:['Inbox','Первый запуск'],failed:['CircleAlert','Ошибка отправки'],unknown:['CircleHelp','Нет подтверждения'],offline:['WifiOff','Нет связи'],stop:['CircleStop','Остановка']
}
const names=['Координатор','Разработчик','Тестировщик'],symbols=['Network','Braces','FlaskConical']
const goals=['Распределяет работу и собирает отчёты команды.','Сохраняет срок действия открытых сессий при обновлении.','Проверяет вход и продление сессии после обновления.']
const routes=['release','auth','qa']
let scenario=Object.hasOwn(scenarios,location.hash.slice(1))?location.hash.slice(1):'handoff'
let phase=scenario,collapsed=small.matches,reduce=false,selected=1,draft='Проверь вход с действующей и истёкшей сессией.',job,notice,closing=false,origin,opened=false,activeMenu
const reduced=()=>os.matches||reduce
const ms=name=>parseFloat(getComputedStyle(document.documentElement).getPropertyValue('--'+name+'-time'))
const canStop=()=>['handoff','stop','sent'].includes(phase)
function announce(text){$('#live').textContent=text}
function toast(text){
 const t=$('#toast');clearTimeout(notice);t.hidden=false;t.innerHTML=I('CircleCheck')+esc(text)+icon('dismiss','X','Закрыть уведомление');announce(text)
 notice=setTimeout(()=>t.hidden=true,ms("notice"))
}
function shell(){
 nav.hidden=collapsed
 nav.innerHTML=`<header><a href="index.html">${I('Workflow')}Graph Harness</a>${icon('nav','PanelLeft','Скрыть меню','end')}</header>
 <h3>Сценарии демо</h3>${Object.entries(scenarios).map(([k,[i,label]])=>b('demo:'+k,I(i)+label,k===scenario?'active':'',k===scenario?'aria-current="page"':'')).join('')}
 <h3>Связанные экраны</h3><a href="editor.html">${I('Network')}Граф агентов</a><a href="work.html">${I('ListTodo')}Поручения</a><a href="chat.html#auth">${I('MessageSquare')}Разговоры</a>
 <div class="foot"><label><input id="reduce" type="checkbox" ${reduced()?'checked':''} ${os.matches?'disabled':''}>Меньше движения</label><small>${os.matches?'Включено в системе':'Этап 8 · Прототип'}</small></div>`
 $('main header').innerHTML=icon('nav','PanelLeft','Меню')+'<span class="row crumb">'+I('FolderGit2')+'atlas-web'+I('ChevronRight')+'</span><strong>Поручения</strong>'+b('reset',I('RotateCcw')+'Сначала','end')
}
const statuses=()=>phase==='stopped'?['Остановлено','Остановлено','Остановлено']:phase==='sent'?['Передано','Передано','Проверяет']:['Передано','Готово','Ожидает']
const edge=n=>`<div class="edge ${n===1&&phase==='sent'?'on':''}" aria-hidden="true">${n===1?'<i id="signal" style="opacity:0"></i>':''}</div>`
function graph(){
 return `<div id="canvas"><div class="canvasLabel row">${I('GitBranch')}Маршрут поручения</div><div class="chain">${names.map((name,i)=>(i?edge(i-1):'')+b('node:'+i,I(symbols[i])+`<span><strong>${name}</strong><span class="state">${I(phase==='stopped'?'CircleStop':i===2?(phase==='sent'?'Clock':'CircleDashed'):'CircleCheck')}${statuses()[i]}</span></span>`,'node '+(selected===i?'selected':''),'aria-haspopup="dialog"')).join('')}</div>
 <a href="editor.html" class="map">Весь граф ${I('ArrowUpRight')}</a></div>`
}
const eventRow=(i,t,s,at,c='')=>`<div class="event"><span class="eventIcon ${c}">${I(i)}</span><div>${esc(t)}<small>${esc(s)}</small></div><time>${at}</time></div>`
function action(){
 const states={
 sent:['CircleCheck','Поручение передано','Тестировщик проверяет вход и продление сессии.',b('node:2','Открыть агента','secondary')],
 stopped:['CircleStop','Поручение остановлено','История доступна для просмотра. Работа команды завершена.',''],
 failed:['CircleAlert','Не удалось передать поручение','Служба отклонила запрос. Исправьте текст или повторите отправку.',b('retry','Повторить','primary')],
 offline:['WifiOff','Нет связи со службой','Черновик останется в этой вкладке.',b('restore','Восстановить связь','secondary')],
 restored:['CircleCheck','Связь восстановлена','Проверьте черновик перед отправкой.',b('retry','Отправить','primary')],
 unknown:['CircleHelp','Ответ службы не получен','Поручение могло дойти. Сверьте статус перед повторной отправкой.',b('verify','Проверить статус','secondary')],
 verifying:['Clock','Проверяем статус','Сверяем запрос с журналом службы.',''],
 pending:['Clock','Передаём поручение','Ждём ответ службы.',''],
 stop:['CircleStop','Прервать работу команды?','Сначала проверьте последствия остановки.',b('stop','Остановить','danger secondary')]
 }
 const [i,t,s,cta]=states[phase]||['ClipboardCheck','Изменения готовы к проверке','Следующий шаг — проверка входа после обновления.',b('pass','Передать на проверку'+I('ArrowRight'),'primary','id="pass"')]
 return `<div class="actions"><span class="glyph ${['offline','unknown','failed'].includes(phase)?'warn':phase==='sent'?'good':''}">${I(i)}</span><div class="desc"><strong>${t}</strong><small>${s}</small></div>${cta}</div>`+
 (['failed','offline','restored'].includes(phase)?`<div class="draft"><label>Сообщение тестировщику<textarea id="draft" maxlength="1000">${esc(draft)}</textarea></label></div>`:'')
}
function render(){
 const loading=phase==='loading',empty=phase==='empty'
 wrap.setAttribute('aria-busy',String(loading))
 if(loading){wrap.innerHTML=`<div class="row">${I('Clock')}Загружаем поручения…</div><div aria-hidden="true"><div class="skeleton" style="width:46%"></div><div class="skeleton big"></div><div class="skeleton" style="width:75%"></div><div class="skeleton" style="width:62%"></div></div>${b('load','Завершить загрузку в демо','secondary')}`;return}
 if(empty){wrap.innerHTML=`<div class="blank">${I('Inbox')}<h1>Поручений пока нет</h1><p>Опишите цель, чтобы передать первую задачу команде проекта atlas-web.</p><a class="primary" href="work.html#new">${I('Plus')}Новое поручение</a></div>`;return}
 const completed=phase==='sent',stopped=phase==='stopped'
 wrap.innerHTML=`<div class="row meta">GH-47 <span>·</span> Релиз 2.4 <span>·</span> <span class="state">${I(stopped?'CircleStop':'CircleDot')}${stopped?'Остановлено':'В работе'}</span></div>
 <div class="titlebar"><h1>Сохранить сессии после обновления</h1>${b('menu',I('Ellipsis'),'icon end','aria-haspopup="menu" aria-expanded="false" aria-label="Действия с поручением"')}</div>
 ${graph()}${action()}
 <section class="timeline"><h2>Ход работы</h2>
 ${stopped?eventRow('CircleStop','Вы остановили поручение','Выполнение прервано.','10:39'):''}
 ${completed||stopped&&wasSent?eventRow('CircleCheck','Тестировщик принял поручение',sentText,'10:37','good'):''}
 ${eventRow('Braces','Разработчик подготовил изменения','Обновлена проверка срока действия сессии.','10:36')}
 ${eventRow('Network','Координатор назначил разработчика','Обновление авторизации','10:21')}</section>`
}
let wasSent=false,sentText=''
function reset(k){
 clearTimeout(job);$('#toast').hidden=true
 scenario=phase=k;selected=1;wasSent=false;sentText=''
 if(small.matches)collapsed=true
 shell();render();$('#page').scrollTop=0;announce(scenarios[k][1])
}
function receive(play,text){
 const viewed=selected
 phase='sent';selected=opened?viewed:2;wasSent=true;sentText=text
 dismissMenu(false);render()
 if(opened){
 origin=$('[data-a="node:'+viewed+'"]')
 panel.querySelector('.state').innerHTML=I('CircleDot')+statuses()[viewed]
 panel.querySelector('dd:last-child').textContent='Проверка'
 }
 const sig=$('#signal'),line=sig.parentElement
 if(play&&!reduced()){
 const shift=vertical.matches?'translateY('+line.offsetHeight+'px)':'translateX('+line.offsetWidth+'px)'
 sig.animate([{transform:'translate(0,0)',opacity:0},{opacity:1,offset:.12},{opacity:1,offset:.82},{transform:shift,opacity:0}],{duration:ms("handoff"),easing:'ease-in-out'})
 }
 toast(play?'Тестировщик принял поручение':'Передача подтверждена')
 if(!opened)$('.actions button').focus({preventScroll:true})
}
function dismissMenu(focus=true){
 if(menu.hidden)return
 menu.hidden=true;activeMenu?.setAttribute('aria-expanded','false')
 if(focus)activeMenu?.focus({preventScroll:true})
}
function showMenu(x,y){
 activeMenu=$('[data-a=menu]')
 menu.innerHTML=b('node:'+selected,I('Bot')+'Открыть агента')+b('history',I('History')+'Перейти к истории')+(canStop()?b('stop',I('CircleStop')+'Остановить','danger'):'')
 menu.querySelectorAll('button').forEach(el=>el.setAttribute('role','menuitem'))
 menu.hidden=false;activeMenu.setAttribute('aria-expanded','true')
 const r=activeMenu.getBoundingClientRect()
 menu.style.left=Math.max(6,Math.min(x??r.right-menu.offsetWidth,innerWidth-menu.offsetWidth-8))+'px'
 menu.style.top=Math.max(6,Math.min(y??r.bottom+3,innerHeight-menu.offsetHeight-8))+'px'
 menu.firstElementChild.focus({preventScroll:true})
}
function slide(show){
 const finish=()=>{
 if(!show){
 panel.hidden=shade.hidden=true;$('#shell').inert=false;closing=false;opened=false
 origin?.focus({preventScroll:true})
 }
 }
 if(reduced()){finish();return}
 const duration=show?ms("panel"):ms("exit")
 const options={duration,easing:show?'cubic-bezier(.16,1,.3,1)':'cubic-bezier(.4,0,1,1)'}
 const start={opacity:0,transform:'translateX(32px)'},end={opacity:1,transform:'translateX(0)'}
 const frames=show?[start,end]:[{opacity:getComputedStyle(panel).opacity,transform:getComputedStyle(panel).transform},start]
 const dim=show?[0,1]:[+getComputedStyle(shade).opacity,0]
 for(const el of [panel,shade])el.getAnimations().forEach(a=>a.cancel())
 shade.animate({opacity:dim},options)
 const anim=panel.animate(frames,options)
 anim.onfinish=finish
 if(!show)anim.oncancel=finish
}
function inspect(i,source){
 if(opened)return
 opened=true;origin=source;selected=i
 document.querySelectorAll('.node').forEach((el,j)=>el.classList.toggle('selected',j===i))
 panel.innerHTML=`<div class="top"><small>GH-47　·　Агент</small>${icon('closePanel','X','Закрыть инспектор')}</div>
 <h2 id="agentTitle">${names[i]}</h2><span class="state">${I('CircleDot')}${statuses()[i]}</span><p>${goals[i]}</p>
 <section><h3>Поручение</h3><p>Сохранить сессии после обновления</p>
 <dl><dt>Проект</dt><dd>atlas-web</dd><dt>Этап</dt><dd>${phase==='stopped'?'Остановлено':phase==='sent'?'Проверка':'Передача на проверку'}</dd></dl></section>
 <section><h3>Связи</h3>${i?'<p>От кого · '+names[i-1]+'</p>':''}${i<2?'<p>Кому · '+names[i+1]+'</p>':''}</section>
 <a href="chat.html#${routes[i]}" class="secondary">Открыть беседу ${I('ArrowUpRight')}</a>`
 panel.hidden=shade.hidden=false;$('#shell').inert=true;panel.scrollTop=0;panel.querySelector('button').focus({preventScroll:true})
 slide(true)
}
function closePanel(){if(!opened||closing)return;closing=true;slide(false)}
function act(a,el){
 const [k,v]=a.split(':')
 if(k==='nav'){nav.hidden=collapsed=!collapsed;if(!collapsed)nav.querySelector('button').focus();else $('main header button').focus()}
 if(k==='demo'||k==='reset')reset(v||scenario)
 if(k==='load'){phase='handoff';render();if(!reduced())wrap.animate({opacity:[.55,1]},{duration:ms("menu"),easing:'ease-out'});toast('Поручения загружены')}
 if(k==='pass'&&phase==='handoff')receive(true,'Проверка входа после обновления')
 if(k==='dismiss')$('#toast').hidden=true
 if(k==='restore'){phase='restored';render();$('#draft').focus();announce('Связь восстановлена')}
 if(['retry','verify'].includes(k)){
 if(k==='retry'&&!draft.trim()){
 const field=$('#draft');field.setAttribute('aria-invalid','true')
 if(!$('#draftError'))field.insertAdjacentHTML('afterend','<small id="draftError" class="bad" role="alert">Введите сообщение тестировщику.</small>')
 field.focus();return
 }
 phase=k==='retry'?'pending':'verifying';render();announce($('.actions strong').textContent)
 job=setTimeout(()=>receive(k==='retry',k==='retry'?draft.trim():'Поручение уже было доставлено. Повтор не потребовался.'),850)
 }
 if(k==='menu')return menu.hidden?showMenu():dismissMenu()
 if(k==='node')inspect(+v,menu.contains(el)?activeMenu:el)
 if(k==='closePanel')closePanel()
 if(k==='history'){const h=$('.timeline h2');h.tabIndex=-1;h.focus();h.scrollIntoView({block:'nearest'})}
 if(k==='stop'&&canStop()){
 dialog.innerHTML=`<h2 id="title">Остановить поручение GH-47?</h2><p>Команда прервёт работу над авторизацией. История сохранится. Для продолжения потребуется новый запуск.</p><footer>${b('cancel','Продолжить работу','secondary','autofocus')+b('confirm','Остановить','danger')}</footer>`
 dialog.showModal()
 }
 if(k==='cancel')dialog.close()
 if(k==='confirm'){dialog.close();phase='stopped';render();toast('Поручение остановлено');$('[data-a=menu]').focus({preventScroll:true})}
}
document.addEventListener('click',e=>{
 const el=e.target.closest('[data-a]')
 if(el?.dataset.a!=='menu')dismissMenu(menu.contains(el))
 if(e.target===shade)return closePanel()
 if(el)act(el.dataset.a,el)
})
wrap.oncontextmenu=e=>{if(e.target.closest('#canvas,.titlebar')){e.preventDefault();showMenu(e.clientX,e.clientY)}}
document.addEventListener('keydown',e=>{
 if(dialog.open)return
 if(opened){
 if(e.key==='Escape')closePanel()
 if(e.key==='Tab'){e.preventDefault();(document.activeElement===panel.querySelector('button')?panel.querySelector('a'):panel.querySelector('button')).focus()}
 return
 }
 if(!menu.hidden){
 const items=[...menu.children],idx=items.indexOf(document.activeElement)
 if(['Escape','Tab'].includes(e.key))dismissMenu()
 if(['ArrowDown','ArrowUp','Home','End'].includes(e.key)){e.preventDefault();items[e.key==='Home'?0:e.key==='End'?items.length-1:(idx+(e.key==='ArrowDown'?1:-1)+items.length)%items.length].focus()}
 }else if(e.key==='Escape'&&small.matches&&!collapsed)act('nav')
})
$('#page').onscroll=()=>dismissMenu(false)
document.addEventListener('input',e=>{if(e.target.id==='draft'){draft=e.target.value;$('#draftError')?.remove();e.target.removeAttribute('aria-invalid')}})
function motionChange(){document.body.classList.toggle('reduce',reduced());if(reduced())document.getAnimations().forEach(a=>a.finish())}
document.addEventListener('change',e=>{if(e.target.id==='reduce'){reduce=e.target.checked;motionChange()}})
small.onchange=()=>{collapsed=small.matches;shell()}
os.onchange=()=>{motionChange();shell()}
window.addEventListener('resize',()=>dismissMenu(false))
shell();render()
