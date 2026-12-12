package dev.automodsync.transfer;

import dev.automodsync.Protocol.Artifact;
import dev.automodsync.catalog.Catalog;
import dev.automodsync.catalog.Catalog.Change;
import dev.automodsync.catalog.Catalog.Local;
import dev.automodsync.catalog.Catalog.Plan;
import dev.automodsync.transfer.Transaction.Entry;
import dev.automodsync.transfer.Transaction.Store;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** One user-approved plan. Call run on an I/O thread. Retry with a new job and the same plan. */
public final class SyncJob {
    public enum Result { INSTALLED, DEFERRED }

    private final Path gameDir;
    private final URI baseUrl;
    private final Plan plan;
    private final int parallelism, retries;
    private final long limit, total;
    private final boolean allowDeferred;
    private boolean archive;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicLong completed = new AtomicLong();
    private final Map<String, AtomicLong> progress = new HashMap<>();
    private final Object gate = new Object();
    private volatile boolean paused, cancelled, committing;
    private long nextPermit;
    private final long[] bytes = new long[4], seconds = new long[4];

    public SyncJob(Path gameDir, URI baseUrl, Plan plan, int parallelism,
                   long bytesPerSecond, int retries, boolean allowDeferred) {
        this.gameDir = Objects.requireNonNull(gameDir);
        this.baseUrl = Objects.requireNonNull(baseUrl);
        this.plan = Objects.requireNonNull(plan);
        this.parallelism = Math.clamp(parallelism, 1, 32);
        this.limit = Math.max(0, bytesPerSecond);
        this.retries = Math.clamp(retries, 0, 10);
        this.allowDeferred = allowDeferred;
        long size = 0;
        for (Change change : plan.changes()) {
            progress.put(change.target().sha256(), new AtomicLong());
            size = Math.addExact(size, change.target().size());
        }
        this.total = size;
    }

    public SyncJob archiveBackups(boolean enabled) {
        if (started.get()) throw new IllegalStateException("Job already started");
        archive = enabled;
        return this;
    }

    public static boolean recover(Path gameDir) throws IOException {
        try (Store store = new Store(gameDir)) { return Transaction.recover(store); }
    }

    public static void rollback(Path gameDir) throws IOException {
        try {
            rollback(gameDir, false);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Rollback interrupted");
        }
    }

    public static Result rollback(Path gameDir, boolean allowDeferred) throws IOException, InterruptedException {
        try (Store store = new Store(gameDir)) {
            return Transaction.rollback(store, allowDeferred) ? Result.DEFERRED : Result.INSTALLED;
        }
    }

    public long total() { return total; }
    public long completed() { return completed.get(); }
    public long completed(String sha256) {
        AtomicLong value = progress.get(sha256);
        return value == null ? 0 : value.get();
    }
    public boolean committing() { return committing; }
    public boolean paused() { return paused; }
    public void pause() {
        synchronized (gate) { if (!cancelled && !committing) paused = true; }
    }
    public void resume() {
        synchronized (gate) { paused = false; gate.notifyAll(); }
    }
    public boolean cancel() {
        synchronized (gate) {
            if (committing) return false;
            cancelled = true;
            paused = false;
            gate.notifyAll();
            return true;
        }
    }

    private static long second() { return Math.floorDiv(System.nanoTime(), 1_000_000_000L); }

    public long speed() {
        if (paused || cancelled || committing) return 0;
        synchronized (bytes) {
            long now = second(), sum = 0, elapsed = 1;
            for (int i = 0; i < seconds.length; i++) {
                long age = now - seconds[i];
                if (age >= 0 && age < seconds.length && bytes[i] > 0) {
                    sum += bytes[i];
                    elapsed = Math.max(elapsed, age + 1);
                }
            }
            return sum / elapsed;
        }
    }

    private void received(int n) {
        synchronized (bytes) {
            long now = second();
            int index = Math.floorMod(now, bytes.length);
            if (seconds[index] != now) {
                seconds[index] = now;
                bytes[index] = 0;
            }
            bytes[index] += n;
        }
    }

    private void setProgress(String hash, long n) {
        completed.addAndGet(n - progress.get(hash).getAndSet(n));
    }

    private void check() throws InterruptedException {
        synchronized (gate) {
            while (paused && !cancelled) gate.wait();
            if (cancelled || Thread.interrupted()) throw new InterruptedException("Sync cancelled");
        }
    }

    /** One aggregate rate for the pool, including retries. Waits yield the UI control lock. */
    private void throttle(int n) throws InterruptedException {
        synchronized (gate) {
            check();
            if (limit == 0) return;
            long now = System.nanoTime();
            if (nextPermit - now < 0 || nextPermit == 0) nextPermit = now;
            long due = nextPermit += n * 1_000_000_000L / limit;
            while (due - (now = System.nanoTime()) > 0) {
                TimeUnit.NANOSECONDS.timedWait(gate, due - now);
                check();
            }
        }
    }

