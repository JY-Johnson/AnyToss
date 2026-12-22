package link.desktop;

import link.core.Lan;
import link.core.SharedFiles;
import link.core.Transfer;
import link.core.Transfer.Result;
import java.io.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.util.UUID;
import java.util.concurrent.*;

public final class Main {
    private Main() {}

    // The CLI uses a one-off certificate. The GUI keeps its identity in the user's app data.
    public static Lan.Identity identity() throws Exception {
        String pass = UUID.randomUUID().toString();
        Path dir = Files.createTempDirectory("anytoss-");
        Path file = dir.resolve("session.p12");
        try {
            return loadIdentity(file,pass);
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
    }

    static Lan.Identity loadIdentity(Path file, String pass) throws Exception {
        if (!Files.exists(file)) {
            String exe = File.separatorChar == '\\' ? "keytool.exe" : "keytool";
            Path keytool = Path.of(System.getProperty("java.home"), "bin", exe);
            ProcessBuilder builder = new ProcessBuilder(keytool.toString(), "-genkeypair",
                    "-alias", "dl", "-dname", "CN=AnyToss", "-keyalg", "EC",
                    "-groupname", "secp256r1", "-validity", "3650", "-storetype", "PKCS12",
                    "-keystore", file.toString(), "-storepass:env", "DL_PASS");
            builder.environment().put("DL_PASS", pass);
            Process child = builder.redirectErrorStream(true).start();
            byte[] log = child.getInputStream().readAllBytes();
            if (child.waitFor() != 0) throw new IOException("生成临时证书失败 " + new String(log));
        }
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            keys.load(in, pass.toCharArray());
        }
        return Lan.identity(keys, "dl", pass.toCharArray());
    }

    public static void main(String[] args) {
        if (System.console() == null) {
            System.setOut(new PrintStream(System.out, true, java.nio.charset.StandardCharsets.UTF_8));
            System.setErr(new PrintStream(System.err, true, java.nio.charset.StandardCharsets.UTF_8));
        }
        try {
            System.exit(run(args));
        } catch (Exception e) {
            System.err.println("未完成 · " + e);
            System.exit(1);
        }
    }

    static int run(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--window")) return WindowBridge.run();
        try (Lan session = new Lan()) {
            Result result;
            if (args.length == 3 && args[0].equals("receive")) {
                Path inbox = Path.of(args[2]).toAbsolutePath().normalize();
                result = session.receive(args[1], Lan.PORT, identity(), inbox,
                    invite -> System.out.printf("等待连接（120 秒） %s:%d%n临时指纹 %s%n",
                            invite.host(), invite.port(), invite.code()),
                    offer -> {
                        System.out.printf("文件 %s%n大小 %d 字节%nSHA-256 %s%n",
                                offer.name(), offer.size(), offer.sha256());
                        System.out.println("核实请求后 90 秒内输入 y 并回车接收，其他输入或超时拒绝");
                        return CompletableFuture.supplyAsync(() -> {
                            try {
                                String line = new BufferedReader(new InputStreamReader(System.in)).readLine();
                                return "y".equalsIgnoreCase(line);
                            } catch (IOException e) {
                                return false;
                            }
                        }).completeOnTimeout(false, 90, TimeUnit.SECONDS).join();
                    }, System.out::println);
            } else if (args.length == 4 && args[0].equals("send")) {
                Path source = Path.of(args[3]);
                if (!Files.isRegularFile(source)) throw new IOException("请选择普通文件");
                result = session.send(args[1], Lan.PORT, args[2], source.getFileName().toString(),
                        () -> Files.newInputStream(source), System.out::println);
            } else if (args.length == 5 && args[0].equals("pull-list")) {
                String pass = System.getenv("ANYTOSS_ID_PASS");
                Lan.Identity id = (pass != null && !pass.isEmpty()) ? loadIdentity(Path.of(args[3]), pass) : identity();
                java.util.List<String> names = new java.util.ArrayList<>();
                session.pullFiles(args[1], Lan.PORT, args[2], id, "AnyToss-Agent",
                        (in, out, peer) -> names.addAll(SharedFiles.fetch(in, out, peer, Path.of(args[4]), "list", "", System.out::println)),
                        System.out::println);
                for (String n : names) System.out.println("ITEM " + n);
                return 0;
            } else if (args.length == 6 && args[0].equals("pull-get")) {
                String pass = System.getenv("ANYTOSS_ID_PASS");
                Lan.Identity id = (pass != null && !pass.isEmpty()) ? loadIdentity(Path.of(args[3]), pass) : identity();
                Path destDir = Path.of(args[5]).toAbsolutePath().normalize();
                Files.createDirectories(destDir);
                final Transfer.Result[] got = new Transfer.Result[1];
                session.pullFiles(args[1], Lan.PORT, args[2], id, "AnyToss-Agent",
                        (in, out, peer) -> SharedFiles.fetch(in, out, peer, destDir, "get", args[4], new Transfer.Observer() {
                            public void accept(String s) { System.out.println(s); }
                            public void result(Result r) { got[0] = r; }
                        }),
                        System.out::println);
                if (got[0] == null || got[0].state() != Transfer.State.SAVED) return 1;
                System.out.println(got[0].file());
                System.out.println("SHA-256 " + got[0].offer().sha256());
                return 0;
            } else {
                System.out.println("""
                        AnyToss · 随传
                        每次只收发一个文件
                        java -jar AnyToss.jar receive <本机IPv4> <收件箱目录>
                        java -jar AnyToss.jar send <接收端IPv4> <临时指纹> <文件路径>
                        本机模拟可用 127.0.0.1，局域网请选择实际网卡地址""");
                System.out.println("本机私网地址 " + Lan.interfaces());
                return args.length == 0 ? 0 : 1;
            }
            System.out.println(result.message());
            if (result.file() != null) System.out.println(result.file());
            System.out.println("SHA-256 " + result.offer().sha256());
            return switch (result.state()) {
                case SAVED, DELIVERED -> 0;
                case REFUSED -> 2;
                case UNCONFIRMED, SAVED_ACK_FAILED -> 3;
            };
        }
    }
}
