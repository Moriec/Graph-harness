// Standalone design study. No IPC, backend or persisted user data.
const $ = selector => document.querySelector(selector);
const on = (id, listener) => $(id).onclick = listener;
document.querySelectorAll('[data-icon]').forEach(i => i.innerHTML = icons[i.dataset.icon]);
const study = window.graphStudy;
const agents = study?.agents ?? [
  ['Координатор','Orbit','busy','Подготовка релиза 2.4','Собирает результаты команды и готовит план выпуска.'],
  ['Аналитик','FileSearch','done','Проверка миграций','Проверил обратную совместимость и подготовил отчёт.'],
  ['Разработчик','Braces','wait','Обновление авторизации','Сохранить текущие сессии пользователей после обновления или попросить всех войти заново?'],
  ['Тестировщик','FlaskConical','busy','Проверка входа','Проверяет восстановление доступа и повторную отправку письма.'],
  ['Ревьюер','ClipboardCheck','idle','Итоговая проверка','Ждёт изменений авторизации и результатов тестирования.']
];
const status = {
  busy:['В работе','Clock'], wait:['Ждёт ответа','CircleHelp'],
  idle:['В очереди','CircleDashed'], done:['Готово','CircleCheck']
};
const labels = { question:'Переписка', task:'Постановка задач', handoff:'Передача поручений' };
const initial = study?.initial ?? {
  points:[[0,210],[315,0],[315,210],[315,420],[630,210]],
  links:[[0,1,'task'],[0,2,'task'],[2,0],[0,3,'task'],[1,4],[2,4,'handoff'],[4,2],[3,4]]
    .map(([from,to,extra]) => ({from,to,rights:extra?['question',extra]:['question']}))
};
const historyStack = [];
let graph = structuredClone(initial);
let selected = study?.start ?? 2, edge = null, filter = 'all', connecting = false;
let target = 3, extra = '', timer, drag;
let camera = {x:0,y:0,k:1,auto:true};
const map = $('#map'), panel = $('aside'), scene = $('#scene');
const nameOf = id => agents[id][0];
const pairId = (a,b) => [a,b].sort((x,y)=>x-y).join('-');
const pairLinks = id => graph.links.filter(l => pairId(l.from,l.to) === id);
const adjacent = id => [...new Set(graph.links.flatMap(l =>
  l.from === id ? [l.to] : l.to === id ? [l.from] : []))];
