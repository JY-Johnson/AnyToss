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
            EmitWinSettings(false);
            Emit(new{kind="notice",text=ok?"已放行 Windows 防火墙局域网端口 43821 / 43822":"未完成防火墙放行，请确认管理员授权提示"});
        }catch(Exception){
            Emit(new{kind="notice",text="已取消防火墙放行"});
        }
    }

    void EmitWinSettings(bool open){
        if(!ready||installing)return;
        string fallback=isolated?Path.Combine(data,"Inbox"):DefaultInbox;
        Emit(new{
            kind="winSettings",
            open,
            inbox=prefs.Inbox??"",
            defaultInbox=fallback,
            shared=prefs.Shared??"",
            adb=prefs.Adb??"",
            scrcpy=prefs.Scrcpy??"",
            auto=!isolated&&ShellSetup.Auto,
            menu=!isolated&&ShellSetup.Menu,
            firewallOk=!Checking&&HasFirewallRule(),
            isolated
        });
    }

    void PickWinSetting(string field){
        if(!ready||installing)return;
        string? receive=prefs.Inbox,share=prefs.Shared,adb=prefs.Adb,scrcpy=prefs.Scrcpy;
        string fallback=isolated?Path.Combine(data,"Inbox"):DefaultInbox;
        if(field is "inbox" or "shared"){
            string desc=field=="inbox"?"选择随传接收目录":"选择远程只读/协同共享目录（请勿包含私密文件）";
            string initial=field=="inbox"?(receive??fallback):(share??inbox);
            using var picker=new FolderBrowserDialog{Description=desc,UseDescriptionForTitle=true,SelectedPath=initial};
            if(picker.ShowDialog(this)!=DialogResult.OK)return;
            string chosen=picker.SelectedPath;
            if(chosen==Path.GetPathRoot(chosen)||chosen.StartsWith('\\'))throw new IOException("请选择本机子目录");
            if(field=="inbox")receive=chosen;
            else share=chosen;
        }else if(field is "adb" or "scrcpy"){
            string tool=field=="adb"?"adb.exe":"scrcpy.exe";
            using var picker=new OpenFileDialog{Title="选择可信来源的 "+tool,Filter=tool+"|"+tool};
            if(picker.ShowDialog(this)!=DialogResult.OK)return;
            if(!AndroidTools.ValidTool(picker.FileName,tool))throw new IOException("请选择本机的 "+tool);
            if(field=="adb")adb=picker.FileName;
            else scrcpy=picker.FileName;
        }else return;
        SaveWinPrefs(new DesktopPrefs(receive,share,adb,scrcpy),field=="inbox");
    }

    void ResetWinSetting(string field){
        if(!ready||installing)return;
        var next=field switch{
            "inbox"=>prefs with{Inbox=null},
            "shared"=>prefs with{Shared=null},
            "adb"=>prefs with{Adb=null},
            "scrcpy"=>prefs with{Scrcpy=null},
            _=>prefs
        };
        SaveWinPrefs(next,field=="inbox");
    }

    void SaveWinPrefs(DesktopPrefs next,bool inboxChanged){
        bool shareChanged=next.Shared!=prefs.Shared;
        next.Save(data);
        prefs=next;
        if(shareChanged)Write(new{cmd="shareDirectory",path=string.IsNullOrWhiteSpace(next.Shared)?inbox:next.Shared});
        EmitWinSettings(false);
        string fallback=isolated?Path.Combine(data,"Inbox"):DefaultInbox;
        Emit(new{kind="notice",text=inboxChanged&&(next.Inbox??fallback)!=inbox?"接收目录将在重启随传后生效":"Windows 设置已保存"});
    }

    void ToggleWinShell(bool? auto,bool? menu){
        if(!ready||installing||isolated)return;
        try{
            ShellSetup.Apply(auto??ShellSetup.Auto,menu??ShellSetup.Menu);
            EmitWinSettings(false);
            Emit(new{kind="notice",text="系统集成设置已更新"});
        }catch(Exception ex){
            EmitWinSettings(false);
            Emit(new{kind="notice",text=ex.Message});
        }
    }

    void ConfigureAgent(){
        string script=Path.Combine(Root,"agent","anytoss_mcp.py");
        if(!File.Exists(script))throw new IOException("当前安装包未包含本地 Agent");
        string python=AndroidTools.OnPath("python.exe")??throw new IOException("需要先安装 Python 并将其加入 PATH");
        using var child=Process.Start(new ProcessStartInfo(python){UseShellExecute=false,WorkingDirectory=Root,CreateNoWindow=true,
            ArgumentList={script,"--configure","--config",Path.Combine(data,"agent","policy.json")}});
    }
}
