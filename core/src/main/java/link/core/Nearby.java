package link.core;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Bidirectional LAN discovery using subnet broadcast, multicast, active probes, and unicast replies.
 * Beacons are untrusted hints. TLS pinning and manual approval still apply. */
public final class Nearby {
    private Nearby() {}
    public static final int PORT = Lan.PORT + 1;
    static final String MULTICAST_GROUP = "239.255.43.82";
    private static final String PREFIX = "AnyToss/2 ";
    private static final String PROBE_PREFIX = "AnyToss/2P ";
    public record Peer(String host, String fingerprint, String label) {}

    static String label(String raw) {
        String s = raw == null ? "" : raw.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", "").trim();
        return s.isEmpty() ? "AnyToss" : s.substring(0, Math.min(32, s.length()));
    }

    static Peer parse(String host, String payload) throws IOException {
        if (payload == null || payload.length() > 180) return null;
        String rest;
        if (payload.startsWith(PREFIX)) rest = payload.substring(PREFIX.length());
        else if (payload.startsWith(PROBE_PREFIX)) rest = payload.substring(PROBE_PREFIX.length());
        else return null;
        String[] parts = rest.split(" ", 2);
        if (parts.length != 2 || !parts[0].matches("[a-f0-9]{64}")) return null;
        if (Lan.address(host).isLoopbackAddress()) return null;
        return new Peer(host, parts[0], label(parts[1]));
    }

    static boolean isProbe(String payload) {
        return payload != null && payload.startsWith(PROBE_PREFIX);
    }

    private static volatile Consumer<DatagramSocket> socketBinder = s -> {};
    public static void setSocketBinder(Consumer<DatagramSocket> binder) {
        socketBinder = binder == null ? s -> {} : binder;
    }

