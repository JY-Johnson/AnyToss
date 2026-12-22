using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace AnyToss;

// Localhost-only authenticated bridge allowing the AnyToss MCP server to drive zero-ADB phone automation
// over the active end-to-end encrypted LiveSession without opening any LAN port or requiring ADB.
internal sealed class LiveBridge : IDisposable {
    readonly string infoFile;
    readonly byte[] tokenBytes;
    readonly string tokenHex;
    readonly Action<object> sendToEngine;
    readonly TcpListener listener;
    readonly CancellationTokenSource stop = new();
    readonly ConcurrentDictionary<string, TaskCompletionSource<JsonElement>> pending = new();
    volatile bool connected;
    volatile string? peerName, peerPin, statusRaw, remoteCapsRaw;

    public LiveBridge(string dataDir, Action<object> sendToEngine) {
        infoFile = Path.Combine(dataDir, "live-bridge.json");
        this.sendToEngine = sendToEngine;
        tokenBytes = RandomNumberGenerator.GetBytes(32);
        tokenHex = Convert.ToHexString(tokenBytes).ToLowerInvariant();
        listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start(8);
        int port = ((IPEndPoint)listener.LocalEndpoint).Port;
        Directory.CreateDirectory(dataDir);
        byte[] meta = JsonSerializer.SerializeToUtf8Bytes(new {
            port, token = tokenHex, pid = Environment.ProcessId
        });
        string tmp = infoFile + ".tmp";
        File.WriteAllBytes(tmp, meta);
        File.Move(tmp, infoFile, true);
        _ = Task.Run(AcceptLoop);
    }

    public void OnEvent(string kind, JsonElement root) {
        switch (kind) {
            case "liveConnected":
                connected = true;
                peerPin = root.TryGetProperty("pin", out var p) ? p.GetString() : null;
                peerName = root.TryGetProperty("peer", out var n) ? n.GetString() : null;
                statusRaw = null;
                remoteCapsRaw = null;
                break;
            case "liveDisconnected":
                connected = false;
                peerPin = null;
                peerName = null;
                statusRaw = null;
                remoteCapsRaw = null;
                foreach (var kv in pending) kv.Value.TrySetCanceled();
                pending.Clear();
                break;
            case "liveStatus":
                if (root.TryGetProperty("data", out var st)) statusRaw = st.GetRawText();
                break;
            case "livePeerCaps":
                if (root.TryGetProperty("capabilities", out var caps)) remoteCapsRaw = caps.GetRawText();
                break;
            case "livePhoneResult":
                if (root.TryGetProperty("data", out var data) && data.TryGetProperty("id", out var idEl)) {
                    string id = idEl.GetString() ?? "";
                    if (pending.TryRemove(id, out var tcs)) tcs.TrySetResult(data.Clone());
                }
                break;
        }
    }

    async Task AcceptLoop() {
        while (!stop.IsCancellationRequested) {
            TcpClient client;
            try { client = await listener.AcceptTcpClientAsync(stop.Token).ConfigureAwait(false); }
            catch (Exception) { break; }
            _ = Task.Run(() => HandleClient(client));
        }
    }

    async Task HandleClient(TcpClient client) {
        using (client) {
            client.ReceiveTimeout = 15000;
            client.SendTimeout = 15000;
            using var stream = client.GetStream();
            using var reader = new StreamReader(stream, Encoding.UTF8, false, 8192, true);
            using var writer = new StreamWriter(stream, new UTF8Encoding(false), 8192, true) { AutoFlush = true };
            try {
                string? line = await reader.ReadLineAsync(stop.Token).ConfigureAwait(false);
                if (string.IsNullOrWhiteSpace(line) || line.Length > 65536) return;
                using var doc = JsonDocument.Parse(line);
                var req = doc.RootElement;
                string given = req.TryGetProperty("token", out var tok) ? (tok.GetString() ?? "") : "";
                byte[] givenBytes = Encoding.UTF8.GetBytes(given);
                byte[] expectedBytes = Encoding.UTF8.GetBytes(tokenHex);
                if (givenBytes.Length != expectedBytes.Length || !CryptographicOperations.FixedTimeEquals(givenBytes, expectedBytes)) {
                    await writer.WriteLineAsync("{\"ok\":false,\"error\":\"unauthorized\"}").ConfigureAwait(false);
                    return;
                }
                string action = req.TryGetProperty("action", out var a) ? (a.GetString() ?? "") : "";
                if (action == "bridgeStatus") {
                    object? statusObj = statusRaw != null ? JsonSerializer.Deserialize<JsonElement>(statusRaw) : null;
                    object? capsObj = remoteCapsRaw != null ? JsonSerializer.Deserialize<JsonElement>(remoteCapsRaw) : null;
                    await writer.WriteLineAsync(JsonSerializer.Serialize(new {
                        ok = true, connected, peer = peerName, pin = peerPin, status = statusObj, remoteCapabilities = capsObj
                    })).ConfigureAwait(false);
                    return;
                }
                if (!connected) {
                    await writer.WriteLineAsync("{\"ok\":false,\"error\":\"未连接手机实时互联，请先在随传首页点击「双端实时互联」\"}").ConfigureAwait(false);
                    return;
                }
                string reqId = Guid.NewGuid().ToString("N");
                var tcs = new TaskCompletionSource<JsonElement>(TaskCreationOptions.RunContinuationsAsynchronously);
                pending[reqId] = tcs;
                try {
                    var payload = new Dictionary<string, object?> { ["type"] = "phoneCmd", ["id"] = reqId, ["action"] = action };
                    foreach (var prop in req.EnumerateObject()) {
                        if (prop.Name is "token" or "id" or "type" or "action") continue;
                        payload[prop.Name] = prop.Value.Clone();
                    }
                    sendToEngine(new { cmd = "liveSend", data = payload });
                    using var timeout = new CancellationTokenSource(12000);
                    using var linked = CancellationTokenSource.CreateLinkedTokenSource(stop.Token, timeout.Token);
                    var res = await tcs.Task.WaitAsync(linked.Token).ConfigureAwait(false);
                    await writer.WriteLineAsync(res.GetRawText()).ConfigureAwait(false);
                } catch (OperationCanceledException) {
                    await writer.WriteLineAsync("{\"ok\":false,\"error\":\"手机响应超时或连接已断开\"}").ConfigureAwait(false);
                } finally {
                    pending.TryRemove(reqId, out _);
                }
            } catch (Exception) {
                try { await writer.WriteLineAsync("{\"ok\":false,\"error\":\"invalid_request\"}").ConfigureAwait(false); } catch { }
            }
        }
    }

    public void Dispose() {
        stop.Cancel();
        try { listener.Stop(); } catch { }
        foreach (var kv in pending) kv.Value.TrySetCanceled();
        pending.Clear();
        try { if (File.Exists(infoFile)) File.Delete(infoFile); } catch { }
        stop.Dispose();
    }
}
