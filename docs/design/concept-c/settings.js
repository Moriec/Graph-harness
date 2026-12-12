// Local design study. No IPC, storage, network requests or real credentials.
const $=s=>document.querySelector(s), I=k=>icons[k]||icons.Layers
const esc=v=>String(v).replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;')
const b=(a,t,c='',extra='')=>`<button type="button" class="${c}" data-action="${a}" ${extra}>${t}</button>`
const icon=(a,i,t,c='')=>b(a,I(i),'icon '+c,`title="${t}" aria-label="${t}"`)
const nav=$('nav'), content=$('.wrap'), dialog=$('dialog'), narrow=matchMedia('(max-width:830px)')
const pages={models:['Модели','Layers'],templates:['Шаблоны агентов','Bot'],interface:['Интерфейс','Settings2'],service:['Служба','Terminal'],telegram:['Telegram','MessageSquare'],calendar:['Google Calendar','CalendarDays'],mcp:['Серверы MCP','Network'],skills:['Навыки','BookOpen'],memory:['Память','History']}
const brands=['ChatGPT Plus','Anthropic','OpenAI','Gemini','Z.AI (GLM)']
const catalogs=[['GPT-5.4','GPT-5.4 mini'],['Claude Sonnet 5','Claude Opus 4.8'],['GPT-5.4'],['Gemini Pro'],['GLM']]
const mark=(i,tiny=false)=>`<span class="mark brand ${tiny?'tiny':''}" aria-hidden="true">${i<3?'<img alt="" src="provider-'+(i===1?'anthropic':'openai')+'.svg">':i===3?'G':'Z'}</span>`
const glyph=i=>`<span class="mark">${I(i)}</span>`
const ready='<span class="state"><span class="dot"></span>Подключено</span>'
const row=(a,ic,t,s='',end='')=>'<div>'+b(a,ic+'<span class="desc"><strong>'+esc(t)+'</strong>'+(s?'<small>'+esc(s)+'</small>':'')+'</span>'+end+I('ChevronRight'),'item')+'</div>'
const block=(title,body,more='',cls='stack')=>`<section><div class="row sectionTitle"><h2>${title}</h2>${more}</div><div class="${cls}">${body}</div></section>`
const title=(t,p,a='',action='')=>`<div class="top"><h1>${t}</h1>${a?b(a,I('Plus')+action,'primary'):''}</div><p class="intro">${p}</p>`
const options=(items,selected)=>items.map((t,i)=>`<option value="${i}" ${i===+selected?'selected':''}>${esc(t)}</option>`).join('')
const entry=(type,label)=>({type,label,error:false})
function localData(){return {
 connections:[entry(0,'Личный аккаунт'),entry(1,'Команда разработки')],
 templates:[['Фронтенд','Реализация интерфейсов по макетам'],['Тестировщик','Проверка результата поручения']],
 mcp:[['context7','http://127.0.0.1:8808/mcp'],['docs','http://127.0.0.1:8809/mcp']],
 skills:[['Интерфейсы','Используй компоненты проекта. Проверь доступность и состояние пустого списка.'],['Тесты','Проверь основной сценарий и восстановление после ошибки.']],
 memory:[['Обновление авторизации','Ранее созданные сессии остаются действительными до истечения срока.'],['Подготовка релиза 2.4','Перед выпуском собирать отчёты разработки и тестирования.']],
 proposal:true,calendar:false,telegram:true,temporary:false
}}
const data=[localData(),{...localData(),connections:[],templates:[],mcp:[],skills:[],memory:[],proposal:false,telegram:false}]
let page=Object.hasOwn(pages,location.hash.slice(1))?location.hash.slice(1):'models',target=0,host='Рабочая станция',db=data[0],filter=-1,collapsed=narrow.matches,timer
const service=()=>target?host:'Этот компьютер'
const config={density:0,size:0}
function shell(){
 nav.hidden=collapsed
 nav.innerHTML=`<header><a href="index.html">${I('ArrowLeft')}Graph Harness</a>${icon('nav','PanelLeft','Скрыть меню','end')}</header>`+
 Object.entries(pages).map(([k,[label,i]])=>({models:'<h3>Настройки</h3>',telegram:'<h3>Интеграции</h3>',mcp:'<h3>Проект · atlas-web</h3>'}[k]||'')+b('page:'+k,I(i)+label+(k==='memory'&&db.proposal?'<span class="end count">1</span>':''),page===k?'active':'',page===k?'aria-current="page"':'')).join('')+
 '<div class="foot">'+b('page:service',I('Terminal')+'<span class="cut">'+esc(service())+'<small>Служба доступна</small></span><span class="end">'+I('ChevronsUpDown')+'</span>')+'</div>'
 $('main header').innerHTML=icon('nav','PanelLeft','Меню')+'Настройки'+I('ChevronRight')+'<strong>'+pages[page][0]+'</strong>'+icon('demo','SlidersHorizontal','Сценарии демо')
}
function models(){
 const c=db.connections
 if(!c[filter])filter=-1
 const list=c.map(({type,label,error},i)=>row('connection:'+i,mark(type),brands[type],(type?'API-ключ':'Вход по коду')+' · '+label,error?'<span class="state warn">Ошибка входа</span>':ready)).join('')
 const available=c.flatMap(({type,label,error},i)=>error||filter!==-1&&filter!==i?[]:catalogs[type].map((model,n)=>row('model:'+i+':'+n,mark(type,true),model,'','<span class="quiet">'+esc(c.filter(a=>a.type===type).length>1?label:brands[type])+'</span>'))).join('')
 return title('Подключения к моделям','Подключите провайдера, чтобы выбрать его модели в настройках агентов.','add','Подключить')+
 (db.temporary?'<div class="note warn">Временное хранилище. После перезапуска службы подключения придётся настроить заново.</div>':'')+
 block('Подключения',list||'<div class="empty">У этой службы пока нет подключений. Начните с аккаунта ChatGPT Plus или API-ключа.</div>','<span class="count">'+c.length+'</span>')+
 (c.length?block('Доступные модели',available||'<div class="empty">Список недоступен. Проверьте подключение.</div>',`<select class="mini" id="filter" aria-label="Фильтр подключений"><option value="-1">Все подключения</option>${options(c.map(v=>brands[v.type]+' · '+v.label),filter)}</select>`,'catalog'):'')
}
const resource={
 templates:['Шаблоны агентов','Сохранённые конфигурации этой службы. Изменения шаблона применяются при создании нового агента.','Создать','Bot'],
 mcp:['Серверы MCP','Серверы проекта atlas-web. Доступ к инструментам выдаётся каждому агенту отдельно.','Добавить сервер','Network'],
 skills:['Навыки','Инструкции проекта atlas-web. Выберите навык в настройках агента, чтобы использовать его в работе.','Добавить навык','BookOpen'],
 memory:['Память','Записи проекта atlas-web по беседам. Новые предложения требуют вашего решения.','','MessageSquare']
}
function resources(){
 const [t,p,action,ic]=resource[page]
 return title(t,p,action?'edit':'',action)+(page==='memory'&&db.proposal?block('На рассмотрении',row('proposal',glyph('Inbox'),'Дождаться проверки входа перед релизом','Подготовка релиза 2.4')):'')+
 block(page==='memory'?'Сохранённые записи':page==='templates'?'Библиотека':'atlas-web',db[page].map(([name,body],i)=>row('edit:'+i,glyph(ic),name,body)).join('')||'<div class="empty">Здесь пока пусто</div>','','stack regular')+
 (page==='memory'?'':'<a class="line" target="_blank" rel="noopener" href="agents.html#'+(page==='templates'?'profile':'tools')+'">Настройки агента '+I('ArrowUpRight')+'</a>')
}
function others(){
 if(resource[page])return resources()
 if(page==='interface')return title('Интерфейс','Параметры этого окна. Изменения видны сразу.')+block('Отображение',
 [['density','Плотность списка',['Обычная','Компактная']],['size','Размер текста',['Обычный','Увеличенный']]].map(([k,n,opts])=>`<label class="setting">${n}<select id="${k}">${options(opts,config[k])}</select></label>`).join('')+`<div class="setting">Оформление<span class="quiet">Тёмное</span></div>`,'','')+block('Предпросмотр',row('page:models',glyph('Layers'),'Модели','Открыть список подключений'))
 if(page==='service')return title('Служба','У каждой службы свои проекты, подключения и шаблоны.')+block('Место запуска',['Этот компьютер',host].map((name,i)=>row('target:'+i,glyph(i?'Network':'Terminal'),name,i?'Другой хост через SSH':'Локальная служба',target===i?'<span class="state">'+I('Check')+'Выбрано</span>':'')).join(''))
 const tg=page==='telegram',connected=db[page]
 return title(pages[page][0],'Служба · '+esc(service()))+block('Подключение',row('integrate',glyph(pages[page][1]),tg?'Бот Telegram':'Google Calendar',tg?(connected?'@atlas_demo_bot · Ответы модели включены':'Привяжите личный чат к боту'):target?'Настраивается на удалённом хосте':'События личного календаря',connected?ready:'<span class="quiet">Настроить</span>'))
}
function draw(){shell();content.innerHTML=page==='models'?models():others()}
function popup(t,body,buttons='',submit){
 if(dialog.open)dialog.close()
 $('#toast').hidden=true
 dialog.innerHTML=`<div class="top"><h2 id="dialogTitle">${esc(t)}</h2>${icon('close','X','Закрыть')}</div><form><div class="dialogbody">${body}</div>${buttons?'<footer>'+b('close','Отмена')+buttons+'</footer>':''}</form>`
 $('form').onsubmit=e=>{e.preventDefault();if(!submit)return
 const values=Object.fromEntries(new FormData(e.target))
 for(const k in values)if(!values[k].trim()){e.target.elements[k].focus();return}
 submit(values)}
 dialog.showModal()
}
const ok=t=>'<button class="primary">'+t+'</button>'
const field=(label,key,value='',extra='')=>`<label>${label}<input required name="${key}" maxlength="100" value="${esc(value)}" ${extra}></label>`
const sample=label=>`<label>${label}<input type="password" readonly value="demo-only" aria-label="${label}"></label><small class="test">В демо используется вымышленное значение.</small>`
const line=(a,ic,t,s='')=>b(a,ic+'<span><strong>'+esc(t)+'</strong><small>'+esc(s)+'</small></span>'+I('ChevronRight'),'line')
const active=()=>db.connections.findIndex(c=>c.type===0)
function done(s){
 dialog.close();draw();$('#toast').textContent=s;$('#toast').hidden=false;clearTimeout(timer);timer=setTimeout(()=>$('#toast').hidden=true,2200)
}
let code=4825
function auth(type,index){
 const plus=!type
 if(plus)return popup('Вход в ChatGPT Plus','<p>Откройте страницу OpenAI в браузере и введите код устройства.</p><pre>DEMO-'+(++code)+'</pre><div class="note">Демонстрация входа. Код вымышленный, авторизация не выполняется.</div>',b('loginError','Код истёк')+b('login','Завершить демо-вход','primary'))
 popup(brands[type]+' · API-ключ',field('Название подключения','label',db.connections[index]?.label||'','placeholder="Например, для разработки" autofocus')+sample('API-ключ'),ok('Подключить'),v=>{
 const next=entry(type,v.label.trim())
 if(index!==undefined)db.connections[index]=next
 else db.connections.push(next)
 filter=-1;done('Подключение добавлено в демо')
 })
}
function connection(i){
 const c=db.connections[i],{type,label,error}=c
 popup(brands[type],'<p>'+esc(label)+'</p>'+(error?'<p class="warn">Не удалось войти. Проверьте подключение и повторите попытку.</p>':'<dl><dt>Состояние</dt><dd>Подключено</dd><dt>Авторизация</dt><dd>'+(type?'API-ключ':'Код устройства')+'</dd><dt>Модели</dt><dd>'+catalogs[type].join(', ')+'</dd></dl>')+
 '<p class="note">Служба · '+esc(service())+'</p>',
 (!type&&!error?b('auth:0','Войти заново'):'')+b('remove:'+i,type?'Удалить ключ':'Выйти','danger')+b(error?'retry:'+i:'show:'+i,error?'Повторить':'Показать модели','primary'))
}
function edit(i){
 const [name='',body='']=db[page][i]||[], save=(n,s)=>{
 if(Number.isInteger(i))db[page][i]=[n,s]
 else db[page].push([n,s])
 done('Сохранено в демо')
 }
 if(page==='memory')return popup(name,'<p>'+esc(body)+'</p><a href="chat.html#'+(name.includes('релиз')?'release':'auth')+'">Беседа '+I('ArrowUpRight')+'</a>')
 if(page==='mcp'){
 if(name)return popup(name,'<p>'+esc(body)+'</p>'+(name==='context7'?'<div class="note">resolve-library-id<br>query-docs</div>':'<p>Список инструментов не загружен.</p>')+'<a href="agents.html#tools">Права агента '+I('ArrowUpRight')+'</a>')
 return popup('Добавить сервер',field('Короткое имя','id','','pattern="[a-z][a-z0-9]{0,15}" title="До 16 строчных латинских букв и цифр, начиная с буквы"')+field('Адрес сервера','url','http://127.0.0.1:8809/mcp','type="url"')+'<small>HTTP на 127.0.0.1 с портом на машине службы. Демо не обращается к сети.</small>',ok('Добавить'),v=>{
 const url=$('[name=url]')
 const endpoint=/^http:\/\/127\.0\.0\.1:(\d+)(?:\/(?!\/)[^?#\s\\]*)?$/.exec(v.url)
 if(!endpoint||+endpoint[1]<1||+endpoint[1]>65535){
   url.setCustomValidity('Введите адрес вида http://127.0.0.1:8809/mcp без параметров и учётных данных.')
   url.oninput=()=>url.setCustomValidity('')
   url.reportValidity()
   return
 }
 if(db.mcp.some(a=>a[0]===v.id)){const f=$('[name=id]');f.setCustomValidity('Имя уже занято');f.oninput=()=>f.setCustomValidity('');f.reportValidity();return}save(v.id,v.url)})
 }
 const skill=page==='skills'
 popup(skill?'Навык проекта':'Шаблон агента',field('Название','title',name)+`<label>${skill?'Инструкции':'Роль и инструкции'}<textarea name="body" required>${esc(body)}</textarea></label>`+(!skill?'<small>Краткий редактор демо. Полную конфигурацию можно собрать в профиле агента.</small>':''),ok('Сохранить'),v=>save(v.title.trim(),v.body.trim()))
}
function changeTarget(i){
 if(target===i)return popup(service(),'<p>Служба уже выбрана.</p>')
 const change=name=>{if(name)host=name;target=i;db=data[i];filter=-1;done('Служба выбрана в демо')}
 if(i)popup('Другой хост через SSH',field('Имя хоста','host',host)+field('Локальный адрес открытого SSH-туннеля','addr','127.0.0.1:17342')+sample('Токен API службы')+'<p>В демо доступен один удалённый профиль со своим списком подключений.</p>',ok('Переключиться'),v=>change(v.host))
 else popup('Вернуться на этот компьютер?','<p>Откроются локальные проекты и подключения.</p>',ok('Переключиться'),()=>change())
}
function act(key){
 const [a,v,n]=key.split(':'),i=Number(v),c=db.connections[i]
 if(dialog.open)dialog.close()
 if(a==='nav'){collapsed=!collapsed;nav.hidden=collapsed;return}
 if(a==='page'){page=v;filter=-1;if(narrow.matches)collapsed=true;$('#page').scrollTop=0;draw();return}
 if(a==='add')return popup('Подключить провайдера',brands.map((name,j)=>line(!j&&active()>=0?'connection:'+active():'auth:'+j,mark(j),name,j?'API-ключ':active()>=0?'Управление аккаунтом':'Вход по коду устройства')).join(''))
 if(a==='auth')return auth(i)
 if(a==='connection')return connection(i)
 if(a==='retry')return auth(c.type,i)
 if(a==='loginError')return popup('Срок действия кода истёк','<p>Получите новый код и повторите вход.</p>',b('auth:0','Получить новый код','primary'))
 if(a==='login'){if(active()<0)db.connections.unshift(entry(0,'Личный аккаунт'));else db.connections[active()].error=false;filter=-1;return done('Демо-вход выполнен')}
 if(a==='show'){filter=i;draw();$('.catalog').scrollIntoView({block:'nearest'});return}
 if(a==='remove')return popup(c.type?'Удалить ключ?':'Выйти из ChatGPT Plus?',`<p>Подключение «${esc(c.label)}» станет недоступно. Для агентов, которые его используют, понадобится заново выбрать подключение.</p>`,b('delete:'+i,c.type?'Удалить':'Выйти','danger'))
 if(a==='delete'){db.connections.splice(i,1);filter=-1;return done('Подключение удалено из демо')}
 if(a==='model')return popup(catalogs[c.type][+n],'<dl><dt>Провайдер</dt><dd>'+brands[c.type]+'</dd><dt>Подключение</dt><dd>'+esc(c.label)+'</dd></dl><p>Модель назначается отдельно в профиле каждого агента.</p><a target="_blank" rel="noopener" href="agents.html?modelDemo='+c.type+'-'+n+'#model">Открыть в профиле агента '+I('ArrowUpRight')+'</a>')
 if(a==='target')return changeTarget(i)
 if(a==='edit')return edit(i)
 if(a==='proposal')return popup('Сохранить в памяти?','<p>Дождаться проверки входа перед релизом.</p><small>Подготовка релиза 2.4 · Координатор</small>',b('decide:no','Пропустить')+b('decide:yes','Сохранить','primary'))
 if(a==='decide'){db.proposal=false;if(v==='yes')db.memory.push(['Подготовка релиза 2.4','Дождаться проверки входа перед релизом.']);return done('Решение принято в демо')}
 if(a==='integrate'){
 if(page==='calendar'&&target)return popup('Google Calendar','<p>Доступ настраивается на хосте удалённой службы.</p>')
 if(page==='calendar')return popup('Google Calendar','<p>При первом подключении выберите JSON-файл клиента OAuth для настольного приложения. Затем войдите в Google в браузере.</p><div class="note">В демо пропущены выбор файла и авторизация.</div>',b('linked','Завершить демо-вход','primary'))
 return popup('Бот Telegram',sample('Токен бота')+'<p>Следующий шаг — привязка личного чата.</p>',b('bind','Показать пример','primary'))
 }
 if(a==='bind')return popup('Привязка чата','<p>Пример команды для личного чата с ботом</p><pre>/bind DEMO</pre>',b('linked','Завершить демо','primary'))
 if(a==='linked'){db[page]=true;return done('Демо завершено')}
 if(a==='demo')return popup('Сценарии демо','<p>Все данные вымышлены. Настройки действуют до перезагрузки вкладки.</p>'+line('guest',I('CircleDashed'),'Первый вход','Пустой список подключений')+line('issue',I('TriangleAlert'),'Ошибка входа ChatGPT Plus')+line('storage',I('LockKeyhole'),db.temporary?'Обычное хранилище':'Временное хранилище')+line('restart',I('RotateCcw'),'Начать заново'))
 if(a==='restart')return location.reload()
 if(a==='guest')db.connections=[]
 if(a==='issue'){if(active()<0)db.connections.unshift(entry(0,'Личный аккаунт'));db.connections[active()].error=true}
 if(a==='storage')db.temporary=!db.temporary
 if(['guest','issue','storage'].includes(a))act('page:models')
}
document.addEventListener('click',e=>{const el=e.target.closest('[data-action]');if(el)act(el.dataset.action)})
document.addEventListener('change',e=>{
 const k=e.target.id
 if(k==='filter'){filter=+e.target.value;content.innerHTML=models();$('#filter').focus()}
 if(k in config){config[k]=+e.target.value;document.body.classList.toggle(k==='density'?'compact':'large',!!config[k])}
})
narrow.onchange=()=>{collapsed=narrow.matches;nav.hidden=collapsed}
document.addEventListener('keydown',e=>{if(!dialog.open&&e.key==='Escape'&&narrow.matches){collapsed=true;nav.hidden=true}})
draw()
