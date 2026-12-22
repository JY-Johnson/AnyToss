# <img src="docs/brand/anytoss.svg" alt="" width="42" align="center"> AnyToss · 随传

在同一局域网内，直接在 Windows 电脑、Android 手机和平板之间收发文件。日常传输无需账号、云端存储或 USB 调试。项目处于早期测试阶段，建议先用非敏感文件试用。

**[下载最新版本](https://github.com/JY-Johnson/AnyToss/releases/latest)** · [客户端使用与构建](docs/客户端.md) · [更新与发布](docs/更新.md) · [MPL-2.0](LICENSE)

## 快速上手

1. Windows x64 解压整个 ZIP 并运行 `AnyToss.exe`，保留独立目录和系统 WebView2 Runtime。Android 8.0 以上安装发布页的 APK。
2. 接收端打开「收文件」，选与对方同网的地址，点击「开始接收」。手机保持前台。
3. 发送端选择文件，点「附近」找到设备。也可用「连接码」识别接收端的二维码，或手动输入地址和指纹。
4. 当面核对接收端指纹，发出请求。收件人逐项确认。接收端校验并保存后，发送端收到匹配回执才显示「已送达」。

## 当前功能

- 支持多文件、文件夹 ZIP、文字/剪贴板互传、多设备并行群发、Android 分享、Windows 拖放与右键菜单发送、托盘和开机自启。
- 传输使用 TLS，支持双向配对、独立可控的自动收件、单文件断点续传、10 分钟连续接收窗口以及 Android 前台服务后台/息屏传输。
- 支持只读共享目录浏览与同步、设备分组、Windows 按需 ADB 工具（电量、媒体键、scrcpy 投屏/控屏、USB 辅助通道）、Android 按需通知分享与自动导出。
- 支持自部署中继跨网络传送（外层 TLS 域名校验 + 内层已配对设备端到端加密），见 [relay/README.md](relay/README.md)。
- 提供本地受控 stdio MCP 服务与独立权限配置界面，用于接入 AI Agent 与受控 APK 真机测试，见 [agent/README.md](agent/README.md)。
- 支持飞燕、通透玻璃、Material 3 三种设计语言、中英文界面切换，按可用宽度适配手机、折叠屏、平板及桌面窗口。
- 「设置 → 软件更新」默认每天检查一次 GitHub Releases，可关闭或开启自动下载。安装前需要确认。文件互传不经过 GitHub。

## 开发

Windows 构建环境包括 PowerShell 7、JDK 17 或 21、Android SDK Platform 36 和 .NET SDK 9。设置 `JAVA_HOME` 和 `ANDROID_HOME` 后可构建调试版。

```powershell
.\gradlew.bat --configure-on-demand :desktop:test -Plarge :android:assembleDebug
dotnet build windows/AnyToss.csproj -c Debug -r win-x64
```

问题反馈请附上系统版本、应用版本和复现步骤，移除私人文件名、网络地址、凭据及个人通知。

## 许可证

AnyToss 原创源码采用 [Mozilla Public License 2.0](LICENSE)。第三方组件遵循各自的许可证，见[第三方声明](third-party/NOTICE.txt)和发布包内的许可文件。
