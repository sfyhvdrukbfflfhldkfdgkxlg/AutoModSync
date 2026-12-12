package dev.automodsync.transfer;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/**
 * Also runs as an isolated java.base-only helper when a launcher holds loaded JARs open.
 * A journal is immutable after staging. Intent markers precede moves and completion
 * markers follow them. Neither installation nor recovery ever replaces a path in mods.
 */
final class Transaction {
    private static final String JOURNAL = "transaction.bin";
    private static final int FORMAT = 0x414D5301;
    private static final String TX_NAME = "[0-9]{13}-[a-f0-9-]{36}";

    record Entry(String name, String hash) {
        void check() throws IOException {
            if (!name.toLowerCase(Locale.ROOT).endsWith(".jar") || name.length() > 255 ||
                    name.chars().anyMatch(c -> "/\\:<>\"|?*".indexOf(c) >= 0 || Character.isISOControl(c)
                            || c == 0x2028 || c == 0x2029 || Character.getType(c) == Character.FORMAT)
                    || !hash.matches("[0-9a-f]{64}")) {
                throw new IOException("Unsafe JAR path or digest");
            }
        }
    }
    record Journal(List<Entry> previous, List<Entry> incoming) {}

    static boolean exists(Path file) {
        return Files.exists(file, NOFOLLOW_LINKS);
    }