    public Result run() throws IOException, InterruptedException {
        if (!started.compareAndSet(false, true)) throw new IllegalStateException("Job already started");
        check();
        if (!plan.conflicts().isEmpty()) throw new IOException("Cannot install a conflicting plan");
        if (!("https".equalsIgnoreCase(baseUrl.getScheme()) || "http".equalsIgnoreCase(baseUrl.getScheme()))
                || baseUrl.getHost() == null || baseUrl.getUserInfo() != null || baseUrl.getQuery() != null
                || baseUrl.getFragment() != null || !baseUrl.getPath().endsWith("/")) {
            throw new IOException("Invalid file service URL");
        }
        if (plan.changes().isEmpty()) return Result.INSTALLED;
        try (Store store = new Store(gameDir)) {
            if (Transaction.recover(store)) throw new IOException("Recovered interrupted sync. Restart before joining.");
            Transaction.Journal journal = planFiles(store);
            downloadAll(store);
            synchronized (gate) {
                check();
                committing = true;
            }
            Path tx = Transaction.prepare(store, journal, archive);
            try {
                Transaction.install(store, tx);
                return Result.INSTALLED;
            } catch (FileSystemException locked) {
                if (!allowDeferred || !Transaction.isWindows() || journal.previous().isEmpty()
                        || locked instanceof FileAlreadyExistsException || locked instanceof NoSuchFileException
                        || locked.getFile() == null || !Path.of(locked.getFile()).startsWith(store.mods)) throw locked;
                // Any partially applied transaction has already been restored before reaching here.
                try {
                    Transaction.defer(store, Transaction.prepare(store, journal, archive), false);
                    return Result.DEFERRED;
                } catch (IOException failure) {
                    failure.addSuppressed(locked);
                    throw failure;
                }
            }
        }
    }

    private Transaction.Journal planFiles(Store store) throws IOException {
        Map<String, Entry> previous = new LinkedHashMap<>();
        List<Entry> incoming = new ArrayList<>();
        Set<String> ids = new HashSet<>(), names = new HashSet<>();
        if (progress.size() != plan.changes().size()) throw new IOException("Duplicate artifact hash");
        for (Change change : plan.changes()) {
            Artifact target = change.target();
            if (!target.sha256().matches("[0-9a-f]{64}") || target.size() <= 0 || target.size() > (4L << 30)
                    || target.mods().isEmpty() || target.provides().keySet().stream().anyMatch(Catalog::reserved)) {
                throw new IOException("Invalid target artifact");
            }
            for (String id : target.mods().keySet()) {
                if (!id.matches("[a-z][a-z0-9_]{1,63}") || Catalog.reserved(id) || !ids.add(id)) {
                    throw new IOException("Reserved, invalid or duplicate mod ID: " + id);
                }
            }
            String stem = "ams-" + target.mods().keySet().stream().sorted().findFirst().orElseThrow()
                    + "-" + target.sha256().substring(0, 16);
            String name = stem + ".jar";
            for (int i = 1; Transaction.exists(store.mods.resolve(name)) || names.contains(name); i++) {
                if (i > 1000) throw new IOException("Too many conflicting mod file names");
                name = stem + "-" + i + ".jar";
            }
            names.add(name);
            incoming.add(new Entry(name, target.sha256()));
            for (Local old : change.previous()) {
                Path path = old.path().toAbsolutePath().normalize();
                if (!path.getParent().toRealPath().equals(store.mods) || !Files.isRegularFile(path, NOFOLLOW_LINKS)
                        || !target.mods().keySet().containsAll(old.artifact().mods().keySet())
                        || old.artifact().mods().keySet().stream().anyMatch(Catalog::reserved)
                        || old.artifact().provides().keySet().stream().anyMatch(Catalog::reserved)) {
                    throw new IOException("Unsafe replacement: " + path);
                }
                String oldName = path.getFileName().toString();
                Entry entry = new Entry(oldName, old.artifact().sha256());
                entry.check();
                previous.put(oldName, entry);
            }
        }
        return new Transaction.Journal(List.copyOf(previous.values()), incoming);
    }

