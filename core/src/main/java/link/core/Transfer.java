package link.core;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.function.Consumer;

/** Each file is offered, approved, verified and acknowledged independently. */
public final class Transfer {
    private Transfer() {}

    public static final long MAX_BYTES = 2L * 1024 * 1024 * 1024;
    static final int MAGIC = 0x444c0001, END = 0x454e4421;
    static final int REFUSE = 0, ACCEPT = 1, STORED = 2, FAILED = 3;
    private static final int BUFFER = 64 * 1024;

    public interface Source { InputStream open() throws IOException; }
    public interface Approval { boolean allow(Offer offer) throws IOException; }
    public interface Observer extends Consumer<String> {
        default void sender(String host,String fingerprint,String name) {}
        default boolean confirmPair(String host,String fingerprint,String name) throws IOException {return false;}
        default void paired(String host,String fingerprint,String name) throws IOException {}
        default void verified(String fingerprint) {}
        default void progress(long bytes, long size, long bytesPerSecond) {}
        default void item(String name, int index, int count) {}
        default void result(Result result) {}
    }
    public record Item(String name, Source source) {}
    public static final int MAX_ITEMS = 100;
    static final int BATCH = 0x444c0002;
    public record Offer(String id, String name, long size, String sha256) {}
    public enum State { DELIVERED, REFUSED, UNCONFIRMED, SAVED, SAVED_ACK_FAILED }
    public record Result(State state, Offer offer, Path file) {
        public String message() {
            return switch (state) {
                case REFUSED -> "已拒绝，未传输正文";
                case UNCONFIRMED -> "待核验，未获有效回执。请先检查对端收件箱";
                case DELIVERED -> "已送达，接收端已校验并保存";
                case SAVED -> "已保存，已发出回执";
                case SAVED_ACK_FAILED -> "已保存，回执发送失败";
            };
        }
    }

