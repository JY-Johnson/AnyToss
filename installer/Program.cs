using System.Diagnostics;
using System.IO.Compression;
using Microsoft.Win32;

namespace AnyTossSetup;

internal static class Program {
    const string UninstallReg = @"Software\Microsoft\Windows\CurrentVersion\Uninstall\AnyToss";
    const string RunReg = @"Software\Microsoft\Windows\CurrentVersion\Run";
    static readonly string[] ContextVerbs = [@"Software\Classes\*\shell\AnyToss.Send", @"Software\Classes\Directory\shell\AnyToss.Send"];
    static string DefaultTarget => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs", "AnyToss");

    [STAThread]
    static int Main(string[] args) {
        ApplicationConfiguration.Initialize();
        bool uninstall = args.Contains("--uninstall") ||
            Path.GetFileName(Application.ExecutablePath).Equals("Uninstall.exe", StringComparison.OrdinalIgnoreCase);
        if (args.Contains("--self-check")) {
            string temp = Path.Combine(Path.GetTempPath(), "anytoss-setup-check-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(temp);
            try {
                string fakeSrc = Path.Combine(temp, "src");
                Directory.CreateDirectory(Path.Combine(fakeSrc, "ui"));
                Directory.CreateDirectory(Path.Combine(fakeSrc, "runtime", "bin"));
                File.WriteAllText(Path.Combine(fakeSrc, "AnyToss.exe"), "stub");
                File.WriteAllText(Path.Combine(fakeSrc, "AnyToss.jar"), "stub");
                File.WriteAllText(Path.Combine(fakeSrc, "AnyToss.portable"), "0.4.0");
                File.WriteAllText(Path.Combine(fakeSrc, "ui", "index.html"), "<html></html>");
                File.WriteAllText(Path.Combine(fakeSrc, "runtime", "bin", "java.exe"), "stub");
                string zip = Path.Combine(temp, "AnyToss-0.4.0-Windows-x64.zip");
                ZipFile.CreateFromDirectory(fakeSrc, zip);
                string dst = Path.Combine(temp, "installed");
                InstallCore(zip, dst, desktop: false, startMenu: false, autoStart: false, contextMenu: false, registerUninstall: false);
                if (!File.Exists(Path.Combine(dst, "AnyToss.exe")) || !File.Exists(Path.Combine(dst, "Uninstall.exe")))
                    throw new InvalidDataException("Installer self-check failed");
                return 0;
            } finally {
                try { Directory.Delete(temp, true); } catch {}
            }
        }
        if (uninstall) {
            RunUninstallUi(GetArg(args, "--target") ?? Path.GetDirectoryName(Application.ExecutablePath) ?? DefaultTarget);
            return 0;
        }
        Application.Run(new SetupForm(GetArg(args, "--source"), GetArg(args, "--target") ?? DefaultTarget));
        return 0;
    }

    static string? GetArg(string[] args, string flag) {
        int i = Array.IndexOf(args, flag);
        return i >= 0 && i + 1 < args.Length ? args[i + 1] : null;
    }

    internal static string? FindDefaultZip() {
        string dir = AppContext.BaseDirectory;
        return Directory.GetFiles(dir, "AnyToss-*-Windows-x64.zip")
            .OrderByDescending(File.GetLastWriteTimeUtc).FirstOrDefault();
    }

    internal static void InstallCore(string sourceZipOrDir, string target, bool desktop, bool startMenu,
                                     bool autoStart, bool contextMenu, bool registerUninstall) {
        if (string.IsNullOrWhiteSpace(target) || target == Path.GetPathRoot(target))
            throw new IOException("请选择有效的安装子目录。");
        EnsureNotRunning(target);
        string staging = Path.Combine(Path.GetTempPath(), "anytoss-setup-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(staging);
        try {
            string appRoot;
            if (Directory.Exists(sourceZipOrDir)) {
                appRoot = sourceZipOrDir;
            } else if (File.Exists(sourceZipOrDir)) {
                ZipFile.ExtractToDirectory(sourceZipOrDir, staging);
                string? exe = Directory.GetFiles(staging, "AnyToss.exe", SearchOption.AllDirectories).FirstOrDefault();
                appRoot = exe is null ? throw new IOException("安装包中缺少 AnyToss.exe") : Path.GetDirectoryName(exe)!;
            } else {
                throw new IOException("未找到 Windows 安装包，请选择 AnyToss-*-Windows-x64.zip。");
            }
            foreach (string req in new[] { "AnyToss.exe", "AnyToss.jar", @"ui\index.html", @"runtime\bin\java.exe" }) {
                if (!File.Exists(Path.Combine(appRoot, req))) throw new IOException("安装包不完整，缺少 " + req);
            }
            string parent = Path.GetDirectoryName(Path.GetFullPath(target))!;
            Directory.CreateDirectory(parent);
            string next = Path.Combine(parent, "AnyToss.staging." + Guid.NewGuid().ToString("N"));
            CopyDir(appRoot, next);
            File.Copy(Application.ExecutablePath, Path.Combine(next, "Uninstall.exe"), true);

            string? backup = null;
            if (Directory.Exists(target)) {
                backup = Path.Combine(parent, "AnyToss.previous." + Guid.NewGuid().ToString("N"));
                Directory.Move(target, backup);
            }
            try {
                Directory.Move(next, target);
            } catch {
                if (backup != null && Directory.Exists(backup) && !Directory.Exists(target))
                    Directory.Move(backup, target);
                throw;
            }

            string exePath = Path.Combine(target, "AnyToss.exe");
            string uninstPath = Path.Combine(target, "Uninstall.exe");
            string version = File.Exists(Path.Combine(target, "AnyToss.portable"))
                ? File.ReadAllText(Path.Combine(target, "AnyToss.portable")).Trim() : "0.4.0";

            if (desktop) CreateShortcut(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Desktop), "AnyToss 随传.lnk"), exePath, target);
            if (startMenu) {
                string sm = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), "AnyToss");
                Directory.CreateDirectory(sm);
                CreateShortcut(Path.Combine(sm, "AnyToss 随传.lnk"), exePath, target);
                CreateShortcut(Path.Combine(sm, "卸载 AnyToss.lnk"), uninstPath, target, "--uninstall");
            }
            if (autoStart) {
                using var run = Registry.CurrentUser.CreateSubKey(RunReg);
                run.SetValue("AnyToss", $"\"{exePath}\" --tray");
            }
            if (contextMenu) {
                foreach (string path in ContextVerbs) {
                    using var key = Registry.CurrentUser.CreateSubKey(path);
                    key.SetValue(null, "通过随传发送");
                    key.SetValue("Icon", $"\"{exePath}\"");
                    key.SetValue("MultiSelectModel", "Single");
                    using var cmd = key.CreateSubKey("command");
                    cmd.SetValue(null, $"\"{exePath}\" --send \"%1\"");
                }
            }
            if (registerUninstall) {
                using var reg = Registry.CurrentUser.CreateSubKey(UninstallReg);
                reg.SetValue("DisplayName", "AnyToss · 随传");
                reg.SetValue("DisplayVersion", version);
                reg.SetValue("Publisher", "JY-Johnson");
                reg.SetValue("DisplayIcon", exePath);
                reg.SetValue("InstallLocation", target);
                reg.SetValue("UninstallString", $"\"{uninstPath}\" --uninstall --target \"{target}\"");
                reg.SetValue("NoModify", 1, RegistryValueKind.DWord);
                reg.SetValue("NoRepair", 1, RegistryValueKind.DWord);
            }
        } finally {
            try { Directory.Delete(staging, true); } catch {}
        }
    }

    static void EnsureNotRunning(string target) {
        foreach (var p in Process.GetProcessesByName("AnyToss")) {
            try {
                if (p.MainModule?.FileName is string path && path.StartsWith(target, StringComparison.OrdinalIgnoreCase))
                    throw new IOException("检测到 AnyToss 正在运行，请先从托盘退出后再继续。");
            } catch (System.ComponentModel.Win32Exception) {}
        }
    }

    static void CopyDir(string src, string dst) {
        Directory.CreateDirectory(dst);
        foreach (string file in Directory.GetFiles(src))
            File.Copy(file, Path.Combine(dst, Path.GetFileName(file)), true);
        foreach (string dir in Directory.GetDirectories(src))
            CopyDir(dir, Path.Combine(dst, Path.GetFileName(dir)));
    }

    static void CreateShortcut(string lnkPath, string targetPath, string workingDir, string arguments = "") {
        Type? shellType = Type.GetTypeFromProgID("WScript.Shell");
        if (shellType == null) return;
        dynamic shell = Activator.CreateInstance(shellType)!;
        dynamic sc = shell.CreateShortcut(lnkPath);
        sc.TargetPath = targetPath;
        sc.WorkingDirectory = workingDir;
        sc.Arguments = arguments;
        sc.IconLocation = targetPath + ",0";
        sc.Description = "AnyToss · 随传";
        sc.Save();
    }

    static void RunUninstallUi(string target) {
        if (MessageBox.Show($"确定卸载 AnyToss（{target}）？\n\n你的收件箱文件与本地配置将被保留。",
                "卸载 AnyToss · 随传", MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2) != DialogResult.Yes)
            return;
        try {
            EnsureNotRunning(target);
            string exe = Path.Combine(target, "AnyToss.exe");
            string desktop = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Desktop), "AnyToss 随传.lnk");
            if (File.Exists(desktop)) File.Delete(desktop);
            string sm = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), "AnyToss");
            if (Directory.Exists(sm)) Directory.Delete(sm, true);
            using (var run = Registry.CurrentUser.OpenSubKey(RunReg, true)) {
                if (run?.GetValue("AnyToss") is string v && v.Contains(exe, StringComparison.OrdinalIgnoreCase))
                    run.DeleteValue("AnyToss", false);
            }
            foreach (string path in ContextVerbs) {
                using var cmd = Registry.CurrentUser.OpenSubKey(path + @"\command");
                if (cmd?.GetValue(null) is string v && v.Contains(exe, StringComparison.OrdinalIgnoreCase))
                    Registry.CurrentUser.DeleteSubKeyTree(path, false);
            }
            Registry.CurrentUser.DeleteSubKeyTree(UninstallReg, false);
            // Spawn delayed cleanup so Uninstall.exe inside target can exit cleanly before directory deletion.
            Process.Start(new ProcessStartInfo("cmd.exe", $"/c timeout /t 2 /nobreak >nul & rmdir /s /q \"{target}\"") {
                CreateNoWindow = true, UseShellExecute = false
            });
            MessageBox.Show("已卸载 AnyToss。收件箱与个人数据已保留。", "卸载完成", MessageBoxButtons.OK, MessageBoxIcon.Information);
        } catch (Exception ex) {
            MessageBox.Show("卸载失败：" + ex.Message, "AnyToss", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
    }
}

