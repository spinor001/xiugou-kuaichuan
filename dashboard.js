'use strict'
const kinds={video:'视频',audio:'音频',image:'图片',doc:'文档',app:'安装包',archive:'压缩包',other:'其他'}
let jobList=[], jobHTML='', placeKey='', editing=null
const query=id=>$(id).value.trim().toLocaleLowerCase()
const rateValue=id=>{
 const el=$(id)
 if(!el.checkValidity())throw Error('每任务限速可填 0 到 1048576 的整数')
 return Number(el.value)*1024
}
function pieceGraphic(p){
 if(!p?.bins)return ''
 const bars=[...p.bins].map((b,i)=>'<i class="b'+b+(i===p.cursor?' current':'')+'"></i>').join('')
 return '<div class="pieceMap"><small>'+esc(p.name)+' · 已校验 '+p.checked+' / '+p.count+' 块'+
  (p.priority===p.index?' · 优先下载':'')+'</small><div class="bins" role="img" aria-label="BT 分块分布">'+bars+
  '</div><small>绿色已校验　蓝色部分完成　灰色待下载'+(p.cursor>=0?'　橙色当前读取':'')+'</small></div>'
}
function renderQueue(){
 const q=query('taskSearch'), state=$('taskState').value
 const states={active:['active','queued','stopping','waiting'],failed:['failed','selecting']}
 const visible=jobList.filter(j=>(j.kind+' '+j.name).toLocaleLowerCase().includes(q)&&
   (!state||(states[state]||[state]).includes(j.state)))
 const html=visible.slice().reverse().map(card).join('')||'<article class="empty">'+
   (jobList.length?'没有匹配的任务':'还没有任务，粘贴链接开始下载')+'</article>'
 $('total').textContent=visible.length
 if(jobHTML!==html&&!$('tasks').matches(':active')){
   const focused=document.activeElement?.dataset
   $('tasks').innerHTML=jobHTML=html
   if(focused?.id&&focused?.op)$('tasks').querySelector('[data-id="'+focused.id+'"][data-op="'+focused.op+'"]')?.focus({preventScroll:true})
 }
}
function updateTasks(jobs,path,places){
 jobList=jobs
 $('overview').textContent='v1.5.0　·　'+jobs.filter(j=>j.state==='active').length+' 项下载中　·　'+jobs.filter(j=>j.state==='finished').length+' 项已完成'
 const key=JSON.stringify([path,places])
 if(key!==placeKey){
   const before=$('place').value||localStorage.getItem('downloadPlace')
   $('place').replaceChildren(new Option('默认 · '+path,''),...Object.entries(places).map(([id,path])=>new Option(path,id)))
   if(before&&places[before])$('place').value=before
   placeKey=key;locationLabel()
 }
 if(!$('queueView').hidden)renderQueue()
}
function locationLabel(){
 const label=$('place').selectedOptions[0]?.text||''
 $('destLabel').textContent=($('place').value?label.split('/').pop():'默认目录')+' · '+(Number($('rate').value)?$('rate').value+' KiB/s':'不限速')
}
$('taskSearch').oninput=renderQueue
$('taskState').onchange=renderQueue
$('place').onchange=()=>{localStorage.setItem('downloadPlace',$('place').value);locationLabel()}
$('rate').oninput=locationLabel
$('pickFolder').onclick=async()=>{
 $('pickFolder').disabled=true
 try{
  const r=await api({op:'pick_folder'})
  if(r.place){await refresh();$('place').value=r.place;$('place').onchange()}
 }catch(e){notify(e.message)}finally{$('pickFolder').disabled=false}
}
async function enqueue(info){
 const params={...info,speed_limit:rateValue('rate'),place:$('place').value,auto_retry:$('autoRetry').checked}
 let r=await api(params)
 if(r.duplicates){
   if(!confirm('已有相同来源的任务「'+r.duplicates[0]+'」。仍要另存一份吗？'))return false
   r=await api({...params,repeat:true})
 }
 if(!r.ids?.length)throw Error('未能创建任务')
 notify('已添加 '+r.ids.length+' 个任务')
 return true
}
function editPolicy(id){
 const j=jobList.find(j=>j.id===id)
 if(!j)return
 editing=id
 const http=['HTTP','HTTPS'].includes(j.kind)&&!j.legacy
 const idle=['failed','paused','waiting'].includes(j.state)
 $('policyName').textContent=j.name+(j.root?' · '+j.root:'')
 $('editRate').value=j.speed_limit/1024||''
 $('editRetry').checked=j.auto_retry!==false
 $('retryOptions').hidden=!http
 $('replacementRow').hidden=!idle||!http
 $('checksumRow').hidden=!idle||!http
 $('editHash').value=j.sha256||''
 $('replacement').value=''
 $('clearParts').hidden=!idle||!(http||['X','BT'].includes(j.kind))
 $('policyError').textContent=''
 $('policyPanel').showModal()
}
$('savePolicy').onclick=async()=>{
 try{
  const params={op:'policy',id:editing,speed_limit:rateValue('editRate'),auto_retry:$('editRetry').checked,replacement:$('replacement').value.trim()}
  if(!$('checksumRow').hidden)params.sha256=$('editHash').value.trim()
  await api(params)
  $('policyPanel').close();await refresh()
 }catch(e){$('policyError').textContent=e.message}
}
$('clearParts').onclick=async()=>{
 const bt=jobList.find(j=>j.id===editing)?.kind==='BT'
 if(!confirm(bt?'将整个未完成的 BT 任务目录移至回收站？其中已下完的文件也会移走。保留任务记录，下次从头下载。':'清除未完成分块？已保存的文件会保留，下次从头下载。'))return
 try{
  await api({op:'clear_cache',id:editing,confirmed:true})
  $('policyPanel').close();notify(bt?'BT 目录已移至回收站':'已清理断点');await refresh()
 }catch(e){$('policyError').textContent=e.message}
}
for(const b of document.querySelectorAll('[data-dismiss]'))b.onclick=()=>b.closest('dialog').close()
async function showPriority(id){
 const info=await api({op:'bt_files',id})
 const frag=document.createDocumentFragment()
 $('priorityStatus').textContent=''
 for(const f of [{index:0,name:'自动调度'},...info.files]){
  const b=document.createElement('button')
  b.setAttribute('aria-pressed',f.index===info.priority)
  b.textContent=(f.index===info.priority?'✓　':'')+f.name+(f.index?'　'+bytes(f.done)+' / '+bytes(f.size):'')
  b.onclick=async()=>{
   try{
    await api({op:'priority',id,index:f.index})
    $('priorities').close();notify(f.index?'已优先下载 '+f.name:'已恢复自动调度')
    await refresh()
   }catch(e){$('priorityStatus').textContent=e.message}
  }
  frag.append(b)
 }
 $('priorityList').replaceChildren(frag)
 $('priorities').showModal()
}
function updatePlayback(now){
 $('previous').disabled=!now.previous
 $('next').disabled=!now.next
 $('previous').hidden=$('next').hidden=$('episodes').hidden=!(now.episodes>1)
 $('episodes').textContent='选集 '+now.episode+' / '+now.episodes
 $('remember').checked=now.remember
 $('autoplay').checked=now.autoplay
 $('playerPieces').innerHTML=pieceGraphic(now.pieces)
}
$('episodes').onclick=()=>chooseMedia(playing.job).catch(e=>notify(e.message))
for(const pref of ['remember','autoplay'])$(pref).onchange=()=>control(pref,$(pref).checked)
$('clearMemory').onclick=()=>{if(confirm('清除全部播放位置及参数，并关闭进度记忆？'))control('clear_memory')}

