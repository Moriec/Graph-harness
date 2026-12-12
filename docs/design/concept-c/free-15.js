// Variant A. Coordinates belong to individual agents. There are no groups or layout constraints.
window.graphStudy = {
  start: 0,
  ...release15,
  route(x,y,u,v) {
    const dx=u-x, dy=v-y;
    if (Math.abs(dx)>224) {
      const sign=Math.sign(dx), bend=sign*Math.max(30,(Math.abs(dx)-210)*.44);
      const port=Math.sign(dy)*Math.min(24,Math.abs(dy)*.11);
      x+=sign*108;u-=sign*108;y+=port;v-=port;
      return 'M'+x+' '+y+' C'+(x+bend)+' '+y+' '+(u-bend)+' '+v+' '+u+' '+v;
    }
    const sign=Math.sign(dy)||1, bend=sign*Math.max(35,(Math.abs(dy)-80)*.4);
    y+=sign*43;v-=sign*43;
    return 'M'+x+' '+y+' C'+x+' '+(y+bend)+' '+u+' '+(v-bend)+' '+u+' '+v;
  },
  action() {
    return '<button class="primary" data-focus>'+icons.Network+(filter==='near'?'Весь граф':'Только соседи')+'</button>';
  }
};

window.addEventListener('DOMContentLoaded',()=>{
  const dialog=$('dialog'), input=$('input'), list=$('#results');
  function results() {
    const term=input.value.trim().toLowerCase();
    list.innerHTML=allIds.filter(i=>(nameOf(i)+' '+agents[i][3]).toLowerCase().includes(term))
      .map(i=>'<button data-index="'+i+'">'+icons[agents[i][1]]+nameOf(i)+'<small>'+agents[i][3]+'</small></button>').join('') || '<p>Нет совпадений</p>';
  }
  function searchAgents(){
    input.value='';results();dialog.showModal();input.focus();
  }
  on('#find',searchAgents);
  on('#close',()=>dialog.close());
  input.oninput=results;
  input.onkeydown=e=>{if(e.key==='Enter')list.querySelector('button')?.click()};
  list.onclick=e=>{
    const button=e.target.closest('button');
    if (!button)return;
    const i=+button.dataset.index;
    dialog.close();
    if(!connecting){filter='all';camera.auto=true;}
    selectAgent(i);
    if(!connecting&&camera.k<.82) {
      const [x,y]=graph.points[i];
      camera={x:map.clientWidth/2-x-105,y:map.clientHeight/2-y-40,k:1,auto:false};
      transform();
    }
  };
  document.addEventListener('keydown',e=>{
    if((e.metaKey||e.ctrlKey)&&e.code==='KeyK'){e.preventDefault();searchAgents()}
  });
});
