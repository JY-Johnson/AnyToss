'use strict'
function readPref(key,fallback){
 try{return JSON.parse(localStorage.getItem(key)??'null')??fallback}catch{return fallback}
}
let usbTarget=null,inboxPath='',draftText='',receivedText=''
let groupPins=[],groupStates={},sharedList=[],sharedPin='',sharedTarget=null
let relayHost=readPref('relayHost',''),relayRoom='',relayPeer=''
let deviceGroups=readPref('deviceGroups',{})

function destination(peer){
 return {host:peer.host,pin:peer.fingerprint,...(peer.port?{port:peer.port}:{})}
}

function groupTag(pin){
 return (pin&&deviceGroups[pin])||''
}

function setGroupTag(pin,tag){
 const clean=String(tag||'').trim().slice(0,24)
 if(clean)deviceGroups[pin]=clean
 else delete deviceGroups[pin]
 save('deviceGroups',deviceGroups)
}

function randomRoom(){
 const bytes=new Uint8Array(16)
 crypto.getRandomValues(bytes)
 return Array.from(bytes,b=>b.toString(16).padStart(2,'0')).join('')
}

function collaborationBar(){
 let html='<div class="actions tools">'
 html+=secondary('compose','发文字 / 剪贴板','doc',working)
 if(files.length&&!folderChosen&&pairs.length>1)
  html+=secondary('group','群发 ('+pairs.length+')','devices',working)
 if(selected&&paired(selected))
  html+=secondary('shareBrowse','共享目录','folder',working)
 if(selected?.port)
  html+='<span class="badge">USB 通道 · '+esc(selected.label)+'</span>'
 html+='</div>'
 if(receivedText){
  html+='<div class="panel"><div class="spread"><h3>收到的文字</h3><div class="actions">'+
   secondary('copyReceived','复制','check')+iconBtn('clearReceived','close','收起')+
   '</div></div><p class="terminal">'+esc(receivedText)+'</p></div>'
 }
 return html
}

function collaborationStatus(){
 const entries=Object.values(groupStates)
 if(!entries.length)return ''
 return '<div class="pair-list">'+entries.map(item=>'<div class="frow"><div class="grow"><div class="name">'+
  esc(item.peer)+'</div>'+meta(item.text)+'</div><span class="state '+(item.ok?'ok':'waiting')+'">'+
  esc(item.state||'进行中')+'</span></div>').join('')+'</div>'
}

function groupEditor(){
 if(!entry)return ''
 const current=groupTag(entry.fingerprint)
 const presets=['常用','办公','测试机']
 return '<label class="formline" for="devGroup">设备分组（仅本机分类）</label>'+
  '<input id="devGroup" maxlength="24" autocomplete="off" placeholder="例如：办公、测试机" value="'+esc(current)+'">'+
  '<div class="actions tools">'+presets.map((t,i)=>btn('presetGroup:'+i,t,'text')).join('')+
  (current?btn('presetGroup:-1','清除分组','text'):'')+'</div>'
}

