// Standalone design fixture. No project, provider or MCP calls.
const $=s=>document.querySelector(s), I=k=>icons[k]||icons.Bot
const esc=v=>String(v).replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;')
const btn=(a,t,c='',extra='')=>`<button data-a="${a}" class="${c}" ${extra}>${t}</button>`
const nav=$('nav'), modal=$('dialog'), search=$('input[type=search]'), narrow=matchMedia('(max-width:830px)')
document.querySelectorAll('[data-i]').forEach(n=>n.innerHTML=I(n.dataset.i))
nav.hidden=narrow.matches
narrow.onchange=()=>nav.hidden=narrow.matches
const names=['Профиль','Модель','Доступ','Инструменты','Память']
const keys=['profile','model','access','tools','memory']
const fields=[
 {name:'Имя агента',description:'Роль в команде',instructions:'Инструкции',entry:'Начинает поручения',limit:'Лимит поручений'},
 {connection:'Подключение',model:'Модель',effort:'Уровень рассуждения'},
 {file_tree:'Просмотр каталогов',file_read:'Чтение файлов',file_edit:'Изменение файлов',scope:'Область доступа',roots:'Каталоги',review:'Проверка результата',read_goal:'Чтение цели',list_peers:'Список соседей'},
 {ui:'Навык · Интерфейсы',tests:'Навык · Тесты',web_search:'Поиск в интернете',github_read:'Чтение GitHub',market_compare:'Сравнение цен',docs:'Сервер документации',resolve:'Поиск библиотеки',query:'Чтение документации'},
 {memory_search:'Поиск в памяти',memory_propose:'Предложения об изменении памяти'}
]
const labels=Object.assign({},...fields), blank=Object.fromEntries(Object.keys(labels).map(k=>[k,false]))
const catalog={'OpenAI · Основное':['GPT-5.4','GPT-5.4 mini'],'Локальное подключение':['Qwen3'],'ChatGPT Plus':['GPT-5.4','GPT-5.4 mini'],'Anthropic':['Claude Sonnet 5','Claude Opus 4.8'],'Gemini':['Gemini Pro'],'Z.AI (GLM)':['GLM'],'Без подключения':[]}
const defaults={...blank,name:'',description:'',instructions:'',connection:'Без подключения',model:'',effort:'По умолчанию',limit:1,scope:'Без доступа',roots:''}
const agents=release15.agents.map(([name,icon,_,task],i)=>({...defaults,name,icon,description:task,entry:i===0,connection:'OpenAI · Основное',model:'GPT-5.4',read_goal:true,list_peers:true,scope:'Весь проект',file_read:true,file_tree:true,review:[10,11].includes(i),file_edit:i===9,instructions:'Работай в рамках поручения «'+task+'». Сообщи координатору о результате и оставшихся вопросах.'}))
Object.assign(agents[8],{description:'Разработка пользовательского интерфейса',instructions:'Реализуй интерфейс по согласованному макету. Используй компоненты проекта и соблюдай правила из AGENTS.md.\n\nПроверь состояния загрузки, ошибки и управление с клавиатуры. Передай ревьюеру список изменений и результаты тестов.',scope:'Выбранные каталоги',roots:'src\ntests',file_edit:true,effort:'Средний',ui:true,docs:true,query:true,resolve:true,memory_search:true})
const templates=[{...agents[8],name:'Фронтенд-разработчик'},agents[11]]
const start=Number(new URLSearchParams(location.search).get("id")??8)
let id=agents[start]?start:8,base=agents[id],d={...base},tab=Math.max(0,keys.indexOf(location.hash.slice(1))),offline=false,conflict=false,deferred,timer
const diff=()=>Object.keys(labels).filter(k=>String(d[k])!==String(base[k]))
const dirty=()=>diff().length||id<0
const switcher=(k,detail='',disabled=false,title=labels[k])=>`<label class="setting"><span>${title}${detail?'<small>'+esc(detail)+'</small>':''}</span><input id="${k}" role="switch" type="checkbox" ${d[k]?'checked':''} ${disabled?'disabled':''}></label>`
const input=(k,hint='',max=100)=>`<label>${labels[k]}<input id="${k}" placeholder="${hint}" maxlength="${max}" value="${esc(d[k])}"></label>`
const area=(k,hint)=>`<label>${labels[k]}<textarea id="${k}" placeholder="${hint}">${esc(d[k])}</textarea></label>`
const select=(k,opts)=>`<label>${labels[k]}<select id="${k}">${opts.map(v=>`<option value="${v}" ${d[k]===v?'selected':''}>${v||'Выберите модель'}</option>`).join('')}</select></label>`
const note=(s,w=false)=>`<div class="note ${w?'warning':''}">${I(w?'TriangleAlert':'Info')}<span>${s}</span></div>`
function list(){
 const q=search.value.toLowerCase().trim()
 $('#amount').textContent=agents.length
 $('#agents').innerHTML=agents.map((a,i)=>a.name.toLowerCase().includes(q)?btn('open:'+i,I(a.icon)+`<span class="cut">${esc(a.name)}</span>`+(a.entry?'<span class="end" title="Начинает поручения">'+I('ArrowRight')+'</span>':''),i===id?'active':'',i===id?'aria-current="true"':''):'').join('')||'<p class="quiet">Агент не найден</p>'
}
function profile(){
 const entry=agents.find(a=>a.entry)
 return `<div class="pair">${input('name','Например, Ревьюер') }${input('description','Чем занимается агент',240)}</div>
 ${area('instructions','Опишите задачу, порядок работы и ожидаемый результат')}
 <div>${switcher('entry',base.entry?'Этот агент первым получает новые поручения проекта.':d.entry?'Заменит агента «'+entry.name+'» для новых поручений.':'Сейчас поручения получает агент «'+entry.name+'».',base.entry,'Начинает новые поручения')}
 <label class="setting"><span>Лимит поручений<small>Сколько задач агент может вести одновременно. При нуле новые задачи недоступны.</small></span><input id="limit" type="number" min="0" step="1" value="${d.limit}"></label></div>`
}
function model(){
 const options=catalog[d.connection]
 return `<div><h2>Подключение и модель</h2><small>Список моделей зависит от выбранного подключения.</small><a style="padding-left:0;width:fit-content" href="settings.html" target="_blank" rel="noopener">Управление подключениями ${I('ArrowUpRight')}</a></div>
 ${select('connection',Object.keys(catalog))}
 ${options.length?select('model',['',...options]):note('Без подключения агент не сможет выполнять поручения, для которых нужна модель.',true)}
 ${d.model.startsWith('GPT')?select('effort',['По умолчанию','Низкий','Средний','Высокий']):''}
 ${d.model?note('Смена модели не меняет права агента и доступные ему инструменты.'):''}`
}
function readIssue(){
 return !d.file_read&&(d.file_edit||['ui','tests'].some(k=>d[k]&&!base[k]))
}
function access(){
 return `<div><h2 class="group-title">Файлы рабочей копии</h2>${switcher('file_tree')+switcher('file_read')+switcher('file_edit','Разрешает менять файлы в рабочей копии запуска.')}${readIssue()?note('Для изменения файлов и подключения новых навыков нужно разрешить чтение файлов.',true):''}</div>
 ${select('scope',['Весь проект','Выбранные каталоги','Без доступа'])}
 ${d.scope==='Выбранные каталоги'?'<div>'+area('roots','src')+'<small>По одному относительному пути в строке.</small></div>':''}
 ${d.scope==='Без доступа'&&(d.file_edit||d.file_read)?note('Без доступных каталогов агент не сможет работать с файлами проекта.',true):''}<div>${switcher('review','Для командной проверки нужны модель, чтение файлов и доступ ко всему проекту.')}${d.review&&(!d.model||!d.file_read||d.scope!=='Весь проект')?note('Агент не сможет работать тестировщиком в команде с этими настройками.',true):''}
 ${switcher('read_goal')+switcher('list_peers','Разрешения на передачу работы настраиваются на связях графа.')}</div>`
}
function tools(){
 return `<div><h2 class="group-title">Навыки проекта</h2>${switcher('ui','Компоненты, состояния и доступность','', 'Интерфейсы')+switcher('tests','Проверка пользовательских сценариев',false,'Тесты')}</div>
 <div><h2 class="group-title">Серверы MCP</h2>${switcher('docs','Выберите доступные агенту инструменты.',false,'Context7')}
 ${d.docs?'<div class="nested">'+switcher('resolve','resolve-library-id')+switcher('query','query-docs')+'</div>':''}</div>
 <div><h2 class="group-title">Внешние источники</h2>${switcher('web_search')+switcher('github_read','Задачи и запросы на слияние подключённого репозитория')+switcher('market_compare','Steam и GOG')}</div>`
}
function memory(){
 return `<div><h2>Память проекта</h2><small>Управляйте тем, как агент использует сохранённые решения команды.</small></div>
 <div>${switcher('memory_search','Агент сможет находить записи для текущего поручения.')+switcher('memory_propose','Агент сможет предлагать сохранить или удалить запись.')}</div>
 ${note('Вы решаете, какие предложения принять. Отключение доступа сохраняет существующие записи.')}`
}
function status(){
 const changes=diff()
 document.querySelectorAll('.tabs button').forEach((el,i)=>el.classList.toggle('changed',changes.some(k=>k in fields[i])))
 $('main footer .row').innerHTML=(changes.length?btn('review',I('FileDiff')+'Изменения · '+changes.length):'<span class="quiet">'+(id<0?'Черновик':'Изменений нет')+'</span>')+
 btn('reset',id<0?'Отмена':'Сбросить','end',dirty()?'':'disabled')+btn('save',id<0?'Добавить':'Сохранить','primary',!dirty()||offline||conflict?'disabled':'')
}
function draw(){
 list()
 $('#banner').hidden=!offline&&!conflict
 $('#banner').innerHTML=offline?'Нет связи. Черновик сохранён в окне.'+btn('offline','Восстановить'):conflict?'Граф изменился в другом окне.'+btn('reload','Сверить версии'):''
 $('#identity').innerHTML=`<span class="glyph">${I(d.icon)}</span><div><h1 class="cut">${esc(id<0?'Новый агент':base.name)}</h1><small class="cut">${esc(id<0?'atlas-web':base.model||'Без подключения')}${id>=0&&base.model?'　·　'+esc(base.effort):''}</small></div>${btn('more',I('Ellipsis'),'icon end','aria-label="Действия агента" title="Действия агента"')}`
 $('.tabs').innerHTML=names.map((n,i)=>btn('tab:'+i,n,i===tab?'active':'',i===tab?'aria-current="page"':'')).join('')
 $('.tabs .active').scrollIntoView({block:'nearest',inline:'nearest'})
 $('#fields').innerHTML=[profile,model,access,tools,memory][tab]()
 status()
}
function openAgent(i,source=defaults){
 id=i;base=i<0?defaults:agents[i];d={...(i<0?source:base)}
 if(i<0){d.entry=false;tab=0}
 if(narrow.matches)nav.hidden=true
 search.value='';$('#page').scrollTop=0;draw()
 $('#agents .active')?.scrollIntoView({block:'nearest'})
 if(i<0)$('#name').focus()
}
function popup(title,body,actions=''){
 modal.innerHTML=`<div class="top"><h2 id="modalHeading">${title}</h2>${btn('cancel',I('X'),'icon','aria-label="Закрыть"')}</div>${body}${actions?'<footer>'+btn('cancel','Отмена')+actions+'</footer>':''}`
 modal.showModal()
}
function toast(text){
 clearTimeout(timer);$('#toast').textContent=text;$('#toast').hidden=false
 timer=setTimeout(()=>$('#toast').hidden=true,2400)
}
function guard(fn){
 if(!dirty())return fn()
 deferred=fn
 popup('Сбросить изменения?','<p>Несохранённые настройки этого агента будут потеряны.</p>',btn('discard','Сбросить','danger'))
}
const display=v=>esc(v===true?'Включено':v===false?'Выключено':v||'Не задано')
function summary(){
 return diff().map(k=>`<div class="change"><strong>${labels[k]}</strong><small>Было · ${display(base[k])}</small>Стало · ${display(d[k])}</div>`).join('')
}
function validate(){
 let key,msg
 if(!d.name.trim()){key='name';msg='Введите имя агента.'}
 else if(d.limit===''||!Number.isSafeInteger(+d.limit)||+d.limit<0||+d.limit>2147483647){key='limit';msg='Введите целое число от 0 до 2 147 483 647.'}
 else if(d.connection!=='Без подключения'&&!d.model){key='model';msg='Выберите модель подключения.'}
 else if(readIssue()){key='file_read';msg='Включите чтение или снимите зависимые права.'}
 else if(d.scope==='Выбранные каталоги'&&(!d.roots.trim()||d.roots.trim().split('\n').some(r=>!r.trim()||/^[./\\]|:|\\|(^|\/)\.\.(\/|$)/.test(r.trim())))){key='roots';msg='Укажите относительные пути внутри проекта, например src.'}
 if(!key)return true
 tab=fields.findIndex(f=>key in f);draw()
 const el=$('#'+key);el.classList.add('invalid');el.setAttribute('aria-invalid','true')
 el.insertAdjacentHTML('afterend','<small role="alert" class="bad" id="err">'+msg+'</small>');el.setAttribute('aria-describedby','err');el.focus()
 return false
}
function save(){
 if(offline||conflict||!validate())return
 d.name=d.name.trim()
 if(d.entry)agents.forEach(a=>a.entry=false)
 if(d.scope!=='Выбранные каталоги')d.roots=''
 if(id<0)id=agents.length
 agents[id]={...d,limit:+d.limit}
 openAgent(id);toast('Настройки сохранены в демо')
}
function act(a){
 const [k,v]=a.split(':')
 if(modal.open)modal.close()
 if(k==='nav'){nav.hidden=!nav.hidden;if(!nav.hidden)search.focus();return}
 if(k==='back')return guard(()=>location.href='editor.html')
 if(k==='tab'){tab=+v;$('#page').scrollTop=0;draw();$('.tabs .active').focus();return}
 if(k==='open'){if(+v===id){nav.hidden=narrow.matches;return}return guard(()=>openAgent(+v))}
 if(k==='reset')return guard(()=>openAgent(id<0?8:id))
 if(k==='discard')return deferred()
 if(k==='add')return popup('Добавить агента',btn('new',I('Plus')+'С чистого листа','line')+'<p>Из шаблона</p>'+templates.map((t,i)=>btn('new:'+i,I(t.icon)+'<span>'+esc(t.name)+'<small>'+esc(t.model||'Без подключения')+'</small></span>','line')).join(''))
 if(k==='new')return guard(()=>openAgent(-1,v===undefined?defaults:templates[+v]))
 if(k==='more')return popup('Действия агента',btn('copy',I('Copy')+'Создать копию','line')+btn('template',I('Layers')+'Сохранить как шаблон','line')+'<p>Копируются сохранённые настройки без связей и истории.</p>')
 if(k==='copy'||k==='template'){
 if(id<0||dirty())return toast('Сначала сохраните настройки агента')
 if(k==='copy')return openAgent(-1,{...base,name:(base.name.slice(0,92)+' · копия')})
 if(+base.limit===0)return toast('Для шаблона нужен лимит от 1')
 templates.push({...base,entry:false});return toast('Шаблон добавлен в демо')
 }
 if(k==='save'){
 if(!validate())return
 if(diff().some(x=>d[x]===true||x==='scope'||x==='roots'||x==='connection'))return act('review')
 return save()
 }
 if(k==='review')return popup('Проверка изменений','<p>'+esc(d.name||'Новый агент')+'</p>'+summary(),btn('apply',id<0?'Добавить':'Сохранить','primary',offline||conflict?'disabled':''))
 if(k==='apply')return save()
 if(k==='demo')return popup('Сценарии демо','<p>Настройки хранятся до перезагрузки. Данные и подключения вымышлены.</p>'+btn('offline',I('WifiOff')+(offline?'Восстановить связь':'Потерять связь'),'line')+(id>=0?btn('conflict',I('RefreshCw')+'Изменение графа в другом окне','line'):'')+btn('restart',I('RotateCcw')+'Начать заново','line'))
 if(k==='restart')return location.reload()
 if(k==='offline'){offline=!offline;draw()}
 if(k==='conflict'){conflict=true;draw()}
 if(k==='reload')return popup('Граф изменился','<p>В другом окне добавлена связь. Настройки агента остались прежними. Можно перенести черновик на новую версию графа.</p>'+summary(),btn('merge','Перенести черновик','primary'))
 if(k==='merge'){conflict=false;draw()}
}
document.addEventListener('click',e=>{const b=e.target.closest('[data-a]');if(b&&!b.disabled)act(b.dataset.a)})
search.oninput=list
$('#fields').oninput=e=>{
 const el=e.target,k=el.id
 d[k]=el.type==='checkbox'?el.checked:el.value
 if(el.classList.contains('invalid')){el.classList.remove('invalid');el.removeAttribute('aria-invalid');el.removeAttribute('aria-describedby');$('#err')?.remove()}
 if(k==='connection'){d.model=base.connection===d.connection?base.model:'';d.effort='По умолчанию'}
 if(k==='model')d.effort='По умолчанию'
 if(k==='scope'&&d.scope!=='Выбранные каталоги')d.roots=base.roots
 if(k==='docs'&&!d.docs)d.resolve=d.query=false
 if(['entry','connection','model','scope','docs','review','file_read','file_edit'].includes(k)){
 const scroll=$('#page').scrollTop;draw();$('#page').scrollTop=scroll;$('#'+k).focus({preventScroll:true})
 }else status()
}
document.addEventListener('keydown',e=>{
 if(modal.open)return
 if((e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='s'){e.preventDefault();if(dirty()&&!offline&&!conflict)act('save')}
 if(e.key==='Escape'&&narrow.matches)nav.hidden=true
})
// Optional preview from the settings study. Only known sample indices are accepted.
const demo=new URLSearchParams(location.search).get('modelDemo')
if(demo&&/^[0-4]-[01]$/.test(demo)){
 const connection=['ChatGPT Plus','Anthropic','OpenAI · Основное','Gemini','Z.AI (GLM)'][demo[0]]
 const model=catalog[connection][demo[2]]
 if(model)Object.assign(d,{connection,model,effort:'По умолчанию'})
}
draw()
