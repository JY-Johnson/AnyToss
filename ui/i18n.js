'use strict';
// Full-coverage bilingual (zh-CN / en) overlay. Default is zh-CN.
;(function(){
 let lang='zh'
 try{const saved=JSON.parse(localStorage.getItem('lang')??'null');if(saved==='en'||saved==='zh')lang=saved}catch{}
 const exact={
  '传送':'Transfer','设备':'Devices','任务':'Activity','授权':'Trust','设置':'Settings',
  '收件箱':'Inbox','收文件':'Receive','进行中':'Active','附近':'Nearby',
  '发送到':'Send to','连接码':'QR Code','手动连接':'Manual','全部设备':'All Devices',
  '选择文件':'Select Files','文件夹':'Folder','移除':'Clear','发送':'Send','选设备':'Choose Device',
  '拖放文件到这里':'Drop files here','选择照片或文件':'Choose photos or files',
  '支持一次选择多个文件':'Select multiple files at once',
  '发文字 / 剪贴板':'Text / Clipboard','共享目录':'Shared Folder','远程文件':'Remote Files',
  '双端实时互联':'Live Interconnect','实时协同':'Live Sync','遥控电脑':'Remote PC','操控手机':'Control Phone','触控板/键鼠':'Touchpad','断开互联':'Disconnect','断开协同':'Disconnect',
  '刷新画面':'Refresh Screen','读取 UI 树':'Read UI Tree','输入到手机':'Type on Phone','主页':'Home','多任务':'Recents','通知栏':'Shade',
  '最近传输':'Recent Transfers','查看全部':'View All','刚刚':'Just now',
  '完成的收发记录会显示在这里':'Completed transfers will appear here',
  '端到端加密':'End-to-End Encrypted','返回':'Back','重新搜索':'Scan Again','搜索中':'Scanning','重新查找':'Scan Again','查找中':'Scanning',
  '附近设备':'Nearby Devices','USB 与投屏':'USB & Mirror','跨网络传送':'Cross-Network Relay',
  '管理信任':'Manage Trust','管理授权':'Manage Trust','配对':'Pair','发给这台设备':'Send to Device',
  '外观':'Appearance','设计风格':'Design Style','明暗模式':'Theme Mode','飞燕':'Swift','液态玻璃':'Liquid Glass',
  '跟随系统':'System','浅色':'Light','深色':'Dark',
  '软件更新':'Software Update','检查更新':'Check Updates','下载更新':'Download Update','安装更新':'Install Update',
  '本机连接':'Local Connection','本机接收地址':'Local Receive Address',
  'Windows 设置':'Windows Settings','Windows 设置与权限':'Windows Settings & Permissions',
  'Android 存储与通知':'Android Storage & Notifications','权限指引、存储与通知':'Permission Guide, Storage & Notifications',
  '权限指引与存储':'Permission Guide & Storage','权限请求':'Permission Request',
  '允许并记住':'Allow & Remember','请求手机授权':'Request Phone Permission','请求对方授权':'Request Permission',
  '请求免确认授权':'Request Auto-Browse','请求开启通知同步':'Request Notification Sync',
  '在手机打开指引':'Open Guide on Phone','前往开启':'Open Settings','允许受限设置':'Allow Restricted Settings',
  '一键授权':'Grant Now','一键放行':'Allow Firewall','重新校验':'Re-verify','已开启':'Enabled','未开启':'Not Enabled',
  '已放行':'Allowed','未放行':'Blocked','通知同步白名单':'Notification Allowlist','保存白名单':'Save Allowlist',
  '返回指引':'Back to Guide','选择通知发送':'Pick Notification','导出收件箱文件':'Export Inbox Files',
  '允许安装随传更新':'Allow App Updates','去允许安装':'Allow Install','刷新状态':'Refresh Status',
  '选择目录':'Choose Folder','恢复默认':'Reset Default','重置':'Reset','选择…':'Choose…',
  '配置本地 Agent 权限策略':'Configure Local Agent Policy','打开 USB 与投屏':'Open USB & Mirror',
  '工具路径设置':'Tool Paths','刷新设备':'Refresh Devices','查询电量':'Battery','只读投屏':'Mirror Only',
  '投屏并控制':'Mirror & Control','USB 发送到手机':'USB Send to Phone','USB 从手机接收':'USB Receive from Phone',
  '断开通道':'Disconnect USB','无线配对':'Wireless Pair','无线连接':'Wireless Connect',
  '打开收件箱':'Open Inbox','打开收件箱并导出':'Open & Export Inbox',
  '清理续传缓存':'Clear Resume Cache','清空传输记录':'Clear History',
  '取消':'Cancel','完成':'Done','关闭':'Close','停止':'Stop','接收':'Accept','拒绝':'Decline',
  '开始接收':'Start Receiving','刷新本机地址':'Refresh Addresses','选择设备':'Select Device',
  '界面语言':'Language','切换为英文':'Switch to English','切换为中文':'Switch to Chinese',
  '发送文字或链接':'Send Text or Link','发送文字':'Send Text','读取剪贴板':'Read Clipboard',
  '收到的文字':'Received Text','打开链接':'Open Link','复制':'Copy',
  '浏览目录':'Browse','刷新目录':'Refresh','同步顶层':'Sync Top-Level','返回上级':'Up','上传已选文件':'Upload Selected','新建文件夹':'New Folder',
  '左键':'Left Click','右键':'Right Click','双击':'Double Click','上滚':'Scroll Up','下滚':'Scroll Down',
  '回车':'Enter','退格':'Backspace','上一曲':'Prev','播放/暂停':'Play/Pause','下一曲':'Next',
  '音量−':'Vol −','音量＋':'Vol +','静音':'Mute','锁屏':'Lock PC',
  '实时手机通知':'Live Phone Notifications','回复':'Reply','清除':'Dismiss',
  '换一个房间码':'New Room Code','复制房间码':'Copy Room Code','跨网发文字':'Relay Text','跨网浏览共享':'Relay Browse',
  '跨网接收':'Relay Receive','跨网发送':'Relay Send',
  '自动同步剪贴板（实时协同期间）':'Auto-sync clipboard during Live Sync',
  '实时同步手机通知与回复':'Real-time phone notifications & reply',
  '允许该设备遥控本机键鼠/媒体/锁屏':'Allow remote mouse, keyboard, media & lock',
  '允许免确认浏览并读写已共享目录':'Allow remote browse & sync of shared folder',
  '常用':'Frequent','办公':'Work','测试机':'Test Lab','全部':'All','清除分组':'Clear Group',
  '连续接收 10 分钟':'Continuous receive (10 min)',
  '允许附近设备发现本机':'Advertise to nearby devices',
  '接收时允许附近设备发现':'Advertise to nearby devices while receiving',
  '每天自动检查更新':'Check for updates daily',
  '发现新版时自动下载':'Download updates automatically',
  '离开页面后继续收发':'Keep running in background',
  '后台传输':'Background Transfer',
  '恢复逐项确认':'Require Per-File Approval','允许自动接收':'Enable Auto-Receive',
  '解除本机配对':'Unpair Device','核对并请求配对':'Verify & Pair',
  '指纹一致，配对':'Fingerprints Match, Pair','指纹一致，发送':'Fingerprints Match, Send',
  '请求发送':'Request Send','共享目录请求':'Shared Folder Request','允许本次请求':'Allow Once',
  '接收这个文件？':'Accept this file?','配对请求':'Pairing Request',
  '识别连接码':'Scan QR Code','选择图片':'Choose Image','拍照识别':'Take Photo',
  '在此区域拖动控制鼠标 · 轻点左键':'Drag to move cursor · Tap to click'
 }
 const prefixes=[
  ['双向配对 · ','Paired Devices · '],
  ['单向记住 · ','Remembered Receivers · '],
  ['当前版本 ','Current Version '],
  ['上次检查 · ','Last Checked · '],
  ['群发 (','Group Send ('],
  ['手机通知 (','Notifications ('],
  ['通知 (','Notif ('],
  ['已互联 · ','Connected · '],
  ['本机在线 · ','Online · '],
  ['实时协同已连接 · ','Live Sync Connected · '],
  ['远程文件 · ','Remote Files · '],
  ['遥控 ','Remote '],
  ['发送到 ','Send to '],
  ['与 ','Pair with ']
 ]
 function translate(text){
  const t=text.trim()
  if(exact[t])return text.replace(t,exact[t])
  for(const [zh,en] of prefixes){
   if(t.startsWith(zh))return text.replace(zh,en)
  }
  return text
 }
 function apply(root){
  if(lang!=='en'||!root)return
  document.documentElement.lang='en'
  const walker=document.createTreeWalker(root,NodeFilter.SHOW_TEXT)
  let node
  while((node=walker.nextNode())){
   if(node.nodeValue&&node.nodeValue.trim())node.nodeValue=translate(node.nodeValue)
  }
 }
 window.AnyTossI18n={
  get:()=>lang,
  toggle:()=>{lang=lang==='zh'?'en':'zh';document.documentElement.lang=lang==='en'?'en':'zh-CN';try{localStorage.setItem('lang',JSON.stringify(lang))}catch{}},
  apply
 }
})()