sealed class SetupForm : Form {
    readonly TextBox sourceBox, targetBox;
    readonly CheckBox desktopBox, startMenuBox, autoStartBox, contextMenuBox, launchBox;
    readonly Button installBtn;
    readonly Label statusLabel;

    public SetupForm(string? initialSource, string initialTarget) {
        Text = "AnyToss · 随传 安装向导";
        ClientSize = new Size(560, 420);
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        Font = new Font("Microsoft YaHei UI", 9.5F);
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);

        Controls.Add(new Label { Text = "AnyToss · 随传 Windows 安装程序", Left = 24, Top = 18, Width = 510, Height = 28, Font = new Font("Microsoft YaHei UI", 13F, FontStyle.Bold) });
        Controls.Add(new Label { Text = "按当前用户安装，无需管理员权限。许可证：MPL-2.0。", Left = 24, Top = 50, Width = 510, Height = 22, ForeColor = Color.DimGray });

        Controls.Add(new Label { Text = "安装包来源（便携版 ZIP）：", Left = 24, Top = 84, Width = 510, Height = 22 });
        sourceBox = new TextBox { Left = 24, Top = 108, Width = 420, Text = initialSource ?? Program.FindDefaultZip() ?? "" };
        var pickZip = new Button { Text = "浏览…", Left = 452, Top = 106, Width = 84, Height = 30 };
        pickZip.Click += (_, _) => {
            using var dlg = new OpenFileDialog { Filter = "AnyToss ZIP|*.zip" };
            if (dlg.ShowDialog(this) == DialogResult.OK) sourceBox.Text = dlg.FileName;
        };