function collaborationDialog(back){
 if(modal==='offer'&&incoming?.kind==='collabOffer'){
  const label={list:'查看只读共享目录列表',get:'下载共享文件：'+(incoming.entry||''),sync:'同步共享目录顶层文件'}[incoming.action]||incoming.action
  return ['共享目录请求',
   '<p>'+esc(incoming.peer)+' 请求 '+esc(label)+'</p>'+
   meta('本次确认仅对当前请求生效。不会访问子目录或隐藏文件。')+
   '<p class="fingerprint">SHA-256<br>'+esc(incoming.fingerprint)+'</p>',
   secondary('decline','拒绝')+mainBtn('accept','允许本次请求')]
 }
 if(modal==='compose'){
  const target=selected?endpoint(selected):'请先选择接收设备'
  return ['发送文字或链接',
   '<p>目标设备 · '+target+'</p>'+
   '<label class="formline" for="draftText">文字或链接（1–16384 字）</label>'+
   '<textarea id="draftText" rows="5" maxlength="16384" placeholder="粘贴或输入文字、网址…">'+esc(draftText)+'</textarea>'+
   '<div class="spread">'+meta(draftText.length+' / 16384 字符 · 作为加密文件发送，对方确认后保存')+
   secondary('clipboardRead','读取剪贴板','doc')+'</div>',
   back+mainBtn('sendDraft','发送文字','send',!selected||!draftText.trim())]
 }
 if(modal==='group'){
  const list=pairs.map((p,i)=>{
   const checked=groupPins.includes(p.fingerprint)
   const tag=groupTag(p.fingerprint)
   return '<label class="toggle"><input type="checkbox" class="groupTarget" data-pin="'+esc(p.fingerprint)+'" '+(checked?'checked':'')+'>'+
    '<span class="grow"><strong>'+esc(p.label)+'</strong>'+(tag?' · '+esc(tag):'')+'<br><span class="small">'+esc(p.host)+'</span></span></label>'
  }).join('')
  return ['群发到多台已配对设备',
   '<p>已选 '+files.length+' 个文件。将并行发送到所选设备，每台独立确认并显示各自回执。</p>'+
   '<div class="panel">'+(list||blank('devices','请先配对至少一台设备'))+'</div>',
   back+mainBtn('sendGroup','发送给 '+groupPins.length+' 台设备','send',!groupPins.length||!files.length)]
 }
 if(modal==='shareBrowse'){
  const peer=sharedTarget||pairs.find(p=>p.fingerprint===selected?.fingerprint)||pairs[0]
  if(!peer)return ['共享目录','<p>请先完成双向配对，再浏览对方已开启的只读共享目录。</p>',mainBtn('close','完成')]
  sharedTarget=peer
  const rows=sharedList.length?sharedList.map((name,i)=>line('doc',name,'点击下载到本机收件箱','collabGet:'+i)).join('')
   :blank('folder','点击「刷新列表」向对方请求查看共享目录')
  return ['共享目录 · '+endpoint(peer),
   '<p>对方需开启接收窗口并确认本次请求。同步仅拉取顶层文件，同名内容变化时保留两份。</p>'+
   '<div class="actions tools">'+secondary('collabList','刷新列表','scan',working)+
   secondary('collabSync','同步全部','down',working)+'</div>'+
   '<div class="panel">'+rows+'</div>',
   mainBtn('close','完成')]
 }
 if(modal==='relay'){
  if(!pairs.length)return ['跨网络传送','<p>跨网络中继仅支持已完成双向配对的设备。请先在局域网完成配对。</p>',mainBtn('close','完成')]
  const peer=pairs.find(p=>p.fingerprint===relayPeer)||pairs.find(p=>p.fingerprint===selected?.fingerprint)||pairs[0]
  relayPeer=peer.fingerprint
  if(!relayRoom)relayRoom=randomRoom()
  return ['跨网络传送（自部署中继）',
   '<p>外层 TLS 仅连接你自己的中继服务器，内层为已配对设备的端到端加密传输，中继无法读取内容。</p>'+
   '<label class="formline" for="relayPeer">已配对设备</label>'+
   '<select id="relayPeer">'+pairs.map(p=>'<option value="'+esc(p.fingerprint)+'" '+(p.fingerprint===relayPeer?'selected':'')+'>'+esc(p.label)+' · '+pinText(p.fingerprint)+'</option>').join('')+'</select>'+
   '<label class="formline" for="relayHost">中继服务器（域名:端口）</label>'+
   '<input id="relayHost" autocomplete="off" placeholder="relay.example.org:4433" value="'+esc(relayHost)+'">'+
   '<label class="formline" for="relayRoom">一次性 32 位房间码</label>'+
   '<input id="relayRoom" autocomplete="off" spellcheck="false" maxlength="32" value="'+esc(relayRoom)+'">'+
   '<div class="actions tools">'+secondary('genRoom','换一个房间码','history')+secondary('copyRoom','复制房间码','doc')+'</div>'+
   meta(files.length&&!folderChosen?'当前已选 '+files.length+' 个普通文件，可作为发送方。':'若要发送，请先在传送页选择普通文件；直接作为接收方无需选文件。'),
   back+secondary('startRelayReceive','跨网接收','down',working)+mainBtn('startRelaySend','跨网发送','send',working||!files.length||folderChosen)]
 }
 return null
}

