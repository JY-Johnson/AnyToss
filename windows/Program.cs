using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using System.Security.Cryptography;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace AnyToss;

internal static class Program {
    [STAThread]
    static void Main(string[] args) {
        ApplicationConfiguration.Initialize();
        if(args is ["--apply-update",var id]&&int.TryParse(id,out var pid)){
            PortableUpdate.Apply(pid);
            return;
        }
#if DEBUG
        if(args is ["--check-integrations"]){IntegrationChecks.Run().GetAwaiter().GetResult();return;}
#endif
        var profile=TossWindow.Checking?"-check":args is ["--isolated"]?"-test":"";
        var pipeName="AnyToss-"+Process.GetCurrentProcess().SessionId+profile;
        using var mutex = new Mutex(true, @"Local\AnyToss-Window"+profile, out bool owner);
        if (!owner) {
            if(args is not ["--tray"] && !LocalLaunch.Forward(pipeName,args).GetAwaiter().GetResult())
                MessageBox.Show("随传已在运行，请从系统托盘打开。","AnyToss");
            return;
        }
        Application.Run(new TossWindow(pipeName,args));
    }
}

sealed partial class TossWindow : Form {
    internal static bool Checking {
        get {
#if DEBUG
            return Environment.GetCommandLineArgs().Contains("--check-ui");
#else
            return false;
#endif
        }
    }
    const string Origin = "https://anytoss.invalid/";
    static readonly string Root = AppContext.BaseDirectory;
    readonly string data = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "AnyToss");
    static readonly string DefaultInbox = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "AnyToss", "Inbox");
    readonly string inbox;
    readonly WebView2 view = new() { Dock=DockStyle.Fill };
    readonly NotifyIcon tray = new();
    readonly Process engine = new();
    readonly object engineWriteLock = new();
    LiveBridge? liveBridge;
    string[] selected = [];
    string? selectedFolder;
    bool running, closing, started, installing, liveActive, suppressClipboard;
    const int WM_CLIPBOARDUPDATE = 0x031D;

    public TossWindow(string pipeName,string[] args) {
        isolated=args is ["--isolated"]||Checking;
        if(Checking) {
            data = Path.Combine(Path.GetTempPath(), "anytoss-check-" + Guid.NewGuid().ToString("N"));
            ShowInTaskbar = false;
            Opacity = 0;
        }else if(isolated)data+="-Test";
        prefs=DesktopPrefs.Load(data);
        inbox=prefs.Inbox??(isolated?Path.Combine(data,"Inbox"):DefaultInbox);
        Text = "AnyToss · 随传"+(isolated&&!Checking?" · 隔离测试":"");
        StartPosition = FormStartPosition.CenterScreen;
        MinimumSize = new Size(410,540);
        ClientSize = new Size(996,750);
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        Controls.Add(view);
        tray.Icon = Icon;
        tray.Text = Text;
        tray.ContextMenuStrip = new ContextMenuStrip();
        tray.ContextMenuStrip.Items.Add("打开随传",null,(_,_)=>Restore());
        tray.ContextMenuStrip.Items.Add("打开收件箱",null,(_,_)=>{try{Inbox();}catch(Exception ex){MessageBox.Show(ex.Message,Text);}});
        tray.ContextMenuStrip.Items.Add("Windows 设置",null,(_,_)=>{Restore();EmitWinSettings(true);});
        tray.ContextMenuStrip.Items.Add("Android 设备",null,(_,_)=>{Restore();OpenAndroidDevices();});
        tray.ContextMenuStrip.Items.Add("退出",null,(_,_)=>Close());
        tray.DoubleClick += (_,_)=>Restore();
        tray.BalloonTipClicked += (_,_)=>Restore();
        tray.Visible = !Checking;
        if (!Checking) {
            Padding = new Padding(2);
            BackColor = Color.FromArgb(255, 255, 255);
            HandleCreated += (_, _) => WindowChrome.ApplyRoundedShadow(Handle);
        }
        Resize += (_,_)=> {
            if(WindowState==FormWindowState.Minimized) Hide();
            else if(!Checking){
                Padding = WindowState == FormWindowState.Maximized ? Padding.Empty : new Padding(2);
                if(ready) Emit(new{kind="winState",maximized=WindowState==FormWindowState.Maximized});
            }
        };
        Shown += async (_,_)=>{
            try {
                if(args is ["--tray"])Hide();
                if(args is ["--send", ..])Launch(args);
                if(!Checking) _=LocalLaunch.Listen(pipeName,a=>Post(()=>Launch(a)),shutdown.Token);
                await Init();
#if DEBUG
                if(Checking) await CheckUi();
#endif
            } catch(Exception e){
                if(Checking){
                    File.WriteAllText(Path.Combine(Root,"ui-error.txt"),e.ToString());
                    Environment.ExitCode=1;
                } else MessageBox.Show("启动失败，检查 WebView2 与运行环境。\n"+e.Message, Text);
                Close();
            }
        };
    }

    void SendLocalBattery(){
        var p=SystemInformation.PowerStatus;
        int pct=p.BatteryLifePercent<=1f&&p.BatteryLifePercent>=0f?(int)Math.Round(p.BatteryLifePercent*100):-1;
        bool charging=p.PowerLineStatus==PowerLineStatus.Online;
        Write(new{cmd="liveSend",data=new{type="status",battery=pct,charging,platform="windows",name=Environment.MachineName}});
    }

    protected override void WndProc(ref Message m){
        if(!Checking&&m.Msg==WindowChrome.WM_NCCALCSIZE&&WindowChrome.HandleNcCalcSize(this,ref m))return;
        if(!Checking&&m.Msg==WindowChrome.WM_NCHITTEST&&WindowChrome.HandleNcHitTest(this,ref m))return;
        if(m.Msg==WM_CLIPBOARDUPDATE&&liveActive&&!suppressClipboard&&!Checking){
            try{
                if(Clipboard.ContainsText()){
                    string text=Clipboard.GetText();
                    if(text.Length is >0 and <=65536)
                        Write(new{cmd="liveSend",data=new{type="clipboard",text}});
                }
            }catch(ExternalException){}
        }
        base.WndProc(ref m);
    }

    void Restore(){ Show();WindowState=FormWindowState.Normal;Activate(); }
    void Inbox(){ Directory.CreateDirectory(inbox);Process.Start(new ProcessStartInfo(inbox){UseShellExecute=true}); }

    string Password(){
        string file=Path.Combine(data,"identity.bin");
        if(!File.Exists(file)){
            byte[] bytes=RandomNumberGenerator.GetBytes(32);
            File.WriteAllBytes(file,ProtectedData.Protect(bytes,null,DataProtectionScope.CurrentUser));
        }
        return Convert.ToHexString(ProtectedData.Unprotect(File.ReadAllBytes(file),null,DataProtectionScope.CurrentUser));
    }

    // Only rank addresses already offered by the transport. No network probes.
    static Dictionary<string,object> AdapterHints(){
        var hints=new Dictionary<string,object>();
        try{
            foreach(var nic in NetworkInterface.GetAllNetworkInterfaces()){
                if(nic.OperationalStatus!=OperationalStatus.Up)continue;
                var info=nic.GetIPProperties();
                bool gateway=info.GatewayAddresses.Any(g=>g.Address.AddressFamily==AddressFamily.InterNetwork);
                int rank=(nic.NetworkInterfaceType,gateway) switch {
                    (NetworkInterfaceType.Wireless80211,true)=>0,
                    (NetworkInterfaceType.Ethernet,true)=>1,
                    _=>2
                };
                foreach(var unicast in info.UnicastAddresses)
                    if(unicast.Address.AddressFamily==AddressFamily.InterNetwork)
                        hints.TryAdd(unicast.Address.ToString(),new{label=nic.Name,rank});
            }
        }catch(NetworkInformationException){ /* Keep Java's address order if unavailable. */ }
        return hints;
    }

    async Task Init(){
        Directory.CreateDirectory(data);
        var env=await CoreWebView2Environment.CreateAsync(null,Path.Combine(data,"WebView"));
        await view.EnsureCoreWebView2Async(env);
        var core=view.CoreWebView2;
        core.Settings.AreDefaultContextMenusEnabled=false;
        core.Settings.AreDevToolsEnabled=false;
        core.Settings.AreBrowserAcceleratorKeysEnabled=false;
        core.Settings.AreHostObjectsAllowed=false;
        core.Settings.IsPasswordAutosaveEnabled=false;
        core.Settings.IsGeneralAutofillEnabled=false;
        core.SetVirtualHostNameToFolderMapping("anytoss.invalid",Path.Combine(Root,"ui"),CoreWebView2HostResourceAccessKind.DenyCors);
        core.NavigationStarting+=(_,e)=>{e.Cancel=e.Uri!=Origin+"index.html" || (running && core.Source==e.Uri);};
        core.NewWindowRequested+=(_,e)=>e.Handled=true;
        core.PermissionRequested+=(_,e)=>e.State=CoreWebView2PermissionState.Deny;
        core.WebMessageReceived+=Message;
        string java=Path.Combine(Root,"runtime","bin","java.exe");
        if(!File.Exists(java)) java=Path.Combine(Environment.GetEnvironmentVariable("JAVA_HOME")??"", "bin","java.exe");
        engine.StartInfo=new ProcessStartInfo{
            FileName=java, WorkingDirectory=Root, UseShellExecute=false, CreateNoWindow=true,
            RedirectStandardError=true,RedirectStandardOutput=true,RedirectStandardInput=true,
            StandardOutputEncoding=Encoding.UTF8, StandardInputEncoding=new UTF8Encoding(false),
            ArgumentList={"-jar","AnyToss.jar","--window"}
        };
        engine.OutputDataReceived+=(_,e)=>{
            if(e.Data is not string line||closing)return;
            Post(()=>{
                using var parsed=JsonDocument.Parse(line);
                string? kind=parsed.RootElement.GetProperty("kind").GetString();
                if(kind=="installWindows"){
                    Install(parsed.RootElement.GetProperty("version").GetString()!,
                            parsed.RootElement.GetProperty("sha256").GetString()!);
                    return;
                }
                if(kind=="init"){
                    Emit(new{kind="adapters",hints=AdapterHints()});
                }
                if(kind=="result"&&sendingFiles&&parsed.RootElement.GetProperty("state").GetString()=="DELIVERED" &&
                    !(parsed.RootElement.TryGetProperty("textOnly",out var textOnly)&&textOnly.ValueKind==JsonValueKind.True)){
                    if(selectedFolder!=null)selectedFolder=null;
                    else if(selected.Length>0)selected=selected[1..];
                }
                if(kind is "liveConnected" or "liveDisconnected" or "liveStatus" or "livePeerCaps" or "livePhoneResult")
                    liveBridge?.OnEvent(kind,parsed.RootElement);
                if(kind=="liveConnected"){
                    liveActive=true;
                    if(!Checking&&IsHandleCreated)RemoteInput.AddClipboardFormatListener(Handle);
                    SendLocalBattery();
                }
                if(kind=="liveDisconnected"){
                    if(liveActive){
                        liveActive=false;
                        if(!Checking&&IsHandleCreated)RemoteInput.RemoveClipboardFormatListener(Handle);
                    }
                }
                if(kind=="liveClipboard"&&!Checking&&parsed.RootElement.TryGetProperty("text",out var clipEl)){
                    string? txt=clipEl.GetString();
                    if(!string.IsNullOrEmpty(txt)&&txt.Length<=65536){
                        suppressClipboard=true;
                        try{Clipboard.SetText(txt);}catch(ExternalException){}
                        finally{suppressClipboard=false;}
                    }
                }
                if(kind=="liveControl"&&!Checking&&parsed.RootElement.TryGetProperty("data",out var ctrlEl)){
                    RemoteInput.Execute(ctrlEl);
                }
                if(kind=="liveNotification"&&!Checking&&parsed.RootElement.TryGetProperty("data",out var notifEl)){
                    bool removed=notifEl.TryGetProperty("removed",out var rem)&&rem.ValueKind==JsonValueKind.True;
                    if(!removed){
                        string title=notifEl.TryGetProperty("title",out var t)?(t.GetString()??"手机通知"):"手机通知";
                        string body=notifEl.TryGetProperty("text",out var b)?(b.GetString()??""):"";
                        if(!string.IsNullOrWhiteSpace(title+body))
                            tray.ShowBalloonTip(4000,title,body.Length>180?body[..180]:body,ToolTipIcon.Info);
                    }
                }
                if(kind=="liveOpenGuide"){
                    EmitWinSettings(true);
                    return;
                }
                if(kind=="idle")running=sendingFiles=false;
                if((kind is "offer" or "pairOffer" or "collabOffer" or "liveCapOffer")&&!Visible)tray.ShowBalloonTip(4000,"AnyToss","收到新请求，请打开随传确认。",ToolTipIcon.Info);
                core.PostWebMessageAsJson(line);
                if(kind=="init"){
                    ready=true;
                    Emit(new{kind="inboxPath",path=inbox});
                    if(!Checking)Emit(new{kind="firewall",ok=HasFirewallRule()});
                    if(pending!=null){Launch(pending);pending=null;}
                }
            });
        };
        engine.Exited+=(_,_)=>Post(()=>{
            running=false;
            Emit(new{kind="error",text="传输服务已停止，请重新启动随传"});
            Emit(new{kind="idle"});
        });
        engine.EnableRaisingEvents=true;
        engine.Start();
        started=true;
        engine.BeginOutputReadLine();
        engine.BeginErrorReadLine();
        Directory.CreateDirectory(inbox);
        if(!Checking)liveBridge=new LiveBridge(data,obj=>Write(obj));
        Write(new{data,inbox,password=Password(),name=Environment.MachineName});
        Write(new{cmd="shareDirectory",path=string.IsNullOrWhiteSpace(prefs.Shared)?inbox:prefs.Shared});
        core.Navigate(Origin+"index.html");
    }

    void Post(Action action){
        if(closing||!IsHandleCreated)return;
        try { BeginInvoke(()=>{if(!closing)action();}); } catch(InvalidOperationException) {}
    }
    void Write(object msg) {
        lock (engineWriteLock) {
            if (!closing && started && !engine.HasExited)
                engine.StandardInput.WriteLine(JsonSerializer.Serialize(msg));
        }
    }
    void Emit(object msg) => view.CoreWebView2.PostWebMessageAsJson(JsonSerializer.Serialize(msg));
    void Choose(string[] paths){
        if(running||installing)return;
        if(paths.Length>100||paths.Any(p=>!File.Exists(p))){
            Emit(new{kind="notice",text="请一次选择 1 至 100 个普通文件"});return;
        }
        selectedFolder=null;
        selected=paths;
        Emit(new{kind="chosen",names=paths.Select(Path.GetFileName).ToArray()});
    }
    void Message(object? sender, CoreWebView2WebMessageReceivedEventArgs e){
        if(e.Source!=Origin+"index.html")return;
        try{
            using var doc=JsonDocument.Parse(e.WebMessageAsJson);
            var m=doc.RootElement;
            string? cmd=m.GetProperty("cmd").GetString();
            if(installing)return;
#if DEBUG
            if(Checking&&cmd=="updateCheck")return;
#endif
            switch(cmd){
                case "windowsSettings":Post(()=>EmitWinSettings(true));break;
                case "winPick":{
                    string f=m.GetProperty("field").GetString()??"";
                    Post(()=>{try{PickWinSetting(f);}catch(Exception ex){Emit(new{kind="notice",text=ex.Message});}});
                    break;
                }
                case "winReset":{
                    string f=m.GetProperty("field").GetString()??"";
                    Post(()=>ResetWinSetting(f));
                    break;
                }
                case "winShell":{
                    bool? autoVal=m.TryGetProperty("auto",out var a1)&&a1.ValueKind is JsonValueKind.True or JsonValueKind.False?a1.GetBoolean():null;
                    bool? menuVal=m.TryGetProperty("menu",out var m1)&&m1.ValueKind is JsonValueKind.True or JsonValueKind.False?m1.GetBoolean():null;
                    Post(()=>ToggleWinShell(autoVal,menuVal));
                    break;
                }
                case "winConfigureAgent":
                    Post(()=>{try{ConfigureAgent();Emit(new{kind="notice",text="已打开本地 Agent 权限配置"});}catch(Exception ex){Emit(new{kind="notice",text=ex.Message});}});
                    break;
                case "winDrag":if(!Checking)WindowChrome.BeginDrag(Handle);break;
                case "winMin":if(!Checking)WindowState=FormWindowState.Minimized;break;
                case "winMax":
                    if(!Checking){
                        WindowState=WindowState==FormWindowState.Maximized?FormWindowState.Normal:FormWindowState.Maximized;
                        Emit(new{kind="winState",maximized=WindowState==FormWindowState.Maximized});
                    }
                    break;
                case "winClose":if(!Checking)Close();break;
                case "fixFirewall":if(!Checking)Post(FixFirewall);break;
                case "androidDevices":Post(OpenAndroidDevices);break;
                case "adbList":case "adbBattery":case "adbMirror":case "adbMedia":case "adbUsb":case "adbPair":case "adbConnect":{
                    var clone=m.Clone();
                    Post(()=>{try{HandleAdbCommand(cmd,clone);}catch(Exception ex){EmitAdbState(busy:false,message:ex.Message);}});
                    break;
                }
                case "presence":
                    if(!Checking)Write(new{cmd,enabled=m.TryGetProperty("enabled",out var en)&&en.ValueKind==JsonValueKind.True,
                        advertise=!m.TryGetProperty("advertise",out var adv)||adv.ValueKind!=JsonValueKind.False});
                    break;
                case "disconnectLive":Write(new{cmd});break;
                case "liveConnect":
                    Write(TransferRequest(cmd,m));
                    break;
                case "clipboardRead":
                    string clip=Clipboard.GetText();
                    if(clip.Length>65536)throw new IOException("剪贴板文字超过 65536 个字符");
                    Emit(new{kind="clipboard",text=clip});break;
                case "clipboardWrite":
                    string copy=m.GetProperty("text").GetString()??"";
                    if(copy.Length is 0 or >65536)throw new IOException("请复制 1 至 65536 个字符");
                    Clipboard.SetText(copy);Emit(new{kind="notice",text="已复制到剪贴板"});break;
                case "updateStatus":case "updateDownload":case "updateCheck":case "updateInstall":
                    if(isolated&&cmd=="updateInstall"){Emit(new{kind="notice",text="隔离测试版不应用更新"});return;}
                    if(cmd=="updateInstall"&&(running||selected.Length!=0||selectedFolder!=null)){
                        Emit(new{kind="notice",text="请先完成传输或移除待发文件"});return;
                    }
                    Write(new{cmd,autoDownload=m.TryGetProperty("autoDownload",out var auto)&&auto.ValueKind==JsonValueKind.True});
                    break;
                case "codeImage":
                    if(running)break;
                    using(var picker=new OpenFileDialog{Title="随传 · 读取连接码",Filter="二维码图片|*.png;*.jpg;*.jpeg"}){
                        if(picker.ShowDialog(this)==DialogResult.OK)Write(new{cmd,path=picker.FileName});
                    }
                    break;
                case "folder":
                    if(running)break;
                    using(var picker=new FolderBrowserDialog{Description="选择要打包成 ZIP 的文件夹",UseDescriptionForTitle=true}){
                        if(picker.ShowDialog(this)==DialogResult.OK){
                            string name=Path.GetFileName(picker.SelectedPath);
                            if(string.IsNullOrEmpty(name)){Emit(new{kind="notice",text="请选择子目录"});break;}
                            selectedFolder=picker.SelectedPath;
                            selected=[];
                            Emit(new{kind="chosen",names=new[]{name+".zip"},folder=true});
                        }
                    }
                    break;
                case "pick":
                    using(var picker=new OpenFileDialog{Title="随传 · 选择本地文件",Multiselect=true}){
                        if(picker.ShowDialog(this)==DialogResult.OK)Choose(picker.FileNames);
                    }
                    break;
                case "drop":
                    Choose(e.AdditionalObjects.OfType<CoreWebView2File>().Select(f=>f.Path).ToArray());break;
                case "clear":Choose([]);break;
                case "inbox":Inbox();break;
                case "appearance":
                    if(!Checking&&m.TryGetProperty("dark",out var dk))
                        BackColor=dk.GetBoolean()?Color.FromArgb(24,25,30):Color.FromArgb(255,255,255);
                    break;
                case "openUrl":
                    string url=m.GetProperty("url").GetString()??"";
                    if(Uri.TryCreate(url,UriKind.Absolute,out var parsedUri)&&(parsedUri.Scheme=="https"||parsedUri.Scheme=="http"))
                        Process.Start(new ProcessStartInfo(parsedUri.AbsoluteUri){UseShellExecute=true});
                    break;
                case "autoSync":
                    Write(new{cmd,path=m.TryGetProperty("path",out var sp)?sp.GetString():"",pin=m.TryGetProperty("pin",out var ap)?ap.GetString():""});
                    break;
                case "liveSend":
                    if(m.TryGetProperty("data",out var liveData))Write(new{cmd,data=liveData});
                    break;
                case "pairCapability":
                    Write(new{cmd,pin=m.GetProperty("pin").GetString(),capability=m.GetProperty("capability").GetString(),enabled=m.GetProperty("enabled").GetBoolean()});
                    break;
                case "answerCap":
                    Write(new{cmd,pin=m.GetProperty("pin").GetString(),capability=m.GetProperty("capability").GetString(),allow=m.GetProperty("allow").GetBoolean()});
                    break;
                case "pair":
                case "send":
                case "sendText":
                case "sendMany":
                case "collab":
                case "relaySend":
                case "relaySendText":
                case "relayCollab":
                case "relayReceive":
                    if(running)return;
                    Write(TransferRequest(cmd,m));
                    running=true;
                    sendingFiles=cmd is "send" or "relaySend";
                    break;
                case "pairPermission":case "unpair":
                    Write(new{cmd,pin=m.GetProperty("pin").GetString(),enabled=m.TryGetProperty("enabled",out var enable)&&enable.ValueKind==JsonValueKind.True});
                    break;
                case "clearParts":Write(new{cmd});break;
                case "receive":
                    if(running)return;
                    Write(new{cmd,host=m.GetProperty("host").GetString(),advertise=m.GetProperty("advertise").GetBoolean(),
                        continuous=m.TryGetProperty("continuous",out var more)&&more.ValueKind==JsonValueKind.True});
                    running=true;
                    break;
                case "answer":Write(new{cmd,id=m.GetProperty("id").GetString(),accept=m.GetProperty("accept").GetBoolean()});break;
                case "init":case "scan":case "stopScan":case "cancel":Write(new{cmd});break;
            }
        }catch(Exception ex){
            Emit(new{kind="notice",text="操作失败 · "+ex.Message});
            if(!running||engine.HasExited)Emit(new{kind="idle"});
        }
    }

    async void Install(string version,string hash){
        if(installing||running||closing||selected.Length!=0||selectedFolder!=null)return;
        installing=true;
        try {
            await Task.Run(()=>PortableUpdate.Prepare(data,version,hash));
            installing=false;
            Close();
        }catch(Exception ex){
            installing=false;
            Emit(new{kind="notice",text="未能应用更新，请检查目录写入权限或手动解压新版。"+ex.Message});
        }
    }

    protected override void OnFormClosing(FormClosingEventArgs e){
        if(installing&&e.CloseReason==CloseReason.UserClosing){e.Cancel=true;return;}
        if(!Checking && running && e.CloseReason==CloseReason.UserClosing &&
            MessageBox.Show("退出会停止正在进行的任务。若要继续，请最小化到托盘。仍要退出吗？",
                Text,MessageBoxButtons.YesNo,MessageBoxIcon.Warning,MessageBoxDefaultButton.Button2)!=DialogResult.Yes){
            e.Cancel=true;return;
        }
        closing=true;
        liveBridge?.Dispose();
        shutdown.Cancel();
        android.Close();
        tray.Visible=false;tray.Dispose();
        if(started&&!engine.HasExited){
            engine.StandardInput.Close();
            if(!engine.WaitForExit(2500))engine.Kill(true);
        }
        engine.Dispose();
        base.OnFormClosing(e);
    }
}
