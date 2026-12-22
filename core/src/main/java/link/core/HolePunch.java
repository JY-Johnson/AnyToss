package link.core;

import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;

/** RFC 5389 STUN reflexive endpoint discovery and direct P2P candidate probing. */
public final class HolePunch {
    static final int MAGIC_COOKIE = 0x2112A442;
    private static final SecureRandom RANDOM = new SecureRandom();

    private HolePunch() {}

    public record PublicEndpoint(String ip, int port) {}

    public static byte[] buildBindingRequest(byte[] txId) {
        if (txId == null || txId.length != 12) throw new IllegalArgumentException("txId must be 12 bytes");
        ByteBuffer buf = ByteBuffer.allocate(20);
        buf.putShort((short) 0x0001); // Binding Request
        buf.putShort((short) 0x0000); // Message Length = 0
        buf.putInt(MAGIC_COOKIE);
        buf.put(txId);
        return buf.array();
    }

    public static PublicEndpoint parseBindingResponse(byte[] data, int length, byte[] expectedTxId) throws IOException {
        if (data == null || length < 20) throw new IOException("STUN 响应过短");
        ByteBuffer buf = ByteBuffer.wrap(data, 0, length);
        int type = buf.getShort() & 0xFFFF;
        int msgLen = buf.getShort() & 0xFFFF;
        int cookie = buf.getInt();
        byte[] txId = new byte[12];
        buf.get(txId);
        if (type != 0x0101 || cookie != MAGIC_COOKIE || !Arrays.equals(txId, expectedTxId))
            throw new IOException("STUN 响应校验失败");
        int end = Math.min(length, 20 + msgLen);
        PublicEndpoint fallback = null;
        while (buf.position() + 4 <= end) {
            int attrType = buf.getShort() & 0xFFFF;
            int attrLen = buf.getShort() & 0xFFFF;
            if (buf.position() + attrLen > end) break;
            int start = buf.position();
            if ((attrType == 0x0020 || attrType == 0x0001) && attrLen >= 8) {
                buf.get(); // reserved
                int family = buf.get() & 0xFF;
                if (family == 0x01) { // IPv4
                    int rawPort = buf.getShort() & 0xFFFF;
                    int rawIp = buf.getInt();
                    int port = attrType == 0x0020 ? (rawPort ^ (MAGIC_COOKIE >>> 16)) : rawPort;
                    int ipInt = attrType == 0x0020 ? (rawIp ^ MAGIC_COOKIE) : rawIp;
                    byte[] addr = new byte[]{
                            (byte) ((ipInt >>> 24) & 0xFF),
                            (byte) ((ipInt >>> 16) & 0xFF),
                            (byte) ((ipInt >>> 8) & 0xFF),
                            (byte) (ipInt & 0xFF)
                    };
                    PublicEndpoint ep = new PublicEndpoint(InetAddress.getByAddress(addr).getHostAddress(), port);
                    if (attrType == 0x0020) return ep;
                    fallback = ep;
                }
            }
            int padded = (attrLen + 3) & ~3;
            buf.position(Math.min(end, start + padded));
        }
        if (fallback != null) return fallback;
        throw new IOException("STUN 响应未包含映射地址");
    }

    public static PublicEndpoint discover(String stunHost, int stunPort) throws IOException {
        if (stunHost == null || stunHost.isBlank() || stunPort < 1 || stunPort > 65535)
            throw new IOException("无效的 STUN 服务器地址");
        byte[] txId = new byte[12];
        RANDOM.nextBytes(txId);
        byte[] req = buildBindingRequest(txId);
        try (DatagramSocket sock = new DatagramSocket()) {
            sock.setSoTimeout(2500);
            InetAddress addr = InetAddress.getByName(stunHost);
            sock.send(new DatagramPacket(req, req.length, addr, stunPort));
            byte[] resp = new byte[512];
            DatagramPacket pkt = new DatagramPacket(resp, resp.length);
            sock.receive(pkt);
            return parseBindingResponse(resp, pkt.getLength(), txId);
        }
    }

    /** Attempts a fast direct TCP P2P connection before falling back to relay. Returns null if NAT blocks direct connect. */
    static Socket tryDirectTcp(String candidateIp, int candidatePort, String room, int timeoutMs) {
        if (candidateIp == null || candidateIp.isBlank() || candidatePort < 1 || candidatePort > 65535) return null;
        Socket direct = new Socket();
        try {
            direct.connect(new InetSocketAddress(candidateIp, candidatePort), timeoutMs);
            direct.setTcpNoDelay(true);
            direct.setSoTimeout(timeoutMs);
            byte[] token = ("P2P1" + room.toLowerCase(java.util.Locale.ROOT)).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            direct.getOutputStream().write(token);
            direct.getOutputStream().flush();
            if (direct.getInputStream().read() == '+') {
                direct.setSoTimeout(15_000);
                return direct;
            }
            direct.close();
            return null;
        } catch (IOException ignored) {
            try { direct.close(); } catch (IOException e) {}
            return null;
        }
    }

    /** Accepts one direct TCP P2P probe matching the room code within timeoutMs, or returns null. */
    static Socket acceptDirectTcp(ServerSocket listener, String room, int timeoutMs) {
        try {
            listener.setSoTimeout(timeoutMs);
            Socket s = listener.accept();
            s.setTcpNoDelay(true);
            s.setSoTimeout(timeoutMs);
            byte[] buf = new byte[36];
            new java.io.DataInputStream(s.getInputStream()).readFully(buf);
            String expected = "P2P1" + room.toLowerCase(java.util.Locale.ROOT);
            if (expected.equals(new String(buf, java.nio.charset.StandardCharsets.US_ASCII))) {
                s.getOutputStream().write('+');
                s.getOutputStream().flush();
                s.setSoTimeout(15_000);
                return s;
            }
            s.close();
            return null;
        } catch (IOException ignored) {
            return null;
        }
    }
}