    static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte b : bytes) result.append(Integer.toHexString(256 + (b & 255)), 1, 3);
        return result.toString();
    }

    static void checkName(String name) throws IOException {
        if (name.isEmpty() || !StandardCharsets.UTF_8.newEncoder().canEncode(name)
                || name.getBytes(StandardCharsets.UTF_8).length > 200
                || name.startsWith(".") || name.endsWith(".") || !name.equals(name.trim())
                || name.matches("(?s).*[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}/\\\\:*?\"<>|].*")
                || name.matches("(?i)(con|prn|aux|nul|com[0-9¹²³]|lpt[0-9¹²³]) *(\\..*)?"))
            throw new IOException("文件名不适合跨设备保存，请重命名");
    }

    static Offer inspect(String name, Source source) throws IOException {
        checkName(name);
        return measure(UUID.randomUUID().toString(), name, source);
    }

    private static Offer measure(String id, String name, Source source) throws IOException {
        MessageDigest sha = digest();
        long size = 0;
        byte[] buf = new byte[BUFFER];
        try (InputStream in = source.open()) {
            for (int n; (n = in.read(buf)) != -1; ) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                size += n;
                if (size > MAX_BYTES) throw new IOException("单文件上限 2 GiB");
                sha.update(buf, 0, n);
            }
        }
        return new Offer(id, name, size, hex(sha.digest()));
    }

    static void writeOffer(DataOutputStream out, Offer offer) throws IOException {
        out.writeInt(MAGIC);
        out.writeUTF(offer.id());
        out.writeUTF(offer.name());
        out.writeLong(offer.size());
        out.writeUTF(offer.sha256());
        out.flush();
    }

    private static Offer readOffer(DataInputStream in) throws IOException {
        if (in.readInt() != MAGIC) throw new IOException("协议版本不匹配");
        Offer offer = new Offer(in.readUTF(), in.readUTF(), in.readLong(), in.readUTF());
        checkName(offer.name());
        if (!offer.id().matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                || offer.size() < 0 || offer.size() > MAX_BYTES || !offer.sha256().matches("[0-9a-f]{64}"))
            throw new IOException("文件信息无效");
        return offer;
    }

    private static void copy(InputStream in, OutputStream out, long left,long offset, Consumer<String> status) throws IOException {
        byte[] buf = new byte[BUFFER];
        long total = left, start = System.nanoTime(), last = start;
        while (left > 0) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            int n = in.read(buf, 0, (int) Math.min(left, buf.length));
            if (n < 0) throw new EOFException("传输中断或文件变短");
            out.write(buf, 0, n);
            left -= n;
            if (status instanceof Observer observer) {
                long now = System.nanoTime();
                if (left == 0 || now - last >= 150_000_000L) {
                    observer.progress(offset+total-left, offset+total, (long)((total-left)*1e9 / Math.max(1, now-start)));
                    last = now;
                }
            }
        }
    }

    static Result send(DataInputStream in, DataOutputStream out, Offer offer, Source source,
                       Consumer<String> status) throws IOException {
        return send(in,out,offer,source,status,false);
    }
    static Result send(DataInputStream in,DataOutputStream out,Offer offer,Source source,
                       Consumer<String> status,boolean modern) throws IOException {
        writeOffer(out, offer);
        status.accept("等待对方确认接收");
        int reply = in.readUnsignedByte();
        if (reply == REFUSE) return new Result(State.REFUSED, offer, null);
        if (reply != ACCEPT) throw new IOException("对端未能接收");
        long offset=modern?in.readLong():0;
        if(offset<0||offset>offer.size())throw new IOException("续传位置无效");
        InputStream opened=source.open();
        try {
            if(offset>0){
                status.accept("正在核对续传位置");
                String expected=in.readUTF();
                boolean match=prefix(opened,offset).equals(expected);
                if(!match){
                    opened.close();
                    opened=source.open();
                    offset=0;
                }
                out.writeBoolean(match);out.flush();
            }
            status.accept(offset==0?"对方已同意，正在发送":"继续发送 · 已跳过 "+offset+" 字节");
            InputStream data=opened;
            copy(data, out, offer.size()-offset, offset,status);
            if (data.read() != -1) throw new IOException("源文件变长，请重新选择");
        }finally{opened.close();}
        // Once END might have reached the peer, a disconnect cannot establish failure.
        try {
            out.writeInt(END);
            out.flush();
            status.accept("等待接收端校验和保存");
            reply = in.readUnsignedByte();
            if (reply == STORED && offer.id().equals(in.readUTF()) && offer.size() == in.readLong()
                    && offer.sha256().equals(in.readUTF()))
                return new Result(State.DELIVERED, offer, null);
        } catch (IOException lost) {
            return new Result(State.UNCONFIRMED, offer, null);
        }
        if (reply == FAILED) throw new IOException("接收端校验或保存失败");
        return new Result(State.UNCONFIRMED, offer, null);
    }

    private static Path commit(Path part, Path inbox, String name) throws IOException {
        int dot = name.lastIndexOf('.');
        String base = dot < 0 ? name : name.substring(0, dot);
        String ext = dot < 0 ? "" : name.substring(dot);
        for (int i = 0; i < 10000; i++) {
            Path target = inbox.resolve(i == 0 ? name : base + " (" + i + ")" + ext);
            try { return Files.move(part, target); }
            catch (FileAlreadyExistsException ignored) { /* preserve both files */ }
        }
        throw new IOException("同名文件过多");
    }

    static Result receive(DataInputStream in, DataOutputStream out, Path inbox, Approval approval,
                          Consumer<String> status) throws IOException {
        return receive(in,out,inbox,approval,status,null);
    }

    private static String prefix(InputStream in,long length) throws IOException {
        MessageDigest hash=digest();
        byte[] buf=new byte[BUFFER];
        while(length>0){
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            int n=in.read(buf,0,(int)Math.min(length,buf.length));
            if(n<0)throw new EOFException("源文件长度已变化");
            hash.update(buf,0,n);
            length-=n;
        }
        return hex(hash.digest());
    }

    static Result receive(DataInputStream in,DataOutputStream out,Path inbox,Approval approval,
                          Consumer<String> status,String sender) throws IOException {
        Offer offer = readOffer(in);
        if (!approval.allow(offer)) {
            out.writeByte(REFUSE);
            out.flush();
            return new Result(State.REFUSED, offer, null);
        }
        Path saved;
        try {
            Files.createDirectories(inbox);
            Path part=sender==null?null:Partials.prepare(inbox,sender,offer);
            long offset=part!=null&&Files.exists(part,LinkOption.NOFOLLOW_LINKS)?Files.size(part):0;
            if (inbox.toFile().getUsableSpace() < offer.size()-offset + 1024 * 1024)
                throw new IOException("收件箱空间不足");
            if(part==null)part=Files.createTempFile(inbox, ".anytoss-", ".part");
            boolean retain=sender!=null;
            try {
                out.writeByte(ACCEPT);
                if(sender!=null)out.writeLong(offset);
                if(offset>0){
                    status.accept("正在校验已有片段");
                    try(InputStream existing=Files.newInputStream(part,LinkOption.NOFOLLOW_LINKS)){
                        out.writeUTF(prefix(existing,offset));
                    }
                }
                out.flush();
                if(offset>0&&!in.readBoolean())offset=0;
                status.accept(offset==0?"正在接收":"继续接收 · 已保留 "+offset+" 字节");
                try (OutputStream file = Files.newOutputStream(part,StandardOpenOption.WRITE,StandardOpenOption.CREATE,
                        offset==0?StandardOpenOption.TRUNCATE_EXISTING:StandardOpenOption.APPEND,LinkOption.NOFOLLOW_LINKS)) {
                    copy(in, file, offer.size()-offset,offset,status);
                }
                retain=false;
                if (in.readInt() != END) throw new IOException("传输结束标记无效");
                status.accept("正在回读校验");
                Path completed=part;
                Offer actual = measure(offer.id(), offer.name(), () -> Files.newInputStream(completed,LinkOption.NOFOLLOW_LINKS));
                if (actual.size() != offer.size() || !actual.sha256().equals(offer.sha256()))
                    throw new IOException("文件校验失败");
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                saved = commit(part, inbox, offer.name());
            } finally {
                if(!retain||Files.isRegularFile(part,LinkOption.NOFOLLOW_LINKS)&&Files.size(part)==0)Files.deleteIfExists(part);
                if(sender!=null)Partials.removeEmpty(part.getParent());
            }
        } catch (IOException failure) {
            try { out.writeByte(FAILED); out.flush(); }
            catch (IOException ignored) { /* preserve the local cause */ }
            throw failure;
        }
        try {
            out.writeByte(STORED);
            out.writeUTF(offer.id());
            out.writeLong(offer.size());
            out.writeUTF(offer.sha256());
            out.flush();
            return new Result(State.SAVED, offer, saved);
        } catch (IOException lost) {
            return new Result(State.SAVED_ACK_FAILED, offer, saved);
        }
    }
}