        Controls.Add(new Label { Text = "安装目录：", Left = 24, Top = 148, Width = 510, Height = 22 });
        targetBox = new TextBox { Left = 24, Top = 172, Width = 420, Text = initialTarget };
        var pickDir = new Button { Text = "更改…", Left = 452, Top = 170, Width = 84, Height = 30 };
        pickDir.Click += (_, _) => {
            using var dlg = new FolderBrowserDialog { SelectedPath = targetBox.Text };
            if (dlg.ShowDialog(this) == DialogResult.OK) targetBox.Text = dlg.SelectedPath;
        };

        desktopBox = new CheckBox { Text = "创建桌面快捷方式", Left = 24, Top = 216, AutoSize = true, Checked = true };
        startMenuBox = new CheckBox { Text = "创建开始菜单快捷方式及卸载入口", Left = 24, Top = 244, AutoSize = true, Checked = true };
        autoStartBox = new CheckBox { Text = "登录 Windows 后自动启动到系统托盘", Left = 24, Top = 272, AutoSize = true };
        contextMenuBox = new CheckBox { Text = "添加资源管理器右键「通过随传发送」", Left = 24, Top = 300, AutoSize = true };
        launchBox = new CheckBox { Text = "安装完成后立即启动 AnyToss", Left = 24, Top = 328, AutoSize = true, Checked = true };
        statusLabel = new Label { Left = 24, Top = 368, Width = 310, Height = 36, ForeColor = Color.DimGray, Text = "准备就绪。" };

