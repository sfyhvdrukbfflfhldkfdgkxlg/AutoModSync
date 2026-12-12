package dev.automodsync.transfer;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.automodsync.Protocol.Artifact;
import dev.automodsync.catalog.Catalog;
import dev.automodsync.transfer.Transaction.Entry;
import dev.automodsync.transfer.Transaction.Journal;
import dev.automodsync.transfer.Transaction.Store;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.net.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import java.util.zip.*;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(40)
class SyncJobTest {
    @TempDir Path game;
    private Path mods;
    private HttpServer server;
    private URI base;
    private final ExecutorService httpPool = Executors.newCachedThreadPool();
    private final Map<String,byte[]> contents = new ConcurrentHashMap<>();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicReference<String> range = new AtomicReference<>();
    private volatile Behavior behavior = exchange -> false;

    @FunctionalInterface interface Behavior {
        boolean handle(HttpExchange exchange) throws IOException;
    }

    @BeforeEach void init() throws IOException {
        mods = Files.createDirectory(game.resolve("mods"));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.setExecutor(httpPool);
        server.createContext("/files/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                if (behavior.handle(exchange)) return;
                byte[] data = contents.get(exchange.getRequestURI().getPath().substring("/files/".length()));
                String header = exchange.getRequestHeaders().getFirst("Range");
                int offset = 0;
                if (header != null) {
                    range.set(header);
                    offset = Integer.parseInt(header.substring(6, header.length() - 1));
                    exchange.getResponseHeaders().set("Content-Range", "bytes " + offset + "-"
                            + (data.length - 1) + "/" + data.length);
                }
                exchange.sendResponseHeaders(offset == 0 ? 200 : 206, data.length - offset);
                exchange.getResponseBody().write(data, offset, data.length - offset);
            }
        });
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/files/");
    }

    @AfterEach void stopServer() {
        if (server != null) server.stop(0);
        httpPool.shutdownNow();
    }

    private Path jar(Path path, String id, int version, int size) throws IOException {
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(path))) {
            out.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
            out.write(("[[mods]]\nmodId=\"" + id + "\"\nversion=\"" + version + "\"\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("data.bin"));
            byte[] bytes = new byte[size];
            new Random(version).nextBytes(bytes);
            out.write(bytes);
            out.closeEntry();
        }
        return path;
    }

    private Artifact publish(String id, int size) throws IOException {
        Path path = jar(game.resolve(id + ".jar"), id, 2, size);
        Artifact target = Catalog.inspect(path).artifact();
        contents.put(target.sha256(), Files.readAllBytes(path));
        return target;
    }

    private SyncJob job(int retries, long limit, Artifact... targets) throws IOException {
        var plan = Catalog.plan(Catalog.scan(mods), List.of(targets), Set.of());
        assertTrue(plan.conflicts().isEmpty(), plan.conflicts().toString());
        return new SyncJob(game, base, plan, 3, limit, retries, false);
    }

    private Path part(Artifact target) throws IOException {
        return Files.createDirectories(game.resolve("automodsync/downloads")).resolve(target.sha256() + ".part");
    }

    private Path transaction() throws IOException {
        try (var list = Files.list(game.resolve("automodsync/backups"))) {
            return list.filter(Files::isDirectory).findFirst().orElseThrow();
        }
    }

    private static void await(BooleanSupplier done) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!done.getAsBoolean() && System.nanoTime() < end) Thread.sleep(20);
        assertTrue(done.getAsBoolean(), "Timed out");
    }

    @Test void parallelRetryResumeArchiveRollbackAndCache() throws Exception {
        Path old = jar(mods.resolve("original.jar"), "sample", 1, 120);
        byte[] before = Files.readAllBytes(old);
        Artifact update = publish("sample", 9000), extra = publish("library", 7000);
        Path collision = jar(mods.resolve("ams-sample-" + update.sha256().substring(0,16) + ".jar"), "mine", 7, 2);
        byte[] mine = Files.readAllBytes(collision);
        Files.write(part(extra), Arrays.copyOf(contents.get(extra.sha256()), 156));
        CountDownLatch simultaneous = new CountDownLatch(2);
        AtomicBoolean parallel = new AtomicBoolean(), retry = new AtomicBoolean(true);
        behavior = exchange -> {
            simultaneous.countDown();
            try {
                if (simultaneous.await(3, TimeUnit.SECONDS)) parallel.set(true);
            } catch (InterruptedException e) {
                throw new InterruptedIOException();
            }
            if (exchange.getRequestURI().getPath().endsWith(update.sha256()) && retry.getAndSet(false)) {
                exchange.sendResponseHeaders(503, -1);
                return true;
            }
            return false;
        };
        SyncJob job = job(1, 0, update, extra).archiveBackups(true);
        assertEquals(SyncJob.Result.INSTALLED, job.run());
        assertTrue(parallel.get());
        assertEquals("bytes=156-", range.get());
        assertEquals(3, requests.get());
        assertEquals(update.size() + extra.size(), job.completed());
        assertEquals(extra.size(), job.completed(extra.sha256()));
        assertEquals(job.total(), job.completed());
        assertFalse(job.cancel());
        assertFalse(Files.exists(old));
        assertArrayEquals(before, Files.readAllBytes(transaction().resolve("original/original.jar")));
        try (ZipFile archive = new ZipFile(transaction().resolve("original.zip").toFile())) {
            assertArrayEquals(before, archive.getInputStream(archive.getEntry("original.jar")).readAllBytes());
        }
        assertArrayEquals(mine, Files.readAllBytes(collision));
        assertEquals(3, Catalog.scan(mods).files().size());
        assertTrue(Catalog.plan(Catalog.scan(mods), List.of(update, extra), Set.of()).changes().isEmpty());
        SyncJob.rollback(game);
        assertArrayEquals(before, Files.readAllBytes(old));
        assertArrayEquals(mine, Files.readAllBytes(collision));
        assertEquals(2, Catalog.scan(mods).files().size());
        assertEquals(SyncJob.Result.INSTALLED, job(0, 0, update, extra).run());
        assertEquals(3, requests.get(), "Complete and verified cache should avoid HTTP");
    }

    @Test void hashFailureAndManifestMetadataMismatchPreserveEverything() throws Exception {
        Path old = jar(mods.resolve("old.jar"), "sample", 1, 4);
        byte[] before = Files.readAllBytes(old);
        Artifact target = publish("sample", 2048);
        byte[] data = contents.get(target.sha256());
        data[10] ^= 1;
        assertTrue(assertThrows(IOException.class, () -> job(0,0,target).run()).getMessage().contains("SHA-256"));
        assertFalse(Files.exists(part(target)));
        data[10] ^= 1;
        Artifact spoofed = new Artifact(Map.of("sample", "99"), List.of(), target.size(), target.sha256(), false);
        assertTrue(assertThrows(IOException.class, () -> job(0,0,spoofed).run()).getMessage().contains("metadata"));
        assertArrayEquals(before, Files.readAllBytes(old));
        assertEquals(1, Catalog.scan(mods).files().size());
    }

    @Test void pauseContinueCancelAndRetryFromSavedOffset() throws Exception {
        Artifact target = publish("large", 1024 * 1024);
        SyncJob job = job(0, 512 * 1024, target);
        try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
            Future<SyncJob.Result> future = worker.submit(job::run);
            await(() -> job.completed() > 0 && job.speed() > 0);
            job.pause();
            Thread.sleep(120);
            long position = job.completed();
            Thread.sleep(300);
            assertEquals(position, job.completed());
            assertEquals(0, job.speed());
            job.resume();
            await(() -> job.completed() > position);
            assertTrue(job.cancel());
            ExecutionException cancelled = assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, cancelled.getCause());
        }
        long stored = Files.size(part(target));
        assertTrue(stored > 0 && stored < target.size());
        assertTrue(Catalog.scan(mods).files().isEmpty());
        assertEquals(SyncJob.Result.INSTALLED, job(0, 0, target).run());
        assertEquals("bytes=" + stored + "-", range.get());
    }

    @Test void rejectsMalformedRangeAndNeverFollowsRedirect() throws Exception {
        Artifact target = publish("sample", 4096);
        byte[] prefix = Arrays.copyOf(contents.get(target.sha256()), 62);
        Files.write(part(target), prefix);
        behavior = exchange -> {
            exchange.getResponseHeaders().set("Content-Range", "bytes 0-1/2");
            exchange.sendResponseHeaders(206, -1);
            return true;
        };
        assertThrows(IOException.class, () -> job(0,0,target).run());
        assertArrayEquals(prefix, Files.readAllBytes(part(target)));
        behavior = exchange -> {
            exchange.getResponseHeaders().set("Location", base + target.sha256());
            exchange.sendResponseHeaders(302, -1);
            return true;
        };
        assertThrows(IOException.class, () -> job(0,0,target).run());
        assertEquals(2, requests.get());
        assertTrue(Catalog.scan(mods).files().isEmpty());
    }

    @Test void staleLocalHashAndPathEscapeAreRejected() throws Exception {
        Artifact target = publish("sample", 2048);
        Path old = jar(mods.resolve("old.jar"), "sample", 1, 4);
        SyncJob job = job(0,0,target);
        Files.writeString(old, "changed after consent");
        assertThrows(IOException.class, job::run);
        assertEquals("changed after consent", Files.readString(old));
        Path outside = jar(game.resolve("outside.jar"), "sample", 1, 2);
        var change = new Catalog.Change(target, List.of(Catalog.inspect(outside)), "upgrade");
        var bad = new Catalog.Plan(List.of(change), List.of(), List.of());
        assertThrows(IOException.class, () -> new SyncJob(game,base,bad,1,0,0,false).run());
        assertTrue(Files.exists(outside));
        assertThrows(IOException.class, () -> new Entry("../outside.jar", target.sha256()).check());
    }

    @Test void hardLinkedPartialNeverMutatesOutsideFile() throws Exception {
        Artifact target = publish("sample", 4096);
        byte[] prefix = Arrays.copyOf(contents.get(target.sha256()), 18);
        Path victim = Files.write(game.resolve("outside"), prefix);
        try {
            Files.createLink(part(target), victim);
        } catch (UnsupportedOperationException | FileSystemException unsupported) {
            Assumptions.abort("Test filesystem has no hard links");
        }
        assertEquals(SyncJob.Result.INSTALLED, job(0,0,target).run());
        assertArrayEquals(prefix, Files.readAllBytes(victim));
    }

    @Test void recoversInterruptedMovesAndProtectsModifiedFiles() throws Exception {
        Artifact target = publish("sample", 4096);
        Path old = jar(mods.resolve("old.jar"), "sample", 1, 4);
        byte[] before = Files.readAllBytes(old);
        Files.write(part(target), contents.get(target.sha256()));
        Path tx;
        try (Store store = new Store(game)) {
            assertThrows(IOException.class, () -> SyncJob.recover(game));
            tx = Transaction.prepare(store, new Journal(List.of(new Entry("old.jar", Transaction.sha256(old))),
                    List.of(new Entry("new.jar", target.sha256()))), false);
            Files.createFile(tx.resolve("queued"));
            Files.createFile(tx.resolve("installing"));
            Files.move(old, tx.resolve("original/old.jar"));
            Files.move(tx.resolve("staged/new.jar"), mods.resolve("new.jar"));
        }
        assertTrue(SyncJob.recover(game));
        assertFalse(SyncJob.recover(game));
        assertArrayEquals(before, Files.readAllBytes(old));
        assertTrue(Files.exists(tx.resolve("reverted")));
        assertFalse(Files.exists(mods.resolve("new.jar")));
        job(0,0,target).run();
        Path installed = Catalog.scan(mods).files().getFirst().path();
        Files.writeString(installed, "edited");
        assertThrows(IOException.class, () -> SyncJob.rollback(game));
        assertEquals("edited", Files.readString(installed));
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void lockOnSecondReplacementRestoresFirstWithoutPublishing() throws Exception {
        Artifact target = publish("sample", 4096);
        Path first = jar(mods.resolve("first.jar"), "sample", 1, 4);
        Path second = jar(mods.resolve("second.jar"), "sample", 1, 5);
        byte[] before = Files.readAllBytes(first), other = Files.readAllBytes(second);
        Files.write(part(target), contents.get(target.sha256()));
        OpenOption denyDelete = (OpenOption) Class.forName("com.sun.nio.file.ExtendedOpenOption")
                .getField("NOSHARE_DELETE").get(null);
        try (Store store = new Store(game)) {
            Path tx = Transaction.prepare(store, new Journal(List.of(
                    new Entry("first.jar", Transaction.sha256(first)),
                    new Entry("second.jar", Transaction.sha256(second))),
                    List.of(new Entry("new.jar", target.sha256()))), false);
            try (FileChannel held = FileChannel.open(second, StandardOpenOption.READ, denyDelete)) {
                assertTrue(held.isOpen());
                assertThrows(FileSystemException.class, () -> Transaction.install(store, tx));
                assertTrue(Files.exists(tx.resolve("reverted")));
                assertArrayEquals(before, Files.readAllBytes(first));
                assertArrayEquals(other, Files.readAllBytes(second));
                assertFalse(Files.exists(mods.resolve("new.jar")));
            }
        }
    }

    /** Tiny stand-in for the exiting game process. No game or Gradle classes in its VM. */
    public static class ExitingGame {
        public static void main(String[] args) throws Exception {
            try (Store store = new Store(Path.of(args[0]))) {
                if (args.length > 1) {
                    Transaction.defer(store, store.backups.resolve(args[1]), true);
                    if (!Files.exists(store.mods.resolve("new.jar"))) throw new AssertionError("Premature restore");
                    return;
                }
                Path old = Files.writeString(store.mods.resolve("old.jar"), "old data");
                Path input = Files.writeString(store.root.resolve("input"), "new data");
                String hash = Transaction.sha256(input);
                Files.move(input, store.part(hash));
                Path tx = Transaction.prepare(store, new Journal(
                        List.of(new Entry("old.jar", Transaction.sha256(old))),
                        List.of(new Entry("new.jar", hash))), false);
                Transaction.defer(store, tx, false);
                if (!Files.exists(old) || Files.exists(store.mods.resolve("new.jar"))) {
                    throw new AssertionError("Helper ran before parent exit");
                }
            }
        }
    }

    private void launchExitingGame(boolean restore) throws Exception {
        String exe = Path.of(System.getProperty("java.home"), "bin",
                Transaction.isWindows() ? "java.exe" : "java").toString();
        String cp = Path.of(ExitingGame.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + File.pathSeparator + Path.of(Transaction.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        ProcessBuilder builder = new ProcessBuilder(exe, "-cp", cp, ExitingGame.class.getName(), game.toString());
        if (restore) builder.command().add(transaction().getFileName().toString());
        Process process = builder.redirectErrorStream(true).start();
        assertTrue(process.waitFor(16, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
        Path tx = transaction();
        Path queue = restore ? tx.resolve("restore") : tx;
        long pid = Long.parseLong(Files.readString(queue.resolve("ready")));
        await(() -> Files.exists(tx.resolve(restore ? "reverted" : "installed")));
        await(() -> ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isEmpty());
        // Windows releases mapped helper JARs a little after the process disappears.
        await(() -> {
            try {
                Files.deleteIfExists(queue.resolve("installer.jar"));
                return true;
            } catch (FileSystemException stillClosing) {
                return false;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    @Test void isolatedInstallerWaitsForParentAndCommitsOnlyTheJournal() throws Exception {
        launchExitingGame(false);
        Path tx = transaction();
        assertTrue(Files.exists(tx.resolve("installed")));
        assertTrue(Files.readString(tx.resolve("files.tsv")).contains("old.jar"));
        assertFalse(Files.exists(mods.resolve("old.jar")));
        assertEquals("old data", Files.readString(tx.resolve("original/old.jar")));
        assertEquals("new data", Files.readString(mods.resolve("new.jar")));
        launchExitingGame(true);
        assertEquals("old data", Files.readString(mods.resolve("old.jar")));
        assertEquals("new data", Files.readString(tx.resolve("staged/new.jar")));
        assertFalse(Files.exists(mods.resolve("new.jar")));
        assertThrows(IOException.class, () -> SyncJob.rollback(game, true));
    }
}
