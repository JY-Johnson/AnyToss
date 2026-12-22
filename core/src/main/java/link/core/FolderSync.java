package link.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;

/** Low-overhead WatchService monitor for automatic folder sync. Skips hidden/temp/symlink files and echo hashes. */
public final class FolderSync implements Closeable {
    private final Path directory;
    private final WatchService watcher;
    private final Set<String> ignoredHashes = ConcurrentHashMap.newKeySet();
    private final Map<String, String> lastHashes = new ConcurrentHashMap<>();
    private final ExecutorService loop = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AnyToss-FolderSync");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean stopped;

    public FolderSync(Path directory, BiConsumer<Path, String> onChange) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("同步目录无效");
        this.directory = directory.toRealPath(LinkOption.NOFOLLOW_LINKS);
        this.watcher = FileSystems.getDefault().newWatchService();
        this.directory.register(watcher, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY);
        // Seed existing hashes so initial state does not immediately re-broadcast.
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(this.directory)) {
            for (Path p : stream) {
                if (eligible(p)) {
                    try {
                        String hash = Transfer.inspect(p.getFileName().toString(),
                                () -> Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS)).sha256();
                        lastHashes.put(p.getFileName().toString(), hash);
                    } catch (IOException ignored) {}
                }
            }
        }
        loop.submit(() -> {
            while (!stopped) {
                WatchKey key;
                try {
                    key = watcher.take();
                } catch (InterruptedException | ClosedWatchServiceException e) {
                    return;
                }
                Set<String> touched = new LinkedHashSet<>();
                for (WatchEvent<?> ev : key.pollEvents()) {
                    if (ev.context() instanceof Path rel) touched.add(rel.getFileName().toString());
                }
                if (!key.reset()) return;
                if (touched.isEmpty()) continue;
                try { Thread.sleep(450); } catch (InterruptedException e) { return; }
                for (String name : touched) {
                    if (stopped) return;
                    Path file = this.directory.resolve(name);
                    if (!eligible(file)) continue;
                    try {
                        String hash = Transfer.inspect(name, () -> Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)).sha256();
                        if (ignoredHashes.remove(hash)) {
                            lastHashes.put(name, hash);
                            continue;
                        }
                        if (!hash.equals(lastHashes.put(name, hash))) {
                            onChange.accept(file, hash);
                        }
                    } catch (IOException ignored) {}
                }
            }
        });
    }

    public void markReceived(String sha256) {
        if (sha256 != null && !sha256.isEmpty()) ignoredHashes.add(sha256);
    }

    private static boolean eligible(Path file) {
        String name = file.getFileName().toString();
        if (name.startsWith(".") || name.endsWith(".tmp") || name.endsWith(".part")) return false;
        try {
            return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    && Files.size(file) <= Transfer.MAX_BYTES;
        } catch (IOException e) {
            return false;
        }
    }

    @Override public void close() {
        stopped = true;
        try { watcher.close(); } catch (IOException ignored) {}
        loop.shutdownNow();
    }
}
