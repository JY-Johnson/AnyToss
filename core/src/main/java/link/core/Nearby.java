package link.core;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Receivers announce their public certificate hash on the chosen LAN only.
 * Beacons are untrusted hints. TLS pinning and manual approval still apply. */
public final class Nearby {
    private Nearby() {}
    private static final int PORT = Lan.PORT + 1;
    private static final String PREFIX = "AnyToss/2 ";
    public record Peer(String host, String fingerprint, String label) {}

    static String label(String raw) {
        String s = raw.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", "").trim();
        return s.isEmpty() ? "AnyToss" : s.substring(0, Math.min(32, s.length()));
    }

    static Peer parse(String host, String payload) throws IOException {
        if (!payload.startsWith(PREFIX) || payload.length()>180) return null;
        String[] parts = payload.substring(PREFIX.length()).split(" ", 2);
        if (parts.length != 2 || !parts[0].matches("[a-f0-9]{64}")) return null;
        if (Lan.address(host).isLoopbackAddress()) return null;
        return new Peer(host, parts[0], label(parts[1]));
    }

    public static void announce(String host, String fingerprint, String name,int durationMillis) throws IOException {
        InetAddress address = Lan.address(host);
        if (address.isLoopbackAddress()) return;
        NetworkInterface network = NetworkInterface.getByInetAddress(address);
        if (network == null) throw new IOException("此地址不可用");
        InetAddress broadcast = null;
        for (InterfaceAddress nic : network.getInterfaceAddresses()) {
            if (address.equals(nic.getAddress())) broadcast = nic.getBroadcast();
        }
        if (broadcast == null) throw new IOException("当前网络不支持附近发现");
        byte[] data = (PREFIX + fingerprint + " " + label(name)).getBytes(StandardCharsets.UTF_8);
        try (DatagramSocket socket = new DatagramSocket(0, address)) {
            socket.setBroadcast(true);
            DatagramPacket packet = new DatagramPacket(data, data.length, broadcast, PORT);
            for (int i=0; i*2000<durationMillis && !Thread.currentThread().isInterrupted(); i++) {
                socket.send(packet);
                try { Thread.sleep(2000); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            }
        }
    }

    public static void listen(Consumer<Peer> handler) throws IOException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (DatagramSocket socket = new DatagramSocket(PORT, InetAddress.getByName("0.0.0.0"))) {
            socket.setSoTimeout(400);
            byte[] buf = new byte[256];
            while (System.nanoTime()<end && !Thread.currentThread().isInterrupted()) {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                try { socket.receive(packet); } catch (SocketTimeoutException timeout) { continue; }
                if (!packet.getAddress().isSiteLocalAddress() || !(packet.getAddress() instanceof Inet4Address)) continue;
                Peer peer = parse(packet.getAddress().getHostAddress(),
                        new String(buf,0,packet.getLength(),StandardCharsets.UTF_8));
                if (peer != null) handler.accept(peer);
            }
        }
    }
}