function collaborationAction(id,n){
 if(['windowsSettings','androidDevices','androidOptions'].includes(id)){
  if(working)notify('请先完成当前任务')
  else send(id)
  return true
 }
 if(id==='lang'){
  if(window.AnyTossI18n){window.AnyTossI18n.toggle();draw()}
  return true
 }
 if(id==='compose'){
  if(working)return notify('请先完成当前任务'),true
  modal='compose';draw();return true
 }
 if(id==='clipboardRead'){
  send('clipboardRead');return true
 }
 if(id==='copyReceived'){
  if(receivedText)send('clipboardWrite',{text:receivedText})
  return true
 }
 if(id==='clearReceived'){
  receivedText='';draw();return true
 }
 if(id==='sendDraft'){
  if(working||!selected)return notify('请先选择接收设备'),true
  const text=draftText
  if(!text.trim()||text.length>16384)return notify('请输入 1 至 16384 个字符'),true
  stopDiscovery();modal='';working=true;page=0;lastSource='';groupStates={}
  task={received:false,direct:false,text:'正在发送文字…',name:'AnyToss-文字.txt',count:1,index:1,delivered:0,peer:selected.label}
  draw(true)
  send('sendText',{...destination(selected),text})
  return true
 }
 if(id==='group'){
  if(working)return notify('请先完成当前任务'),true
  if(!files.length||folderChosen)return notify('群发请先选择普通文件'),true
  groupPins=pairs.map(p=>p.fingerprint)
  modal='group';draw();return true
 }
 if(id==='sendGroup'){
  if(working||!groupPins.length||!files.length)return true
  const targets=pairs.filter(p=>groupPins.includes(p.fingerprint)).map(p=>({host:p.host,pin:p.fingerprint,label:p.label}))
  if(!targets.length)return notify('请至少选择一台已配对设备'),true
  stopDiscovery();modal='';working=true;page=0;lastSource=''
  groupStates={}
  targets.forEach(t=>{groupStates[t.pin]={peer:t.label,state:'等待中',text:'正在连接…',ok:false}})
  task={received:false,direct:false,text:'正在群发给 '+targets.length+' 台设备…',name:files[0],count:files.length,index:1,delivered:0,peer:targets.length+' 台设备'}
  draw(true)
  send('sendMany',{targets:targets.map(t=>({host:t.host,pin:t.pin})),background})
  return true
 }
 if(id==='shareBrowse'){
  if(working)return notify('请先完成当前任务'),true
  sharedTarget=pairs.find(p=>p.fingerprint===selected?.fingerprint)||pairs[0]||null
  if(sharedPin!==sharedTarget?.fingerprint)sharedList=[]
  modal='shareBrowse';draw();return true
 }
 if(id==='collabList'||id==='collabSync'||id==='collabGet'){
  if(working||!sharedTarget)return true
  const action=id==='collabList'?'list':id==='collabSync'?'sync':'get'
  const fileEntry=action==='get'?(sharedList[n]||''):''
  if(action==='get'&&!fileEntry)return true
  stopDiscovery();modal='';working=true;page=0;lastSource='';groupStates={}
  task={received:action!=='list',direct:false,text:action==='list'?'正在请求共享目录列表…':action==='sync'?'正在同步共享目录…':'正在下载 '+fileEntry,name:fileEntry,count:1,index:1,delivered:0,peer:sharedTarget.label}
  draw(true)
  send('collab',{host:sharedTarget.host,pin:sharedTarget.fingerprint,action,entry:fileEntry,background})
  return true
 }
 if(id==='relay'){
  if(working)return notify('请先完成当前任务'),true
  modal='relay';draw();return true
 }
 if(id==='genRoom'){
  relayRoom=randomRoom();draw();return true
 }
 if(id==='copyRoom'){
  if(relayRoom)send('clipboardWrite',{text:relayRoom})
  return true
 }
 if(id==='startRelayReceive'||id==='startRelaySend'){
  if(working)return true
  const endpointStr=relayHost.trim(),roomStr=relayRoom.trim().toLowerCase()
  const peer=pairs.find(p=>p.fingerprint===relayPeer)
  if(!peer)return notify('请选择已配对设备'),true
  if(!/^[A-Za-z0-9.-]{1,253}:[1-9][0-9]{0,4}$/.test(endpointStr))return notify('请输入有效的中继域名和端口，例如 relay.example.org:4433'),true
  if(!/^[0-9a-f]{32}$/.test(roomStr))return notify('请输入 32 位十六进制房间码'),true
  const isRx=id==='startRelayReceive'
  if(!isRx&&(!files.length||folderChosen))return notify('跨网发送请先选择普通文件'),true
  save('relayHost',endpointStr)
  stopDiscovery();modal='';working=true;page=0;lastSource='';groupStates={}
  task={received:isRx,direct:false,text:isRx?'正在跨网等待发送端…':'正在通过中继发送…',name:isRx?'':files[0],count:isRx?1:files.length,index:1,delivered:0,peer:peer.label}
  draw(true)
  send(isRx?'relayReceive':'relaySend',{host:endpointStr,pin:peer.fingerprint,entry:roomStr,background})
  return true
 }
 if(id==='presetGroup'){
  if(!entry)return true
  const presets=['常用','办公','测试机']
  setGroupTag(entry.fingerprint,n<0?'':presets[n])
  draw();return true
 }
 return false
}

