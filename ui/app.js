'use strict'
const $=s=>document.querySelector(s)
const mobile=!!window.AnyTossHost
const host=window.chrome?.webview
const sysDark=matchMedia('(prefers-color-scheme: dark)')
const names=['传送','设备','任务','授权','设置']
const symbols=['send','devices','history','shield','adjust']
const skins=['swift','glass','md'], labels=['飞燕','液态玻璃','Material 3']
const modes=['跟随系统','浅色','深色']
function load(key,defaultValue) {
 try{return JSON.parse(localStorage.getItem(key)??'null')??defaultValue}catch{return defaultValue}
}
function save(key,value){
 try{localStorage.setItem(key,JSON.stringify(value))}
 catch{notify('此设备无法保存本地偏好')}
}
let skin=load('skin',0),scheme=load('scheme',0),peers=load('peers',[]),historyItems=load('tasks',[])
let advertise=load('advertise',true),localIP=load('localIP',''),localName='',localPin='',addresses=[],winMaximized=false
let page=0,modal='',lastModal='',selected=null,files=[],incoming=null,working=false,scanning=false,picking=false
let discovered=[],task=null,invite=null,entry=null,notice='',noticeTimer,lastTheme=null,remember=false
let manualHost='',manualPin='',lastSource='',receiveUntil=0,folderChosen=false,systemDark=null
let adapters={}
let pairs=[],continuous=false,background=load('background',false)
const paired=p=>pairs.find(other=>other.fingerprint===p?.fingerprint)
let updater={phase:'idle'},autoCheck=load('autoCheck',true),autoDownload=load('autoDownload',false)
let lastCheck=load('lastCheck',0),updateProgress=0
const hasUpdate=()=>['available','ready','downloading'].includes(updater.phase)
const updateBusy=()=>['checking','downloading','verifying'].includes(updater.phase)
function checkDue(){
 const elapsed=Date.now()-lastCheck
 if(!autoCheck||working||picking||document.hidden||updateBusy()||hasUpdate()||!updater.current)return
 if(elapsed>=0&&elapsed<86400000&&!load('pendingUpdate',false))return
 lastCheck=Date.now();save('lastCheck',lastCheck)
 send('updateCheck',{autoDownload})
}
const esc=v=>String(v??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))
const pinText=p=>(p||'').slice(0,16).match(/.{1,4}/g)?.join(' ')||''
const known=p=>!!p && (paired(p)||peers.some(other=>other.fingerprint===p.fingerprint && p.fingerprint.length===64))
const trustText=p=>paired(p)?'已配对':known(p)?'已记住':'待核对'
const endpoint=p=>p?esc(p.label):'选择接收设备'
function send(cmd,fields={}){
 const data={cmd,...fields}
 if(mobile)window.AnyTossHost.post(JSON.stringify(data))
 else if(host)host.postMessage(data)
 else if(cmd!=='appearance'&&cmd!=='init')notify('请通过随传客户端使用此功能')
}
function notify(message){
 notice=message
 const area=$('.msg')
 if(area)area.textContent=notice
 clearTimeout(noticeTimer)
 noticeTimer=setTimeout(()=>{notice='';if($('.msg'))$('.msg').textContent=''},3700)
}
function size(bytes){
 if(bytes==null)return ''
 if(bytes<1024)return bytes+' B'
 const unit=Math.min(3,Math.floor(Math.log2(bytes)/10))
 return (bytes/Math.pow(1024,unit)).toFixed(1)+' '+['B','KB','MB','GB'][unit]
}
function relativeTime(ts,fallback){
 if(!ts)return fallback||''
 const diff=Math.floor((Date.now()-ts)/1000)
 if(diff<0||diff>604800)return fallback||new Date(ts).toLocaleString('zh-CN',{hour12:false})
 if(diff<60)return '刚刚'
 if(diff<3600)return Math.floor(diff/60)+' 分钟前'
 if(diff<86400)return Math.floor(diff/3600)+' 小时前'
 return Math.floor(diff/86400)+' 天前'
}
function btn(cmd,html,cls='',opts={}){
 const attr=(opts.pressed===undefined?'':' aria-pressed="'+opts.pressed+'"')+(opts.disabled?' disabled':'')+
 (opts.label?' title="'+esc(opts.label)+'" aria-label="'+esc(opts.label)+'"':'')
 return '<button type="button" data-go="'+cmd+'" class="'+cls+'"'+attr+'>'+html+'</button>'
}
const iconBtn=(cmd,id,label,disabled=false)=>btn(cmd,ico(id,20),'icon-btn',{label,disabled})
const mainBtn=(cmd,label,id='',disabled=false)=>btn(cmd,(id?ico(id,17):'')+label,'primary',{disabled})
const secondary=(cmd,label,id='',disabled=false)=>btn(cmd,(id?ico(id,16):'')+label,'outline',{disabled})
const link=(cmd,label)=>btn(cmd,label+ico('right',15),'text')
const title=(name,actions='')=>'<div class="heading"><h1>'+name+'</h1><div class="actions">'+actions+'</div></div>'
const sub=(name,actions='')=>'<div class="spread"><h2>'+name+'</h2>'+actions+'</div>'
const blank=(id,text)=>'<div class="empty">'+ico(id,20)+esc(text)+'</div>'
const meta=t=>'<div class="meta">'+esc(t)+'</div>'
function line(id,name,info,action=''){
 const content='<div class="file-icon">'+ico(id,19)+'</div><div class="grow"><div class="name">'+esc(name)+'</div>'+meta(info)+'</div>'
 return action?btn(action,content+ico('right',16),'frow'):'<div class="frow">'+content+'</div>'
}
function deviceRow(p,cmd){
 const tag=typeof groupTag==='function'?groupTag(p.fingerprint):''
 return btn(cmd,device(p.label)+'<div class="grow"><div class="name">'+endpoint(p)+'</div>'+meta(p.host+' · '+trustText(p)+(tag?' · '+tag:''))+'</div>'+ico('right',15),'listrow',{pressed:selected?.fingerprint===p.fingerprint})
}
function candidates(){
 const list=[...pairs,...peers.filter(p=>!paired(p))]
 discovered.forEach(d=>{
  const i=list.findIndex(p=>p.fingerprint===d.fingerprint)
  if(i>=0)list[i]={...list[i],host:d.host,online:true}
  else list.unshift({...d,online:true})
 })
 if(selected){
  const i=list.findIndex(p=>p.fingerprint===selected.fingerprint)
  if(i<0)list.unshift(selected)
  else if(i>2){list.splice(i,1);list.unshift(selected)}
  else list[i]=selected
 }
 return list
}
function shortcuts(){
 const items=candidates().slice(0,3)
 if(!items.length)return '<div class="panel intro">'+device(mobile?'华硕 PC':'vivo X Fold5')+
 '<div class="grow"><h3>正在自动发现附近设备</h3>'+meta('两端连同一 Wi-Fi 并打开随传即可自动发现，无需先点「收文件」')+'</div>'+
 mainBtn('near','查找','scan',working)+'</div>'
 return '<div class="device-grid">'+items.map((p,i)=>{
  const active=selected?.fingerprint===p.fingerprint
  const online=p.online||discovered.some(d=>d.fingerprint===p.fingerprint)
  return btn('target:'+i,(active?'<span class="tick">'+ico('check',13)+'</span>':'')+device(p.label)+'<b>'+endpoint(p)+'</b><span class="sub">'+(online?'<i class="dot"></i>':'')+trustText(p)+'</span>','peer',{pressed:active,disabled:working})
 }).join('')+(items.length===3?'':btn('near','<span class="plusdisk">'+ico('plus',23)+'</span><b>附近设备</b><span class="sub">发现与刷新</span>','peer add',{disabled:working}))+'</div>'
}
function fileBox(){
 const chosen=files.length>0
 const name=chosen?(files.length===1?esc(files[0]):'已选择 '+files.length+' 个文件'):(mobile?'选择照片或文件':'拖放文件到这里')
 let label=selected?'将发送到 '+endpoint(selected):'支持一次选择多个文件'
 let actions='<div class="actions">'+(chosen?
    secondary('clear','移除','close',picking)+mainBtn(selected?'confirm':'near',selected?'发送':'选设备','send',picking):
    secondary('folder','文件夹','folder',picking)+mainBtn('pick',picking?'正在读取':'选择文件','plus',picking))+'</div>'
 return '<div class="hero">'+folder+'<div class="desc"><h3>'+name+'</h3><div class="small">'+label+'</div></div>'+actions+'</div>'
}
function codeGraphic(rows){
 if(!rows)return ''
 const side=rows.length
 let d=''
 rows.forEach((row,y)=>{
  for(const run of row.matchAll(/1+/g))d+='M'+run.index+' '+y+'h'+run[0].length+'v1h-'+run[0].length+'z'
 })
 return '<svg class="qr" role="img" aria-label="随传接收端连接码" viewBox="0 0 '+side+' '+side+'" shape-rendering="crispEdges"><rect width="100%" height="100%" fill="white"/><path d="'+d+'" fill="black"/></svg>'
}
function taskCard(){
 if(!task)return ''
 if(!working&&typeof liveInfo!=='undefined'&&liveInfo&&!task.name&&String(task.text||'').startsWith('实时协同已连接'))return ''
 return '<div class="panel transfer"><div class="spread"><h3>'+esc(task.text)+'</h3>'+
 (working?secondary('cancel','停止'):iconBtn('hide','close','收起结果'))+'</div>'+
 (task.name?meta((task.count>1?task.index+' / '+task.count+' · ':'')+task.name):'')+
 (task.pairCode&&working?'<p class="small">请在对方屏幕上核对本机指纹</p><code class="pin">'+pinText(task.pairCode)+'</code>':'')+
 (invite?'<div class="readout">'+codeGraphic(invite.qr)+'<div class="grow"><span class="small">本机地址 · '+esc(invite.host)+'</span><code class="pin">'+pinText(invite.code)+'</code>'+meta(invite.qr?'在对方点「连接码」识别，或手动核对指纹':'请当面核对指纹 · 每个文件单独确认')+'<div class="small" id="countdown"></div></div></div>':'')+
 collaborationStatus()+'<div id="meter"></div></div>'
}
function updateMeter(){
 const bar=$('#meter')
 if(!bar||!task?.progress||!working)return
 const p=task.progress,percent=Math.min(100,Math.floor(100*p.bytes/Math.max(p.total,1)))
 bar.innerHTML='<div class="track"><i style="width:'+percent+'%"></i></div>'+meta(percent+'% · '+size(p.bytes)+' / '+size(p.total)+' · '+size(p.speed)+'/s')
}
function recent(all=false){
 const list=historyItems.slice(0,all?100:3)
 return '<div class="recent">'+(all?'':sub('最近传输',link('page:2','查看全部')))+
 (list.length?list.map((item,n)=>btn('history:'+n,'<span class="file-icon">'+ico(item.received?'down':'send',18)+'</span><div class="grow"><div class="name">'+esc(item.name)+'</div>'+meta(relativeTime(item.ts,item.time)+' · '+size(item.size))+'</div><span class="state '+(item.ok?'ok':'waiting')+'">'+esc(item.state)+'</span>','frow',{label:item.name+' · '+item.time})).join(''):blank('history','完成的收发记录会显示在这里'))+'</div>'
}
function home(){
 return title('传送',secondary('inbox','收件箱','inbox',working)+secondary('receive','收文件','down',working))+
 (!working&&hasUpdate()?line('down','随传 '+updater.version,updater.text+' · 查看更新','updates'):'')+
 taskCard()+(!working?sub('发送到','<div class="destinations">'+btn('code',ico('scan',16)+'连接码','text')+btn('manual','手动连接','text')+link('page:1','全部设备')+'</div>')+
 '<div class="split-home">'+shortcuts()+fileBox()+'</div>'+collaborationBar()+
 (selected&&!paired(selected)?line('shield','与 '+selected.label+' 配对','双方核对指纹后，可互相识别设备','pairPrompt'):''):'')+recent()
}
function nearby(){
 const found=discovered.slice(0,3)
 return title('附近设备',secondary('home','返回'))+
 '<div class="map">'+[132,230,343,472].map(w=>'<i class="orbit" style="width:'+w+'px;height:'+w+'px"></i>').join('')+'<div class="me">'+bird(39)+'</div>'+
 found.map((p,i)=>btn('found:'+i,'<span class="orb">'+device(p.label)+'</span><span class="name">'+endpoint(p)+'</span>','node').replace('<button','<button style="left:'+[19,77,66][i]+'%;top:'+[38,25,78][i]+'%"')).join('')+
 (!found.length?'<div class="hint">'+(scanning?'正在主动搜索同一 Wi-Fi 下的随传设备…':'暂未发现设备 · 请确认两端在同一 Wi-Fi 且都打开了随传')+'</div>':'')+'</div>'+
 '<div class="spread"><span class="small">本机已自动在线 · '+esc(localIP||'未连局域网')+(localPin?' · 指纹 '+pinText(localPin):'')+'</span>'+secondary('scan',scanning?'搜索中':'重新搜索','scan',scanning)+'</div>'+
 (!mobile&&typeof firewallOk!=='undefined'&&firewallOk===false?line('warn','Windows 防火墙尚未放行局域网端口','点击一键放行 43821 / 43822 端口，让手机能发现并连接这台电脑','fixFirewall'):'')+
 '<div class="pair-list">'+discovered.map((p,i)=>deviceRow(p,'found:'+i)).join('')+'</div>'+btn('code',ico('scan',16)+'连接码','text')+btn('manual','使用地址和指纹连接','text')
}
function devices(){
 if(scanning||page===5)return nearby()
 let list=candidates(),p=selected||list[0]
 return title('设备',(!mobile?secondary('androidDevices','USB 与投屏','devices',working):'')+secondary('near','附近设备','scan',working))+
 (list.length?'<div class="master"><div class="list">'+list.map((t,i)=>deviceRow(t,'target:'+i)).join('')+'</div>'+
 '<div class="detail">'+device(p.label)+'<h3>'+endpoint(p)+'</h3>'+meta(p.host+' · '+(known(p)?'已记住，在线状态待确认':'尚未验证'))+'<code class="fingerprint">'+pinText(p.fingerprint)+'</code>'+
 '<div class="actions">'+mainBtn('use','发给这台设备','send',working)+
 (paired(p)?secondary('page:3','管理授权','shield'):secondary('pairPrompt','配对','shield',working))+'</div></div></div>':
 '<div class="panel">'+blank('devices','还没有记住的接收设备')+meta('首次发送时核对指纹并记住设备，下次可直接发送')+'</div>')+
 '<div class="panel">'+line('plus','手动连接','输入接收端地址与指纹','manual')+line('shield','管理信任','查看及移除已记住的接收端','page:3')+
 line('wifi','跨网络传送','使用已配对设备和自己的中继服务器','relay')+'</div>'
}
function permissions(){
 const single=peers.filter(p=>!paired(p))
 return title('授权')+sub('双向配对 · '+pairs.length)+
 '<div class="panel"><p class="small">配对仅用于核验设备身份，可为每台设备单独开启自动收件</p>'+
 (pairs.map((p,n)=>line('shield',p.label,(p.automatic?'自动接收':'逐项确认')+' · '+pinText(p.fingerprint),'manage:'+n)).join('')||blank('devices','在传送页选择设备并发起配对'))+'</div>'+
 sub('单向记住 · '+single.length)+'<div class="panel">'+meta('仅在发送时核验对方，不自动接收')+
 (single.map(p=>line('shield',p.label,p.host+' · '+pinText(p.fingerprint),'remove:'+peers.indexOf(p))).join('')||blank('shield','暂无单向记住的设备'))+'</div>'
}
function appearance(){
 return '<h2>设计风格</h2><div class="skins">'+skins.map((s,n)=>btn('skin:'+n,'<span class="swatch '+s+'"><i></i></span>'+labels[n],'skin',{pressed:n===skin})).join('')+
 '</div><h2>明暗模式</h2><div class="switcher">'+modes.map((m,n)=>btn('mode:'+n,m,'',{pressed:n===scheme})).join('')+'</div>'
}
function updatePanel(){
 const u=updater,ready=u.phase==='ready'
 const check=secondary('checkUpdate','检查更新','history',working||updateBusy())
 return '<div class="panel updates" id="updates">'+sub('软件更新',check)+
 meta('当前版本 '+(esc(u.current)||'…')+' · GitHub Releases')+
 (u.text?'<div role="status" class="update-state">'+esc(u.text)+(hasUpdate()?' · '+esc(u.version)+' · '+size(u.bytes):'')+'</div>':'')+
 (hasUpdate()&&u.notes?'<p class="small">'+esc(u.notes)+'</p>':'')+
 (u.phase==='downloading'?'<progress id="updateProgress" max="100" value="'+updateProgress+'"></progress>':'')+
 (ready||u.phase==='available'?mainBtn(ready?'installPrompt':'downloadUpdate',ready?'安装更新':'下载更新','down',working||picking||(ready&&files.length>0)):'')+
 (working||ready&&files.length?meta('请先完成传输或移除待发文件'):'')+
 '<label class="toggle switch-row"><span>每天自动检查更新</span><input type="checkbox" class="switch" id="autoCheck" '+(autoCheck?'checked':'')+'></label>'+
 (autoCheck?'<label class="toggle switch-row"><span>发现新版时自动下载</span><input type="checkbox" class="switch" id="autoDownload" '+(autoDownload?'checked':'')+'></label>':'')+
 meta(autoCheck?'应用打开时检查，安装前会请你确认':'已关闭自动检查，仍可手动检查更新')+
 (lastCheck?meta('上次检查 · '+relativeTime(lastCheck,new Date(lastCheck).toLocaleString('zh-CN',{hour12:false}))):'')+'</div>'
}
function settings(){
 return title('设置')+appearance()+
 updatePanel()+
 '<div class="panel">'+sub('本机连接',iconBtn('refresh','wifi','刷新本机地址',working))+meta(localName+' · 仅限局域网')+hostPicker()+
 '<label class="toggle switch-row"><span>允许附近设备发现本机</span><input id="advertise" class="switch" type="checkbox" '+(advertise?'checked ':'')+(working?'disabled':'')+'></label>'+
 meta('仅在局域网广播设备名与公钥指纹，关闭后仍可手动连接')+'</div>'+
 (mobile?'<div class="panel"><h3>后台传输</h3><label class="toggle switch-row"><span>离开页面后继续收发</span><input type="checkbox" class="switch" id="background" '+(background?'checked ':'')+(working?'disabled':'')+'></label>'+meta('任务期间通过通知保活，可随时从通知停止')+'</div>':'')+
 '<div class="panel">'+(mobile?line('shield','权限指引、存储与通知',typeof androidPermSummary==='function'?androidPermSummary():'无障碍控机、通知同步和共享目录','androidOptions'):line('adjust','Windows 设置与权限','防火墙放行、收件目录、开机启动和右键发送','windowsSettings'))+
 line('palette','界面语言',window.AnyTossI18n?.get()==='en'?'English · 切换为中文':'简体中文 · Switch to English','lang')+
 line('inbox',mobile?'打开收件箱并导出':'打开收件箱',mobile?'应用私有目录 · 卸载前请导出':inboxPath||'用户目录 / AnyToss / Inbox','inbox')+
 line('history','清理续传缓存','仅删除中断片段，不影响已保存文件','clearParts')+
 line('history','清空传输记录','保留所有收件箱文件','wipe')+'</div>'+meta('AnyToss · 随传 · MPL-2.0')+meta('源码 https://github.com/JY-Johnson/AnyToss')
}
function hostPicker(){
 return '<label class="formline" for="address">本机接收地址</label><select id="address" '+(working?'disabled':'')+'>'+
 addresses.map(h=>'<option '+(h===localIP?'selected ':'')+'value="'+esc(h)+'">'+esc(h)+(h==='127.0.0.1'?' · 仅本机':adapters[h]?' · '+esc(adapters[h].label):'')+'</option>').join('')+'</select>'
}
function content(){
 if(page===0)return home()
 if(page===1)return devices()
 if(page===2)return title('任务',secondary('inbox','收件箱','inbox',working))+taskCard()+recent(true)
 if(page===3)return permissions()
 if(page===4)return settings()
 return nearby()
}
function dialog(animate=false){
 if(!modal)return ''
 let heading='',body='',buttons='',wide=false
 const back=secondary('close','取消')
 const extra=collaborationDialog(back)
 if(extra){[heading,body,buttons,wide]=extra}
 else if(modal==='appearance'){
  heading='外观';body=appearance();buttons=mainBtn('close','完成')
 }else if(modal==='code'){
  heading='识别连接码'
  body='<p>请对方点「收文件」并开始接收。'+(mobile?'拍下屏幕上的完整二维码，或选择已有图片。':'选择对方屏幕上的二维码截图或照片。')+'</p>'+meta('仅在本机识别。选中设备后仍需核对指纹并确认发送。')
  buttons=secondary('codeImage','选择图片','folder',picking)+(mobile?mainBtn('photo','拍照识别','scan',picking):'')
 }else if(modal==='manual'){
  heading='手动连接'
  body='<p>在接收端打开「收文件」，输入其显示的信息。</p><label class="formline" for="host">接收端 IPv4</label><input id="host" autocomplete="off" maxlength="15" inputmode="decimal" placeholder="192.168.1.10" value="'+esc(manualHost)+'"><label class="formline" for="pin">16 位指纹</label><input id="pin" maxlength="24" autocapitalize="off" spellcheck="false" autocomplete="off" placeholder="0000 0000 0000 0000" value="'+esc(manualPin)+'">'
  if(usbTarget){heading='通过 USB 连接';body=meta('在手机上选择 127.0.0.1 并开始接收。')+body}
  buttons=back+mainBtn('connect','选择设备')
 }else if(modal==='receive'){
  heading='收文件'
  body=hostPicker()+'<p>'+(!localIP||localIP==='127.0.0.1'?'仅支持本机回环。连接无线网络后请刷新地址。':advertise?'等待期间，此网络中的其他设备能看到你的设备名和公开证书摘要。':'附近发现已关闭，可使用地址和指纹手动连接。')+'</p>'+
    '<label class="toggle"><input type="checkbox" id="continuous" '+(continuous?'checked':'')+'>连续接收 10 分钟</label>'+
    meta('默认等待一次，最长 120 秒。可接收配对请求。'+(mobile&&!background?'请保持前台。':''))+
    (pairs.some(p=>p.automatic)?meta('已允许自动接收 · '+pairs.filter(p=>p.automatic).map(p=>p.label).join('、')):'')+
    btn('refresh','刷新本机地址','text')
  buttons=back+mainBtn('listen','开始接收','down',!localIP)
 }else if(modal==='confirm'&&selected){
  heading='发送到 '+endpoint(selected)
  body='<p>'+esc(selected.host)+' · '+(known(selected)?'已记住，连接时将验证证书':'请在接收端核对以下指纹')+'</p><code class="pin">'+pinText(selected.fingerprint)+'</code>'+
    (!known(selected)?'<label class="toggle"><input type="checkbox" id="remember" '+(remember?'checked':'')+'>送达后记住这台接收设备</label>':'')+
    '<div class="file">'+files.map(n=>'<div class="name">'+esc(n)+'</div>').join('')+'</div>'+meta(folderChosen?'将整个文件夹（含子目录）打包为 ZIP 后发送。原始文件合计上限 2 GiB，接收端不会自动解压。':'共 '+files.length+' 项 · 对方确认后才发送正文'+(files.length>1?'。双方需使用新版，拒绝一项将停止本批后续文件。':''))
  buttons=back+mainBtn('send',known(selected)?'请求发送':'指纹一致，发送')
 }else if(modal==='pairPrompt'&&selected){
  heading='与 '+endpoint(selected)+' 配对？'
  body='<p>请对方开始接收，并当面核对对方显示的指纹。</p><code class="pin">'+pinText(selected.fingerprint)+'</code><p>下一步会显示本机指纹，请交给对方核对。配对不会自动发送文件。</p>'
  buttons=back+mainBtn('pair','核对并请求配对')
 }else if(modal==='manage'&&entry){
  heading=endpoint(entry)
  body='<p>'+esc(entry.host)+'</p><code class="pin">'+pinText(entry.fingerprint)+'</code><p>开启后，在你启动的接收窗口中，图片、音视频、TXT 和 PDF 累计 100 MiB 内可直接保存。其他文件仍需确认。仅按扩展名筛选，不会自动打开。</p>'+
   groupEditor()+secondary('removePair','解除本机配对','close')
  buttons=back+mainBtn('toggleAuto',entry.automatic?'恢复逐项确认':'允许自动接收')
 }else if(modal==='clearParts'){
  heading='清理续传缓存？';body='<p>正在等待续传的文件下次会从头开始。</p>';buttons=back+mainBtn('clearConfirmed','清理')
 }else if(modal==='offer'&&incoming?.kind==='pairOffer'){
  heading='配对请求'
  body='<p>'+esc(incoming.label)+' · '+esc(incoming.host)+'</p>'+meta('请与发送方屏幕上的本机指纹比对。')+'<code class="pin">'+pinText(incoming.fingerprint)+'</code><p>双方将保存设备身份，自动收件默认关闭。</p>'
  buttons=secondary('decline','拒绝')+mainBtn('accept','指纹一致，配对')
 }else if(modal==='offer'&&incoming){
  heading='接收这个文件？'
  body='<p>'+esc(lastSource)+'</p><div class="file"><div class="name">'+esc(incoming.name)+'</div>'+meta(size(incoming.size)+' · 本机收件箱')+'</div>'+
   meta('第 '+task.index+' / '+task.count+' 项 · 核对来源后再接收')+'<p class="fingerprint">SHA-256<br>'+esc(incoming.hash)+'</p>'
  buttons=secondary('decline','拒绝')+mainBtn('accept','接收')
 }else if(modal==='history'&&entry){
  heading=esc(entry.state)
  body='<div class="file"><div class="name">'+esc(entry.name)+'</div>'+meta(entry.time+' · '+size(entry.size))+'</div><p>'+esc(entry.text)+'</p>'+meta(entry.peer||'')+
   (entry.hash?'<p class="fingerprint">SHA-256<br>'+esc(entry.hash)+'</p>':'')
  buttons=mainBtn('close','完成')
 }else if(modal==='remove'&&entry){
  heading='移除这台设备？'
  body='<p>'+endpoint(entry)+' · '+esc(entry.host)+'</p><code class="fingerprint">'+esc(entry.fingerprint)+'</code><p>下次发送需重新核对指纹。不会删除已接收文件。</p>'
  buttons=back+mainBtn('forget','移除')
 }else if(modal==='installPrompt'){
  heading='安装随传 '+esc(updater.version)+'？'
  body='<p>'+esc(updater.notes)+'</p>'+meta(mobile?'将打开系统安装器。请确认安装来源和版本。':'随传会退出并重启，原版会保留在相邻的备份目录。')
  buttons=back+mainBtn('installUpdate',mobile?'继续安装':'更新并重启')
 }else if(modal==='wipe'){
  heading='清空传输记录？';body='<p>收件箱中的文件会保留。</p>';buttons=back+mainBtn('wipeNow','清空')
 }else return ''
 return '<div class="sheet-wrap'+(animate?' entering':'')+'"><section role="dialog" class="sheet'+(wide?' sheet-wide':'')+'" aria-modal="true" aria-labelledby="prompt"><div class="spread"><h2 id="prompt">'+heading+'</h2>'+
  (modal==='offer'||modal==='capOffer'?'':iconBtn('close','close','关闭'))+'</div><div class="sheet-body">'+body+'</div><div class="actions">'+buttons+'</div></section></div>'
}
function applyTheme(){
 const app=$('.app')
 if(!app){draw();return}
 window.LiquidGlass?.capture()
 const dark=scheme===2||(scheme===0&&(systemDark??sysDark.matches))
 if(dark!==lastTheme){lastTheme=dark;send('appearance',{dark})}
 skins.forEach((s,i)=>app.classList.toggle(s,i===skin))
 app.classList.toggle('night',dark)
 document.querySelectorAll('[data-go^="skin:"]').forEach(b=>b.setAttribute('aria-pressed',String(Number(b.dataset.go.split(':')[1])===skin)))
 document.querySelectorAll('[data-go^="mode:"]').forEach(b=>b.setAttribute('aria-pressed',String(Number(b.dataset.go.split(':')[1])===scheme)))
 window.LiquidGlass?.sync()
}
function draw(reset=false){
 window.LiquidGlass?.capture()
 const focused=document.activeElement,focus=focused?.dataset?.go,oldScroll=reset?0:$('.main')?.scrollTop||0
 const scrollSheet=$('.sheet-body')?.scrollTop||0
 const edit=focused?.matches('.sheet input:not([type=checkbox]),.sheet textarea')?[focused.id,focused.selectionStart,focused.selectionEnd]:null
 const dark=scheme===2||(scheme===0&&(systemDark??sysDark.matches))
 if(dark!==lastTheme){lastTheme=dark;send('appearance',{dark})}
 const animateModal=Boolean(modal&&modal!==lastModal)
 lastModal=modal
 serial=0
 $('#stage').innerHTML='<div class="app '+skins[skin]+(dark?' night':'')+(mobile?' android':'')+'">'+
 '<header class="topbar'+(host&&!mobile?' desktop-chrome':'')+'" '+(modal?'inert':'')+'><div class="brand">'+bird(31)+'AnyToss <span>随传</span></div><div class="actions">'+
 (working?btn('home','进行中','text'):btn('near',ico('wifi',17)+'附近','text'))+
 iconBtn('appearance','palette','切换设计风格')+
 (host&&!mobile?'<span class="win-sep" aria-hidden="true"></span><div class="win-controls">'+
  '<button type="button" class="win-btn" data-go="winMin" title="最小化到托盘" aria-label="最小化"><svg width="12" height="12" viewBox="0 0 12 12"><path d="M2 6h8" stroke="currentColor" stroke-width="1.3" stroke-linecap="round"/></svg></button>'+
  '<button type="button" class="win-btn" data-go="winMax" title="'+(winMaximized?'还原':'最大化')+'" aria-label="'+(winMaximized?'还原':'最大化')+'"><svg width="12" height="12" viewBox="0 0 12 12">'+(winMaximized?'<path d="M3.5 4.5h5v5h-5zM4.8 4.5V2.8h4.4v4.4H8.5" fill="none" stroke="currentColor" stroke-width="1.2"/>':'<rect x="2.2" y="2.2" width="7.6" height="7.6" rx="1.2" fill="none" stroke="currentColor" stroke-width="1.25"/>')+'</svg></button>'+
  '<button type="button" class="win-btn win-close" data-go="winClose" title="关闭" aria-label="关闭"><svg width="12" height="12" viewBox="0 0 12 12"><path d="M2.6 2.6l6.8 6.8M9.4 2.6l-6.8 6.8" stroke="currentColor" stroke-width="1.35" stroke-linecap="round"/></svg></button>'+
  '</div>':'')+
 '</div></header>'+
 '<div class="frame" '+(modal?'inert':'')+'><nav aria-label="应用导航">'+names.map((name,i)=>(i===4?'<div class="spacer"></div>':'')+btn('page:'+i,'<span class="nav-ico">'+ico(symbols[i],20)+'</span><span class="nav-lbl">'+name+'</span>','nav',{pressed:page===i||(i===1&&page===5)})).join('')+
 '<div class="local"><strong>'+esc(localName||'本机')+'</strong><span class="small">'+ico('shield',14)+'端到端加密</span></div></nav>'+
 '<div class="main"><div class="content">'+content()+'</div></div></div>'+dialog(animateModal)+'<div role="status" class="msg">'+esc(notice)+'</div></div>'
 if(window.AnyTossI18n)window.AnyTossI18n.apply($('#stage'))
 $('.main').scrollTop=oldScroll
 if($('.sheet-body'))$('.sheet-body').scrollTop=scrollSheet
 if(edit&&$('#'+edit[0])){
  const field=$('#'+edit[0]);field.focus({preventScroll:true});field.setSelectionRange(edit[1],edit[2])
 }else if(focus){
  const el=[...document.querySelectorAll(modal?'.sheet button':'button')].find(b=>b.dataset.go===focus)
  ;(el||$('.sheet button'))?.focus({preventScroll:true})
 }
 updateMeter()
 countdown()
 window.LiquidGlass?.sync()
}
function countdown(){
 const el=$('#countdown')
 if(el)el.textContent='等待连接 · '+Math.max(0,Math.ceil((receiveUntil-Date.now())/1000))+' 秒'
}
let clock
function stopDiscovery(){
 if(scanning){scanning=false;send('stopScan')}
}
function scan(){
 if(working)return
 scanning=true;page=5;send('scan')
}
function start(received,pairing=false){
 stopDiscovery();modal='';working=true;page=0;lastSource='';if(typeof groupStates!=='undefined')groupStates={}
 task={received,direct:!received&&!pairing,text:'准备连接…',name:'',count:1,index:1,delivered:0,peer:received?'':selected.label}
 draw(true)
 if(received)send('receive',{host:localIP,advertise,continuous,background})
 else send(pairing?'pair':'send',destination(selected))
}
function activate(cmd){
 const [id,param]=cmd.split(':'),n=Number(param)
 if(collaborationAction(id,n,param))return
 if(['pairPrompt','pair','manage','toggleAuto','removePair','clearParts','clearConfirmed'].includes(id)&&(working||picking))return notify('请先完成当前任务')
 if(picking&&['code','receive','listen','confirm','send','photo','codeImage'].includes(id))return notify('正在读取，请稍候')
 if(['near','scan','send','listen','pick','confirm','manual','receive','use','target','found','inbox','remove'].includes(id)&&working){
  notify('请先完成当前任务');return
 }
 let reset=false
 switch(id){
  case 'winMin':case 'winMax':case 'winClose':send(id);return
  case 'updates':page=4;draw(true);$('#updates').scrollIntoView();return
  case 'checkUpdate':
   if(!working&&!updateBusy()){lastCheck=Date.now();save('lastCheck',lastCheck);send('updateCheck')}
   return
  case 'downloadUpdate':if(!working&&updater.phase==='available')send('updateDownload');return
  case 'installPrompt':if(!working&&!picking&&!files.length&&updater.phase==='ready')modal=id;break
  case 'installUpdate':
   if(modal==='installPrompt'&&!working&&!picking&&!files.length&&updater.phase==='ready')send('updateInstall')
   modal='';break
  case 'home':case 'page':stopDiscovery();modal='';page=id==='home'?0:n;reset=true;break
  case 'near':case 'scan':scan();reset=true;break
  case 'code':if(working)return;stopDiscovery();modal=id;break
  case 'photo':case 'codeImage':if(!working&&modal==='code')send(id);return
  case 'found':case 'target':
   selected=(id==='found'?discovered:candidates())[n]
   remember=false
   if(id==='found'){stopDiscovery();page=0;reset=true}
   break
  case 'use':selected=selected||candidates()[0];page=0;reset=true;break
  case 'pairPrompt':selected=selected||candidates()[0];modal=id;break
  case 'pair':if(selected&&modal==='pairPrompt')start(false,true);return
  case 'manage':entry=pairs[n];modal=id;break
  case 'toggleAuto':send('pairPermission',{pin:entry.fingerprint,enabled:!entry.automatic});modal='';break
  case 'removePair':modal='remove';break
  case 'clearConfirmed':send('clearParts');modal='';break
  case 'remove':entry=peers[n];modal='remove';break
  case 'forget':
   if(paired(entry))send('unpair',{pin:entry.fingerprint})
   peers=peers.filter(p=>p.fingerprint!==entry.fingerprint)
   if(selected?.fingerprint===entry.fingerprint)selected=null
   save('peers',peers);modal='';break
  case 'history':entry=historyItems[n];modal='history';break
  case 'wipeNow':historyItems=[];save('tasks',historyItems);modal='';break
  case 'close':modal='';break
  case 'hide':if(!working)task=null;break
  case 'skin':skin=n;save('skin',skin);applyTheme();return
  case 'mode':scheme=n;save('scheme',scheme);applyTheme();return
  case 'manual':stopDiscovery();usbTarget=null;manualHost=selected?.host||'';manualPin='';modal=id;break
  case 'connect':{
   const address=manualHost.trim(),code=manualPin.replace(/[ -]/g,'').toLowerCase()
   if(!/^\d{1,3}(\.\d{1,3}){3}$/.test(address)||address.split('.').some(s=>Number(s)>255))return notify('请输入完整的 IPv4 地址')
   if(!/^[0-9a-f]{16}$/.test(code))return notify('请输入接收端显示的 16 位十六进制指纹')
   selected={...(usbTarget&&address===usbTarget.host?usbTarget:{host:address,label:address}),fingerprint:code};usbTarget=null;remember=false;manualPin='';modal='';page=0;reset=true;break
  }
  case 'pick':case 'inbox':case 'clear':case 'folder':if(!working&&!picking)send(id);return
  case 'refresh':send('init');return
  case 'receive':continuous=false;modal=id;send('init');break
  case 'confirm':if(!selected||!files.length)return;remember=false;modal=id;break
  case 'send':if(!picking&&selected&&files.length)start(false);return
  case 'listen':if(localIP)start(true);return
  case 'cancel':send('cancel');return
  case 'decline':case 'accept':
   if(incoming)send('answer',{id:incoming.id,accept:id==='accept'})
   incoming=null;modal='';break
  default:modal=id
 }
 draw(reset)
}
function record(m){
 if(!task)task={received:true,text:'',name:'',count:1,index:1,delivered:0,peer:lastSource||''}
 const state={SAVED:'已保存',DELIVERED:'已送达',REFUSED:'已拒绝',UNCONFIRMED:'待核验',SAVED_ACK_FAILED:'已保存，回执失败'}[m.state]||'未完成'
 const ok=['SAVED','DELIVERED'].includes(m.state)
 historyItems.unshift({name:m.file||task.name||'传输',state,ok,size:m.size,hash:m.hash,received:task.received,
  text:m.text,ts:Date.now(),time:new Date().toLocaleString('zh-CN',{hour12:false}),peer:m.peer||(task.received?lastSource:task.peer)})
 historyItems=historyItems.slice(0,100);save('tasks',historyItems)
 task.text=m.text
 task.progress=null
 if(m.state==='DELIVERED'&&!task.received&&!m.textOnly&&m.kind!=='groupResult'){
  files.shift()
  task.delivered++
  if(!files.length)folderChosen=false
 }
 if(m.state==='DELIVERED'&&task.direct&&!selected?.port&&selected?.fingerprint.length===64&&!paired(selected)&&(remember||known(selected))){
  peers=[{...selected},...peers.filter(p=>p.fingerprint!==selected.fingerprint)].slice(0,50);save('peers',peers)
 }
}
window.onHost=m=>{
 if(collaborationEvent(m)){draw();return}
 switch(m.kind){
  case 'updateProgress':
   updateProgress=Math.floor(100*m.bytes/m.total)
   if($('#updateProgress'))$('#updateProgress').value=updateProgress
   return
  case 'update':
   updater=m
   if(m.phase==='current'||m.phase==='failed'||hasUpdate())save('pendingUpdate',hasUpdate())
   if(m.phase!=='downloading')updateProgress=0
   if(m.phase==='idle')checkDue()
   if(page!==4&&page!==0||modal||working)return
   break
  case 'winState':winMaximized=!!m.maximized;break
  case 'systemTheme':systemDark=m.dark;applyTheme();return
  case 'adapters':adapters=m.hints;return
  case 'init':
   addresses=m.hosts.slice().sort((a,b)=>(adapters[a]?.rank??3)-(adapters[b]?.rank??3));localName=m.name
   if(m.pin)localPin=m.pin
   if(!addresses.includes(localIP))localIP=addresses[0]||''
   send('presence',{enabled:true,advertise})
   break
  case 'notice':return notify(m.text)
  case 'picking':picking=true;break
  case 'picked':picking=false;break
  case 'codePeer':
   if(working)return
   stopDiscovery();selected={host:m.host,label:m.label,fingerprint:m.fingerprint}
   page=0;modal='';remember=false;notify('已选中 '+m.label+'，发送前请核对指纹');draw(true);return
  case 'chosen':
   if(working)return
   files=m.names;folderChosen=!!m.folder
   if(files.length){page=0;stopDiscovery();modal='';task=null}
   break
  case 'verified':
   if(selected&&m.fingerprint.startsWith(selected.fingerprint))selected={...selected,fingerprint:m.fingerprint}
   break
  case 'found':{
   const idx=discovered.findIndex(p=>p.fingerprint===m.peer.fingerprint||p.host===m.peer.host)
   const item={...m.peer,online:true}
   if(idx>=0)discovered[idx]=item
   else discovered.push(item)
   if(!selected)selected=item
   break
  }
  case 'scanned':scanning=false;break
  case 'pairs':pairs=m.list;break
  case 'background':background=m.enabled;save('background',background);if(!background)notify('请允许通知后再启用后台传输');break
  case 'pairCode':if(!task)task={received:false,text:'正在配对',name:'',count:1,index:1,delivered:0,peer:''};task.pairCode=m.code;break
  case 'paired':
   if(!task)task={received:true,text:'',name:'',count:1,index:1,delivered:0,peer:m.label}
   task.text='已和 '+m.label+' 配对'
   if(!task.received)selected={host:m.host,label:m.label,fingerprint:m.fingerprint,port:selected?.port}
   notify(task.text);break
  case 'sender':lastSource=(paired(m)?.label||m.label)+' · '+m.host+' · '+(paired(m)?'已配对':'未配对')+' · '+pinText(m.fingerprint);break
  case 'ready':if(!task)task={received:true,text:'',name:'',count:1,index:1,delivered:0,peer:''};invite=m;receiveUntil=Date.now()+(m.wait||120000);task.name='';task.progress=null;task.text=m.continuous?'限时接收中':'等待对方连接';clearInterval(clock);clock=setInterval(countdown,1000);break
  case 'collabOffer':case 'pairOffer':case 'offer':if(!task)task={received:true,text:'收到新请求',name:m.name||'',count:1,index:1,delivered:0,peer:lastSource||''};clearTimeout(noticeTimer);notice='';incoming=m;modal='offer';break
  case 'dismiss':incoming=null;if(modal==='offer')modal='';if(!working&&task?.text==='收到新请求')task=null;break
  case 'item':if(!task)task={received:true,text:'正在接收',name:'',count:1,index:1,delivered:0,peer:lastSource||''};Object.assign(task,{name:m.name,index:m.index,count:m.count,progress:null});break
  case 'status':
   if(!task)task={received:true,text:'',name:'',count:1,index:1,delivered:0,peer:lastSource||''}
   if(invite){lastSource=m.text;invite=null;clearInterval(clock)}
   task.text=m.text;task.progress=null;break
  case 'progress':if(!task)task={received:true,text:'传输中',name:'',count:1,index:1,delivered:0,peer:lastSource||''};task.progress=m;updateMeter();return
  case 'result':record(m);break
  case 'error':
   if(!task)task={received:false}
   record(m)
   if(typeof collabReturnModal!=='undefined'&&collabReturnModal==='shareBrowse'){
    sharedError=m.text||'远程文件操作未完成'
    collabReturnModal=''
    modal='shareBrowse'
   }
   break
  case 'idle':
   working=false;invite=incoming=null;clearInterval(clock)
   if(modal==='offer')modal=''
   if(typeof collabReturnModal!=='undefined'&&collabReturnModal==='shareBrowse'){
    collabReturnModal=''
    modal='shareBrowse'
   }
   if(task?.delivered&&files.length)task.text+='。已送达 '+task.delivered+' 项，保留 '+files.length+' 项待处理'
   break
  default:return
 }
 draw()
}
window.appBack=()=>{
 if(modal){activate(modal==='offer'?'decline':modal==='capOffer'?'answerCap:deny':'close');return true}
 if(page!==0){activate('home');return true}
 if(working){notify('请先停止或完成当前任务');return true}
 return false
}
document.addEventListener('mousedown',e=>{
 if(!host||mobile||e.button!==0)return
 const bar=e.target.closest('.topbar.desktop-chrome')
 if(bar&&!e.target.closest('button,input,select,a'))send('winDrag')
})
document.addEventListener('dblclick',e=>{
 if(!host||mobile)return
 const bar=e.target.closest('.topbar.desktop-chrome')
 if(bar&&!e.target.closest('button,input,select,a'))send('winMax')
})
document.addEventListener('click',e=>{
 const button=e.target.closest('[data-go]')
 if(button)activate(button.dataset.go)
 else if(e.target.classList.contains('sheet-wrap')&&modal!=='offer'&&modal!=='capOffer')activate('close')
})
document.addEventListener('input',e=>{
 if(e.target.id==='host')manualHost=e.target.value
 if(e.target.id==='pin')manualPin=e.target.value
})
document.addEventListener('change',e=>{
 if(e.target.id==='continuous')continuous=e.target.checked
 if(e.target.id==='background'){
  if(e.target.checked)send('enableBackground')
  else{background=false;save('background',false)}
 }
 if(e.target.id==='autoCheck'){autoCheck=e.target.checked;save('autoCheck',autoCheck);draw();checkDue()}
 if(e.target.id==='autoDownload'){autoDownload=e.target.checked;save('autoDownload',autoDownload)}
 if(e.target.id==='address'){localIP=e.target.value;save('localIP',localIP);draw()}
 if(e.target.id==='remember')remember=e.target.checked
 if(e.target.id==='advertise'){advertise=e.target.checked;save('advertise',advertise);send('presence',{enabled:true,advertise})}
})
document.addEventListener('keydown',e=>{
 if(e.key==='Escape')window.appBack()
 if(e.key==='Tab'&&modal){
  const inputs=[...document.querySelectorAll('.sheet button:not(:disabled),.sheet input,.sheet select,.sheet textarea')]
  if(e.shiftKey&&document.activeElement===inputs[0]){e.preventDefault();inputs[inputs.length-1].focus()}
  else if(!e.shiftKey&&document.activeElement===inputs[inputs.length-1]){e.preventDefault();inputs[0].focus()}
 }
})
document.addEventListener('dragover',e=>{e.preventDefault();if(host&&!modal&&!working)$('.hero')?.classList.add('dragging')})
document.addEventListener('dragleave',()=>$('.hero')?.classList.remove('dragging'))
document.addEventListener('drop',e=>{
 e.preventDefault();$('.hero')?.classList.remove('dragging')
 if(!host||modal||working||page!==0)return
 const list=Array.from(e.dataTransfer.files)
 if(!list.length||list.length>100)return notify('请选择 1 至 100 个文件')
 if(host.postMessageWithAdditionalObjects)host.postMessageWithAdditionalObjects({cmd:'drop'},list)
 else notify('当前系统请使用选择文件按钮')
})
sysDark.addListener(()=>applyTheme())
if(host)host.addEventListener('message',e=>window.onHost(e.data))
draw()
send('init')
send('updateStatus')
document.addEventListener('visibilitychange',checkDue)
setInterval(checkDue,3600000)
