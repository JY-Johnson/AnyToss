using System.Diagnostics;
using System.IO.Pipes;
using System.Text.Json;
using Microsoft.Win32;

namespace AnyToss;

// This channel can bring the window forward and select local items. It cannot initiate a transfer.
internal static class LocalLaunch {
    const int MaxMessage=128*1024;
    const PipeOptions Options=PipeOptions.Asynchronous|PipeOptions.CurrentUserOnly;
    public static async Task<bool> Forward(string pipe,string[] args){
        try{
            byte[] body=JsonSerializer.SerializeToUtf8Bytes(args);
            if(body.Length>MaxMessage)return false;
            using var time=new CancellationTokenSource(4000);
            using var channel=new NamedPipeClientStream(".",pipe,PipeDirection.InOut,Options);
            await channel.ConnectAsync(time.Token).ConfigureAwait(false);
            await channel.WriteAsync(BitConverter.GetBytes(body.Length),time.Token).ConfigureAwait(false);
            await channel.WriteAsync(body,time.Token).ConfigureAwait(false);
            byte[] ack=new byte[1];
            await channel.ReadExactlyAsync(ack,time.Token).ConfigureAwait(false);
            return ack[0]==1;
        }catch(Exception){return false;}
    }
    public static async Task Listen(string pipe,Action<string[]> receive,CancellationToken stop){
        while(!stop.IsCancellationRequested){
            try{
                using var channel=new NamedPipeServerStream(pipe,PipeDirection.InOut,1,PipeTransmissionMode.Byte,Options);
                await channel.WaitForConnectionAsync(stop).ConfigureAwait(false);
                using var time=CancellationTokenSource.CreateLinkedTokenSource(stop);
                time.CancelAfter(2000);
                byte[] header=new byte[4];
                await channel.ReadExactlyAsync(header,time.Token).ConfigureAwait(false);
                int size=BitConverter.ToInt32(header);
                if(size is <2 or >MaxMessage)continue;
                byte[] body=new byte[size];
                await channel.ReadExactlyAsync(body,time.Token).ConfigureAwait(false);
                if(JsonSerializer.Deserialize<string[]>(body) is not {} args || args.Any(a=>a==null))continue;
                receive(args);
                await channel.WriteAsync(new byte[]{1},time.Token).ConfigureAwait(false);
            }catch(OperationCanceledException){}
             catch(JsonException){}
             catch(IOException){await Task.Delay(80).ConfigureAwait(false);}
             catch(UnauthorizedAccessException){return;}
        }
    }
}

internal sealed record DesktopPrefs(string? Inbox=null,string? Shared=null,string? Adb=null,string? Scrcpy=null){
    static string FileName(string data)=>Path.Combine(data,"windows.json");
    public static DesktopPrefs Load(string data){
        try{return JsonSerializer.Deserialize<DesktopPrefs>(File.ReadAllBytes(FileName(data)))??new();}
        catch(Exception e) when(e is IOException or JsonException or UnauthorizedAccessException){return new();}
    }
    public void Save(string data){
        string file=FileName(data);
        File.WriteAllBytes(file+".tmp",JsonSerializer.SerializeToUtf8Bytes(this));
        File.Move(file+".tmp",file,true);
    }
}

// Registry entries are per user. Do not take over another installation's settings.
internal static class ShellSetup {
    const string Run=@"Software\Microsoft\Windows\CurrentVersion\Run";
    static readonly string[] Verbs=[@"Software\Classes\*\shell\AnyToss.Send",@"Software\Classes\Directory\shell\AnyToss.Send"];
    static readonly string Exe="\""+Application.ExecutablePath+"\"";
    static string Command=>Exe+" --send \"%1\"";
    static string Startup=>Exe+" --tray";
    static string? Read(string path,string? name=null){
        using var key=Registry.CurrentUser.OpenSubKey(path);
        return key?.GetValue(name) as string;
    }
    public static bool Auto=>Read(Run,"AnyToss")==Startup;
    public static bool Menu=>Verbs.Any(path=>Read(path+@"\command")==Command);
    public static void Apply(bool auto,bool menu){
        if(auto&&Read(Run,"AnyToss") is string run&&run!=Startup)
            throw new IOException("另一个安装目录已启用登录启动，请先在原版关闭。");
        if(menu&&Verbs.Any(path=>Read(path+@"\command") is string send&&send!=Command))
            throw new IOException("另一个安装目录已启用右键菜单，请先在原版关闭。");
        if(auto!=Auto){
            using var key=Registry.CurrentUser.CreateSubKey(Run);
            if(auto)key.SetValue("AnyToss",Startup);else key.DeleteValue("AnyToss",false);
        }
        foreach(string path in Verbs){
            if(menu){
                using var key=Registry.CurrentUser.CreateSubKey(path);
                key.SetValue(null,"通过随传发送");
                key.SetValue("Icon",Exe);
                key.SetValue("MultiSelectModel","Single");
                using var command=key.CreateSubKey("command");
                command.SetValue(null,Command);
            }else if(Read(path+@"\command")==Command)Registry.CurrentUser.DeleteSubKeyTree(path,false);
        }
    }
}

