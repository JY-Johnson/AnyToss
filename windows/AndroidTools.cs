using System.Diagnostics;
using System.Text;
using System.Text.RegularExpressions;

namespace AnyToss;

// Tools are opt-in. Only act on an individually selected, authorized transport.
internal sealed class AndroidTools {
    public const int Port=43821;
    public sealed record Device(string Serial,string Model,string State){
        public override string ToString()=>Model+"   ·   "+Serial+"   ·   "+(State switch{
            "device"=>"已授权","unauthorized"=>"未授权","offline"=>"离线",_=>State});
    }
    sealed record Mapping(string Adb,string Serial,int Local,bool Reverse);
    Mapping? active;
    public int? ForwardedPort=>active is {Reverse:false}?active.Local:null;
    public string Status=>active==null?"未连接传输通道":active.Serial+(active.Reverse?"  ·  手机 → 电脑":"  ·  电脑 → 手机");

    public static bool ValidTool(string path,string file)=>Path.IsPathFullyQualified(path)&&
        !path.StartsWith('\\')&&!path.StartsWith('/')&&Path.GetFileName(path).Equals(file,StringComparison.OrdinalIgnoreCase)&&File.Exists(path);
    public static string? OnPath(string file)=>(Environment.GetEnvironmentVariable("PATH")??"").Split(';')
        .Select(dir=>dir.Trim().Trim('"')).Where(Path.IsPathFullyQualified)
        .Select(dir=>Path.Combine(dir,file)).FirstOrDefault(path=>ValidTool(path,file));
    public static string Find(DesktopPrefs prefs,string file){
        string? path=file=="adb.exe"?prefs.Adb:prefs.Scrcpy;
        if(path!=null){
            if(ValidTool(path,file))return path;
            throw new IOException("所选工具不可用，请在 Windows 设置中重新选择 "+file);
        }
        string bundled=Path.Combine(AppContext.BaseDirectory,"tools","scrcpy",file);
        if(ValidTool(bundled,file))return bundled;
        if(file=="adb.exe"){
            if(prefs.Scrcpy!=null){
                string sibling=Path.Combine(Path.GetDirectoryName(prefs.Scrcpy)??"",file);
                if(ValidTool(sibling,file))return sibling;
            }
            string sdk=Path.Combine(Environment.GetEnvironmentVariable("ANDROID_HOME")??"","platform-tools",file);
            if(ValidTool(sdk,file))return sdk;
        }
        return OnPath(file)??throw new IOException("请先在 Windows 设置中选择 "+file);
    }