    static List<InterfaceAddress> lanAddresses() throws SocketException {
        List<InterfaceAddress> out = new ArrayList<>();
        for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            try {
                if (!nic.isUp() || nic.isLoopback() || nic.isPointToPoint()) continue;
                String name = (nic.getName() + " " + nic.getDisplayName()).toLowerCase(Locale.ROOT);
                if (name.contains("clash") || name.contains("tun") || name.contains("tap") || name.contains("vethernet")
                        || name.contains("wsl") || name.contains("vmware") || name.contains("virtualbox")
                        || name.contains("rmnet") || name.contains("ccmni") || name.contains("pdp") || name.contains("dummy"))
                    continue;
                for (InterfaceAddress ia : nic.getInterfaceAddresses()) {
                    InetAddress addr = ia.getAddress();
                    if (addr instanceof Inet4Address && addr.isSiteLocalAddress() && !addr.isLoopbackAddress())
                        out.add(ia);
                }
            } catch (SocketException ignored) {}
        }
        return out;
    }

    /** Sends one discovery packet (HELLO or PROBE) across all active real LAN interfaces (subnet broadcast + multicast + direct known peers). */
    public static void broadcastOnce(String fingerprint, String name, boolean probe, Collection<String> directHosts) {
        if (fingerprint == null || !fingerprint.matches("[a-f0-9]{64}")) return;
        byte[] data = ((probe ? PROBE_PREFIX : PREFIX) + fingerprint + " " + label(name)).getBytes(StandardCharsets.UTF_8);
        InetAddress mcast = null;
        try { mcast = InetAddress.getByName(MULTICAST_GROUP); } catch (UnknownHostException ignored) {}
        try {
            List<InterfaceAddress> nics = lanAddresses();
            for (InterfaceAddress ia : nics) {
                try (DatagramSocket sock = new DatagramSocket(0, ia.getAddress())) {
                    socketBinder.accept(sock);
                    sock.setBroadcast(true);
                    InetAddress bcast = ia.getBroadcast();
                    if (bcast != null) {
                        try { sock.send(new DatagramPacket(data, data.length, bcast, PORT)); } catch (IOException ignored) {}
                    }
                    try { sock.send(new DatagramPacket(data, data.length, InetAddress.getByName("255.255.255.255"), PORT)); } catch (IOException ignored) {}
                    if (mcast != null) {
                        try { sock.send(new DatagramPacket(data, data.length, mcast, PORT)); } catch (IOException ignored) {}
                    }
                } catch (IOException ignored) {}
            }
            if (directHosts != null && !directHosts.isEmpty()) {
                try (DatagramSocket sock = new DatagramSocket()) {
                    socketBinder.accept(sock);
                    for (String host : directHosts) {
                        try {
                            InetAddress ip = Lan.address(host);
                            if (!ip.isLoopbackAddress()) sock.send(new DatagramPacket(data, data.length, ip, PORT));
                        } catch (IOException ignored) {}
                    }
                } catch (IOException ignored) {}
            }
        } catch (SocketException ignored) {}
    }

    /** Foreground always-on discovery responder: listens on UDP 43822 + multicast 239.255.43.82, replies unicast to probes, and reports peers. */
    public static final class Presence implements Closeable {
        private final MulticastSocket socket;
        private final String selfFingerprint;
        private final String selfLabel;
        private volatile boolean advertise = true;
        private volatile boolean closed;
        private final Thread reader;

        public Presence(String selfFingerprint, String selfLabel, Consumer<Peer> onPeer) throws IOException {
            this.selfFingerprint = selfFingerprint;
            this.selfLabel = label(selfLabel);
            this.socket = new MulticastSocket(null);
            this.socket.setReuseAddress(true);
            this.socket.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), PORT));
            socketBinder.accept(this.socket);
            this.socket.setSoTimeout(500);
            try {
                InetAddress group = InetAddress.getByName(MULTICAST_GROUP);
                for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    try {
                        if (!nic.isUp() || nic.isLoopback() || !nic.supportsMulticast()) continue;
                        boolean hasIpv4 = false;
                        for (InetAddress a : Collections.list(nic.getInetAddresses()))
                            if (a instanceof Inet4Address && a.isSiteLocalAddress()) hasIpv4 = true;
                        if (hasIpv4) socket.joinGroup(new InetSocketAddress(group, PORT), nic);
                    } catch (IOException ignored) {}
                }
            } catch (IOException ignored) {}
            this.reader = new Thread(() -> loop(onPeer), "AnyToss-Presence");
            this.reader.setDaemon(true);
            this.reader.start();
        }

        public void setAdvertise(boolean enabled) { advertise = enabled; }

        private void loop(Consumer<Peer> onPeer) {
            byte[] buf = new byte[512];
            while (!closed && !Thread.currentThread().isInterrupted()) {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException timeout) {
                    continue;
                } catch (IOException e) {
                    if (closed) return;
                    continue;
                }
                InetAddress src = packet.getAddress();
                if (src == null || !(src instanceof Inet4Address) || !src.isSiteLocalAddress()) continue;
                String raw = new String(buf, 0, packet.getLength(), StandardCharsets.UTF_8);
                try {
                    Peer peer = parse(src.getHostAddress(), raw);
                    if (peer == null || peer.fingerprint().equals(selfFingerprint)) continue;
                    onPeer.accept(peer);
                    // Unicast reply + subnet broadcast reply so return traffic works even under VPN or multicast filters.
                    if (advertise && isProbe(raw)) {
                        byte[] reply = (PREFIX + selfFingerprint + " " + selfLabel).getBytes(StandardCharsets.UTF_8);
                        try (DatagramSocket outSock = new DatagramSocket()) {
                            socketBinder.accept(outSock);
                            outSock.setBroadcast(true);
                            try { outSock.send(new DatagramPacket(reply, reply.length, src, PORT)); } catch (IOException ignored) {}
                            if (packet.getPort() != PORT && packet.getPort() > 0) {
                                try { outSock.send(new DatagramPacket(reply, reply.length, src, packet.getPort())); } catch (IOException ignored) {}
                            }
                            for (InterfaceAddress ia : lanAddresses()) {
                                if (ia.getBroadcast() != null) {
                                    try { outSock.send(new DatagramPacket(reply, reply.length, ia.getBroadcast(), PORT)); } catch (IOException ignored) {}
                                }
                            }
                        } catch (IOException ignored) {}
                    }
                } catch (IOException ignored) {}
            }
        }

        @Override public void close() {
            closed = true;
            socket.close();
            reader.interrupt();
        }
    }

    public static void announce(String host, String fingerprint, String name, int durationMillis) throws IOException {
        InetAddress address = Lan.address(host);
        if (address.isLoopbackAddress()) return;
        NetworkInterface network = NetworkInterface.getByInetAddress(address);
        if (network == null) throw new IOException("此地址不可用");
        InetAddress broadcast = null;
        for (InterfaceAddress nic : network.getInterfaceAddresses()) {
            if (address.equals(nic.getAddress())) broadcast = nic.getBroadcast();
        }
        InetAddress mcast = InetAddress.getByName(MULTICAST_GROUP);
        byte[] data = (PREFIX + fingerprint + " " + label(name)).getBytes(StandardCharsets.UTF_8);
        try (DatagramSocket socket = new DatagramSocket(0, address)) {
            socket.setBroadcast(true);
            for (int i = 0; i * 2000 < durationMillis && !Thread.currentThread().isInterrupted(); i++) {
                if (broadcast != null) {
                    try { socket.send(new DatagramPacket(data, data.length, broadcast, PORT)); } catch (IOException ignored) {}
                }
                try { socket.send(new DatagramPacket(data, data.length, mcast, PORT)); } catch (IOException ignored) {}
                try { Thread.sleep(2000); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            }
        }
    }

    public static void listen(Consumer<Peer> handler) throws IOException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (MulticastSocket socket = new MulticastSocket(null)) {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), PORT));
            socket.setSoTimeout(400);
            try {
                InetAddress group = InetAddress.getByName(MULTICAST_GROUP);
                for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    try {
                        if (!nic.isUp() || nic.isLoopback() || !nic.supportsMulticast()) continue;
                        socket.joinGroup(new InetSocketAddress(group, PORT), nic);
                    } catch (IOException ignored) {}
                }
            } catch (IOException ignored) {}
            byte[] buf = new byte[256];
            while (System.nanoTime() < end && !Thread.currentThread().isInterrupted()) {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                try { socket.receive(packet); } catch (SocketTimeoutException timeout) { continue; }
                if (!packet.getAddress().isSiteLocalAddress() || !(packet.getAddress() instanceof Inet4Address)) continue;
                Peer peer = parse(packet.getAddress().getHostAddress(),
                        new String(buf, 0, packet.getLength(), StandardCharsets.UTF_8));
                if (peer != null) handler.accept(peer);
            }
        }
    }
}