let libraryId=null, catalog=[], page=0, file=null, scanning=false, duplicatesOnly=false, lookup=0
const pageSize=30
function setView(library){
 $('libraryView').hidden=!library
 $('queueView').hidden=library
 $('toQueue').setAttribute('aria-pressed',!library)
 $('toLibrary').setAttribute('aria-pressed',library)
}
$('toQueue').onclick=()=>{setView(false);renderQueue()}
$('toLibrary').onclick=()=>showLibrary()
$('allFiles').onclick=()=>showLibrary()
$('duplicates').onclick=()=>showLibrary(null,!duplicatesOnly)
$('reloadFiles').onclick=()=>showLibrary(libraryId,duplicatesOnly,true)
async function showLibrary(id=null,duplicates=false,preserve=false){
 if(scanning)return
 scanning=true
 setView(true)
 libraryId=id
 $('allFiles').hidden=!id
 $('duplicates').disabled=$('reloadFiles').disabled=true
 $('libStatus').textContent=duplicates?'正在按大小分组，对候选文件逐个计算 SHA-256…':'正在读取本地文件…'
 if(!preserve){
  page=0;$('fileType').value='';$('fileSearch').value=''
 }
 try{
  const result=await api({op:'library',id,duplicates})
  catalog=result.files
  duplicatesOnly=duplicates
  $('duplicates').textContent=duplicates?'退出查重':'查找重复文件'
  $('libStatus').textContent=(duplicates?'下面的非空文件与至少一份其他文件 SHA-256 相同。未自动删除任何文件。':
   (id?'当前任务的文件':'仅显示下载完成且仍在原位置的文件'))+(result.missing?'　'+result.missing+' 项记录的文件已移走或无法读取。':'')
  renderFiles()
 }catch(e){$('libStatus').textContent=e.message}
 finally{scanning=false;$('duplicates').disabled=$('reloadFiles').disabled=false}
}
function renderFiles(){
 const q=query('fileSearch'),kind=$('fileType').value,sort=$('fileOrder').value
 const items=catalog.filter(f=>(!kind||f.category===kind)&&f.path.toLocaleLowerCase().includes(q))
 const pages=Math.ceil(items.length/pageSize)
 page=Math.max(0,Math.min(page,pages-1))
 items.sort((a,b)=>duplicatesOnly?a.sha256.localeCompare(b.sha256):sort==='name'?a.name.localeCompare(b.name,'zh-CN',{numeric:true}):b[sort]-a[sort])
 $('fileCount').textContent=items.length+' 份 · '+bytes(items.reduce((n,f)=>n+f.size,0))
 $('pages').hidden=pages<2
 $('prevPage').disabled=!page
 $('nextPage').disabled=page+1>=pages
 $('pageNo').textContent=(page+1)+' / '+pages
 const frag=document.createDocumentFragment()
 for(const f of items.slice(page*pageSize,(page+1)*pageSize)){
  const row=document.createElement('div')
  row.className='fileRow'
  row.innerHTML='<span class="tag">'+kinds[f.category]+'</span><div><b>'+esc(f.name)+'</b><small>'+bytes(f.size)+'　'+
    new Date(f.modified*1000).toLocaleString()+(f.sha256?'　SHA-256 '+f.sha256.slice(0,12)+'…':'')+'</small></div>'
  const actions=document.createElement('div')
  actions.className='group'
  const btn=(text,click)=>{
   const b=document.createElement('button');b.textContent=text;b.onclick=click;actions.append(b)
  }
  if(['video','audio'].includes(f.category))btn('播放',()=>playMedia(f.id,f.index).catch(e=>notify(e.message)))
  btn('管理',()=>fileDialog(f));row.append(actions);frag.append(row)
 }
 $('downloads').replaceChildren(frag)
 if(!items.length)$('downloads').textContent=duplicatesOnly?'未发现匹配的重复文件':'暂无匹配文件'
}
$('prevPage').onclick=()=>{page--;renderFiles()}
$('nextPage').onclick=()=>{page++;renderFiles()}
for(const id of ['fileSearch','fileType','fileOrder'])$(id).oninput=()=>{page=0;renderFiles()}
function fileDialog(f){
 file=f;lookup++
 $('renameTo').value=f.name.split('/').pop()
 $('filePath').textContent=f.path
 $('hashText').textContent=f.sha256||''
 $('copyHash').hidden=!f.sha256
 $('fileStatus').textContent=$('compare').value=''
 $('hash').disabled=false
 $('inspectApk').hidden=/\.(apk|xapk|apks|apkm)$/i.test(f.name)
 $('filePanel').showModal()
}
function fileRequest(op,extra={}){
 return api({op,id:file.id,name:file.name,revision:file.revision,...extra})
}
async function runFileAction(op,extra={}){
 const session=lookup
 const msg=$('fileStatus')
 try{
  if(op==='digest'){$('hash').disabled=true;msg.textContent='正在读取文件并计算 SHA-256…'}
  const result=await fileRequest(op,extra)
  if(session!==lookup)return
  if(op==='digest'){
   $('hashText').textContent=result.sha256;$('copyHash').hidden=false
   msg.textContent=result.matches===null?'已计算 SHA-256':result.matches?'校验通过，与预期值一致':'校验不匹配，请检查文件和来源'
  }else if(op==='inspect_apk'){
   $('renameTo').value=result.suggested
   msg.textContent='识别到 APK 格式。请核对新文件名，再点「确认改名」。'
  }else if(['rename','trash'].includes(op)){
   $('filePanel').close()
   await showLibrary(libraryId,duplicatesOnly,true)
   await refresh()
  }
 }catch(e){if(session===lookup)msg.textContent=e.message}
 finally{if(session===lookup)$('hash').disabled=false}
}
$('hash').onclick=()=>runFileAction('digest',{expected:$('compare').value.trim()})
$('showFile').onclick=()=>runFileAction('reveal')
$('inspectApk').onclick=()=>runFileAction('inspect_apk')
$('applyName').onclick=()=>runFileAction('rename',{new_name:$('renameTo').value.trim()})
$('trash').onclick=()=>{if(confirm('将「'+file.name+'」移至回收站？'))runFileAction('trash',{confirmed:true})}
async function copyText(text){
 try{await navigator.clipboard.writeText(text);$('fileStatus').textContent='已复制'}
 catch{$('fileStatus').textContent='无法写入剪贴板，请手动复制'}
}
$('copyHash').onclick=()=>copyText($('hashText').textContent)
$('copyFile').onclick=()=>copyText(file.path)
playerState();setInterval(playerState,1000)
refresh();setInterval(refresh,1000)
