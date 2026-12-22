'use strict';
// Lightweight bilingual (zh-CN / en) overlay. Default is zh-CN.
;(function(){
 let lang='zh'
 try{const saved=JSON.parse(localStorage.getItem('lang')??'null');if(saved==='en'||saved==='zh')lang=saved}catch{}
 const map={
  '传送':'Transfer','设备':'Devices','任务':'Activity','授权':'Trust','设置':'Settings',
  '收件箱':'Inbox','收文件':'Receive','进行中':'Active','附近':'Nearby',
  '发送到':'Send to','连接码':'QR Code','手动连接':'Manual','全部设备':'All Devices',
  '选择文件':'Select Files','文件夹':'Folder','移除':'Clear','发送':'Send','选设备':'Choose Device',
  '拖放文件到这里':'Drop files here','选择照片或文件':'Choose photos or files',
  '支持一次选择多个文件':'Select multiple files at once',
  '发文字 / 剪贴板':'Text / Clipboard','共享目录':'Shared Folder',
  '最近传输':'Recent Transfers','查看全部':'View All',
  '完成的收发记录会显示在这里':'Completed transfers will appear here',
  '端到端加密':'End-to-End Encrypted','返回':'Back','重新查找':'Scan Again','查找中':'Scanning',
  '附近设备':'Nearby Devices','USB 与投屏':'USB & Mirror','跨网络传送':'Cross-Network Relay',
  '管理信任':'Manage Trust','管理授权':'Manage Trust','配对':'Pair','发给这台设备':'Send to Device',
  '外观':'Appearance','设计风格':'Design Style','明暗模式':'Theme Mode',
  '跟随系统':'System','浅色':'Light','深色':'Dark',
  '软件更新':'Software Update','检查更新':'Check Updates','下载更新':'Download Update','安装更新':'Install Update',
  '本机连接':'Local Connection','本机接收地址':'Local Receive Address',
  'Windows 设置':'Windows Settings','Android 存储与通知':'Android Storage & Notifications',
  '打开收件箱':'Open Inbox','打开收件箱并导出':'Open & Export Inbox',
  '清理续传缓存':'Clear Resume Cache','清空传输记录':'Clear History',
  '取消':'Cancel','完成':'Done','停止':'Stop','接收':'Accept','拒绝':'Decline',
  '开始接收':'Start Receiving','刷新本机地址':'Refresh Addresses','选择设备':'Select Device',
  '界面语言':'Language','切换为英文':'Switch to English','切换为中文':'Switch to Chinese'
 }
 function apply(root){
  if(lang!=='en'||!root)return
  document.documentElement.lang='en'
  const walker=document.createTreeWalker(root,NodeFilter.SHOW_TEXT)
  let node
  while((node=walker.nextNode())){
   const raw=node.nodeValue,trimmed=raw.trim()
   if(trimmed&&map[trimmed])node.nodeValue=raw.replace(trimmed,map[trimmed])
  }
 }
 window.AnyTossI18n={
  get:()=>lang,
  toggle:()=>{lang=lang==='zh'?'en':'zh';document.documentElement.lang=lang==='en'?'en':'zh-CN';try{localStorage.setItem('lang',JSON.stringify(lang))}catch{}},
  apply
 }
})()
