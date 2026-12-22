#if DEBUG
namespace AnyToss;

// No registry writes, system clipboard, real adb process or physical device.
internal static class IntegrationChecks {
    public static async Task Run(){
        var report=new List<string>();
        void Check(bool ok,string name){
            if(!ok)throw new InvalidDataException(name);
            report.Add(name);
        }
        try{
            var devices=AndroidTools.Parse("""
                List of devices attached
                abc123    device product:test model:X_Fold5 transport_id:3
                xyz      offline
                192.168.0.2:4231 unauthorized
                --bad device
                xyz;other device
                """).ToList();
            Check(devices.Count==3&&devices.Count(d=>d.State=="device")==1&&devices[0].Model=="X Fold5","ADB device states and serial filtering");
            string pipe="AnyToss-test-"+Guid.NewGuid().ToString("N");
            using var stop=new CancellationTokenSource(6000);
            var received=new List<string[]>();
            var server=LocalLaunch.Listen(pipe,received.Add,stop.Token);
            string[] args=["--send",@"C:\临时 文件\a.txt",@"C:\临时 文件\b.png"];
            Check(await LocalLaunch.Forward(pipe,args),"send paths to active instance");
            Check(await LocalLaunch.Forward(pipe,[]),"activate instance without paths");
            Check(!await LocalLaunch.Forward(pipe,[new string('x',150000)]),"reject oversized request");
            stop.Cancel();
            await server;
            Check(received.Count==2&&received[0].SequenceEqual(args)&&received[1].Length==0,"roundtrip Unicode paths and activation");
            var folder=Directory.CreateTempSubdirectory("AnyToss-check-");
            try{
                var prefs=new DesktopPrefs(@"D:\随传\收件箱",@"D:\只读",null,@"C:\安卓\scrcpy.exe");
                prefs.Save(folder.FullName);
                Check(prefs==DesktopPrefs.Load(folder.FullName),"folder and tool preferences");
                new DesktopPrefs().Save(folder.FullName);
                Check(DesktopPrefs.Load(folder.FullName)==new DesktopPrefs(),"reset preferences");
            }finally{File.Delete(Path.Combine(folder.FullName,"windows.json"));folder.Delete();}
            Check(RemoteInput.MapKey("play")==0xB3&&RemoteInput.MapKey("enter")==0x0D&&RemoteInput.MapKey("win")==null,"remote input key allowlist");
        }catch(Exception ex){report.Add(ex.ToString());Environment.ExitCode=1;}
        File.WriteAllLines(Path.Combine(AppContext.BaseDirectory,"windows-check.txt"),report);
    }
}
#endif