const allIds = agents.map((_,i)=>i);
function visible() {
  if (filter === 'near') return [selected,...adjacent(selected)];
  return allIds.filter(i => filter === 'all' || agents[i][2] === filter);
}
function notify(text) {
  clearTimeout(timer);
  $('#hint').textContent = text;
  timer = setTimeout(()=> $('#hint').textContent = '',2600);
}
function transform() {
  const {x,y,k} = camera;
  if (study) scene.classList.toggle('compact', k < .82);
  scene.style.transform = 'translate('+x+'px,'+y+'px) scale('+k+')';
  $('#zoom').textContent = Math.round(k*100)+'%';
  $('#viewport').style.backgroundPosition = x+'px '+y+'px';
}
function fit() {
  const points = visible().map(i => graph.points[i]);
  const xs = points.map(p=>p[0]), ys = points.map(p=>p[1]);
  const left = Math.min(...xs), top = Math.min(...ys);
  const w = Math.max(...xs)+210-left, h = Math.max(...ys)+80-top;
  const k = Math.max(.25,Math.min((map.clientWidth-88)/w,(map.clientHeight-204)/h,1.25));
  camera = {x:(map.clientWidth-w*k)/2-left*k,y:(map.clientHeight-h*k)/2-top*k,k,auto:true};
  transform();
}
function zoom(k,x=map.clientWidth/2,y=map.clientHeight/2) {
  k = Math.min(2.4,Math.max(.25,k));
  camera = {x:x-(x-camera.x)*k/camera.k,y:y-(y-camera.y)*k/camera.k,k,auto:false};
  transform();
}
function mark(id) {
  const [text,icon] = status[agents[id][2]];
  return '<span class="status" data-state="'+agents[id][2]+'">'+icons[icon]+text+'</span>';
}
function wires() {
  const ids = visible();
  const shown = [...new Set(graph.links.filter(l => ids.includes(l.from)&&ids.includes(l.to))
    .map(l=>pairId(l.from,l.to)))];
  $('#count').textContent = 'Агенты '+ids.length+' / '+agents.length+'   ·   Связи '+shown.length;
  const markers = ['normal','hot'].map(k =>
    '<marker id="'+k+'" orient="auto-start-reverse" markerWidth="6" markerHeight="6" refX="9" refY="5" viewBox="0 0 10 10"><path d="M0 0L10 5 0 10Z" fill="var(--'+(k==='hot'?'focus':'edge')+')"/></marker>').join('');
  $('#edges').innerHTML = '<defs>'+markers+'</defs>'+shown.map(id=>{
    const links = pairLinks(id), {from,to} = links[0];
    const hot = edge ? id===edge : [from,to].includes(selected);
    let [x,y]=graph.points[from], [u,v]=graph.points[to];
    x+=105; y+=40; u+=105; v+=40;
    const dx=u-x, dy=v-y;
    let path;
    if (study) path = study.route(x,y,u,v);
    else if (Math.abs(dx)>224) {
      const sign=Math.sign(dx), bend=sign*Math.max(38,(Math.abs(dx)-210)*.45);
      const offset = Math.abs(dx)>480 && Math.abs(dy)<80 ? -125 : 0;
      x+=sign*108; u-=sign*108;
      y+=Math.sign(dy)*18; v-=Math.sign(dy)*18;
      path='M'+x+' '+y+' C'+(x+bend)+' '+(y+offset)+' '+(u-bend)+' '+(v+offset)+' '+u+' '+v;
    } else {
      const sign=Math.sign(dy)||1, bend=sign*Math.max(40,(Math.abs(dy)-80)*.4);
      y+=sign*43;v-=sign*43;
      const offset=Math.abs(dy)>280?160:0;
      path='M'+x+' '+y+' C'+(x+offset)+' '+(y+bend)+' '+(u+offset)+' '+(v-bend)+' '+u+' '+v;
    }
    const arrow='url(#'+(hot?'hot':'normal')+')';
    return '<path class="hit" data-edge="'+id+'" d="'+path+'"><title>'+nameOf(from)+(links.length>1?' ↔ ':' → ')+nameOf(to)+'</title></path>'+
      '<path pointer-events="none" class="edge '+(hot?'hot':'')+'" d="'+path+'" marker-end="'+arrow+'" marker-start="'+(links.length>1?arrow:'none')+'"/>';
  }).join('');
}
function draw() {
  $('#nodes').innerHTML = visible().map(i=>{
    const [x,y]=graph.points[i];
    return '<button class="node" data-id="'+i+'" style="left:'+x+'px;top:'+y+'px" aria-pressed="'+(i===selected&&!edge)+'">'+
      '<span class="badge">'+icons[agents[i][1]]+'</span><span><b>'+nameOf(i)+'</b>'+mark(i)+'</span></button>';
  }).join('');
  wires();
  $('#undo').disabled = historyStack.length===0;
  document.querySelectorAll('[data-filter]').forEach(b=>b.setAttribute('aria-pressed',b.dataset.filter===filter));
  $('#toggle').setAttribute('aria-pressed',!panel.hidden);
  $('#connect').setAttribute('aria-pressed',connecting);
  if (!panel.hidden) inspect();
  if (camera.auto) fit();
}
function selectAgent(i) {
  if (connecting) {
    if (i===selected) return notify('Выберите другого агента');
    target=i;inspect();return;
  }
  selected=i;edge=null;panel.hidden=false;draw();
}
function selectEdge(id) {
  if (connecting) return;
  if (!pairLinks(id).some(l => visible().includes(l.from)&&visible().includes(l.to))) {
    filter='all';camera.auto=true;
  }
  edge=id;panel.hidden=false;draw();
}
function setFilter(next) {
  filter=next;connecting=false;edge=null;
  if (!visible().includes(selected)) selected=visible()[0];
  camera.auto=true;draw();
}
function closePanel() {
  connecting=false;edge=null;panel.hidden=true;draw();
  $('#toggle').focus();
}
function head(title,icon,sub='') {
  return '<div class="row"><span class="badge">'+icons[icon]+'</span><div><h1>'+title+'</h1>'+sub+'</div>'+
    '<button data-close aria-label="Закрыть инспектор">'+icons.X+'</button></div>';
}
function inspect() {
  if (connecting) return linkForm();
  if (edge) {
    const links = pairLinks(edge);
    panel.innerHTML=head('Связь агентов','Link2','<small>'+(links.length===2?'Два направления':'Одно направление')+'</small>')+
      links.map(l=>'<section><div class="row">'+icons.ArrowRight+'<b>'+nameOf(l.from)+' → '+nameOf(l.to)+'</b></div>'+
        l.rights.map(r=>'<p class="row">'+icons.Check+labels[r]+'</p>').join('')+
        '<button class="more" data-agent="'+l.from+'">К агенту «'+nameOf(l.from)+'» '+icons.ArrowUpRight+'</button></section>').join('')+
      '<section><small>Стрелка показывает разрешённое направление. Она не означает, что агент сейчас передаёт сообщение.</small></section>';
    return;
  }
  const a=agents[selected], neighbors=adjacent(selected);
  panel.innerHTML=head(a[0],a[1],mark(selected))+
    '<section><small>Поручение</small><h2>'+a[3]+'</h2>'+
    (a[2]==='wait'?'<div class="notice row">'+icons.CircleHelp+'Вопрос владельцу</div>':'')+
    '<p>'+a[4]+'</p>'+(study?study.action():'<button class="primary" data-chat>Открыть разговор '+icons.ArrowUpRight+'</button>')+'</section>'+
    '<section><small>Связи · '+neighbors.length+'</small>'+neighbors.map(j=>{
      const id=pairId(selected,j), ls=pairLinks(id);
      const arrow=ls.length>1?'ArrowLeftRight':ls[0].from===selected?'ArrowRight':'ArrowLeft';
      return '<button class="line" data-edge="'+id+'">'+icons[arrow]+'<span>'+nameOf(j)+'<small>'+
        (ls.length>1?'Взаимная':ls[0].from===selected?'Исходящая':'Входящая')+'</small></span>'+icons.ChevronRight+'</button>';
    }).join('')+'</section><section><small>Навигация</small><p>Выберите линию или строку связи, чтобы увидеть права в каждом направлении.</p></section>';
}
function beginLink() {
  if(connecting){connecting=false;draw();return;}
  edge=null;filter='all';camera.auto=true;connecting=true;panel.hidden=false;
  target=allIds.find(i=>i!==selected&&!adjacent(selected).includes(i))??(selected+1)%agents.length;
  extra='';draw();$('#target').focus();
}
function changes() {
  const next=structuredClone(graph);
  const added=[];
  for(const [from,to] of [[selected,target],[target,selected]]) {
    let l=next.links.find(v=>v.from===from&&v.to===to);
    if (!l) {l={from,to,rights:[]};next.links.push(l);}
    for(const right of (extra&&from===selected?['question',extra]:['question'])) {
      if(l.rights.includes(right))continue;
      l.rights.push(right);
      added.push('<p>'+nameOf(from)+' → '+nameOf(to)+'<br>'+labels[right]+'</p>');
    }
  }
  return {next,added};
}
function linkForm() {
  const {added}=changes();
  panel.innerHTML=head('Новая связь','Link2')+
    '<section><small>От кого</small><h2>'+nameOf(selected)+'</h2>'+
    '<label>С кем связать<select id="target">'+allIds.filter(i=>i!==selected).map(i=>'<option value="'+i+'" '+(target===i?'selected':'')+'>'+nameOf(i)+'</option>').join('')+'</select></label>'+
    '<label>Дополнительно для «'+nameOf(selected)+'»<select id="extra">'+
    [['','Только переписка'],['task','Ставить задачи'],['handoff','Передавать поручения']].map(([v,t])=>'<option value="'+v+'" '+(v===extra?'selected':'')+'>'+t+'</option>').join('')+
    '</select></label><small>Переписка разрешается в обе стороны. Существующие права сохранятся.</small></section>'+
    '<section><h2>Что добавится</h2>'+(added.join('')||'<p>Все выбранные права уже есть.</p>')+
    '<button class="primary" id="save" '+(added.length?'':'disabled')+'>Создать связь</button><button id="cancel">Отмена</button></section>';
  $('#target').onchange=e=>{target=+e.target.value;linkForm();$('#target').focus()};
  $('#extra').onchange=e=>{extra=e.target.value;linkForm();$('#extra').focus()};
  on('#cancel',beginLink);
  on('#save',()=>{
    historyStack.push(graph);graph=changes().next;
    connecting=false;selectEdge(pairId(selected,target));notify('Связь добавлена в демо');
  });
}
function undo() {
  if (!historyStack.length)return;
  graph=historyStack.pop();edge=null;connecting=false;draw();notify('Изменение отменено');
}
function move(id,x,y,commit=true) {
  const previous=graph.points[id];
  const overlaps=graph.points.some(([u,v],j)=>id!==j&&Math.abs(u-x)<222&&Math.abs(v-y)<92);
  if (commit&&overlaps){notify('Здесь уже есть агент');return false;}
  if (commit)historyStack.push(structuredClone(graph));
  graph.points[id]=[x,y];
  const node=$('[data-id="'+id+'"]');
  node.style.left=x+'px';node.style.top=y+'px';wires();
  return previous;
}
let moved=false;
const viewport=$('#viewport');
viewport.onpointerdown=e=>{
  moved=false;
  if(e.button!==0||e.target.closest('[data-edge]'))return;
  const node=e.target.closest('.node');
  const id=node?+node.dataset.id:null;
  drag={id,x:e.clientX,y:e.clientY,origin:node?graph.points[id]:[camera.x,camera.y]};
};
viewport.onpointermove=e=>{
  if(!drag)return;
  const {id,x,y,origin}=drag, dx=e.clientX-x,dy=e.clientY-y;
  if(!moved&&Math.hypot(dx,dy)<5)return;
  if(!moved)viewport.setPointerCapture(e.pointerId);
  moved=true;camera.auto=false;
  if(id===null){camera.x=origin[0]+dx;camera.y=origin[1]+dy;transform();}
  else move(id,origin[0]+dx/camera.k,origin[1]+dy/camera.k,false);
};
function finishDrag(cancel=false) {
  if(drag&&moved&&drag.id!==null) {
    const {id,origin}=drag, [x,y]=graph.points[id];
    move(id,...origin,false);
    if(!cancel)move(id,Math.round(x/8)*8,Math.round(y/8)*8);
  }
  drag=null;
}
window.addEventListener('pointerup',()=>finishDrag());
window.addEventListener('pointercancel',()=>finishDrag(true));
viewport.onwheel=e=>{
  e.preventDefault();const rect=map.getBoundingClientRect();
  zoom(camera.k*Math.exp(-e.deltaY*.001),e.clientX-rect.left,e.clientY-rect.top);
};
viewport.onclick=e=>{
  if(moved&&e.detail)return;
  const n=e.target.closest('.node'), l=e.target.closest('[data-edge]');
  if(n){
    selectAgent(+n.dataset.id);
    if(!e.detail)$('[data-id="'+n.dataset.id+'"]')?.focus({preventScroll:true});
  }else if(l) selectEdge(l.dataset.edge);
};
panel.onclick=e=>{
  const b=e.target.closest('button');
  if(!b)return;
  if('close' in b.dataset)closePanel();
  if('agent' in b.dataset)selectAgent(+b.dataset.agent);
  if('edge' in b.dataset)selectEdge(b.dataset.edge);
  if('focus' in b.dataset)setFilter(filter==='near'?'all':'near');
  if('chat' in b.dataset)window.open('workspace.html#chat-'+selected,'_blank','noopener');
};
on('#filters',e=>{if(e.target.dataset.filter)setFilter(e.target.dataset.filter)});
on('#connect',beginLink);
on('#plus',()=>zoom(camera.k*1.2));
on('#minus',()=>zoom(camera.k/1.2));
on('#zoom',()=>zoom(1));
on('#fit',fit);
on('#undo',undo);
on('#toggle',()=>{if(panel.hidden){panel.hidden=false;draw()}else closePanel()});
on('#reset',()=>{
  graph=structuredClone(initial);selected=study?.start ?? 2;panel.hidden=Boolean(study);
  historyStack.length=0;setFilter('all');notify('Исходный пример восстановлен');
});
document.onkeydown=e=>{
  if(e.target.matches('select,input')||document.querySelector('dialog[open]'))return;
  if(e.key==='Escape'){
    if(drag)finishDrag(true);
    else if(connecting)beginLink();
    else if(edge){edge=null;draw()}
    else closePanel();
  }
  if((e.ctrlKey||e.metaKey)&&e.code==='KeyZ'){e.preventDefault();undo();}
  if(e.code==='KeyF'&&!e.ctrlKey&&!e.metaKey)fit();
  const id=e.target.dataset.id;
  const offset={ArrowLeft:[-1,0],ArrowRight:[1,0],ArrowUp:[0,-1],ArrowDown:[0,1]}[e.key];
  if(id!==undefined&&offset) {
    e.preventDefault();const step=e.shiftKey?32:8, [x,y]=graph.points[+id];
    move(+id,x+step*offset[0],y+step*offset[1]);
  }
};
new ResizeObserver(()=>{if(camera.auto)fit()}).observe(map);
draw();
