const labels={vendor:'Vendor',number:'Invoice number',date:'Date',amount:'Total amount',currency:'Currency code',purchaseOrder:'Purchase order (optional)',description:'Description'};
let url;
function reset(){
  $('review').hidden=$('result').hidden=true;
  $('status').textContent='';
}
$('file').onchange=()=>{
  reset();
  if(url) URL.revokeObjectURL(url);
  const file=$('file').files[0];
  $('preview').hidden=true;
  if(file?.type.startsWith('image/') && file.size<=5242880){
    $('preview').src=url=URL.createObjectURL(file);
    $('preview').hidden=false;
  }
};
$('hand').onchange=reset;
async function run(task,target='status'){
  const controls=$(target).closest('section').querySelectorAll('button,input,select');
  controls.forEach(x=>x.disabled=true);
  $(target).textContent='Processing locally…';
  try{await task()}catch(e){$(target).textContent=e.message}
  finally{controls.forEach(x=>x.disabled=false)}
}
$('seed').onclick=()=>run(async()=>{
  await api('policies',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({
    source:'Demo procurement manual',section:'4.2',body:'Every invoice above INR 50000 must display a purchase order number.'})});
  $('status').textContent='Sample policy indexed.';
});
function submit(reviewed){
  const file=$('file').files[0];
  if(!file || file.size>5242880){$('status').textContent='Choose a file up to 5 MB.';return}
  const body=new FormData();
  body.append('file',file);body.append('review','true');
  body.append('handwritten',$('hand').checked);
  if(reviewed) body.append('reviewed',new Blob([JSON.stringify(reviewed)],{type:'application/json'}));
  run(async()=>{
    let data=await api('invoices',{method:'POST',body});
    if(data.status==='REVIEW_REQUIRED'){
      $('status').textContent='Draft ready. No event has been created.';
      $('fields').replaceChildren();
      for(const [key,title] of Object.entries(labels)){
        const label=document.createElement('label'),input=document.createElement('input');
        label.textContent=title;
        input.name=key;input.required=key!=='purchaseOrder';
        if(key==='date') input.type='date';
        if(key==='amount'){input.type='number';input.min='0.01';input.step='0.01'}
        if(key==='currency') input.pattern='[A-Z]{3}';
        input.value=data.draft[key]??'';
        label.append(input);$('fields').append(label);
      }
      $('invoiceLines').replaceChildren();
      for(const item of data.draft.items??[])addLine('invoiceLines',item);
      $('review').hidden=false;
      $('review').scrollIntoView({behavior:'smooth'});
      return;
    }
    $('review').hidden=true;
    $('result').hidden=false;
    $('status').textContent='Audit saved. Waiting for risk score…';
    display(data);
    for(let i=0;data.status==='PENDING'&&i<30;i++){
      await new Promise(resolve=>setTimeout(resolve,1000));
      data=await api('events/'+data.id);
    }
    $('status').textContent=data.status==='SCORED'?'Scored. Review the policy findings and risk flags.':'Still pending. Resubmit this file to check again.';
    display(data);
  });
}
$('upload').onsubmit=e=>{e.preventDefault();reset();submit()};
$('review').onsubmit=e=>{e.preventDefault();submit({...Object.fromEntries(new FormData(e.target)),items:lines('invoiceLines')})};
const receipt=()=>$('kind').value==='receipts';
function addLine(container,item={}){
  const row=document.createElement('div');
  row.className='line';
  for(const [key,title] of [['sku','SKU / name'],['quantity','Quantity'],['unitPrice','Unit price']]){
    if(container==='lines' && receipt() && key==='unitPrice')continue;
    const el=document.createElement('input');
    el.placeholder=title; el.setAttribute('aria-label',title);
    el.dataset.key=key;el.value=item[key]??'';
    if(key!=='sku'){el.type='number';el.min=key==='quantity'?1:0;el.step=key==='quantity'?1:.01}
    el.required=true;row.append(el);
  }
  const remove=document.createElement('button');
  remove.textContent='×';remove.type='button';remove.title='Remove item';
  remove.onclick=()=>row.remove();row.append(remove);$(container).append(row);
}
function lines(id){
  return Array.from($(id).children,row=>{
    const line={};
    for(const input of row.querySelectorAll('input')){
      if(!input.reportValidity())throw Error('Complete each item.');
      line[input.dataset.key]=input.type==='number'?Number(input.value):input.value;
    }
    return line;
  });
}
function populate(data={}){
  $('docNumber').value=data.number??'';
  $('reference').value=data.purchaseOrder??'';
  $('supplier').value=data.vendor??'';
  $('currency').value=data.currency??'INR';
  $('lines').replaceChildren();
  for(const line of data.items?.length?data.items:[{}])addLine('lines',line);
}
$('kind').onchange=()=>{
  const manual=$('kind').value==='manual';
  $('sourceLabel').hidden=!manual;$('edit').hidden=manual;
  $('orderFields').hidden=receipt();$('receiptFields').hidden=!receipt();
  $('attachment').value='';$('notice').textContent='';
  $('extract').textContent=manual?'Import PDF manual':'Read draft from file';
  populate();
};
$('add').onclick=()=>addLine('lines');
$('newLine').onclick=()=>addLine('invoiceLines');
$('extract').onclick=()=>run(async()=>{
  const file=$('attachment').files[0];
  if(!file)throw Error('Select a file first.');
  const body=new FormData();body.append('file',file);
  if($('kind').value==='manual'){
    body.append('source',$('source').value.trim());
    const data=await api('policies/import',{method:'POST',body});
    $('notice').textContent=data.chunks+' sections indexed. OCR pages: '+(data.ocrPages.join(', ')||'none')+
      '\n'+data.sections.map(s=>s.section).join('\n');
  }else{
    populate(await api('procurement/draft?type='+$('kind').value,{method:'POST',body}));
    $('notice').textContent='Review the draft before saving.';
  }
},'notice');
$('save').onclick=()=>run(async()=>{
  const doc={number:$('docNumber').value.trim(),items:lines('lines')};
  if(receipt())doc.purchaseOrder=$('reference').value.trim();
  else Object.assign(doc,{vendor:$('supplier').value,currency:$('currency').value});
  await api($('kind').value,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(doc)});
  $('notice').textContent='Saved '+doc.number;
},'notice');
function display(data){
  $('output').textContent=JSON.stringify(data,null,2);
  const c=data.invoice?.checks,r=data.risk;
  $('summary').replaceChildren();
  function pair(name,value){
    const box=document.createElement('div'),title=document.createElement('strong');
    title.textContent=name;box.append(title,document.createElement('br'),String(value));$('summary').append(box);
  }
  if(c){
    pair('Three-way match',[c.threeWay.status,...c.threeWay.issues].join(' · '));
    pair('Possible duplicates',c.duplicates.map(d=>d.number+' ('+(d.similarity*100).toFixed(1)+'% similarity)').join(', ')||'None flagged');
  }
  if(r){
    pair(r.modelVersion==='mx-cook-v1'?'Supplier sanction proxy · XGBoost':'Legacy synthetic score',
         r.modelScore.toFixed(4)+(r.supplierThreshold!=null?' / threshold '+r.supplierThreshold.toFixed(4):''));
    if(r.modelInputs)pair('Earlier records for this vendor and currency',r.modelInputs.earlierCount || 'None yet. History-based signals are limited.');
    if(r.vaeScore!=null)pair('VAE anomaly score',r.vaeScore.toFixed(4)+' / threshold '+r.vaeThreshold.toFixed(4));
    if(r.shapLogOdds)pair('TreeSHAP · log-odds',Object.entries(r.shapLogOdds).map(([k,v])=>k+' '+v.toFixed(3)).join(' · '));
    pair('Review flags',r.flags.join(', ')||'None');
  }
}