    public static IEnumerable<Device> Parse(string output){
        foreach(string line in output.Split('\n')){
            string[] words=line.Split((char[]?)null,StringSplitOptions.RemoveEmptyEntries);
            if(words.Length<2||words[1] is not ("device" or "unauthorized" or "offline" or "recovery" or "sideload")
              ||!Regex.IsMatch(words[0],@"^[A-Za-z0-9_\[][A-Za-z0-9.:\[\]_%\-]{0,191}$"))continue;
            string model=words.FirstOrDefault(w=>w.StartsWith("model:"))?[6..].Replace('_',' ')??"Android";
            yield return new Device(words[0],model,words[1]);
        }
    }
    static async Task<string> Adb(string path,params string[] args){
        var start=new ProcessStartInfo(path){WorkingDirectory=Path.GetDirectoryName(path),UseShellExecute=false,
            CreateNoWindow=true,RedirectStandardOutput=true,RedirectStandardError=true,StandardOutputEncoding=Encoding.UTF8};
        foreach(string arg in args)start.ArgumentList.Add(arg);
        using var process=Process.Start(start)??throw new IOException("无法启动 ADB");
        using var timeout=new CancellationTokenSource(9000);
        try{
            var output=process.StandardOutput.ReadToEndAsync(timeout.Token);
            var error=process.StandardError.ReadToEndAsync(timeout.Token);
            await process.WaitForExitAsync(timeout.Token).ConfigureAwait(false);
            await Task.WhenAll(output,error).ConfigureAwait(false);
            if(process.ExitCode!=0)throw new IOException("ADB 操作失败 · "+error.Result.Trim());
            return output.Result.Trim();
        }catch(OperationCanceledException){
            if(!process.HasExited)process.Kill();
            throw new IOException("ADB 操作超时，请检查设备连接");
        }
    }
    public static async Task<Device[]> List(string adb)=>Parse(await Adb(adb,"devices","-l")).ToArray();
    public static async Task<string> Battery(string adb,Device d){
        string info=await Adb(adb,"-s",d.Serial,"shell","dumpsys","battery");
        var level=Regex.Match(info,@"(?m)^\s*level:\s*(\d+)");
        return level.Success?d.Model+"  ·  电量 "+level.Groups[1].Value+"%":"设备未返回电量";
    }
    public static Task<string> Media(string adb,Device d,int key){
        if(key is not (85 or 87 or 88 or 24 or 25))throw new ArgumentException("无效媒体按键");
        return Adb(adb,"-s",d.Serial,"shell","input","keyevent",key.ToString());
    }
    public static async Task<string> PairWireless(string adb,string endpoint,string code){
        if(!Regex.IsMatch(endpoint,@"^[A-Za-z0-9.\[\]:_-]{3,128}:[1-9][0-9]{0,4}$"))throw new IOException("请输入有效的配对地址，例如 192.168.1.10:37123");
        if(!Regex.IsMatch(code,@"^\d{6}$"))throw new IOException("请输入手机显示的 6 位无线调试配对码");
        return await Adb(adb,"pair",endpoint,code);
    }
    public static async Task<string> ConnectWireless(string adb,string endpoint){
        if(!Regex.IsMatch(endpoint,@"^[A-Za-z0-9.\[\]:_-]{3,128}:[1-9][0-9]{0,4}$"))throw new IOException("请输入有效的连接地址，例如 192.168.1.10:5555");
        return await Adb(adb,"connect",endpoint);
    }
    public static async Task Mirror(string adb,string scrcpy,Device d,bool control,bool audio=false,Rectangle? bounds=null){
        var start=new ProcessStartInfo(scrcpy){UseShellExecute=false,CreateNoWindow=true,WorkingDirectory=Path.GetDirectoryName(scrcpy),
            ArgumentList={"--serial="+d.Serial,"--no-clipboard-autosync"}};
        start.Environment["ADB"]=adb;
        if(!audio)start.ArgumentList.Add("--no-audio");
        if(!control)start.ArgumentList.Add("--no-control");
        if(bounds is Rectangle b){
            start.ArgumentList.Add("--window-x="+b.X);
            start.ArgumentList.Add("--window-y="+b.Y);
            start.ArgumentList.Add("--window-width="+b.Width);
            start.ArgumentList.Add("--window-height="+b.Height);
        }
        using var process=Process.Start(start)??throw new IOException("无法启动 scrcpy");
        if(await Task.Run(()=>process.WaitForExit(1200))&&process.ExitCode!=0)throw new IOException("投屏启动失败，请检查 scrcpy 版本和设备授权");
    }
    public static async Task<int> MirrorMany(string adb,string scrcpy,Device[] devices,bool control,bool audio){
        if(devices.Length==0)throw new IOException("请先选中至少一台已授权设备");
        var area=Screen.PrimaryScreen?.WorkingArea??new Rectangle(40,40,1280,760);
        int cols=Math.Min(devices.Length,3),rows=(devices.Length+cols-1)/cols;
        int w=Math.Max(320,(area.Width-40)/cols),h=Math.Max(480,(area.Height-40)/rows);
        for(int i=0;i<devices.Length;i++){
            var rect=new Rectangle(area.X+20+(i%cols)*w,area.Y+20+(i/cols)*h,w-12,h-12);
            await Mirror(adb,scrcpy,devices[i],control,audio,devices.Length>1?rect:null);
        }
        return devices.Length;
    }
    public async Task Connect(string adb,Device d,bool reverse){
        await Disconnect();
        string endpoint="tcp:"+Port;
        if(reverse){
            await Adb(adb,"-s",d.Serial,"reverse","--no-rebind",endpoint,endpoint);
            active=new(adb,d.Serial,Port,true);
        }else{
            string value=await Adb(adb,"-s",d.Serial,"forward","tcp:0",endpoint);
            if(!int.TryParse(value,out int port)||port is <1 or >65535)throw new IOException("需要支持动态端口的 ADB");
            active=new(adb,d.Serial,port,false);
        }
    }
    public async Task Disconnect(){
        if(active is not {} link)return;
        string direction=link.Reverse?"reverse":"forward";
        string endpoint="tcp:"+link.Local;
        string mappings=await Adb(link.Adb,"-s",link.Serial,direction,"--list").ConfigureAwait(false);
        // Do not remove a port that was rebound elsewhere after disconnection.
        if(mappings.Split('\n').Select(s=>s.Split((char[]?)null,StringSplitOptions.RemoveEmptyEntries))
            .Any(f=>f.Length==3&&(link.Reverse||f[0]==link.Serial)&&f[1]==endpoint&&f[2]=="tcp:"+Port))
            await Adb(link.Adb,"-s",link.Serial,direction,"--remove",endpoint).ConfigureAwait(false);
        active=null;
    }
    public void Close(){
        try{Disconnect().Wait(2400);}catch(AggregateException){/* A disconnected USB transport is removed by adb. */}
    }
}

sealed partial class TossWindow {
    bool adbBusy;
    AndroidTools.Device[] adbCache=[];

    void OpenAndroidDevices(){
        if(!ready||installing)return;
        EmitAdbState(open:true,busy:false,message:"点击「刷新设备」扫描 USB 或无线调试设备，支持多机同时投屏。");
    }

    void EmitAdbState(bool open=false,bool? busy=null,string? message=null){
        Emit(new{
            kind="adbState",
            open,
            busy=busy??adbBusy,
            status=android.Status,
            message=message??"",
            devices=adbCache.Select(d=>new{serial=d.Serial,model=d.Model,state=d.State}).ToArray()
        });
    }

