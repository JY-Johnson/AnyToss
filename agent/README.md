# AnyToss 本地 Agent MCP 服务

`anytoss_mcp.py` 是一个仅通过标准输入输出（stdio）通信的本地 MCP 服务，用于将 AnyToss 接入 T3 Code 或其他支持 MCP 的 AI Agent，实现受控文件分发与受控 APK 真机测试。

## 安全与权限模型

- **默认零权限**：未在本地授权工具中显式启用前，所有工具调用均返回拒绝。
- **独立限时授权**：只能通过本机图形界面 `python agent/anytoss_mcp.py --configure`（或在 Windows 随传的「设置 → Windows 设置 → 配置本地 Agent…」中打开）授予有限时长的目录、已配对收件人和专用测试机权限；MCP 接口本身不提供修改权限的工具。
- **严格校验**：
  - 文件仅允许已授权目录顶层普通文件（拒绝隐藏文件、符号链接、硬链接、文件变更）。
  - 接收设备仅限已完成双向配对的局域网设备。
  - 真机测试仅限已核对包名、签名证书 SHA-256 与文件 SHA-256 的单个 APK，禁止降级、禁止锁屏安装，截图与日志按授权项独立开启。
- **本地审计**：所有请求、拒绝与执行结果均记录到本地 `audit.jsonl`。

## 在 T3 Code 或其他 MCP 客户端中接入

```json
{
  "mcpServers": {
    "anytoss": {
      "command": "python",
      "args": ["<AnyToss安装目录>/agent/anytoss_mcp.py"]
    }
  }
}
```

## 提供的 10 个 MCP 工具

| 工具 | 说明 |
|---|---|
| `devices_list` | 列出已授权的文件夹、收件人、可拉取设备与测试机 |
| `devices_ping` | 按需探测已授权局域网配对设备当前是否开启接收监听 |
| `files_list` | 列出授权目录顶层普通文件并返回临时引用 |
| `files_pull` | 从已授权的配对手机/设备共享目录列出或拉取文件到本机并校验 SHA-256 |
| `transfer_create` | 向一台或多台已授权收件人发送文件，返回异步任务 ID |
| `test_plan` | 校验 APK 签名与授权，生成 5 分钟有效的一次性测试计划 |
| `test_run` | 执行已核对的测试计划（安装、启动、首页校验、截图、日志），自动生成 HTML/Markdown 报告 |
| `ui_act` | 在已授权测试机前台目标应用上执行受控点击、滑动、输入与按键 |
| `task_status` | 查询任务进度、逐项回执及报告文件 |
| `task_cancel` | 请求停止后续操作 |

## 本地单元测试

```powershell
python -B -m unittest discover -s agent -v
```
