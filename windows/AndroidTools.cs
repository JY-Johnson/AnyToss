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
    public static async Task Mirror(string adb,string scrcpy,Device d,bool control){
        var start=new ProcessStartInfo(scrcpy){UseShellExecute=false,CreateNoWindow=true,WorkingDirectory=Path.GetDirectoryName(scrcpy),
            ArgumentList={"--serial="+d.Serial,"--no-clipboard-autosync","--no-audio"}};
        start.Environment["ADB"]=adb;
        if(!control)start.ArgumentList.Add("--no-control");
        using var process=Process.Start(start)??throw new IOException("无法启动 scrcpy");
        if(await Task.Run(()=>process.WaitForExit(1200))&&process.ExitCode!=0)throw new IOException("投屏启动失败，请检查 scrcpy 版本和设备授权");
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
    void Devices(){
        if(!ready||installing)return;
        using var form=Dialog("随传 · Android 设备",530);
        Caption(form,"仅用于已授权的 ADB 设备。点击刷新后启动本机 ADB。日常局域网互传无需调试权限。",16,48);
        var list=new ListBox{Left=20,Top=66,Width=540,Height=125,HorizontalScrollbar=true};
        form.Controls.Add(list);
        var status=Caption(form,"请连接设备并刷新列表。",398,60);
        var connection=Caption(form,android.Status,275);
        bool busy=false;
        form.FormClosing+=(_,e)=>{if(busy&&e.CloseReason==CloseReason.UserClosing)e.Cancel=true;};
        async void Run(Func<Task<string>> operation){
            if(busy)return;
            busy=true;
            status.Text="正在执行…";
            foreach(Control item in form.Controls)if(item is Button or ListBox)item.Enabled=false;
            try{status.Text=await operation();}
            catch(Exception ex){status.Text=ex.Message;}
            finally{
                busy=false;
                connection.Text=android.Status;
                foreach(Control item in form.Controls)if(item is Button or ListBox)item.Enabled=true;
            }
        }
        string Adb()=>AndroidTools.Find(prefs,"adb.exe");
        AndroidTools.Device Device()=>list.SelectedItem is AndroidTools.Device{State:"device"} d?d:
            throw new IOException("请选中列表中已授权的设备");
        void RequireIdle(){if(running)throw new IOException("请先结束当前传输任务");}
        ButtonAt(form,"刷新设备",20,196,124,()=>Run(async ()=>{
            list.Items.Clear();
            var devices=await AndroidTools.List(Adb());
            list.Items.AddRange(devices);
            if(devices.Length==1)list.SelectedIndex=0;
            return devices.Length==0?"未发现设备，请检查数据线和已有的调试授权。":"请选择已授权设备后操作，未授权或离线设备不可用。";
        }));
        ButtonAt(form,"查询电量",156,196,124,()=>Run(()=>AndroidTools.Battery(Adb(),Device())));
        void Project(bool control)=>Run(async ()=>{
            var device=Device();
            if(control&&MessageBox.Show(form,"授权本次投屏使用键盘和鼠标控制 "+device+"？","投屏控制",
                MessageBoxButtons.YesNo,MessageBoxIcon.Question,MessageBoxDefaultButton.Button2)!=DialogResult.Yes)return "已取消控制";
            await AndroidTools.Mirror(Adb(),AndroidTools.Find(prefs,"scrcpy.exe"),device,control);
            return "已启动 scrcpy。关闭投屏窗口即可停止，自动同步剪贴板和音频已关闭。";
        });
        ButtonAt(form,"只读投屏",292,196,124,()=>Project(false));
        ButtonAt(form,"投屏并控制",428,196,132,()=>Project(true));
        string[] labels=["上一曲","播放 / 暂停","下一曲","音量 −","音量 ＋"];
        int[] keys=[88,85,87,25,24];
        for(int i=0;i<keys.Length;i++){
            int index=i;
            ButtonAt(form,labels[index],20+110*i,236,100,()=>Run(async ()=>{
                var device=Device();
                await AndroidTools.Media(Adb(),device,keys[index]);
                return device.Model+" · 已发送"+labels[index]+"按键";
            }));
        }
        ButtonAt(form,"USB 发送到手机",20,308,172,()=>Run(async ()=>{
            RequireIdle();
            var device=Device();
            await android.Connect(Adb(),device,false);
            Emit(new{kind="usbTarget",host="127.0.0.1",port=android.ForwardedPort,label=device.Model});
            form.BeginInvoke(form.Close);
            return "已连接";
        }));
        ButtonAt(form,"USB 从手机接收",204,308,172,()=>Run(async ()=>{
            RequireIdle();
            await android.Connect(Adb(),Device(),true);
            return "关闭此窗口，在电脑接收页选择 127.0.0.1 并开始接收。手机手动输入 127.0.0.1 和电脑指纹发送。";
        }));
        ButtonAt(form,"断开传输通道",388,308,172,()=>Run(async ()=>{
            RequireIdle();
            await android.Disconnect();
            return "传输通道已断开";
        }));
        Caption(form,"接收端请使用 127.0.0.1 并开始接收。发送端仍需核对指纹。使用后请断开传输通道。",350,46);
        ButtonAt(form,"工具设置…",20,474,136,()=>{form.Close();Post(Settings);});
        form.CancelButton=ButtonAt(form,"关闭",448,474,112,form.Close);
        form.ShowDialog(this);
    }
}
