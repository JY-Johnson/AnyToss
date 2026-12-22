# AnyToss 自部署中继服务

用于不在同一局域网时的已配对设备文件传输。中继只负责按一次性 32 位十六进制房间码撮合双方连接，**无法读取任何文件名或文件内容**：

- 外层 TLS 1.2/1.3 使用服务器公网域名证书认证中继本身（客户端启用 HTTPS 域名校验，不接受裸 IP）。
- 内层由两端已配对设备建立端到端双向认证 TLS，逐项确认文件并校验 SHA-256。

## 运行方式

仅依赖 Python 3.10+ 标准库，无需安装第三方包：

```bash
python3 anytoss_relay.py \
  --host 0.0.0.0 \
  --port 4433 \
  --cert /etc/letsencrypt/live/relay.example.org/fullchain.pem \
  --key /etc/letsencrypt/live/relay.example.org/privkey.pem
```

可选参数：

- `--wait-timeout 120`：单次房间最长等待秒数（默认 120）。
- `--max-rooms 256`：最大并发等待房间数。
- `--max-connections 512`：最大并发连接数。

## 客户端使用

1. 先在局域网内完成两台设备的**双向配对**。
2. 在「设备 → 跨网络传送」填写自部署域名和端口（例如 `relay.example.org:4433`），生成或填入同一个 32 位房间码。
3. 接收端选择发送方并开始跨网接收，发送端选择文件和目标设备后发送，接收端逐项确认。
