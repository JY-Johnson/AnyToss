'use strict'
function readPref(key,fallback){
 try{return JSON.parse(localStorage.getItem(key)??'null')??fallback}catch{return fallback}
}
let usbTarget=null,inboxPath='',draftText='',receivedText=''
let groupPins=[],groupStates={},sharedList=[],sharedEntries=[],sharedPath='',sharedPin='',sharedTarget=null,sharedLoaded=false,sharedError='',collabReturnModal=''
let relayHost=readPref('relayHost',''),relayRoom='',relayPeer='',relayP2p=readPref('relayP2p',true),relayStun=readPref('relayStun','')
let deviceGroups=readPref('deviceGroups',{}),groupFilter=''
let liveInfo=null,peerStatuses={},liveNotifications=[],remoteText='',newFolderName=''
let phoneShot=null,phoneTree=null,phoneText='',phoneError='',phoneBusy=false,phoneAutoRefresh=null
let replyDrafts={},autoSyncActive=false,firewallOk=null,presenceActive=false
let capOffer=null,androidState=null,androidGuideFocus='',androidNotifApps=null,androidNotifAppDraft=[],androidNotifMsgs=null,androidInboxFiles=[]
let winSettings=null,adbState={busy:false,status:'未连接传输通道',message:'',devices:[]},adbSelected=[],adbAudio=false,adbEndpoint='',adbCode=''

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

function allGroupTags(){
 const set=new Set()
 pairs.forEach(p=>{const t=groupTag(p.fingerprint);if(t)set.add(t)})
 return Array.from(set)
}

function randomRoom(){
 const bytes=new Uint8Array(16)
 crypto.getRandomValues(bytes)
 return Array.from(bytes,b=>b.toString(16).padStart(2,'0')).join('')
}