sealed partial class TossWindow {
    readonly CancellationTokenSource shutdown=new();
    readonly AndroidTools android=new();
    readonly bool isolated;
    DesktopPrefs prefs;
    string[]? pending;
    bool ready,sendingFiles;

    void Launch(string[] args){
        Restore();
        if(args is not ["--send",_,..])return;
        if(!ready){pending=args;return;}
        if(running||installing){Emit(new{kind="notice",text="任务进行中，请稍后重新选择文件"});return;}
        string[] paths=args[1..];
        if(paths.Length>100||paths.Any(p=>!Path.IsPathFullyQualified(p)||p.StartsWith('\\')||p.StartsWith('/'))){
            Emit(new{kind="notice",text="请选择本机文件或文件夹"});return;
        }
        if(paths.Length==1&&Directory.Exists(paths[0])){
            string name=Path.GetFileName(paths[0]);
            if(name.Length==0){Emit(new{kind="notice",text="请选择子目录"});return;}
            selectedFolder=paths[0];selected=[];
            Emit(new{kind="chosen",names=new[]{name+".zip"},folder=true});
        }else Choose(paths);
    }

    object TransferRequest(string cmd,JsonElement m){
        if(cmd=="sendMany"){
            if(selectedFolder!=null||selected.Length==0)throw new IOException("群发请先选择普通文件");
            var targets=m.GetProperty("targets").EnumerateArray().Select(t=>new{
                host=t.GetProperty("host").GetString(),pin=t.GetProperty("pin").GetString()
            }).ToArray();
            return new{cmd,targets,files=selected};
        }
        string? host=m.GetProperty("host").GetString(),pin=m.GetProperty("pin").GetString();
        bool p2p=m.TryGetProperty("p2p",out var p2pEl)&&p2pEl.ValueKind==JsonValueKind.True;
        string? stun=m.TryGetProperty("stun",out var stunEl)&&stunEl.ValueKind==JsonValueKind.String?stunEl.GetString():null;
        if(cmd is "relaySend" or "relayReceive" or "relaySendText" or "relayCollab"){
            string? room=m.GetProperty("entry").GetString();
            if(cmd=="relayReceive")return new{cmd,host,pin,entry=room,p2p,stun};
            if(cmd=="relaySendText")return new{cmd,host,pin,entry=room,text=m.GetProperty("text").GetString(),p2p,stun};
            if(cmd=="relayCollab")return new{cmd,host,pin,entry=room,action=m.GetProperty("action").GetString(),
                path=m.TryGetProperty("path",out var pEl)?pEl.GetString():"",files=selected,p2p,stun};
            if(selectedFolder!=null||selected.Length==0)throw new IOException("跨网发送请先选择普通文件");
            return new{cmd,host,pin,entry=room,files=selected,p2p,stun};
        }
        if(cmd=="collab"){
            string? action=m.GetProperty("action").GetString();
            return new{cmd,host,pin,action,
                entry=m.TryGetProperty("entry",out var entry)?entry.GetString():"",
                files=action=="put"?selected:Array.Empty<string>()};
        }
        int port=m.TryGetProperty("port",out var value)&&value.ValueKind!=JsonValueKind.Null?value.GetInt32():AndroidTools.Port;
        if(port!=AndroidTools.Port&&(host!="127.0.0.1"||port!=android.ForwardedPort))
            throw new IOException("请重新连接 USB 设备");
        return cmd switch {
            "send"=>new{cmd,host,pin,port,files=selected,folder=selectedFolder},
            "sendText"=>new{cmd,host,pin,port,text=m.GetProperty("text").GetString()},
            "pair"=>new{cmd,host,pin,port},
            "liveConnect"=>new{cmd,host,pin,port},
            _=>throw new ArgumentException("操作无效")
        };
    }