    async void RunAdbAsync(Func<Task<string>> operation){
        if(adbBusy||!ready||installing)return;
        adbBusy=true;
        EmitAdbState(busy:true,message:"正在执行…");
        try{
            string msg=await operation();
            adbBusy=false;
            EmitAdbState(busy:false,message:msg);
        }catch(Exception ex){
            adbBusy=false;
            EmitAdbState(busy:false,message:ex.Message);
        }
    }

    void HandleAdbCommand(string cmd,System.Text.Json.JsonElement m){
        string Adb()=>AndroidTools.Find(prefs,"adb.exe");
        AndroidTools.Device[] ResolveDevices(System.Text.Json.JsonElement el){
            var wanted=new HashSet<string>();
            if(el.TryGetProperty("serials",out var arr)&&arr.ValueKind==System.Text.Json.JsonValueKind.Array){
                foreach(var s in arr.EnumerateArray())if(s.GetString() is string str)wanted.Add(str);
            }else if(el.TryGetProperty("serial",out var single)&&single.GetString() is string s1){
                wanted.Add(s1);
            }
            var matched=adbCache.Where(d=>d.State=="device"&&(wanted.Count==0||wanted.Contains(d.Serial))).ToArray();
            if(wanted.Count>0)return matched;
            return matched.Length>0?[matched[0]]:[];
        }
        AndroidTools.Device OneDevice(System.Text.Json.JsonElement el){
            var arr=ResolveDevices(el);
            return arr.FirstOrDefault()??throw new IOException("请先刷新并选中已授权的设备");
        }
        switch(cmd){
            case "adbList":
                RunAdbAsync(async ()=>{
                    adbCache=await AndroidTools.List(Adb());
                    return adbCache.Length==0?"未发现设备，请检查数据线或先完成无线调试连接。":"已发现 "+adbCache.Length+" 台设备，可多选平铺投屏。";
                });
                break;
            case "adbBattery":{
                var d=OneDevice(m);
                RunAdbAsync(()=>AndroidTools.Battery(Adb(),d));
                break;
            }
            case "adbMirror":{
                var targets=ResolveDevices(m);
                bool control=m.TryGetProperty("control",out var c)&&c.ValueKind==System.Text.Json.JsonValueKind.True;
                bool audio=m.TryGetProperty("audio",out var a)&&a.ValueKind==System.Text.Json.JsonValueKind.True;
                RunAdbAsync(async ()=>{
                    if(targets.Length==0)throw new IOException("请先刷新并勾选至少一台已授权设备");
                    int n=await AndroidTools.MirrorMany(Adb(),AndroidTools.Find(prefs,"scrcpy.exe"),targets,control,audio);
                    return "已为 "+n+" 台设备启动 scrcpy。关闭投屏窗口即可停止。";
                });
                break;
            }
            case "adbMedia":{
                var d=OneDevice(m);
                int key=m.GetProperty("key").GetInt32();
                string label=m.TryGetProperty("label",out var lbl)?(lbl.GetString()??"媒体"):"媒体";
                RunAdbAsync(async ()=>{
                    await AndroidTools.Media(Adb(),d,key);
                    return d.Model+" · 已发送"+label+"按键";
                });
                break;
            }
            case "adbUsb":{
                string mode=m.GetProperty("mode").GetString()??"";
                if(mode=="disconnect"){
                    RunAdbAsync(async ()=>{
                        if(running)throw new IOException("请先结束当前传输任务");
                        await android.Disconnect();
                        return "USB 传输通道已断开";
                    });
                }else{
                    var d=OneDevice(m);
                    bool reverse=mode=="receive";
                    RunAdbAsync(async ()=>{
                        if(running)throw new IOException("请先结束当前传输任务");
                        await android.Connect(Adb(),d,reverse);
                        if(!reverse){
                            Emit(new{kind="usbTarget",host="127.0.0.1",port=android.ForwardedPort,label=d.Model});
                            return "已建立 USB 发送通道 · 请在手动连接中输入手机指纹";
                        }
                        return "已建立 USB 接收通道 · 请在电脑接收页选择 127.0.0.1，手机手动连 127.0.0.1";
                    });
                }
                break;
            }
            case "adbPair":{
                string ep=m.TryGetProperty("endpoint",out var e1)?(e1.GetString()??"").Trim():"";
                string code=m.TryGetProperty("code",out var e2)?(e2.GetString()??"").Trim():"";
                RunAdbAsync(()=>AndroidTools.PairWireless(Adb(),ep,code));
                break;
            }
            case "adbConnect":{
                string ep=m.TryGetProperty("endpoint",out var e1)?(e1.GetString()??"").Trim():"";
                RunAdbAsync(async ()=>{
                    string res=await AndroidTools.ConnectWireless(Adb(),ep);
                    adbCache=await AndroidTools.List(Adb());
                    return res;
                });
                break;
            }
        }
    }
}
