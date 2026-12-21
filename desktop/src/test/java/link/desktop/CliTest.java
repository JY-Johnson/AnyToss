package link.desktop;

import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

public class CliTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final List<Process> children = new ArrayList<>();

    private Process launch(String... args) throws IOException {
        List<String> command = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElseThrow(),
                "-jar", System.getProperty("cli")));
        command.addAll(Arrays.asList(args));
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        children.add(p);
        p.onExit().orTimeout(25, TimeUnit.SECONDS).exceptionally(e -> p.destroyForcibly());
        return p;
    }

    @After public void cleanup() {
        children.forEach(p -> { if (p.isAlive()) p.destroyForcibly(); });
    }

    private void check(boolean approve) throws Exception {
        Path dir = tmp.getRoot().toPath();
        Path source = Files.writeString(dir.resolve("中文 示例.txt"), "AnyToss · 随传\n回环验证");
        Path inbox = dir.resolve("收件箱");
        Process receiver = launch("receive", "127.0.0.1", inbox.toString());
        BufferedReader log = receiver.inputReader(StandardCharsets.UTF_8);
        String line = log.readLine();
        assertTrue(line, line != null && line.contains("等待连接"));
        String code = log.readLine().split(" ")[1];
        Process sender = launch("send", "127.0.0.1", code, source.toString());
        do {
            line = log.readLine();
            assertNotNull("receiver ended before approval", line);
        } while (!line.contains("输入 y"));
        assertFalse(Files.exists(inbox));
        assertTrue(sender.isAlive());
        receiver.getOutputStream().write((approve ? "y\n" : "n\n").getBytes(StandardCharsets.US_ASCII));
        receiver.getOutputStream().flush();
        assertTrue(sender.waitFor(10, TimeUnit.SECONDS));
        assertTrue(receiver.waitFor(10, TimeUnit.SECONDS));
        String output = new String(sender.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(output, approve ? 0 : 2, sender.exitValue());
        assertEquals(approve ? 0 : 2, receiver.exitValue());
        assertTrue(output, output.contains(approve ? "已送达" : "已拒绝"));
        if (approve) assertEquals(-1, Files.mismatch(source, inbox.resolve(source.getFileName())));
        else assertFalse(Files.exists(inbox));
    }

    @Test public void acceptAcrossProcesses() throws Exception { check(true); }
    @Test public void declineAcrossProcesses() throws Exception { check(false); }
}