    static Form Dialog(string title,int height){
        var form=new Form{Text=title,StartPosition=FormStartPosition.CenterParent,MinimizeBox=false,
            MaximizeBox=false,ShowInTaskbar=false,AutoScaleMode=AutoScaleMode.Dpi,AutoScaleDimensions=new SizeF(96,96),
            ClientSize=new Size(580,height),FormBorderStyle=FormBorderStyle.FixedDialog,AutoScroll=true,
            Font=new Font("Microsoft YaHei UI",9.5F)};
        return form;
    }
    static Label Caption(Form form,string text,int y,int height=26){
        var label=new Label{Text=text,Left=20,Top=y,Width=540,Height=height,UseMnemonic=false,AutoEllipsis=true};
        form.Controls.Add(label);
        return label;
    }
    static Button ButtonAt(Form form,string text,int x,int y,int width,Action click){
        var button=new Button{Text=text,Left=x,Top=y,Width=width,Height=34,UseVisualStyleBackColor=true};
        button.Click+=(_,_)=>{try{click();}catch(Exception e){MessageBox.Show(form,e.Message,"AnyToss");}};
        form.Controls.Add(button);
        return button;
    }

    static bool HasFirewallRule(){
        try{
            using var p=Process.Start(new ProcessStartInfo("netsh","advfirewall firewall show rule name=\"AnyToss LAN TCP\""){
                UseShellExecute=false,CreateNoWindow=true,RedirectStandardOutput=true,RedirectStandardError=true
            });
            if(p==null)return false;
            string outText=p.StandardOutput.ReadToEnd();
            p.WaitForExit(3000);
            return p.ExitCode==0&&outText.Contains("43821");
        }catch{return false;}
    }

    void FixFirewall(){
        string java=Path.Combine(Root,"runtime","bin","java.exe");
        string prog=File.Exists(java)?$" program=\"{java}\"":"";
        string script=
            $"netsh advfirewall firewall delete rule name=\"AnyToss LAN TCP\" >nul 2>&1 & "+
            $"netsh advfirewall firewall delete rule name=\"AnyToss LAN UDP\" >nul 2>&1 & "+
            $"netsh advfirewall firewall add rule name=\"AnyToss LAN TCP\" dir=in action=allow protocol=TCP localport=43821 profile=private,domain{prog} & "+
            $"netsh advfirewall firewall add rule name=\"AnyToss LAN UDP\" dir=in action=allow protocol=UDP localport=43822 profile=private,domain{prog}";
        try{
            using var p=Process.Start(new ProcessStartInfo("cmd.exe","/c "+script){
                UseShellExecute=true,Verb="runas",WindowStyle=ProcessWindowStyle.Hidden
            });
            p?.WaitForExit(15000);
            bool ok=HasFirewallRule();
            Emit(new{kind="firewall",ok});
            Emit(new{kind="notice",text=ok?"已放行 Windows 防火墙局域网端口 43821 / 43822":"未完成防火墙放行，请确认管理员授权提示"});
        }catch(Exception){
            Emit(new{kind="notice",text="已取消防火墙放行"});
        }
    }

