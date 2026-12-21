using System.Diagnostics;
using System.IO.Compression;
using System.Security.Cryptography;
using System.Text.RegularExpressions;

namespace AnyToss;

// Execute the helper outside the running installation, so Windows can release every DLL.
internal static class PortableUpdate {
    const string Marker="AnyToss.portable";
    static string Root=>Path.TrimEndingDirectorySeparator(AppContext.BaseDirectory);
    static string Stage(string root,int pid)=>root+".pending-"+pid;

    static void ValidateRoot(string root){
        if(!File.Exists(Path.Combine(root,Marker))||!File.Exists(Path.Combine(root,"AnyToss.exe"))
            ||!File.Exists(Path.Combine(root,"AnyToss.jar"))||!File.Exists(Path.Combine(root,"ui","index.html"))
            ||!Directory.Exists(Path.Combine(root,"runtime"))||Directory.GetParent(root)==null
            ||(File.GetAttributes(root)&FileAttributes.ReparsePoint)!=0
            ||!Path.GetFileName(root).StartsWith("AnyToss",StringComparison.OrdinalIgnoreCase))
            throw new IOException("需要独立的 AnyToss 便携目录");
    }

    internal static void Extract(string zip,string hash,string version,string stage){
        using var stream=new FileStream(zip,FileMode.Open,FileAccess.Read,FileShare.Read);
        if(!Convert.ToHexString(SHA256.HashData(stream)).Equals(hash,StringComparison.OrdinalIgnoreCase))
            throw new InvalidDataException("文件摘要不匹配");
        stream.Position=0;
        using var archive=new ZipArchive(stream,ZipArchiveMode.Read);
        string prefix=$"AnyToss-{version}-Windows-x64/";
        if(Directory.Exists(stage)||archive.Entries.Count>10000||
            archive.Entries.Sum(e=>e.Length)>1024L*1024*1024)throw new InvalidDataException("更新目录不可用");
        Directory.CreateDirectory(stage);
        foreach(var entry in archive.Entries){
            if(!entry.FullName.StartsWith(prefix,StringComparison.Ordinal))throw new InvalidDataException();
            string name=entry.FullName[prefix.Length..];
            if(name.Length==0)continue;
            if(name.Contains('\\')||name.Contains(':')||name.StartsWith('/')||
                name.Split('/').Any(s=>s is "." or ".."||s.EndsWith(' ')||s.EndsWith('.')))
                throw new InvalidDataException("无效更新路径");
            string path=Path.GetFullPath(Path.Combine(stage,name));
            if(!path.StartsWith(stage+Path.DirectorySeparatorChar,StringComparison.OrdinalIgnoreCase))
                throw new InvalidDataException();
            if(name.EndsWith('/')){Directory.CreateDirectory(path);continue;}
            Directory.CreateDirectory(Path.GetDirectoryName(path)!);
            entry.ExtractToFile(path,false);
        }
        ValidateRoot(stage);
        if(File.ReadAllText(Path.Combine(stage,Marker)).Trim()!=version||
            FileVersionInfo.GetVersionInfo(Path.Combine(stage,"AnyToss.exe")).ProductVersion!=version)
            throw new InvalidDataException("版本不匹配");
    }

    internal static void Prepare(string data,string version,string hash){
        ValidateRoot(Root);
        if(!Regex.IsMatch(version,@"^\d+\.\d+\.\d+$")||
            Version.Parse(version)<=Version.Parse(File.ReadAllText(Path.Combine(Root,Marker)).Trim()))
            throw new InvalidDataException("版本不可用");
        int pid=Environment.ProcessId;
        string stage=Stage(Root,pid);
        Extract(Path.Combine(data,"updates",$"AnyToss-{version}-Windows-x64.zip"),hash,version,stage);
        string helper=Path.Combine(data,"updater",Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(helper);
        foreach(string file in Directory.GetFiles(Root)){
            if(Path.GetExtension(file) is ".dll" or ".json" || Path.GetFileName(file)=="AnyToss.exe")
                File.Copy(file,Path.Combine(helper,Path.GetFileName(file)));
        }
        using var child=Process.Start(new ProcessStartInfo(Path.Combine(helper,"AnyToss.exe")){
            UseShellExecute=false,WorkingDirectory=helper,ArgumentList={"--apply-update",pid.ToString()},
            RedirectStandardOutput=true,CreateNoWindow=true
        })??throw new IOException("无法启动更新程序");
        if(child.StandardOutput.ReadLineAsync().WaitAsync(TimeSpan.FromSeconds(15)).GetAwaiter().GetResult()!="ready")
            throw new IOException("更新程序未就绪");
    }

    internal static void Replace(string root,string stage,string backup,Action launch){
        Directory.Move(root,backup);
        try {
            Directory.Move(stage,root);
            launch();
        }catch{
            if(Directory.Exists(root)&&!Directory.Exists(stage))Directory.Move(root,stage);
            Directory.Move(backup,root);
            throw;
        }
    }

    internal static void Apply(int pid){
        try{
            using var parent=Process.GetProcessById(pid);
            string exe=parent.MainModule!.FileName;
            string root=Path.GetDirectoryName(exe)!;
            if(Path.GetFileName(exe)!="AnyToss.exe"||root==Root)return;
            string stage=Stage(root,pid);
            ValidateRoot(root);ValidateRoot(stage);
            Console.WriteLine("ready");Console.Out.Flush();
            if(!parent.WaitForExit(30000))return;
            var backup=root+".previous-"+Guid.NewGuid().ToString("N")[..8];
            Replace(root,stage,backup,()=>{
                using var next=Process.Start(new ProcessStartInfo(exe){WorkingDirectory=root,UseShellExecute=false})
                    ??throw new IOException("无法启动新版");
                if(next.WaitForExit(2500))throw new IOException("新版提前退出");
            });
        }catch(Exception ex){
            MessageBox.Show("更新未完成，原版保留在安装位置或相邻的 previous 目录。"+ex.Message,"AnyToss");
        }
    }
}
