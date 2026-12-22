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
    void Devices(){
        if(!ready||installing)return;
        using var form=Dialog("随传 · Android 设备（支持多机投屏与无线配对）",605);
        Caption(form,"支持按住 Ctrl/Shift 多选设备同时平铺投屏。点击刷新后启动本机 ADB；日常局域网互传无需调试权限。",14,44);
        var list=new ListBox{Left=20,Top=62,Width=540,Height=118,HorizontalScrollbar=true,SelectionMode=SelectionMode.MultiExtended};
        form.Controls.Add(list);
        var audioBox=new CheckBox{Text="投屏时转发手机音频（需 Android 11+ 与新版 scrcpy）",AutoSize=true,Left=20,Top=184};
        form.Controls.Add(audioBox);
        var status=Caption(form,"请连接设备并刷新列表，或使用下方无线调试配对。",474,56);
        var connection=Caption(form,android.Status,312);
        bool busy=false;
        form.FormClosing+=(_,e)=>{if(busy&&e.CloseReason==CloseReason.UserClosing)e.Cancel=true;};
        async void Run(Func<Task<string>> operation){
            if(busy)return;
            busy=true;
            status.Text="正在执行…";
            foreach(Control item in form.Controls)if(item is Button or ListBox or TextBox)item.Enabled=false;
            try{status.Text=await operation();}
            catch(Exception ex){status.Text=ex.Message;}
            finally{
                busy=false;
                connection.Text=android.Status;
                foreach(Control item in form.Controls)if(item is Button or ListBox or TextBox)item.Enabled=true;
            }
        }
        string Adb()=>AndroidTools.Find(prefs,"adb.exe");
        AndroidTools.Device[] SelectedDevices()=>list.SelectedItems.OfType<AndroidTools.Device>().Where(d=>d.State=="device").ToArray();
        AndroidTools.Device Device()=>SelectedDevices().FirstOrDefault()??
            throw new IOException("请选中列表中已授权的设备");
        void RequireIdle(){if(running)throw new IOException("请先结束当前传输任务");}
        ButtonAt(form,"刷新设备",20,214,124,()=>Run(async ()=>{
            list.Items.Clear();
            var devices=await AndroidTools.List(Adb());
            list.Items.AddRange(devices);
            if(devices.Length==1)list.SelectedIndex=0;
            return devices.Length==0?"未发现设备，请检查数据线或先完成无线调试连接。":"已发现 "+devices.Length+" 台设备。可多选同时平铺投屏。";
        }));
        ButtonAt(form,"查询电量",156,214,124,()=>Run(()=>AndroidTools.Battery(Adb(),Device())));
        void Project(bool control)=>Run(async ()=>{
            var targets=SelectedDevices();
            if(targets.Length==0)throw new IOException("请至少选中一台已授权设备");
            if(control&&MessageBox.Show(form,"授权本次投屏使用键盘和鼠标控制 "+string.Join("、",targets.Select(d=>d.Model))+"？","投屏控制",
                MessageBoxButtons.YesNo,MessageBoxIcon.Question,MessageBoxDefaultButton.Button2)!=DialogResult.Yes)return "已取消控制";
            int n=await AndroidTools.MirrorMany(Adb(),AndroidTools.Find(prefs,"scrcpy.exe"),targets,control,audioBox.Checked);
            return "已为 "+n+" 台设备启动 scrcpy。关闭投屏窗口即可停止。";
        });
        ButtonAt(form,"只读投屏",292,214,124,()=>Project(false));
        ButtonAt(form,"投屏并控制",428,214,132,()=>Project(true));
        string[] labels=["上一曲","播放 / 暂停","下一曲","音量 −","音量 ＋"];
        int[] keys=[88,85,87,25,24];
        for(int i=0;i<keys.Length;i++){
            int index=i;
            ButtonAt(form,labels[index],20+110*i,256,100,()=>Run(async ()=>{
                var device=Device();
                await AndroidTools.Media(Adb(),device,keys[index]);
                return device.Model+" · 已发送"+labels[index]+"按键";
            }));
        }
        ButtonAt(form,"USB 发送到手机",20,342,172,()=>Run(async ()=>{
            RequireIdle();
            var device=Device();
            await android.Connect(Adb(),device,false);
            Emit(new{kind="usbTarget",host="127.0.0.1",port=android.ForwardedPort,label=device.Model});
            form.BeginInvoke(form.Close);
            return "已连接";
        }));
        ButtonAt(form,"USB 从手机接收",204,342,172,()=>Run(async ()=>{
            RequireIdle();
            await android.Connect(Adb(),Device(),true);
            return "关闭此窗口，在电脑接收页选择 127.0.0.1 并开始接收。手机手动输入 127.0.0.1 和电脑指纹发送。";
        }));
        ButtonAt(form,"断开传输通道",388,342,172,()=>Run(async ()=>{
            RequireIdle();
            await android.Disconnect();
            return "传输通道已断开";
        }));
        Caption(form,"无线调试连接（手机开发者选项 → 无线调试，先配对一次，再连接 IP:端口）：",390,22);
        var addrBox=new TextBox{Left=20,Top=416,Width=220,PlaceholderText="192.168.1.10:37123"};
        var codeBox=new TextBox{Left=248,Top=416,Width=96,PlaceholderText="6位配对码",MaxLength=6};
        form.Controls.AddRange([addrBox,codeBox]);
        ButtonAt(form,"无线配对",352,414,98,()=>Run(()=>AndroidTools.PairWireless(Adb(),addrBox.Text.Trim(),codeBox.Text.Trim())));
        ButtonAt(form,"无线连接",458,414,102,()=>Run(async ()=>{
            string res=await AndroidTools.ConnectWireless(Adb(),addrBox.Text.Trim());
            list.Items.Clear();list.Items.AddRange(await AndroidTools.List(Adb()));
            return res;
        }));
        ButtonAt(form,"工具设置…",20,548,136,()=>{form.Close();Post(Settings);});
        form.CancelButton=ButtonAt(form,"关闭",448,548,112,form.Close);
        form.ShowDialog(this);
    }
}
