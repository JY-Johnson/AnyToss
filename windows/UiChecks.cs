#if DEBUG
using Microsoft.Web.WebView2.Core;
using System.Diagnostics;
using System.Text.Json;


namespace AnyToss;

// Exercise the packaged renderer and Java bridge in an isolated WebView2 profile.
sealed partial class TossWindow {
    async Task CheckUi(){
        var core=view.CoreWebView2;
        var report=new List<string>();
        string currentDir=Path.Combine(data,"AnyToss-test");
        string stagedDir=currentDir+".pending";
        string backup=currentDir+".previous";
        Directory.CreateDirectory(currentDir);
        Directory.CreateDirectory(stagedDir);
        File.WriteAllText(Path.Combine(currentDir,"old"),"preserve");
        File.WriteAllText(Path.Combine(stagedDir,"new"),"next");
        try{
            PortableUpdate.Replace(currentDir,stagedDir,backup,()=>throw new IOException("simulated startup failure"));
            throw new Exception("Expected rollback");
        }catch(IOException e) when(e.Message=="simulated startup failure"){}
        if(!File.Exists(Path.Combine(currentDir,"old"))||Directory.Exists(backup))throw new Exception("Rollback failed");
        PortableUpdate.Replace(currentDir,stagedDir,backup,()=>{});
        if(!File.Exists(Path.Combine(currentDir,"new"))||!File.Exists(Path.Combine(backup,"old")))throw new Exception("Swap failed");
        report.Add("portable replacement, backup and rollback");
        async Task AssertJs(string js,string description) {
            var result=await core.ExecuteScriptAsync("(()=>{try{"+js+"}catch(e){return e.stack}})()");
            if(result!="true")throw new InvalidOperationException(description+" "+result);
            report.Add(description);
        }
        async Task Wait(string condition){
            for(int retry=0;retry<100;retry++){
                if(await core.ExecuteScriptAsync("Boolean("+condition+")")=="true")return;
                await Task.Delay(100);
            }
            throw new TimeoutException(condition+" "+await core.ExecuteScriptAsync("document.body?.innerText"));
        }
        async Task Picture(string file){
            await Task.Delay(130);
            await using var stream=File.Create(Path.Combine(Root,file+".png"));
            await core.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Png,stream);
        }
        await Wait("typeof addresses!=='undefined' && addresses.includes('127.0.0.1')");
        await AssertJs("return localIP===addresses[0]&&addresses.every(ip=>(adapters[ip]?.rank??3)>=(adapters[localIP]?.rank??3))","prefer active network on first launch");
        await AssertJs("return document.querySelector('#stage').getBoundingClientRect().top===0 && document.querySelector('meta[http-equiv]')?.parentElement===document.head","viewport and CSP");
        await core.ExecuteScriptAsync("localName='华硕笔记本';draw()");
        ClientSize = new Size((int)Math.Round(1024*DeviceDpi/96.0), (int)Math.Round(746*DeviceDpi/96.0));
        await Picture("home");
        await AssertJs("activate('appearance');activate('skin:1');activate('mode:2');activate('close');return !!document.querySelector('.glass.night')","theme");
        core.Reload();
        await Wait("document.querySelector('.glass.night') && typeof addresses!=='undefined' && addresses.length");
        await AssertJs("return skin===1 && scheme===2","theme saved");
        await AssertJs("""
            const has=id=>!!document.querySelector('[data-go="'+id+'"]')
            activate('page:4')
            if(!has('windowsSettings'))return 'settings'
            activate('page:1')
            if(!has('androidDevices'))return 'android'
            activate('page:0')
            if(!has('compose'))return 'compose'
            const previous=pairs
            pairs=[0,1].map(i=>({host:'192.168.31.'+(i+3),fingerprint:String(i).repeat(64),label:'测试 '+i}))
            files=['样例.txt'];draw()
            const group=has('group')
            files=[];pairs=previous;draw()
            if(!group)return 'group'
            activate('compose')
            if(!document.querySelector('#draftText')||!has('clipboardRead'))return 'compose modal'
            activate('close')
            pairs=[{host:'192.168.31.10',fingerprint:'a'.repeat(64),label:'测试设备'}]
            activate('relay')
            if(!document.querySelector('#relayHost')||!document.querySelector('#relayRoom')?.value.match(/^[0-9a-f]{32}$/))return 'relay modal'
            activate('close')
            activate('shareBrowse')
            if(!has('collabBrowse')||!has('collabSync'))return 'share modal'
            activate('close')
            onHost({kind:'liveConnected',pin:'a'.repeat(64),peer:'测试设备',capabilities:{remoteControl:true}})
            onHost({kind:'liveStatus',pin:'a'.repeat(64),data:{battery:88,charging:true}})
            onHost({kind:'liveNotification',pin:'a'.repeat(64),data:{key:'k1',app:'org.chat',title:'消息',text:'你好',canReply:true,removed:false}})
            activate('remotePad')
            if(!document.querySelector('#touchpad')||!has('rc:lock'))return 'remote pad'
            activate('close')
            activate('notifCenter')
            if(!document.querySelector('.replyInput')||!has('notifDismiss:0'))return 'notif center'
            activate('close')
            onHost({kind:'liveDisconnected',pin:'a'.repeat(64),peer:'测试设备'})
            onHost({kind:'collabOffer',id:'cid',action:'list',entry:'',peer:'测试设备',fingerprint:'a'.repeat(64)})
            if(modal!=='offer'||!document.querySelector('.sheet').textContent.includes('共享目录请求'))return 'collab offer'
            onHost({kind:'dismiss'})
            onHost({kind:'liveCapOffer',pin:'a'.repeat(64),peer:'华硕 PC',capability:'phoneControl',label:'免调试控机与 Agent 自动化'})
            if(modal!=='capOffer'||!has('answerCap:allow')||!has('answerCap:deny'))return 'cap offer modal'
            activate('close')
            onHost({kind:'winSettings',open:true,inbox:'',defaultInbox:'C:\\Users\\Demo\\AnyToss\\Inbox',shared:'',adb:'',scrcpy:'',auto:true,menu:false,firewallOk:false,isolated:false})
            if(modal!=='windowsSettings'||!has('fixFirewall')||!has('winPick:inbox'))return 'styled windows settings'
            if(document.querySelector('.sheet').scrollWidth>document.querySelector('.sheet').clientWidth+2)return 'winSettings overflow'
            activate('close')
            onHost({kind:'adbState',open:true,busy:false,status:'未连接传输通道',message:'已发现 1 台设备',devices:[{serial:'192.168.31.152:33755',model:'SM F7210',state:'device'}]})
            if(modal!=='androidDevices'||!has('adbList')||!has('adbMirror:ctrl'))return 'styled android devices'
            if(document.querySelector('.sheet').scrollWidth>document.querySelector('.sheet').clientWidth+2)return 'androidDevices overflow'
            activate('close')
            onHost({kind:'androidState',open:true,focus:'accessibility',data:{accessibility:false,postNotif:false,notifAccess:true,installPackages:true,exportDir:'未开启',exportCustom:false,shareDir:'默认收件箱',shareCustom:false,allowedNotifCount:2,sdk:34}})
            if(modal!=='androidOptions'||!has('androidOpenAccessibility')||!has('androidOpenAppDetails')||!has('androidRequestPostNotif'))return 'styled android guide'
            if(document.querySelector('.sheet').scrollWidth>document.querySelector('.sheet').clientWidth+2)return 'androidOptions overflow'
            activate('close')
            activate('lang')
            if(window.AnyTossI18n.get()!=='en'||document.documentElement.lang!=='en')return 'i18n en'
            activate('lang')
            if(window.AnyTossI18n.get()!=='zh')return 'i18n zh'
            pairs=previous;draw()
            return true
            ""","Windows settings, Android tools, text, group, relay, share, live sync, remote pad, notifications and i18n");
        await AssertJs("""
            activate('page:4')
            if(!document.querySelector('#autoCheck').checked||document.querySelector('#autoDownload').checked)return 'update defaults'
            document.querySelector('#autoCheck').click()
            if(load('autoCheck',true)||document.querySelector('#autoDownload'))return 'update opt-out'
            onHost({kind:'update',phase:'ready',current:'0.2.2',version:'0.2.3',text:'更新包已验证，可以安装',notes:'模拟更新',bytes:123})
            activate('updates');activate('installPrompt')
            if(!document.querySelector('[data-go="installUpdate"]'))return 'confirmation'
            activate('close');files=['未发送.txt'];draw()
            if(!document.querySelector('[data-go="installPrompt"]').disabled)return 'unsent selection'
            files=[];updater={phase:'idle',current:'0.2.2'};activate('page:0')
            return true
            ""","update preferences and confirmation");
        await AssertJs("""
            activate('mode:1');
            localName='华硕笔记本';
            peers=['vivo X Fold5','Tab S8+','魅族 20 Pro'].map((label,n)=>({host:'192.168.1.'+(n+1),fingerprint:String(n).repeat(64),label}));
            selected=peers[0];draw();
            return document.querySelectorAll('.peer').length===3
            ""","device shortcuts");
        await Picture("glass");
        await AssertJs("activate('mode:2');activate('appearance');return !!document.querySelector('.sheet .skins')","dark appearance settings");
        await Picture("appearance");
        await AssertJs("activate('close');activate('mode:1');activate('skin:0');return skin===0","restore swift");
        await Picture("swift");
        await AssertJs("page=5;discovered=peers;draw();return document.querySelectorAll('.node').length===3","discovery result view");
        await Picture("nearby");
        await AssertJs("activate('skin:2');activate('page:1');return !!document.querySelector('.master')","master detail");
        await Picture("material");
        await core.ExecuteScriptAsync("activate('skin:1');activate('mode:1');onHost({kind:'winSettings',open:true,inbox:'',defaultInbox:'C:\\\\Users\\\\Demo\\\\AnyToss\\\\Inbox',shared:'',adb:'',scrcpy:'',auto:true,menu:false,firewallOk:false,isolated:false})");
        await Picture("win-settings-glass");
        await core.ExecuteScriptAsync("activate('skin:2');activate('mode:1');onHost({kind:'adbState',open:true,busy:false,status:'未连接传输通道',message:'已发现 1 台设备',devices:[{serial:'192.168.31.152:33755',model:'SM F7210',state:'device'}]})");
        await Picture("adb-devices-md");
        await core.ExecuteScriptAsync("activate('skin:0');activate('mode:1');onHost({kind:'liveCapOffer',pin:'a'.repeat(64),peer:'华硕笔记本',capability:'phoneControl',label:'免调试控机与 Agent 自动化'})");
        await Picture("cap-offer-swift");
        await core.ExecuteScriptAsync("activate('close');activate('skin:2');activate('page:1')");
        MinimumSize=new Size(100,100);
        // Apply Android layout rules without opening any local file or sending data.
        await AssertJs("""
            window.checkDraw=draw;draw=(r)=>{window.checkDraw(r);document.querySelector('.app').classList.add('android')};
            activate('page:0');activate('skin:0');onHost({kind:'chosen',names:['折叠测试.pdf']});activate('confirm');
            return modal==='confirm'
            ""","confirm dialog");
        int[] widths=[320,360,412,500,599,600,720,840,859,860,1080];
        foreach(int width in widths){
            ClientSize=new Size((int)Math.Round(width*DeviceDpi/96.0),880);
            await Task.Delay(130);
            await AssertJs("""
                return modal==='confirm' && document.querySelector('.sheet').textContent.includes('折叠测试.pdf')
                    && selected.label==='vivo X Fold5' && document.querySelector('.sheet').scrollWidth<=document.querySelector('.sheet').clientWidth+1
                ""","resize "+width);
        }
        await AssertJs("activate('close');return files[0]==='折叠测试.pdf'","retain selection");
        foreach(int width in widths){
            ClientSize=new Size((int)Math.Round(width*DeviceDpi/96.0), (int)Math.Round(800*DeviceDpi/96.0));
            await Task.Delay(130);
            await AssertJs("""
                for(let s=0;s<3;s++){
                    activate('skin:'+s)
                    for(let theme of [1,2]){
                    activate('mode:'+theme)
                    for(let id=0;id<=5;id++){
                        page=id;draw();const main=document.querySelector('.main')
                        if(main.scrollWidth>main.clientWidth+2)return [window.innerWidth,s,id,main.scrollWidth,main.clientWidth]
                        if(document.querySelector('nav').getBoundingClientRect().bottom>innerHeight+1)return 'navigation clipped'
                        if(id===0&&document.querySelector('[data-go="code"]').getBoundingClientRect().height<48)return 'small touch target'
                    }
                    activate('appearance')
                    if(document.querySelector('.sheet').scrollWidth>document.querySelector('.sheet').clientWidth+2)return 'theme overflow'
                    activate('close')
                    }
                }
                page=0;activate('mode:1');activate('skin:0');return true
                ""","responsive "+width);
            if(width==360||width==720)await Picture("screen-"+width);
            if(width==360){
                await core.ExecuteScriptAsync("activate('skin:1');activate('mode:1');onHost({kind:'androidState',open:true,focus:'accessibility',data:{accessibility:false,postNotif:false,notifAccess:true,installPackages:true,exportDir:'未开启',exportCustom:false,shareDir:'默认收件箱',shareCustom:false,allowedNotifCount:2,sdk:34}})");
                await AssertJs("return modal==='androidOptions'&&document.querySelector('.sheet').scrollWidth<=document.querySelector('.sheet').clientWidth+2","android guide 360px fit");
                await Picture("android-guide-360");
                await core.ExecuteScriptAsync("activate('close');activate('skin:0')");
            }
        }
        await AssertJs("""
            activate('manual')
            const field=document.querySelector('#host')
            field.value='192.168.31.20';field.dispatchEvent(new Event('input',{bubbles:true}))
            field.focus();field.setSelectionRange(4,4)
            onHost({kind:'systemTheme',dark:true})
            return document.activeElement.id==='host'&&document.activeElement.selectionStart===4&&document.activeElement.value===manualHost
            ""","preserve editing across configuration change");
        await AssertJs("""
            activate('close');activate('code')
            if(!document.querySelector('[data-go="codeImage"]'))return 'missing code action'
            onHost({kind:'codePeer',label:'测试接收端',host:'192.168.1.99',fingerprint:'d'.repeat(64)})
            return !working&&!modal&&!known(selected)&&selected.label==='测试接收端'&&files[0]==='折叠测试.pdf'
            ""","QR selects without sending or granting trust");
        await AssertJs("""
            working=true;task={received:true,index:1,count:2,text:'等待确认'}
            lastSource='请求来源 192.168.1.99（身份未认证）'
            onHost({kind:'offer',name:'很长的测试文件名'.repeat(12)+'.pdf',hash:'a'.repeat(64),size:1234})
            return modal==='offer'&&!document.querySelector('.msg').textContent
            ""","incoming request");
        foreach(var (w,h) in new[]{(360,740),(740,310),(500,280),(720,720),(320,480)}){
            ClientSize=new Size((int)Math.Round(w*DeviceDpi/96.0),(int)Math.Round(h*DeviceDpi/96.0));
            await Task.Delay(150);
            await AssertJs("""
                if(modal!=='offer'||document.querySelector('.sheet').scrollWidth>document.querySelector('.sheet').clientWidth+2)return false
                for(let action of ['accept','decline']){
                    const r=document.querySelector('[data-go="'+action+'"]').getBoundingClientRect()
                    if(r.left<0||r.right>innerWidth||r.bottom>innerHeight||r.height<48)return [innerWidth,innerHeight,action,r.toJSON()]
                }
                return true
                """,$"offer {w}x{h}");
            if(w==740)await Picture("landscape");
        }
        await AssertJs("onHost({kind:'idle'});task=null;return !modal","dismiss incoming");
        string fixture=Path.GetFullPath(Path.Combine(Root,"../../../../../desktop/build/qr-fixture.json"));
        if(File.Exists(fixture)){
            var rows=JsonSerializer.Deserialize<string[]>(File.ReadAllText(fixture))!;
            ClientSize=new Size((int)(412*DeviceDpi/96.0),(int)(830*DeviceDpi/96.0));
            await Task.Delay(180);
            await core.ExecuteScriptAsync("working=true;task={received:true};onHost({kind:'ready',host:'192.168.31.25',code:'1a2b1a2b1a2b1a2b',qr:"+JsonSerializer.Serialize(rows)+"});draw(true)");
            await Picture("qr");
            await core.ExecuteScriptAsync("onHost({kind:'idle'});task=null;selected=null;activate('code')");
            Write(new{cmd="codeImage",path=Path.Combine(Root,"qr.png")});
            await Wait("selected && !picking");
            await AssertJs("return selected.label==='简一的折叠屏'&&selected.fingerprint==='1a2b'.repeat(16)&&!working","decode rendered QR screenshot through Java");
        }
        await AssertJs("""
            selected=null;files=[];activate('receive');localIP='127.0.0.1';advertise=false;activate('listen');return working
            ""","receive via real bridge");
        await Wait("invite && invite.code.length===16");
        await AssertJs("activate('cancel');return true","cancel");
        await Wait("!working");
        // A second engine only listens on loopback. Retry must not resend the saved prefix.
        using var peer=new Process{StartInfo=engine.StartInfo};
        peer.Start();
        peer.BeginErrorReadLine();
        void Tell(object command)=>peer.StandardInput.WriteLine(JsonSerializer.Serialize(command));
        async Task<JsonElement> Read(string kind){
            using var limit=new CancellationTokenSource(TimeSpan.FromSeconds(15));
            while(await peer.StandardOutput.ReadLineAsync(limit.Token) is string line){
                var e=JsonSerializer.Deserialize<JsonElement>(line);
                var type=e.GetProperty("kind").GetString();
                if(type==kind)return e;
                if(type=="error")throw new InvalidDataException(line);
            }
            throw new EndOfStreamException(kind);
        }
        try{
            Tell(new{data=Path.Combine(data,"peer"),inbox,password=Guid.NewGuid().ToString(),name="测试机"});
            var batch=new[]{"一.txt","二.txt","三.txt"}.Select(n=>Path.Combine(data,n)).ToArray();
            foreach(var path in batch)File.WriteAllText(path,Path.GetFileName(path));
            Choose(batch);
            await Wait("files.length===3");
            for(int round=0;round<2;round++){
                Tell(new{cmd="receive",host="127.0.0.1",advertise=false});
                var pin=(await Read("ready")).GetProperty("code").GetString();
                if(round==0)await core.ExecuteScriptAsync($"activate('manual');manualHost='127.0.0.1';manualPin='{pin}';activate('connect')");
                await AssertJs("activate('confirm');activate('send');return working","send round "+round);
                for(int n=0;n<2;n++){
                    var offer=await Read("offer");
                    if(offer.GetProperty("name").GetString()!=Path.GetFileName(batch[round+n]))
                        throw new Exception("Incorrect retry selection");
                    Tell(new{cmd="answer",id=offer.GetProperty("id").GetString(),accept=round==1||n==0});
                }
                await Read("idle");await Wait("!working");
                if(round==0){
                    if(Directory.GetFiles(inbox).Length!=1||selected.Length!=2)throw new Exception("Unexpected saved files");
                    await AssertJs("return files.join(',')==='二.txt,三.txt'","declined item and tail retained");
                }
            }
            if(selected.Length!=0||Directory.GetFiles(inbox).Length!=3||
                batch.Any(p=>File.ReadAllText(Path.Combine(inbox,Path.GetFileName(p)))!=File.ReadAllText(p)))
                throw new Exception("Retry content mismatch");
            await AssertJs("return files.length===0&&historyItems.filter(t=>t.ok).length===3","retry without duplicates");
        }finally{
            peer.StandardInput.Close();
            if(!peer.WaitForExit(2000))peer.Kill(true);
        }
        File.WriteAllLines(Path.Combine(Root,"ui-check.txt"),report);
        Close();
    }
}
#endif
