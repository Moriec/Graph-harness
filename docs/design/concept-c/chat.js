// Offline interaction study. No IPC, external files, model calls or account access.
const $=s=>document.querySelector(s), all=s=>[...document.querySelectorAll(s)];
const esc=s=>String(s).replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;');
const I=k=>icons[k]||'';
all('[data-icon]').forEach(n=>n.innerHTML=I(n.dataset.icon));
const nav=$('nav'), aside=$('aside'), modal=$('dialog'), field=$('textarea'), picker=$('#picker'), scrollBox=$('#scroll');
const icon=(key,symbol,title,cls='',value='')=>'<button type="button" class="icon '+cls+'" data-act="'+key+'" data-value="'+esc(value)+'" title="'+esc(title)+'" aria-label="'+esc(title)+'">'+I(symbol)+'</button>';
const button=(key,text,cls='',value='')=>'<button type="button" class="'+cls+'" data-act="'+key+'" data-value="'+esc(value)+'">'+text+'</button>';
const response=(text,opts={})=>({text,...opts});
const user=text=>({text,mine:true});
const activity=['Прочитан файл src/auth/session.ts','Проверены вызовы refreshSession','Запущены тесты авторизации · 12 из 12'];
const snippet='const expiresAt = session.expiresAt ?? createdAt + ttl;\nreturn expiresAt > now;';
const diff=[
  ['src/auth/session.ts',['  const ttl = policy.sessionLifetime;','- return session.expiresAt > now;','+ const expiresAt = session.expiresAt ?? createdAt + ttl;','+ return expiresAt > now;']],
  ['tests/session.test.ts',["+ it('keeps valid sessions', () => {",'+   expect(isValid(legacy)).toBe(true);','+ });']]
];
function make(id,title,agent,messages,personal=false){
  return {id,title,agent,messages,personal,draft:'',extras:[],model:'GPT-5.4',effort:'Средний',state:'ready',atEnd:true,scroll:0};
}
const chats=[
  make('auth','Обновление авторизации','Разработчик',[
    user('Обнови проверку сессий к релизу 2.4. Пользователи, которые уже вошли, должны остаться в системе.'),
    response('Сохранил действующие сессии. Если в старой записи нет срока действия, он вычисляется от даты создания. Повторный вход понадобится только после истечения срока.',{activity,code:snippet,patch:true,after:'Все 12 тестов прошли. Добавил проверку для сессий, созданных до обновления.'})
  ]),
  make('release','Подготовка релиза 2.4','Координатор',[
    user('Что осталось до выпуска версии 2.4?'),
    response('Две проверки из трёх завершены. Перед выпуском нужно дождаться проверки на тестовом стенде.',{report:true,activity:['Собраны отчёты разработчика и аналитика','Проверены состояния трёх поручений']})
  ]),
  make('qa','Проверка входа','Тестировщик',[
    user('Проверь, как работает вход после обновления.'),
    response('Существующая сессия осталась активной. Для проверки восстановления пароля нужна тестовая почта. Использовать локальный почтовый стенд?',{activity:['Проверено продление сессии','Проверен повторный вход']})
  ]),
  make('friday','План на пятницу','Помощник',[
    user('Составь план на пятницу. Хочу оставить вторую половину дня свободной.'),
    response('Предлагаю закончить к полудню. Между встречей и работой над релизом оставил 15 минут.',{schedule:true})
  ],true),
  make('notes','Идеи для заметок','Помощник',[
    user('Хочу в конце каждой недели коротко подводить итоги. Люблю формат из трёх вопросов.'),
    response('Что получилось лучше всего?\nЧто стоило сделать иначе?\nКакой один шаг изменит следующую неделю?',{memory:true})
  ],true)
];
const initial=location.hash.slice(1);
if(initial==='new')chats.unshift(make('new','Новый разговор','Помощник',[],true));
let curr=chats.find(c=>c.id===initial)||chats[0],panel='',menu='',cursor=0,token=null,toastTimer,folded=false;
const narrow=()=>innerWidth<=790;
nav.hidden=narrow();
function toast(s){
  clearTimeout(toastTimer);$('#toast').textContent=s;$('#toast').hidden=false;
  toastTimer=setTimeout(()=>$('#toast').hidden=true,2200);
}
function row(c){
  let badge='';
  if(c.state==='busy')badge='<i class="end spin">'+I('LoaderCircle')+'</i>';
  else if(c.draft||c.extras.length)badge='<i class="end" title="Черновик">'+I('PencilLine')+'</i>';
  else if(c.state!=='ready'||(c.id==='qa'&&c.messages.length===2))badge='<i class="end dot" title="Нужен ответ"></i>';
  else if(c.unread)badge='<i class="end dot green" title="Новый ответ"></i>';
  return '<button data-act="switch" title="'+esc(c.title)+'" data-value="'+c.id+'" class="'+(c.personal?'':'sub ')+(c===curr?'active':'')+'" '+(c===curr?'aria-current="page"':'')+'>'+I('MessageSquare')+'<span class="cut">'+esc(c.title)+'</span>'+badge+'</button>';
}
function sidebar(){
  $('#threads').innerHTML='<h3>Проекты</h3>'+button('fold',I('Folder')+'atlas-web<i class="end">'+I(folded?'ChevronRight':'ChevronDown')+'</i>')+
    (folded?'':'<a class="sub" href="editor.html" target="_blank" rel="noopener">'+I('Network')+'Граф агентов</a><a class="sub" href="work.html" target="_blank" rel="noopener">'+I('ListChecks')+'Поручения</a>'+chats.filter(c=>!c.personal).map(row).join(''))+
    '<h3>Личное</h3>'+chats.filter(c=>c.personal).map(row).join('');
}
function header(){
  $('#head').innerHTML=(nav.hidden?icon('side','PanelLeft','Открыть панель'):'')+
    '<span class="row folder">'+I(curr.personal?'MessagesSquare':'FolderGit2')+(curr.personal?'Личное':'atlas-web')+'</span>'+I('ChevronRight')+
    '<h1 class="cut" title="'+esc(curr.title)+'">'+esc(curr.title)+'</h1><div class="row end">'+
    (curr.personal?'':'<a href="editor.html" target="_blank" rel="noopener" title="Открыть демо графа">'+I('Network')+'<span class="map-label">Граф</span></a>')+
    icon('info','PanelRight','Сведения о разговоре')+icon('options','Ellipsis','Действия и сценарии демо')+'</div>';
  document.title=curr.title+' · Graph Harness';
}
function table(rows){
  return '<table>'+rows.map((r,i)=>'<tr>'+r.map(v=>i?'<td>'+v+'</td>':'<th>'+v+'</th>').join('')+'</tr>').join('')+'</table>';
}
function proposal(m,i){
  const mem=m.memory;
  return '<section class="proposal"><div class="row">'+I(mem?'Brain':'CalendarDays')+(mem?'Предложение памяти':'Черновик события · 18 декабря')+'</div>'+
    (mem?'Запомнить предпочтение для еженедельных итогов из трёх вопросов?':'Сверка с командой · 09:30–10:00, Москва')+
    '<div class="row">'+(m.decision?'<small>'+esc(m.decision)+'</small>':button('confirm',mem?'Запомнить':'Добавить в календарь','primary',i)+button('skip','Пропустить','',i))+'</div></section>';
}
function message(m,i){
  if(m.mine)return '<article class="mine">'+esc(m.text)+'</article>';
  return '<article><div class="author">'+I(curr.personal?'Orbit':curr.id==='auth'?'Braces':'Bot')+curr.agent+'</div>'+
    (m.activity?'<details class="activity"><summary>'+I('CircleCheck')+'Ход работы · '+m.activity.length+' действия '+I('ChevronDown')+'</summary>'+m.activity.map((a,j)=>'<div class="trace">'+I(j===2?'Terminal':'FileText')+esc(a)+'</div>').join('')+'</details>':'')+
    '<div class="prose">'+esc(m.text)+'</div>'+
    (m.code?'<div class="snippet"><div class="row">'+I('FileCode2')+'session.ts'+icon('code','Copy','Копировать код','end',i)+'</div><pre tabindex="0" aria-label="Код session.ts"><code>'+esc(m.code).replace(/const|return/g,s=>'<span class="key">'+s+'</span>')+'</code></pre></div>':'')+
    (m.report?'<h2>Готовность к релизу</h2>'+table([['Поручение','Агент','Статус'],['Миграции','Аналитик','Готово'],['Авторизация','Разработчик','Готово'],['Проверка входа','Тестировщик','Ждёт ответа']])+button('switch',I('ArrowUpRight')+'К вопросу тестировщика','secondary','qa'):'')+
    (m.schedule?table([['Время','План'],['09:30–10:00','Сверка с командой'],['10:15–11:30','Подготовка релиза'],['11:30–12:00','Ответы на письма']]):'')+
    (m.after?'<p>'+esc(m.after)+'</p>':'')+
    (m.patch?button('patch',I('GitPullRequest')+'Изменения в 2 файлах<span class="plus end">+5</span><span class="minus">−1</span>'+I('ChevronRight'),'change'):'')+
    (m.schedule||m.memory?proposal(m,i):'')+
    '<div class="row actions">'+icon('copy','Copy','Копировать ответ','',i)+(m.activity?icon('info','History','События разговора'):'')+'</div></article>';
}
function transcript(){

  $('#messages').innerHTML=curr.messages.length?curr.messages.map(message).join(''):
    '<div class="empty">'+I('Orbit')+'<h2>С чего начнём?</h2><p>Личный разговор с помощником</p><div class="row">'+button('prompt','Составить план','', 'Помоги составить план на день.')+button('prompt','Разобрать идею','','Помоги разобраться в идее. ')+'</div></div>';
  all('.activity').forEach((d,i)=>d.open=curr.open?.[i]??false);
}
function remember(){
  curr.scroll=scrollBox.scrollTop;curr.atEnd=nearBottom();curr.open=all('.activity').map(d=>d.open);
}
function nearBottom(){return scrollBox.scrollHeight-scrollBox.scrollTop-scrollBox.clientHeight<38}
function bottom(){scrollBox.scrollTop=scrollBox.scrollHeight;$('#down').hidden=true}
scrollBox.onscroll=()=>$('#down').hidden=nearBottom();
function visit(c){
  remember();closePicker();curr=c;c.unread=false;$('#toast').hidden=true;panel='';aside.hidden=true;
  if(!c.personal)folded=false;
  if(narrow())nav.hidden=true;
  field.value=c.draft;header();sidebar();transcript();controls();resize();
  if(c.atEnd)bottom();else scrollBox.scrollTop=c.scroll;
  $('#down').hidden=nearBottom();
  if(['auth','release','qa','friday','notes'].includes(c.id))history.replaceState(null,'','#'+c.id);else history.replaceState(null,'','#new');
}
function showPanel(type){
  panel=panel===type?'':type;aside.hidden=!panel;
  if(!panel)return;
  aside.innerHTML='<div class="row"><strong>'+(type==='patch'?'Изменения':'Сведения о разговоре')+'</strong>'+icon('dismiss','X','Закрыть панель','end')+'</div>'+
    (type==='patch'?'<p>atlas-web · release/2.4</p>'+diff.map(([file,lines])=>'<h3 class="file">'+file+'</h3><div class="patch">'+lines.map(l=>'<div class="'+(l.startsWith('+')?'plus':l.startsWith('-')?'minus':'')+'">'+esc(l)+'</div>').join('')+'</div>').join('')+'<p>Предпросмотр демо. Изменения не применяются к файлам.</p>':
    '<h2>'+esc(curr.agent)+'</h2>'+[['Пространство',curr.personal?'Личное':'atlas-web'],['Модель',curr.model],['Усилие',curr.effort],['Контекст · пример','32%'],['Источник','Демо']].map(([k,v])=>'<div class="tip">'+k+'<b>'+esc(v)+'</b></div>').join('')+'<h3>События</h3>'+
    (curr.messages.flatMap(m=>m.activity||[]).map(t=>'<p class="row">'+I('Check')+esc(t)+'</p>').join('')||'<p>Вызовов инструментов пока нет.</p>')+
    '<h3>Расходы</h3><p>Нет данных о стоимости. Модель не вызывалась.</p>');
  aside.scrollTop=0;aside.querySelector('button').focus();
}
function resize(){
  field.style.height='auto';field.style.height=field.scrollHeight+'px';
  curr.draft=field.value;
  const send=$('[data-act=send]');
  if(send)send.disabled=!field.value.trim()||curr.state!=='ready';
  if($('#limit'))$('#limit').textContent=field.value.length>30000?field.value.length+' / 32 000':'';
}
function controls(){
  const c=curr,busy=c.state==='busy';
  $('#bar').innerHTML=icon('add','Plus','Добавить контекст')+
    (!c.personal?icon('mention','AtSign','Упомянуть агента','shortcut'):'')+icon('skill','Slash','Навыки','shortcut')+
    '<span class="end"></span><small id="limit"></small>'+
    button('model',c.model+I('ChevronDown'))+button('effort',c.effort+I('ChevronDown'))+
    (busy?icon('stop','Square','Остановить демо','primary'):icon('send','ArrowUp','Отправить','primary'));
  $('#extras').innerHTML=c.extras.map((x,i)=>button('drop',I('FileText')+esc(x)+I('X'),'',i)).join('');
  $('#details').innerHTML=I(c.personal?'Orbit':'Bot')+'<span>'+c.agent+'</span><span class="keys">· Shift + Enter для переноса</span><span class="end"></span><small>Демо</small>'+button('info','<span class="ring"></span>32%');
  $('#state').innerHTML={
    ready:'',busy:'<div class="row"><i class="spin">'+I('LoaderCircle')+'</i>'+esc(c.progress||'Готовлю ответ…')+'</div>',
    failed:'<div class="row"><span class="warn">Служба отклонила сообщение</span>'+button('retry','Повторить')+button('edit','Изменить')+'</div>',
    unknown:'<div class="row"><span class="warn">Исход неизвестен. Проверьте историю перед продолжением.</span>'+button('reconcile','Проверить')+'</div>',
    budget:'<div class="row"><span class="warn">Недостаточно бюджета для следующего запроса.</span>'+button('budget','О бюджете')+'</div>',
    offline:'<div class="row"><span class="warn">Нет связи. Черновик останется в этой вкладке.</span>'+button('online','Восстановить связь')+'</div>'
  }[c.state];
  field.placeholder=busy?'Напишите следующее сообщение…':c.personal?'Спросите о чём угодно…':'Сообщение агенту «'+c.agent+'»…';
  field.readOnly=c.state==='failed';
  for(const b of all('#composer button:not([data-act=send])'))b.disabled=c.state==='failed';
  resize();
}
const menus={
  add:[['FileText','Файл из примера','files'],['Slash','Навык','skill'],['AtSign','Упомянуть агента','mention']],
  files:[['FileCode2','session.ts'],['FileCode2','session.test.ts'],['FileText','release.md']],
  mention:[['Orbit','Координатор'],['Braces','Разработчик'],['ShieldCheck','Тестировщик']],
  skill:[['BookOpen','Объяснить','Объясни простыми словами: '],['ListChecks','Составить план','Составь пошаговый план: '],['FileText','Сводка','Подведи итоги разговора. ']],
  model:[['Bot','GPT-5.4'],['Bot','GPT-5.4 mini'],['Bot','Claude Sonnet 5']],
  effort:[['Gauge','Низкий'],['Gauge','Средний'],['Gauge','Высокий']]
};
const menuTitles={add:'Контекст',files:'Примеры файлов',mention:'Агенты проекта',skill:'Навыки',model:'Модель · демо',effort:'Усилие · демо'};
let options=[];
function closePicker(){picker.hidden=true;menu='';token=null}
function choose(kind,typed=null){
  menu=kind;token=typed;cursor=0;
  picker.classList.toggle('right',['effort','model'].includes(kind));
  options=menus[kind].filter(([_,s,next])=>!(curr.personal&&next==='mention')&&(!typed||s.toLowerCase().includes(typed.query)));
  picker.innerHTML='<div class="caption">'+menuTitles[kind]+'</div>'+options.map(([symbol,s],i)=>
    button('option',I(symbol)+esc(s)+(curr[kind]===s?'<i class="end">'+I('Check')+'</i>':''),i===0?'focus':'',i)).join('')+
    (options.length?'':'<div class="caption">Нет совпадений</div>');
  picker.hidden=false;
}
function option(i){
  if(!options[i])return;
  const [,s,value]=options[i];
  if(menu==='add'){choose(value);return}
  if(menu==='files'){if(!curr.extras.includes(s))curr.extras.push(s)}
  else if(menu==='model'||menu==='effort')curr[menu]=s;
  else{
    const text=menu==='mention'?'@'+s+' ':value;
    if(curr.draft.length+text.length>32000)return toast('Максимум 32 000 символов');
    field.setRangeText(text,token?.start??field.selectionStart,token?.end??field.selectionEnd,'end');
  }
  closePicker();controls();sidebar();field.focus();
}
field.oninput=()=>{
  const hadDraft=!!curr.draft;resize();if(hadDraft!==!!curr.draft)sidebar();
  const end=field.selectionStart,m=field.value.slice(0,end).match(/(?:^|\s)([@/])([^\s@/]*)$/u);
  if(m&&!(curr.personal&&m[1]==='@'))choose(m[1]==='@'?'mention':'skill',{start:end-m[2].length-1,end,query:m[2].toLowerCase()});
  else closePicker();
};
function pickerKey(e){
  if(!menu||e.isComposing)return false;
  if(e.target.closest('#picker')&&e.target.matches('button'))cursor=all('#picker button').indexOf(e.target);
  if(e.key==='Escape'){e.preventDefault();e.stopPropagation();closePicker();field.focus();return true}
  if(!options.length){
    if(e.key==='Enter'){e.preventDefault();closePicker();return true}
    return false;
  }
  if(e.key==='Enter'||(e.key==='Tab'&&token)){e.preventDefault();option(cursor);return true}
  if(['ArrowDown','ArrowUp'].includes(e.key)){
    e.preventDefault();cursor=(cursor+(e.key==='ArrowDown'?1:-1)+options.length)%options.length;
    all('#picker button').forEach((b,i)=>b.classList.toggle('focus',cursor===i));
    if(e.target.closest('#picker'))$('#picker .focus').focus();
    $('#picker .focus').scrollIntoView({block:'nearest'});return true;
  }
  return false;
}
field.onkeydown=e=>{
  if(pickerKey(e))return;
  if(e.key==='Enter'&&!menu&&!e.shiftKey&&!e.isComposing){e.preventDefault();if(!e.repeat)send()}
};
picker.onkeydown=e=>{if(e.key!=='Enter')pickerKey(e)};
$('#composer').onsubmit=e=>{e.preventDefault();send()};
function send(retry=false){
  const c=curr;
  $('#toast').hidden=true;
  if(retry?c.state!=='failed':c.state!=='ready')return;
  const text=c.draft.trim();
  if(!text)return;
  closePicker();remember();
  if(!retry)c.command={text,id:crypto.randomUUID()};
  if(c.failNext){
    c.failNext=false;c.state='failed';controls();sidebar();return;
  }
  if(!c.messages.length)c.title=text.slice(0,55);
  const files=c.extras.length?'\n\n'+c.extras.join(' · '):'';
  c.messages.push(user(c.command.text+files));
  c.draft='';field.value='';c.extras=[];c.state='busy';c.progress='Читаю сообщение…';
  header();sidebar();transcript();controls();bottom();field.focus();
  c.timer=setTimeout(()=>{
    c.progress='Готовлю ответ…';
    if(c===curr)controls();
    c.timer=setTimeout(()=>{
      c.state='ready';c.command=null;
      c.messages.push(response('Демонстрационный ответ. Сообщение осталось в этой вкладке. Запрос к модели не отправлялся.'));
      if(c===curr){
        remember();transcript();controls();
        if(c.atEnd)bottom();else $('#down').hidden=false;
      }else c.unread=true;
      sidebar();
    },2800);
  },1400);
}
function stop(){
  clearTimeout(curr.timer);curr.state='ready';curr.command=null;remember();
  curr.messages.push(response('Ответ остановлен в демо.'));transcript();controls();sidebar();if(curr.atEnd)bottom();
}
function create(){
  const c=make(crypto.randomUUID(),'Новый разговор','Помощник',[],true);
  const pos=chats.findIndex(t=>t.personal);chats.splice(pos<0?chats.length:pos,0,c);visit(c);field.focus();
}
function popup(title,body){
  modal.innerHTML='<div class="row"><h2 id="dialogTitle">'+esc(title)+'</h2>'+icon('dismiss','X','Закрыть','end')+'</div>'+body;
  if(!modal.open)modal.showModal();
}
function search(){
  popup('Разговоры','<input type="search" aria-label="Поиск по названию или агенту" placeholder="Название или агент" autofocus><div class="choices"></div>');
  const input=$('dialog input');
  input.oninput=()=>{
    $('.choices').innerHTML=chats.filter(c=>(c.title+' '+c.agent).toLowerCase().includes(input.value.toLowerCase().trim())).map(c=>
      button('switch',I('MessageSquare')+'<span class="cut">'+esc(c.title)+'</span><small class="end">'+(c.personal?'Личное':c.agent)+'</small>','choice',c.id)).join('')||'<p>Ничего не найдено</p>';
  };
  input.oninput();input.onkeydown=e=>{if(e.key==='Enter'){e.preventDefault();$('.choice')?.click()}};
}
function demo(){
  popup('Сценарии демо','<p>Проверка состояний текущего чата. Данные вымышлены. Модель, настройки, файлы и подтверждения работают только в этой вкладке.</p>'+
    (curr.state==='busy'?'<p>Дождитесь ответа или остановите его, чтобы изменить сценарий.</p>':
    [['normal','Check','Обычная отправка'],['failure','RotateCcw','Ошибка следующей отправки'],['unknown','CircleHelp','Исход неизвестен'],['budget','Gauge','Лимит бюджета'],['offline','CircleAlert','Нет связи']].map(([key,sym,title])=>button('scenario',I(sym)+title,'choice',key)).join(''))+
    '<p>Другие примеры</p>'+button('switch',I('CalendarDays')+'Черновик события','choice','friday')+button('switch',I('Brain')+'Предложение памяти','choice','notes'));
}
function resetState(){
  curr.state='ready';curr.failNext=false;curr.command=null;controls();sidebar();field.focus();
}
function dismiss(){panel='';aside.hidden=true;field.focus()}
document.addEventListener('pointerdown',e=>{
  if(menu&&!picker.contains(e.target)&&!e.target.closest('#bar'))closePicker();
  if(narrow()&&!nav.hidden&&e.target.closest('main')){nav.hidden=true;header()}
});
document.onkeydown=e=>{
  if(modal.open)return;
  if((e.metaKey||e.ctrlKey)&&e.code==='KeyK'){e.preventDefault();closePicker();search()}
  if(e.key==='Escape'){
    if(menu)closePicker();
    else if(panel)dismiss();
    else if(narrow()){nav.hidden=true;header()}
  }
};
document.onclick=async e=>{
  const b=e.target.closest('button[data-act]');if(!b)return;
  const {act,value}=b.dataset;
  if(b.closest('dialog'))modal.close();
  if(Object.hasOwn(menus,act)){if(menu===act)closePicker();else{choose(act);field.focus()}return}
  if(act==='option'){option(+value);return}
  closePicker();
  switch(act){
    case 'side':nav.hidden=!nav.hidden;header();break;
    case 'fold':folded=!folded;sidebar();break;
    case 'down':bottom();break;
    case 'new':create();break;
    case 'switch':visit(chats.find(c=>c.id===value));break;
    case 'search':search();break;
    case 'patch':case 'info':showPanel(act);break;
    case 'dismiss':if(!b.closest('dialog'))dismiss();break;
    case 'prompt':field.value=value;field.oninput();field.focus();break;
    case 'drop':curr.extras.splice(+value,1);controls();sidebar();break;
    case 'send':send();break;
    case 'stop':stop();break;
    case 'retry':send(true);break;
    case 'edit':case 'online':resetState();break;
    case 'confirm':case 'skip':{
      const m=curr.messages[+value];remember();
      m.decision=act==='skip'?'Пропущено':m.memory?'Демо · Предложение принято':'Демо · Событие подтверждено';
      transcript();if(curr.atEnd)bottom();toast('Демо · Внешние данные не изменились');break;
    }
    case 'copy':case 'code':{
      const m=curr.messages[+value];
      const text=act==='code'?m.code: [...b.closest('article').querySelectorAll('.prose,pre,p,table')].map(n=>n.innerText).join('\n\n');
      try{await navigator.clipboard.writeText(text);toast('Скопировано')}
      catch{popup('Скопируйте текст','<textarea rows="7" readonly>'+esc(text)+'</textarea>');$('dialog textarea').select()}
      break;
    }
    case 'options':popup('Разговор',button('demo',I('SlidersHorizontal')+'Сценарии демо','choice')+button('info',I('History')+'Сведения и события','choice')+
      (curr.personal?button('delete',I('Trash2')+'Удалить разговор…','choice danger'):'')+
      '<p>Здесь можно безопасно проверить интерфейс. Отправка, работа с файлами, памятью и календарём имитируются.</p>');break;
    case 'delete':popup('Удалить разговор из демо?','<p>История и черновик «'+esc(curr.title)+'» исчезнут до перезагрузки страницы.</p><div class="row">'+button('dismiss','Отмена')+button('remove','Удалить','danger end')+'</div>');break;
    case 'remove':clearTimeout(curr.timer);chats.splice(chats.indexOf(curr),1);
      if(chats.some(c=>c.personal))visit(chats.find(c=>c.personal));else create();
      break;
    case 'demo':demo();break;
    case 'scenario':
      resetState();
      if(value==='failure'){curr.failNext=true;toast('Демо · Следующая отправка завершится ошибкой')}
      else if(value!=='normal')curr.state=value;
      controls();sidebar();break;
    case 'reconcile':popup('Проверка результата','<p>Операция могла завершиться без подтверждения. Проверьте историю. Повторно текст отправлен не будет.</p>'+button('resume','Историю проверил, продолжить','primary'));break;
    case 'budget':popup('Бюджет исчерпан','<p>В приложении проверьте '+(curr.personal?'бюджет личного пространства':'бюджет проекта и текущего запуска')+'. В демо можно продолжить без изменения лимитов.</p>'+button('resume','Продолжить в демо','primary'));break;
    case 'resume':resetState();break;
  }
};
matchMedia('(max-width:790px)').onchange=e=>{nav.hidden=e.matches;header()};
if(curr.personal)folded=true;
header();sidebar();transcript();controls();bottom();
