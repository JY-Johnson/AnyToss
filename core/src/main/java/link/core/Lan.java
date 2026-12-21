package link.core;

import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.file.Path;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.function.Consumer;

import static link.core.Transfer.*;
import link.core.Transfer.Observer;

/** A foreground, single-use session. Closing it interrupts accept/read/write. */
public final class Lan implements Closeable {
    public static final int PORT = 43821;
    private static final int WAIT_MS = 120_000;
    private final List<Closeable> resources = new ArrayList<>();
    private boolean closed;

    private synchronized <T extends Closeable> T track(T resource) throws IOException {
        if (closed) {
            resource.close();
            throw new IOException("会话已结束");
        }
        resources.add(resource);
        return resource;
    }

    @Override public synchronized void close() {
        closed = true;
        for (Closeable c : resources) {
            // JSSE may otherwise wait for the full read timeout for peer close_notify.
            if (c instanceof SSLSocket s) {
                try { s.setSoTimeout(500); } catch (IOException ignored) {}
            }
            try { c.close(); } catch (IOException ignored) {}
        }
        resources.clear();
    }

    public static InetAddress address(String host) throws IOException {
        if (!host.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}"))
            throw new IOException("请输入局域网 IPv4 地址");
        String[] parts = host.split("\\.");
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            int n = Integer.parseInt(parts[i]);
            if (n > 255) throw new IOException("IPv4 地址无效");
            bytes[i] = (byte) n;
        }
        InetAddress addr = InetAddress.getByAddress(bytes);
        if (!local(addr)) throw new IOException("仅支持私有 IPv4 地址或回环地址");
        return addr;
    }

    private static boolean local(InetAddress addr) {
        return addr instanceof Inet4Address && (addr.isSiteLocalAddress() || addr.isLoopbackAddress());
    }

    public static List<String> interfaces() throws SocketException {
        List<String> list = new ArrayList<>();
        for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            for (InetAddress ip : Collections.list(nic.getInetAddresses())) {
                if (local(ip) && !ip.isLoopbackAddress()) list.add(ip.getHostAddress());
            }
        }
        return list;
    }

    private static String pin(X509Certificate cert) throws CertificateException {
        return hex(digest().digest(cert.getEncoded()));
    }

    public record Identity(SSLContext context, String fingerprint) {
        public String pin() { return fingerprint.substring(0,16); }
    }

    public static Identity identity(KeyStore keys, String alias, char[] password) throws GeneralSecurityException {
        KeyManagerFactory km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(keys, password);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(km.getKeyManagers(), null, null);
        return new Identity(tls, pin((X509Certificate) keys.getCertificate(alias)));
    }

    private static SSLContext client(String code) throws GeneralSecurityException, IOException {
        String expected = code.replace(" ", "").replace("-", "").toLowerCase(Locale.ROOT);
        if (!expected.matches("[0-9a-f]{16}|[0-9a-f]{64}")) throw new IOException("请输入接收端显示的 16 位指纹");
        X509TrustManager trust = new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                throw new CertificateException("不支持客户端证书");
            }
            public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                if (chain == null || chain.length == 0 || !pin(chain[0]).startsWith(expected))
                    throw new CertificateException("接收端证书指纹不匹配");
            }
        };
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, new TrustManager[]{trust}, null);
        return tls;
    }

    private static void handshake(SSLSocket socket) throws IOException {
        List<String> protocols = new ArrayList<>(Arrays.asList(socket.getSupportedProtocols()));
        protocols.retainAll(Arrays.asList("TLSv1.3", "TLSv1.2"));
        socket.setEnabledProtocols(protocols.toArray(new String[0]));
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(15_000);
        socket.startHandshake();
        socket.setSoTimeout(WAIT_MS);
    }

    public Result send(String host, int port, String code, String name, Source source,
                       Consumer<String> status) throws IOException, GeneralSecurityException {
        return sendFiles(host, port, code, Collections.singletonList(new Item(name, source)), status::accept);
    }

    public Result sendFiles(String host, int port, String code, List<Item> items, Observer status)
            throws IOException, GeneralSecurityException {
        if (items.isEmpty() || items.size() > MAX_ITEMS) throw new IOException("每批可发送 1 至 100 项");
        InetAddress ip = address(host);
        SSLContext context = client(code);
        for (Item item : items) checkName(item.name());
        status.item(items.get(0).name(), 1, items.size());
        status.accept("正在读取源文件并计算 SHA-256");
        Offer offer = inspect(items.get(0).name(), items.get(0).source());
        status.accept("正在连接并核对接收端指纹");
        SSLSocket socket = track((SSLSocket) context.getSocketFactory().createSocket());
        socket.connect(new InetSocketAddress(ip, port), 8000);
        handshake(socket);
        status.verified(pin((X509Certificate)socket.getSession().getPeerCertificates()[0]));
        DataInputStream in = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        if (items.size() > 1) {
            out.writeInt(BATCH);
            out.writeInt(items.size());
        }
        Result result = null;
        for (int i=0; i<items.size(); i++) {
            Item item = items.get(i);
            if (i>0) {
                status.item(item.name(), i+1, items.size());
                status.accept("正在计算 SHA-256");
                offer = inspect(item.name(), item.source());
            }
            result = Transfer.send(in, out, offer, item.source(), status);
            status.result(result);
            if (result.state() != State.DELIVERED) break;
        }
        return result;
    }

    public record Invitation(String host, int port, String code) {}

    public Result receive(String host, int port, Identity identity, Path inbox, Consumer<Invitation> ready,
                          Approval approval, Consumer<String> status) throws IOException {
        return receiveFiles(host, port, identity, inbox, ready, approval, status::accept);
    }

    public Result receiveFiles(String host, int port, Identity identity, Path inbox, Consumer<Invitation> ready,
                          Approval approval, Observer status) throws IOException {
        SSLServerSocket server = track((SSLServerSocket) identity.context().getServerSocketFactory()
                .createServerSocket(port, 1, address(host)));
        server.setSoTimeout(WAIT_MS);
        ready.accept(new Invitation(host, server.getLocalPort(), identity.pin()));
        SSLSocket socket = track((SSLSocket) server.accept());
        server.close();
        if (!local(socket.getInetAddress())) throw new IOException("仅接受私网或回环地址");
        handshake(socket);
        socket.setSoTimeout(15_000);
        status.accept("请求来源 " + socket.getInetAddress().getHostAddress() + "（身份未认证）");
        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        // An unprefixed v1 offer is still a complete single-file session.
        in.mark(4);
        final int count;
        if (in.readInt() == BATCH) count = in.readInt();
        else { in.reset(); count = 1; }
        if (count < 1 || count > MAX_ITEMS) throw new IOException("批次大小无效");
        Result result = null;
        for (int i=1; i<=count; i++) {
            final int index = i;
            result = Transfer.receive(in, out, inbox, offer -> {
                status.item(offer.name(), index, count);
                boolean accept = approval.allow(offer);
                socket.setSoTimeout(WAIT_MS);
                return accept;
            }, status);
            status.result(result);
            if (result.state() != State.SAVED) break;
        }
        return result;
    }
}
