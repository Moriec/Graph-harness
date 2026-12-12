const $=s=>document.querySelector(s)
const screens={
 editor:['Граф','Network','Граф агентов','editor-15','Свободная карта. Создание, раскладка и проверка связей.','graph',['15 агентов','editor.html#15'],['30 агентов','editor.html#30'],['50 агентов','editor.html#50'],['Права связи','graph.html'],['Быстрый ответ','workspace.html']],
 conversations:['Разговоры','MessageSquare','Разговоры и ввод','chat-project','Проектная переписка, личный помощник и контекст.','chat',['Личное','chat.html#friday'],['Отчёт команды','chat.html#release'],['Поле ввода','chat-composer.png'],['Изменения','chat-diff.png'],['Повтор','chat-retry.png']],
 work:['Поручения','ListTodo','Поручения и контроль','work-overview','Решения владельца и активные поручения проекта.','work',['Создание','work.html#new'],['Доска','work.html#board'],['История','work.html#history'],['Команда','work-team.png'],['Команда Bash','work-command.png'],['Приёмка','work-review.png']],
 agents:['Агенты','Bot','Настройки агента','agents-profile','Профиль, модель, права и инструменты участника команды.','agents',['Модель','agents.html#model'],['Доступ','agents.html?id=11#access'],['Инструменты','agents.html#tools'],['Память','agents.html#memory'],['Изменения','agents-changes.png']],
 settings:['Настройки','Settings2','Настройки приложения','settings-settings','Подключения к моделям, ресурсы проекта и интеграции.','settings',['Провайдеры','settings-providers.png'],['Вход по коду','settings-code.png'],['API-ключ','settings-anthropic.png'],['Служба','settings.html#service'],['MCP','settings.html#mcp']],
 states:['Состояния','GitBranch','Состояния и движение','states-sent','Передача поручения и восстановление после ошибки.','states',['Загрузка','states.html#loading'],['Первый запуск','states.html#empty'],['Ошибка','states.html#failed'],['Сверка','states.html#unknown'],['Нет связи','states.html#offline'],['Остановка','states.html#stop']]
}
$('#brand').innerHTML=icons.Workflow
function select(k){
 const [, ,name,img,description,doc,...links]=screens[k]
 $('#name').textContent=name;$('#description').textContent=description
 $('#preview img').src=img+'.png';$('#preview img').alt=name
 $('#open').href=$('#preview').href=(k==='conversations'?'chat':k)+'.html'
 $('#doc').href=doc+'.md'
 $('#variants').innerHTML=links.map(([label,href])=>'<a href="'+href+'">'+label+'</a>').join('')
 document.querySelectorAll('#sections button').forEach(el=>el.setAttribute('aria-pressed',el.dataset.key===k))
}
for(const [k,[label,ic]] of Object.entries(screens)){
 const el=document.createElement('button')
 el.innerHTML=icons[ic]+label;el.dataset.key=k
 el.onclick=()=>{select(k);history.replaceState(null,'','#'+k)}
 $('#sections').append(el)
}
function route(){
 const k=location.hash.slice(1)
 if(Object.hasOwn(screens,k))select(k)
 else if(!$('#sections [aria-pressed=true]'))select('editor')
}
route();window.onhashchange=route
$('#badges').innerHTML=[['Clock','В работе','muted'],['CircleHelp','Ждёт ответа','waiting'],['CircleCheck','Готово','success'],['CircleAlert','Ошибка','error']].map(([ic,t,c])=>'<span style="color:var(--'+c+')">'+icons[ic]+t+'</span>').join('')
$('#controls').onclick=e=>{if(e.target.tagName==='BUTTON')$('#feedback').textContent='Пример действия «'+e.target.textContent+'». Данные не меняются.'}
$('#example').oninput=e=>{
 const empty=!e.target.value.trim()
 e.target.setAttribute('aria-invalid',empty)
 $('#hint').textContent=empty?'Введите имя агента.':'Символов '+e.target.value.length+' из 100'
 $('#hint').style.color=empty?'var(--error)':''
}
$('#motion').onclick=()=>{
 const wire=$('.wire')
 wire.replaceChildren()
 $('#outcome').textContent='Передано'
 if(!matchMedia('(prefers-reduced-motion: reduce)').matches){
 const dot=document.createElement('i');wire.append(dot)
 dot.animate([{transform:'translateX(0)'},{transform:'translateX('+wire.clientWidth+'px)'}],{duration:parseFloat(getComputedStyle(document.documentElement).getPropertyValue('--handoff-time')),easing:'ease-in-out'}).onfinish=()=>dot.remove()
 }
}
const styles=getComputedStyle(document.documentElement)
for(const key of ['sidebar','canvas','page','panel','selected','hover','line','outline','text','muted','quiet','action','on-action','edge','focus','focus-bg','success','waiting','error','grid','input-border','inspector']){
 const button=document.createElement('button'),value=styles.getPropertyValue('--'+key).trim()
 button.innerHTML='<i style="background:'+value+'"></i>--'+key+'<code>'+value+'</code>'
 button.onclick=async()=>{
 const css='var(--'+key+')'
 try{await navigator.clipboard.writeText(css);$('#status').textContent='Скопировано '+css}
 catch{$('#status').textContent=css}
 }
 $('#swatches').append(button)
}
for(const key of ['nav-width','header-height','heading-size','radius-control','radius-node','radius-message','radius-composer','hover-time','menu-time','panel-time','camera-time','exit-time','handoff-time','graph-signal-time','notice-time']){
 $('#metrics').insertAdjacentHTML('beforeend','<span>--'+key+'<code>'+styles.getPropertyValue('--'+key).trim()+'</code></span>')
}
