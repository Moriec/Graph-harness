// Local design study. Each sample has an independent graph and undo stack.
const $ = s=>document.querySelector(s);
const html = s=>String(s).replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;');
const clone = structuredClone;
const map=$('#map'), view=$('#viewport'), scene=$('#scene'), panel=$('aside'), modal=$('dialog'), menu=$('#menu');
document.querySelectorAll('[data-icon]').forEach(i=>i.innerHTML=icons[i.dataset.icon]);
const states={busy:['В работе','Clock'],done:['Готово','CircleCheck'],wait:['Ждёт ответа','CircleHelp'],idle:['В очереди','CircleDashed']};
const roles=['Метрики','Навигация','Кэш','API','Журнал','Платежи','Поиск','Переводы','Почта','Профили','Хранилище','Доступ','Сценарии','Отчёты','Сборка','Сеть','Вёрстка','Документы','События','Проверка UI','Логи','Нагрузка','Сессии','Локализация','Зависимости','Архив','Контракты','Очереди','Экспорт','Синхронизация','Диагностика','Модерация','Импорт','Поддержка','Выпуск'];
const order=[4,1,7,9,12,5,2,0,10,13,6,3,8,11,14];
function sample(n) {
  const nodes=release15.agents.map(([name,icon,state,task,note],id)=>{
    const [x,y]=release15.initial.points[id];
    return {id,name,icon,state,task,note,x,y};
  });
  const links=clone(release15.initial.links);
  const cols=n===50?7:5;
  const cells=new Map(order.map((id,i)=>[Math.floor(i/5)*cols+i%5,id]));
  let cell=0;
  for(let id=15;id<n;id++){
    while(cells.has(cell))cell++;
    const col=cell%cols,row=Math.floor(cell/cols);
    cells.set(cell,id);
    nodes.push({id,name:roles[id-15],icon:['Layers','Braces','Search','ClipboardCheck','Settings2','FileSearch','ClipboardCheck'][col],
      state:['busy','done','busy','idle','done','wait','busy'][(id+row*2)%7],
      task:'Релиз 2.4 · '+roles[id-15],note:'Дополнительный агент для проверки плотности карты.',
      x:col*288+Math.round(20*Math.sin(id*5)),y:row*208+Math.round(15*Math.cos(id*3))+24});
    if(row>0)links.push({from:cells.get(cell-cols),to:id,rights:['question','task']});
    if(col>0)links.push({from:cells.get(cell-1),to:id,rights:['question']});
  }
  return {nodes,links,entry:0};
}
const demos=new Map();
let size,graph,stack,selected,filter,preview,drag,signal,timeout,index=0;
let cam={x:0,y:0,k:1,auto:true};
const byId=id=>graph.nodes.find(n=>n.id===id);
const touches=(l,id)=>l.from===id||l.to===id;
const neighbor=(l,id)=>l.from===id?l.to:l.from;
const peers=id=>[...new Set(graph.links.filter(l=>touches(l,id)).map(l=>neighbor(l,id)))];
function visible(){
  const local=new Set([selected,...peers(selected)]);
  return graph.nodes.filter(n=>filter==='all'||(filter==='near'?local.has(n.id):n.state===filter));
}
function pairs(nodes){
  const ids=new Set(nodes.map(n=>n.id)), result=new Map();
  graph.links.forEach(l=>{
    if(!ids.has(l.from)||!ids.has(l.to))return;
    const key=[l.from,l.to].sort((a,b)=>a-b).join('-');
    if(!result.has(key))result.set(key,[]);
    result.get(key).push(l);
  });
  return result;
}
function notice(text,delay=2400){
  clearTimeout(timeout);$('#hint').textContent=text;
  timeout=setTimeout(()=>$('#hint').textContent='',delay);
}
function chooseSize(n,reset=false){
  if(graph)demos.set(size,{graph,stack});
  size=n;
  ({graph,stack}=!reset&&demos.get(n)||{graph:sample(n),stack:[]});
  selected=graph.entry;filter='all';preview=null;panel.hidden=true;cam.auto=true;
  notice('');render();
}
function edit(fn){
  stack.push(clone(graph));
  if(stack.length>60)stack.shift();
  fn();render();
}
function undo(){
  if(!stack.length)return;
  graph=stack.pop();filter='all';cam.auto=true;
  if(!byId(selected))selected=graph.entry;
  if(!graph.nodes.length)panel.hidden=true;
  render();notice('Изменение отменено');
}
function place(n){return preview?.get(n.id)||n}
function transform(){
  scene.style.transform='translate('+cam.x+'px,'+cam.y+'px) scale('+cam.k+')';
  view.style.backgroundPosition=cam.x+'px '+cam.y+'px';
  $('#zoom').textContent=Math.round(cam.k*100)+'%';
}
function fit(){
  const nodes=visible().map(place);
  if(!nodes.length)return;
  const xs=nodes.map(n=>n.x),ys=nodes.map(n=>n.y);
  const x=Math.min(...xs),y=Math.min(...ys);
  const w=Math.max(...xs)+210-x,h=Math.max(...ys)+80-y;
  const k=Math.max(.12,Math.min(1.25,(map.clientWidth-80)/w,(map.clientHeight-(innerWidth<700?285:192))/h));
  cam={x:(map.clientWidth-w*k)/2-x*k,y:(map.clientHeight-h*k)/2-y*k,k,auto:true};transform();
}
function zoom(k,x=map.clientWidth/2,y=map.clientHeight/2){
  k=Math.max(.12,Math.min(k,2.4));
  cam={x:x-(x-cam.x)*k/cam.k,y:y-(y-cam.y)*k/cam.k,k,auto:false};transform();
}
function center(id){
  const n=byId(id);if(!n)return;
  const k=Math.max(cam.k,1);
  cam={x:map.clientWidth/2-(n.x+105)*k,y:map.clientHeight/2-(n.y+40)*k,k,auto:false};transform();
}
// Stable spatial sorting. Rank by row first, then by column. Never change link directions.
function arrange(){
  const list=[...graph.nodes].sort((a,b)=>a.y-b.y||a.x-b.x);
  const columns=Math.min(size===50?7:5,Math.ceil(Math.sqrt(list.length*1.6)));
  const points=new Map();
  for(let i=0;i<list.length;i+=columns){
    list.slice(i,i+columns).sort((a,b)=>a.x-b.x).forEach((n,j)=>{
      points.set(n.id,{x:j*288,y:i/columns*(size===15?186:137)});
    });
  }
  return points;
}
let before;
function previewLayout(){
  before={cam:{...cam},filter,open:!panel.hidden};
  filter='all';panel.hidden=true;preview=arrange();cam.auto=true;render();
}
function finishLayout(save){
  const positions=preview;preview=null;
  filter=before.filter;panel.hidden=!before.open;cam=before.cam;
  if(save){
    cam.auto=true;
    edit(()=>graph.nodes.forEach(n=>Object.assign(n,positions.get(n.id))));
    notice('Раскладка применена · Ctrl Z для отмены');
  }else render();
}
function curve(a,b){
  let x=a.x+105,y=a.y+40,u=b.x+105,v=b.y+40;
  const dx=u-x,dy=v-y;
  if(Math.abs(dx)>224){
    const sign=Math.sign(dx), bend=sign*Math.max(30,(Math.abs(dx)-210)*.44);
    const port=Math.sign(dy)*Math.min(23,Math.abs(dy)*.11);
    x+=sign*108;u-=sign*108;y+=port;v-=port;
    if(Math.abs(dx)>480&&Math.abs(dy)<80){
      const offset=sign*68;
      return 'M'+x+' '+y+' q'+sign*28+' 0 '+sign*28+' '+offset+' L'+(u-sign*28)+' '+(v+offset)+' Q'+(u-sign*28)+' '+v+' '+u+' '+v;
    }
    return 'M'+x+' '+y+' C'+(x+bend)+' '+y+' '+(u-bend)+' '+v+' '+u+' '+v;
  }
  const sign=Math.sign(dy)||1,bend=sign*Math.max(35,(Math.abs(dy)-80)*.4);
  y+=sign*43;v-=sign*43;
  return 'M'+x+' '+y+' C'+x+' '+(y+bend)+' '+u+' '+(v-bend)+' '+u+' '+v;
}
const markers=['normal','hot'].map(k=>'<marker id="'+k+'" orient="auto-start-reverse" markerWidth="6" markerHeight="6" refX="9" refY="5" viewBox="0 0 10 10"><path d="M0 0L10 5 0 10Z" fill="var(--'+(k==='hot'?'focus':'edge')+')"/></marker>').join('');
function wires(){
  stopSignal();
  const nodes=visible(),lines=pairs(nodes);
  $('#count').textContent='Агенты '+nodes.length+' / '+graph.nodes.length+'   ·   Связи '+lines.size;
  $('#play').disabled=!lines.size;
  $('#edges').innerHTML='<defs>'+markers+'</defs>'+[...lines].map(([key,links])=>{
    const l=links[0],hot=touches(l,selected);
    const d=curve(place(byId(l.from)),place(byId(l.to))),arrow='url(#'+(hot?'hot':'normal')+')';
    return '<path class="hit" data-edge="'+key+'" d="'+d+'"/><path class="edge '+(hot?'hot':'')+'" pointer-events="none" d="'+d+'" marker-end="'+arrow+'" marker-start="'+(links.length>1?arrow:'none')+'"/>';
  }).join('');
}
function stopSignal(){
  if(signal)cancelAnimationFrame(signal);
  signal=0;$('#packet')?.remove();$('.received')?.classList.remove('received');
}
function transmit(link){
  stopSignal();
  const sets=[...pairs(visible()).values()].flat();
  const choices=sets.filter(l=>l.from===selected);
  const pool=choices.length?choices:sets;
  const l=link||pool[index++%pool.length];
  if(!l)return;
  const a=byId(l.from),b=byId(l.to);
  const d=curve(a,b);
  const duration=parseFloat(getComputedStyle(document.documentElement).getPropertyValue('--graph-signal-time'));
  $('#edges').insertAdjacentHTML('beforeend','<g id="packet" pointer-events="none"><path class="signal" d="'+d+'"/><circle r="7" stroke="#1c1c1c" stroke-width="2" fill="var(--success)"/></g>');
  const line=$('#packet path'),dot=$('#packet circle'),len=line.getTotalLength(),start=performance.now();
  function frame(t){
    const f=duration?Math.max(0,Math.min(1,(t-start)/duration)):1,p=line.getPointAtLength(f*len);
    dot.setAttribute('cx',p.x);dot.setAttribute('cy',p.y);
    line.style.strokeDasharray=(f*len)+' '+len;
    if(f<1)signal=requestAnimationFrame(frame);
    else{
      signal=0;dot.remove();$('[data-node="'+l.to+'"]')?.classList.add('received');
      notice('Демо · '+a.name+' → '+b.name+' · Сообщение доставлено');
      setTimeout(()=>{if(line.isConnected)stopSignal()},900);
    }
  }
  signal=requestAnimationFrame(frame);
}
function status(n){
  const [label,icon]=states[n.state];
  return '<span class="status" data-state="'+n.state+'">'+icons[icon]+label+'</span>';
}
function button(key,label,icon,value='',css=''){
  return '<button type="button" class="'+css+'" data-act="'+key+'" data-val="'+value+'">'+(icons[icon]||'')+label+'</button>';
}
function inspect(){
  const n=byId(selected);
  if(!n||panel.hidden)return;
  const neighbors=peers(selected);
  panel.innerHTML='<div class="row"><span class="badge">'+icons[n.icon]+'</span><div><h1>'+html(n.name)+'</h1>'+status(n)+'</div><button id="hide" aria-label="Закрыть">'+icons.X+'</button></div>'+
    '<section><small>'+(n.id===graph.entry?'Входной агент · ':'')+'Поручение</small><h2>'+html(n.task)+'</h2><p>'+html(n.note)+'</p>'+
    (release15.agents[n.id]?.[0]===n.name?'<a class="line" target="_blank" rel="noopener" href="agents.html?id='+n.id+'">'+icons.Settings2+'Настройки агента'+icons.ArrowUpRight+'</a>':'')+
    button('neighbors',filter==='near'?'Весь граф':'Только соседи','Network',n.id,'primary')+
    button('add','Добавить связанного агента','Plus',n.id,'line')+'</section><section><small>Связи · '+neighbors.length+'</small>'+
    neighbors.map(id=>{
      const ls=graph.links.filter(l=>touches(l,id)&&touches(l,n.id));
      return button('edge',html(byId(id).name)+icons.ChevronRight,ls.length>1?'ArrowLeftRight':ls[0].from===n.id?'ArrowRight':'ArrowLeft',n.id+'-'+id,'line');
    }).join('')+'</section>'+button('remove','Удалить агента','X',n.id,'danger');
  $('#hide').onclick=closePanel;
}
function closePanel(){panel.hidden=true;render()}
function render(){
  menu.hidden=true;notice('');
  $('#nodes').inert=!!preview;
  const nodes=visible();
  $('#nodes').innerHTML=nodes.map(n=>{
    const {x,y}=place(n);
    return '<button class="node" data-node="'+n.id+'" aria-pressed="'+(selected===n.id)+'" style="left:'+x+'px;top:'+y+'px" title="'+html(n.name)+'"><span class="badge">'+icons[n.icon]+'</span><span class="info"><b>'+html(n.name)+'</b>'+status(n)+'</span><span aria-hidden="true" class="kebab">•••</span></button>';
  }).join('');
  if(!nodes.length)notice(graph.nodes.length?'В этом режиме нет агентов':'Карта пуста. Добавьте первого агента.',60000);
  wires();
  $('#undo').disabled=!stack.length||!!preview;
  $('#layout').disabled=graph.nodes.length<2;
  for(const s of ['#sizes','#search','#reset'])$(s).inert=!!preview;
  document.querySelectorAll('[data-size]').forEach(b=>b.setAttribute('aria-pressed',+b.dataset.size===size));
  document.querySelectorAll('[data-filter]').forEach(b=>{
    b.setAttribute('aria-pressed',filter===b.dataset.filter);
    b.disabled=b.dataset.filter==='near'&&!byId(selected);
  });
  $('.top').hidden=!!preview;$('#preview').hidden=!preview;
  $('#play').parentElement.hidden=!!preview;
  if(cam.auto)fit();else transform();
  inspect();
}
function select(id,focus=false){
  if(!visible().some(n=>n.id===id))filter='all';
  selected=id;panel.hidden=false;render();
  if(focus)center(id);
}
function changeFilter(next){
  filter=next;
  if(!visible().some(n=>n.id===selected))selected=visible()[0]?.id??graph.entry;
  if(!visible().length)panel.hidden=true;
  cam.auto=true;render();
}
function form(title,content,submit,accept,danger=false){
  modal.innerHTML='<form><h2>'+html(title)+'</h2>'+content+
    '<div class="row"><button type="button" id="cancel">Отмена</button><button class="'+(danger?'danger':'primary')+'">'+submit+'</button></div></form>';
  $('#cancel').onclick=()=>modal.close();
  $('form').onsubmit=e=>{
    e.preventDefault();
    const data=new FormData(e.target);modal.close();accept(data);
  };
  modal.showModal();
}
function add(parent,point){
  const options=graph.nodes.map(n=>'<option value="'+n.id+'" '+(n.id===parent?'selected':'')+'>'+html(n.name)+'</option>').join('');
  form('Новый агент','<label>Имя<input name="name" autofocus required pattern=".*\\S.*" maxlength="100" placeholder="Например, Документатор"></label>'+
    (options?'<label>Двусторонняя переписка<select name="peer"><option value="">Без связи</option>'+options+'</select></label>':'<p>Агент станет входной вершиной.</p>'),
    'Добавить',data=>{
      const peer=data.get('peer'),base=peer?byId(+peer):null;
      let x=point?.x??(base?base.x+288:Math.max(-288,...graph.nodes.map(n=>n.x))+288);
      let y=point?.y??(base?.y||0);
      while(overlap(-1,x,y))y+=128;
      const id=Math.max(-1,...graph.nodes.map(n=>n.id))+1;
      filter='all';selected=id;panel.hidden=false;
      edit(()=>{
        graph.nodes.push({id,x,y,name:data.get('name').trim(),state:'idle',icon:'Workflow',task:'Без поручения',note:'Демонстрационная вершина.'});
        if(graph.nodes.length===1)graph.entry=id;
        if(base)for(const [from,to] of [[id,base.id],[base.id,id]])graph.links.push({from,to,rights:['question']});
      });
      center(id);
    });
}
function remove(id){
  const n=byId(id),others=graph.nodes.filter(v=>v.id!==id);
  const replace=id===graph.entry&&others.length;
  form('Удалить агента?','<p>«'+html(n.name)+'» и все связи с ним ('+peers(id).length+') исчезнут с карты. Действие можно отменить в демо.</p>'+
    (replace?'<label>Новый входной агент<select name="entry" required><option value="">Выберите агента</option>'+others.map(v=>'<option value="'+v.id+'">'+html(v.name)+'</option>').join('')+'</select></label>':''),
    'Удалить',data=>{
      edit(()=>{
        graph.nodes=others;graph.links=graph.links.filter(l=>!touches(l,id));
        if(graph.entry===id)graph.entry=replace?+data.get('entry'):null;
        if(selected===id)selected=graph.entry;
        filter='all';panel.hidden=true;cam.auto=true;
      });
      notice('Агент удалён · Ctrl Z для отмены');
    },true);
}
function edgeInfo(value){
  const [a,b]=value.split('-').map(Number);
  const rights={question:'Переписка',task:'Постановка задач',handoff:'Передача поручений'};
  modal.innerHTML='<h2>Разрешения связи</h2>'+graph.links.filter(l=>touches(l,a)&&touches(l,b)).map(l=>
    '<b>'+html(byId(l.from).name)+' → '+html(byId(l.to).name)+'</b><p>'+l.rights.map(r=>rights[r]).join(' · ')+'</p>'+
    button('signal','Передать сообщение','ArrowRight',l.from+'-'+l.to,'primary')+'<br>').join('')+button('close','Закрыть');
  modal.showModal();
}
function search(){
  modal.innerHTML='<input aria-label="Найти агента" placeholder="Имя агента" autofocus type="search"><div id="results"></div>'+button('close','Закрыть');
  const input=$('input');
  input.oninput=()=>{
    $('#results').innerHTML=graph.nodes.filter(n=>n.name.toLowerCase().includes(input.value.toLowerCase().trim())).map(n=>
      button('locate','<span>'+html(n.name)+'</span><small>'+states[n.state][0]+'</small>',n.icon,n.id)).join('')||'Ничего не найдено';
  };
  input.oninput();input.onkeydown=e=>{if(e.key==='Enter'){e.preventDefault();$('#results button')?.click()}};modal.showModal();
}
function showMenu(x,y,id){
  const n=byId(id);
  menu.innerHTML=n?'<small>'+html(n.name)+'</small>'+button('locate','В центр','Scan',id)+
    button('neighbors','Только соседи','Network',id)+button('add','Связанный агент','Plus',id)+button('remove','Удалить агента','X',id,'danger'):
    button('here','Добавить здесь','Plus')+button('fit','Вписать граф','Scan')+button('layout','Упорядочить','Network');
  menu.point={x:(x-cam.x)/cam.k-105,y:(y-view.getBoundingClientRect().top-cam.y)/cam.k-40};
  menu.hidden=false;
  menu.style.left=Math.max(0,Math.min(x,innerWidth-menu.offsetWidth-8))+'px';
  menu.style.top=Math.max(0,Math.min(y,innerHeight-menu.offsetHeight-8))+'px';
  menu.querySelector('button').focus();
}
document.addEventListener('pointerdown',e=>{if(!menu.contains(e.target))menu.hidden=true});
document.addEventListener('click',e=>{
  const b=e.target.closest('[data-act]');if(!b)return;
  const val=b.dataset.val,id=+val;menu.hidden=true;
  if(modal.open)modal.close();
  switch(b.dataset.act){
    case 'layout':previewLayout();break;
    case 'fit':fit();break;
    case 'locate':select(id,true);break;
    case 'neighbors':selected=id;changeFilter(filter==='near'&&panel.contains(b)?'all':'near');break;
    case 'edge':edgeInfo(val);break;
    case 'add':add(id);break;
    case 'here':add(null,menu.point);break;
    case 'remove':remove(id);break;
    case 'signal':{
      const [a,z]=val.split('-').map(Number);
      if(!visible().some(n=>n.id===z))changeFilter('all');
      cam.auto=true;fit();transmit({from:a,to:z});break;
    }
  }
});
function overlap(id,x,y){
  return graph.nodes.some(n=>n.id!==id&&Math.abs(n.x-x)<222&&Math.abs(n.y-y)<92);
}
function move(id,x,y){
  if(overlap(id,x,y))return notice('Место занято. Позиция сохранена.');
  cam.auto=false;
  edit(()=>Object.assign(byId(id),{x,y}));
}
let moved=false;
view.onpointerdown=e=>{
  moved=false;
  if(e.button!==0||e.target.closest('.kebab'))return;
  const node=e.target.closest('.node');
  const n=node&&!preview?byId(+node.dataset.node):null;
  drag={n,x:e.clientX,y:e.clientY,start:{...(n||cam)}};
};
view.onpointermove=e=>{
  if(!drag)return;
  const {n,start}=drag,dx=e.clientX-drag.x,dy=e.clientY-drag.y;
  if(!moved&&Math.hypot(dx,dy)<5)return;
  if(!moved)view.setPointerCapture(e.pointerId);
  moved=true;
  if(!n){cam={...cam,auto:false,x:start.x+dx,y:start.y+dy};transform();return;}
  n.x=start.x+dx/cam.k;n.y=start.y+dy/cam.k;
  const b=$('[data-node="'+n.id+'"]');b.style.left=n.x+'px';b.style.top=n.y+'px';wires();
};
function finish(cancel){
  if(!drag)return;
  const {n,start}=drag;drag=null;
  if(!moved)return;
  if(n){
    const x=Math.round(n.x/8)*8,y=Math.round(n.y/8)*8;
    Object.assign(n,start);
    if(!cancel)move(n.id,x,y);
    render();
  }else if(cancel){cam=start;transform()}
}
window.onpointerup=()=>finish(false);
window.onpointercancel=()=>finish(true);
view.oncontextmenu=e=>{
  e.preventDefault();if(preview)return;
  const b=e.target.closest('.node');
  showMenu(e.clientX,e.clientY,b?+b.dataset.node:null);
};
view.onclick=e=>{
  if(preview||moved&&e.detail)return;
  const b=e.target.closest('.node'),edge=e.target.closest('[data-edge]');
  if(b){
    const id=+b.dataset.node;
    if(e.target.closest('.kebab'))return showMenu(e.clientX,e.clientY,id);
    select(id);
    if(!e.detail)$('[data-node="'+id+'"]').focus({preventScroll:true});
  }else if(edge)edgeInfo(edge.dataset.edge);
  else if(!panel.hidden)closePanel();
};
view.onwheel=e=>{
  e.preventDefault();zoom(cam.k*Math.exp(-e.deltaY*.001),e.clientX,e.clientY-view.getBoundingClientRect().top);
};
$('.top').insertAdjacentHTML('afterend','<div class="top" id="preview" hidden><div class="group"><small>Предпросмотр</small><button id="cancelLayout">Отмена</button></div><button class="primary" id="apply">Применить</button></div>');
$('#cancelLayout').onclick=()=>finishLayout(false);
$('#apply').onclick=()=>finishLayout(true);
$('#play').onclick=()=>transmit();
$('#filters').onclick=e=>{if(e.target.dataset.filter)changeFilter(e.target.dataset.filter)};
$('#sizes').onclick=e=>{if(e.target.dataset.size)chooseSize(+e.target.dataset.size)};
$('#add').onclick=()=>add(null);
$('#search').onclick=search;
$('#reset').onclick=()=>form('Сбросить текущий пример?','<p>Вернутся исходные агенты и их позиции. История отмены этого примера очистится.</p>','Сбросить',()=>chooseSize(size,true),true);
$('#layout').onclick=previewLayout;
$('#undo').onclick=undo;
$('#fit').onclick=fit;
$('#plus').onclick=()=>zoom(cam.k*1.2);
$('#minus').onclick=()=>zoom(cam.k/1.2);
$('#zoom').onclick=()=>zoom(1);
document.onkeydown=e=>{
  if(modal.open)return;
  if(e.key==='Escape'){
    if(drag)finish(true);
    else if(!menu.hidden)menu.hidden=true;
    else if(preview)finishLayout(false);
    else closePanel();
    return;
  }
  if(preview||drag)return;
  if(e.ctrlKey||e.metaKey){
    if(e.code==='KeyZ'){e.preventDefault();undo()}
    if(e.code==='KeyK'){e.preventDefault();search()}
    return;
  }
  if(e.code==='KeyF')fit();
  const id=e.target.dataset.node;
  if(id===undefined)return;
  const n=byId(+id),step=e.shiftKey?32:8;
  const delta={ArrowLeft:[-1,0],ArrowRight:[1,0],ArrowUp:[0,-1],ArrowDown:[0,1]}[e.key];
  if(delta){
    e.preventDefault();move(n.id,n.x+delta[0]*step,n.y+delta[1]*step);
    $('[data-node="'+id+'"]').focus({preventScroll:true});
  }
  if(e.key==='Delete')remove(n.id);
};
new ResizeObserver(()=>{if(cam.auto)fit()}).observe(map);
chooseSize([30,50].includes(+location.hash.slice(1))?+location.hash.slice(1):15);