    void Settings(){
        if(!ready||installing)return;
        using var form=Dialog("随传 · Windows 设置",554);
        string? receive=prefs.Inbox,share=prefs.Shared,adb=prefs.Adb,scrcpy=prefs.Scrcpy;
        string fallback=isolated?Path.Combine(data,"Inbox"):DefaultInbox;
        void PathField(int y,string title,string? current,string empty,string? tool,Action<string?> set){
            Caption(form,title,y);
            var path=new TextBox{ReadOnly=true,Left=20,Top=y+29,Width=348,Text=current??empty};
            form.Controls.Add(path);
            ButtonAt(form,"选择…",376,y+25,86,()=>{
                if(tool==null){
                    using var picker=new FolderBrowserDialog{Description=title,UseDescriptionForTitle=true,SelectedPath=path.Text};
                    if(picker.ShowDialog(form)==DialogResult.OK){
                        string chosen=picker.SelectedPath;
                        if(chosen==Path.GetPathRoot(chosen)||chosen.StartsWith('\\'))throw new IOException("请选择本机子目录");
                        path.Text=chosen;set(chosen);
                    }
                }else{
                    using var picker=new OpenFileDialog{Title="选择可信来源的 "+tool,Filter=tool+"|"+tool};
                    if(picker.ShowDialog(form)==DialogResult.OK){
                        if(!AndroidTools.ValidTool(picker.FileName,tool))throw new IOException("请选择本机的 "+tool);
                        path.Text=picker.FileName;set(path.Text);
                    }
                }
            });
            ButtonAt(form,"重置",470,y+25,88,()=>{path.Text=empty;set(null);});
        }
        PathField(18,"接收目录 · 下次启动生效，已接收文件保留在原处",receive,fallback,null,x=>receive=x);
        PathField(88,"远程共享目录 · 留空默认共享随传收件箱（对方访问需你确认或开启免确认授权）",share,"默认（随传收件箱）",null,x=>share=x);
        PathField(158,"ADB · 仅在主动使用 Android 工具时运行",adb,"自动查找 adb.exe","adb.exe",x=>adb=x);
        PathField(228,"投屏工具 · 请使用可信的 scrcpy 安装包",scrcpy,"自动查找 scrcpy.exe","scrcpy.exe",x=>scrcpy=x);
        var auto=new CheckBox{Text="登录 Windows 后启动到托盘",AutoSize=true,Left=20,Top=307,Enabled=!isolated,Checked=!isolated&&ShellSetup.Auto};
        var menu=new CheckBox{Text="资源管理器右键「通过随传发送」",AutoSize=true,Left=20,Top=341,Enabled=!isolated,Checked=!isolated&&ShellSetup.Menu};
        form.Controls.AddRange([auto,menu]);
        Caption(form,isolated?"隔离测试模式 · 不写入登录启动和右键菜单。":"只影响当前用户。Windows 11 可在「显示更多选项」中找到右键菜单。",382,48);
        ButtonAt(form,"放行局域网防火墙…",20,438,168,FixFirewall);
        ButtonAt(form,"配置本地 Agent…",196,438,156,ConfigureAgent);
        form.CancelButton=ButtonAt(form,"取消",368,494,90,form.Close);
        form.AcceptButton=ButtonAt(form,"保存",466,494,92,()=>{
            if(share!=prefs.Shared&&share!=null&&MessageBox.Show(form,
                "请确认该目录内没有私密文件。允许通过随传以只读方式共享以下目录？\n\n"+share,
                "确认共享",MessageBoxButtons.YesNo,MessageBoxIcon.Warning,MessageBoxDefaultButton.Button2)!=DialogResult.Yes)return;
            var next=new DesktopPrefs(receive,share,adb,scrcpy);
            if(!isolated)ShellSetup.Apply(auto.Checked,menu.Checked);
            next.Save(data);
            if(share!=prefs.Shared)Write(new{cmd="shareDirectory",path=string.IsNullOrWhiteSpace(share)?inbox:share});
            prefs=next;
            form.Close();
            Emit(new{kind="notice",text=(receive??fallback)==inbox?"Windows 设置已保存":"接收目录将在重启随传后生效"});
        });
        form.ShowDialog(this);
    }

    void ConfigureAgent(){
        string script=Path.Combine(Root,"agent","anytoss_mcp.py");
        if(!File.Exists(script))throw new IOException("当前安装包未包含本地 Agent");
        string python=AndroidTools.OnPath("python.exe")??throw new IOException("需要先安装 Python 并将其加入 PATH");
        using var child=Process.Start(new ProcessStartInfo(python){UseShellExecute=false,WorkingDirectory=Root,CreateNoWindow=true,
            ArgumentList={script,"--configure","--config",Path.Combine(data,"agent","policy.json")}});
    }
}