    private void downloadAll(Store store) throws InterruptedException, IOException {
        try (ExecutorService pool = Executors.newFixedThreadPool(Math.min(parallelism, plan.changes().size()),
                Thread.ofPlatform().daemon().name("AutoModSync-download-", 0).factory())) {
            try {
                CompletionService<Void> done = new ExecutorCompletionService<>(pool);
                for (Change change : plan.changes()) {
                    done.submit(() -> { download(store, change.target()); return null; });
                }
                for (int i = 0; i < plan.changes().size(); i++) done.take().get();
            } catch (ExecutionException failure) {
                Throwable cause = failure.getCause();
                if (cause instanceof InterruptedException interrupt) throw interrupt;
                if (cause instanceof IOException io) throw io;
                throw new IOException("Download worker failed", cause);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private void download(Store store, Artifact target) throws InterruptedException, IOException {
        String hash = target.sha256();
        Path part = store.part(hash);
        for (int attempt = 0; ; attempt++) {
            check();
            try {
                long have = Transaction.exists(part) ? Transaction.length(part) : 0;
                if (have > target.size()) {
                    Files.delete(part);
                    have = 0;
                }
                setProgress(hash, have);
                if (have < target.size()) fetch(part, target, have);
                check();
                if (Transaction.length(part) != target.size() || !Transaction.sha256(part).equals(hash)) {
                    Files.delete(part);
                    setProgress(hash, 0);
                    throw new IOException("SHA-256 mismatch");
                }
                break;
            } catch (IOException failure) {
                check();
                if (attempt >= retries) throw new IOException(target.mods().keySet() + ": " + failure.getMessage(), failure);
                synchronized (gate) {
                    check();
                    gate.wait(Math.min(5000L, 250L << attempt));
                }
            }
        }
        check();
        Artifact actual = Catalog.inspect(part).artifact();
        if (!actual.mods().equals(target.mods()) || !actual.dependencies().equals(target.dependencies())
                || !actual.provides().equals(target.provides()) || !actual.sha256().equals(hash)
                || actual.size() != target.size()) {
            throw new IOException("JAR metadata disagrees with manifest: " + target.mods().keySet());
        }
        setProgress(hash, target.size());
    }

    private void fetch(Path part, Artifact target, long offset) throws IOException, InterruptedException {
        HttpURLConnection http = (HttpURLConnection) baseUrl.resolve(target.sha256()).toURL().openConnection();
        http.setConnectTimeout(10000);
        http.setReadTimeout(15000);
        http.setUseCaches(false);
        http.setInstanceFollowRedirects(false);
        http.setRequestProperty("Accept-Encoding", "identity");
        if (offset > 0) http.setRequestProperty("Range", "bytes=" + offset + "-");
        try {
            int status = http.getResponseCode();
            if (status == 200) {
                offset = 0; // Some external mirrors do not implement Range.
            } else if (status == 206) {
                String expected = "bytes " + offset + "-" + (target.size() - 1) + "/" + target.size();
                if (!expected.equalsIgnoreCase(http.getHeaderField("Content-Range"))) {
                    throw new IOException("Invalid Content-Range");
                }
            } else {
                if (status == 416 && offset > 0) Files.delete(part);
                throw new IOException("HTTP " + status);
            }
            if (http.getContentLengthLong() >= 0 && http.getContentLengthLong() != target.size() - offset) {
                throw new IOException("Wrong download size");
            }
            if (http.getContentEncoding() != null && !"identity".equalsIgnoreCase(http.getContentEncoding())) {
                throw new IOException("Encoded JAR response");
            }
            try (InputStream stream = http.getInputStream()) {
                receive(stream, part, target, offset);
            }
        } finally {
            http.disconnect();
        }
    }

    private void receive(InputStream stream, Path part, Artifact target, long offset)
            throws IOException, InterruptedException {
        // Never append to a pre-existing hard link. Publish only a fresh, privately created file.
        Path temp = part.resolveSibling(UUID.randomUUID() + ".download");
        long position = offset;
        setProgress(target.sha256(), offset);
        int block = limit == 0 ? 65536 : Math.clamp(limit / 5, 1, 65536);
        byte[] buffer = new byte[block];
        OutputStream fresh = Files.newOutputStream(temp, CREATE_NEW, WRITE, NOFOLLOW_LINKS);
        try (OutputStream out = new BufferedOutputStream(fresh)) {
            if (offset > 0) {
                try (InputStream prefix = Files.newInputStream(part, READ, NOFOLLOW_LINKS)) {
                    if (prefix.transferTo(out) != offset) throw new IOException("Partial download changed");
                }
            }
            while (position < target.size()) {
                check();
                int n = stream.read(buffer, 0, (int) Math.min(block, target.size() - position));
                if (n < 0) throw new EOFException("Download interrupted at byte " + position);
                throttle(n);
                out.write(buffer, 0, n);
                position += n;
                received(n);
                setProgress(target.sha256(), position);
            }
        } finally {
            if (position > offset && Transaction.length(temp) == position) {
                try {
                    Files.move(temp, part, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temp, part, StandardCopyOption.REPLACE_EXISTING);
                }
            } else {
                Files.deleteIfExists(temp);
            }
        }
    }
}
