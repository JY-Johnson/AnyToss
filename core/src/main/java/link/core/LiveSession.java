package link.core;

import com.google.gson.*;
import java.io.*;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Framed JSON message channel over an already-authenticated mTLS connection between paired peers. */
final class LiveSession implements Closeable {
    private static final int MAX_FRAME = 2 * 1024 * 1024;
    private final DataInputStream in;
    private final DataOutputStream out;
    private final Object writeLock = new Object();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "AnyToss-LiveHeartbeat");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed;

    LiveSession(DataInputStream in, DataOutputStream out) {
        this.in = in;
        this.out = out;
    }

    void send(JsonObject message) throws IOException {
        byte[] body = message.toString().getBytes(StandardCharsets.UTF_8);
        if (body.length == 0 || body.length > MAX_FRAME) throw new IOException("协同消息过大");
        synchronized (writeLock) {
            if (closed) throw new IOException("协同连接已关闭");
            out.writeInt(body.length);
            out.write(body);
            out.flush();
        }
    }

    private synchronized ScheduledFuture<?> startHeartbeat() {
        if (closed) return null;
        return heartbeat.scheduleAtFixedRate(() -> {
            try {
                JsonObject m = new JsonObject();
                m.addProperty("type", "ping");
                send(m);
            } catch (IOException ignored) {
                close();
            }
        }, 20, 20, TimeUnit.SECONDS);
    }

    void run(Consumer<JsonObject> onMessage) throws IOException {
        ScheduledFuture<?> ping = startHeartbeat();
        if (ping == null) return;
        try {
            long lastActivity = System.nanoTime();
            while (!closed && !Thread.currentThread().isInterrupted()) {
                int len;
                try {
                    len = in.readInt();
                    lastActivity = System.nanoTime();
                } catch (SocketTimeoutException timeout) {
                    if (closed || System.nanoTime() - lastActivity > TimeUnit.SECONDS.toNanos(65)) return;
                    continue;
                } catch (EOFException eof) {
                    return;
                } catch (IOException e) {
                    if (closed) return;
                    throw e;
                }
                if (len <= 0 || len > MAX_FRAME) throw new IOException("协同帧大小无效");
                byte[] buf = new byte[len];
                in.readFully(buf);
                JsonObject msg = JsonParser.parseString(new String(buf, StandardCharsets.UTF_8)).getAsJsonObject();
                String type = msg.has("type") ? msg.get("type").getAsString() : "";
                if ("ping".equals(type)) {
                    JsonObject pong = new JsonObject();
                    pong.addProperty("type", "pong");
                    send(pong);
                    continue;
                }
                if ("pong".equals(type)) continue;
                onMessage.accept(msg);
            }
        } finally {
            ping.cancel(true);
            close();
        }
    }

    @Override public synchronized void close() {
        closed = true;
        heartbeat.shutdownNow();
    }
}
