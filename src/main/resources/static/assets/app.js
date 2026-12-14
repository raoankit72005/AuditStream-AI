'use strict';
const $=id=>document.getElementById(id);
const escapeHtml=s=>String(s??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const icon=name=>'<svg aria-hidden="true" class="ico"><use href="/assets/icons.svg#'+name+'"/></svg>';
document.querySelectorAll('[data-icon]').forEach(el=>el.insertAdjacentHTML('afterbegin',icon(el.dataset.icon)));
$('waves').innerHTML=Array.from({length:39},(_,i)=>'<path fill="none" stroke="#51e9be" opacity="'+(.15+i/100)+'" d="M -10 '+(180+i*3)+' C 210 '+(350-i*7)+' 370 '+(20+i*9)+' 720 '+(45+i*3)+'"/>').join('');
const pages={
 overview:['Overview','Monitor transaction activity and review exceptions.'],
 records:['Transactions','Search all invoices and direct payment events.'],
 queue:['Review queue','Inspect flagged records and document your decisions.'],
 invoice:['Upload invoice','Extract fields, verify line items and run the audit.'],
 procurement:['Procurement','Record purchase orders and receipts before uploading an invoice.'],
 policies:['Policy library','Search the source text used for compliance checks.'],
 team:['Team access','Manage who can use this workspace.'],
 activity:['Activity log','The latest 100 account and review actions.'],
 account:['Account settings','Manage your sign-in credentials.']
};
const labelsByState={CLEAR:'Clear',OPEN:'Needs review',RESOLVED:'Resolved',PENDING:'Pending'};
const badge=state=>'<span class="badge '+state+'">'+labelsByState[state]+'</span>';
const dateText=d=>new Date(d).toLocaleString('en-GB',{day:'numeric',month:'short',year:'numeric',hour:'2-digit',minute:'2-digit'});
const money=r=>new Intl.NumberFormat('en-IN',{style:'currency',currency:r.currency,minimumFractionDigits:2}).format(r.amount);
const jsonBody=obj=>({method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(obj)});
let me={},view='overview',page=0,rows=[],manuals=[],current,serial=0,listSerial=0,searchTimer;
function error(e){$('error').textContent=e.message}
async function api(path,options={}){
  const res=await fetch('/api/'+path,{...options,headers:{...options.headers,'X-CSRF-TOKEN':me.csrf||''}});
  if(res.status===401 || (res.status===403 && path!=='login')){
    if(path!=='login' && me.username){
      if(res.status===401 || !(await (await fetch('/api/session')).json()).username) location.replace('/');
    }
    throw Error(res.status===401?'Invalid username or password.':'Access denied. Refresh the page and sign in again.');
  }
  if(res.status===429)throw Error('Too many attempts. Please try again in a minute.');
  const text=await res.text();
  let data;
  try{data=text?JSON.parse(text):null}catch{throw Error('Unexpected response from the server.')}
  if(!res.ok) throw Error(data?.detail||data?.message||'Request failed. Check your input and try again.');
  return data;
}
async function session(){
  me=await api('session');
  if(!me.username){$('login').hidden=false;return}
  document.body.className=me.role;
  $('username').textContent=me.username;$('role').textContent=me.role[0]+me.role.slice(1).toLowerCase();
  $('avatar').textContent=me.username.slice(0,2).toUpperCase();
  $('login').hidden=true;$('app').hidden=false;
  $('kind').value=me.role==='ADMIN'?'manual':'orders';
  $('kind').onchange();
  navigate();
}
$('signin').onsubmit=async e=>{
  e.preventDefault();
  const btn=e.target.querySelector('.wide');btn.disabled=true;$('loginError').textContent='';
  try{
    me=await api('session');
    await api('login',{method:'POST',body:new URLSearchParams(new FormData(e.target))});
    e.target.reset();await session();
  }catch(err){$('loginError').textContent=err.message}
  finally{btn.disabled=false}
};
$('reveal').onclick=()=>{
  const el=$('signin').elements.password;
  el.type=el.type==='password'?'text':'password';
  $('reveal').setAttribute('aria-label',el.type==='password'?'Show password':'Hide password');
};
$('signout').onclick=async()=>{try{await api('logout',{method:'POST'});location.replace('/')}catch(e){error(e)}};
function menu(open){$('rail').classList.toggle('show',open);$('shade').hidden=!open}
$('menu').onclick=()=>menu(true);$('shade').onclick=()=>menu(false);
window.addEventListener('hashchange',navigate);
window.addEventListener('pageshow',e=>{if(e.persisted)location.reload()});
function navigate(){
  if(!me.username)return;
  menu(false);$('drawer').close();$('error').textContent='';
  const target=location.hash.slice(1);
  view=Object.hasOwn(pages,target)?target:'overview';
  if((['team','activity'].includes(view)&&me.role!=='ADMIN')||
      (['procurement','invoice'].includes(view)&&me.role==='VIEWER'))view='overview';
  $('crumb').textContent=$('title').textContent=pages[view][0];
  document.title=pages[view][0]+' · AuditStream AI';
  $('subtitle').textContent=pages[view][1];
  document.querySelectorAll('#rail a').forEach(a=>a.classList.toggle('active',a.hash==='#'+view));
  document.querySelectorAll('.wrap>section').forEach(s=>s.hidden=s.id!==view);
  $('ledger').hidden=!['overview','records','queue'].includes(view);
  $('recent').hidden=$('period').hidden=view!=='overview';
  $('new').hidden=$('ledger').hidden;
  $('filters').hidden=$('pages').hidden=view==='overview';
  $('state').hidden=view==='queue';$('state').value=view==='queue'?'OPEN':'';
  $('search').value='';page=0;window.scrollTo(0,0);refresh();
}
function charts(data){
  const t=data.totals;
  $('metrics').innerHTML=[['Total transactions',t.total,'receipt-text'],['Needs review',t.open,'shield-alert'],
    ['Resolved',t.resolved,'circle-check'],['Unique vendors',t.vendors,'building-2']]
    .map(([name,value,symbol])=>'<article><div class="between">'+name+'<span class="tile">'+icon(symbol)+'</span></div><strong>'+value.toLocaleString()+'</strong></article>').join('');
  const length=Number($('days').value);
  const series=Array.from({length},(_,i)=>{
    const day=new Date(Date.parse(data.today)-(length-1-i)*86400000).toISOString().slice(0,10);
    return data.trend.find(r=>r.day===day)||{day,total:0,flagged:0};
  });
  const width=Math.max(260,$('plot').clientWidth), peak=Math.max(4,...series.map(d=>d.total));
  const max=Math.ceil(peak/4)*4, x=i=>36+i*(width-59)/(length-1), y=v=>174-152*v/max;
  const points=key=>series.map((d,i)=>x(i)+','+y(d[key])).join(' ');
  const fmt=d=>new Date(d).toLocaleDateString('en-GB',{month:'short',day:'numeric',timeZone:'UTC'});
  let svg='<defs><linearGradient id="fill" x2="0" y2="1"><stop stop-color="#25b898" stop-opacity=".24"/><stop offset="1" stop-color="#25b898" stop-opacity=".02"/></linearGradient></defs>';
  for(let i=0;i<=4;i++){
    const v=i*max/4;
    svg+='<text x="0" y="'+(y(v)+4)+'">'+v+'</text><path d="M36 '+y(v)+' H'+(width-22)+'" stroke="#e2e8ef" stroke-dasharray="4 4"/>';
  }
  svg+='<polygon fill="url(#fill)" points="36,174 '+points('total')+' '+x(length-1)+',174"/>';
  for(const key of ['total','flagged']){
    const color=key==='total'?'#098c75':'#e0a035';
    svg+='<polyline points="'+points(key)+'" fill="none" stroke="'+color+'" stroke-linejoin="round" stroke-width="2.4"/>';
    series.forEach((d,i)=>{if(d[key])svg+='<circle cx="'+x(i)+'" cy="'+y(d[key])+'" r="3" fill="'+color+'"/>'});
  }
  const ticks=width>465?6:3;
  for(let j=0;j<=ticks;j++){
    const i=Math.round(j*(length-1)/ticks);
    svg+='<text text-anchor="middle" x="'+x(i)+'" y="201">'+fmt(series[i].day)+'</text>';
  }
  const step=x(1)-x(0);
  series.forEach((d,i)=>svg+='<rect x="'+(x(i)-step/2)+'" y="10" width="'+step+'" height="170" fill="transparent"><title>'+fmt(d.day)+' UTC · '+d.total+' records · '+d.flagged+' flagged</title></rect>');
  $('plot').innerHTML='<svg role="img" aria-label="Daily transactions and flagged records in UTC" viewBox="0 0 '+width+' 210">'+svg+'</svg>';
  let offset=0,arcs='',key='';
  for(const [state,color] of Object.entries({CLEAR:'#079477',OPEN:'#e8a334',RESOLVED:'#6881db',PENDING:'#b7c3d1'})){
    const n=t[state.toLowerCase()],pct=t.total?n*100/t.total:0;
    if(n)arcs+='<circle cx="80" cy="80" r="64" pathLength="100" transform="rotate(-90 80 80)" fill="none" stroke="'+color+'" stroke-width="17" stroke-dasharray="'+pct+' 100" stroke-dashoffset="'+(-offset)+'"/>';
    offset+=pct;key+='<div><span class="'+state+'">'+labelsByState[state]+'</span><b>'+n+'</b></div>';
  }
  $('ring').innerHTML='<svg viewBox="0 0 160 160" aria-hidden="true"><circle cx="80" cy="80" r="64" fill="none" stroke="#eff2f5" stroke-width="17"/>'+arcs+'<text x="80" y="80" text-anchor="middle" class="big">'+t.total+'</text><text x="80" y="99" text-anchor="middle">Records</text></svg><div class="key">'+key+'</div>';
}
let lastOverview;
window.addEventListener('resize',()=>{if(view==='overview'&&lastOverview)charts(lastOverview)});
async function records(background=false){
  const id=++listSerial, home=view==='overview', limit=home?6:10;
  const filters=new URLSearchParams({q:$('search').value,state:$('state').value,page,limit,days:home?$('days').value:0});
  const data=await api('records?'+filters,background?{headers:{'X-Audit-Refresh':'true'}}:{});
  if(id!==listSerial)return;
  if(page && !data.items.length){page--;return records()}
  rows=data.items;
  $('rows').innerHTML=rows.map((r,i)=>'<tr tabindex="0" data-id="'+i+'"><td>'+escapeHtml(r.number||r.id.slice(0,8))+'</td><td>'+escapeHtml(r.vendor)+'</td><td>'+dateText(r.created_at)+'</td><td>'+escapeHtml(money(r))+'</td><td>'+badge(r.state)+'</td><td>'+icon('chevron-right')+'</td></tr>').join('')||
    '<tr><td colspan="6" class="empty">'+(home?'No activity in this period.':'No transactions match these filters.')+'</td></tr>';
  $('pageinfo').textContent=data.total?(page*limit+1)+'–'+(page*limit+rows.length)+' of '+data.total:'0 records';
  $('prev').disabled=page===0;$('next').disabled=(page+1)*limit>=data.total;$('csv').disabled=!rows.length;
}
$('rows').onclick=e=>{const tr=e.target.closest('[data-id]');if(tr)details(rows[tr.dataset.id]).catch(error)};
$('rows').onkeydown=e=>{if(e.key==='Enter')e.target.click()};
$('search').oninput=()=>{page=0;clearTimeout(searchTimer);searchTimer=setTimeout(()=>records().catch(error),250)};
$('prev').onclick=()=>{page--;records().catch(error)};
$('next').onclick=()=>{page++;records().catch(error)};
$('state').onchange=()=>{page=0;records().catch(error)};
$('days').onchange=()=>refresh();
$('csv').onclick=()=>{
  const columns=['id','number','vendor','created_at','currency','amount','state'];
  const quote=value=>'"'+String(value??'').replace(/^([\s]*[=+@-])/,"'$1").replaceAll('"','""')+'"';
  const csv=[columns.join(','),...rows.map(r=>columns.map(c=>quote(r[c])).join(','))].join('\r\n');
  const a=document.createElement('a');a.href=URL.createObjectURL(new Blob([csv],{type:'text/csv'}));
  a.download='auditstream-'+(page+1)+'.csv';a.click();setTimeout(()=>URL.revokeObjectURL(a.href),1000);
};
async function details(row){
  const [item,history]=await Promise.all([api('events/'+row.id),api('events/'+row.id+'/reviews')]);
  current=row;
  const safe=escapeHtml;
  const state=history[0]?.decision||(item.status==='PENDING'?'PENDING':item.risk?.needsReview?'OPEN':'CLEAR');
  current.state=state;
  const block=(title,value)=>'<h3>'+title+'</h3><div class="block">'+safe(value)+'</div>';
  $('detail').innerHTML='<h1>'+safe(row.vendor)+'</h1><p>'+safe(row.number||row.id)+' · '+dateText(row.created_at)+'</p><div class="between"><h2>'+safe(money(row))+'</h2>'+badge(state)+'</div>'+
    block('Flags',item.risk?.flags?.join(' · ')||'No flags recorded')+
    (item.invoice?.findings||[]).map(f=>block('Policy · '+safe(f.verdict),f.reason+' — '+f.citation.source+' · '+f.citation.section+' · '+f.citation.body)).join('')+
    (item.invoice?.checks?block('Three-way match', [item.invoice.checks.threeWay.status,...item.invoice.checks.threeWay.issues].join(' · ')):'')+
    (item.risk?.modelVersion?block('Model signals','Supplier proxy '+item.risk.modelScore.toFixed(4)+' · VAE '+item.risk.vaeScore.toFixed(4)+'. Review against original records.'):'')+
    '<details><summary>Full audit data</summary><pre>'+safe(JSON.stringify(item,null,2))+'</pre></details>'+
    history.map(h=>block(safe(h.actor)+' · '+safe(h.decision)+' · '+dateText(h.created_at),h.note)).join('');
  $('decision').hidden=!['OPEN','RESOLVED'].includes(state);$('decision').reset();
  $('decision').querySelector('button').textContent=state==='OPEN'?'Resolve review':'Reopen review';
  $('reviewError').textContent='';
  if(!$('drawer').open)$('drawer').showModal();
  $('drawer').scrollTop=0;
}
$('close').onclick=()=>$('drawer').close();
$('decision').onsubmit=async e=>{
  e.preventDefault();
  try{
    await api('events/'+current.id+'/reviews',jsonBody({decision:current.state==='OPEN'?'RESOLVED':'OPEN',note:e.target.querySelector('textarea').value}));
    $('drawer').close();await refresh();
  }catch(err){$('reviewError').textContent=err.message}
};
function policyList(){
  const q=$('findPolicy').value.toLowerCase();
  $('policylist').innerHTML=manuals.filter(r=>[r.source,r.section,r.body].join(' ').toLowerCase().includes(q))
    .map(r=>'<details><summary>'+escapeHtml(r.source)+' · '+escapeHtml(r.section)+'</summary><p>'+escapeHtml(r.body)+'</p></details>').join('')||
      '<p>No matching policy sections.</p>';
}
$('findPolicy').oninput=policyList;
$('import').onclick=()=>{$('kind').value='manual';$('kind').onchange()};
async function refresh(background=false){
  const id=++serial;
  $('error').textContent='';
  try{
    const data=await api('overview?days='+$('days').value,background?{headers:{'X-Audit-Refresh':'true'}}:{});
    if(id!==serial)return;
    $('backlog').textContent=data.backlog;
    if(view==='overview'){lastOverview=data;charts(data)}
    if(!$('ledger').hidden)await records(background);
    if(view==='policies'){manuals=await api('manuals');policyList()}
    if(view==='activity'){
      const log=await api('activity');
      $('log').innerHTML=log.map(r=>'<div class="entry"><b>'+escapeHtml(r.actor)+'</b> · '+escapeHtml(r.action)+'<p>'+escapeHtml(r.subject)+' · '+dateText(r.recorded)+'</p></div>').join('');
    }
    if(view==='team'){
      const users=await api('team');
      $('members').innerHTML=users.map((r,i)=>'<div class="entry between"><div><b>'+escapeHtml(r.username)+'</b><p>'+escapeHtml(r.role)+' · '+(r.enabled?'Active':'Disabled')+'</p></div>'+
          (r.role==='ADMIN'?'':'<button class="secondary" data-index="'+i+'">'+(r.enabled?'Disable':'Enable')+'</button>')+'</div>').join('');
      $('members').onclick=async e=>{
        const user=users[e.target.dataset.index];if(!user)return;
        if(user.enabled && !confirm('Disable '+user.username+' and end their access?'))return;
        try{await api('team/'+encodeURIComponent(user.username),jsonBody({enabled:!user.enabled}));await refresh()}catch(err){error(err)}
      };
    }
    $('sync').textContent='Updated '+new Date().toLocaleTimeString([],{hour:'2-digit',minute:'2-digit'});
    $('sync').classList.remove('off');
  }catch(err){error(err);$('sync').textContent='Update failed';$('sync').classList.add('off')}
}
$('refresh').onclick=()=>refresh();
setInterval(()=>{if(me.username&&!document.hidden&&!$('drawer').open&&!$('ledger').hidden)refresh(true)},30000);
$('invite').onsubmit=async e=>{
  e.preventDefault();
  try{await api('team',jsonBody(Object.fromEntries(new FormData(e.target))));e.target.reset();await refresh()}
  catch(err){error(err)}
};
$('change').onsubmit=async e=>{
  e.preventDefault();
  try{await api('password',jsonBody(Object.fromEntries(new FormData(e.target))));location.replace('/')}
  catch(err){error(err)}
};
// Check server-side expiry while a detail, form or settings page is open.
setInterval(()=>{
  if(me.username && !document.hidden && ($('drawer').open || $('ledger').hidden)){
    api('session',{headers:{'X-Audit-Refresh':'true'}}).then(info=>{
      if(info.username!==me.username)location.replace('/');
    }).catch(error);
  }
},60000);
window.addEventListener('DOMContentLoaded',()=>session().catch(e=>{
  $('login').hidden=false;$('loginError').textContent=e.message;
}));