function extractUrl(text){
 const m=String(text||'').match(/https?:\/\/[^\s<>"]+/)
 return m?m[0]:''
}

function batteryBadge(pin){
 const st=peerStatuses[pin]
 if(!st)return ''
 const pct=st.battery>=0?(st.battery+'%'+(st.charging?' · 充电中':'')):'在线'
 return '<span class="badge"><i class="dot"></i>'+esc(pct)+'</span>'
}

function androidPermSummary(){
 if(!androidState)return '无障碍控机、通知同步、自动导出与共享目录'
 const checks=[androidState.accessibility,androidState.postNotif,androidState.notifAccess,androidState.installPackages]
 const done=checks.filter(Boolean).length
 return '系统权限已开启 '+done+' / '+checks.length+' 项 · 含无障碍控机与通知'
}

function collaborationBar(){
 let html=''
 if(!mobile&&firewallOk===false){
  html+=line('warn','Windows 防火墙尚未放行随传端口','点击一键放行 43821 / 43822 端口，让手机自动发现并互联','fixFirewall')
 }
 if(mobile&&androidState&&(!androidState.accessibility||!androidState.postNotif)){
  const missing=[!androidState.accessibility&&'无障碍控机',!androidState.postNotif&&'后台通知'].filter(Boolean).join('、')
  html+=line('shield','权限指引 · 建议开启'+missing,'点此一键前往系统授权，开启后即可免调试互联控机','androidOptions')
 }
 html+='<div class="actions tools">'
 html+=secondary('compose','发文字 / 剪贴板','doc',working)
 if(files.length&&!folderChosen&&pairs.length>1)
  html+=secondary('group','群发 ('+pairs.length+')','devices',working)
 if(selected&&paired(selected)){
  html+=secondary('shareBrowse','远程文件','folder',working)
  if(!liveInfo)html+=mainBtn('liveConnect','双端实时互联','wifi')
 }
 if(selected?.port)
  html+='<span class="badge">USB 通道 · '+esc(selected.label)+'</span>'
 if(presenceActive&&localIP&&localIP!=='127.0.0.1')
  html+='<span class="badge"><i class="dot"></i>本机在线 · '+esc(localIP)+'</span>'
 html+='</div>'
 if(liveInfo){
  const st=peerStatuses[liveInfo.pin]
  const batt=st&&st.battery>=0?('电量 '+st.battery+'%'+(st.charging?' · 充电中':'')):'端到端加密通道'
  html+='<div class="panel live-card"><div class="spread"><div><div class="live-title"><i class="dot"></i><span>已互联 · '+esc(liveInfo.peer)+'</span>'+batteryBadge(liveInfo.pin)+'</div>'+
   meta(batt+' · 可同步剪贴板、通知、遥控与并行收发文件')+'</div><div class="actions">'+
   (!mobile?mainBtn('phoneControl','操控手机','devices'):'')+
   secondary('remotePad','触控板/键鼠','play')+secondary('notifCenter','通知 ('+liveNotifications.length+')','doc')+
   secondary('disconnectLive','断开互联','close')+'</div></div></div>'
 }
 if(receivedText){
  const url=extractUrl(receivedText)
  html+='<div class="panel"><div class="spread"><h3>收到的文字</h3><div class="actions">'+
   (url?secondary('openReceivedUrl','打开链接','wifi'):'')+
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
 const caps=[
  ['clipboard','自动同步剪贴板（实时协同期间）'],
  ['notifications','实时同步手机通知与回复'],
  ['remoteControl','允许该设备遥控本机键鼠/媒体/锁屏'],
  ['phoneControl','允许该设备免调试控机与 Agent 自动化'],
  ['remoteFiles','允许免确认浏览并读写已共享目录']
 ]
 return '<div class="panel" style="margin:10px 0">'+
  caps.map(([cap,label])=>'<label class="toggle switch-row"><span>'+label+'</span><input type="checkbox" class="switch capToggle" data-cap="'+cap+'" '+(entry[cap]?'checked':'')+'></label>').join('')+
  '</div>'+
  '<label class="formline" for="devGroup">设备分组（仅本机分类）</label>'+
  '<input id="devGroup" maxlength="24" autocomplete="off" placeholder="例如：办公、测试机" value="'+esc(current)+'">'+
  '<div class="actions tools">'+presets.map((t,i)=>btn('presetGroup:'+i,t,'text')).join('')+
  (current?btn('presetGroup:-1','清除分组','text'):'')+'</div>'
}

function collaborationDialog(back){
 if(modal==='capOffer'&&capOffer){
  const explain={
   remoteControl:'允许后，对方可通过加密实时通道操控本机鼠标、键盘、媒体播放与锁屏。',
   phoneControl:'允许后，对方电脑与本地 Agent 可通过无障碍服务读取界面、截屏、点击滑动与输入中文，无需 USB 调试。',
   clipboard:'允许后，双端实时互联期间复制的文本会自动同步到对方剪贴板。',
   notifications:'允许后，手机白名单应用的公开通知会实时同步到对方并支持快捷回复（自动过滤验证码）。',
   remoteFiles:'允许后，对方浏览和下载已共享目录时无需每次手动弹窗确认。'
  }[capOffer.capability]||'允许后，对方可使用该项跨设备协同能力。'
  return ['权限请求',
   '<div class="panel"><div class="perm-head"><span class="perm-title">'+esc(capOffer.peer)+'</span><span class="pill warn">请求授权</span></div>'+
   '<p style="margin:8px 0 4px;color:var(--fg);font-weight:600">开启「'+esc(capOffer.label)+'」</p>'+
   '<p style="margin:4px 0 0">'+esc(explain)+'</p></div>'+
   meta('仅对这台已配对设备生效，随时可在「授权 → '+capOffer.peer+'」关闭。'),
   secondary('answerCap:deny','拒绝')+mainBtn('answerCap:allow','允许并记住','check')]
 }
 if(modal==='androidOptions'){
  const s=androidState||{accessibility:false,postNotif:true,notifAccess:false,installPackages:true,exportDir:'未开启',exportCustom:false,shareDir:'默认收件箱',shareCustom:false,allowedNotifCount:0,sdk:33}
  const pill=ok=>'<span class="pill '+(ok?'ok':'warn')+'">'+(ok?'已开启':'未开启')+'</span>'
  const accFocus=androidGuideFocus==='accessibility'?' focus':''
  const notifFocus=androidGuideFocus==='notifications'?' focus':''
  const items='<div class="perm-list">'+
   '<div class="perm-item'+accFocus+'"><div class="grow"><div class="perm-head"><span class="perm-title">无障碍控机与 Agent 自动化</span>'+pill(s.accessibility)+'</div>'+
   meta(s.accessibility?'已就绪 · 电脑与 Agent 可免调试查看画面、点击滑动与输入中文':(s.sdk>=33?'开启后无需 USB/无线调试即可控机。Android 13+ 首次开启请先点「允许受限设置」→ 右上角 ⋮ → 允许受限设置。':'开启后无需 USB/无线调试即可通过加密通道控机与自动化。'))+
   '</div><div class="actions">'+(s.sdk>=33&&!s.accessibility?secondary('androidOpenAppDetails','允许受限设置','shield'):'')+
   (s.accessibility?secondary('androidOpenAccessibility','管理设置','adjust'):mainBtn('androidOpenAccessibility','前往开启','right'))+'</div></div>'+
   '<div class="perm-item"><div class="grow"><div class="perm-head"><span class="perm-title">应用通知与后台保活</span>'+pill(s.postNotif)+'</div>'+
   meta(s.postNotif?'已允许 · 后台传输、实时互联与权限请求均可及时提醒':'点右侧按钮直接弹出系统允许框，用于后台传输与新请求提醒。')+
   '</div><div class="actions">'+(s.postNotif?secondary('androidState','刷新状态','history'):mainBtn('androidRequestPostNotif','一键授权','check'))+'</div></div>'+
   '<div class="perm-item'+notifFocus+'"><div class="grow"><div class="perm-head"><span class="perm-title">通知使用权（同步通知到电脑）</span>'+pill(s.notifAccess)+'</div>'+
   meta(s.notifAccess?'已允许 · 当前白名单 '+s.allowedNotifCount+' 个应用（自动过滤验证码与密码）':'开启后可将白名单应用的公开通知同步至电脑并快捷回复。')+
   '</div><div class="actions">'+(s.notifAccess?secondary('androidNotifApps','白名单 ('+s.allowedNotifCount+')','shield')+secondary('androidNotifMessages','发通知文字','doc'):mainBtn('androidOpenNotifAccess','前往开启','right'))+'</div></div>'+
   '<div class="perm-item"><div class="grow"><div class="perm-head"><span class="perm-title">允许安装软件更新</span>'+pill(s.installPackages)+'</div>'+
   meta(s.installPackages?'已允许 · 下载新版安装包后可直接拉起系统安装器':'开启后可在应用内直接升级 GitHub 发布的随传新版。')+
   '</div><div class="actions">'+(s.installPackages?secondary('androidOpenInstallPerm','查看','adjust'):mainBtn('androidOpenInstallPerm','前往开启','right'))+'</div></div>'+
   '</div>'
  const storage='<h3>存储与共享目录</h3>'+
   '<div class="path-row"><div class="grow"><div class="perm-title">只读共享目录</div><div class="path-val">'+esc(s.shareDir)+' · 供已配对设备浏览下载</div></div>'+
   '<div class="actions">'+secondary('androidPickDir:share','选择目录','folder')+(s.shareCustom?secondary('androidClearDir:share','恢复默认','close'):'')+'</div></div>'+
   '<div class="path-row"><div class="grow"><div class="perm-title">收件自动导出</div><div class="path-val">'+esc(s.exportDir)+' · 收件成功后自动另存一份</div></div>'+
   '<div class="actions">'+secondary('androidPickDir:export','选择目录','folder')+(s.exportCustom?secondary('androidClearDir:export','关闭','close'):'')+'</div></div>'
  return ['权限指引与存储',
   '<p>点对应按钮直接前往系统授权或一键请求；授权返回后状态会自动更新。</p>'+items+storage,
   secondary('androidState','刷新状态','history')+mainBtn('close','完成'),true]
 }
 if(modal==='androidNotifApps'){
  const data=androidNotifApps||{connected:false,apps:[]}
  const body=!data.connected
   ?'<div class="perm-callout"><p>尚未开启系统「通知使用权」。开启后返回即可勾选要同步到电脑的白名单应用。</p>'+mainBtn('androidOpenNotifAccess','前往开启','right')+'</div>'
   :(data.apps.length
     ?'<p>仅选中的应用会参与通知分享与实时同步，系统自动过滤验证码、密码及私密通知。</p><div class="panel">'+
      data.apps.map(a=>'<label class="toggle switch-row"><span><strong>'+esc(a.label)+'</strong><br><span class="small">'+esc(a.pkg)+'</span></span><input type="checkbox" class="switch notifAppToggle" data-pkg="'+esc(a.pkg)+'" '+(androidNotifAppDraft.includes(a.pkg)?'checked':'')+'></label>').join('')+'</div>'
     :blank('doc','请在目标应用收到一条普通通知后，再来此处勾选白名单'))
  return ['通知同步白名单',body,
   secondary('androidOptions','返回指引')+(data.connected?mainBtn('androidSaveNotifApps','保存白名单','check'):'')]
 }
 if(modal==='androidNotifMessages'){
  const data=androidNotifMsgs||{connected:false,allowedCount:0,items:[]}
  let body=''
  if(!data.connected)body='<div class="perm-callout"><p>请先开启系统「通知使用权」，再读取可分享的公开通知。</p>'+mainBtn('androidOpenNotifAccess','前往开启','right')+'</div>'
  else if(!data.allowedCount)body='<div class="perm-callout"><p>还没有配置通知白名单应用，请先选择允许读取的应用。</p>'+mainBtn('androidNotifApps','配置白名单','shield')+'</div>'
  else if(!data.items.length)body=blank('doc','当前白名单应用没有可分享的公开通知（已过滤私密及疑似验证码内容）')
  else body='<p>点击一条通知即可填入发送文字框。</p><div class="panel">'+data.items.map((it,i)=>line('doc',it.label,it.content.slice(0,80),'androidPickNotifMsg:'+i)).join('')+'</div>'
  return ['选择通知发送',body,secondary('androidOptions','返回指引')+mainBtn('close','关闭')]
 }
 if(modal==='androidInbox'){
  const rows=androidInboxFiles.length
   ?androidInboxFiles.map((f,i)=>line('doc',f.name,size(f.size)+' · 点击导出到系统文件','androidExportFile:'+i)).join('')
   :blank('inbox','收件箱为空')
  return ['导出收件箱文件','<p>点击任意文件调用系统保存位置导出；收件箱原件会保留。</p><div class="panel">'+rows+'</div>',mainBtn('close','完成')]
 }
 if(modal==='androidInstallPerm'){
  return ['允许安装随传更新',
   '<div class="perm-callout"><p>系统尚未允许随传安装更新包。点击下方按钮前往开启「允许安装未知应用」，返回后再次点击「安装更新」即可。</p></div>',
   secondary('close','取消')+mainBtn('androidOpenInstallPerm','去允许安装','right')]
 }
 if(modal==='windowsSettings'){
  const s=winSettings||{inbox:'',defaultInbox:inboxPath||'用户目录\\AnyToss\\Inbox',shared:'',adb:'',scrcpy:'',auto:false,menu:false,firewallOk:!!firewallOk,isolated:false}
  const pill=ok=>'<span class="pill '+(ok?'ok':'warn')+'">'+(ok?'已放行':'未放行')+'</span>'
  const sysBlock='<div class="perm-list">'+
   '<div class="perm-item"><div class="grow"><div class="perm-head"><span class="perm-title">Windows 局域网防火墙（43821 / 43822）</span>'+pill(s.firewallOk)+'</div>'+
   meta(s.firewallOk?'已放行 · 同一 Wi-Fi 下的手机可自动发现并直连本机':'点击后弹出系统管理员确认框，点「是」即可放行局域网发现与互传端口。')+
   '</div><div class="actions">'+(s.firewallOk?secondary('fixFirewall','重新校验','shield'):mainBtn('fixFirewall','一键放行','shield'))+'</div></div>'+
   '<div class="panel" style="margin:0">'+
   '<label class="toggle switch-row"><span>登录 Windows 后自动启动到托盘</span><input type="checkbox" class="switch" id="winAutoToggle" '+(s.auto?'checked ':'')+(s.isolated?'disabled':'')+'></label>'+
   '<label class="toggle switch-row"><span>资源管理器右键「通过随传发送」</span><input type="checkbox" class="switch" id="winMenuToggle" '+(s.menu?'checked ':'')+(s.isolated?'disabled':'')+'></label>'+
   meta(s.isolated?'隔离测试模式 · 不写入开机启动与右键菜单':'仅影响当前 Windows 用户；Windows 11 可在「显示更多选项」中找到右键菜单。')+'</div></div>'
  const dirRow=(titleText,val,hint,field,canReset)=>
   '<div class="path-row"><div class="grow"><div class="perm-title">'+titleText+'</div><div class="path-val">'+esc(val)+'</div>'+meta(hint)+'</div>'+
   '<div class="actions">'+secondary('winPick:'+field,'选择…','folder')+(canReset?secondary('winReset:'+field,'重置','close'):'')+'</div></div>'
  const dirs='<h3>目录与进阶工具</h3>'+
   dirRow('接收目录',s.inbox||s.defaultInbox,'更改后下次启动生效，已接收文件保留在原处','inbox',!!s.inbox)+
   dirRow('远程共享目录',s.shared||'默认（随传收件箱）','供已配对设备浏览或同步，请勿选择含私密文件的目录','shared',!!s.shared)+
   dirRow('ADB 工具（adb.exe）',s.adb||'自动查找（内置或系统 PATH）','仅在主动打开 USB 与投屏工具时使用','adb',!!s.adb)+
   dirRow('投屏工具（scrcpy.exe）',s.scrcpy||'自动查找（内置或系统 PATH）','请使用可信来源的 scrcpy 可执行文件','scrcpy',!!s.scrcpy)
  return ['Windows 设置与权限',
   sysBlock+dirs+'<div class="actions tools">'+secondary('winConfigureAgent','配置本地 Agent 权限策略','shield')+secondary('androidDevices','打开 USB 与投屏','devices')+'</div>',
   mainBtn('close','完成'),true]
 }
 if(modal==='androidDevices'){
  const st=adbState||{busy:false,status:'未连接传输通道',message:'',devices:[]}
  const devs=st.devices||[]
  const devRows=devs.length?devs.map(d=>{
   const ok=d.state==='device'
   const stateText={device:'已授权',unauthorized:'未授权',offline:'离线'}[d.state]||d.state
   const checked=adbSelected.includes(d.serial)
   return '<label class="toggle"><input type="checkbox" class="adbDevCheck" data-serial="'+esc(d.serial)+'" '+(checked?'checked ':'')+(!ok?'disabled':'')+'>'+
    '<span class="grow"><strong>'+esc(d.model)+'</strong><br><span class="small">'+esc(d.serial)+'</span></span>'+
    '<span class="pill '+(ok?'ok':'warn')+'">'+esc(stateText)+'</span></label>'
  }).join(''):blank('devices','点击「刷新设备」扫描 USB 或无线调试设备')
  const msgBox=st.message?'<div class="panel" style="margin:8px 0"><p style="margin:0;color:var(--fg)">'+esc(st.message)+'</p></div>':''
  return ['Android 设备（USB 与投屏）',
   meta('免调试控机已支持直接通过「双端实时互联 → 操控手机」使用；此处提供进阶 USB 通道、scrcpy 多机投屏与无线调试。')+
   '<div class="actions tools">'+
   mainBtn('adbList',st.busy?'执行中…':'刷新设备','scan',st.busy)+
   secondary('adbBattery','查询电量','doc',st.busy||!adbSelected.length)+
   secondary('adbMirror:ro','只读投屏','devices',st.busy||!adbSelected.length)+
   secondary('adbMirror:ctrl','投屏并控制','play',st.busy||!adbSelected.length)+'</div>'+
   '<div class="panel">'+devRows+'<label class="toggle switch-row" style="margin-top:6px"><span>投屏时转发手机音频（需 Android 11+ 与新版 scrcpy）</span><input type="checkbox" class="switch" id="adbAudioToggle" '+(adbAudio?'checked':'')+'></label></div>'+
   '<div class="actions tools">'+
   secondary('adbMedia:88','上一曲','',st.busy||!adbSelected.length)+
   secondary('adbMedia:85','播放/暂停','',st.busy||!adbSelected.length)+
   secondary('adbMedia:87','下一曲','',st.busy||!adbSelected.length)+
   secondary('adbMedia:25','音量−','',st.busy||!adbSelected.length)+
   secondary('adbMedia:24','音量＋','',st.busy||!adbSelected.length)+'</div>'+
   '<div class="panel"><div class="spread"><div><div class="perm-title">USB 传输通道</div>'+meta(st.status)+'</div></div>'+
   '<div class="actions tools" style="margin-bottom:0">'+
   secondary('adbUsb:send','USB 发送到手机','send',st.busy||!adbSelected.length)+
   secondary('adbUsb:receive','USB 从手机接收','down',st.busy||!adbSelected.length)+
   secondary('adbUsb:disconnect','断开通道','close',st.busy)+'</div></div>'+
   '<div class="panel"><div class="perm-title">无线调试连接</div>'+meta('手机开发者选项 → 无线调试，先填配对端口和 6 位码配对一次，再连 IP:端口')+
   '<div class="input-row"><input id="adbEndpoint" autocomplete="off" placeholder="192.168.1.10:37123" value="'+esc(adbEndpoint)+'">'+
   '<input id="adbCode" autocomplete="off" maxlength="6" placeholder="6位配对码" style="max-width:128px" value="'+esc(adbCode)+'"></div>'+
   '<div class="actions tools" style="margin-bottom:0">'+
   secondary('adbPair','无线配对','shield',st.busy||!adbEndpoint.trim()||!adbCode.trim())+
   secondary('adbConnect','无线连接','wifi',st.busy||!adbEndpoint.trim())+'</div></div>'+
   msgBox,
   secondary('windowsSettings','工具路径设置','adjust')+mainBtn('close','关闭'),true]
 }
 if(modal==='offer'&&incoming?.kind==='collabOffer'){
  const label={
   list:'查看只读共享目录列表',
   browse:'浏览共享目录：/'+(incoming.entry||''),
   get:'下载共享文件：'+(incoming.entry||''),
   put:'上传文件到共享目录：'+(incoming.entry||''),
   mkdir:'在共享目录新建文件夹：'+(incoming.entry||''),
   sync:'同步共享目录顶层文件'
  }[incoming.action]||incoming.action
  return ['共享目录请求',
   '<p>'+esc(incoming.peer)+' 请求 '+esc(label)+'</p>'+
   meta('本次确认仅对当前请求生效。不会访问共享目录之外的路径或隐藏文件。')+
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
  const tags=allGroupTags()
  const filterBar=tags.length?'<div class="actions tools">'+btn('groupFilter:-1','全部','text',{pressed:!groupFilter})+
   tags.map((t,i)=>btn('groupFilter:'+i,esc(t),'text',{pressed:groupFilter===t})).join('')+'</div>':''
  const shown=groupFilter?pairs.filter(p=>groupTag(p.fingerprint)===groupFilter):pairs
  const list=shown.map(p=>{
   const checked=groupPins.includes(p.fingerprint)
   const tag=groupTag(p.fingerprint)
   return '<label class="toggle"><input type="checkbox" class="groupTarget" data-pin="'+esc(p.fingerprint)+'" '+(checked?'checked':'')+'>'+
    '<span class="grow"><strong>'+esc(p.label)+'</strong>'+(tag?' · '+esc(tag):'')+'<br><span class="small">'+esc(p.host)+'</span></span></label>'
  }).join('')
  return ['群发到多台已配对设备',
   '<p>已选 '+files.length+' 个文件。将并行发送到所选设备，每台独立确认并显示各自回执。</p>'+filterBar+
   '<div class="panel">'+(list||blank('devices','当前分组下没有已配对设备'))+'</div>',
   back+mainBtn('sendGroup','发送给 '+groupPins.length+' 台设备','send',!groupPins.length||!files.length)]
 }
 if(modal==='shareBrowse'){
  const peer=sharedTarget||pairs.find(p=>p.fingerprint===selected?.fingerprint)||pairs[0]
  if(!peer)return ['远程文件浏览','<p>请先完成双向配对，再浏览对方已授权的共享目录</p>',mainBtn('close','完成')]
  sharedTarget=peer
  const items=sharedEntries.length?sharedEntries:sharedList.map(name=>({name,dir:false,size:-1}))
  const rows=items.length?items.map((item,i)=>item.dir
   ?line('folder',item.name,'进入子目录','browseDir:'+i)
   :line('doc',item.name,(item.size>=0?size(item.size)+' · ':'')+'点击下载到本机收件箱','collabGet:'+i)).join('')
   :blank('folder',sharedLoaded?'当前目录为空（可上传文件或新建文件夹）':'点击「浏览目录」向对方请求查看共享目录（默认共享随传收件箱）')
  const crumb='/'+sharedPath
  const errBox=sharedError?'<div class="panel" style="border-color:var(--pending);margin:8px 0"><p class="warn" style="margin:0">'+esc(sharedError)+'</p></div>':''
  const canReqFiles=liveInfo&&sharedTarget&&liveInfo.pin===sharedTarget.fingerprint&&liveInfo.remoteCapabilities?.remoteFiles===false
  return ['远程文件 · '+endpoint(peer),
   '<p>当前路径：<code>'+esc(crumb)+'</code>'+(sharedLoaded?' · 共 '+items.length+' 项':'')+'</p>'+errBox+
   (canReqFiles?'<div class="perm-callout"><p>对方当前浏览/下载需每次确认，可一键请求开启「免确认共享」。</p>'+mainBtn('requestCap:remoteFiles','请求免确认授权','shield')+'</div>':'')+
   '<div class="actions tools">'+
   (sharedPath?secondary('browseUp','返回上级','right',working):'')+
   mainBtn('collabBrowse',sharedLoaded?'刷新目录':'浏览目录','scan',working)+
   secondary('collabSync','同步顶层','down',working)+
   (files.length&&!folderChosen?secondary('collabPut','上传已选文件','send',working):'')+
   '</div>'+
   '<div class="spread" style="gap:8px;margin-bottom:8px"><input id="newFolderName" maxlength="48" placeholder="新文件夹名称" value="'+esc(newFolderName)+'">'+
   secondary('collabMkdir','新建文件夹','plus',working)+'</div>'+
   '<div class="panel">'+rows+'</div>',
   mainBtn('close','完成')]
 }
 if(modal==='phoneControl'){
  if(!liveInfo)return ['免调试操控手机','<p>请先在首页选择已配对的手机并点击「双端实时互联」</p>',mainBtn('close','完成')]
  const st=peerStatuses[liveInfo.pin]
  const pcAllowed=liveInfo.remoteCapabilities?.phoneControl
  let warn=''
  if(pcAllowed===false)warn='<div class="perm-callout"><p>手机尚未允许控机与自动化，点击右侧按钮直接向手机弹出授权窗口。</p>'+mainBtn('requestCap:phoneControl','请求手机授权','shield')+'</div>'
  else if(st&&st.accessibility===false)warn='<div class="perm-callout"><p>手机尚未开启系统无障碍服务，点击右侧按钮在手机直接打开权限指引。</p>'+mainBtn('requestPhoneGuide','在手机打开指引','right')+'</div>'
  const errUi=phoneError?'<div class="panel" style="border-color:var(--pending);margin:8px 0"><p class="warn" style="margin:0">'+esc(phoneError)+'</p></div>':''
  const screenUi=phoneShot
   ?'<div id="phoneScreen" class="phone-screen" role="application" aria-label="手机画面控制区"><img src="data:'+esc(phoneShot.mime||'image/jpeg')+';base64,'+phoneShot.base64+'" draggable="false" alt="手机实时画面"></div>'
   :'<div id="phoneScreen" class="phone-screen empty-screen">点击「刷新画面」获取手机画面 · 支持点击、滑动与输入中文（免 USB / 无线调试）</div>'
  const treeRows=phoneTree?.nodes?.length
   ?'<div class="tree-chips">'+phoneTree.nodes.slice(0,40).filter(n=>n.text||n.desc||n.click).map(n=>btn('phoneTapNode:'+n.i,'['+n.i+'] '+esc((n.text||n.desc||n.cls).slice(0,18)),'outline')).join('')+'</div>'
   :''
  return ['操控手机 · '+esc(liveInfo.peer),
   warn+errUi+screenUi+
   '<div class="actions tools">'+
   mainBtn('phoneShot',phoneBusy?'获取中…':'刷新画面','scan',phoneBusy)+
   secondary('phoneUiTree','读取 UI 树','doc',phoneBusy)+
   secondary('phoneGlobal:back','返回')+secondary('phoneGlobal:home','主页')+
   secondary('phoneGlobal:recents','多任务')+secondary('phoneGlobal:notifications','通知栏')+'</div>'+
   '<div class="spread" style="gap:8px;margin:8px 0"><input id="phoneText" maxlength="2048" placeholder="直接输入中文或英文到手机输入框…" value="'+esc(phoneText)+'">'+
   mainBtn('phoneSetText','输入到手机','send',!phoneText)+'</div>'+
   (phoneTree?meta('前台应用：'+(phoneTree.package||'未知')+' · 共 '+phoneTree.count+' 个控件（点击下方标签直接触发）')+treeRows:''),
   mainBtn('close','关闭'),true]
 }
 if(modal==='remotePad'){
  if(!liveInfo)return ['手机遥控电脑','<p>请先在首页选择已配对的电脑并点击「双端实时互联」，再使用触控板和键盘遥控</p>',mainBtn('close','完成')]
  const rcAllowed=liveInfo.remoteCapabilities?.remoteControl
  const rcWarn=rcAllowed===false?'<div class="perm-callout"><p>对方尚未允许远程遥控，点击右侧按钮直接向对方弹出授权确认框。</p>'+mainBtn('requestCap:remoteControl','请求对方授权','shield')+'</div>':''
  return ['遥控 '+esc(liveInfo.peer),
   rcWarn+'<p class="small">在下方触控区滑动移动指针，轻点左键；可发送文字、方向键、媒体与锁屏指令</p>'+
   '<div id="touchpad" class="touchpad" role="application" aria-label="远程触控板">在此区域拖动控制鼠标 · 轻点左键</div>'+
   '<div class="actions tools">'+
   secondary('rc:click','左键')+secondary('rc:rclick','右键')+secondary('rc:dclick','双击')+
   secondary('rc:scrollUp','上滚')+secondary('rc:scrollDown','下滚')+'</div>'+
   '<div class="spread" style="gap:8px;margin:8px 0"><input id="remoteText" maxlength="512" placeholder="输入文字发送到对方焦点处…" value="'+esc(remoteText)+'">'+
   mainBtn('rcText','发送文字','send')+'</div>'+
   '<div class="actions tools">'+
   secondary('rck:enter','回车')+secondary('rck:backspace','退格')+secondary('rck:escape','Esc')+secondary('rck:tab','Tab')+
   secondary('rck:up','↑')+secondary('rck:down','↓')+secondary('rck:left','←')+secondary('rck:right','→')+'</div>'+
   '<div class="actions tools">'+
   secondary('rcm:prev','上一曲')+secondary('rcm:play','播放/暂停')+secondary('rcm:next','下一曲')+
   secondary('rcm:voldown','音量−')+secondary('rcm:volup','音量＋')+secondary('rcm:mute','静音')+secondary('rc:lock','锁屏')+'</div>',
   mainBtn('close','关闭')]
 }
 if(modal==='notifCenter'){
  const nAllowed=liveInfo&&liveInfo.remoteCapabilities?.notifications===false
  const nWarn=nAllowed?'<div class="perm-callout"><p>对方尚未开启手机通知实时同步，点击右侧按钮直接向对方请求授权。</p>'+mainBtn('requestCap:notifications','请求开启通知同步','shield')+'</div>':''
  const rows=liveNotifications.length?liveNotifications.map((n,i)=>{
   const replyUi=n.canReply?'<div class="spread" style="gap:6px;margin-top:6px"><input class="replyInput" data-key="'+esc(n.key)+'" placeholder="输入回复…" value="'+esc(replyDrafts[n.key]||'')+'">'+
    secondary('notifReply:'+i,'回复','send')+'</div>':''
   return '<div class="panel" style="padding:12px;margin:8px 0"><div class="spread"><div><strong>'+esc(n.title||n.app)+'</strong>'+meta(n.app)+'</div>'+
    secondary('notifDismiss:'+i,'清除','close')+'</div><p style="margin:6px 0">'+esc(n.text)+'</p>'+replyUi+'</div>'
  }).join(''):blank('history','实时协同期间收到的手机通知会显示在这里（自动过滤验证码）')
  return ['实时手机通知',
   nWarn+'<p class="small">仅显示手机白名单应用的公开通知。支持直接回复（如支持快速回复）或从手机通知栏清除。</p>'+rows,
   mainBtn('close','完成')]
 }
 if(modal==='relay'){
  if(!pairs.length)return ['跨网络传送','<p>跨网络中继仅支持已完成双向配对的设备。请先在局域网完成配对。</p>',mainBtn('close','完成')]
  const peer=pairs.find(p=>p.fingerprint===relayPeer)||pairs.find(p=>p.fingerprint===selected?.fingerprint)||pairs[0]
  relayPeer=peer.fingerprint
  if(!relayRoom)relayRoom=randomRoom()
  return ['跨网络传送（P2P 优先 + 自部署中继）',
   '<p>优先尝试 P2P 直连，NAT 阻断时自动回退至你自部署的 TLS 中继；内层始终为已配对设备的端到端 mTLS。</p>'+
   '<label class="formline" for="relayPeer">已配对设备</label>'+
   '<select id="relayPeer">'+pairs.map(p=>'<option value="'+esc(p.fingerprint)+'" '+(p.fingerprint===relayPeer?'selected':'')+'>'+esc(p.label)+' · '+pinText(p.fingerprint)+'</option>').join('')+'</select>'+
   '<label class="formline" for="relayHost">中继服务器（域名:端口）</label>'+
   '<input id="relayHost" autocomplete="off" placeholder="relay.example.org:4433" value="'+esc(relayHost)+'">'+
   '<label class="formline" for="relayRoom">一次性 32 位房间码</label>'+
   '<input id="relayRoom" autocomplete="off" spellcheck="false" maxlength="32" value="'+esc(relayRoom)+'">'+
   '<label class="toggle"><input type="checkbox" id="relayP2p" '+(relayP2p?'checked':'')+'>优先尝试 P2P 直连（失败自动回退中继）</label>'+
   (relayP2p?'<label class="formline" for="relayStun">STUN 服务器（可选，用于公网映射）</label><input id="relayStun" autocomplete="off" placeholder="留空或填 stun.example.org" value="'+esc(relayStun)+'">':'')+
   '<div class="actions tools">'+secondary('genRoom','换一个房间码','history')+secondary('copyRoom','复制房间码','doc')+
   secondary('startRelayText','跨网发文字','doc',working||!draftText.trim())+secondary('startRelayBrowse','跨网浏览共享','folder',working)+'</div>'+
   meta(files.length&&!folderChosen?'当前已选 '+files.length+' 个普通文件，可跨网发送。':'接收方无需选文件；若要跨网发文字请先在「发文字」填入内容。'),
   back+secondary('startRelayReceive','跨网接收','down',working)+mainBtn('startRelaySend','跨网发送','send',working||!files.length||folderChosen)]
 }
 return null
}

function collaborationAction(id,n,param=''){
 if(['windowsSettings','androidDevices','androidOptions','fixFirewall'].includes(id)){
  if(working&&id!=='fixFirewall'&&id!=='androidOptions')notify('请先完成当前任务')
  else send(id)
  return true
 }
 if(id==='requestCap'){
  if(!liveInfo||!param)return true
  send('liveSend',{data:{type:'capRequest',capability:param}})
  notify('已向对方弹出权限请求，请在对方屏幕上点「允许」')
  return true
 }
 if(id==='requestPhoneGuide'){
  if(!liveInfo)return true
  send('liveSend',{data:{type:'openGuide',focus:'accessibility'}})
  notify('已在对方手机打开权限指引')
  return true
 }
 if(id==='answerCap'){
  if(capOffer){
   send('answerCap',{pin:capOffer.pin,capability:capOffer.capability,allow:param==='allow'})
   capOffer=null
  }
  modal='';draw();return true
 }
 if(['androidState','androidOpenAccessibility','androidOpenAppDetails','androidOpenNotifAccess','androidRequestPostNotif','androidOpenInstallPerm','androidNotifApps','androidNotifMessages'].includes(id)){
  send(id);return true
 }
 if(id==='androidPickDir'||id==='androidClearDir'){
  send(id,{field:param});return true
 }
 if(id==='androidSaveNotifApps'){
  send('androidSaveNotifApps',{apps:androidNotifAppDraft})
  modal='androidOptions';draw();return true
 }
 if(id==='androidPickNotifMsg'){
  const item=androidNotifMsgs?.items?.[n]
  if(item){
   draftText=item.label+'\n'+item.content
   modal='compose';page=0;notify('已填入所选通知内容');draw()
  }
  return true
 }
 if(id==='androidExportFile'){
  const f=androidInboxFiles[n]
  if(f){modal='';draw();send('androidExportFile',{name:f.name})}
  return true
 }
 if(id==='winPick'||id==='winReset'){
  send(id,{field:param});return true
 }
 if(id==='winConfigureAgent'){
  send('winConfigureAgent');return true
 }
 if(id==='adbList'){send('adbList');return true}
 if(id==='adbBattery'){if(adbSelected.length)send('adbBattery',{serial:adbSelected[0]});return true}
 if(id==='adbMirror'){if(adbSelected.length)send('adbMirror',{serials:adbSelected,control:param==='ctrl',audio:adbAudio});return true}
 if(id==='adbMedia'){
  const lbl={88:'上一曲',85:'播放/暂停',87:'下一曲',25:'音量−',24:'音量＋'}[n]||'媒体'
  if(adbSelected.length)send('adbMedia',{serial:adbSelected[0],key:n,label:lbl})
  return true
 }
 if(id==='adbUsb'){
  send('adbUsb',{mode:param,serial:adbSelected[0]||''});return true
 }
 if(id==='adbPair'){
  send('adbPair',{endpoint:adbEndpoint.trim(),code:adbCode.trim()});return true
 }
 if(id==='adbConnect'){
  send('adbConnect',{endpoint:adbEndpoint.trim()});return true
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
 if(id==='openReceivedUrl'){
  const url=extractUrl(receivedText)
  if(url)send('openUrl',{url})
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
  groupFilter=''
  groupPins=pairs.map(p=>p.fingerprint)
  modal='group';draw();return true
 }
 if(id==='groupFilter'){
  const tags=allGroupTags()
  groupFilter=n<0?'':(tags[n]||'')
  const shown=groupFilter?pairs.filter(p=>groupTag(p.fingerprint)===groupFilter):pairs
  groupPins=shown.map(p=>p.fingerprint)
  draw();return true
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
 if(id==='liveConnect'){
  if(!selected||!paired(selected))return notify('请先配对设备后再开启双端实时互联'),true
  notify('正在连接 '+selected.label+' 实时互联…')
  send('liveConnect',{...destination(selected),background})
  return true
 }
 if(id==='disconnectLive'){
  send('disconnectLive')
  return true
 }
 if(id==='remotePad'){
  modal='remotePad';draw();return true
 }
 if(id==='phoneControl'){
  if(!liveInfo)return notify('请先开启双端实时互联'),true
  phoneError='';modal='phoneControl';draw()
  if(!phoneShot)collaborationAction('phoneShot',0)
  return true
 }
 if(id==='phoneShot'||id==='phoneUiTree'){
  if(!liveInfo)return true
  phoneBusy=true;phoneError='';draw()
  send('liveSend',{data:{type:'phoneCmd',id:'ui-'+Date.now(),action:id==='phoneShot'?'screenshot':'uiTree',maxWidth:540,quality:68}})
  return true
 }
 if(id==='phoneGlobal'){
  if(!liveInfo||!param)return true
  send('liveSend',{data:{type:'phoneCmd',id:'ui-'+Date.now(),action:'global',key:param}})
  clearTimeout(phoneAutoRefresh);phoneAutoRefresh=setTimeout(()=>{if(modal==='phoneControl'&&liveInfo)collaborationAction('phoneShot',0)},750)
  return true
 }
 if(id==='phoneTapNode'){
  if(!liveInfo)return true
  send('liveSend',{data:{type:'phoneCmd',id:'ui-'+Date.now(),action:'tapNode',index:n}})
  clearTimeout(phoneAutoRefresh);phoneAutoRefresh=setTimeout(()=>{if(modal==='phoneControl'&&liveInfo)collaborationAction('phoneShot',0)},750)
  return true
 }
 if(id==='phoneSetText'){
  if(!liveInfo||!phoneText)return true
  send('liveSend',{data:{type:'phoneCmd',id:'ui-'+Date.now(),action:'setText',text:phoneText}})
  phoneText='';draw()
  clearTimeout(phoneAutoRefresh);phoneAutoRefresh=setTimeout(()=>{if(modal==='phoneControl'&&liveInfo)collaborationAction('phoneShot',0)},750)
  return true
 }
 if(id==='notifCenter'){
  modal='notifCenter';draw();return true
 }
 if(id==='rc'){
  if(!liveInfo)return true
  const map={click:{action:'click'},rclick:{action:'rclick'},dclick:{action:'dclick'},
   scrollUp:{action:'scroll',dy:240},scrollDown:{action:'scroll',dy:-240},lock:{action:'lock'}}
  if(map[param])send('liveSend',{data:{type:'control',...map[param]}})
  return true
 }
 if(id==='rck'||id==='rcm'){
  if(!liveInfo)return true
  send('liveSend',{data:{type:'control',action:id==='rck'?'key':'media',key:param}})
  return true
 }
 if(id==='rcText'){
  if(!liveInfo||!remoteText)return true
  send('liveSend',{data:{type:'control',action:'text',text:remoteText}})
  remoteText='';draw();return true
 }
 if(id==='notifDismiss'||id==='notifReply'){
  const item=liveNotifications[n]
  if(!item||!liveInfo)return true
  if(id==='notifDismiss'){
   send('liveSend',{data:{type:'notificationAction',key:item.key,action:'dismiss'}})
   liveNotifications.splice(n,1);draw();return true
  }
  const reply=(replyDrafts[item.key]||'').trim()
  if(!reply)return notify('请输入回复内容'),true
  send('liveSend',{data:{type:'notificationAction',key:item.key,action:'reply',text:reply}})
  replyDrafts[item.key]='';notify('已发送回复');draw();return true
 }
 if(id==='shareBrowse'){
  if(working)return notify('请先完成当前任务'),true
  sharedTarget=pairs.find(p=>p.fingerprint===selected?.fingerprint)||pairs[0]||null
  if(sharedPin!==sharedTarget?.fingerprint){sharedList=[];sharedEntries=[];sharedPath='';sharedLoaded=false}
  sharedError=''
  modal='shareBrowse';draw();return true
 }
 if(id==='browseDir'){
  const items=sharedEntries.length?sharedEntries:[]
  const dir=items[n]
  if(!dir||!dir.dir)return true
  sharedPath=sharedPath?(sharedPath+'/'+dir.name):dir.name
  return collaborationAction('collabBrowse',0)
 }
 if(id==='browseUp'){
  sharedPath=sharedPath.includes('/')?sharedPath.slice(0,sharedPath.lastIndexOf('/')):''
  return collaborationAction('collabBrowse',0)
 }
 if(['collabBrowse','collabList','collabSync','collabGet','collabPut','collabMkdir'].includes(id)){
  if(working||!sharedTarget)return true
  const action={collabBrowse:'browse',collabList:'list',collabSync:'sync',collabGet:'get',collabPut:'put',collabMkdir:'mkdir'}[id]
  let fileEntry=sharedPath
  if(action==='get'){
   const items=sharedEntries.length?sharedEntries:sharedList.map(name=>({name,dir:false}))
   const chosen=items[n]?.name||''
   if(!chosen)return true
   fileEntry=sharedPath?(sharedPath+'/'+chosen):chosen
  }else if(action==='mkdir'){
   const folder=newFolderName.trim()
   if(!folder)return notify('请输入新文件夹名称'),true
   fileEntry=sharedPath?(sharedPath+'/'+folder):folder
   newFolderName=''
  }else if(action==='list'||action==='sync'){
   fileEntry=''
  }else if(action==='put'){
   if(!files.length||folderChosen)return notify('请先在首页选择普通文件'),true
  }
  stopDiscovery();modal='';working=true;page=0;lastSource='';groupStates={};sharedError=''
  collabReturnModal='shareBrowse'
  task={received:action==='get'||action==='sync',direct:false,text:'正在请求对方共享目录…',name:fileEntry,count:1,index:1,delivered:0,peer:sharedTarget.label}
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
 if(['startRelayReceive','startRelaySend','startRelayText','startRelayBrowse'].includes(id)){
  if(working)return true
  const endpointStr=relayHost.trim(),roomStr=relayRoom.trim().toLowerCase()
  const peer=pairs.find(p=>p.fingerprint===relayPeer)
  if(!peer)return notify('请选择已配对设备'),true
  if(!/^[A-Za-z0-9.-]{1,253}:[1-9][0-9]{0,4}$/.test(endpointStr))return notify('请输入有效的中继域名和端口，例如 relay.example.org:4433'),true
  if(!/^[0-9a-f]{32}$/.test(roomStr))return notify('请输入 32 位十六进制房间码'),true
  if(id==='startRelaySend'&&(!files.length||folderChosen))return notify('跨网发送请先选择普通文件'),true
  if(id==='startRelayText'&&!draftText.trim())return notify('请先在「发文字」填入内容'),true
  save('relayHost',endpointStr);save('relayP2p',relayP2p);save('relayStun',relayStun.trim())
  stopDiscovery();modal='';working=true;page=0;lastSource='';groupStates={}
  const isRx=id==='startRelayReceive'
  task={received:isRx,direct:false,text:isRx?'正在跨网等待发送端…':'正在通过跨网通道连接…',name:isRx?'':(files[0]||''),count:isRx?1:Math.max(1,files.length),index:1,delivered:0,peer:peer.label}
  draw(true)
  const base={host:endpointStr,pin:peer.fingerprint,entry:roomStr,p2p:relayP2p,stun:relayStun.trim(),background}
  if(id==='startRelayReceive')send('relayReceive',base)
  else if(id==='startRelaySend')send('relaySend',base)
  else if(id==='startRelayText')send('relaySendText',{...base,text:draftText})
  else send('relayCollab',{...base,action:'browse',path:''})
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
  case 'firewall':
   firewallOk=!!m.ok
   return true
  case 'presence':
   presenceActive=!!m.active
   if(m.pin)localPin=m.pin
   return true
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
   sharedList=m.names||[];sharedEntries=[];sharedPath='';sharedPin=m.pin||'';sharedLoaded=true;sharedError='';collabReturnModal=''
   sharedTarget=pairs.find(p=>p.fingerprint===sharedPin)||sharedTarget
   modal='shareBrowse'
   return true
  case 'sharedBrowse':
   sharedEntries=m.entries||[];sharedPath=m.path||'';sharedPin=m.pin||'';sharedLoaded=true;sharedError='';collabReturnModal=''
   sharedTarget=pairs.find(p=>p.fingerprint===sharedPin)||sharedTarget
   modal='shareBrowse'
   return true
  case 'liveConnected':
   liveInfo={pin:m.pin,peer:m.peer,capabilities:m.capabilities||{},remoteCapabilities:null}
   if(!working&&task&&String(task.text||'').includes('实时协同'))task=null
   notify('已连接实时互联 · '+m.peer)
   return true
  case 'livePeerCaps':
   if(liveInfo&&liveInfo.pin===m.pin)liveInfo.remoteCapabilities=m.capabilities||{}
   return true
  case 'liveCapOffer':
   capOffer=m
   if(modal!=='offer')modal='capOffer'
   else notify(m.peer+' 请求开启「'+m.label+'」')
   return true
  case 'liveCapApproved':
   if(liveInfo&&liveInfo.pin===m.pin&&m.capability){
    liveInfo.remoteCapabilities={...(liveInfo.remoteCapabilities||{}),[m.capability]:true}
   }
   notify('对方已允许「'+(m.label||m.capability)+'」')
   if(modal==='phoneControl'&&m.capability==='phoneControl'){
    phoneError='';collaborationAction('phoneShot',0)
   }
   return true
  case 'androidState':
   androidState=m.data||androidState
   if(m.open){androidGuideFocus=m.focus||'';modal='androidOptions'}
   return true
  case 'androidNotifApps':
   androidNotifApps={connected:!!m.connected,apps:m.apps||[]}
   androidNotifAppDraft=(m.apps||[]).filter(a=>a.allowed).map(a=>a.pkg)
   modal='androidNotifApps'
   return true
  case 'androidNotifMessages':
   androidNotifMsgs={connected:!!m.connected,allowedCount:m.allowedCount||0,items:m.items||[]}
   modal='androidNotifMessages'
   return true
  case 'androidInbox':
   androidInboxFiles=m.files||[]
   modal='androidInbox'
   return true
  case 'androidInstallPerm':
   modal='androidInstallPerm'
   return true
  case 'winSettings':
   winSettings=m
   if(typeof m.firewallOk==='boolean')firewallOk=m.firewallOk
   if(m.open)modal='windowsSettings'
   return true
  case 'adbState':{
   const prevCount=(adbState.devices||[]).length
   adbState={busy:!!m.busy,status:m.status||adbState.status,message:m.message??adbState.message,devices:m.devices||adbState.devices||[]}
   const valid=new Set(adbState.devices.filter(d=>d.state==='device').map(d=>d.serial))
   adbSelected=adbSelected.filter(s=>valid.has(s))
   if(!adbSelected.length&&valid.size===1)adbSelected=[Array.from(valid)[0]]
   if(m.open)modal='androidDevices'
   else if(prevCount!==adbState.devices.length&&modal==='androidDevices')return true
   return modal==='androidDevices'||!!m.open
  }
  case 'liveDenied':
   if(liveInfo&&liveInfo.pin===m.pin&&m.capability){
    liveInfo.remoteCapabilities={...(liveInfo.remoteCapabilities||{}),[m.capability]:false}
   }
   notify(m.message||'对方尚未开启该功能授权')
   return true
  case 'liveDisconnected':
   liveInfo=null;phoneShot=null;phoneTree=null;phoneBusy=false;phoneError=''
   clearTimeout(phoneAutoRefresh)
   if(!working&&task&&String(task.text||'').includes('实时协同'))task=null
   notify('实时协同已断开')
   return true
  case 'livePhoneResult':{
   const res=m.data||{}
   phoneBusy=false
   if(!res.ok){
    phoneError=res.error||'控机操作失败'
    if(modal!=='phoneControl')notify(phoneError)
   }else{
    phoneError=''
    if(res.action==='screenshot'&&res.data?.base64)phoneShot=res.data
    else if(res.action==='uiTree'&&res.data)phoneTree=res.data
    else if(res.action==='setText')notify('已输入文字到手机')
   }
   return modal==='phoneControl'
  }
  case 'liveStatus':
   if(m.pin&&m.data)peerStatuses[m.pin]=m.data
   return true
  case 'liveClipboard':
   notify('已同步来自 '+m.peer+' 的剪贴板')
   return false
  case 'liveNotification':
   if(m.data?.removed){
    liveNotifications=liveNotifications.filter(n=>n.key!==m.data.key)
   }else if(m.data){
    liveNotifications=[m.data,...liveNotifications.filter(n=>n.key!==m.data.key)].slice(0,50)
   }
   return true
  case 'autoSyncState':
   autoSyncActive=!!m.enabled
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
 if(e.target.id==='relayStun')relayStun=e.target.value
 if(e.target.id==='remoteText')remoteText=e.target.value
 if(e.target.id==='phoneText'){
  phoneText=e.target.value
  const b=document.querySelector('[data-go="phoneSetText"]');if(b)b.disabled=!phoneText
 }
 if(e.target.id==='newFolderName')newFolderName=e.target.value
 if(e.target.id==='adbEndpoint'){
  adbEndpoint=e.target.value
  const b1=document.querySelector('[data-go="adbPair"]'),b2=document.querySelector('[data-go="adbConnect"]')
  if(b1)b1.disabled=adbState.busy||!adbEndpoint.trim()||!adbCode.trim()
  if(b2)b2.disabled=adbState.busy||!adbEndpoint.trim()
 }
 if(e.target.id==='adbCode'){
  adbCode=e.target.value
  const b1=document.querySelector('[data-go="adbPair"]')
  if(b1)b1.disabled=adbState.busy||!adbEndpoint.trim()||!adbCode.trim()
 }
 if(e.target.classList?.contains('replyInput'))replyDrafts[e.target.dataset.key]=e.target.value
 if(e.target.id==='devGroup'&&entry)setGroupTag(entry.fingerprint,e.target.value)
})

document.addEventListener('change',e=>{
 if(e.target.classList?.contains('groupTarget')){
  const pin=e.target.dataset.pin
  if(e.target.checked){if(!groupPins.includes(pin))groupPins.push(pin)}
  else groupPins=groupPins.filter(x=>x!==pin)
  draw()
 }
 if(e.target.classList?.contains('capToggle')&&entry){
  const cap=e.target.dataset.cap,enabled=e.target.checked
  entry[cap]=enabled
  send('pairCapability',{pin:entry.fingerprint,capability:cap,enabled})
 }
 if(e.target.id==='relayPeer'){relayPeer=e.target.value;draw()}
 if(e.target.id==='relayP2p'){relayP2p=e.target.checked;draw()}
 if(e.target.id==='winAutoToggle'){send('winShell',{auto:e.target.checked})}
 if(e.target.id==='winMenuToggle'){send('winShell',{menu:e.target.checked})}
 if(e.target.id==='adbAudioToggle'){adbAudio=e.target.checked}
 if(e.target.classList?.contains('adbDevCheck')){
  const ser=e.target.dataset.serial
  if(e.target.checked){if(!adbSelected.includes(ser))adbSelected.push(ser)}
  else adbSelected=adbSelected.filter(s=>s!==ser)
  draw()
 }
 if(e.target.classList?.contains('notifAppToggle')){
  const pkg=e.target.dataset.pkg
  if(e.target.checked){if(!androidNotifAppDraft.includes(pkg))androidNotifAppDraft.push(pkg)}
  else androidNotifAppDraft=androidNotifAppDraft.filter(p=>p!==pkg)
 }
})

// Pointer-based touchpad events for Phone -> PC remote control.
let padLast=null,padMoved=false,padTimer=0
document.addEventListener('pointerdown',e=>{
 if(e.target.id!=='touchpad'||!liveInfo)return
 padLast={x:e.clientX,y:e.clientY};padMoved=false
 e.target.setPointerCapture?.(e.pointerId)
})
document.addEventListener('pointermove',e=>{
 if(!padLast||e.target.id!=='touchpad'||!liveInfo)return
 const dx=Math.round((e.clientX-padLast.x)*1.8),dy=Math.round((e.clientY-padLast.y)*1.8)
 if(Math.abs(dx)+Math.abs(dy)<2)return
 padMoved=true;padLast={x:e.clientX,y:e.clientY}
 const now=Date.now()
 if(now-padTimer>=16){
  padTimer=now
  send('liveSend',{data:{type:'control',action:'move',dx,dy}})
 }
})
document.addEventListener('pointerup',e=>{
 if(!padLast||e.target.id!=='touchpad')return
 if(!padMoved&&liveInfo)send('liveSend',{data:{type:'control',action:'click'}})
 padLast=null
})

// Direct click-to-tap and drag-to-swipe on the phone screenshot preview inside phoneControl modal.
let phoneDown=null
document.addEventListener('pointerdown',e=>{
 const box=e.target.closest?.('#phoneScreen')
 if(!box||!liveInfo||!phoneShot)return
 const img=box.querySelector('img')||box
 const r=img.getBoundingClientRect()
 if(!r.width||!r.height)return
 phoneDown={x:Math.max(0,Math.min(1,(e.clientX-r.left)/r.width)),y:Math.max(0,Math.min(1,(e.clientY-r.top)/r.height)),t:Date.now(),r}
})
document.addEventListener('pointerup',e=>{
 if(!phoneDown||!liveInfo)return
 const start=phoneDown;phoneDown=null
 const r=start.r
 const x2=Math.max(0,Math.min(1,(e.clientX-r.left)/r.width)),y2=Math.max(0,Math.min(1,(e.clientY-r.top)/r.height))
 const dist=Math.hypot((x2-start.x)*r.width,(y2-start.y)*r.height)
 if(dist>14){
  send('liveSend',{data:{type:'phoneCmd',id:'ui-'+Date.now(),action:'swipe',x1:start.x,y1:start.y,x2,y2,ms:260}})
 }else if(Date.now()-start.t>480){
  send('liveSend',{data:{type:'phoneCmd',id:'ui-'+Date.now(),action:'longPress',x:start.x,y:start.y,ms:650}})
 }else{
  send('liveSend',{data:{type:'phoneCmd',id:'ui-'+Date.now(),action:'tap',x:start.x,y:start.y}})
 }
 clearTimeout(phoneAutoRefresh)
 phoneAutoRefresh=setTimeout(()=>{if(modal==='phoneControl'&&liveInfo)collaborationAction('phoneShot',0)},750)
})