function collaborationEvent(m){
 switch(m.kind){
  case 'inboxPath':
   inboxPath=m.path||''
   return page===4
  case 'usbTarget':
   usbTarget={host:m.host,port:m.port,label:m.label}
   manualHost=m.host;manualPin='';modal='manual'
   notify('已连接 USB 通道 · '+m.label+'，请核对并输入手机指纹')
   return true
  case 'clipboard':
   draftText=m.text||''
   if(modal!=='compose')modal='compose'
   notify(draftText?'已读取系统剪贴板':'剪贴板没有可用文字')
   return true
  case 'sharedText':
   draftText=m.text||''
   page=0;modal='compose'
   notify('已载入分享文字，请选择目标设备')
   return true
  case 'receivedText':
   receivedText=m.text||''
   return true
  case 'sharedFiles':
   sharedList=m.names||[];sharedPin=m.pin||''
   sharedTarget=pairs.find(p=>p.fingerprint===sharedPin)||sharedTarget
   modal='shareBrowse'
   return true
  case 'groupStatus':
   if(groupStates[m.pin])groupStates[m.pin].text=m.text
   return true
  case 'groupResult':{
   const state={SAVED:'已保存',DELIVERED:'已送达',REFUSED:'已拒绝',UNCONFIRMED:'待核验',FAILED:'失败'}[m.state]||m.state
   const ok=m.state==='DELIVERED'||m.state==='SAVED'
   groupStates[m.pin]={peer:m.peer||groupStates[m.pin]?.peer||'设备',state,text:m.text||state,ok}
   record(m)
   return true
  }
  case 'groupDone':
   if(task)task.text='群发完成 · 成功 '+m.done+' / '+m.count+' 台'
   return true
  default:return false
 }
}

document.addEventListener('input',e=>{
 if(e.target.id==='draftText'){
  draftText=e.target.value
  const sendBtn=document.querySelector('[data-go="sendDraft"]')
  if(sendBtn)sendBtn.disabled=!selected||!draftText.trim()
 }
 if(e.target.id==='relayHost')relayHost=e.target.value
 if(e.target.id==='relayRoom')relayRoom=e.target.value
 if(e.target.id==='devGroup'&&entry)setGroupTag(entry.fingerprint,e.target.value)
})

document.addEventListener('change',e=>{
 if(e.target.classList?.contains('groupTarget')){
  const pin=e.target.dataset.pin
  if(e.target.checked){if(!groupPins.includes(pin))groupPins.push(pin)}
  else groupPins=groupPins.filter(x=>x!==pin)
  draw()
 }
 if(e.target.id==='relayPeer'){relayPeer=e.target.value;draw()}
})
