# <img src="docs/brand/anytoss.svg" alt="" width="42" align="center"> AnyToss · 随传

在同一局域网内，直接在 Windows 电脑、Android 手机和平板之间收发文件。日常传输无需账号、云端存储或 USB 调试。项目处于早期测试阶段，建议先用非敏感文件试用。

**[下载最新版本](https://github.com/JY-Johnson/AnyToss/releases/latest)** · [客户端使用与构建](docs/客户端.md) · [更新与发布](docs/更新.md) · [MPL-2.0](LICENSE)

## 快速上手

1. Windows x64 解压整个 ZIP 并运行 `AnyToss.exe`，保留独立目录和系统 WebView2 Runtime。Android 8.0 以上安装发布页的 APK。
2. 接收端打开「收文件」，选与对方同网的地址，点击「开始接收」。手机保持前台。
3. 发送端选择文件，点「附近」找到设备。也可用「连接码」识别接收端的二维码，或手动输入地址和指纹。
4. 当面核对接收端指纹，发出请求。收件人逐项确认。接收端校验并保存后，发送端收到匹配回执才显示「已送达」。

## 当前功能

- **局域网与多端互传**：支持多文件、文件夹 ZIP、文字/链接/剪贴板互传、多设备按分组群发、双向配对、独立可控自动收件、单文件断点续传、10 分钟连续接收窗口、Android 后台前台服务与息屏传输。
- **跨设备生态协同**：支持已配对设备的加密实时协同通道（自动双向剪贴板同步、免 ADB 在线状态与实时电量、手机实时通知推送到 Windows 并支持远程回复/清除、**手机触控板/键盘/媒体/锁屏遥控电脑**、多级远程文件浏览/下载/上传/建目录、自动文件夹监听同步）。
- **Windows 系统集成与 Android 工具**：提供图形化安装/卸载向导（`AnyToss-Setup.exe`，注册「应用与功能」）、开机启动到托盘、资源管理器右键「通过随传发送」、按需无线 ADB 配对/连接、多机同时平铺 `scrcpy` 投屏与可选音频转发、USB 辅助通道。
- **P2P 优先与自部署跨网中继**：内置 RFC 5389 STUN 公网映射与 P2P 优先直连探测（NAT 阻断自动回退至自部署 TLS 中继，内层始终端到端 mTLS），支持跨网文件、文字与共享目录浏览，见 [relay/README.md](relay/README.md)。
- **AI Agent（MCP）与受控真机测试**：本地 stdio MCP 服务（10 个受控工具，默认零权限、限时授权），支持本机分发、**从手机拉取文件**、受控 APK 安装与前台校验、受控 UI 交互、自动生成 HTML/Markdown 测试报告与本地审计，见 [agent/README.md](agent/README.md)。
- **外观、多语言与工程化**：三套设计语言（飞燕 / 通透玻璃 / Material 3）、完整中英文界面切换、GitHub Releases 签名自动更新与 GitHub Actions CI/Release 工作流。

## 开发

Windows 构建环境包括 PowerShell 7、JDK 17 或 21、Android SDK Platform 36 和 .NET SDK 9。设置 `JAVA_HOME` 和 `ANDROID_HOME` 后可构建调试版。

```powershell
.\gradlew.bat --configure-on-demand :desktop:test -Plarge :android:assembleDebug
dotnet build windows/AnyToss.csproj -c Debug -r win-x64
```

问题反馈请附上系统版本、应用版本和复现步骤，移除私人文件名、网络地址、凭据及个人通知。

## 许可证

AnyToss 原创源码采用 [Mozilla Public License 2.0](LICENSE)。第三方组件遵循各自的许可证，见[第三方声明](third-party/NOTICE.txt)和发布包内的许可文件。