    static Path dir(Path parent, String name) throws IOException {
        Path path = parent.resolve(name);
        if (!exists(path)) {
            try {
                Files.createDirectory(path);
            } catch (FileAlreadyExistsException ignored) {
                // A second instance raced directory creation. Validate the actual object below.
            }
        }
        BasicFileAttributes attr = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!attr.isDirectory() || attr.isSymbolicLink() || attr.isOther()) {
            throw new IOException("Unsafe directory: " + path);
        }
        return path;
    }

    static long length(Path file) throws IOException {
        BasicFileAttributes attr = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!attr.isRegularFile() || attr.isOther() || attr.isSymbolicLink()) {
            throw new IOException("Unsafe file: " + file);
        }
        return attr.size();
    }

    static String sha256(Path file) throws IOException {
        length(file);
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
        try (InputStream in = Files.newInputStream(file, READ, NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[65536];
            for (int n; (n = in.read(buffer)) >= 0;) sha.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    private static void verify(Path file, Entry entry) throws IOException {
        if (!sha256(file).equals(entry.hash)) throw new IOException("Unexpected JAR content: " + entry.name);
    }

    private static void requireFree(Path file) throws IOException {
        if (!Files.notExists(file, NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(file.toString());
    }

    static final class Store implements AutoCloseable {
        final Path root, mods, cache, backups;
        private final FileChannel lockChannel;
        private final FileLock lock;

        Store(Path gameDir) throws IOException {
            root = gameDir.toRealPath();
            mods = dir(root, "mods");
            Path data = dir(root, "automodsync");
            cache = dir(data, "downloads");
            backups = dir(data, "backups");
            Path file = data.resolve("sync.lock");
            if (exists(file)) length(file);
            lockChannel = FileChannel.open(file, CREATE, WRITE, NOFOLLOW_LINKS);
            try {
                lock = lockChannel.tryLock();
                if (lock == null) throw new IOException("Another sync is active");
            } catch (OverlappingFileLockException | IOException failure) {
                lockChannel.close();
                throw new IOException("Another sync is active", failure);
            }
        }

        Path part(String hash) { return cache.resolve(hash + ".part"); }

        @Override public void close() throws IOException {
            try { lock.release(); } finally { lockChannel.close(); }
        }
    }

    private static void writeList(DataOutputStream out, List<Entry> list) throws IOException {
        if (list.size() > 65536) throw new IOException("Transaction too large");
        out.writeInt(list.size());
        for (Entry entry : list) {
            entry.check();
            out.writeUTF(entry.name);
            out.writeUTF(entry.hash);
        }
    }

    private static List<Entry> readList(DataInputStream in, Set<String> seen) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > 65536) throw new IOException("Invalid entry count");
        List<Entry> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Entry entry = new Entry(in.readUTF(), in.readUTF());
            entry.check();
            if (!seen.add(entry.name.toLowerCase(Locale.ROOT))) throw new IOException("Duplicate target");
            list.add(entry);
        }
        return list;
    }

    private static Journal read(Path tx) throws IOException {
        Path file = tx.resolve(JOURNAL);
        if (length(file) > 128L * 1024 * 1024) throw new IOException("Oversized transaction journal");
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file, NOFOLLOW_LINKS)))) {
            if (in.readInt() != FORMAT) throw new IOException("Unrecognised transaction");
            Set<String> names = new HashSet<>();
            Journal journal = new Journal(readList(in, names), readList(in, names));
            if (in.read() >= 0) throw new IOException("Trailing transaction bytes");
            return journal;
        }
    }

    static Path prepare(Store store, Journal plan, boolean archive) throws IOException {
        Path tx = Files.createDirectory(store.backups.resolve(System.currentTimeMillis() + "-" + UUID.randomUUID()));
        Path staged = dir(tx, "staged");
        dir(tx, "original");
        for (Entry entry : plan.previous) {
            entry.check();
            verify(store.mods.resolve(entry.name), entry);
        }
        for (Entry entry : plan.incoming) {
            entry.check();
            requireFree(store.mods.resolve(entry.name));
            Path source = store.part(entry.hash);
            length(source);
            try (InputStream in = Files.newInputStream(source, NOFOLLOW_LINKS)) {
                Files.copy(in, staged.resolve(entry.name));
            }
        }
        if (archive && !plan.previous.isEmpty()) {
            try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(
                    Files.newOutputStream(tx.resolve("original.zip"), CREATE_NEW, WRITE)))) {
                zip.setLevel(0);
                for (Entry entry : plan.previous) {
                    zip.putNextEntry(new ZipEntry(entry.name));
                    try (InputStream in = Files.newInputStream(store.mods.resolve(entry.name), NOFOLLOW_LINKS)) {
                        in.transferTo(zip);
                    }
                    zip.closeEntry();
                }
            }
        }
        Path file = tx.resolve(JOURNAL);
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file, CREATE_NEW, WRITE)))) {
            out.writeInt(FORMAT);
            writeList(out, plan.previous);
            writeList(out, plan.incoming);
        }
        try (FileChannel channel = FileChannel.open(file, WRITE, NOFOLLOW_LINKS)) {
            channel.force(true);
        }
        // Human-readable recovery instructions never feed back into the installer.
        try (BufferedWriter report = Files.newBufferedWriter(tx.resolve("files.tsv"), CREATE_NEW, WRITE)) {
            report.write("action\tsha256\tfilename\n");
            for (Entry e : plan.previous) report.write("backup\t" + e.hash + "\t" + e.name + "\n");
            for (Entry e : plan.incoming) report.write("install\t" + e.hash + "\t" + e.name + "\n");
        }
        return tx;
    }

    private static boolean marked(Path tx, String name) { return exists(tx.resolve(name)); }

    private static void mark(Path tx, String name) throws IOException { Files.createFile(tx.resolve(name)); }

    static void install(Store store, Path tx) throws IOException {
        Journal plan = read(tx);
        Path staged = dir(tx, "staged"), original = dir(tx, "original");
        if (marked(tx, "installing") || marked(tx, "reverted")) throw new IOException("Used transaction");
        for (Entry entry : plan.previous) {
            verify(store.mods.resolve(entry.name), entry);
            requireFree(original.resolve(entry.name));
        }
        for (Entry entry : plan.incoming) {
            verify(staged.resolve(entry.name), entry);
            requireFree(store.mods.resolve(entry.name));
        }
        mark(tx, "installing");
        try {
            for (Entry entry : plan.previous) {
                Files.move(store.mods.resolve(entry.name), original.resolve(entry.name));
            }
            for (Entry entry : plan.incoming) {
                Files.move(staged.resolve(entry.name), store.mods.resolve(entry.name));
            }
            mark(tx, "installed");
        } catch (IOException | RuntimeException failure) {
            try {
                undo(store, tx);
            } catch (IOException | RuntimeException recovery) {
                IOException interrupted = new IOException("Recovery required. Backups: " + tx, failure);
                interrupted.addSuppressed(recovery);
                throw interrupted;
            }
            throw failure;
        }
    }

    private static Journal validateUndo(Store store, Path tx) throws IOException {
        Journal plan = read(tx);
        Path staged = dir(tx, "staged"), original = dir(tx, "original");
        boolean complete = marked(tx, "installed") && !marked(tx, "reverting");
        for (Entry entry : plan.previous) {
            Path saved = original.resolve(entry.name), target = store.mods.resolve(entry.name);
            if (exists(saved)) {
                verify(saved, entry);
                requireFree(target);
            } else {
                if (complete) throw new IOException("Missing backup: " + saved);
                verify(target, entry);
            }
        }
        for (Entry entry : plan.incoming) {
            Path parked = staged.resolve(entry.name);
            if (complete) requireFree(parked);
            if (!exists(parked)) verify(store.mods.resolve(entry.name), entry);
        }
        return plan;
    }

    /** Idempotent for both a failed commit and an interrupted explicit rollback. */
    private static void undo(Store store, Path tx) throws IOException {
        Journal plan = validateUndo(store, tx);
        Path staged = dir(tx, "staged"), original = dir(tx, "original");
        if (!marked(tx, "reverting")) mark(tx, "reverting");
        for (Entry entry : plan.incoming) {
            Path parked = staged.resolve(entry.name);
            if (!exists(parked)) Files.move(store.mods.resolve(entry.name), parked);
        }
        for (Entry entry : plan.previous) {
            Path saved = original.resolve(entry.name);
            if (exists(saved)) Files.move(saved, store.mods.resolve(entry.name));
        }
        mark(tx, "reverted");
    }

    private static List<Path> newestFirst(Store store) throws IOException {
        List<Path> paths = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(store.backups)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (name.matches(TX_NAME)) paths.add(dir(store.backups, name));
            }
        }
        paths.sort(Comparator.reverseOrder());
        return paths;
    }

    private static void pending(Path queue, boolean interrupted) throws IOException {
        if (!marked(queue, "queued") || marked(queue, "reported")) return;
        Path pid = queue.resolve("ready");
        if (exists(pid) && length(pid) <= 32) {
            String value = Files.readString(pid);
            if (value.matches("[0-9]{1,18}") && ProcessHandle.of(Long.parseLong(value))
                    .filter(ProcessHandle::isAlive).isPresent()) {
                throw new IOException("An update is waiting for the previous game process to exit");
            }
        }
        mark(queue, "reported");
        if (interrupted) return; // Dead helper left partial moves. Restore those immediately.
        throw new IOException("Deferred operation did not complete. Check " + queue);
    }

    static boolean recover(Store store) throws IOException {
        boolean changed = false;
        for (Path tx : newestFirst(store)) {
            boolean installed = marked(tx, "installed"), reverted = marked(tx, "reverted");
            boolean interrupted = !reverted && (marked(tx, "reverting") || (marked(tx, "installing") && !installed));
            if (!installed) pending(tx, interrupted);
            if (!reverted && marked(tx, "restore")) pending(dir(tx, "restore"), interrupted);
            if (interrupted) {
                undo(store, tx);
                changed = true;
            }
        }
        return changed;
    }

    static boolean rollback(Store store, boolean allowDeferred) throws IOException, InterruptedException {
        if (recover(store)) return false;
        for (Path tx : newestFirst(store)) {
            if (marked(tx, "installed") && !marked(tx, "reverted")) {
                if (isWindows() && allowDeferred) {
                    validateUndo(store, tx);
                    defer(store, tx, true);
                    return true;
                }
                undo(store, tx);
                return false;
            }
        }
        throw new IOException("No installed AutoModSync transaction to restore");
    }

    /** Only our own bytecode goes into this classpath, never staged or existing mods. */
    private static void packClass(ZipOutputStream out, Class<?> type) throws IOException {
        String path = type.getName().replace('.', '/') + ".class";
        try (InputStream in = type.getResourceAsStream("/" + path)) {
            if (in == null) throw new IOException("Missing helper class: " + path);
            out.putNextEntry(new ZipEntry(path));
            in.transferTo(out);
            out.closeEntry();
        }
        for (Class<?> inner : type.getDeclaredClasses()) packClass(out, inner);
    }

    static void defer(Store store, Path tx, boolean restore) throws IOException, InterruptedException {
        if (restore && marked(tx, "restore")) {
            Files.move(dir(tx, "restore"), tx.resolve("restore-failed-" + UUID.randomUUID()));
        }
        Path queue = restore ? dir(tx, "restore") : tx;
        Path helper = queue.resolve("installer.jar");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(helper, WRITE, CREATE_NEW))) {
            packClass(out, Transaction.class);
        }
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path java = bin.resolve("javaw.exe");
        if (!Files.isRegularFile(java)) java = bin.resolve(isWindows() ? "java.exe" : "java");
        ProcessBuilder builder = new ProcessBuilder(java.toString(), "-cp", helper.toString(),
                Transaction.class.getName(), store.root.toString(), tx.getFileName().toString(),
                Long.toString(ProcessHandle.current().pid()), sha256(tx.resolve(JOURNAL)),
                restore ? "restore" : "install");
        builder.directory(queue.toFile());
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().keySet().removeAll(Set.of("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"));
        Process child = builder.start();
        try {
            for (int i = 0; i < 200 && child.isAlive(); i++) {
                if (marked(queue, "ready")) {
                    mark(queue, "queued");
                    return;
                }
                Thread.sleep(50);
            }
            throw new IOException("Cannot start locked-file installer");
        } finally {
            if (!marked(queue, "queued")) child.destroyForcibly();
        }
    }

    static boolean isWindows() { return System.getProperty("os.name", "").startsWith("Windows"); }

    public static void main(String[] args) throws Exception {
        if (args.length != 5 || !args[1].matches(TX_NAME)) throw new IOException("Invalid transaction");
        ProcessHandle parent = ProcessHandle.current().parent().orElseThrow();
        if (parent.pid() != Long.parseLong(args[2])) throw new IOException("Unexpected parent");
        Path root = Path.of(args[0]).toRealPath();
        Path tx = dir(dir(dir(root, "automodsync"), "backups"), args[1]);
        boolean restore = "restore".equals(args[4]);
        Path queue = restore ? dir(tx, "restore") : tx;
        Files.writeString(queue.resolve("ready"), Long.toString(ProcessHandle.current().pid()), CREATE_NEW);
        parent.onExit().get(7, TimeUnit.DAYS);
        if (!marked(queue, "queued")) return;
        try (Store store = new Store(root)) {
            if (!sha256(tx.resolve(JOURNAL)).equals(args[3])) throw new IOException("Altered transaction");
            if (restore) {
                if (!marked(tx, "installed") || marked(tx, "reverted")) throw new IOException("Not installed");
                undo(store, tx);
            } else {
                install(store, tx);
            }
        } catch (Exception failure) {
            Files.writeString(queue.resolve("failure.txt"), failure.toString(), CREATE_NEW);
            throw failure;
        }
    }
}
