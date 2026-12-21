package link.core;

import link.desktop.Main;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import static link.core.Transfer.*;
import static org.junit.Assert.*;

public class TransferTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final String HOST = "127.0.0.1";
    private static final Consumer<String> QUIET = ignored -> {};
    private static Lan.Identity identity;
    private Path inbox;
    private final ExecutorService thread = Executors.newSingleThreadExecutor();

    @BeforeClass public static void cert() throws Exception { identity = Main.identity(); }
    @Before public void setup() { inbox = tmp.getRoot().toPath().resolve("收件箱"); }
    @After public void stop() { thread.shutdownNow(); }

    private static Source bytes(byte[] data) { return () -> new ByteArrayInputStream(data); }

    private Result exchange(String name, Source source, Approval approval, State expected) throws Exception {
        try (Lan receiver = new Lan(); Lan sender = new Lan()) {
            var invitation = new CompletableFuture<Lan.Invitation>();
            Future<Result> receiving = thread.submit(() -> {
                try (receiver) {
                    return receiver.receive(HOST, 0, identity, inbox, invitation::complete, approval, QUIET);
                }
            });
            Lan.Invitation info = invitation.get(5, TimeUnit.SECONDS);
            Result sent = sender.send(HOST, info.port(), info.code(), name, source, QUIET);
            sender.close();
            Result received = receiving.get(5, TimeUnit.SECONDS);
            assertEquals(expected, sent.state());
            assertEquals(expected == State.REFUSED ? State.REFUSED : State.SAVED, received.state());
            assertEquals(sent.offer(), received.offer());
            return received;
        }
    }

    @Test public void approvalBeforeBodyAndIndependentReadback() throws Exception {
        byte[] data = new byte[3 * 1024 * 1024 + 7];
        new Random(119).nextBytes(data);
        AtomicInteger opens = new AtomicInteger();
        Source source = () -> { opens.incrementAndGet(); return new ByteArrayInputStream(data); };
        Result r = exchange("样本 🎧.bin", source, offer -> {
            assertEquals(1, opens.get());
            assertEquals(data.length, offer.size());
            assertFalse(Files.exists(inbox));
            return true;
        }, State.DELIVERED);
        assertEquals(2, opens.get());
        assertArrayEquals(data, Files.readAllBytes(r.file()));
        assertEquals("样本 🎧.bin", r.file().getFileName().toString());
    }

    @Test public void rejectionDoesNotReopenSourceOrCreateInbox() throws Exception {
        AtomicInteger opens = new AtomicInteger();
        exchange("拒绝.txt", () -> {
            opens.incrementAndGet();
            return new ByteArrayInputStream(new byte[]{5});
        }, o -> false, State.REFUSED);
        assertEquals(1, opens.get());
        assertFalse(Files.exists(inbox));
    }

    @Test public void zeroBytesAndCollisionKeepBoth() throws Exception {
        Result first = exchange("photo.png", bytes(new byte[0]), o -> true, State.DELIVERED);
        Result second = exchange("photo.png", bytes(new byte[]{7}), o -> true, State.DELIVERED);
        assertEquals(0, Files.size(first.file()));
        assertEquals("photo (1).png", second.file().getFileName().toString());
        assertArrayEquals(new byte[]{7}, Files.readAllBytes(second.file()));
    }

    @Test public void wrongPinCannotReachApproval() throws Exception {
        try (Lan receiver = new Lan(); Lan sender = new Lan()) {
            var invitation = new CompletableFuture<Lan.Invitation>();
            AtomicBoolean asked = new AtomicBoolean();
            Future<Result> receiving = thread.submit(() -> {
                try (receiver) {
                    return receiver.receive(HOST, 0, identity, inbox, invitation::complete,
                            o -> { asked.set(true); return true; }, QUIET);
                }
            });
            int port = invitation.get(5, TimeUnit.SECONDS).port();
            assertThrows(javax.net.ssl.SSLHandshakeException.class,
                    () -> sender.send(HOST, port, "0123456789abcdef", "private", bytes(new byte[1]), QUIET));
            assertThrows(ExecutionException.class, () -> receiving.get(5, TimeUnit.SECONDS));
            assertFalse(asked.get());
            assertFalse(Files.exists(inbox));
        }
    }

    private DataInputStream request(Offer offer, byte[] body, boolean end) throws IOException {
        var wire = new ByteArrayOutputStream();
        var out = new DataOutputStream(wire);
        writeOffer(out, offer);
        out.write(body);
        if (end) out.writeInt(END);
        return new DataInputStream(new ByteArrayInputStream(wire.toByteArray()));
    }

    private void invalid(Offer offer, byte[] body, boolean end, boolean expectPrompt) throws Exception {
        var wire = request(offer, body, end);
        var response = new ByteArrayOutputStream();
        AtomicBoolean prompted = new AtomicBoolean();
        assertThrows(IOException.class, () -> receive(wire, new DataOutputStream(response), inbox,
                o -> { prompted.set(true); return true; }, QUIET));
        assertEquals(expectPrompt, prompted.get());
        if (expectPrompt) assertArrayEquals(new byte[]{ACCEPT, FAILED}, response.toByteArray());
        if (Files.exists(inbox)) try (var files = Files.list(inbox)) {
            assertEquals(0, files.count());
        }
    }

    @Test public void truncatedChangedOrUnfinishedNeverCommitted() throws Exception {
        Offer o = inspect("x", bytes(new byte[]{1, 2}));
        invalid(o, new byte[]{1}, false, true);
        invalid(o, new byte[]{1, 3}, true, true);
        invalid(o, new byte[]{1, 2}, false, true);
    }

    @Test public void rejectUnsafeNamesAndSizesBeforePrompt() throws Exception {
        Offer o = inspect("x", bytes(new byte[0]));
        for (String name : List.of("../escape", "a\\b", "C:stream", "NUL.txt", "COM¹", "hidden.",
                "test\n.txt", "a\u202eb", ".part", "x".repeat(201))) {
            invalid(new Offer(o.id(), name, 0, o.sha256()), new byte[0], true, false);
        }
        for (long size : new long[]{-1, MAX_BYTES + 1}) {
            invalid(new Offer(o.id(), "x", size, o.sha256()), new byte[0], true, false);
        }
        assertFalse(Files.exists(inbox));
    }

    @Test public void lostOrMismatchedReceiptNeverMeansDelivered() throws Exception {
        Source data = bytes(new byte[0]);
        Offer o = inspect("empty", data);
        for (int fault = 0; fault < 4; fault++) {
            var wire = new ByteArrayOutputStream();
            var ack = new DataOutputStream(wire);
            ack.writeByte(ACCEPT);
            if (fault != 0) {
                ack.writeByte(STORED);
                ack.writeUTF(fault == 1 ? UUID.randomUUID().toString() : o.id());
                ack.writeLong(fault == 2 ? 1 : 0);
                ack.writeUTF(fault == 3 ? "0".repeat(64) : o.sha256());
            }
            Result result = send(new DataInputStream(new ByteArrayInputStream(wire.toByteArray())),
                    new DataOutputStream(new ByteArrayOutputStream()), o, data, QUIET);
            assertEquals(State.UNCONFIRMED, result.state());
        }
    }

    @Test public void failedReceiptWritePreservesVerifiedFile() throws Exception {
        byte[] data = {42};
        var wire = request(inspect("file", bytes(data)), data, true);
        var broken = new DataOutputStream(new OutputStream() {
            @Override public void write(int b) throws IOException {
                if (b != ACCEPT) throw new IOException("lost");
            }
        });
        Result result = receive(wire, broken, inbox, o -> true, QUIET);
        assertEquals(State.SAVED_ACK_FAILED, result.state());
        assertArrayEquals(data, Files.readAllBytes(result.file()));
    }

    @Test public void onlyLiteralPrivateOrLoopbackAddresses() throws Exception {
        for (String ip : List.of("0.0.0.0", "example.org", "8.8.8.8", "127.1", "192.168.300.1"))
            assertThrows(IOException.class, () -> Lan.address(ip));
        assertEquals("192.168.1.2", Lan.address("192.168.1.2").getHostAddress());
    }

    @Test public void hundredSequentialSmallFiles() throws Exception {
        for (int i = 0; i < 100; i++) {
            byte[] data = new byte[32 + i];
            new Random(i).nextBytes(data);
            Result r = exchange("item-" + i, bytes(data), o -> true, State.DELIVERED);
            assertArrayEquals(data, Files.readAllBytes(r.file()));
        }
        try (var files = Files.list(inbox)) { assertEquals(100, files.count()); }
    }

    @Test public void oneGiBStreaming() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("large"));
        Path source = tmp.newFile("large.bin").toPath();
        byte[] block = new byte[1024 * 1024];
        Random random = new Random(375);
        try (OutputStream out = Files.newOutputStream(source)) {
            for (int i = 0; i < 1024; i++) {
                random.nextBytes(block);
                out.write(block);
            }
        }
        Result saved = exchange("large.bin", () -> Files.newInputStream(source), o -> true, State.DELIVERED);
        assertEquals(1L << 30, Files.size(saved.file()));
        assertEquals(-1L, Files.mismatch(source, saved.file()));
    }
}
