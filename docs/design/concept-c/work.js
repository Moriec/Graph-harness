// Standalone design study. All project data and events are fictional.
const $=s=>document.querySelector(s), I=k=>icons[k]||'', esc=s=>String(s).replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;')
const nav=$('nav'), page=$('#page'), side=$('aside'), modal=$('dialog'), narrow=matchMedia('(max-width:830px)')
const btn=(a,t,c='',extra='')=>`<button type="button" class="${c}" data-act="${a}" ${extra}>${t}</button>`
const icon=(a,i,t,c='')=>btn(a,I(i),'icon '+c,`title="${t}" aria-label="${t}"`)
const count=(n,w='')=>`<span class="count ${w}">${n}</span>`
const dl=rows=>'<dl>'+rows.map(([k,v])=>`<dt>${k}</dt><dd>${v}</dd>`).join('')+'</dl>'
const state=(i,t,c='')=>`<span class="state ${c}">${I(i)}${t}</span>`
const modes=['Задача для графа','Команда','Один разработчик','Публикация на доске']
const statuses=['В очереди','В работе','Завершено','Не выполнено','Остановлено']
const marks=['CircleDashed','CircleDot','CircleCheck','CircleAlert','CircleStop']
const tabs=['Обзор','Доска','История']
let tab=location.hash==='#board'?1:location.hash==='#history'?2:0, selected, review, offline=false, collapsed=narrow.matches, filter='', serial=49
const tasks=[
 [48,'Проверить вход по одноразовому коду','Тестировщик','10:42',1,'Нужно разрешение','cmd','qa','Проверить верный, просроченный и повторно использованный код.'],
 [47,'Сохранить действующие сессии после обновления','Разработчик','10:36',2,'Проверка пройдена','patch','auth','Вычислять срок действия старых сессий по дате создания.'],
 [46,'Подготовить релиз 2.4','Координатор','10:28',1,'Сбор отчётов','','release','Собрать результаты проверки входа и подготовить список изменений.'],
 [45,'Обновить экран восстановления доступа','Разработчик','10:15',1,'Реализация','','auth','Добавить переход к повторной отправке письма.'],
 [44,'Собрать отчёт по авторизации','Координатор','09:58',0,'Ждёт GH-48','','release','Свести результаты тестов в один отчёт.'],
 [43,'Описать новые коды ошибок','','09:40',0,'Ждёт исполнителя','','auth','Дополнить справку примерами ответов API.'],
 [42,'Исключить дубли запросов','Разработчик','09:25',2,'Применено','','auth','Проверить повторный запрос при обновлении страницы.'],
 [41,'Обновить тестовые данные','Тестировщик','09:11',2,'Завершено','','qa','Добавить примеры истёкших сессий.']
].map(([id,title,agent,time,status,phase,decision,chat,goal])=>({id,title,agent,time,status,phase,decision,chat,goal,mode:id===46?1:id<=44?3:0,events:[[phase,time]]}))
const find=id=>tasks.find(t=>t.id===+id)
const pending=()=>tasks.filter(t=>t.decision)
const row=(a,i,title,sub,tail='',cls='')=>btn(a,`<span class="glyph">${I(i)}</span><span class="desc"><strong>${esc(title)}</strong><small>${esc(sub)}</small></span>${tail}${I('ChevronRight')}`,'item '+cls)
const time=t=>`<span class="stat">${t.time}</span>`
const taskRow=t=>row('task:'+t.id,t.mode===1?'Users':t.mode===3?'ClipboardCheck':'Bot',t.title,`GH-${t.id}　·　${t.agent||'Без исполнителя'}　·　${t.phase}`,state(marks[t.status],statuses[t.status])+time(t),selected===t?'active':'')
const decisionRow=t=>row('review:'+t.id,t.decision==='cmd'?'Terminal':'FileDiff',t.decision==='cmd'?'Разрешить запуск тестов':t.id===47?'Применить изменения в двух файлах':'Применить изменения в тесте',`GH-${t.id}　·　${t.title}`,time(t))
find(46).events.push(['Получен отчёт аналитика','10:24'],['Получен отчёт разработчика','10:09'],['Работа распределена','09:45'])
find(47).events.push(['Подготовлен патч версии 3','10:31'])
find(48).events.push(['Подготовлен тест одноразовых кодов','10:38'])
function overview(list){
 const queue=list.filter(t=>t.decision), live=list.filter(t=>t.status<2)
 return `<section><div class="row"><h2>Требуют решения</h2>${count(queue.length,queue.length?'warn':'')}</div>
 ${queue.length?'<div class="decisions">'+queue.map(decisionRow).join('')+'</div>':'<div class="empty">Открытых запросов нет</div>'}</section>
 <section><div class="row"><h2>Активные поручения</h2>${count(live.length)}${btn('tab:1','На доску'+I('ArrowRight'),'end')}</div>
 <div class="active-list">${live.map(taskRow).join('')||'<div class="empty">Нет активных поручений</div>'}</div></section>`
}
function board(list){
 return '<div class="lanes">'+statuses.map((name,n)=>{
 const items=list.filter(t=>t.status===n)
 if(n>2&&!items.length)return ''
 return `<div class="lane"><h2>${I(marks[n])}${name}${count(items.length)}</h2>${items.map(t=>btn('task:'+t.id,`<span class="row">GH-${t.id}<span class="end">${t.time}</span></span><strong>${esc(t.title)}</strong>
 ${state(t.decision?'CircleAlert':t.status===0?'Clock':marks[n],t.decision==='patch'?'К применению':t.phase,t.decision?'warn':'')}
 <span class="row">${I(t.mode===1?'Users':'Bot')}${t.agent||'Без исполнителя'}</span>`,'ticket '+(selected===t?'active':''))).join('')||'<div class="empty">Пока пусто</div>'}</div>`
 }).join('')+'</div>'
}
function historyList(list){
 return '<section><div class="row"><h2>Сегодня</h2></div>'+list.flatMap(t=>t.events.map(([e,at])=>({t,e,at}))).sort((a,b)=>b.at.localeCompare(a.at)).map(({t,e,at})=>row('task:'+t.id,'History',e,'GH-'+t.id+' · '+t.title,time({time:at}))).join('')+'</section>'
}
function draw(){
 const n=pending().length
 nav.hidden=collapsed
 nav.innerHTML=`<header><a href="index.html">${I('Workflow')}Graph Harness</a>${icon('nav','PanelLeft','Скрыть меню','end')}</header>
 ${btn('search',I('Search')+'Найти поручение')}<h3>Проекты</h3>
 ${btn('project',I('Folder')+'atlas-web<span class="end">'+I('ChevronDown')+'</span>','', 'aria-expanded="true"')}
 <div id="project"><a class="sub" href="editor.html" target="_blank" rel="noopener">${I('Network')}Граф агентов</a>
 ${btn('tab:0',I('ListTodo')+'Поручения'+(n?'<span class="end">'+count(n,'warn')+'</span>':''),'sub active')}
 ${[['auth','Обновление авторизации'],['release','Подготовка релиза 2.4'],['qa','Проверка входа'],['friday','План на пятницу'],['notes','Идеи для заметок']].map(([key,title],i)=>(i===3?'</div><h3>Личное</h3>':'')+`<a class="sub" target="_blank" rel="noopener" href="chat.html#${key}">${I('MessageSquare')}<span class="cut">${title}</span></a>`).join('')}
 <div class="foot"><a href="settings.html" target="_blank" rel="noopener">${I('Settings2')}Настройки</a>${btn('demo',I('SlidersHorizontal')+'Сценарии демо')}</div>`
 $('main>header').innerHTML=(collapsed?icon('nav','PanelLeft','Меню'):'')+`<span class="row crumb">${I('FolderGit2')}atlas-web ${I('ChevronRight')}</span><strong>Поручения</strong>${btn('budget',I('Wallet')+'$ 3,84*','end','title="Расходы проекта"')}${icon('demo','SlidersHorizontal','Сценарии демо')}`
 $('#offline').hidden=!offline
 $('#offline').innerHTML=I('WifiOff')+'Нет связи · Данные могут устареть'+btn('connect','Восстановить')
 page.className=!review&&tab===1?'wide':''
 side.hidden=!selected||!!review
 if(!side.hidden)side.innerHTML=inspector(selected)
 if(review){page.innerHTML=decision(review);return}
 const list=tasks.filter(t=>!filter||t.agent===filter)
 const left=$('.lanes')?.scrollLeft||0
 page.innerHTML=`<div class="wrap"><div class="top"><h1>Поручения</h1>${btn('new',I('Plus')+'Новое поручение',selected?'secondary':'primary',offline?'disabled':'')}</div>
 <div class="bar"><div class="tabs">${tabs.map((name,i)=>btn('tab:'+i,name,tab===i?'active':'',tab===i?'aria-current="page"':'')).join('')}</div>
 <div class="row">${icon('search','Search','Поиск') }${btn('filter',I('ListFilter')+(filter||'Фильтр'),filter?'active':'')}</div></div>
 ${[overview,board,historyList][tab](list)}</div>`
 if($('.lanes'))$('.lanes').scrollLeft=left
}
function inspector(t){
 const locked=offline?'disabled':''
 const action=t.decision?btn('review:'+t.id,t.decision==='cmd'?'Проверить команду':'Посмотреть изменения','primary'):
 t.status===0&&t.mode===3&&(t.id!==44||find(48).status===2)?btn('assign','Принять задачу','secondary',locked):
 t.mode===3&&t.status===1?btn('finish','Указать результат','secondary',locked):''
 const team=t.id===46?`<section><h3>Команда · 2 из 3 отчётов</h3><div class="meter"><span style="width:66%"></span></div>${dl([['Координатор','Собирает отчёты'],['Разработчик','Отчёт получен'],['Аналитик','Отчёт получен'],['Тестировщик',btn('task:48','GH-48 '+I('ArrowUpRight'))]])}</section>`:''
 return `<div class="top"><small>GH-${t.id}　·　${modes[t.mode]}</small>${icon('close','X','Закрыть')}</div>
 <h2>${esc(t.title)}</h2>${state(marks[t.status],statuses[t.status])}<p>${esc(t.goal)}</p>
 ${dl([[t.mode===3&&t.status===0?'Адресат':'Исполнитель',t.agent||'Не назначен'],['Этап',t.phase],...(t.id===44&&t.status===0?[['Зависит от',btn('task:48','GH-48 '+I('ArrowUpRight'))]]:[]),...(t.expected?[['Результат',esc(t.expected)]]:[]),...(t.limit?[['Лимит токенов',t.limit]]:[])])}
 ${t.script?'<pre tabindex="0">'+esc(t.script)+'</pre>':''}${action}
 ${t.chat?`<a target="_blank" rel="noopener" href="chat.html#${t.chat}">${I('MessageSquare')}Открыть беседу ${I('ArrowUpRight')}</a>`:''}
 ${team}<section><h3>Ход работы</h3><ul class="steps">${t.events.map(([e,at],i)=>`<li>${I(i?'Check':'CircleDot')}<div><div class="step-title">${esc(e)}</div><small>${at}</small></div></li>`).join('')}</ul></section>
 ${t.id===48||t.id===47?`<section><h3>Расходы</h3>${dl([['Токены',t.id===48?'8 240':'15 620'],['Стоимость',t.id===48?'Нет данных':'$ 1,16']])}</section>`:''}`
}
const script='npm test -- auth/otp.test.ts'
function decision(t){
 const cmd=t.decision==='cmd', stale=t.stale, lock=offline||stale, v=t.id===48?1:3
 const file=t.id===48?'tests/auth/otp.test.ts':'src/auth/session.ts'
 const lines=t.id===48?['  describe("OTP", () => {','+   it("rejects a reused code", async () => {','+     await verify(code)','+     await expect(verify(code)).rejects.toThrow()','+   })','  })']:['  const ttl = policy.sessionLifetime;','- return session.expiresAt > now;','+ const expiresAt = session.expiresAt ?? createdAt + ttl;','+ return expiresAt > now;']
 return `<div class="review">${btn('back',I('ArrowLeft')+tabs[tab],'back')}
 ${state(cmd?'Terminal':'FileDiff',cmd?'Запрос разрешения':'Принятие изменений','warn')}
 <h1>${cmd?'Разрешить запуск тестов?':'Применить изменения?'}</h1>
 <div class="summary">GH-${t.id}　·　${t.title}</div>
 ${cmd?`<p>Тестировщик просит запустить проверку одноразовых кодов. Команда выполнится один раз в рабочей копии проекта.</p>
 <pre tabindex="0">${script}</pre>${dl([['Рабочая папка','/workspace/atlas-web'],['Оболочка','Bash'],['Инициатор','Тестировщик · atlas-web'],['Область','Проверка задачи GH-48']])}`:
 `<p>${t.id===48?'Добавлен тест, который проверяет отказ при повторном вводе кода.':'Для старых сессий срок действия вычисляется по дате создания. Уже вошедшим пользователям не придётся авторизоваться повторно.'}</p>
 <div class="row"><strong class="cut">${file}</strong><span class="end good">+${lines.filter(l=>l[0]==='+').length}</span><span class="bad">−${lines.filter(l=>l[0]==='-').length}</span></div>
 <pre class="diff" tabindex="0" aria-label="Изменения кода">${lines.map(l=>`<div class="${l[0]==='+'?'good':l[0]==='-'?'bad':''}">${esc(l)}</div>`).join('')}</pre>
 ${t.id===47?`<div class="row"><strong>tests/session.test.ts</strong><span class="end good">+3</span></div><pre class="diff" tabindex="0" aria-label="Изменения кода"><div class="good">+ it("keeps valid sessions", () =&gt; {</div><div class="good">+   expect(isValid(legacy)).toBe(true);</div><div class="good">+ });</div></pre>`:""}
 <h2>Проверка версии ${v}</h2>${state('CircleCheck','Все тесты пройдены　·　За принятие 2 из 2','good')}
 <details><summary>Отчёт тестировщиков</summary><p>${t.id===48?script:'npm test -- tests/session.test.ts'} · Код выхода 0</p>${dl([['Тестировщик','Основные сценарии пройдены'],['Рецензент','Пограничные случаи проверены'],['Порог','2 голоса из 2']])}</details>`}
 <details><summary>Данные запроса</summary>${dl([['Запуск / сеанс','run-'+t.id+' / s-08'],['Граф / политика','12 / 4'],['Запрос / попытка','req-'+t.id+' / 1'],['Патч / критерии',v+' / 2']])}</details>
 <footer>${stale?`<p class="warn">Версия ${v+1} заменила эту правку. Дождитесь новой проверки.</p>`:
 `<label class="check"><input type="checkbox" id="consent" ${lock?'disabled':''}>${cmd?'Разрешаю однократный запуск этой команды в указанной папке.':'Подтверждаю применение патча версии '+v+' к atlas-web.'}</label>
 <div class="row">${cmd?btn('reject','Отклонить команду','danger',lock?'disabled':''):btn('back','Вернуться позже','secondary')}
 ${btn('confirm',cmd?'Разрешить команду':'Применить изменения','primary end','disabled')}</div>`}</footer></div>`
}
let tick=642
function update(t,status,phase,event=phase){
 t.status=status;t.phase=phase;t.decision='';tick++
 t.time=Math.floor(tick/60)+':'+String(tick%60).padStart(2,'0')
 t.events.unshift([event,t.time])
 if(t.id===48&&status===2&&find(44).phase==='Ждёт GH-48')update(find(44),0,'Ждёт адресата','Зависимость GH-48 выполнена')
}
function popup(title,body,ok,handler){
 modal.innerHTML=`<div class="top"><h2 id="modalTitle">${title}</h2>${icon('cancel','X','Закрыть')}</div>`+(ok?`<form>${body}<footer>${btn('cancel','Отмена')}<button class="primary">${ok}</button></footer></form>`:body)
 modal.setAttribute('aria-labelledby','modalTitle')
 if(ok)$('form').onsubmit=e=>{
 e.preventDefault()
 for(const f of e.target.elements)if(f.required&&!f.value.trim()){f.setCustomValidity('Заполните поле');f.oninput=()=>f.setCustomValidity('');f.reportValidity();return}
 if(offline)return
 const data=Object.fromEntries(new FormData(e.target))
 modal.close();handler(data);draw()
 }
 modal.showModal()
}
const select=(key,label,values)=>`<label>${label}<select name="${key}" id="${key}">${values.map(v=>'<option>'+v+'</option>').join('')}</select></label>`
const agents=['Разработчик','Тестировщик','Координатор','Редактор']
function create(){
 popup('Новое поручение',select('mode','Способ выполнения',modes)+`<label><span id="goalLabel">Цель</span><textarea name="goal" maxlength="1000" required placeholder="Что нужно сделать?"></textarea></label>
 <div id="fields"></div><details id="more"><summary>Дополнительно</summary>
 <label id="checkLabel">Команда проверки · Bash<textarea name="script" maxlength="4000" placeholder="npm test"></textarea></label>
 <label>Лимит токенов<input type="number" min="1" max="999999999" name="limit" placeholder="Без лимита"></label></details>
 <small>Демо · Данные сохраняются до перезагрузки страницы.</small>`,'Создать',data=>{
 const mode=modes.indexOf(data.mode), goal=data.goal.trim(),agent=data.agent||''
 const t={...data,id:serial++,mode,agent:agent==='Без исполнителя'?'':agent,title:goal,goal:data.expected||'Цель передана графу',events:[]}
 if(data.dev)t.goal='Разработка · '+data.dev+' / Проверка · '+data.qa
 if(mode===3)t.goal='Автор · '+data.author
 if(mode===2)t.goal='Индивидуальное поручение'
 if(mode===0)t.goal='Граф выберет исполнителя'
 tasks.unshift(t);update(t,0,mode===3?(t.agent?'Ждёт адресата':'Ждёт исполнителя'):'В очереди на запуск','Поручение создано')
 selected=t;tab=1;filter='';page.scrollTop=0;side.scrollTop=0
 })
 const drafts=new Map()
 let previous
 const refresh=()=>{
 const i=$('#mode').selectedIndex
 const form=$('dialog form')
 const goal=form.elements.goal.value
 if(previous!==undefined)drafts.set(previous,Object.fromEntries(new FormData(form)))
 previous=i
 $('#goalLabel').textContent=i===3?'Название':'Цель'
 $('#fields').innerHTML=([ '',select('agent','Координатор',['Координатор'])+select('dev','Разработка',['Разработчик'])+select('qa','Проверка',['Тестировщик']),select('agent','Исполнитель',['Разработчик']),select('author','Сеанс автора',['Обновление авторизации','Подготовка релиза 2.4'])+select('agent','Адресат',['Без исполнителя',...agents])][i])+(i?'<label>Ожидаемый результат<input name="expected" required maxlength="1000"></label>':'')
 $('#more').hidden=i===3;$('#more').open=i===2
 const saved=drafts.get(i)
 for(const el of form.elements){
   if(el.name&&el.name!=='mode')el.value=saved?.[el.name]??(el.name==='goal'?goal:el.tagName==='SELECT'?el.options[0].value:'')
 }
 $('#more textarea').required=i===2
 $('#checkLabel').firstChild.data='Команда проверки · Bash'+(i===2?' (обязательно)':'')
 for(const e of modal.querySelectorAll('#more textarea,#more input'))e.disabled=i===3
 }
 $('#mode').onchange=refresh;refresh()
}
function openTask(t){
 review=null;selected=t;draw();side.scrollTop=0; $('aside button').focus({preventScroll:true})
}
function goBack(){
 const prev=review;review=null;draw();page.scrollTop=savedScroll;const target=document.querySelector('[data-act="review:'+prev.id+'"]')||$('[aria-current]');target.focus({preventScroll:true})
}
let savedScroll=0, timer
function notice(msg){
 clearTimeout(timer);$('#toast').textContent=msg;$('#toast').hidden=false
 timer=setTimeout(()=>$('#toast').hidden=true,3400)
}
function dispatch(key){
 const [a,id]=key.split(':'),t=selected,r=review
 if(a==='cancel'){modal.close();return}
 if(modal.open)modal.close()
 if(narrow.matches&&a!=='nav'){collapsed=true;nav.hidden=true}
 if(a==='nav'){collapsed=!collapsed;nav.hidden=collapsed;if(narrow.matches)return}
 if(a==='project'){
 $('#project').hidden=!$('#project').hidden
 $('[data-act=project]').setAttribute('aria-expanded',!$('#project').hidden)
 return
 }
 if(a==='tab'){selected=review=null;tab=+id;page.scrollTop=0}
 if(a==='task'){if(filter&&filter!==find(id).agent)filter='';return openTask(find(id))}
 if(a==='close'){selected=null;draw();const target=page.querySelector('[data-act="task:'+t.id+'"]')||$('[aria-current]');target.focus({preventScroll:true});return}
 if(a==='review'){savedScroll=page.scrollTop;review=find(id);page.scrollTop=0;draw();$('.back').focus({preventScroll:true});return}
 if(a==='back')return goBack()
 if(a==='filter')return popup('Исполнитель',['Все исполнители',...agents].map((v,i)=>btn('pick:'+i,v+(filter===(agents[i-1]||'')?I('Check'):''),'line')).join(''))
 if(a==='pick'){filter=agents[id-1]||'';selected=null}
 if(a==='search'){
 popup('Найти поручение','<input type="search" aria-label="Поиск по названию или номеру" placeholder="Название или номер" autofocus><div class="list"></div>')
 const input=$('dialog input')
 input.oninput=()=>$('.list').innerHTML=tasks.filter(t=>('GH-'+t.id+' '+t.title).toLowerCase().includes(input.value.toLowerCase())).map(taskRow).join('')||'<p>Ничего не найдено</p>'
 input.oninput();return
 }
 if(a==='budget')return popup('Расходы проекта',`<p>atlas-web · Сегодня</p><h1>64 120 <small>из 100 000 токенов</small></h1><div class="meter"><span style="width:64.12%"></span></div>
 ${dl([['Вход','49 600'],['Выход','14 520'],['Осталось','35 880'],['Стоимость','$ 3,84 · неполные данные']])}<p class="note">* Для части запусков цена неизвестна. В сумму вошли только расходы с известной стоимостью.</p>`)
 if(a==='demo')return popup('Сценарии демо','<p>Локальный макет с вымышленными данными. Команды и патчи не выполняются.</p>'+
 btn('connect',I('WifiOff')+(offline?'Восстановить связь':'Потерять связь'),'line')+
 (pending().some(t=>t.decision==='patch')?btn('stale',I('RefreshCw')+'Новая версия патча','line'):'')+
 (find(45).status===1?btn('fail',I('TriangleAlert')+'Ошибка выполнения GH-45','line'):'')+
 btn('reset',I('RotateCcw')+'Начать демо заново','line'))
 if(a==='reset')return location.reload()
 if(a==='connect')offline=!offline
 if(a==='fail'){update(find(45),3,'Ошибка сборки','Сборка прервана · код выхода 1');tab=1;filter='';return openTask(find(45))}
 if(a==='stale'){
 review=r?.decision==='patch'?r:pending().find(t=>t.decision==='patch')
 review.stale=true;update(review,2,'Повторная проверка','Получена новая версия патча')
 }
 if(!offline){
 if(a==='new')return create()
 if(a==='assign')return popup('Принять задачу',select('agent','Принять от имени',t.agent?[t.agent]:agents),'Принять',d=>{t.agent=d.agent;update(t,1,'В работе','Исполнитель · '+t.agent)})
 if(a==='finish')return popup('Завершить поручение','<label>Результат<textarea required maxlength="1000" name="result"></textarea></label>','Завершить',d=>update(t,2,'Завершено','Результат · '+d.result))
 if(a==='reject'&&r?.decision==='cmd'){
 update(r,4,'Команда отклонена');tab=2;filter='';return openTask(r)
 }
 if(a==='confirm'&&r?.decision&&!r.stale&&$('#consent')?.checked){
 if(r.decision==='cmd'){
 update(r,1,'Команда разрешена однократно')
 update(r,2,'Проверка пройдена');r.decision='patch'
 notice('Демо · Тесты пройдены. Патч ждёт решения.')
 }else{
 update(r,2,'Применено','Патч применён · версия '+(r.id===48?1:3))
 notice('Демо · Изменения приняты')
 }
 filter='';return openTask(r)
 }
 }
 draw()
}
document.addEventListener('click',e=>{
 const b=e.target.closest('[data-act]')
 if(b&&!b.disabled)dispatch(b.dataset.act)
})
document.addEventListener('change',e=>{
 if(e.target.id==='consent')$('[data-act=confirm]').disabled=offline||!!review.stale||!e.target.checked
})
document.addEventListener('keydown',e=>{
 if(modal.open)return
 if((e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='k'){e.preventDefault();dispatch('search')}
 if(e.key==='Escape'){
 if(narrow.matches&&!collapsed)dispatch('nav')
 else if(review)goBack()
 else if(selected)dispatch('close')
 }
})
narrow.onchange=()=>{collapsed=narrow.matches;nav.hidden=collapsed}
draw()

if(location.hash==='#new')dispatch('new')