        installBtn = new Button { Text = "立即安装", Left = 344, Top = 366, Width = 104, Height = 34 };
        var cancelBtn = new Button { Text = "关闭", Left = 456, Top = 366, Width = 80, Height = 34 };
        cancelBtn.Click += (_, _) => Close();
        installBtn.Click += async (_, _) => {
            installBtn.Enabled = false;
            statusLabel.Text = "正在解压并注册安装信息…";
            try {
                string src = sourceBox.Text.Trim(), dst = targetBox.Text.Trim();
                bool d = desktopBox.Checked, sm = startMenuBox.Checked, au = autoStartBox.Checked, cm = contextMenuBox.Checked;
                await Task.Run(() => Program.InstallCore(src, dst, d, sm, au, cm, registerUninstall: true));
                statusLabel.Text = "安装成功！";
                if (launchBox.Checked)
                    Process.Start(new ProcessStartInfo(Path.Combine(dst, "AnyToss.exe")) { WorkingDirectory = dst, UseShellExecute = true });
                MessageBox.Show("AnyToss · 随传 已安装完成。", "安装成功", MessageBoxButtons.OK, MessageBoxIcon.Information);
                Close();
            } catch (Exception ex) {
                statusLabel.Text = "安装失败";
                MessageBox.Show(ex.Message, "安装失败", MessageBoxButtons.OK, MessageBoxIcon.Error);
                installBtn.Enabled = true;
            }
        };

        Controls.AddRange([sourceBox, pickZip, targetBox, pickDir, desktopBox, startMenuBox, autoStartBox, contextMenuBox, launchBox, statusLabel, installBtn, cancelBtn]);
    }
}
